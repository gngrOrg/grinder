package grinder

import java.util.concurrent.TimeUnit
import org.openqa.selenium.{Dimension, OutputType, TakesScreenshot, WebDriver}
import scala.collection.mutable
import scala.util.control.NonFatal

trait BrowserWindow {
  def id: String
  def setSize(width: Int, height: Int): Unit
  def navigateTo(url: String): Unit
  def screenshot(): Array[Byte]
  def close(): Unit
}

trait BrowserSession {
  def openWindows(count: Int): Seq[BrowserWindow]
  def closeSession(): Unit = quit()
  def quit(): Unit
}

class GngrBrowserSession(val client: GngrClient) extends BrowserSession {
  def openWindows(count: Int): Seq[BrowserWindow] = {
    require(count >= 1, s"Window count must be >= 1, got $count")
    val opened = mutable.ArrayBuffer[GngrWindow](client.defaultWindow)
    try {
      for (_ <- 1 until count) {
        opened += client.newWindow()
      }
      opened.toSeq
    } catch {
      case t: Throwable =>
        opened.drop(1).foreach { w =>
          try w.close() catch { case NonFatal(_) => }
        }
        throw t
    }
  }

  override def closeSession(): Unit = client.closeSession()

  def quit(): Unit = client.quit()
}

class WebDriverBrowserSession(driver: WebDriver & TakesScreenshot) extends BrowserSession {
  private final class WebDriverBrowserWindow extends BrowserWindow {
    def id: String = "0"

    def setSize(width: Int, height: Int): Unit = {
      driver.manage().window().setSize(new Dimension(width, height))
      driver.manage().timeouts().implicitlyWait(20, TimeUnit.SECONDS)
    }

    def navigateTo(url: String): Unit = {
      driver.navigate().to(url)
    }

    def screenshot(): Array[Byte] = {
      driver.getScreenshotAs(OutputType.BYTES)
    }

    def close(): Unit = ()
  }

  def openWindows(count: Int): Seq[BrowserWindow] = {
    if (count != 1) {
      throw new InvalidConfigurationException("Multiple windows (--windows > 1) are only supported for gngr")
    }
    Seq(new WebDriverBrowserWindow)
  }

  def quit(): Unit = driver.quit()
}
