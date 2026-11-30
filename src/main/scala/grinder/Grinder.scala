package grinder

import java.io.File
import java.util.concurrent.TimeUnit
import org.openqa.selenium.OutputType
import org.openqa.selenium.firefox.FirefoxDriver
import me.tongfei.progressbar.ProgressBar
import org.openqa.selenium.Dimension
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import org.openqa.selenium.WebDriverException
import java.nio.file.FileSystems
import java.nio.file.Paths
import java.nio.file.Files

case class TestResult(id: String, pass: Boolean)

object Grinder {
  val DefaultQueueSize: Int = 4

  private[grinder] def parseQueueSize(options: Map[String, String]): Int = {
    options.get("queue-size") match {
      case None => DefaultQueueSize
      case Some(raw) =>
        val trimmed = raw.trim
        val parsed = scala.util.Try(trimmed.toInt).toOption
        parsed match {
          case Some(n) if n > 0 => n
          case _ =>
            throw new InvalidConfigurationException(
              s"Invalid --queue-size value: '$raw'. Expected a positive integer."
            )
        }
    }
  }
}

class Grinder(args: Seq[String], options: Map[String, String]) {
  private val resourceDir: String = s"${grinder.Boot.UserDir}/nightly-unstable"
  private val referenceDirectory = s"localhost:8000//nightly-unstable/xhtml1"

  val reportBaseDir: java.nio.file.Path = ReportConfig.resolveReportBaseDir(options)
  lazy val reportRunPaths: ReportPaths = ReportConfig.createRunPaths(reportBaseDir)

  private def imageDirectory: String = reportRunPaths.screenshotsDir.toString
  private def resultDirectory: String = reportRunPaths.runDir.toString

  private val baseLineResultsOpt =
    options.get("baseLine").map{p =>
      val basePath = Paths.get(p).toAbsolutePath().normalize()
      println("Using baseline: " + basePath)
      ResultParser.getResults(basePath).map(r => r.id -> r).toMap
    }

  if (!baseLineResultsOpt.isDefined) {
    println(Console.RED + Console.BOLD + "\nBase line not defined!!\n" + Console.RESET)
  }

  private val imgUploadEnabled = options.isDefinedAt("uploadImg")
  private val quitOnRegression = options.isDefinedAt("quitOnRegress")
  private val hrefFilterOpt = options.get("hrefFilter").map(_.trim).filter(_.nonEmpty)
  private val failureScale = options.get("failureScale")
    .map(_.trim)
    .filter(_.nonEmpty)
    .flatMap(s => scala.util.Try(java.lang.Double.parseDouble(s)).toOption)
    .getOrElse(1d)
  private[grinder] val queueSize: Int = Grinder.parseQueueSize(options)
  val profileDirOpt = GngrDriver.extractProfileDir(options)

  val browserName = args(0)

  lazy val driver = browserName match {
    case "gngr" => {
      val keyOpt = args.lift(1).orElse(options.get("key")).map(_.trim).filter(_.nonEmpty)
      keyOpt match {
        case Some(key) => new GngrDriver(key, profileDirOpt)
        case None => throw new InvalidConfigurationException("Please specify the key")
      }
    }
    case "firefox" => new FirefoxDriver()
  }

  private def navigateToPage(link: String): Unit = {
    driver.navigate.to(s"$referenceDirectory/$link")
  }

