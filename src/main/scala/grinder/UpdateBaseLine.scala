package grinder

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file._
import scala.collection.mutable.ListBuffer

object UpdateBaseLine {

  private def copyScreenshot(baseLine: BaseLine, id: String): Unit = {
    val fromPath = baseLine.resolveNewScreenshot(id)
    val toPath = baseLine.resolveBaseScreenshot(id)
    if (Files.exists(fromPath)) {
      Option(toPath.getParent).foreach(Files.createDirectories(_))
      Files.copy(fromPath, toPath, StandardCopyOption.REPLACE_EXISTING)
    }
  }

  private def copyBatchIfConfirmed(
    label: String,
    items: Array[ResultParser.TestResult],
    baseLine: BaseLine,
    autoYes: Boolean,
    acceptedResults: ListBuffer[ResultParser.TestResult]
  ): Unit = {
    println(s"$label: ${items.length}")
    if (items.length > 0) {
      val confirmed = if (autoYes) {
        true
      } else {
        println("[yY] to copy files from new to baseline")
        val response = io.StdIn.readLine()
        response != null && response.matches("[yY]")
      }
      if (confirmed) {
        items.foreach { item =>
          copyScreenshot(baseLine, item.id)
          acceptedResults += item
        }
      }
    }
  }

  /** Prints usage help for the `updateBase` command. */
  def printHelp(): Unit = {
    println("Usage: updateBase <newDir> <baseDir> [--yes|--all]")
    println("  <newDir>      Path to the new test run directory containing results.json and screenshots/")
    println("  <baseDir>     Path to the baseline directory to update (supports both compare and checkChange runs)")
    println("  --yes, --all  Accept and copy all newlyAdded, progressions, and regressions/changes without prompting")
  }

  /** Updates baseline screenshots and `results.json` from a newer test run (`--yes` / `--all` skips prompts). */
  def update(args: Array[String]): Unit = {
    val (argsRem, optionsMap) = Boot.separateArgsOptions(args)
    if (argsRem.length < 2 || optionsMap.contains("help")) {
      printHelp()
    } else {
      val autoYes = optionsMap.contains("yes") || optionsMap.contains("all")
      runUpdate(argsRem(0), argsRem(1), autoYes)
    }
  }

  private def runUpdate(newPathStr: String, basePathStr: String, autoYes: Boolean): Unit = {
    val newPath = Paths.get(newPathStr).toAbsolutePath.normalize()
    val basePath = Paths.get(basePathStr).toAbsolutePath.normalize()
    if (ResultParser.isChangeTestResults(newPath)) {
      runChangeTestUpdate(newPath, basePath, autoYes)
    } else {
      runCompareUpdate(newPathStr, basePathStr, autoYes)
    }
  }

  private def resolveChangeTestSourceScreenshot(newPath: Path, id: String): Option[Path] = {
    val encodedName = URLEncoder.encode(id, StandardCharsets.UTF_8.name()) + ".png"
    val rawName = id + ".png"
    val candidates = Seq(
      newPath.resolve("screenshots").resolve(encodedName),
      newPath.resolve("screenshot").resolve(encodedName),
      newPath.resolve("screenshots").resolve(rawName),
      newPath.resolve("screenshot").resolve(rawName)
    )
    candidates.find(Files.exists(_))
  }

  private def resolveChangeTestTargetDir(basePath: Path): Path = {
    if (Option(basePath.getFileName).map(_.toString).contains("screenshot")) basePath
    else basePath.resolve("screenshot")
  }

  private def copyChangeTestScreenshot(newPath: Path, targetDir: Path, id: String): Boolean = {
    resolveChangeTestSourceScreenshot(newPath, id) match {
      case Some(fromPath) =>
        val encodedName = URLEncoder.encode(id, StandardCharsets.UTF_8.name()) + ".png"
        val toPath = targetDir.resolve(encodedName)
        Option(toPath.getParent).foreach(Files.createDirectories(_))
        Files.copy(fromPath, toPath, StandardCopyOption.REPLACE_EXISTING)
        true
      case None =>
        println(s"Warning: missing new screenshot for $id")
        false
    }
  }

