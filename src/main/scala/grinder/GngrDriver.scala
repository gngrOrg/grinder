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

import java.io.File
import java.net.URL
import java.util.concurrent.TimeUnit
import org.openqa.selenium.Cookie
import org.openqa.selenium.Dimension
import org.openqa.selenium.OutputType
import org.openqa.selenium.TakesScreenshot
import org.openqa.selenium.WebDriver
import org.openqa.selenium.WebDriver.ImeHandler
import org.openqa.selenium.WebDriver.Navigation
import org.openqa.selenium.WebDriver.Options
import org.openqa.selenium.WebDriver.Timeouts
import org.openqa.selenium.WebDriver.Window
import org.openqa.selenium.logging.Logs

class GngrDriver(authKey: String, val profileDir: Option[File] = None) extends WebDriver with TakesScreenshot {
  def this(authKey: String, profileDir: File) = this(authKey, Some(profileDir))

  private[grinder] val client = new GngrClient(authKey, profileDir)
  private val window = client.defaultWindow

  private val gngrWindow = new Window {
    def getPosition(): org.openqa.selenium.Point = ???
    def getSize(): org.openqa.selenium.Dimension = ???
    def maximize(): Unit = ???
    def fullscreen(): Unit = ???
    def setPosition(point: org.openqa.selenium.Point): Unit = ???
    def setSize(dim: Dimension): Unit = {
      window.setSize(dim.getWidth, dim.getHeight)
    }
  }

  private val gngrTimeouts = new Timeouts {
    def implicitlyWait(time: Long, unit: TimeUnit): Timeouts = this
    def pageLoadTimeout(time: Long, unit: TimeUnit): Timeouts = this
    def setScriptTimeout(time: Long, unit: TimeUnit): Timeouts = this
  }

  private val options = new Options {
    def addCookie(cookie: Cookie): Unit = ???
    def deleteAllCookies(): Unit = ???
    def deleteCookie(cookie: Cookie): Unit = ???
    def deleteCookieNamed(name: String): Unit = ???
    def getCookieNamed(name: String): Cookie = ???
    def getCookies(): java.util.Set[Cookie] = ???
    def ime(): ImeHandler = ???
    def logs(): Logs = ???
    def timeouts(): Timeouts = gngrTimeouts
    def window(): Window = gngrWindow
  }

  def close(): Unit = {
    client.closeSession()
  }

  def findElement(by: org.openqa.selenium.By): org.openqa.selenium.WebElement = ???
  def findElements(by: org.openqa.selenium.By): java.util.List[org.openqa.selenium.WebElement] = ???
  def get(url: String): Unit = ???
  def getCurrentUrl(): String = ???
  def getPageSource(): String = ???
  def getTitle(): String = ???
  def getWindowHandle(): String = ???
  def getWindowHandles(): java.util.Set[String] = ???
  def manage(): Options = options

  private val gngrNavigation = new Navigation {
    def back(): Unit = ???
    def forward(): Unit = ???
    def refresh(): Unit = ???
    def to(u: URL): Unit = {
      to(u.toExternalForm())
    }
    def to(us: String): Unit = {
      window.navigateTo(us)
    }
  }

  def navigate(): Navigation = gngrNavigation

  def quit(): Unit = {
    // TODO: Quit should also delete the profile (when profiles are implemented)
    client.quit()
  }

  def switchTo(): org.openqa.selenium.WebDriver.TargetLocator = ???

  def getScreenshotAs[T](ot: OutputType[T]): T = {
    ot match {
      case OutputType.BYTES =>
        ot.convertFromPngBytes(window.screenshot())
    }
  }
}

object GngrDriver {
  def resolveProfileDir(path: String, isProfileNameOnly: Boolean = false): File = {
    val userHome = System.getProperty("user.home")
    val appHome = new File(userHome, ".gngr")
    if (path.startsWith("~/")) {
      new File(userHome, path.substring(2))
    } else {
      val f = new File(path)
      if (f.isAbsolute) {
        f
      } else if (isProfileNameOnly) {
        val inAppHome = new File(appHome, path)
        if (inAppHome.exists() || !f.exists()) inAppHome
        else f.getAbsoluteFile
      } else {
        f.getAbsoluteFile
      }
    }
  }

  def extractProfileDir(options: Map[String, String]): Option[File] = {
    options.get("profileDir")
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(p => resolveProfileDir(p, isProfileNameOnly = false))
      .orElse {
        options.get("profile")
          .map(_.trim)
          .filter(_.nonEmpty)
          .map(p => resolveProfileDir(p, isProfileNameOnly = true))
      }
  }
}
