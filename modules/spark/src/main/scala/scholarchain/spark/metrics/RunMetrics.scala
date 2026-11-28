package scholarchain.spark.metrics

import java.lang.management.ManagementFactory

import scala.collection.mutable

import org.apache.spark.SparkContext
import org.apache.spark.scheduler.{SparkListener, SparkListenerStageCompleted}
import org.apache.spark.scheduler.SparkListenerTaskEnd

/** Module-local run measurement (HA5 "honest measurements"; NOT a core contract, no thresholds).
  *
  * [[RunMetricsListener]] aggregates Spark task and stage events per stage attempt: tasks, stage
  * duration, executorRunTime, JVM GC time, shuffle read/write bytes and records, memory and disk
  * spill, peak execution memory, input/output bytes and records, task result size (max, sum) and
  * task duration (max, median). Task durations are kept only while their stage runs.
  *
  * [[RunMetrics]] is a process-wide recorder of driver-side facts that the listener cannot see:
  * rows brought to the driver at named collect sites, iterations per window, file counts and sizes
  * per table, largest degree, evidence per edge and rows per digest bucket. It records only while a
  * run is active ([[RunMetrics.start]] .. [[Recorder.stop]]); otherwise every call is a no-op, so
  * jobs called directly by unit tests are unaffected.
  *
  * The listener bus is asynchronous: [[Recorder.stop]] waits (bounded) until no event has arrived
  * for a short quiet period; events delivered later are not counted. The JSON states this
  * ("listenerFlush": "bounded-quiet-wait").
  */
object RunMetrics:
  @volatile private var current: Option[Recorder] = None

  /** Starts recording for one run: registers a listener on the context. */
  def start(sc: SparkContext): Recorder = synchronized {
    val r = Recorder(sc, RunMetricsListener())
    sc.addSparkListener(r.listener)
    current = Some(r)
    r
  }

  def active: Boolean = current.nonEmpty

  /** Rows brought to the driver at a collect site (summed per site). */
  def collected(site: String, rows: Long): Unit = current.foreach(_.collected(site, rows))

  /** A named numeric fact (the maximum is kept when noted twice). */
  def note(name: String, value: Long): Unit = current.foreach(_.note(name, value))

  /** Iterations of one window of an iterative job. */
  def iterations(job: String, window: String, n: Int): Unit =
    current.foreach(_.iterations(job, window, n))

  /** File sizes of one written table (or side dataset). */
  def files(table: String, sizes: Seq[Long]): Unit = current.foreach(_.files(table, sizes))

  private[metrics] def clear(r: Recorder): Unit = synchronized {
    if current.contains(r) then current = None
  }

final class Recorder(val sc: SparkContext, val listener: RunMetricsListener):
  private val collectedRows = mutable.TreeMap[String, (Long, Long)]() // site -> (calls, rows)
  private val notes = mutable.TreeMap[String, Long]()
  private val iterationRows = mutable.ArrayBuffer[(String, String, Int)]()
  private val fileSizes = mutable.TreeMap[String, Vector[Long]]()
  private val started = System.nanoTime()

  def collected(site: String, rows: Long): Unit = synchronized {
    val (c, n) = collectedRows.getOrElse(site, (0L, 0L))
    collectedRows(site) = (c + 1, n + rows)
  }

  def note(name: String, value: Long): Unit = synchronized {
    notes(name) = notes.get(name).fold(value)(math.max(_, value))
  }

  def iterations(job: String, window: String, n: Int): Unit = synchronized {
    iterationRows += ((job, window, n))
  }

  def files(table: String, sizes: Seq[Long]): Unit = synchronized {
    fileSizes(table) = sizes.toVector.sorted
  }

  /** Stops recording (bounded wait for the listener bus), unregisters the listener and returns the
    * metrics document.
    */
  def stop(): ujson.Obj = synchronized {
    if stopped.isEmpty then
      listener.awaitQuiet(quietMillis = 300L, maxMillis = 10000L)
      sc.removeSparkListener(listener)
      RunMetrics.clear(this)
      stopped = Some(toJson())
    stopped.get
  }

  private var stopped: Option[ujson.Obj] = None

  private def median(xs: Vector[Long]): Long =
    if xs.isEmpty then 0L else xs.sorted.apply((xs.size - 1) / 2)

  def toJson(): ujson.Obj = synchronized {
    val mem = ManagementFactory.getMemoryMXBean.getHeapMemoryUsage
    val rt = Runtime.getRuntime
    ujson.Obj(
      "schemaVersion" -> "spark-run-metrics-v1",
      "note" -> ("module-local measurement of one run; not a core contract; no thresholds are " +
        "implied; numbers are observations of this JVM and machine"),
      "listenerFlush" -> "bounded-quiet-wait",
      "wallClockMs" -> ((System.nanoTime() - started) / 1000000L).toDouble,
      "driverHeap" -> ujson.Obj(
        "usedBytesAtEnd" -> mem.getUsed.toDouble,
        "committedBytesAtEnd" -> mem.getCommitted.toDouble,
        "maxBytes" -> rt.maxMemory().toDouble
      ),
      "stages" -> ujson.Arr.from(listener.stageSnapshots()),
      "driverCollects" -> ujson.Arr.from(collectedRows.toVector.map { case (s, (c, n)) =>
        ujson.Obj("site" -> s, "calls" -> c.toDouble, "rows" -> n.toDouble)
      }),
      "iterations" -> ujson.Arr.from(iterationRows.toVector.sorted.map { (j, w, n) =>
        ujson.Obj("job" -> j, "windowKey" -> w, "iterations" -> n.toDouble)
      }),
      "files" -> ujson.Arr.from(fileSizes.toVector.map { (t, s) =>
        ujson.Obj(
          "table" -> t,
          "fileCount" -> s.size.toDouble,
          "totalBytes" -> s.sum.toDouble,
          "minBytes" -> s.headOption.getOrElse(0L).toDouble,
          "medianBytes" -> median(s).toDouble,
          "maxBytes" -> s.lastOption.getOrElse(0L).toDouble
        )
      }),
      "facts" -> ujson.Obj.from(notes.toVector.map((k, v) => k -> ujson.Num(v.toDouble)))
    )
  }