  private def runChangeTestUpdate(newPath: Path, basePath: Path, autoYes: Boolean): Unit = {
    val targetDir = resolveChangeTestTargetDir(basePath)
    val results = ResultParser.getChangeResults(newPath)
    val changed = results.filter(_.change).sortBy(_.id)
    val samesCount = results.length - changed.length

    val (newlyAdded, modified) = changed.partition { r =>
      val encodedName = URLEncoder.encode(r.id, StandardCharsets.UTF_8.name()) + ".png"
      !Files.exists(targetDir.resolve(encodedName))
    }

    println(s"[changeTests] total: ${results.length}, sames: $samesCount, newlyAdded: ${newlyAdded.length}, changed: ${modified.length}")

    val copied = ListBuffer[String]()

    println(s"newlyAdded: ${newlyAdded.length}")
    if (newlyAdded.nonEmpty) {
      val confirmed = if (autoYes) {
        true
      } else {
        println("[yY] to copy files from new to baseline")
        val response = io.StdIn.readLine()
        response != null && response.matches("[yY]")
      }
      if (confirmed) {
        newlyAdded.foreach { item =>
          if (copyChangeTestScreenshot(newPath, targetDir, item.id)) {
            copied += item.id
          }
        }
      }
    }

    println("Changed: " + modified.length)
    if (modified.nonEmpty) {
      var continue = true
      val iter = modified.iterator
      while (continue && iter.hasNext) {
        val item = iter.next()
        val response = if (autoYes) {
          "y"
        } else {
          println(s"changed: ${item.id} [yY] to copy files from new to baseline. [sS] to Skip. Anything else to quit")
          io.StdIn.readLine()
        }
        if (response != null && response.matches("[yY]")) {
          if (copyChangeTestScreenshot(newPath, targetDir, item.id)) {
            copied += item.id
          }
        } else if (response != null && response.matches("[sS]")) {
          // do nothing
        } else {
          continue = false
        }
      }
    }

    if (copied.nonEmpty) {
      println("Copied:\n" + copied.mkString("\n"))
    }
  }

  private def runCompareUpdate(newPathStr: String, basePathStr: String, autoYes: Boolean): Unit = {
    val baseLine = new BaseLine(newPathStr, basePathStr)

    val numBasePassed = baseLine.basePassed.length
    val numBaseFailed = baseLine.baseFailed.length
    val numNewPassed = baseLine.newPassed.length
    val numNewFailed = baseLine.newFailed.length

    println(s"[base] passed: $numBasePassed,  failed: $numBaseFailed")
    println(s"[new] passed: $numNewPassed (${numNewPassed - numBasePassed}),  failed: $numNewFailed (${numNewFailed - numBaseFailed})")

    val acceptedResults = ListBuffer[ResultParser.TestResult]()

    copyBatchIfConfirmed("newlyAdded", baseLine.newlyAdded, baseLine, autoYes, acceptedResults)
    copyBatchIfConfirmed("Progressions", baseLine.progressions, baseLine, autoYes, acceptedResults)

    {
      val regressions = baseLine.regressions
      println("Regressions: " + regressions.length)
      if (regressions.length > 0) {
        val copied = ListBuffer[ResultParser.TestResult]()
        var continue = true
        val iter = regressions.iterator
        while (continue && iter.hasNext) {
          val r = iter.next()
          val response = if (autoYes) {
            "y"
          } else {
            println(s"regressions: $r [yY] to copy files from new to baseline. [sS] to Skip. Anything else to quit")
            io.StdIn.readLine()
          }
          if (response != null && response.matches("[yY]")) {
            copyScreenshot(baseLine, r.id)
            copied += r
            acceptedResults += r
          } else if (response != null && response.matches("[sS]")) {
            // do nothing
          } else {
            continue = false
          }
        }
        println("Copied:\n" + copied.mkString("\n"))
      }
    }

    ResultParser.updateResults(baseLine.basePath, acceptedResults.toSeq)
  }

}