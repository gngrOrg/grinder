package grinder

import java.io.File

import org.scalatest.funspec._
import org.scalatest.matchers.should._

class GrinderTest extends AnyFunSpec with Matchers {

  describe("Image Comparison") {

    it("should return true if the image are same") {
      val testImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/abs-pos-non-replaced-vlr-005.xht.png")
      val refImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/abs-pos-non-replaced-vlr-006.xht.png")

      GrinderUtil.isScreenShotSame(testImg, refImg) should be(true)
    }

    it("should return false if the images are different") {
      {
        val testImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/abs-pos-non-replaced-vlr-005.xht.png")
        val refImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/abs-pos-non-replaced-vlr-013.xht.png")

        GrinderUtil.isScreenShotSame(testImg, refImg) should be(false)
      }

      {
        val testImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/one.png")
        val refImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/two.png")

        GrinderUtil.isScreenShotSame(testImg, refImg) should be(false)
      }
    }

    it("should return true the RGB values difference is less than threshold value") {
      val testImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/threshold_value_5_testhref.png")
      val refImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/threshold_value_5_refhref.png")

      GrinderUtil.isScreenShotSame(testImg, refImg) should be(true)
    }

    it("should return false the RGB values difference is greater than threshold value") {
      val testImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/threshold_value_96_testhref.png")
      val refImg = new File(s"${grinder.Boot.UserDir}/src/test/resources/screenshot/threshold_value_96_refhref.png")

      GrinderUtil.isScreenShotSame(testImg, refImg) should be(false)
    }

    it("should support in-memory screenshot comparison and cache/invalidate reference images") {
      import java.awt.image.BufferedImage
      import java.io.ByteArrayOutputStream
      import java.nio.file.Files
      import javax.imageio.ImageIO

      def makePngBytes(argb: Int): Array[Byte] = {
        val img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
        for (y <- 0 until 8; x <- 0 until 8) {
          img.setRGB(x, y, argb)
        }
        val baos = new ByteArrayOutputStream()
        ImageIO.write(img, "png", baos)
        baos.toByteArray
      }

      val greenBytes = makePngBytes(0xff00ff00)
      val nearGreenBytes = makePngBytes(0xff00fa00)
      val redBytes = makePngBytes(0xffff0000)
      val nearRedBytes = makePngBytes(0xfffa0000)

      val tempDir = Files.createTempDirectory("grinder-img-cache-test").toFile
      try {
        GrinderUtil.clearRefCache()

        val missingTest = new File(tempDir, "missing-test.png")
        val missingRef = new File(tempDir, "missing-ref.png")
        GrinderUtil.isScreenShotSame(missingTest, missingRef, 1d, Some(greenBytes), Some(greenBytes)) should be(true)
        GrinderUtil.isScreenShotSame(missingTest, missingRef, 1d, Some(greenBytes), Some(nearGreenBytes)) should be(true)
        GrinderUtil.isScreenShotSame(missingTest, missingRef, 1d, Some(greenBytes), Some(redBytes)) should be(false)

        GrinderUtil.clearRefCache()
        val refFile = new File(tempDir, "shared-ref.png")
        Files.write(refFile.toPath, redBytes)

        GrinderUtil.isScreenShotSame(missingTest, refFile, 1d, Some(greenBytes), None) should be(false)
        GrinderUtil.isRefDecodedCached(refFile) should be(true)
        GrinderUtil.refCacheHits should be(0L)

        GrinderUtil.isScreenShotSame(missingTest, refFile, 1d, Some(redBytes), None) should be(true)
        GrinderUtil.refCacheHits should be(1L)

        GrinderUtil.isScreenShotSame(missingTest, refFile, 1d, Some(nearRedBytes), None) should be(true)
        GrinderUtil.refCacheHits should be(2L)

        val previousMod = refFile.lastModified()
        Files.write(refFile.toPath, greenBytes)
        refFile.setLastModified(previousMod + 2000L)

        GrinderUtil.isScreenShotSame(missingTest, refFile, 1d, Some(greenBytes), None) should be(true)
        GrinderUtil.refCacheHits should be(2L)

        GrinderUtil.isScreenShotSame(missingTest, refFile, 1d, Some(redBytes), None) should be(false)
        GrinderUtil.refCacheHits should be(3L)
      } finally {
        GrinderUtil.clearRefCache()
        better.files.File(tempDir.toPath).delete()
      }
    }

  }

  describe("Prepare Command") {
    it("should accept an input directory parameter and parse test cases") {
      val tempDir = java.nio.file.Files.createTempDirectory("grinder-test-prepare").toFile
      try {
        val xhtmlDir = new File(tempDir, "xhtml1")
        xhtmlDir.mkdirs()
        val sampleToc =
          <html xmlns="http://www.w3.org/1999/xhtml">
            <body>
              <table>
                <tbody>
                  <tr>
                    <td title="Test 1"><a href="test1.xht">Test 1</a></td>
                    <td><a href="test1-ref.xht">=</a></td>
                    <td></td>
                  </tr>
                </tbody>
              </table>
            </body>
          </html>
        scala.xml.XML.save(new File(xhtmlDir, "reftest-toc.xht").getAbsolutePath, sampleToc, enc = "utf-8")

        Boot.prepare(tempDir.getAbsolutePath)

        val outputFile = new File(s"${Boot.UserDir}/data/test-cases.xml")
        outputFile.exists() should be(true)
        val loaded = scala.xml.XML.loadFile(outputFile)
        (loaded \\ "test").length should be(1)
        (loaded \\ "test" \ "test-title").text should be("Test 1")
      } finally {
        def deleteRecursively(f: File): Unit = {
          if (f.isDirectory) f.listFiles().foreach(deleteRecursively)
          f.delete()
        }
        deleteRecursively(tempDir)
      }
    }

    it("should skip unsupported flags before extracting other fields in CssReftestXmlParser") {
      val tempDir = java.nio.file.Files.createTempDirectory("grinder-test-parser").toFile
      try {
        val tocFile = new File(tempDir, "reftest-toc.xht")
        val sampleToc =
          <html xmlns="http://www.w3.org/1999/xhtml">
            <body>
              <table>
                <tbody>
                  <tr>
                    <td title="Supported No Flags"><a href="sup-none.xht">Supported No Flags</a></td>
                    <td><a href="sup-none-ref.xht">=</a></td>
                    <td></td>
                  </tr>
                </tbody>
                <tbody>
                  <tr>
                    <td title="Supported Flags"><a href="sup-flags.xht">Supported Flags</a></td>
                    <td><a href="sup-flags-ref.xht">!=</a></td>
                    <td><abbr title="Requires Ahem">Ahem</abbr><abbr title="Uses image">image</abbr></td>
                  </tr>
                </tbody>
                <tbody>
                  <tr>
                    <td title="Unsupported Interact"><span>no link</span></td>
                    <td><span>no ref</span></td>
                    <td><abbr title="Requires interaction">interact</abbr></td>
                  </tr>
                </tbody>
                <tbody>
                  <tr>
                    <td title="Unsupported Paged"><a href="unsup-paged.xht">Paged</a></td>
                    <td><a href="unsup-paged-ref.xht">=</a></td>
                    <td><abbr title="Paged media">paged</abbr></td>
                  </tr>
                </tbody>
                <tbody>
                  <tr>
                    <td title="Unsupported DOM"><a href="unsup-dom.xht">DOM</a></td>
                    <td><a href="unsup-dom-ref.xht">=</a></td>
                    <td><abbr title="Requires DOM">dom</abbr></td>
                  </tr>
                </tbody>
                <tbody>
                  <tr>
                    <td title="Unsupported Mixed"><a href="unsup-domjs.xht">DOM/JS</a></td>
                    <td><a href="unsup-domjs-ref.xht">=</a></td>
                    <td><abbr title="Requires Ahem">ahem</abbr><abbr title="Requires DOM/JS">dom/js</abbr></td>
                  </tr>
                </tbody>
              </table>
            </body>
          </html>
        scala.xml.XML.save(tocFile.getAbsolutePath, sampleToc, enc = "utf-8")

        val parser = new CssReftestXmlParser()
        val parsed = parser.parse(tocFile)
        val tests = parsed \ "test"
        tests.length should be(2)

        (tests(0) \ "test-title").text should be("Supported No Flags")
        (tests(0) \ "test-href").text should be("sup-none.xht")
        (tests(0) \ "reference-value").text should be("=")
        (tests(0) \ "reference-href").text should be("sup-none-ref.xht")
        (tests(0) \ "flags").isEmpty should be(true)

        (tests(1) \ "test-title").text should be("Supported Flags")
        (tests(1) \ "test-href").text should be("sup-flags.xht")
        (tests(1) \ "reference-value").text should be("!=")
        (tests(1) \ "reference-href").text should be("sup-flags-ref.xht")
        (tests(1) \ "flags" \ "flag").map(_.text) should be(Seq("ahem", "image"))
      } finally {
        better.files.File(tempDir.toPath).delete()
      }
    }
  }

  describe("Gngr Profile Directory") {
    it("should resolve absolute profile directory") {
      val absDir = new File("/tmp/custom-gngr-profile")
      val resolved = GngrDriver.resolveProfileDir(absDir.getAbsolutePath)
      resolved should be(absDir)
    }

    it("should resolve tilde path relative to user home") {
      val userHome = System.getProperty("user.home")
      val resolved = GngrDriver.resolveProfileDir("~/custom-profile")
      resolved should be(new File(userHome, "custom-profile"))
    }

    it("should extract profileDir option") {
      val opts1 = Map("profileDir" -> "/tmp/p1")
      GngrDriver.extractProfileDir(opts1) should be(Some(new File("/tmp/p1")))

      val opts2 = Map("profile" -> "my-profile")
      val userHome = System.getProperty("user.home")
      val expectedUnderGngr = new File(new File(userHome, ".gngr"), "my-profile")
      GngrDriver.extractProfileDir(opts2) should be(Some(expectedUnderGngr))
    }

    it("should return None when profileDir or profile is empty or whitespace") {
      GngrDriver.extractProfileDir(Map("profileDir" -> "")) should be(None)
      GngrDriver.extractProfileDir(Map("profileDir" -> "   ")) should be(None)
      GngrDriver.extractProfileDir(Map("profile" -> "")) should be(None)
      GngrDriver.extractProfileDir(Map("profile" -> "  ")) should be(None)
    }

    it("should populate profileDirOpt in Grinder") {
      val grinder = new Grinder(Seq("gngr", "test-key"), Map("profileDir" -> "/tmp/custom-profile"))
      grinder.profileDirOpt should be(Some(new File("/tmp/custom-profile")))

      val grinderEmpty = new Grinder(Seq("gngr", "test-key"), Map("profileDir" -> ""))
      grinderEmpty.profileDirOpt should be(None)
    }

    it("should fail with clear path when port.dat is missing in custom profile directory") {
      val tempDir = java.nio.file.Files.createTempDirectory("grinder-custom-profile").toFile
      try {
        val ex = intercept[InvalidConfigurationException] {
          new GngrDriver("test-key", tempDir)
        }
        ex.getMessage should include(tempDir.getAbsolutePath)
        ex.getMessage should include("port.dat")
      } finally {
        tempDir.delete()
      }
    }
  }

