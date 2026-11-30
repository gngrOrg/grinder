package grinder

import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import scala.annotation.tailrec

private[grinder] final case class ComparisonRequest(
  test: TestCase,
  testFile: File,
  refFile: File,
  testBytesOpt: Option[Array[Byte]],
  refBytesOpt: Option[Array[Byte]]
)

private[grinder] sealed trait CoordinatorEvent
private[grinder] object CoordinatorEvent {
  case object ShowPausing extends CoordinatorEvent
  case object AllPaused extends CoordinatorEvent
  case object Completed extends CoordinatorEvent
  case object QuitStop extends CoordinatorEvent
  final case class Failed(error: Throwable) extends CoordinatorEvent
}

private[grinder] class CompareCoordinator[A](val capacity: Int) {
  require(capacity >= 1, s"Queue capacity must be >= 1, got $capacity")

  private val lock = new ReentrantLock()
  private val cond = lock.newCondition()
  private val queue = new ArrayDeque[A](capacity)

  @volatile private var pauseRequestedFlag = false
  private var pausingNotified = false
  private var fetcherPaused = false
  private var comparatorPaused = false
  private var fetcherDone = false
  private var comparatorDone = false
  private var stopRequested = false
  private var quitRequested = false
  private var failure: Option[Throwable] = None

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
        fetcherPaused = true
        cond.signalAll()
        cond.await()
      }
      fetcherPaused = false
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
      fetcherDone = true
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
          if (fetcherPaused || fetcherDone) {
            comparatorPaused = true
            cond.signalAll()
            cond.await()
            comparatorPaused = false
            loop()
          } else {
            cond.await()
            loop()
          }
        } else if (fetcherDone) {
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
        } else if (fetcherDone && comparatorDone) {
          CoordinatorEvent.Completed
        } else if (pauseRequestedFlag && !pausingNotified) {
          pausingNotified = true
          CoordinatorEvent.ShowPausing
        } else if (pauseRequestedFlag && (fetcherPaused || fetcherDone) && comparatorPaused) {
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
      fetcherPaused = false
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
