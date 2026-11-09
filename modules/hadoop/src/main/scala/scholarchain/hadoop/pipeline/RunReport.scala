package scholarchain.hadoop.pipeline

import org.apache.hadoop.util.NativeCodeLoader

/** `hadoop-run-report-v1` (report/run-report.json) and the Spark dataset index
  * (`_export/datasets.json`, `hadoop-export-index-v1`) of one run. Keys are written in a fixed
  * order; maps in code-point key order.
  */
object RunReport:
  val Version = "hadoop-run-report-v1"
  val ExportVersion = "hadoop-export-index-v1"

  private def num(n: Long): ujson.Value = ujson.Num(n.toDouble)

  private def sortedObj(m: Map[String, Long]): ujson.Obj =
    ujson.Obj.from(m.toVector.sortBy(_._1).map((k, v) => k -> num(v)))

  private def countersObj(c: Map[String, Map[String, Long]]): ujson.Obj =
    ujson.Obj.from(c.toVector.sortBy(_._1).map((g, m) => g -> (sortedObj(m): ujson.Value)))

  private def rel(result: RunResult, p: java.nio.file.Path): String =
    result.layout.runRoot.relativize(p).toString.replace('\\', '/')

  private def opt(o: Option[String]): ujson.Value = o.fold[ujson.Value](ujson.Null)(ujson.Str(_))

  def render(
      req: PipelineRequest,
      settings: PipelineSettings,
      inputs: Vector[LocalPipeline.InputFile],
      result: RunResult
  ): String =
    val o = ujson.Obj(
      "schemaVersion" -> ujson.Str(Version),
      "runId" -> ujson.Str(result.layout.runId.value),
      "parentRunIds" -> ujson.Arr.from(result.parentRunIds.map(r => ujson.Str(r.value))),
      "snapshot" -> ujson.Str(result.layout.snapshot),
      "snapshotYear" -> num(req.seed.snapshotYear.toLong),
      "charset" -> ujson.Str(req.seed.charset.name),
      "stepVersion" -> ujson.Str(settings.stepVersion),
      "codeRevision" -> ujson.Str(req.codeRevision),
      "nativeCodeLoaded" -> ujson.Bool(NativeCodeLoader.isNativeCodeLoaded),
      "mapOutputCodec" -> ujson.Str(LocalJobConf.MapOutputCodec),
      "partitioner" -> ujson.Str(classOf[scholarchain.hadoop.io.StableHashPartitioner].getName),
      "reducers" -> num(settings.limits.reducers.toLong),
      "blockingVersion" -> ujson.Str(settings.blocking.version),
      "maxBlockSize" -> num(settings.blocking.maxBlockSize.toLong),
      "inputs" -> ujson.Arr.from(inputs.map { f =>
        ujson.Obj(
          "path" -> ujson.Str(f.relPath),
          "role" -> ujson.Str(f.role),
          "source" -> ujson.Str(f.sourceType.toString),
          "snapshot" -> ujson.Str(f.snapshot),
          "charset" -> ujson.Str(f.charset.name),
          "bytes" -> num(f.bytes),
          "sha256" -> ujson.Str(f.sha256)
        )
      }),
      "prolog" -> result.prolog.fold[ujson.Value](ujson.Null) { p =>
        ujson.Obj(
          "endOffset" -> num(p.endOffset),
          "declaredEncoding" -> opt(p.declaredEncoding),
          "doctypeSystemId" -> opt(p.doctypeSystemId),
          "byteOrderMark" -> ujson.Bool(p.byteOrderMark)
        )
      },
      "jobs" -> ujson.Arr.from(result.jobs.map { j =>
        ujson.Obj("job" -> ujson.Str(j.job.dirName), "counters" -> countersObj(j.counters))
      }),
      "datasets" -> ujson.Arr.from(result.datasets.map { d =>
        ujson.Obj(
          "job" -> ujson.Str(d.job.dirName),
          "dataset" -> ujson.Str(d.dataset.dirName),
          "schemaVersion" -> ujson.Str(d.dataset.schemaVersion),
          "internal" -> ujson.Bool(d.dataset.internal),
          "path" -> ujson.Str(rel(result, d.path)),
          "files" -> ujson.Arr.from(d.files.map(ujson.Str(_))),
          "records" -> num(d.records)
        )
      }),
      "maxima" -> ujson.Obj(
        "teams" -> num(result.taskStats.teams),
        "maxTeamSize" -> num(result.taskStats.maxTeamSize),
        "largestPairExpansion" -> num(result.taskStats.largestPairExpansion),
        "largestOversizeTeam" -> num(result.taskStats.largestOversizeTeam),
        "pairsEmitted" -> num(result.taskStats.pairsEmitted),
        "blocks" -> num(result.blockStats.blocks),
        "largestBlockKey" -> opt(result.blockStats.largestBlockKey),
        "largestBlockSize" -> num(result.blockStats.largestBlockSize),
        "peakBufferedMembers" -> num(result.blockStats.peakBufferedMembers),
        "identifierGroups" -> num(result.groupStats.groups),
        "largestIdentifierGroup" -> num(result.groupStats.largestGroupMemberCount),
        "peakRetainedGroupMembers" -> num(result.groupStats.peakRetainedMembers),
        "peakOpenRecords" -> num(result.groupStats.peakOpenRecords)
      ),
      "limits" -> ujson.Obj.from(settings.canonicalLines.map { l =>
        val i = l.indexOf('=')
        l.substring(0, i) -> (ujson.Str(l.substring(i + 1)): ujson.Value)
      })
    )
    ujson.write(o, indent = 2)

  /** Spark-facing index of every dataset of the run (paths relative to the run; `internal` marks
    * hadoop-only intermediates).
    */
  def exportIndex(result: RunResult): String =
    val o = ujson.Obj(
      "schemaVersion" -> ujson.Str(ExportVersion),
      "runId" -> ujson.Str(result.layout.runId.value),
      "parentRunIds" -> ujson.Arr.from(result.parentRunIds.map(r => ujson.Str(r.value))),
      "datasets" -> ujson.Arr.from(result.datasets.map { d =>
        ujson.Obj(
          "job" -> ujson.Str(d.job.dirName),
          "dataset" -> ujson.Str(d.dataset.dirName),
          "schemaVersion" -> ujson.Str(d.dataset.schemaVersion),
          "internal" -> ujson.Bool(d.dataset.internal),
          "path" -> ujson.Str(rel(result, d.path)),
          "partitioner" -> ujson.Str("sha256(group key) mod reducers"),
          "records" -> num(d.records)
        )
      })
    )
    ujson.write(o, indent = 2)
