/*
    GNU LESSER GENERAL PUBLIC LICENSE
    Copyright (C) 2015 Uproot Labs India Pvt Ltd

    This library is free software; you can redistribute it and/or
    modify it under the terms of the GNU Lesser General Public
    License as published by the Free Software Foundation; either
    version 2.1 of the License, or (at your option) any later version.

    This library is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
    Lesser General Public License for more details.

    You should have received a copy of the GNU Lesser General Public
    License along with this library; if not, write to the Free Software
    Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA  02110-1301  USA

 */

package grinder

import java.io.{DataInputStream, File, InputStream, OutputStream}
import java.net.{InetAddress, InetSocketAddress, Socket}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import org.openqa.selenium.WebDriverException

class GngrCommandException(message: String, cause: Throwable = null) extends WebDriverException(message, cause)

class GngrWindow(private val client: GngrClient, val windowId: Int) extends BrowserWindow {
  require(windowId >= 0, s"Window ID must be >= 0, got $windowId")

  private val closed = new AtomicBoolean(false)

  def id: String = windowId.toString

  def setSize(width: Int, height: Int): Unit = client.setSize(windowId, width, height)

  def navigateTo(url: String): Unit = client.navigateTo(windowId, url)

  def screenshot(): Array[Byte] = client.screenshot(windowId)

  def close(): Unit = {
    if (closed.compareAndSet(false, true)) {
      client.closeWindow(windowId)
    }
  }
}

object GngrClient {
  val DefaultConnectTimeoutMs: Int = 5000
  val DefaultReadTimeoutMs: Int = 120000
  private val AckBytes: Array[Byte] = Array('\r'.toByte, '\n'.toByte)
}