/** Per-stage-attempt aggregation of task metrics (see [[RunMetrics]]). */
final class RunMetricsListener extends SparkListener:
  private final class Acc:
    var tasks = 0L
    var executorRunTime = 0L
    var gcTime = 0L
    var shuffleReadBytes = 0L
    var shuffleReadRecords = 0L
    var shuffleWriteBytes = 0L
    var shuffleWriteRecords = 0L
    var memorySpilled = 0L
    var diskSpilled = 0L
    var peakExecutionMemory = 0L
    var inputBytes = 0L
    var inputRecords = 0L
    var outputBytes = 0L
    var outputRecords = 0L
    var resultSizeMax = 0L
    var resultSizeSum = 0L
    var durationMax = 0L
    val durations = mutable.ArrayBuffer[Long]()

  private val running = mutable.HashMap[(Int, Int), Acc]()
  private val done = mutable.ArrayBuffer[ujson.Obj]()
  @volatile private var lastEvent = System.nanoTime()

  override def onTaskEnd(e: SparkListenerTaskEnd): Unit = synchronized {
    lastEvent = System.nanoTime()
    val a = running.getOrElseUpdate((e.stageId, e.stageAttemptId), Acc())
    a.tasks += 1
    val d = Option(e.taskInfo).filter(_.finished).fold(0L)(_.duration)
    a.durations += d
    a.durationMax = math.max(a.durationMax, d)
    Option(e.taskMetrics).foreach { m =>
      a.executorRunTime += m.executorRunTime
      a.gcTime += m.jvmGCTime
      a.shuffleReadBytes += m.shuffleReadMetrics.totalBytesRead
      a.shuffleReadRecords += m.shuffleReadMetrics.recordsRead
      a.shuffleWriteBytes += m.shuffleWriteMetrics.bytesWritten
      a.shuffleWriteRecords += m.shuffleWriteMetrics.recordsWritten
      a.memorySpilled += m.memoryBytesSpilled
      a.diskSpilled += m.diskBytesSpilled
      a.peakExecutionMemory = math.max(a.peakExecutionMemory, m.peakExecutionMemory)
      a.inputBytes += m.inputMetrics.bytesRead
      a.inputRecords += m.inputMetrics.recordsRead
      a.outputBytes += m.outputMetrics.bytesWritten
      a.outputRecords += m.outputMetrics.recordsWritten
      a.resultSizeMax = math.max(a.resultSizeMax, m.resultSize)
      a.resultSizeSum += m.resultSize
    }
  }

  override def onStageCompleted(e: SparkListenerStageCompleted): Unit = synchronized {
    lastEvent = System.nanoTime()
    val info = e.stageInfo
    val a = running.remove((info.stageId, info.attemptNumber())).getOrElse(Acc())
    val sorted = a.durations.sorted
    val median = if sorted.isEmpty then 0L else sorted((sorted.size - 1) / 2)
    val duration = (for
      s <- info.submissionTime
      c <- info.completionTime
    yield c - s).getOrElse(-1L)
    done += ujson.Obj(
      "stageId" -> info.stageId.toDouble,
      "attempt" -> info.attemptNumber().toDouble,
      "name" -> Option(info.name).getOrElse("").take(160),
      "numTasks" -> info.numTasks.toDouble,
      "tasksObserved" -> a.tasks.toDouble,
      "failed" -> info.failureReason.nonEmpty,
      "durationMs" -> duration.toDouble,
      "executorRunTimeMs" -> a.executorRunTime.toDouble,
      "jvmGcTimeMs" -> a.gcTime.toDouble,
      "shuffleReadBytes" -> a.shuffleReadBytes.toDouble,
      "shuffleReadRecords" -> a.shuffleReadRecords.toDouble,
      "shuffleWriteBytes" -> a.shuffleWriteBytes.toDouble,
      "shuffleWriteRecords" -> a.shuffleWriteRecords.toDouble,
      "memoryBytesSpilled" -> a.memorySpilled.toDouble,
      "diskBytesSpilled" -> a.diskSpilled.toDouble,
      "peakExecutionMemoryMaxBytes" -> a.peakExecutionMemory.toDouble,
      "inputBytes" -> a.inputBytes.toDouble,
      "inputRecords" -> a.inputRecords.toDouble,
      "outputBytes" -> a.outputBytes.toDouble,
      "outputRecords" -> a.outputRecords.toDouble,
      "resultSizeMaxBytes" -> a.resultSizeMax.toDouble,
      "resultSizeSumBytes" -> a.resultSizeSum.toDouble,
      "taskDurationMaxMs" -> a.durationMax.toDouble,
      "taskDurationMedianMs" -> median.toDouble
    )
  }

  /** Completed stage records, in completion order. */
  def stageSnapshots(): Vector[ujson.Obj] = synchronized(done.toVector)

  /** Waits until no event arrived for `quietMillis`, at most `maxMillis` in total. */
  def awaitQuiet(quietMillis: Long, maxMillis: Long): Unit =
    val deadline = System.nanoTime() + maxMillis * 1000000L
    while System.nanoTime() < deadline &&
      System.nanoTime() - lastEvent < quietMillis * 1000000L
    do Thread.sleep(50L)
