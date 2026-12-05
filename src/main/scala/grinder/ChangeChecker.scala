package grinder

import better.files._
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import me.tongfei.progressbar.ProgressBar
import org.openqa.selenium.TakesScreenshot
import org.openqa.selenium.WebDriver
import org.openqa.selenium.firefox.FirefoxDriver
import scala.collection.mutable
import scala.util.control.NonFatal

case class ChangeTestResult(id: String, change: Boolean)

class ChangeChecker(args: Seq[String], options: Map[String, String]) {
  private[grinder] def resourceDir: File = File(s"${grinder.Boot.UserDir}/changeTests/")
  private val urlBase = s"localhost:8000//changeTests"

  val reportBaseDir: java.nio.file.Path = ReportConfig.resolveReportBaseDir(options)
  lazy val reportRunPaths: ReportPaths = ReportConfig.createRunPaths(reportBaseDir)

  private def imageDirectory: File = File(reportRunPaths.screenshotsDir)
  private def resultDirectory: File = File(reportRunPaths.runDir)

  private val nameFilterOpt = options.get("nameFilter").map(_.trim).filter(_.nonEmpty)

  private val quitOnChange = options.isDefinedAt("quitOnChange")
  private val failureScale = options.get("failureScale")
    .map(_.trim)
    .filter(_.nonEmpty)
    .flatMap(s => scala.util.Try(java.lang.Double.parseDouble(s)).toOption)
    .getOrElse(1d)
  private[grinder] val queueSize: Int = Grinder.parseQueueSize(options)
  val browserName = args(0)
  private[grinder] val windows: Int = Grinder.parseWindows(options, browserName)
  val profileDirOpt = GngrDriver.extractProfileDir(options)

  lazy val driver: WebDriver & TakesScreenshot = browserName match {
    case "gngr" => {
      val keyOpt = args.lift(1).orElse(options.get("key")).map(_.trim).filter(_.nonEmpty)
      keyOpt match {
        case Some(key) => new GngrDriver(key, profileDirOpt)
        case None => throw new InvalidConfigurationException("Please specify the key")
      }
    }
    case "firefox" => new FirefoxDriver()
  }

  private[grinder] lazy val browserSession: BrowserSession = driver match {
    case gngr: GngrDriver => new GngrBrowserSession(gngr.client)
    case other            => new WebDriverBrowserSession(other)
  }