class GngrClient(
  authKey: String,
  val profileDir: Option[File] = None,
  connectTimeoutMs: Int = GngrClient.DefaultConnectTimeoutMs,
  readTimeoutMs: Int = GngrClient.DefaultReadTimeoutMs
) {
  def this(authKey: String, profileDir: File) = this(authKey, Some(profileDir))

  private val loopbackAddress = InetAddress.getByAddress(Array[Byte](127, 0, 0, 1))
  private val sessionClosed = new AtomicBoolean(false)
  private val quitSent = new AtomicBoolean(false)

  val grinderPort: Int = authenticate()
  val defaultWindow: GngrWindow = new GngrWindow(this, 0)

  private def readReusePort(): Int = {
    val profileHome = profileDir.getOrElse {
      val userHome = System.getProperty("user.home")
      val appHome = new File(userHome, ".gngr")
      new File(appHome, "default")
    }
    val portFile = new File(profileHome, "port.dat")
    if (!portFile.exists()) {
      throw new InvalidConfigurationException(
        s"Port file not found at ${portFile.getAbsolutePath}. `gngr` is probably not running"
      )
    }

    val bytes = Files.readAllBytes(portFile.toPath)
    if (bytes.length != 4) {
      throw new InvalidConfigurationException(
        s"Invalid port.dat at ${portFile.getAbsolutePath}: expected 4 bytes, got ${bytes.length}"
      )
    }

    val reusePort = ByteBuffer.wrap(bytes).getInt
    if (reusePort < 1 || reusePort > 65535) {
      throw new InvalidConfigurationException(
        s"Invalid port $reusePort in ${portFile.getAbsolutePath}"
      )
    }
    reusePort
  }

  private def openSocket(port: Int): Socket = {
    val s = new Socket()
    try {
      s.connect(new InetSocketAddress(loopbackAddress, port), connectTimeoutMs)
      s.setSoTimeout(readTimeoutMs)
      s.setTcpNoDelay(true)
      s
    } catch {
      case t: Throwable =>
        try s.close() catch { case _: Throwable => }
        throw t
    }
  }

  private def withSocket[T](port: Int)(f: (OutputStream, InputStream) => T): T = {
    val socket = openSocket(port)
    try {
      f(socket.getOutputStream, socket.getInputStream)
    } finally {
      socket.close()
    }
  }

  private def writeLine(out: OutputStream, line: String): Unit = {
    out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8))
    out.flush()
  }

  private def sendAck(out: OutputStream): Unit = {
    out.write(GngrClient.AckBytes)
    out.flush()
  }

  private def authenticate(): Int = {
    val reusePort = readReusePort()
    val digest = MessageDigest.getInstance("SHA-256")
    val authKeyHash = digest.digest((authKey + reusePort.toString).getBytes(StandardCharsets.UTF_8))
    val passkey = Base64.getEncoder.encodeToString(authKeyHash)

    withSocket(reusePort) { (out, in) =>
      writeLine(out, s"GRINDER $passkey")
      val gsPort = new DataInputStream(in).readInt()
      if (gsPort < 1 || gsPort > 65535) {
        throw new InvalidConfigurationException(s"Auth key rejected (returned $gsPort)")
      }
      sendAck(out)
      gsPort
    }
  }

  def newWindow(): GngrWindow = {
    val winId = withSocket(grinderPort) { (out, in) =>
      writeLine(out, "NEW_WINDOW")
      val id = new DataInputStream(in).readInt()
      if (id < 0) {
        throw new GngrCommandException(s"NEW_WINDOW failed (returned $id)")
      }
      sendAck(out)
      id
    }
    if (winId < 1) {
      throw new GngrCommandException(s"NEW_WINDOW failed (returned $winId)")
    }
    new GngrWindow(this, winId)
  }

  private def sendStatusCommand(command: String, errorContext: String): Unit = {
    val status = withSocket(grinderPort) { (out, in) =>
      writeLine(out, command)
      val code = new DataInputStream(in).readInt()
      sendAck(out)
      code
    }
    if (status != 0) {
      throw new GngrCommandException(s"$errorContext (status $status)")
    }
  }

  def setSize(windowId: Int, width: Int, height: Int): Unit = {
    require(windowId >= 0, s"Window ID must be >= 0, got $windowId")
    require(width > 0 && height > 0, s"Window dimensions must be positive, got ${width}x$height")
    sendStatusCommand(s"WIN $windowId SET_SIZE $width $height", s"SET_SIZE failed on window $windowId")
  }

  def navigateTo(windowId: Int, url: String): Unit = {
    require(windowId >= 0, s"Window ID must be >= 0, got $windowId")
    sendStatusCommand(s"WIN $windowId TO $url", s"TO $url failed on window $windowId")
  }

  def screenshot(windowId: Int): Array[Byte] = {
    require(windowId >= 0, s"Window ID must be >= 0, got $windowId")
    withSocket(grinderPort) { (out, in) =>
      writeLine(out, s"WIN $windowId SCREENSHOT")
      val dis = new DataInputStream(in)
      val len = dis.readInt()
      if (len <= 0) {
        throw new GngrCommandException(
          s"Failed to capture screenshot on window $windowId: gngr returned invalid size $len"
        )
      }
      val bytes = new Array[Byte](len)
      dis.readFully(bytes)
      sendAck(out)
      bytes
    }
  }

  def closeWindow(windowId: Int): Unit = {
    require(windowId >= 0, s"Window ID must be >= 0, got $windowId")
    sendStatusCommand(s"WIN $windowId CLOSE", s"CLOSE failed on window $windowId")
  }

  def closeSession(): Unit = {
    if (sessionClosed.compareAndSet(false, true)) {
      withSocket(grinderPort) { (out, _) =>
        writeLine(out, "CLOSE")
      }
    }
  }

  def quit(): Unit = {
    if (quitSent.compareAndSet(false, true)) {
      sessionClosed.set(true)
      withSocket(grinderPort) { (out, _) =>
        writeLine(out, "QUIT")
      }
    }
  }
}