  describe("GngrDriver") {
    it("should close its socket cleanly without ACK when handshake fails") {
      import java.io.{BufferedReader, DataOutputStream, InputStreamReader}
      import java.net.{InetAddress, ServerSocket}
      import java.nio.file.Files

      val tempDir = Files.createTempDirectory("grinder-driver-socket-test").toFile
      val loopback = InetAddress.getByAddress(Array[Byte](127, 0, 0, 1))
      val server = new ServerSocket(0, 1, loopback)
      server.setSoTimeout(5000)

      @volatile var handshakeLine: String = null
      @volatile var sawEofAfterClose = false
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val client = server.accept()
          try {
            client.setSoTimeout(5000)
            val reader = new BufferedReader(new InputStreamReader(client.getInputStream, "UTF-8"))
            val dos = new DataOutputStream(client.getOutputStream)
            handshakeLine = reader.readLine()
            dos.writeInt(-1)
            dos.flush()
            sawEofAfterClose = reader.readLine() == null
          } finally {
            client.close()
          }
        } catch {
          case t: Throwable => serverError = Some(t)
        }
      })
      serverThread.setDaemon(true)
      serverThread.start()

      try {
        val portFile = new File(tempDir, "port.dat")
        val portOut = new DataOutputStream(Files.newOutputStream(portFile.toPath))
        try {
          portOut.writeInt(server.getLocalPort)
        } finally {
          portOut.close()
        }

        val ex = intercept[InvalidConfigurationException] {
          new GngrDriver("test-key", tempDir)
        }
        ex.getMessage should include("Auth key rejected")

        serverThread.join(5000)
        serverThread.isAlive should be(false)
        serverError should be(None)
        handshakeLine should startWith("GRINDER ")
        sawEofAfterClose should be(true)
      } finally {
        server.close()
        better.files.File(tempDir.toPath).delete()
      }
    }

    it("should throw WebDriverException without ACK on non-positive screenshot size and ACK valid PNG") {
      import java.io.{BufferedReader, DataOutputStream, InputStreamReader}
      import java.net.{InetAddress, ServerSocket}
      import java.nio.file.Files
      import org.openqa.selenium.{OutputType, WebDriverException}

      val tempDir = Files.createTempDirectory("grinder-driver-screenshot-test").toFile
      val loopback = InetAddress.getByAddress(Array[Byte](127, 0, 0, 1))
      val controlServer = new ServerSocket(0, 1, loopback)
      val sessionServer = new ServerSocket(0, 4, loopback)
      controlServer.setSoTimeout(5000)
      sessionServer.setSoTimeout(5000)

      val validBytes = Array[Byte](1, 2, 3, 4, 5)
      @volatile var controlError: Option[Throwable] = None
      @volatile var sessionError: Option[Throwable] = None
      @volatile var sessionRequests: Seq[(String, Option[String], Boolean)] = Seq.empty

      val controlThread = new Thread(() => {
        try {
          val client = controlServer.accept()
          try {
            client.setSoTimeout(5000)
            val reader = new BufferedReader(new InputStreamReader(client.getInputStream, "UTF-8"))
            val dos = new DataOutputStream(client.getOutputStream)
            reader.readLine()
            dos.writeInt(sessionServer.getLocalPort)
            dos.flush()
            reader.readLine()
            ()
          } finally {
            client.close()
          }
        } catch {
          case t: Throwable => controlError = Some(t)
        }
      })
      controlThread.setDaemon(true)
      controlThread.start()

      val sessionThread = new Thread(() => {
        try {
          val responses: Seq[DataOutputStream => Unit] = Seq(
            dos => dos.writeInt(-1),
            dos => dos.writeInt(0),
            dos => {
              dos.writeInt(validBytes.length)
              dos.write(validBytes)
            }
          )
          responses.foreach { writeReply =>
            val client = sessionServer.accept()
            try {
              client.setSoTimeout(5000)
              val reader = new BufferedReader(new InputStreamReader(client.getInputStream, "UTF-8"))
              val dos = new DataOutputStream(client.getOutputStream)
              val cmd = reader.readLine()
              writeReply(dos)
              dos.flush()
              val firstAfterReply = Option(reader.readLine())
              val eof = if (firstAfterReply.isEmpty) true else reader.readLine() == null
              sessionRequests = sessionRequests :+ (cmd, firstAfterReply, eof)
            } finally {
              client.close()
            }
          }
        } catch {
          case t: Throwable => sessionError = Some(t)
        }
      })
      sessionThread.setDaemon(true)
      sessionThread.start()

      try {
        val portFile = new File(tempDir, "port.dat")
        val portOut = new DataOutputStream(Files.newOutputStream(portFile.toPath))
        try {
          portOut.writeInt(controlServer.getLocalPort)
        } finally {
          portOut.close()
        }

        val driver = new GngrDriver("test-key", tempDir)

        val exNeg = intercept[WebDriverException] {
          driver.getScreenshotAs(OutputType.BYTES)
        }
        exNeg.getMessage should include("-1")

        val exZero = intercept[WebDriverException] {
          driver.getScreenshotAs(OutputType.BYTES)
        }
        exZero.getMessage should include("0")

        driver.getScreenshotAs(OutputType.BYTES) should be(validBytes)

        controlThread.join(5000)
        sessionThread.join(5000)
        controlThread.isAlive should be(false)
        sessionThread.isAlive should be(false)
        controlError should be(None)
        sessionError should be(None)
        sessionRequests should be(Seq(
          ("WIN 0 SCREENSHOT", None, true),
          ("WIN 0 SCREENSHOT", None, true),
          ("WIN 0 SCREENSHOT", Some(""), true)
        ))
      } finally {
        controlServer.close()
        sessionServer.close()
        better.files.File(tempDir.toPath).delete()
      }
    }
  }

  describe("CLI Option Parsing") {
    it("should parse normal options and remaining arguments") {
      val (argsRem, options) = Boot.separateArgsOptions(Array("gngr", "key123", "--profileDir=/tmp/profile"))
      argsRem should be(Seq("gngr", "key123"))
      options should be(Map("profileDir" -> "/tmp/profile"))
    }

    it("should handle ill-specified options without throwing exceptions") {
      val (argsRem1, opts1) = Boot.separateArgsOptions(Array("--profileDir="))
      argsRem1 should be(empty)
      opts1 should be(Map("profileDir" -> ""))

      val (argsRem2, opts2) = Boot.separateArgsOptions(Array("--anotherOption="))
      argsRem2 should be(empty)
      opts2 should be(Map("anotherOption" -> ""))

      val (argsRem3, opts3) = Boot.separateArgsOptions(Array("--uploadImg", "--quitOnRegress"))
      argsRem3 should be(empty)
      opts3 should be(Map("uploadImg" -> "", "quitOnRegress" -> ""))

      val (argsRem4, opts4) = Boot.separateArgsOptions(Array("--", "--=", "--=val", "--key=val=extra"))
      argsRem4 should be(empty)
      opts4 should be(Map("key" -> "val=extra"))
    }

    it("should handle unquoting option values") {
      val (_, opts1) = Boot.separateArgsOptions(Array("--profileDir=\"/path/with quotes\""))
      opts1 should be(Map("profileDir" -> "/path/with quotes"))

      val (_, opts2) = Boot.separateArgsOptions(Array("--key=''"))
      opts2 should be(Map("key" -> ""))
    }
  }

  describe("Report Directory and Artifact Emission") {
    it("should resolve default report directory when not specified") {
      val defaultBase = ReportConfig.resolveReportBaseDir(Map.empty)
      defaultBase should be(java.nio.file.Paths.get(Boot.UserDir, "grinder-report").normalize())
    }

    it("should resolve custom report directory when specified via --reportDir or --report-dir") {
      val customAbsolute = java.nio.file.Files.createTempDirectory("grinder-test-report").toAbsolutePath().normalize()
      try {
        val resolved1 = ReportConfig.resolveReportBaseDir(Map("reportDir" -> customAbsolute.toString))
        resolved1 should be(customAbsolute)

        val resolved2 = ReportConfig.resolveReportBaseDir(Map("report-dir" -> customAbsolute.toString))
        resolved2 should be(customAbsolute)

        val relativeResolved = ReportConfig.resolveReportBaseDir(Map("reportDir" -> "custom-report-out"))
        relativeResolved should be(java.nio.file.Paths.get(Boot.UserDir, "custom-report-out").normalize())
      } finally {
        java.nio.file.Files.deleteIfExists(customAbsolute)
      }
    }

    it("should fall back to default when reportDir option is empty or whitespace") {
      val fallback1 = ReportConfig.resolveReportBaseDir(Map("reportDir" -> ""))
      fallback1 should be(java.nio.file.Paths.get(Boot.UserDir, "grinder-report").normalize())

      val fallback2 = ReportConfig.resolveReportBaseDir(Map("reportDir" -> "   "))
      fallback2 should be(java.nio.file.Paths.get(Boot.UserDir, "grinder-report").normalize())
    }

    it("should create timestamped run directory with report.html, reportChanges.html, and screenshots folder") {
      val tempBase = java.nio.file.Files.createTempDirectory("grinder-run-test")
      try {
        val runPaths = ReportConfig.createRunPaths(tempBase)

        // Base directory and timestamped run directory must exist
        java.nio.file.Files.exists(runPaths.baseReportDir) should be(true)
        java.nio.file.Files.exists(runPaths.runDir) should be(true)
        runPaths.runDir.getParent should be(tempBase)

        // screenshots folder must exist
        java.nio.file.Files.exists(runPaths.screenshotsDir) should be(true)
        java.nio.file.Files.isDirectory(runPaths.screenshotsDir) should be(true)
        runPaths.screenshotsDir.getFileName.toString should be("screenshots")

        // report.html and reportChanges.html must be emitted
        val reportHtml = runPaths.runDir.resolve("report.html")
        val reportChangesHtml = runPaths.runDir.resolve("reportChanges.html")
        java.nio.file.Files.exists(reportHtml) should be(true)
        java.nio.file.Files.exists(reportChangesHtml) should be(true)

        val reportContent = new String(java.nio.file.Files.readAllBytes(reportHtml), "UTF-8")
        reportContent should include("Grinder reports")
        reportContent should include("results.json")

        val reportChangesContent = new String(java.nio.file.Files.readAllBytes(reportChangesHtml), "UTF-8")
        reportChangesContent should include("Grinder reports")
        reportChangesContent should include("""name="path1" value="." """)
        reportChangesContent should include("""name="path2" value="/files/changeTests/"""")
      } finally {
        // Cleanup test directory
        better.files.File(tempBase).delete()
      }
    }

    it("should set reportBaseDir correctly on Grinder instance") {
      val grinderDefault = new Grinder(Seq("gngr", "test-key"), Map.empty)
      grinderDefault.reportBaseDir should be(java.nio.file.Paths.get(Boot.UserDir, "grinder-report").normalize())

      val grinderCustom = new Grinder(Seq("gngr", "test-key"), Map("reportDir" -> "/tmp/custom-ci-reports"))
      grinderCustom.reportBaseDir should be(java.nio.file.Paths.get("/tmp/custom-ci-reports").normalize())
    }

    it("should keep report.html and resource report.html in sync with indexed lookups and batched fragments") {
      import java.nio.file.{Files, Paths}

      val rootReport = Files.readAllBytes(Paths.get(Boot.UserDir, "report.html"))
      val resourceReport = Files.readAllBytes(Paths.get(Boot.UserDir, "src", "main", "resources", "report.html"))
      rootReport should be(resourceReport)

      val content = new String(rootReport, "UTF-8")
      content should include("/files/nightly-unstable/xhtml1/")
      content should include("""name="path2" value="/files/grinderBaselines/gngr/"""")
      content should include("""querySelectorAll("test")""")
      content should include("new Map()")
      content should include("document.createDocumentFragment()")
      content should not include("baseRes.find(")
    }

    it("should keep reportChanges.html and resource reportChanges.html in sync with baseline path support") {
      import java.nio.file.{Files, Paths}

      val rootReportChanges = Files.readAllBytes(Paths.get(Boot.UserDir, "reportChanges.html"))
      val resourceReportChanges = Files.readAllBytes(Paths.get(Boot.UserDir, "src", "main", "resources", "reportChanges.html"))
      rootReportChanges should be(resourceReportChanges)

      val content = new String(rootReportChanges, "UTF-8")
      content should include("""name="path2" value="/files/changeTests/"""")
      content should include("/files/changeTests/tests/")
      content should include("baseline")
      content should include("document.createDocumentFragment()")
    }
  }

  describe("Pause and Quit") {
    it("should cancel the ProgressBar task and not leak non-daemon threads when quitting after pause") {
      import java.awt.image.BufferedImage
      import java.io.{ByteArrayOutputStream, StringReader}
      import java.util.Collections
      import java.util.concurrent.{Future => JFuture, ScheduledThreadPoolExecutor, TimeUnit}
      import javax.imageio.ImageIO
      import org.openqa.selenium.{By, Cookie, Dimension, OutputType, Point, TakesScreenshot, WebDriver, WebElement}
      import org.openqa.selenium.logging.Logs
      import scala.jdk.CollectionConverters._

      val tempReportDir = java.nio.file.Files.createTempDirectory("grinder-pause-quit-test")
      val dataDir = new File(s"${Boot.UserDir}/data")
      val testCasesFile = new File(dataDir, "test-cases.xml")
      val resultsJsonFile = new File(dataDir, "results.json")
      val resultsJsonExisted = resultsJsonFile.exists()
      val testCasesExisted = testCasesFile.exists()
      val pauseFile = new File(Pause.pauseFileLocation)
      val pauseBackup = Option.when(pauseFile.exists()) {
        val backup = java.nio.file.Files.createTempFile("grinder-pause-backup", ".tmp")
        java.nio.file.Files.move(pauseFile.toPath, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        backup
      }

      if (!testCasesExisted || (scala.xml.XML.loadFile(testCasesFile) \\ "test").isEmpty) {
        dataDir.mkdirs()
        val xml =
          <tests>
            <test id="test1.xht">
              <test-title>Test 1</test-title>
              <test-href>test1.xht</test-href>
              <reference-value>=</reference-value>
              <reference-href>test1-ref.xht</reference-href>
            </test>
          </tests>
        scala.xml.XML.save(testCasesFile.getAbsolutePath, xml, enc = "utf-8")
      }

      try {
        val utilClass = Class.forName("me.tongfei.progressbar.Util")
        val executorField = utilClass.getDeclaredField("executor")
        executorField.setAccessible(true)
        val executor = executorField.get(null).asInstanceOf[ScheduledThreadPoolExecutor]

        var threadsDuring = Set.empty[Thread]
        var activeTasksDuring = Seq.empty[JFuture[?]]
        var executorActiveDuring = false

        val stubDriver: WebDriver & TakesScreenshot = new WebDriver with TakesScreenshot {
          private val imgBytes = {
            val img = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
            val baos = new ByteArrayOutputStream()
            ImageIO.write(img, "png", baos)
            baos.toByteArray
          }
          private val stubWindow = new WebDriver.Window {
            def getPosition(): Point = new Point(0, 0)
            def getSize(): Dimension = new Dimension(800, 800)
            def maximize(): Unit = ()
            def fullscreen(): Unit = ()
            def setPosition(p: Point): Unit = ()
            def setSize(d: Dimension): Unit = ()
          }
          private val stubTimeouts = new WebDriver.Timeouts {
            def implicitlyWait(time: Long, unit: TimeUnit): WebDriver.Timeouts = this
            def pageLoadTimeout(time: Long, unit: TimeUnit): WebDriver.Timeouts = this
            def setScriptTimeout(time: Long, unit: TimeUnit): WebDriver.Timeouts = this
          }
          private val stubOptions = new WebDriver.Options {
            def addCookie(c: Cookie): Unit = ()
            def deleteAllCookies(): Unit = ()
            def deleteCookie(c: Cookie): Unit = ()
            def deleteCookieNamed(n: String): Unit = ()
            def getCookieNamed(n: String): Cookie = null
            def getCookies(): java.util.Set[Cookie] = Collections.emptySet()
            def ime(): WebDriver.ImeHandler = null
            def logs(): Logs = null
            def timeouts(): WebDriver.Timeouts = stubTimeouts
            def window(): WebDriver.Window = stubWindow
          }
          private val stubNavigation = new WebDriver.Navigation {
            def back(): Unit = ()
            def forward(): Unit = ()
            def refresh(): Unit = ()
            def to(url: java.net.URL): Unit = ()
            def to(url: String): Unit = {
              threadsDuring ++= Thread.getAllStackTraces().keySet().asScala.filter(_.isAlive)
              val queuedTasks = executor.getQueue.asScala.collect {
                case f: JFuture[?] if !f.isCancelled && !f.isDone => f
              }.toSeq
              activeTasksDuring ++= queuedTasks
              executorActiveDuring = executorActiveDuring || queuedTasks.nonEmpty || executor.getActiveCount > 0
              if (!pauseFile.exists()) {
                pauseFile.createNewFile()
              }
            }
          }
          def close(): Unit = ()
          def findElement(by: By): WebElement = null
          def findElements(by: By): java.util.List[WebElement] = Collections.emptyList()
          def get(url: String): Unit = ()
          def getCurrentUrl(): String = ""
          def getPageSource(): String = ""
          def getTitle(): String = ""
          def getWindowHandle(): String = ""
          def getWindowHandles(): java.util.Set[String] = Collections.emptySet()
          def manage(): WebDriver.Options = stubOptions
          def navigate(): WebDriver.Navigation = stubNavigation
          def quit(): Unit = ()
          def switchTo(): WebDriver.TargetLocator = null
          def getScreenshotAs[T](ot: OutputType[T]): T = ot.convertFromPngBytes(imgBytes)
        }

        val grinder = new Grinder(Seq("gngr", "test-key"), Map("reportDir" -> tempReportDir.toString)) {
          override lazy val driver: WebDriver & TakesScreenshot = stubDriver
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        intercept[QuitRequestedException] {
          scala.Console.withIn(new StringReader("q\n")) {
            grinder.run()
          }
        }

        val progressBarThreadsDuring = threadsDuring.filter(_.getName.contains("ProgressBar"))
        progressBarThreadsDuring should not be empty
        progressBarThreadsDuring.foreach(_.isDaemon should be(true))
        executorActiveDuring should be(true)

        activeTasksDuring.foreach { f =>
          (f.isCancelled || f.isDone) should be(true)
        }
        val remainingActiveTasks = executor.getQueue.asScala.filter {
          case f: JFuture[?] => !f.isCancelled && !f.isDone
          case _ => true
        }
        remainingActiveTasks should be(empty)

        val liveNonDaemonSpawnedThreads = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemonSpawnedThreads should be(empty)

        val liveProgressBarThreads = Thread.getAllStackTraces().keySet().asScala.filter { t =>
          t.isAlive && t.getName.contains("ProgressBar")
        }
        liveProgressBarThreads.foreach(_.isDaemon should be(true))
      } finally {
        pauseFile.delete()
        pauseBackup.foreach { backup =>
          java.nio.file.Files.move(backup, pauseFile.toPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        if (!resultsJsonExisted) resultsJsonFile.delete()
        if (!testCasesExisted) testCasesFile.delete()
        better.files.File(tempReportDir).delete()
      }
    }
  }

  describe("BaseLine") {
    it("should compute existingResults, newlyAdded, progressions, and regressions") {
      val tempDir = java.nio.file.Files.createTempDirectory("grinder-baseline-test")
      try {
        val baseDir = tempDir.resolve("base")
        val newDir = tempDir.resolve("new")
        java.nio.file.Files.createDirectories(baseDir)
        java.nio.file.Files.createDirectories(newDir)

        val baseJson =
          """{
            |  "css21-reftests": {
            |    "results": [
            |      {"id": "same-pass.xht", "pass": true},
            |      {"id": "same-fail.xht", "pass": false},
            |      {"id": "progressed.xht", "pass": false},
            |      {"id": "regressed.xht", "pass": true}
            |    ]
            |  }
            |}""".stripMargin
        val newJson =
          """{
            |  "css21-reftests": {
            |    "results": [
            |      {"id": "same-pass.xht", "pass": true},
            |      {"id": "same-fail.xht", "pass": false},
            |      {"id": "progressed.xht", "pass": true},
            |      {"id": "regressed.xht", "pass": false},
            |      {"id": "added.xht", "pass": true}
            |    ]
            |  }
            |}""".stripMargin

        java.nio.file.Files.writeString(baseDir.resolve("results.json"), baseJson)
        java.nio.file.Files.writeString(newDir.resolve("results.json"), newJson)

        val baseLine = new BaseLine(newDir.toString, baseDir.toString)
        baseLine.existingResults.map(_.id).toSet should be(Set("same-pass.xht", "same-fail.xht", "progressed.xht", "regressed.xht"))
        baseLine.newlyAdded.map(_.id) should be(Array("added.xht"))
        baseLine.progressions.map(_.id) should be(Array("progressed.xht"))
        baseLine.regressions.map(_.id) should be(Array("regressed.xht"))
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should copy selected regression screenshots in order during UpdateBaseLine.update") {
      import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
      import java.nio.file.Files

      val tempDir = Files.createTempDirectory("grinder-update-baseline-test")
      try {
        val baseDir = tempDir.resolve("base")
        val newDir = tempDir.resolve("new")
        val baseShots = baseDir.resolve("screenshots")
        val newShots = newDir.resolve("screenshots")
        Files.createDirectories(baseShots)
        Files.createDirectories(newShots)

        val baseJson =
          """{
            |  "css21-reftests": {
            |    "results": [
            |      {"id": "reg1.xht", "pass": true},
            |      {"id": "reg2.xht", "pass": true},
            |      {"id": "reg3.xht", "pass": true}
            |    ]
            |  }
            |}""".stripMargin
        val newJson =
          """{
            |  "css21-reftests": {
            |    "results": [
            |      {"id": "reg1.xht", "pass": false},
            |      {"id": "reg2.xht", "pass": false},
            |      {"id": "reg3.xht", "pass": false}
            |    ]
            |  }
            |}""".stripMargin

        Files.writeString(baseDir.resolve("results.json"), baseJson)
        Files.writeString(newDir.resolve("results.json"), newJson)

        Seq("reg1.xht", "reg2.xht", "reg3.xht").foreach { id =>
          Files.write(baseShots.resolve(s"$id.png"), s"base-$id".getBytes("UTF-8"))
          Files.write(newShots.resolve(s"$id.png"), s"new-$id".getBytes("UTF-8"))
        }

        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        try {
          scala.Console.withOut(outStream) {
            scala.Console.withIn(new StringReader("y\ns\ny\n")) {
              UpdateBaseLine.update(Array(newDir.toString, baseDir.toString))
            }
          }
        } finally {
          outStream.close()
        }

        new String(Files.readAllBytes(baseShots.resolve("reg1.xht.png")), "UTF-8") should be("new-reg1.xht")
        new String(Files.readAllBytes(baseShots.resolve("reg2.xht.png")), "UTF-8") should be("base-reg2.xht")
        new String(Files.readAllBytes(baseShots.resolve("reg3.xht.png")), "UTF-8") should be("new-reg3.xht")

        val updatedBaseResults = ResultParser.getResults(baseDir).map(r => r.id -> r.pass).toMap
        updatedBaseResults("reg1.xht") should be(false)
        updatedBaseResults("reg2.xht") should be(true)
        updatedBaseResults("reg3.xht") should be(false)

        val output = outBytes.toString("UTF-8")
        output should include("Copied:\nTestResult(false,reg1.xht)\nTestResult(false,reg3.xht)")
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should resolve and copy URL-encoded screenshots and update results.json across newlyAdded, progressions, and regressions") {
      import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
      import java.net.URLEncoder
      import java.nio.file.Files
      import com.google.gson.JsonParser

      val tempDir = Files.createTempDirectory("grinder-encoded-baseline-test")
      try {
        val baseDir = tempDir.resolve("base")
        val newDir = tempDir.resolve("new")
        val baseShots = baseDir.resolve("screenshots")
        val newShots = newDir.resolve("screenshots")
        Files.createDirectories(baseShots)
        Files.createDirectories(newShots)

        val addedId = "support/added test.xht"
        val progressedId = "chapter-1/progressed.xht"
        val regressedId = "chapter-2/regressed.xht"

        val baseJson =
          s"""{
             |  "css21-reftests": {
             |    "selectedCount": 2,
             |    "results": [
             |      {"id": "$progressedId", "pass": false},
             |      {"id": "$regressedId", "pass": true}
             |    ]
             |  }
             |}""".stripMargin
        val newJson =
          s"""{
             |  "css21-reftests": {
             |    "selectedCount": 3,
             |    "results": [
             |      {"id": "$progressedId", "pass": true},
             |      {"id": "$regressedId", "pass": false},
             |      {"id": "$addedId", "pass": true}
             |    ]
             |  }
             |}""".stripMargin

        Files.writeString(baseDir.resolve("results.json"), baseJson)
        Files.writeString(newDir.resolve("results.json"), newJson)

        def encName(id: String): String = URLEncoder.encode(id, "UTF-8") + ".png"

        Files.write(baseShots.resolve(encName(progressedId)), "base-prog".getBytes("UTF-8"))
        Files.write(baseShots.resolve(encName(regressedId)), "base-reg".getBytes("UTF-8"))
        Files.write(newShots.resolve(encName(addedId)), "new-added".getBytes("UTF-8"))
        Files.write(newShots.resolve(encName(progressedId)), "new-prog".getBytes("UTF-8"))
        Files.write(newShots.resolve(encName(regressedId)), "new-reg".getBytes("UTF-8"))

        val baseLine = new BaseLine(newDir.toString, baseDir.toString)
        baseLine.resolveNewScreenshot(addedId) should be(newShots.resolve(encName(addedId)))
        baseLine.resolveBaseScreenshot(addedId) should be(baseShots.resolve(encName(addedId)))
        baseLine.resolveBaseScreenshot(progressedId) should be(baseShots.resolve(encName(progressedId)))

        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        try {
          scala.Console.withOut(outStream) {
            scala.Console.withIn(new StringReader("y\ny\ny\n")) {
              UpdateBaseLine.update(Array(newDir.toString, baseDir.toString))
            }
          }
        } finally {
          outStream.close()
        }

        new String(Files.readAllBytes(baseShots.resolve(encName(addedId))), "UTF-8") should be("new-added")
        new String(Files.readAllBytes(baseShots.resolve(encName(progressedId))), "UTF-8") should be("new-prog")
        new String(Files.readAllBytes(baseShots.resolve(encName(regressedId))), "UTF-8") should be("new-reg")

        val updatedJson = new JsonParser().parse(Files.readString(baseDir.resolve("results.json"))).getAsJsonObject
        updatedJson.getAsJsonObject("css21-reftests").get("selectedCount").getAsInt should be(3)

        val afterUpdate = new BaseLine(newDir.toString, baseDir.toString)
        afterUpdate.newlyAdded should be(empty)
        afterUpdate.progressions should be(empty)
        afterUpdate.regressions should be(empty)
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should update all screenshots and results.json non-interactively with --yes and --all") {
      import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
      import java.net.URLEncoder
      import java.nio.file.Files

      Seq("--yes", "--all").foreach { flag =>
        val tempDir = Files.createTempDirectory(s"grinder-auto-yes-test-${flag.stripPrefix("--")}")
        try {
          val baseDir = tempDir.resolve("base")
          val newDir = tempDir.resolve("new")
          val newShots = newDir.resolve("screenshots")
          Files.createDirectories(baseDir)
          Files.createDirectories(newShots)

          val addedId = "dir/added.xht"
          val progressedId = "dir/progressed.xht"
          val regressedId = "dir/regressed.xht"

          val baseJson =
            s"""{
               |  "css21-reftests": {
               |    "results": [
               |      {"id": "$progressedId", "pass": false},
               |      {"id": "$regressedId", "pass": true}
               |    ]
               |  }
               |}""".stripMargin
          val newJson =
            s"""{
               |  "css21-reftests": {
               |    "results": [
               |      {"id": "$progressedId", "pass": true},
               |      {"id": "$regressedId", "pass": false},
               |      {"id": "$addedId", "pass": true}
               |    ]
               |  }
               |}""".stripMargin

          Files.writeString(baseDir.resolve("results.json"), baseJson)
          Files.writeString(newDir.resolve("results.json"), newJson)

          def encName(id: String): String = URLEncoder.encode(id, "UTF-8") + ".png"

          Files.write(newShots.resolve(encName(addedId)), "new-added".getBytes("UTF-8"))
          Files.write(newShots.resolve(encName(progressedId)), "new-prog".getBytes("UTF-8"))
          Files.write(newShots.resolve(encName(regressedId)), "new-reg".getBytes("UTF-8"))

          val outBytes = new ByteArrayOutputStream()
          val outStream = new PrintStream(outBytes, true, "UTF-8")
          try {
            scala.Console.withOut(outStream) {
              scala.Console.withIn(new StringReader("")) {
                UpdateBaseLine.update(Array(newDir.toString, baseDir.toString, flag))
              }
            }
          } finally {
            outStream.close()
          }

          val baseShots = baseDir.resolve("screenshots")
          new String(Files.readAllBytes(baseShots.resolve(encName(addedId))), "UTF-8") should be("new-added")
          new String(Files.readAllBytes(baseShots.resolve(encName(progressedId))), "UTF-8") should be("new-prog")
          new String(Files.readAllBytes(baseShots.resolve(encName(regressedId))), "UTF-8") should be("new-reg")

          val afterUpdate = new BaseLine(newDir.toString, baseDir.toString)
          afterUpdate.newlyAdded should be(empty)
          afterUpdate.progressions should be(empty)
          afterUpdate.regressions should be(empty)
        } finally {
          better.files.File(tempDir).delete()
        }
      }
    }

    it("should show help when UpdateBaseLine.update is called with insufficient arguments or --help") {
      import java.io.{ByteArrayOutputStream, PrintStream}

      Seq(
        Array.empty[String],
        Array("only-one-arg"),
        Array("new-dir", "base-dir", "--help")
      ).foreach { args =>
        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        try {
          scala.Console.withOut(outStream) {
            UpdateBaseLine.update(args)
          }
        } finally {
          outStream.close()
        }
        val output = outBytes.toString("UTF-8")
        output should include("Usage: updateBase <newDir> <baseDir> [--yes|--all]")
        output should include("--yes, --all")
      }
    }

    it("should update newlyAdded and selected changed screenshots for change-tests interactively") {
      import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
      import java.net.URLEncoder
      import java.nio.file.Files

      val tempDir = Files.createTempDirectory("grinder-changetests-update-interactive")
      try {
        val baseDir = tempDir.resolve("changeTests")
        val baseShots = baseDir.resolve("screenshot")
        val newDir = tempDir.resolve("new-run")
        val newShots = newDir.resolve("screenshots")
        Files.createDirectories(baseShots)
        Files.createDirectories(newShots)

        val addedId = "294/test-294.html"
        val changedAcceptId = "layer-test.html"
        val changedSkipId = "testBgSize.html"
        val changedQuitId = "z-after-quit.html"
        val sameId = "same.html"

        def encName(id: String): String = URLEncoder.encode(id, "UTF-8") + ".png"

        Files.write(baseShots.resolve(encName(changedAcceptId)), "old-accept".getBytes("UTF-8"))
        Files.write(baseShots.resolve(encName(changedSkipId)), "old-skip".getBytes("UTF-8"))
        Files.write(baseShots.resolve(encName(changedQuitId)), "old-quit".getBytes("UTF-8"))
        Files.write(baseShots.resolve(encName(sameId)), "old-same".getBytes("UTF-8"))

        Files.write(newShots.resolve(encName(addedId)), "new-added".getBytes("UTF-8"))
        Files.write(newShots.resolve(encName(changedAcceptId)), "new-accept".getBytes("UTF-8"))
        Files.write(newShots.resolve(encName(changedSkipId)), "new-skip".getBytes("UTF-8"))
        Files.write(newShots.resolve(encName(changedQuitId)), "new-quit".getBytes("UTF-8"))
        Files.write(newShots.resolve(encName(sameId)), "new-same".getBytes("UTF-8"))

        val newJson =
          s"""{
             |  "change-tests": {
             |    "results": [
             |      {"id": "$addedId", "change": true},
             |      {"id": "$changedAcceptId", "change": true},
             |      {"id": "$changedSkipId", "change": true},
             |      {"id": "$changedQuitId", "change": true},
             |      {"id": "$sameId", "change": false}
             |    ]
             |  }
             |}""".stripMargin
        Files.writeString(newDir.resolve("results.json"), newJson)

        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        try {
          scala.Console.withOut(outStream) {
            scala.Console.withIn(new StringReader("y\ny\ns\nq\n")) {
              UpdateBaseLine.update(Array(newDir.toString, baseDir.toString))
            }
          }
        } finally {
          outStream.close()
        }

        val output = outBytes.toString("UTF-8")
        output should include("newlyAdded: 1")
        output should include("Changed: 3")
        new String(Files.readAllBytes(baseShots.resolve(encName(addedId))), "UTF-8") should be("new-added")
        new String(Files.readAllBytes(baseShots.resolve(encName(changedAcceptId))), "UTF-8") should be("new-accept")
        new String(Files.readAllBytes(baseShots.resolve(encName(changedSkipId))), "UTF-8") should be("old-skip")
        new String(Files.readAllBytes(baseShots.resolve(encName(changedQuitId))), "UTF-8") should be("old-quit")
        new String(Files.readAllBytes(baseShots.resolve(encName(sameId))), "UTF-8") should be("old-same")
      } finally {
        better.files.File(tempDir).delete()
      }
    }

    it("should update all change-tests screenshots non-interactively with --yes and --all") {
      import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
      import java.net.URLEncoder
      import java.nio.file.Files

      Seq(("--yes", false), ("--all", true)).foreach { case (flag, passScreenshotDirDirectly) =>
        val tempDir = Files.createTempDirectory(s"grinder-changetests-auto-${flag.stripPrefix("--")}")
        try {
          val baseDir = tempDir.resolve("changeTests")
          val baseShots = baseDir.resolve("screenshot")
          val newDir = tempDir.resolve("new-run")
          val newShots = newDir.resolve("screenshots")
          Files.createDirectories(baseShots)
          Files.createDirectories(newShots)

          val addedId = "nested/added.html"
          val changedId = "modified.html"
          val sameId = "unchanged.html"

          def encName(id: String): String = URLEncoder.encode(id, "UTF-8") + ".png"

          Files.write(baseShots.resolve(encName(changedId)), "old-mod".getBytes("UTF-8"))
          Files.write(baseShots.resolve(encName(sameId)), "old-same".getBytes("UTF-8"))

          Files.write(newShots.resolve(encName(addedId)), "new-added".getBytes("UTF-8"))
          Files.write(newShots.resolve(encName(changedId)), "new-mod".getBytes("UTF-8"))
          Files.write(newShots.resolve(encName(sameId)), "new-same".getBytes("UTF-8"))

          val newJson =
            s"""{
               |  "change-tests": {
               |    "results": [
               |      {"id": "$addedId", "change": true},
               |      {"id": "$changedId", "change": true},
               |      {"id": "$sameId", "change": false}
               |    ]
               |  }
               |}""".stripMargin
          Files.writeString(newDir.resolve("results.json"), newJson)

          val targetArg = if (passScreenshotDirDirectly) baseShots.toString else baseDir.toString
          val outBytes = new ByteArrayOutputStream()
          val outStream = new PrintStream(outBytes, true, "UTF-8")
          try {
            scala.Console.withOut(outStream) {
              scala.Console.withIn(new StringReader("")) {
                UpdateBaseLine.update(Array(newDir.toString, targetArg, flag))
              }
            }
          } finally {
            outStream.close()
          }

          new String(Files.readAllBytes(baseShots.resolve(encName(addedId))), "UTF-8") should be("new-added")
          new String(Files.readAllBytes(baseShots.resolve(encName(changedId))), "UTF-8") should be("new-mod")
          new String(Files.readAllBytes(baseShots.resolve(encName(sameId))), "UTF-8") should be("old-same")
        } finally {
          better.files.File(tempDir).delete()
        }
      }
    }
  }

  describe("FileUtils") {
    it("should write bytes only when the file does not exist or its content differs") {
      val tempDir = java.nio.file.Files.createTempDirectory("grinder-fileutils-test")
      try {
        val target = tempDir.resolve("sample.bin")
        val initialBytes = Array[Byte](1, 2, 3, 4, 5)
        FileUtils.writeFile(target.toString, initialBytes)
        java.nio.file.Files.readAllBytes(target) should be(initialBytes)

        val oldTime = java.nio.file.attribute.FileTime.fromMillis(1000000L)
        java.nio.file.Files.setLastModifiedTime(target, oldTime)
        FileUtils.writeFile(target.toString, initialBytes.clone())
        java.nio.file.Files.getLastModifiedTime(target) should be(oldTime)
        java.nio.file.Files.readAllBytes(target) should be(initialBytes)

        val sameLengthDifferentBytes = Array[Byte](1, 2, 3, 4, 9)
        FileUtils.writeFile(target.toString, sameLengthDifferentBytes)
        java.nio.file.Files.readAllBytes(target) should be(sameLengthDifferentBytes)
        java.nio.file.Files.getLastModifiedTime(target).toMillis should be > oldTime.toMillis

        val updatedBytes = Array[Byte](9, 8, 7)
        FileUtils.writeFile(target.toString, updatedBytes)
        java.nio.file.Files.readAllBytes(target) should be(updatedBytes)
      } finally {
        better.files.File(tempDir).delete()
      }
    }
  }

  describe("CLI help") {
    def captureStdout(block: => Unit): String = {
      import java.io.{ByteArrayOutputStream, PrintStream}
      val outBytes = new ByteArrayOutputStream()
      val outStream = new PrintStream(outBytes, true, "UTF-8")
      try {
        scala.Console.withOut(outStream) {
          block
        }
      } finally {
        outStream.close()
      }
      outBytes.toString("UTF-8")
    }

    it("should list all commands and options in Boot.printHelp and Boot.main(--help)") {
      Seq(
        captureStdout(Boot.printHelp()),
        captureStdout(Boot.main(Array("--help")))
      ).foreach { output =>
        output should include("prepare")
        output should include("compare")
        output should include("checkChange")
        output should include("checkBase")
        output should include("updateBase")
        output should include("benchmark")
        output should include("--hrefFilter")
        output should include("--nameFilter")
        output should include("--failureScale")
        output should include("--queue-size")
        output should include("--windows")
        output should include("--keepAlive")
        output should include("--changeTestsDir")
        output should include("--failOnChange")
        output should include("--quitOnRegress")
        output should include("--quitOnChange")
      }
    }

    it("should show command-specific help when no args or --help are passed") {
      val prepareHelp = captureStdout(Boot.main(Array("prepare", "--help")))
      prepareHelp should include("Usage: prepare")
      prepareHelp should include("--inputDir")

      Seq(Array.empty[String], Array("--help")).foreach { args =>
        val compareOut = captureStdout(Boot.compare(args))
        compareOut should include("Usage: compare")
        compareOut should include("--hrefFilter")
        compareOut should include("--failureScale")
        compareOut should include("--queue-size")
        compareOut should include("--windows")
        compareOut should include("--keepAlive")
        compareOut should include("--quitOnRegress")

        val checkChangeOut = captureStdout(Boot.checkChange(args))
        checkChangeOut should include("Usage: checkChange")
        checkChangeOut should include("--changeTestsDir")
        checkChangeOut should include("--nameFilter")
        checkChangeOut should include("--failureScale")
        checkChangeOut should include("--queue-size")
        checkChangeOut should include("--windows")
        checkChangeOut should include("--keepAlive")
        checkChangeOut should include("--quitOnChange")
        checkChangeOut should include("--failOnChange")

        val benchmarkOut = captureStdout(Boot.benchmark(args))
        benchmarkOut should include("Usage: benchmark")
        benchmarkOut should include("--key=<key>")

        val checkBaseOut = captureStdout(CheckBaseLine.check(args))
        checkBaseOut should include("Usage: checkBase")
      }
    }
  }

  describe("Concurrent Compare Pipeline") {
    import java.awt.image.BufferedImage
    import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
    import java.net.URLEncoder
    import java.nio.file.{Files, Path, StandardCopyOption}
    import java.util.Collections
    import java.util.concurrent.{CountDownLatch, TimeUnit}
    import javax.imageio.ImageIO
    import org.openqa.selenium.{By, Cookie, Dimension, OutputType, Point, TakesScreenshot, WebDriver, WebElement}
    import org.openqa.selenium.logging.Logs
    import scala.jdk.CollectionConverters._

    def makePngBytes(argb: Int): Array[Byte] = {
      val img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
      for (y <- 0 until 8; x <- 0 until 8) {
        img.setRGB(x, y, argb)
      }
      val baos = new ByteArrayOutputStream()
      ImageIO.write(img, "png", baos)
      baos.toByteArray
    }

    def createStubDriver(
      onNavigate: String => Unit = _ => (),
      onScreenshot: String => Array[Byte] = _ => makePngBytes(0xff00ff00)
    ): WebDriver & TakesScreenshot = {
      new WebDriver with TakesScreenshot {
        @volatile private var currentUrl: String = ""

        private val stubWindow = new WebDriver.Window {
          def getPosition(): Point = new Point(0, 0)
          def getSize(): Dimension = new Dimension(800, 800)
          def maximize(): Unit = ()
          def fullscreen(): Unit = ()
          def setPosition(p: Point): Unit = ()
          def setSize(d: Dimension): Unit = ()
        }
        private val stubTimeouts = new WebDriver.Timeouts {
          def implicitlyWait(time: Long, unit: TimeUnit): WebDriver.Timeouts = this
          def pageLoadTimeout(time: Long, unit: TimeUnit): WebDriver.Timeouts = this
          def setScriptTimeout(time: Long, unit: TimeUnit): WebDriver.Timeouts = this
        }
        private val stubOptions = new WebDriver.Options {
          def addCookie(c: Cookie): Unit = ()
          def deleteAllCookies(): Unit = ()
          def deleteCookie(c: Cookie): Unit = ()
          def deleteCookieNamed(n: String): Unit = ()
          def getCookieNamed(n: String): Cookie = null
          def getCookies(): java.util.Set[Cookie] = Collections.emptySet()
          def ime(): WebDriver.ImeHandler = null
          def logs(): Logs = null
          def timeouts(): WebDriver.Timeouts = stubTimeouts
          def window(): WebDriver.Window = stubWindow
        }
        private val stubNavigation = new WebDriver.Navigation {
          def back(): Unit = ()
          def forward(): Unit = ()
          def refresh(): Unit = ()
          def to(url: java.net.URL): Unit = to(url.toExternalForm)
          def to(url: String): Unit = {
            currentUrl = url
            onNavigate(url)
          }
        }
        def close(): Unit = ()
        def findElement(by: By): WebElement = null
        def findElements(by: By): java.util.List[WebElement] = Collections.emptyList()
        def get(url: String): Unit = ()
        def getCurrentUrl(): String = currentUrl
        def getPageSource(): String = ""
        def getTitle(): String = ""
        def getWindowHandle(): String = ""
        def getWindowHandles(): java.util.Set[String] = Collections.emptySet()
        def manage(): WebDriver.Options = stubOptions
        def navigate(): WebDriver.Navigation = stubNavigation
        def quit(): Unit = ()
        def switchTo(): WebDriver.TargetLocator = null
        def getScreenshotAs[T](ot: OutputType[T]): T = ot.convertFromPngBytes(onScreenshot(currentUrl))
      }
    }

    def withTestEnv(testPairs: Seq[(String, String)])(body: (Path, File) => Unit): Unit = {
      val tempReportDir = Files.createTempDirectory("grinder-concurrent-test")
      val dataDir = new File(s"${Boot.UserDir}/data")
      val testCasesFile = new File(dataDir, "test-cases.xml")
      val resultsJsonFile = new File(dataDir, "results.json")
      val pauseFile = new File(Pause.pauseFileLocation)

      val testCasesBackup: Option[Path] = Option.when(testCasesFile.exists()) {
        val backup = Files.createTempFile("grinder-testcases-backup", ".xml")
        Files.copy(testCasesFile.toPath, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
      }
      val resultsBackup: Option[Path] = Option.when(resultsJsonFile.exists()) {
        val backup = Files.createTempFile("grinder-results-backup", ".json")
        Files.copy(resultsJsonFile.toPath, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
      }
      val pauseBackup: Option[Path] = Option.when(pauseFile.exists()) {
        val backup = Files.createTempFile("grinder-pause-backup", ".tmp")
        Files.move(pauseFile.toPath, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
      }

      try {
        dataDir.mkdirs()
        val xml =
          <tests>
            {testPairs.map { case (testHref, refHref) =>
              <test id={testHref}>
                <test-title>{testHref}</test-title>
                <test-href>{testHref}</test-href>
                <reference-value>=</reference-value>
                <reference-href>{refHref}</reference-href>
              </test>
            }}
          </tests>
        scala.xml.XML.save(testCasesFile.getAbsolutePath, xml, enc = "utf-8")
        GrinderUtil.clearRefCache()
        body(tempReportDir, pauseFile)
      } finally {
        GrinderUtil.clearRefCache()
        pauseFile.delete()
        pauseBackup.foreach { backup =>
          Files.move(backup, pauseFile.toPath, StandardCopyOption.REPLACE_EXISTING)
        }
        testCasesBackup match {
          case Some(backup) => Files.move(backup, testCasesFile.toPath, StandardCopyOption.REPLACE_EXISTING)
          case None => testCasesFile.delete()
        }
        resultsBackup match {
          case Some(backup) => Files.move(backup, resultsJsonFile.toPath, StandardCopyOption.REPLACE_EXISTING)
          case None => resultsJsonFile.delete()
        }
        better.files.File(tempReportDir).delete()
      }
    }

    it("should parse --queue-size with default 4, no alias, and validate positive integers") {
      new Grinder(Seq("gngr", "test-key"), Map.empty).queueSize should be(4)
      new Grinder(Seq("gngr", "test-key"), Map("queue-size" -> "12")).queueSize should be(12)
      new Grinder(Seq("gngr", "test-key"), Map("queue-size" -> " 7 ")).queueSize should be(7)
      new Grinder(Seq("gngr", "test-key"), Map("queueSize" -> "10")).queueSize should be(4)

      Seq("", "   ", "0", "-3", "abc").foreach { invalid =>
        val ex = intercept[InvalidConfigurationException] {
          new Grinder(Seq("gngr", "test-key"), Map("queue-size" -> invalid))
        }
        ex.getMessage should include("--queue-size")
      }
    }

    it("should enforce bounded queue capacity and FIFO ordering in CompareCoordinator") {
      val coordinator = new CompareCoordinator[Int](capacity = 2)
      val allowConsumerStart = new CountDownLatch(1)
      val producerDone = new CountDownLatch(1)
      val enqueuedThree = new CountDownLatch(1)
      @volatile var consumed = Seq.empty[Int]

      val consumer = new Thread(() => {
        allowConsumerStart.await(5, TimeUnit.SECONDS)
        var continue = true
        while (continue) {
          coordinator.dequeueOrPause(() => false) match {
            case Some(v) => consumed = consumed :+ v
            case None => continue = false
          }
        }
        coordinator.markComparatorDone()
      })
      val producer = new Thread(() => {
        coordinator.enqueue(1) should be(true)
        coordinator.enqueue(2) should be(true)
        coordinator.enqueue(3) should be(true)
        enqueuedThree.countDown()
        coordinator.markFetcherDone()
        producerDone.countDown()
      })

      consumer.start()
      producer.start()

      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (coordinator.currentQueueSize < 2 && System.nanoTime() < deadline) {
        Thread.sleep(10)
      }
      coordinator.currentQueueSize should be(2)
      enqueuedThree.await(150, TimeUnit.MILLISECONDS) should be(false)

      allowConsumerStart.countDown()
      enqueuedThree.await(5, TimeUnit.SECONDS) should be(true)
      producerDone.await(5, TimeUnit.SECONDS) should be(true)
      consumer.join(5000)
      producer.join(5000)
      consumed should be(Seq(1, 2, 3))
    }

    it("should offload PNG disk writes to comparator and handle shared references") {
      val pairs = Seq(
        ("t1.xht", "shared-ref.xht"),
        ("t2.xht", "shared-ref.xht"),
        ("t3.xht", "shared-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, _) =>
        val greenBytes = makePngBytes(0xff00ff00)
        @volatile var screenshotThreads = Set.empty[String]
        @volatile var refFetchCount = 0
        @volatile var filesExistedOnFetcher = false

        var grinderRef: Grinder = null
        val stubDriver = createStubDriver(
          onNavigate = url => {
            if (url.endsWith("/shared-ref.xht")) {
              refFetchCount += 1
            }
          },
          onScreenshot = url => {
            screenshotThreads += Thread.currentThread().getName
            val href = url.substring(url.lastIndexOf('/') + 1)
            val pngPath = grinderRef.reportRunPaths.screenshotsDir.resolve(URLEncoder.encode(href, "UTF-8") + ".png")
            if (Files.exists(pngPath)) {
              filesExistedOnFetcher = true
            }
            greenBytes
          }
        )

        grinderRef = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "queue-size" -> "2")
        ) {
          override lazy val driver: WebDriver & TakesScreenshot = stubDriver
        }

        grinderRef.run()

        screenshotThreads should be(Set("grinder-fetcher"))
        filesExistedOnFetcher should be(false)
        refFetchCount should be(1)

        val shotsDir = grinderRef.reportRunPaths.screenshotsDir
        Seq("t1.xht", "t2.xht", "t3.xht", "shared-ref.xht").foreach { href =>
          val p = shotsDir.resolve(URLEncoder.encode(href, "UTF-8") + ".png")
          Files.exists(p) should be(true)
        }

        val results = ResultParser.getResults(grinderRef.reportRunPaths.runDir)
        results.length should be(3)
        results.forall(_.pass) should be(true)
      }
    }

    it("should print Pausing..., drain queued comparisons, pause, and resume on c") {
      val pairs = Seq(
        ("p1.xht", "p1-ref.xht"),
        ("p2.xht", "p2-ref.xht"),
        ("p3.xht", "p3-ref.xht"),
        ("p4.xht", "p4-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, pauseFile) =>
        val greenBytes = makePngBytes(0xff00ff00)
        @volatile var testPageFetches = 0

        val stubDriver = createStubDriver(
          onNavigate = url => {
            if (!url.endsWith("-ref.xht")) {
              testPageFetches += 1
              if (testPageFetches == 2 && !pauseFile.exists()) {
                pauseFile.createNewFile()
              }
            } else if (testPageFetches == 2) {
              Thread.sleep(60)
            }
          },
          onScreenshot = _ => greenBytes
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "queue-size" -> "2")
        ) {
          override lazy val driver: WebDriver & TakesScreenshot = stubDriver
        }

        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet

        try {
          scala.Console.withOut(outStream) {
            scala.Console.withIn(new StringReader("c\n")) {
              grinder.run()
            }
          }
        } finally {
          outStream.close()
        }

        val output = outBytes.toString("UTF-8")
        val pausingIdx = output.indexOf("Pausing...")
        val pausedIdx = output.indexOf("Paused, stats written")
        val continuingIdx = output.indexOf("Continuing")
        pausingIdx should be >= 0
        pausedIdx should be > pausingIdx
        continuingIdx should be > pausedIdx
        output.substring(pausingIdx, pausedIdx) should include("Passes      : 2")

        val results = ResultParser.getResults(grinder.reportRunPaths.runDir)
        results.length should be(4)
        results.forall(_.pass) should be(true)

        val liveNonDaemonSpawned = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemonSpawned should be(empty)
      }
    }

    it("should stop promptly on --quitOnRegress even when bounded queue fills") {
      val pairs = Seq(
        ("r1.xht", "r1-ref.xht"),
        ("r2.xht", "r2-ref.xht"),
        ("r3.xht", "r3-ref.xht"),
        ("r4.xht", "r4-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, _) =>
        val baseDir = tempReportDir.resolve("baseline")
        Files.createDirectories(baseDir)
        val baseJson =
          """{
            |  "css21-reftests": {
            |    "results": [
            |      {"id": "r1.xht", "pass": true},
            |      {"id": "r2.xht", "pass": true},
            |      {"id": "r3.xht", "pass": true},
            |      {"id": "r4.xht", "pass": true}
            |    ]
            |  }
            |}""".stripMargin
        Files.writeString(baseDir.resolve("results.json"), baseJson)

        val redBytes = makePngBytes(0xffff0000)
        val greenBytes = makePngBytes(0xff00ff00)
        val stubDriver = createStubDriver(
          onScreenshot = url => if (url.endsWith("-ref.xht")) greenBytes else redBytes
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map(
            "reportDir" -> tempReportDir.toString,
            "baseLine" -> baseDir.toString,
            "queue-size" -> "1",
            "quitOnRegress" -> ""
          )
        ) {
          override lazy val driver: WebDriver & TakesScreenshot = stubDriver
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        intercept[QuitRequestedException] {
          grinder.run()
        }

        val results = ResultParser.getResults(grinder.reportRunPaths.runDir)
        results should not be empty
        results.length should be < 4
        results.exists(!_.pass) should be(true)

        val liveNonDaemonSpawned = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemonSpawned should be(empty)
      }
    }

    it("should propagate worker exceptions cleanly without leaking threads") {
      val pairs = Seq(
        ("e1.xht", "e1-ref.xht"),
        ("e2.xht", "e2-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, _) =>
        val stubDriver = createStubDriver(
          onNavigate = _ => throw new RuntimeException("boom")
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "queue-size" -> "2")
        ) {
          override lazy val driver: WebDriver & TakesScreenshot = stubDriver
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        val ex = intercept[RuntimeException] {
          grinder.run()
        }
        ex.getMessage should be("boom")

        val liveNonDaemonSpawned = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemonSpawned should be(empty)
      }
    }

    it("should record failure and continue when screenshot capture throws WebDriverException") {
      import org.openqa.selenium.WebDriverException

      val pairs = Seq(
        ("fail-test.xht", "fail-test-ref.xht"),
        ("fail-both.xht", "fail-both-ref.xht"),
        ("ok.xht", "ok-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, _) =>
        val greenBytes = makePngBytes(0xff00ff00)
        val stubDriver = createStubDriver(
          onScreenshot = url => {
            val href = url.substring(url.lastIndexOf('/') + 1)
            if (href == "fail-test.xht" || href == "fail-both.xht" || href == "fail-both-ref.xht") {
              throw new WebDriverException(s"Failed to capture screenshot for $href")
            }
            greenBytes
          }
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "queue-size" -> "2")
        ) {
          override lazy val driver: WebDriver & TakesScreenshot = stubDriver
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        grinder.run()

        val results = ResultParser.getResults(grinder.reportRunPaths.runDir).map(r => r.id -> r.pass).toMap
        results should be(Map(
          "fail-test.xht" -> false,
          "fail-both.xht" -> false,
          "ok.xht" -> true
        ))

        val shotsDir = grinder.reportRunPaths.screenshotsDir
        Seq("fail-test.xht", "fail-both.xht", "fail-both-ref.xht").foreach { href =>
          Files.exists(shotsDir.resolve(URLEncoder.encode(href, "UTF-8") + ".png")) should be(false)
        }
        Seq("fail-test-ref.xht", "ok.xht", "ok-ref.xht").foreach { href =>
          Files.exists(shotsDir.resolve(URLEncoder.encode(href, "UTF-8") + ".png")) should be(true)
        }

        val liveNonDaemonSpawned = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemonSpawned should be(empty)
      }
    }
  }

  describe("GngrClient") {
    import java.io.{BufferedReader, DataOutputStream, InputStreamReader}
    import java.net.{InetAddress, ServerSocket, Socket, SocketTimeoutException}
    import java.nio.charset.StandardCharsets
    import java.nio.file.Files
    import java.security.MessageDigest
    import java.util.Base64
    import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, Executors, TimeUnit}
    import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
    import scala.jdk.CollectionConverters._

    def writePortDat(profileDir: File, port: Int): Unit = {
      val portFile = new File(profileDir, "port.dat")
      val out = new DataOutputStream(Files.newOutputStream(portFile.toPath))
      try {
        out.writeInt(port)
      } finally {
        out.close()
      }
    }

    def readLineUtf8(in: java.io.InputStream): String = {
      val buf = new java.io.ByteArrayOutputStream()
      var b = in.read()
      while (b != -1 && b != '\n') {
        buf.write(b)
        b = in.read()
      }
      if (b == -1 && buf.size() == 0) {
        null
      } else {
        val bytes = buf.toByteArray
        val len = if (bytes.length > 0 && bytes(bytes.length - 1) == '\r') bytes.length - 1 else bytes.length
        new String(bytes, 0, len, StandardCharsets.UTF_8)
      }
    }

    def readExactAck(in: java.io.InputStream): Option[String] = {
      val b1 = in.read()
      if (b1 == -1) {
        None
      } else {
        val b2 = in.read()
        if (b2 == -1) Some(new String(Array(b1.toByte), StandardCharsets.UTF_8))
        else Some(new String(Array(b1.toByte, b2.toByte), StandardCharsets.UTF_8))
      }
    }

    it("should authenticate once, allocate windows, run commands in parallel across windows, and shut down cleanly") {
      val tempDir = Files.createTempDirectory("grinder-client-protocol-test").toFile
      val loopback = InetAddress.getByAddress(Array[Byte](127, 0, 0, 1))
      val controlServer = new ServerSocket(0, 4, loopback)
      val sessionServer = new ServerSocket(0, 16, loopback)
      controlServer.setSoTimeout(5000)
      sessionServer.setSoTimeout(5000)

      val authKey = "secret-test-key"
      val reusePort = controlServer.getLocalPort
      val expectedDigest = MessageDigest.getInstance("SHA-256").digest((authKey + reusePort).getBytes(StandardCharsets.UTF_8))
      val expectedPasskey = Base64.getEncoder.encodeToString(expectedDigest)

      val handshakeCount = new AtomicInteger(0)
      @volatile var receivedPasskey: String = null
      @volatile var handshakeAck: Option[String] = None
      @volatile var controlError: Option[Throwable] = None

      val nextWindowId = new AtomicInteger(1)
      val failNextNewWindow = new AtomicBoolean(false)
      val recordedCommands = new CopyOnWriteArrayList[(String, Option[String])]()
      val parallelNavBarrier = new CountDownLatch(2)
      val parallelNavReachedBoth = new AtomicBoolean(false)
      val quitSeen = new CountDownLatch(1)
      val serverStopping = new AtomicBoolean(false)
      val pool = Executors.newCachedThreadPool()

      val controlThread = new Thread(() => {
        try {
          val sock = controlServer.accept()
          try {
            sock.setSoTimeout(5000)
            val in = sock.getInputStream
            val line = readLineUtf8(in)
            receivedPasskey = line.stripPrefix("GRINDER ")
            handshakeCount.incrementAndGet()
            val dos = new DataOutputStream(sock.getOutputStream)
            dos.writeInt(sessionServer.getLocalPort)
            dos.flush()
            handshakeAck = readExactAck(in)
          } finally {
            sock.close()
          }
        } catch {
          case t: Throwable => controlError = Some(t)
        }
      })
      controlThread.setDaemon(true)
      controlThread.start()

      val sessionError = new CopyOnWriteArrayList[Throwable]()
      val sessionAcceptThread = new Thread(() => {
        while (!serverStopping.get()) {
          try {
            val sock = sessionServer.accept()
            pool.submit(new Runnable {
              def run(): Unit = {
                try {
                  sock.setSoTimeout(5000)
                  val in = sock.getInputStream
                  val cmd = readLineUtf8(in)
                  val dos = new DataOutputStream(sock.getOutputStream)
                  cmd match {
                    case "NEW_WINDOW" =>
                      if (failNextNewWindow.getAndSet(false)) {
                        dos.writeInt(-1)
                        dos.flush()
                        val ack = readExactAck(in)
                        recordedCommands.add((cmd, ack))
                      } else {
                        val id = nextWindowId.getAndIncrement()
                        dos.writeInt(id)
                        dos.flush()
                        val ack = readExactAck(in)
                        recordedCommands.add((cmd, ack))
                      }
                    case c if c.startsWith("WIN ") && c.contains(" TO ") =>
                      if (c.contains("/parallel-")) {
                        parallelNavBarrier.countDown()
                        if (parallelNavBarrier.await(3, TimeUnit.SECONDS)) {
                          parallelNavReachedBoth.set(true)
                        }
                      }
                      val status = if (c.contains("/bad-url")) 1 else 0
                      dos.writeInt(status)
                      dos.flush()
                      val ack = readExactAck(in)
                      recordedCommands.add((cmd, ack))
                    case c if c.startsWith("WIN ") && c.contains(" SET_SIZE ") =>
                      val status = if (c.startsWith("WIN 99 ")) 1 else 0
                      dos.writeInt(status)
                      dos.flush()
                      val ack = readExactAck(in)
                      recordedCommands.add((cmd, ack))
                    case c if c.startsWith("WIN ") && c.endsWith(" SCREENSHOT") =>
                      val winId = c.split(" ")(1)
                      val payload = s"png-for-win-$winId".getBytes(StandardCharsets.UTF_8)
                      dos.writeInt(payload.length)
                      dos.write(payload)
                      dos.flush()
                      val ack = readExactAck(in)
                      recordedCommands.add((cmd, ack))
                    case c if c.startsWith("WIN ") && c.endsWith(" CLOSE") =>
                      dos.writeInt(0)
                      dos.flush()
                      val ack = readExactAck(in)
                      recordedCommands.add((cmd, ack))
                    case "CLOSE" =>
                      val ack = readExactAck(in)
                      recordedCommands.add((cmd, ack))
                    case "QUIT" =>
                      val ack = readExactAck(in)
                      recordedCommands.add((cmd, ack))
                      quitSeen.countDown()
                    case other =>
                      dos.writeInt(1)
                      dos.flush()
                      val ack = readExactAck(in)
                      recordedCommands.add((other, ack))
                  }
                } catch {
                  case t: Throwable => sessionError.add(t)
                } finally {
                  sock.close()
                }
              }
            })
          } catch {
            case _: Throwable if serverStopping.get() =>
            case t: Throwable => sessionError.add(t)
          }
        }
      })
      sessionAcceptThread.setDaemon(true)
      sessionAcceptThread.start()

      try {
        writePortDat(tempDir, reusePort)
        val client = new GngrClient(authKey, tempDir)
        controlThread.join(5000)
        controlThread.isAlive should be(false)
        handshakeCount.get() should be(1)
        receivedPasskey should be(expectedPasskey)
        handshakeAck should be(Some("\r\n"))

        val w0 = client.defaultWindow
        val w1 = client.newWindow()
        val w2 = client.newWindow()
        w0.windowId should be(0)
        w1.windowId should be(1)
        w2.windowId should be(2)

        failNextNewWindow.set(true)
        intercept[GngrCommandException] {
          client.newWindow()
        }

        val errSetSize = intercept[GngrCommandException] {
          client.setSize(99, 800, 600)
        }
        errSetSize.getMessage should include("status 1")

        val errNav = intercept[GngrCommandException] {
          w1.navigateTo("http://localhost:8000/bad-url")
        }
        errNav.getMessage should include("status 1")

        val f1 = pool.submit(new java.util.concurrent.Callable[(String, Array[Byte])] {
          def call(): (String, Array[Byte]) = {
            w1.setSize(800, 600)
            w1.navigateTo("http://localhost:8000/parallel-1")
            (w1.id, w1.screenshot())
          }
        })
        val f2 = pool.submit(new java.util.concurrent.Callable[(String, Array[Byte])] {
          def call(): (String, Array[Byte]) = {
            w2.setSize(800, 600)
            w2.navigateTo("http://localhost:8000/parallel-2")
            (w2.id, w2.screenshot())
          }
        })

        val r1 = f1.get(5, TimeUnit.SECONDS)
        val r2 = f2.get(5, TimeUnit.SECONDS)
        parallelNavReachedBoth.get() should be(true)
        new String(r1._2, StandardCharsets.UTF_8) should be("png-for-win-1")
        new String(r2._2, StandardCharsets.UTF_8) should be("png-for-win-2")

        // close() and quit() must be idempotent
        w1.close()
        w1.close()
        w2.close()
        client.quit()
        client.quit()
        quitSeen.await(5, TimeUnit.SECONDS) should be(true)

        serverStopping.set(true)
        sessionServer.close()
        sessionAcceptThread.join(5000)
        pool.shutdown()
        pool.awaitTermination(5, TimeUnit.SECONDS) should be(true)

        val cmds = recordedCommands.asScala.toSeq
        cmds.count(_._1 == "WIN 1 CLOSE") should be(1)
        cmds.count(_._1 == "WIN 2 CLOSE") should be(1)
        cmds.count(_._1 == "QUIT") should be(1)
        cmds.find(_._1 == "QUIT").get._2 should be(None)
        cmds.filter(_._1 == "NEW_WINDOW").map(_._2) should be(Seq(Some("\r\n"), Some("\r\n"), None))
        cmds.find(_._1 == "WIN 99 SET_SIZE 800 600").get._2 should be(Some("\r\n"))
        cmds.find(_._1 == "WIN 1 TO http://localhost:8000/bad-url").get._2 should be(Some("\r\n"))

        controlError should be(None)
        sessionError.asScala should be(empty)
      } finally {
        serverStopping.set(true)
        controlServer.close()
        sessionServer.close()
        pool.shutdownNow()
        better.files.File(tempDir.toPath).delete()
      }
    }

    it("should enforce socket read timeout on stalled responses") {
      val tempDir = Files.createTempDirectory("grinder-client-timeout-test").toFile
      val loopback = InetAddress.getByAddress(Array[Byte](127, 0, 0, 1))
      val controlServer = new ServerSocket(0, 1, loopback)
      val sessionServer = new ServerSocket(0, 1, loopback)
      controlServer.setSoTimeout(5000)
      sessionServer.setSoTimeout(5000)

      val releaseStall = new CountDownLatch(1)
      val controlThread = new Thread(() => {
        val sock = controlServer.accept()
        try {
          val reader = new BufferedReader(new InputStreamReader(sock.getInputStream, StandardCharsets.UTF_8))
          reader.readLine()
          val dos = new DataOutputStream(sock.getOutputStream)
          dos.writeInt(sessionServer.getLocalPort)
          dos.flush()
          sock.getInputStream.read()
          ()
        } finally {
          sock.close()
        }
      })
      val sessionThread = new Thread(() => {
        val sock = sessionServer.accept()
        try {
          val reader = new BufferedReader(new InputStreamReader(sock.getInputStream, StandardCharsets.UTF_8))
          reader.readLine()
          releaseStall.await(5, TimeUnit.SECONDS)
          ()
        } finally {
          sock.close()
        }
      })
      controlThread.setDaemon(true)
      sessionThread.setDaemon(true)
      controlThread.start()
      sessionThread.start()

      try {
        writePortDat(tempDir, controlServer.getLocalPort)
        val client = new GngrClient("k", Some(tempDir), connectTimeoutMs = 1000, readTimeoutMs = 150)
        intercept[SocketTimeoutException] {
          client.defaultWindow.navigateTo("http://localhost:8000/slow")
        }
      } finally {
        releaseStall.countDown()
        controlServer.close()
        sessionServer.close()
        controlThread.join(5000)
        sessionThread.join(5000)
        better.files.File(tempDir.toPath).delete()
      }
    }
  }

  describe("Windows Option Parsing") {
    it("should parse --windows with default 1, validate positive integers, and reject > 1 for firefox") {
      new Grinder(Seq("gngr", "test-key"), Map.empty).windows should be(1)
      new Grinder(Seq("gngr", "test-key"), Map("windows" -> "4")).windows should be(4)
      new Grinder(Seq("gngr", "test-key"), Map("windows" -> " 3 ")).windows should be(3)
      new Grinder(Seq("firefox"), Map.empty).windows should be(1)
      new Grinder(Seq("firefox"), Map("windows" -> "1")).windows should be(1)

      new ChangeChecker(Seq("gngr", "test-key"), Map.empty).windows should be(1)
      new ChangeChecker(Seq("gngr", "test-key"), Map("windows" -> "2")).windows should be(2)

      Seq("", "   ", "0", "-2", "abc").foreach { invalid =>
        val ex1 = intercept[InvalidConfigurationException] {
          new Grinder(Seq("gngr", "test-key"), Map("windows" -> invalid))
        }
        ex1.getMessage should include("--windows")

        val ex2 = intercept[InvalidConfigurationException] {
          new ChangeChecker(Seq("gngr", "test-key"), Map("windows" -> invalid))
        }
        ex2.getMessage should include("--windows")
      }

      val ffEx1 = intercept[InvalidConfigurationException] {
        new Grinder(Seq("firefox"), Map("windows" -> "2"))
      }
      ffEx1.getMessage should include("gngr")

      val ffEx2 = intercept[InvalidConfigurationException] {
        new ChangeChecker(Seq("firefox"), Map("windows" -> "2"))
      }
      ffEx2.getMessage should include("gngr")
    }
  }

  describe("KeepAlive Option Parsing") {
    it("should allow --keepAlive and --keep-alive for gngr and reject them for firefox") {
      new Grinder(Seq("gngr", "test-key"), Map.empty).keepAlive should be(false)
      new Grinder(Seq("gngr", "test-key"), Map("keepAlive" -> "")).keepAlive should be(true)
      new Grinder(Seq("gngr", "test-key"), Map("keep-alive" -> "")).keepAlive should be(true)

      new ChangeChecker(Seq("gngr", "test-key"), Map.empty).keepAlive should be(false)
      new ChangeChecker(Seq("gngr", "test-key"), Map("keepAlive" -> "")).keepAlive should be(true)
      new ChangeChecker(Seq("gngr", "test-key"), Map("keep-alive" -> "")).keepAlive should be(true)

      val ffEx1 = intercept[InvalidConfigurationException] {
        new Grinder(Seq("firefox"), Map("keepAlive" -> ""))
      }
      ffEx1.getMessage should include("--keepAlive")

      val ffEx2 = intercept[InvalidConfigurationException] {
        new ChangeChecker(Seq("firefox"), Map("keep-alive" -> ""))
      }
      ffEx2.getMessage should include("--keepAlive")
    }
  }

  describe("Multi-Window Grinder Pipeline") {
    import java.awt.image.BufferedImage
    import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
    import java.net.URLEncoder
    import java.nio.file.{Files, Path, StandardCopyOption}
    import java.util.Collections
    import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, TimeUnit}
    import java.util.concurrent.atomic.AtomicInteger
    import javax.imageio.ImageIO
    import scala.jdk.CollectionConverters._

    def makePngBytes(argb: Int): Array[Byte] = {
      val img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
      for (y <- 0 until 8; x <- 0 until 8) {
        img.setRGB(x, y, argb)
      }
      val baos = new ByteArrayOutputStream()
      ImageIO.write(img, "png", baos)
      baos.toByteArray
    }

    def withTestEnv(testPairs: Seq[(String, String)])(body: (Path, File) => Unit): Unit = {
      val tempReportDir = Files.createTempDirectory("grinder-mw-test")
      val dataDir = new File(s"${Boot.UserDir}/data")
      val testCasesFile = new File(dataDir, "test-cases.xml")
      val resultsJsonFile = new File(dataDir, "results.json")
      val pauseFile = new File(Pause.pauseFileLocation)

      val testCasesBackup: Option[Path] = Option.when(testCasesFile.exists()) {
        val backup = Files.createTempFile("grinder-testcases-backup", ".xml")
        Files.copy(testCasesFile.toPath, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
      }
      val resultsBackup: Option[Path] = Option.when(resultsJsonFile.exists()) {
        val backup = Files.createTempFile("grinder-results-backup", ".json")
        Files.copy(resultsJsonFile.toPath, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
      }
      val pauseBackup: Option[Path] = Option.when(pauseFile.exists()) {
        val backup = Files.createTempFile("grinder-pause-backup", ".tmp")
        Files.move(pauseFile.toPath, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
      }

      try {
        dataDir.mkdirs()
        val xml =
          <tests>
            {testPairs.map { case (testHref, refHref) =>
              <test id={testHref}>
                <test-title>{testHref}</test-title>
                <test-href>{testHref}</test-href>
                <reference-value>=</reference-value>
                <reference-href>{refHref}</reference-href>
              </test>
            }}
          </tests>
        scala.xml.XML.save(testCasesFile.getAbsolutePath, xml, enc = "utf-8")
        GrinderUtil.clearRefCache()
        body(tempReportDir, pauseFile)
      } finally {
        GrinderUtil.clearRefCache()
        pauseFile.delete()
        pauseBackup.foreach { backup =>
          Files.move(backup, pauseFile.toPath, StandardCopyOption.REPLACE_EXISTING)
        }
        testCasesBackup match {
          case Some(backup) => Files.move(backup, testCasesFile.toPath, StandardCopyOption.REPLACE_EXISTING)
          case None => testCasesFile.delete()
        }
        resultsBackup match {
          case Some(backup) => Files.move(backup, resultsJsonFile.toPath, StandardCopyOption.REPLACE_EXISTING)
          case None => resultsJsonFile.delete()
        }
        better.files.File(tempReportDir).delete()
      }
    }

    def createStubSession(
      onNavigate: (String, String) => Unit = (_, _) => (),
      onScreenshot: (String, String) => Array[Byte] = (_, _) => makePngBytes(0xff00ff00),
      onCloseSession: () => Unit = () => ()
    ): (BrowserSession, AtomicInteger, java.util.Set[String], AtomicInteger) = {
      val openedCount = new AtomicInteger(0)
      val closedIds = Collections.newSetFromMap(new ConcurrentHashMap[String, java.lang.Boolean]())
      val quitCount = new AtomicInteger(0)

      val session = new BrowserSession {
        def openWindows(count: Int): Seq[BrowserWindow] = {
          (0 until count).map { idx =>
            openedCount.incrementAndGet()
            val winId = idx.toString
            new BrowserWindow {
              @volatile private var currentUrl: String = ""
              def id: String = winId
              def setSize(width: Int, height: Int): Unit = ()
              def navigateTo(url: String): Unit = {
                currentUrl = url
                onNavigate(winId, url)
              }
              def screenshot(): Array[Byte] = onScreenshot(winId, currentUrl)
              def close(): Unit = {
                closedIds.add(winId)
                ()
              }
            }
          }
        }
        override def closeSession(): Unit = onCloseSession()
        def quit(): Unit = {
          quitCount.incrementAndGet()
          ()
        }
      }
      (session, openedCount, closedIds, quitCount)
    }

    it("should fetch across multiple windows concurrently, deduplicate shared references, and close/quit cleanly") {
      val pairs = Seq(
        ("t1.xht", "shared-ref.xht"),
        ("t2.xht", "shared-ref.xht"),
        ("t3.xht", "shared-ref.xht"),
        ("t4.xht", "shared-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, _) =>
        val greenBytes = makePngBytes(0xff00ff00)
        val parallelLatch = new CountDownLatch(2)
        val sawParallel = new java.util.concurrent.atomic.AtomicBoolean(false)
        val refFetchCount = new AtomicInteger(0)
        val screenshotThreads = Collections.newSetFromMap(new ConcurrentHashMap[String, java.lang.Boolean]())
        val navigatedUrls = Collections.newSetFromMap(new ConcurrentHashMap[String, java.lang.Boolean]())

        val (session, openedCount, closedIds, quitCount) = createStubSession(
          onNavigate = (_, url) => {
            navigatedUrls.add(url)
            if (url.endsWith("/shared-ref.xht")) {
              refFetchCount.incrementAndGet()
              Thread.sleep(30)
            } else {
              parallelLatch.countDown()
              if (parallelLatch.await(3, TimeUnit.SECONDS)) {
                sawParallel.set(true)
              }
            }
          },
          onScreenshot = (_, _) => {
            screenshotThreads.add(Thread.currentThread().getName)
            greenBytes
          }
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "windows" -> "3", "queue-size" -> "2")
        ) {
          override private[grinder] lazy val browserSession: BrowserSession = session
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        grinder.run()

        openedCount.get() should be(3)
        closedIds.asScala should be(Set("0", "1", "2"))
        quitCount.get() should be(1)
        sawParallel.get() should be(true)
        refFetchCount.get() should be(1)
        screenshotThreads.asScala.size should be >= 2
        navigatedUrls.asScala should be(
          Set("t1.xht", "t2.xht", "t3.xht", "t4.xht", "shared-ref.xht")
            .map(p => s"localhost:8000/files/nightly-unstable/xhtml1/$p")
        )

        val results = ResultParser.getResults(grinder.reportRunPaths.runDir)
        results.length should be(4)
        results.forall(_.pass) should be(true)

        val shotsDir = grinder.reportRunPaths.screenshotsDir
        Seq("t1.xht", "t2.xht", "t3.xht", "t4.xht", "shared-ref.xht").foreach { href =>
          Files.exists(shotsDir.resolve(URLEncoder.encode(href, "UTF-8") + ".png")) should be(true)
        }

        val liveNonDaemon = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemon should be(empty)
      }
    }

    it("should support pause and resume across multiple fetchers") {
      val pairs = Seq(
        ("p1.xht", "p1-ref.xht"),
        ("p2.xht", "p2-ref.xht"),
        ("p3.xht", "p3-ref.xht"),
        ("p4.xht", "p4-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, pauseFile) =>
        val greenBytes = makePngBytes(0xff00ff00)
        val firstTestDone = new AtomicInteger(0)

        val (session, _, closedIds, quitCount) = createStubSession(
          onNavigate = (_, url) => {
            if (!url.endsWith("-ref.xht")) {
              if (firstTestDone.incrementAndGet() == 1 && !pauseFile.exists()) {
                pauseFile.createNewFile()
              }
            }
          },
          onScreenshot = (_, _) => greenBytes
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "windows" -> "2", "queue-size" -> "2")
        ) {
          override private[grinder] lazy val browserSession: BrowserSession = session
        }

        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        try {
          scala.Console.withOut(outStream) {
            scala.Console.withIn(new StringReader("c\n")) {
              grinder.run()
            }
          }
        } finally {
          outStream.close()
        }

        val output = outBytes.toString("UTF-8")
        output should include("Pausing...")
        output should include("Paused, stats written")
        output should include("Continuing")

        closedIds.asScala should be(Set("0", "1"))
        quitCount.get() should be(1)
        ResultParser.getResults(grinder.reportRunPaths.runDir).length should be(4)

        val liveNonDaemon = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemon should be(empty)
      }
    }

    it("should stop promptly on --quitOnRegress across multiple fetchers") {
      val pairs = Seq(
        ("r1.xht", "r1-ref.xht"),
        ("r2.xht", "r2-ref.xht"),
        ("r3.xht", "r3-ref.xht"),
        ("r4.xht", "r4-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, _) =>
        val baseDir = tempReportDir.resolve("baseline")
        Files.createDirectories(baseDir)
        val baseJson =
          """{
            |  "css21-reftests": {
            |    "results": [
            |      {"id": "r1.xht", "pass": true},
            |      {"id": "r2.xht", "pass": true},
            |      {"id": "r3.xht", "pass": true},
            |      {"id": "r4.xht", "pass": true}
            |    ]
            |  }
            |}""".stripMargin
        Files.writeString(baseDir.resolve("results.json"), baseJson)

        val redBytes = makePngBytes(0xffff0000)
        val greenBytes = makePngBytes(0xff00ff00)
        val (session, _, closedIds, quitCount) = createStubSession(
          onScreenshot = (_, url) => if (url.endsWith("-ref.xht")) greenBytes else redBytes
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map(
            "reportDir" -> tempReportDir.toString,
            "baseLine" -> baseDir.toString,
            "windows" -> "2",
            "queue-size" -> "1",
            "quitOnRegress" -> ""
          )
        ) {
          override private[grinder] lazy val browserSession: BrowserSession = session
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        intercept[QuitRequestedException] {
          grinder.run()
        }

        closedIds.asScala should be(Set("0", "1"))
        quitCount.get() should be(1)
        val results = ResultParser.getResults(grinder.reportRunPaths.runDir)
        results should not be empty
        results.exists(!_.pass) should be(true)

        val liveNonDaemon = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemon should be(empty)
      }
    }

    it("should unblock single-flight waiters and propagate fatal worker exceptions cleanly") {
      val pairs = Seq(
        ("e1.xht", "shared-boom-ref.xht"),
        ("e2.xht", "shared-boom-ref.xht")
      )
      withTestEnv(pairs) { (tempReportDir, _) =>
        val greenBytes = makePngBytes(0xff00ff00)
        val bothReachedTest = new CountDownLatch(2)

        val (session, _, closedIds, quitCount) = createStubSession(
          onNavigate = (_, url) => {
            if (url.endsWith("/shared-boom-ref.xht")) {
              Thread.sleep(40)
              throw new RuntimeException("boom")
            } else {
              bothReachedTest.countDown()
              bothReachedTest.await(3, TimeUnit.SECONDS)
            }
          },
          onScreenshot = (_, _) => greenBytes
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "windows" -> "2", "queue-size" -> "2")
        ) {
          override private[grinder] lazy val browserSession: BrowserSession = session
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        val ex = intercept[RuntimeException] {
          grinder.run()
        }
        ex.getMessage should be("boom")

        closedIds.asScala should be(Set("0", "1"))
        quitCount.get() should be(1)
        val liveNonDaemon = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemon should be(empty)
      }
    }

    it("should call closeSession without quit when --keepAlive is set in Grinder") {
      val pairs = Seq(("k1.xht", "k1-ref.xht"))
      withTestEnv(pairs) { (tempReportDir, _) =>
        val greenBytes = makePngBytes(0xff00ff00)
        val closeSessionCount = new AtomicInteger(0)
        val (session, _, closedIds, quitCount) = createStubSession(
          onScreenshot = (_, _) => greenBytes,
          onCloseSession = () => {
            closeSessionCount.incrementAndGet()
            ()
          }
        )

        val grinder = new Grinder(
          Seq("gngr", "test-key"),
          Map("reportDir" -> tempReportDir.toString, "keepAlive" -> "")
        ) {
          override private[grinder] lazy val browserSession: BrowserSession = session
        }

        grinder.run()

        closedIds.asScala should be(Set("0"))
        closeSessionCount.get() should be(1)
        quitCount.get() should be(0)
      }
    }
  }

  describe("Multi-Window ChangeChecker Pipeline") {
    import java.awt.image.BufferedImage
    import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
    import java.net.URLEncoder
    import java.nio.file.{Files, Path, StandardCopyOption}
    import java.util.Collections
    import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, TimeUnit}
    import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
    import javax.imageio.ImageIO
    import com.google.gson.JsonParser
    import scala.jdk.CollectionConverters._

    def makePngBytes(argb: Int): Array[Byte] = {
      val img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
      for (y <- 0 until 8; x <- 0 until 8) {
        img.setRGB(x, y, argb)
      }
      val baos = new ByteArrayOutputStream()
      ImageIO.write(img, "png", baos)
      baos.toByteArray
    }

    def withChangeTestEnv(testNames: Seq[(String, Array[Byte])])(body: (Path, Path, File) => Unit): Unit = {
      val tempDir = Files.createTempDirectory("grinder-changechecker-mw-test")
      val resourceDir = tempDir.resolve("changeTests")
      val testsDir = resourceDir.resolve("tests")
      val refShotsDir = resourceDir.resolve("screenshot")
      val reportDir = tempDir.resolve("reports")
      Files.createDirectories(testsDir)
      Files.createDirectories(refShotsDir)
      Files.createDirectories(reportDir)

      val pauseFile = new File(Pause.pauseFileLocation)
      val pauseBackup: Option[Path] = Option.when(pauseFile.exists()) {
        val backup = Files.createTempFile("grinder-cc-pause-backup", ".tmp")
        Files.move(pauseFile.toPath, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
      }

      try {
        testNames.foreach { case (name, refBytes) =>
          Files.writeString(testsDir.resolve(name), s"<html><body>$name</body></html>")
          Files.write(refShotsDir.resolve(URLEncoder.encode(name, "UTF-8") + ".png"), refBytes)
        }
        GrinderUtil.clearRefCache()
        body(resourceDir, reportDir, pauseFile)
      } finally {
        GrinderUtil.clearRefCache()
        pauseFile.delete()
        pauseBackup.foreach { backup =>
          Files.move(backup, pauseFile.toPath, StandardCopyOption.REPLACE_EXISTING)
        }
        better.files.File(tempDir).delete()
      }
    }

    def createStubSession(
      onNavigate: (String, String) => Unit = (_, _) => (),
      onScreenshot: (String, String) => Array[Byte] = (_, _) => makePngBytes(0xff00ff00),
      onCloseSession: () => Unit = () => ()
    ): (BrowserSession, AtomicInteger, java.util.Set[String], AtomicInteger) = {
      val openedCount = new AtomicInteger(0)
      val closedIds = Collections.newSetFromMap(new ConcurrentHashMap[String, java.lang.Boolean]())
      val quitCount = new AtomicInteger(0)

      val session = new BrowserSession {
        def openWindows(count: Int): Seq[BrowserWindow] = {
          (0 until count).map { idx =>
            openedCount.incrementAndGet()
            val winId = idx.toString
            new BrowserWindow {
              @volatile private var currentUrl: String = ""
              def id: String = winId
              def setSize(width: Int, height: Int): Unit = ()
              def navigateTo(url: String): Unit = {
                currentUrl = url
                onNavigate(winId, url)
              }
              def screenshot(): Array[Byte] = onScreenshot(winId, currentUrl)
              def close(): Unit = {
                closedIds.add(winId)
                ()
              }
            }
          }
        }
        override def closeSession(): Unit = onCloseSession()
        def quit(): Unit = {
          quitCount.incrementAndGet()
          ()
        }
      }
      (session, openedCount, closedIds, quitCount)
    }

    it("should run changeTests across multiple windows concurrently and record sorted results") {
      val greenBytes = makePngBytes(0xff00ff00)
      val redBytes = makePngBytes(0xffff0000)
      val tests = Seq(
        "c1.html" -> greenBytes,
        "c2.html" -> greenBytes,
        "c3.html" -> greenBytes,
        "c4.html" -> greenBytes
      )
      withChangeTestEnv(tests) { (resDir, reportDir, _) =>
        val parallelLatch = new CountDownLatch(2)
        val sawParallel = new AtomicBoolean(false)
        val navigatedUrls = Collections.newSetFromMap(new ConcurrentHashMap[String, java.lang.Boolean]())

        val (session, openedCount, closedIds, quitCount) = createStubSession(
          onNavigate = (_, url) => {
            navigatedUrls.add(url)
            parallelLatch.countDown()
            if (parallelLatch.await(3, TimeUnit.SECONDS)) {
              sawParallel.set(true)
            }
          },
          onScreenshot = (_, url) => if (url.endsWith("/c2.html")) redBytes else greenBytes
        )

        val checker = new ChangeChecker(
          Seq("gngr", "test-key"),
          Map("reportDir" -> reportDir.toString, "windows" -> "2", "queue-size" -> "2")
        ) {
          override private[grinder] def resourceDir: better.files.File = better.files.File(resDir)
          override private[grinder] lazy val browserSession: BrowserSession = session
        }

        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        checker.run()

        openedCount.get() should be(2)
        closedIds.asScala should be(Set("0", "1"))
        quitCount.get() should be(1)
        sawParallel.get() should be(true)
        navigatedUrls.asScala should be(
          Set("c1.html", "c2.html", "c3.html", "c4.html")
            .map(p => s"localhost:8000/files/changeTests/tests/$p")
        )

        val resultsFile = checker.reportRunPaths.runDir.resolve("results.json")
        val json = new JsonParser().parse(Files.readString(resultsFile)).getAsJsonObject
        val arr = json.getAsJsonObject("change-tests").getAsJsonArray("results")
        val parsed = (0 until arr.size()).map { idx =>
          val obj = arr.get(idx).getAsJsonObject
          obj.get("id").getAsString -> obj.get("change").getAsBoolean
        }
        parsed should be(Seq(
          "c1.html" -> false,
          "c2.html" -> true,
          "c3.html" -> false,
          "c4.html" -> false
        ))

        val liveNonDaemon = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemon should be(empty)
      }
    }

    it("should stop promptly on --quitOnChange and support pause/resume across multiple windows") {
      val greenBytes = makePngBytes(0xff00ff00)
      val redBytes = makePngBytes(0xffff0000)
      val tests = Seq(
        "q1.html" -> greenBytes,
        "q2.html" -> greenBytes,
        "q3.html" -> greenBytes,
        "q4.html" -> greenBytes
      )
      withChangeTestEnv(tests) { (resDir, reportDir, pauseFile) =>
        val (sessionQuit, _, closedQuit, quitCountQuit) = createStubSession(
          onScreenshot = (_, _) => redBytes
        )
        val checkerQuit = new ChangeChecker(
          Seq("gngr", "test-key"),
          Map(
            "reportDir" -> reportDir.toString,
            "windows" -> "2",
            "queue-size" -> "1",
            "quitOnChange" -> ""
          )
        ) {
          override private[grinder] def resourceDir: better.files.File = better.files.File(resDir)
          override private[grinder] lazy val browserSession: BrowserSession = sessionQuit
        }

        intercept[QuitRequestedException] {
          checkerQuit.run()
        }
        closedQuit.asScala should be(Set("0", "1"))
        quitCountQuit.get() should be(1)

        val seenCount = new AtomicInteger(0)
        val (sessionPause, _, closedPause, quitCountPause) = createStubSession(
          onNavigate = (_, _) => {
            if (seenCount.incrementAndGet() == 1 && !pauseFile.exists()) {
              pauseFile.createNewFile()
            }
          },
          onScreenshot = (_, _) => greenBytes
        )
        val checkerPause = new ChangeChecker(
          Seq("gngr", "test-key"),
          Map("reportDir" -> reportDir.toString, "windows" -> "2", "queue-size" -> "2")
        ) {
          override private[grinder] def resourceDir: better.files.File = better.files.File(resDir)
          override private[grinder] lazy val browserSession: BrowserSession = sessionPause
        }

        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        val threadsBefore = Thread.getAllStackTraces().keySet().asScala.toSet
        try {
          scala.Console.withOut(outStream) {
            scala.Console.withIn(new StringReader("c\n")) {
              checkerPause.run()
            }
          }
        } finally {
          outStream.close()
        }

        val output = outBytes.toString("UTF-8")
        output should include("Pausing...")
        output should include("Paused, stats written")
        output should include("Continuing")
        closedPause.asScala should be(Set("0", "1"))
        quitCountPause.get() should be(1)

        val liveNonDaemon = (Thread.getAllStackTraces().keySet().asScala.toSet -- threadsBefore).filter { t =>
          t.isAlive && !t.isDaemon
        }
        liveNonDaemon should be(empty)
      }
    }

    it("should resolve --changeTestsDir (including symlinks), fail when tests dir is missing, report missing baselines, and honor --keepAlive") {
      val greenBytes = makePngBytes(0xff00ff00)
      val redBytes = makePngBytes(0xffff0000)
      val tempDir = Files.createTempDirectory("grinder-changechecker-opts-test")
      try {
        val targetDir = tempDir.resolve("real-changeTests")
        val testsDir = targetDir.resolve("tests")
        val nestedDir = testsDir.resolve("nested")
        val refShotsDir = targetDir.resolve("screenshot")
        val reportDir = tempDir.resolve("reports")
        Files.createDirectories(nestedDir)
        Files.createDirectories(refShotsDir)
        Files.createDirectories(reportDir)

        Files.writeString(testsDir.resolve("same.html"), "<html>same</html>")
        Files.writeString(testsDir.resolve("changed.html"), "<html>changed</html>")
        Files.writeString(nestedDir.resolve("new-test.html"), "<html>new</html>")

        Files.write(refShotsDir.resolve(URLEncoder.encode("same.html", "UTF-8") + ".png"), greenBytes)
        Files.write(refShotsDir.resolve(URLEncoder.encode("changed.html", "UTF-8") + ".png"), greenBytes)

        val linkDir = tempDir.resolve("linked-changeTests")
        Files.createSymbolicLink(linkDir, targetDir)

        val closeSessionCount = new AtomicInteger(0)
        val (session, _, closedIds, quitCount) = createStubSession(
          onScreenshot = (_, url) => if (url.endsWith("/changed.html")) redBytes else greenBytes,
          onCloseSession = () => {
            closeSessionCount.incrementAndGet()
            ()
          }
        )

        val checker = new ChangeChecker(
          Seq("gngr", "test-key"),
          Map(
            "changeTestsDir" -> linkDir.toString,
            "reportDir" -> reportDir.toString,
            "keepAlive" -> "",
            "failOnChange" -> ""
          )
        ) {
          override private[grinder] lazy val browserSession: BrowserSession = session
        }

        checker.failOnChange should be(true)
        new ChangeChecker(Seq("gngr", "test-key"), Map("change-tests-dir" -> targetDir.toString, "fail-on-change" -> ""))
          .failOnChange should be(true)

        val outBytes = new ByteArrayOutputStream()
        val outStream = new PrintStream(outBytes, true, "UTF-8")
        try {
          scala.Console.withOut(outStream) {
            checker.run()
          }
        } finally {
          outStream.close()
        }

        val output = outBytes.toString("UTF-8")
        output should include("Changed tests:")
        output should include("changed.html")
        output should include("nested/new-test.html (missing baseline)")

        checker.changedResults should be(Seq(
          ChangeTestResult("changed.html", change = true, missingBaseline = false),
          ChangeTestResult("nested/new-test.html", change = true, missingBaseline = true)
        ))
        closedIds.asScala should be(Set("0"))
        closeSessionCount.get() should be(1)
        quitCount.get() should be(0)

        val missingDir = tempDir.resolve("missing-changeTests")
        val missingChecker = new ChangeChecker(
          Seq("gngr", "test-key"),
          Map("changeTestsDir" -> missingDir.toString, "reportDir" -> reportDir.toString)
        ) {
          override private[grinder] lazy val browserSession: BrowserSession = session
        }
        val ex = intercept[InvalidConfigurationException] {
          missingChecker.run()
        }
        ex.getMessage should include("Change tests directory not found")
      } finally {
        better.files.File(tempDir).delete()
      }
    }
  }

}