  def run(): Unit = {
    val runPaths = reportRunPaths
    println(s"Reports and screenshots will be written to: ${runPaths.runDir}")

    val imageDirectoryPath = runPaths.screenshotsDir
    Files.createDirectories(imageDirectoryPath)

    Pause.init()

    val timer = new Timer()
    var passes = 0
    var fails = 0
    var progressions = 0
    var regressions = 0
    var results = Seq[TestResult]()
    val startDate = LocalDate.now()

    val parser = new TestXmlParser()
    val testCases = parser.parserTests
    val filteredTests = hrefFilterOpt match {
      case Some(hrefFilter) =>
        testCases.filter(_.testHref.contains(hrefFilter))
      case None =>
        testCases
      }
    val selectedTests = Jumbler.jumbledUp(filteredTests, 0)

    try {
      // driver.manage().window().maximize()
      driver.manage().window().setSize(new Dimension(800, 800))

      driver.manage().timeouts().implicitlyWait(20, TimeUnit.SECONDS)

      val pb = ProgressBar.builder()
        .setTaskName("Test")
        .setInitialMax(selectedTests.length)
        .setUpdateIntervalMillis(250)
        .build()
      val pbLock = new AnyRef
      var pbStopped = false
      var timerRunning = false

      def startTimer(): Unit = {
        if (!timerRunning) {
          timer.start()
          timerRunning = true
        }
      }

      def stopTimerIfRunning(): Unit = {
        if (timerRunning) {
          timer.stop()
          timerRunning = false
        }
      }

      def stopProgressBar(): Unit = {
        pbLock.synchronized {
          if (!pbStopped) {
            pbStopped = true
            pb.close()
          }
        }
      }

      try {
        startTimer()
        if (selectedTests.isEmpty) {
          stopTimerIfRunning()
        } else {
          val coordinator = new CompareCoordinator[ComparisonRequest](queueSize)

          val fetcherThread = new Thread(
            () => {
              try {
                val iter = selectedTests.iterator
                var keepGoing = true
                while (keepGoing && iter.hasNext) {
                  if (!coordinator.fetcherBeforeNextTask(() => Pause.isPauseRequested)) {
                    keepGoing = false
                  } else {
                    val test = iter.next()
                    val testFile = new File(s"$imageDirectory/${enc(test.testHref)}.png")
                    val refFile = new File(s"$imageDirectory/${enc(test.referenceHref)}.png")
                    val testBytesOpt = navAndSnap(test.testHref)
                    val refBytesOpt = navAndSnap(test.referenceHref)
                    val req = ComparisonRequest(test, testFile, refFile, testBytesOpt, refBytesOpt)
                    if (!coordinator.enqueue(req)) {
                      keepGoing = false
                    }
                  }
                }
                if (keepGoing && Pause.isPauseRequested) {
                  coordinator.requestPause()
                }
              } catch {
                case t: Throwable => coordinator.recordFailure(t)
              } finally {
                coordinator.markFetcherDone()
              }
            },
            "grinder-fetcher"
          )

          val comparatorThread = new Thread(
            () => {
              try {
                var keepGoing = true
                while (keepGoing) {
                  coordinator.dequeueOrPause(() => Pause.isPauseRequested) match {
                    case None =>
                      keepGoing = false
                    case Some(req) =>
                      req.testBytesOpt.foreach(bytes => FileUtils.writeFile(req.testFile.getPath, bytes))
                      req.refBytesOpt.foreach(bytes => FileUtils.writeFile(req.refFile.getPath, bytes))

                      val same = GrinderUtil.isScreenShotSame(
                        req.testFile,
                        req.refFile,
                        failureScale,
                        req.testBytesOpt,
                        req.refBytesOpt
                      )
                      val result = TestResult(req.test.testHref, same)
                      results +:= result
                      if (same) {
                        passes += 1
                      } else {
                        fails += 1
                      }

                      val baseLineResultOpt = baseLineResultsOpt.flatMap(_.get(result.id))

                      baseLineResultOpt.foreach { blResult =>
                        if (same) {
                          if (!blResult.pass) { progressions += 1 }
                        } else {
                          if (blResult.pass) { regressions += 1 }
                        }
                      }

                      pbLock.synchronized {
                        if (!pbStopped) {
                          pb.step()
                          pb.setExtraMessage(
                            "Fails: " + fails + (if (baseLineResultsOpt.isDefined) { " Progs: " + progressions } else "")
                          )
                        }
                      }

                      if (isStopRequired(result, baseLineResultOpt)) {
                        if (imgUploadEnabled) {
                          val testPath = req.testFile.toPath()
                          ImgUpload.uploadImgur(testPath)
                          val refPath = req.refFile.toPath()
                          ImgUpload.uploadImgur(refPath)
                        }
                        coordinator.requestQuit()
                        keepGoing = false
                      }
                  }
                }
              } catch {
                case t: Throwable => coordinator.recordFailure(t)
              } finally {
                coordinator.markComparatorDone()
              }
            },
            "grinder-comparator"
          )

          fetcherThread.start()
          comparatorThread.start()

          try {
            var done = false
            while (!done) {
              coordinator.awaitNextEvent() match {
                case CoordinatorEvent.ShowPausing =>
                  pbLock.synchronized {
                    if (!pbStopped) {
                      pb.pause()
                    }
                  }
                  println("\nPausing...")

                case CoordinatorEvent.AllPaused =>
                  stopTimerIfRunning()
                  printStats()
                  println(s"\n${Console.BOLD}Paused, stats written. Type `C` or `c` to continue, anything else to quit.${Console.RESET}")
                  val response = io.StdIn.readLine()
                  if (response != null && response.matches("[cC]")) {
                    Pause.init()
                    pbLock.synchronized {
                      if (!pbStopped) {
                        pb.resume()
                      }
                    }
                    startTimer()
                    println("Continuing")
                    coordinator.resumeFromPause()
                  } else {
                    coordinator.requestQuit()
                    fetcherThread.join()
                    comparatorThread.join()
                    stopProgressBar()
                    printStats()
                    throw new QuitRequestedException
                  }

                case CoordinatorEvent.QuitStop =>
                  fetcherThread.join()
                  comparatorThread.join()
                  stopTimerIfRunning()
                  stopProgressBar()
                  printStats()
                  throw new QuitRequestedException

                case CoordinatorEvent.Completed =>
                  fetcherThread.join()
                  comparatorThread.join()
                  stopTimerIfRunning()
                  done = true

                case CoordinatorEvent.Failed(err) =>
                  fetcherThread.join()
                  comparatorThread.join()
                  stopTimerIfRunning()
                  throw err
              }
            }
          } finally {
            coordinator.requestAbort()
            fetcherThread.join()
            comparatorThread.join()
          }
        }
      } finally {
        stopProgressBar()
      }
    } finally {
      driver.quit()
    }

    printStats()

    def printStats() = {
      import com.google.gson.{GsonBuilder, JsonArray, JsonObject}

      println("Fails       : " + fails)
      println("Passes      : " + passes)
      println("Progressions: " + (if (baseLineResultsOpt.isDefined) ("" + progressions) else "N/A"))
      println("Regressions : " + (if (baseLineResultsOpt.isDefined) ("" + regressions) else "N/A"))

      val metaObj = new JsonObject()
      metaObj.addProperty("browser", browserName)
      metaObj.addProperty("startDate", startDate.format(DateTimeFormatter.ISO_LOCAL_DATE))
      metaObj.addProperty("timeTaken", java.lang.Long.valueOf(timer.getConsumedTime))

      val resultsArr = new JsonArray()
      results.sortBy(_.id).reverse.foreach { r =>
        val itemObj = new JsonObject()
        itemObj.addProperty("id", r.id)
        itemObj.addProperty("pass", java.lang.Boolean.valueOf(r.pass))
        resultsArr.add(itemObj)
      }

      val reftestsObj = new JsonObject()
      reftestsObj.addProperty("totalCount", Integer.valueOf(testCases.length))
      reftestsObj.addProperty("selectedCount", Integer.valueOf(selectedTests.length))
      reftestsObj.add("results", resultsArr)

      val json = new JsonObject()
      json.add("meta", metaObj)
      json.add("css21-reftests", reftestsObj)

      val jsonFormatted = new GsonBuilder().setPrettyPrinting().create().toJson(json)
      val fw = new java.io.FileWriter(resultDirectory + "/results.json")
      try {
        fw.write(jsonFormatted)
      } finally {
        fw.close()
      }

      try {
        val legacyDataDir = Paths.get(grinder.Boot.UserDir, "data")
        if (Files.exists(legacyDataDir)) {
          Files.write(legacyDataDir.resolve("results.json"), jsonFormatted.getBytes("UTF-8"))
        }
      } catch {
        case _: Exception =>
      }
    }

    def isStopRequired(result: TestResult, baseLineResultOpt: Option[ResultParser.TestResult]): Boolean = {
      !result.pass && ({
        val regression = baseLineResultOpt.map(b => b.pass).getOrElse(false)
        if (regression) {
          println("\nFound regression: " + result.id)
        }
        quitOnRegression && regression
      })
    }
  }

  private var visited: Set[String] = Set()

  private def navAndSnap(path: String): Option[Array[Byte]] = {
    if (!visited.contains(path)) {
      visited += path
      try {
        navigateToPage(path)
        Some(takeScreenShot())
      } catch {
        case wde: WebDriverException =>
          println(s"\nError for $path : ${wde.getMessage}")
          None
      }
    } else {
      None
    }
  }

  private def enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

  private def takeScreenShot(): Array[Byte] = {
    driver.getScreenshotAs(OutputType.BYTES)
  }
}
