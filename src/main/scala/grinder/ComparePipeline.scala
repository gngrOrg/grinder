package grinder

import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap, ExecutionException}
import java.util.concurrent.locks.ReentrantLock
import org.openqa.selenium.WebDriverException
import scala.annotation.tailrec

private[grinder] final case class ComparisonRequest(
  test: TestCase,
  testFile: File,
  refFile: File,
  testBytesOpt: Option[Array[Byte]],
  refBytesOpt: Option[Array[Byte]]
)

private[grinder] final case class ChangeComparisonRequest(
  test: String,
  testFile: File,
  refFile: File,
  testBytesOpt: Option[Array[Byte]]
)

private[grinder] sealed trait FetchOutcome
private[grinder] object FetchOutcome {
  final case class InMemory(bytes: Array[Byte]) extends FetchOutcome
  case object WrittenToDisk extends FetchOutcome
  case object Failed extends FetchOutcome
}

private[grinder] final class ScreenshotFetchCache {
  private val entries = new ConcurrentHashMap[String, CompletableFuture[FetchOutcome]]()
  private val writtenFuture = CompletableFuture.completedFuture[FetchOutcome](FetchOutcome.WrittenToDisk)

  def getOrFetch(path: String)(fetch: => Array[Byte]): Option[Array[Byte]] = {
    val promise = new CompletableFuture[FetchOutcome]()
    val existing = entries.putIfAbsent(path, promise)
    if (existing == null) {
      try {
        val bytes = fetch
        promise.complete(FetchOutcome.InMemory(bytes))
        Some(bytes)
      } catch {
        case wde: WebDriverException =>
          println(String.format("\nError for %s : %s", path, wde.getMessage))
          promise.complete(FetchOutcome.Failed)
          None
        case t: Throwable =>
          promise.completeExceptionally(t)
          throw t
      }
    } else {
      val outcome = try {
        existing.get()
      } catch {
        case ee: ExecutionException =>
          val cause = ee.getCause
          if (cause != null) throw cause else throw ee
        case ie: InterruptedException =>
          Thread.currentThread().interrupt()
          throw ie
      }
      outcome match {
        case FetchOutcome.InMemory(bytes) => Some(bytes)
        case FetchOutcome.WrittenToDisk   => None
        case FetchOutcome.Failed          => None
      }
    }
  }

  def markWritten(path: String): Unit = {
    entries.put(path, writtenFuture)
  }
}

private[grinder] sealed trait CoordinatorEvent
private[grinder] object CoordinatorEvent {
  case object ShowPausing extends CoordinatorEvent
  case object AllPaused extends CoordinatorEvent
  case object Completed extends CoordinatorEvent
  case object QuitStop extends CoordinatorEvent
  final case class Failed(error: Throwable) extends CoordinatorEvent
}

private[grinder] class CompareCoordinator[A](val capacity: Int, val fetcherCount: Int = 1) {
  require(capacity >= 1, s"Queue capacity must be >= 1, got $capacity")
  require(fetcherCount >= 1, s"Fetcher count must be >= 1, got $fetcherCount")

  private val lock = new ReentrantLock()
  private val cond = lock.newCondition()
  private val queue = new ArrayDeque[A](capacity)

  @volatile private var pauseRequestedFlag = false
  private var pausingNotified = false
  private var pausedFetchers = 0
  private var doneFetchers = 0
  private var comparatorPaused = false
  private var comparatorDone = false
  private var stopRequested = false
  private var quitRequested = false
  private var failure: Option[Throwable] = None

  private def allFetchersDone: Boolean = doneFetchers >= fetcherCount
  private def allFetchersPausedOrDone: Boolean = (pausedFetchers + doneFetchers) >= fetcherCount

  private def withLock[T](body: => T): T = {
    lock.lock()
    try {
      body
    } finally {
      lock.unlock()
    }
  }

  def requestPause(): Unit = {
    withLock {
      if (!stopRequested && !pauseRequestedFlag) {
        pauseRequestedFlag = true
        cond.signalAll()
      }
    }
  }

  def fetcherBeforeNextTask(checkPause: () => Boolean): Boolean = {
    if (!pauseRequestedFlag && checkPause()) {
      requestPause()
    }
    withLock {
      while (!stopRequested && pauseRequestedFlag) {
        pausedFetchers += 1
        cond.signalAll()
        try {
          cond.await()
        } finally {
          pausedFetchers -= 1
        }
      }
      !stopRequested
    }
  }

  def enqueue(item: A): Boolean = {
    withLock {
      while (queue.size() >= capacity && !stopRequested) {
        cond.await()
      }
      if (stopRequested) {
        false
      } else {
        queue.addLast(item)
        cond.signalAll()
        true
      }
    }
  }

  def markFetcherDone(): Unit = {
    withLock {
      doneFetchers += 1
      cond.signalAll()
    }
  }

  def dequeueOrPause(checkPause: () => Boolean): Option[A] = {
    if (!pauseRequestedFlag && checkPause()) {
      requestPause()
    }
    withLock {
      @tailrec
      def loop(): Option[A] = {
        if (stopRequested) {
          None
        } else if (!queue.isEmpty) {
          val item = queue.removeFirst()
          cond.signalAll()
          Some(item)
        } else if (pauseRequestedFlag) {
          if (allFetchersPausedOrDone) {
            comparatorPaused = true
            cond.signalAll()
            cond.await()
            comparatorPaused = false
            loop()
          } else {
            cond.await()
            loop()
          }
        } else if (allFetchersDone) {
          None
        } else {
          cond.await()
          loop()
        }
      }

      loop()
    }
  }

  def markComparatorDone(): Unit = {
    withLock {
      comparatorDone = true
      cond.signalAll()
    }
  }

  def requestQuit(): Unit = {
    withLock {
      stopRequested = true
      quitRequested = true
      cond.signalAll()
    }
  }

  def requestAbort(): Unit = {
    withLock {
      stopRequested = true
      cond.signalAll()
    }
  }

  def recordFailure(t: Throwable): Unit = {
    withLock {
      if (failure.isEmpty) {
        failure = Some(t)
      }
      stopRequested = true
      cond.signalAll()
    }
  }

  def awaitNextEvent(): CoordinatorEvent = {
    withLock {
      @tailrec
      def loop(): CoordinatorEvent = {
        if (failure.isDefined) {
          CoordinatorEvent.Failed(failure.get)
        } else if (stopRequested) {
          if (quitRequested) CoordinatorEvent.QuitStop else CoordinatorEvent.Completed
        } else if (allFetchersDone && comparatorDone) {
          CoordinatorEvent.Completed
        } else if (pauseRequestedFlag && !pausingNotified) {
          pausingNotified = true
          CoordinatorEvent.ShowPausing
        } else if (pauseRequestedFlag && allFetchersPausedOrDone && comparatorPaused) {
          CoordinatorEvent.AllPaused
        } else {
          cond.await()
          loop()
        }
      }

      loop()
    }
  }

  def resumeFromPause(): Unit = {
    withLock {
      pauseRequestedFlag = false
      pausingNotified = false
      comparatorPaused = false
      cond.signalAll()
    }
  }

  def currentQueueSize: Int = {
    withLock {
      queue.size()
    }
  }
}