  def run(): Unit = {
    val runPaths = reportRunPaths
    println(s"Reports and screenshots will be written to: ${runPaths.runDir}")

    imageDirectory.createDirectories()

    Pause.init()

    val timer = new Timer()
    var sames = 0
    var changes = 0
    var results = Seq[ChangeTestResult]()
    val startDate = LocalDate.now()

    val baseResourceDir = resourceDir
    val testCases =
      (baseResourceDir / "tests")
        .collectChildren(c => (!c.isDirectory) && (c.name.endsWith("html") || c.name.endsWith("xht")))(using File.VisitOptions.follow)
        .toList

    val selectedTests = nameFilterOpt match {
      case Some(nameFilter) =>
        testCases.filter(_.name.contains(nameFilter))
      case None =>
        testCases
    }

    val session = browserSession
    try {
      val activeWindows = if (selectedTests.isEmpty) 1 else Math.min(windows, selectedTests.length)
      val openWindows = session.openWindows(activeWindows)
      try {
        openWindows.foreach(_.setSize(800, 800))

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
            val coordinator = new CompareCoordinator[ChangeComparisonRequest](queueSize, fetcherCount = activeWindows)
            val fetchCache = new ScreenshotFetchCache()
            val testsArray = selectedTests.toArray
            val nextIndex = new AtomicInteger(0)
            val writtenPaths = mutable.HashSet.empty[String]
            val testsRoot = baseResourceDir / "tests"
            val refRoot = baseResourceDir / "screenshot"

            val fetcherThreads = openWindows.zipWithIndex.map { case (window, idx) =>
              val threadName = if (activeWindows == 1) "change-checker-fetcher" else s"change-checker-fetcher-$idx"
              new Thread(
                () => {
                  try {
                    var keepGoing = true
                    var exhausted = false
                    while (keepGoing && !exhausted) {
                      if (!coordinator.fetcherBeforeNextTask(() => Pause.isPauseRequested)) {
                        keepGoing = false
                      } else {
                        val i = nextIndex.getAndIncrement()
                        if (i >= testsArray.length) {
                          exhausted = true
                        } else {
                          val testFile = testsArray(i)
                          val test = testsRoot.relativize(testFile).toString
                          val encodedFileName = enc(test) + ".png"
                          val testImage = (imageDirectory / encodedFileName).toJava
                          val refImage = (refRoot / encodedFileName).toJava
                          val testBytesOpt = navAndSnap(window, fetchCache, test)
                          val req = ChangeComparisonRequest(test, testImage, refImage, testBytesOpt)
                          if (!coordinator.enqueue(req)) {
                            keepGoing = false
                          }
                        }
                      }
                    }
                    if (keepGoing && Pause.isPauseRequested) {
                      coordinator.requestPause()
                    }
                  } catch {
                    case t: Throwable => coordinator.recordFailure(t)
                  } finally {
                    try window.close() catch { case NonFatal(_) => }
                    coordinator.markFetcherDone()
                  }
                },
                threadName
              )
            }

            val comparatorThread = new Thread(
              () => {
                try {
                  var keepGoing = true
                  while (keepGoing) {
                    coordinator.dequeueOrPause(() => Pause.isPauseRequested) match {
                      case None =>
                        keepGoing = false
                      case Some(req) =>
                        req.testBytesOpt.foreach { bytes =>
                          if (writtenPaths.add(req.test)) {
                            FileUtils.writeFile(req.testFile.getPath, bytes)
                            fetchCache.markWritten(req.test)
                          }
                        }

                        val same = req.refFile.exists() &&
                          GrinderUtil.isScreenShotSame(req.testFile, req.refFile, failureScale, req.testBytesOpt, None)
                        val result = ChangeTestResult(req.test, !same)
                        results +:= result
                        if (same) {
                          sames += 1
                        } else {
                          changes += 1
                        }

                        pbLock.synchronized {
                          if (!pbStopped) {
                            pb.step()
                            pb.setExtraMessage("Changes: " + changes)
                          }
                        }

                        if (isStopRequired(result)) {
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
              "change-checker-comparator"
            )

            fetcherThreads.foreach(_.start())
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
                      fetcherThreads.foreach(_.join())
                      comparatorThread.join()
                      stopProgressBar()
                      printStats()
                      throw new QuitRequestedException
                    }

                  case CoordinatorEvent.QuitStop =>
                    fetcherThreads.foreach(_.join())
                    comparatorThread.join()
                    stopTimerIfRunning()
                    stopProgressBar()
                    printStats()
                    throw new QuitRequestedException

                  case CoordinatorEvent.Completed =>
                    fetcherThreads.foreach(_.join())
                    comparatorThread.join()
                    stopTimerIfRunning()
                    done = true

                  case CoordinatorEvent.Failed(err) =>
                    fetcherThreads.foreach(_.join())
                    comparatorThread.join()
                    stopTimerIfRunning()
                    throw err
                }
              }
            } finally {
              coordinator.requestAbort()
              fetcherThreads.foreach(_.join())
              comparatorThread.join()
            }
          }
        } finally {
          stopProgressBar()
        }
      } finally {
        openWindows.foreach(w => try w.close() catch { case NonFatal(_) => })
      }
    } finally {
      session.quit()
    }

    printStats()

    def printStats() = {
      import com.google.gson.{GsonBuilder, JsonArray, JsonObject}

      println("Changes : " + changes)
      println("Sames: " + sames)

      val metaObj = new JsonObject()
      metaObj.addProperty("browser", browserName)
      metaObj.addProperty("startDate", startDate.format(DateTimeFormatter.ISO_LOCAL_DATE))
      metaObj.addProperty("timeTaken", java.lang.Long.valueOf(timer.getConsumedTime))

      val resultsArr = new JsonArray()
      results.sortBy(_.id).foreach { r =>
        val itemObj = new JsonObject()
        itemObj.addProperty("id", r.id)
        itemObj.addProperty("change", java.lang.Boolean.valueOf(r.change))
        resultsArr.add(itemObj)
      }

      val changeTestsObj = new JsonObject()
      changeTestsObj.addProperty("totalCount", Integer.valueOf(testCases.length))
      changeTestsObj.addProperty("selectedCount", Integer.valueOf(selectedTests.length))
      changeTestsObj.add("results", resultsArr)

      val json = new JsonObject()
      json.add("meta", metaObj)
      json.add("change-tests", changeTestsObj)

      val jsonFormatted = new GsonBuilder().setPrettyPrinting().create().toJson(json)
      val fw = new java.io.FileWriter((resultDirectory / "results.json").path.toString)
      try {
        fw.write(jsonFormatted)
      } finally {
        fw.close()
      }

      try {
        val legacyDataDir = File(s"${grinder.Boot.UserDir}/data/changeTests")
        if (legacyDataDir.exists) {
          (legacyDataDir / "results.json").write(jsonFormatted)
        }
      } catch {
        case _: Exception =>
      }
    }

    def isStopRequired(result: ChangeTestResult): Boolean = {
      result.change && quitOnChange
    }
  }

  private def navAndSnap(window: BrowserWindow, cache: ScreenshotFetchCache, path: String): Option[Array[Byte]] = {
    cache.getOrFetch(path) {
      window.navigateTo(s"$urlBase/tests/$path")
      window.screenshot()
    }
  }

  private def enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
}
