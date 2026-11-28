package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.{coalesce, col, concat_ws, explode, lit, sum}
import org.apache.spark.sql.types.StringType

/** Logical-row comparison of two completed RunCollaborationAnalysis output directories (SPEC 1.4:
  * v1 and v2 outputs are compared by LOGICAL ROWS, never by digests), by test-engineer:
  *
  * {{{
  * CompareLogicalRows --a /ABSOLUTE/OUT_A --b /ABSOLUTE/OUT_B --report /ABSOLUTE/NEW/report.json
  * }}}
  *
  * A and B are `--out` directories (run-summary.json, export-manifest.json,
  * run_id=<runId>/<table>/...). A may be an approved-milestone v1 run, B a c2 v2 run (or any two
  * runs). For every table in both manifests:
  *   - UNCHANGED schema version: every row is decoded with the table's core codec
  *     ([[ExportEvidence.ComparisonEntries]]: the 34 pre-repair tables, the three repair-01
  *     structure tables component_window_summary, researcher_structure_change and
  *     window_partition_comparison, and the `--er-link-run` table `authorship_affiliation`,
  *     authorship-affiliation-v1) and reduced to its run-independent line
  *     ([[ExportEvidence.canonicalLineWith]], this suite's own row walker and
  *     [[ScaleOracle.runIndependentLine]]); the two line MULTISETS are compared exactly (duplicate
  *     rows count; counts of the lines only in A and only in B, and the five code-point-smallest
  *     differing lines of each side as samples). The line keeps EVERY field of the core record
  *     except the normalized run-ID fields listed under "Normalization". The manifest's schema
  *     version must equal the version the mapped codec decodes, else the table is UNSUPPORTED.
  *   - CHANGED schema, with the documented field mapping (both versions must be listed):
  *     - `integrity_violation` (graph-integrity-violation-v1 <-> v2): rows projected to (code,
  *       windowKey, subjectId) with summed `count` (v2's cause and scope are dropped; v2's split
  *       MALFORMED_REFERENCE rows sum to v1's count-2 row);
  *     - `affiliated_with`, `has_topic` (graph-edge-v1 <-> graph-edge-v2): edges flattened to
  *       (edgeType, fromId, toId, evidenceId): v1 by exploding `evidenceIds`, v2 by joining the
  *       edge table with its `<table>_evidence` side table on `edgeId` (edge IDs differ by design;
  *       v1 has no window column and v2 edges are unwindowed);
  *     - any other changed schema (or other version pair) has no documented mapping and is
  *       UNSUPPORTED (below).
  *   - ROW COUNTS: every compared table's rows read from disk (streamed lines for line comparisons,
  *     table rows for projections) must equal the manifest `rowCount` of that side; otherwise the
  *     table is NOT EQUAL (`rowCountProblems`), even when the lines agree (for example a missing
  *     table directory while the manifest claims rows).
  *   - Tables in ONLY ONE manifest:
  *     - no mapping at all: UNSUPPORTED;
  *     - an expected v1 -> v2 table ([[ExpectedNewInV2]]: `affiliated_with_evidence` and
  *       `has_topic_evidence`, the graph-edge-evidence-v1 side tables introduced with
  *       graph-edge-v2, SPEC-P6-SCALE-V2 section 5) when, on the side that has it, its edge table
  *       is graph-edge-v2 and the other side's edge table is graph-edge-v1: listed (`expectedNew`),
  *       not compared on its own (its rows are compared through the edge projection), counted
  *       against its manifest rowCount; equal when the count agrees;
  *     - any other mapped table (for example `authorship_affiliation` in a run with `--er-link-run`
  *       against a run without it, or a repair-01 structure table against a pre-repair run): NOT
  *       EQUAL, mode `only-in-a` / `only-in-b` with a `reason` (no structure table is exempt).
  *   - UNSUPPORTED (mode `unsupported`, with a `reason`): a table name without a logical-row
  *     mapping, a manifest entry without a string `schemaVersion` or numeric `rowCount`, a manifest
  *     schema version the mapped codec does not decode, or a schema change without a documented
  *     projection. Such a table is never skipped and never reported as merely "not equal": it is
  *     listed in `unsupportedTables`, the summary line names it under "unsupported tables",
  *     `outcome` is `UNSUPPORTED` and the exit code is 4.
  *   - MANIFEST PROBLEMS (`manifestProblems`): an export manifest without a string `schemaVersion`,
  *     without a `tables` array, with an entry without a string `tableName`, with a table listed
  *     twice, or without `dataScope` / `scratchCandidate` / `windows`. The report is still written;
  *     `outcome` is `UNSUPPORTED` and the exit code is 4. (Unreadable JSON or a missing run-summary
  *     `runId` still crashes: exit 3 without a report.)
  *   - `stage_count` is compared as lines (its schema is unchanged); additionally the counters are
  *     listed by (stage, counter, windowKey) where their values differ or exist on one side only.
  *   - The export manifests (v1 or v2) are compared on their shared descriptive fields: dataScope,
  *     scratchCandidate and the window population records.
  *
  * Normalization (the ONLY fields removed before lines are compared; nothing derived from content,
  * such as affiliationId, workLinkId, membershipId, edgeId or supportRef, is ever normalized):
  *   - `provenance.runId` of the row: always (the run-independent line of SPEC-P6-SCALE-V2 1.1; a
  *     row that embeds its run ID anywhere else is rejected, mode `error`);
  *   - `inputRunIds` of EVERY `provenance` object at any depth: only with `--ignore-input-run-ids
  *     true` ([[withoutInputRunIds]]).
  *
  * authorship-affiliation-v1 carries run IDs ONLY in `provenance.runId` and
  * `provenance.inputRunIds` (core `AuthorshipAffiliation`, SPEC-P6-UPSTREAM-LINKS section 3: no
  * `erRunId` field; `affiliationId`, `workLinkId` and `membershipId` are run-independent content
  * digests; the producer's `provenance.supportRef` is `source-authorship:<ref>|<workLinkId>`), so
  * it is normalized exactly like every other table.
  *
  * Reads are distributed: rows reach the driver partition by partition (at most ~500 rows per
  * partition, `toLocalIterator`), never as a whole-table collect; the driver keeps one hash and
  * count per distinct line. The JSON report is deterministic (sorted keys and entries, no times),
  * written to a NEW file (an existing file is never overwritten). Report schema
  * `te-compare-logical-rows-v2` (v1 plus `outcome`, `unsupportedTables`, `manifestProblems`,
  * `normalizedFields`, `rowCountProblems`, `expectedNew` and the `unsupported` mode). Exit codes
  * (`outcome`):
  *   - 0 `EQUAL`: every table is supported and every compared table, projection, row count and the
  *     manifest projection are equal, and no mapped table is missing from one side unexpectedly;
  *   - 3 `DIFFERENT`: everything is supported and something differs (lines, row counts, a mapped
  *     table on one side only), or a supported table could not be read or decoded (mode `error`,
  *     never silently);
  *   - 4 `UNSUPPORTED`: at least one table is unsupported or a manifest has problems (takes
  *     precedence over 3; the other tables are still compared and reported). New in v2: v1 reported
  *     these as `error` with 3, or crashed;
  *   - 2 on a usage error (3 if the comparison itself crashes).
  *
  * The Spark session is local only (spark.master property, else local[2]).
  */
object CompareLogicalRows:
  private val Sep = "\u001f"
  private val NullMark = "␀"
  private val Samples = 5

  val ExitEqual = 0
  val ExitDifferent = 3
  val ExitUnsupported = 4

  /** The normalized fields, as recorded in the report (`normalizedFields`). */
  val AlwaysNormalized: Vector[String] = Vector("provenance.runId")
  val OptionNormalized: Vector[String] = Vector("provenance.inputRunIds (every provenance object)")

  /** Version pairs with a documented projection (changed schema). */
  val IntegrityVersions: Set[String] =
    Set("graph-integrity-violation-v1", "graph-integrity-violation-v2")
  val EdgeVersions: Set[String] = Set("graph-edge-v1", "graph-edge-v2")
  val EdgeTables: Set[String] = Set("affiliated_with", "has_topic")

  /** Side tables expected in a v2 run only (v1 -> v2 comparison): table -> its edge table. They
    * hold the evidence of graph-edge-v2 edges (SPEC-P6-SCALE-V2 section 5; `Tables.EdgeEvidence`)
    * and do not exist with graph-edge-v1, whose edges carry `evidenceIds` inline; the v1 <-> v2
    * edge projection (`edgeStream`) already compares their rows. No other table is exempt.
    */
  val ExpectedNewInV2: Map[String, String] = Map(
    "affiliated_with_evidence" -> "affiliated_with",
    "has_topic_evidence" -> "has_topic"
  )

  /** Streams lines to a consumer and returns how many were streamed. */
  type LineStream = (String => Unit) => Long

  private val Empty: LineStream = _ => 0L

  /** Per-table result: equal, different (including a read/decode error), or unsupported. */
  enum Status:
    case Equal, Different, Unsupported

  private def field(v: ujson.Value, k: String): Option[ujson.Value] = v.objOpt.flatMap(_.get(k))
  private def strField(v: ujson.Value, k: String): Option[String] = field(v, k).flatMap(_.strOpt)

  final case class Side(
      label: String,
      out: Path,
      runId: String,
      manifest: ujson.Value,
      run: RunOutput
  ):
    private lazy val entryList: Option[Vector[ujson.Value]] =
      field(manifest, "tables").flatMap(_.arrOpt).map(_.toVector)
    private lazy val names: Vector[Option[String]] =
      entryList.getOrElse(Vector()).map(e => strField(e, "tableName"))
    lazy val tables: Map[String, ujson.Value] =
      entryList.getOrElse(Vector()).flatMap(e => strField(e, "tableName").map(_ -> e)).toMap
    def versionOpt(t: String): Option[String] =
      tables.get(t).flatMap(strField(_, "schemaVersion"))
    def rowsOpt(t: String): Option[Long] =
      tables.get(t).flatMap(field(_, "rowCount")).flatMap(_.numOpt).map(_.toLong)
    def version(t: String): String =
      versionOpt(t).getOrElse(throw IllegalStateException(s"$label: $t has no schemaVersion"))
    def tableDir(t: String): Path = out.resolve(s"run_id=$runId").resolve(t)
    def hasData(t: String): Boolean = ExportEvidence.filesBelow(tableDir(t)).nonEmpty

    /** Problems of the manifest itself (reported, never thrown). */
    lazy val problems: Vector[String] =
      val duplicates = names.flatten.groupBy(identity).collect {
        case (n, ns) if ns.size > 1 => s"table $n is listed ${ns.size} times"
      }
      val p = Vector(
        Option.when(strField(manifest, "schemaVersion").isEmpty)("no string schemaVersion"),
        Option.when(entryList.isEmpty)("no tables array"),
        Option.when(names.exists(_.isEmpty))("a table entry has no string tableName"),
        Option.when(strField(manifest, "dataScope").isEmpty)("no string dataScope"),
        Option.when(field(manifest, "scratchCandidate").flatMap(_.boolOpt).isEmpty)(
          "no boolean scratchCandidate"
        ),
        Option.when(field(manifest, "windows").flatMap(_.arrOpt).isEmpty)("no windows array")
      ).flatten ++ duplicates.toVector.sorted
      p.map(x => s"$label: export manifest: $x")

    /** The table as written (schema discovered from the files; path-only partition dropped). */
    def raw(t: String): Option[DataFrame] =
      Option.when(hasData(t))(
        run.spark.read.parquet(tableDir(t).toString).drop("windowPartition")
      )

    /** Rows of the table on disk (0 when it has no data files). */
    def diskRows(t: String): Long = raw(t).fold(0L)(_.count())

  private val LineFns: Map[String, ExportEvidence.LineFn] =
    ExportEvidence.ComparisonEntries.map((t, e) => t -> e.line)

  /** One string column `line` per row: the columns joined with a separator, null marked. */
  private def joined(df: DataFrame, cols: Seq[String]): DataFrame =
    val parts = cols.map(c => coalesce(col(c).cast(StringType), lit(NullMark)))
    df.select(concat_ws(Sep, parts*).as("line"))

  private def dfStream(df: DataFrame): LineStream = f =>
    val n = df.count()
    val parts = math.max(1L, (n + 499L) / 500L).toInt
    df.repartition(parts).toLocalIterator().asScala.foreach(r => f(r.getString(0)))
    n

  private def lineStream(s: Side, t: String): LineStream =
    if Files.isDirectory(s.tableDir(t)) then f => ExportEvidence.linesWith(LineFns, s.run, t)(f)
    else Empty

  /** The run-independent line with `inputRunIds` removed from EVERY `provenance` object at any
    * depth (the opt-in projection that lets runs with and without `--er-link-run`, whose parent run
    * lists differ, be compared row by row). Nothing else changes.
    */
  def withoutInputRunIds(line: String): String =
    def walk(v: ujson.Value): Unit = v match
      case o: ujson.Obj =>
        o.value.get("provenance") match
          case Some(p: ujson.Obj) => p.value.remove("inputRunIds")
          case _                  => ()
        o.value.values.foreach(walk)
      case a: ujson.Arr => a.value.foreach(walk)
      case _            => ()
    val v = ujson.read(line)
    walk(v)
    ujson.write(v)

  private def projected(s: LineStream, ignoreInputRunIds: Boolean): LineStream =
    if !ignoreInputRunIds then s else f => s(l => f(withoutInputRunIds(l)))

  private def integrityStream(s: Side): LineStream =
    s.raw("integrity_violation").fold(Empty) { df =>
      dfStream(
        joined(
          df.groupBy("code", "windowKey", "subjectId").agg(sum(col("count")).as("n")),
          Seq("code", "windowKey", "subjectId", "n")
        )
      )
    }

  private def edgeStream(s: Side, t: String): LineStream =
    val cols = Seq("edgeType", "fromId", "toId", "evidenceId")
    s.version(t) match
      case "graph-edge-v1" =>
        s.raw(t).fold(Empty) { df =>
          dfStream(
            joined(
              df.select(col("edgeType"), col("fromId"), col("toId"), explode(col("evidenceIds")))
                .toDF(cols*),
              cols
            )
          )
        }
      case "graph-edge-v2" =>
        (s.raw(t), s.raw(s"${t}_evidence")) match
          case (None, _)       => Empty
          case (Some(_), None) =>
            throw IllegalStateException(s"${s.label}: $t has edges but no ${t}_evidence rows")
          case (Some(edges), Some(evid)) =>
            val e = edges.select("edgeId", "edgeType", "fromId", "toId")
            dfStream(joined(e.join(evid.select("edgeId", "evidenceId"), Seq("edgeId")), cols))
      case other => throw IllegalStateException(s"${s.label}: $t has unmapped version $other")

  final case class Diff(
      rowsA: Long,
      rowsB: Long,
      distinctA: Int,
      distinctB: Int,
      onlyInA: Long,
      onlyInB: Long,
      samplesA: Vector[String],
      samplesB: Vector[String]
  ):
    def equal: Boolean = onlyInA == 0L && onlyInB == 0L

  /** Exact multiset comparison of two line streams (by line hash, then samples by a second pass).
    */
  def compare(a: LineStream, b: LineStream): Diff =
    def counts(s: LineStream): (Long, Map[String, Long]) =
      val m = mutable.HashMap[String, Long]()
      val n = s { l =>
        val h = ScaleOracle.lineHash(l)
        m(h) = m.getOrElse(h, 0L) + 1L
      }
      (n, m.toMap)
    val (na, ca) = counts(a)
    val (nb, cb) = counts(b)
    val keys = ca.keySet ++ cb.keySet
    def extra(x: Map[String, Long], y: Map[String, Long]): Map[String, Long] =
      keys.iterator
        .map(k => k -> (x.getOrElse(k, 0L) - y.getOrElse(k, 0L)))
        .filter(_._2 > 0L)
        .toMap
    val extraA = extra(ca, cb)
    val extraB = extra(cb, ca)
    def samples(s: LineStream, want: Set[String]): Vector[String] =
      if want.isEmpty then Vector.empty
      else
        val acc = mutable.TreeSet.empty[String](using ScaleOracle.CodePointOrdering)
        s { l =>
          if want.contains(ScaleOracle.lineHash(l)) then
            acc += l
            if acc.size > Samples then acc -= acc.last
        }
        acc.toVector.map(_.take(2000))
    Diff(
      na,
      nb,
      ca.size,
      cb.size,
      extraA.values.sum,
      extraB.values.sum,
      samples(a, extraA.keySet),
      samples(b, extraB.keySet)
    )

  private def num(x: Long): ujson.Value = ujson.Num(x.toDouble)

  private def diffJson(d: Diff): ujson.Obj = ujson.Obj(
    "equal" -> ujson.Bool(d.equal),
    "linesA" -> num(d.rowsA),
    "linesB" -> num(d.rowsB),
    "distinctA" -> num(d.distinctA.toLong),
    "distinctB" -> num(d.distinctB.toLong),
    "onlyInA" -> num(d.onlyInA),
    "onlyInB" -> num(d.onlyInB),
    "samplesOnlyInA" -> ujson.Arr.from(d.samplesA.map(ujson.Str(_))),
    "samplesOnlyInB" -> ujson.Arr.from(d.samplesB.map(ujson.Str(_)))
  )

  /** (stage, counter, windowKey) -> value of a side's stage_count table. */
  private def counters(s: Side): Map[(String, String, String), String] =
    s.raw("stage_count").fold(Map.empty[(String, String, String), String]) { df =>
      val acc = mutable.HashMap[(String, String, String), String]()
      dfStream(joined(df, Seq("stage", "counter", "windowKey", "value"))) { l =>
        l.split(Sep, -1) match
          case Array(st, c, w, v) => acc((st, c, w)) = v
          case _                  => throw IllegalStateException(s"bad counter line $l")
      }
      acc.toMap
    }

  private def manifestProjection(s: Side): Vector[String] =
    val m = s.manifest
    val windows = field(m, "windows").flatMap(_.arrOpt).map(_.toVector).getOrElse(Vector())
    val scratch = field(m, "scratchCandidate").flatMap(_.boolOpt).fold("<missing>")(_.toString)
    Vector(
      s"dataScope=${strField(m, "dataScope").getOrElse("<missing>")}",
      s"scratchCandidate=$scratch"
    ) ++ windows.map(w => "window=" + ujson.write(w)).sorted

  private def side(spark: SparkSession, label: String, out: Path): Side =
    def read(name: String) = ujson.read(Files.readString(out.resolve(name), UTF_8))
    val runId = read("run-summary.json")("runId").str
    Side(label, out, runId, read("export-manifest.json"), RunOutput(spark, out, runId, -1))

  private def unsupported(base: ujson.Obj, reason: String): (ujson.Obj, Status) =
    base("mode") = ujson.Str("unsupported")
    base("reason") = ujson.Str(reason)
    (base, Status.Unsupported)

  private def errorEntry(base: ujson.Obj, e: Throwable): (ujson.Obj, Status) =
    base("mode") = ujson.Str("error")
    base("error") = ujson.Str(s"${e.getClass.getSimpleName}: ${e.getMessage}")
    (base, Status.Different)

  private def strs(xs: Seq[String]): ujson.Arr = ujson.Arr.from(xs.map(ujson.Str(_)))

  private def missingFields(s: Side, t: String): Vector[String] =
    Vector(
      Option.when(s.versionOpt(t).isEmpty)(s"${s.label}: no string schemaVersion"),
      Option.when(s.rowsOpt(t).isEmpty)(s"${s.label}: no numeric rowCount")
    ).flatten

  /** One table present in both manifests. */
  private def bothSides(
      a: Side,
      b: Side,
      t: String,
      base: ujson.Obj,
      ignoreInputRunIds: Boolean
  ): (ujson.Obj, Status) =
    (a.versionOpt(t), b.versionOpt(t), a.rowsOpt(t), b.rowsOpt(t)) match
      case (Some(va), Some(vb), Some(ra), Some(rb)) =>
        base("schemaVersionA") = ujson.Str(va)
        base("schemaVersionB") = ujson.Str(vb)
        base("manifestRowsA") = num(ra)
        base("manifestRowsB") = num(rb)
        def run(mode: String, d: => Diff, read: Diff => (Long, Long)): (ujson.Obj, Status) =
          try
            val diff = d
            val (da, db) = read(diff)
            val problems = Vector(
              Option.when(da != ra)(s"A: $da rows read, manifest rowCount $ra"),
              Option.when(db != rb)(s"B: $db rows read, manifest rowCount $rb")
            ).flatten
            base("mode") = ujson.Str(mode)
            base("comparison") = diffJson(diff)
            if problems.nonEmpty then base("rowCountProblems") = strs(problems)
            (base, if diff.equal && problems.isEmpty then Status.Equal else Status.Different)
          catch case NonFatal(e) => errorEntry(base, e)
        val tableRows: Diff => (Long, Long) = _ => (a.diskRows(t), b.diskRows(t))
        if va == vb then
          ExportEvidence.ComparisonEntries.get(t) match
            case None => unsupported(base, s"no logical-row mapping (core codec) for table $t")
            case Some(e) if e.schemaVersion != va =>
              unsupported(base, s"table $t has schema $va; its mapping decodes ${e.schemaVersion}")
            case Some(_) =>
              val lineMode = if ignoreInputRunIds then "lines-without-inputRunIds" else "lines"
              run(
                lineMode,
                compare(
                  projected(lineStream(a, t), ignoreInputRunIds),
                  projected(lineStream(b, t), ignoreInputRunIds)
                ),
                d => (d.rowsA, d.rowsB)
              )
        else if t == "integrity_violation" && IntegrityVersions(va) && IntegrityVersions(vb) then
          run(
            "projection:code,windowKey,subjectId,sum(count)",
            compare(integrityStream(a), integrityStream(b)),
            tableRows
          )
        else if EdgeTables(t) && EdgeVersions(va) && EdgeVersions(vb) then
          run(
            "projection:edgeType,fromId,toId,evidenceId",
            compare(edgeStream(a, t), edgeStream(b, t)),
            tableRows
          )
        else unsupported(base, s"schema changed ($va -> $vb) without a documented mapping")
      case _ =>
        val missing = missingFields(a, t) ++ missingFields(b, t)
        unsupported(base, s"manifest entry of $t is incomplete: ${missing.mkString("; ")}")

  /** One table present only in the manifest of side `s` (`other` lacks it). */
  private def oneSide(s: Side, other: Side, t: String, base: ujson.Obj): (ujson.Obj, Status) =
    val tag = s.label.toLowerCase
    base("mode") = ujson.Str(s"only-in-$tag")
    s.versionOpt(t).foreach(v => base(s"schemaVersion${s.label}") = ujson.Str(v))
    s.rowsOpt(t).foreach(n => base(s"rows${s.label}") = num(n))
    val expected = ExpectedNewInV2.get(t).exists { edge =>
      val here = s.versionOpt(edge).contains("graph-edge-v2")
      here && other.versionOpt(edge).contains("graph-edge-v1")
    }
    def incomplete = missingFields(s, t).mkString("; ")
    (s.versionOpt(t), s.rowsOpt(t)) match
      case _ if !ExportEvidence.ComparisonEntries.contains(t) =>
        val reason = s"no logical-row mapping (core codec) for table $t (only in ${s.label})"
        unsupported(base, reason)
      case (Some(_), Some(rows)) if expected =>
        base("expectedNew") = ujson.Str(
          s"graph-edge-v2 side table of ${ExpectedNewInV2(t)} (graph-edge-v1 in ${other.label}); " +
            "its rows are compared through the edge projection"
        )
        try
          val read = s.diskRows(t)
          if read == rows then (base, Status.Equal)
          else
            base("rowCountProblems") = strs(
              Vector(s"${s.label}: $read rows read, manifest rowCount $rows")
            )
            (base, Status.Different)
        catch case NonFatal(e) => errorEntry(base, e)
      case (Some(_), Some(_)) =>
        base("reason") = ujson.Str(
          s"mapped table present in ${s.label} only (not an expected v1 -> v2 table): " +
            "the runs differ"
        )
        (base, Status.Different)
      case _ => unsupported(base, s"manifest entry of $t is incomplete: $incomplete")

  /** Compares A and B and writes the report; returns the exit code (0 equal, 3 different, 4
    * unsupported table or manifest problem; see the object doc). With `ignoreInputRunIds` (opt-in;
    * default false = the unchanged behaviour), unchanged-schema tables are compared on lines
    * without `provenance.inputRunIds` ([[withoutInputRunIds]]), and the report records
    * `"ignoreProvenanceInputRunIds": true`.
    */
  def compareRuns(
      spark: SparkSession,
      outA: Path,
      outB: Path,
      report: Path,
      ignoreInputRunIds: Boolean = false
  ): Int =
    val a = side(spark, "A", outA)
    val b = side(spark, "B", outB)
    val names = (a.tables.keySet ++ b.tables.keySet).toVector.sorted
    val entries = names.map { t =>
      val base = ujson.Obj("table" -> ujson.Str(t))
      (a.tables.get(t), b.tables.get(t)) match
        case (Some(_), None) => oneSide(a, b, t, base)
        case (None, Some(_)) => oneSide(b, a, t, base)
        case _               => bothSides(a, b, t, base, ignoreInputRunIds)
    }
    val (ca, cb) = (counters(a), counters(b))
    val counterDiffs = (ca.keySet ++ cb.keySet).toVector
      .filter(k => ca.get(k) != cb.get(k))
      .sorted
      .map { case k @ (st, c, w) =>
        ujson.Obj(
          "stage" -> ujson.Str(st),
          "counter" -> ujson.Str(c),
          "windowKey" -> ujson.Str(w),
          "a" -> ca.get(k).fold[ujson.Value](ujson.Null)(ujson.Str(_)),
          "b" -> cb.get(k).fold[ujson.Value](ujson.Null)(ujson.Str(_))
        )
      }
    val (ma, mb) = (manifestProjection(a), manifestProjection(b))
    val manifestEqual = ma == mb
    val manifestProblems = a.problems ++ b.problems
    def tablesWith(s: Status) = entries.filter(_._2 == s).map(_._1("table").str)
    val unsupportedTables = tablesWith(Status.Unsupported)
    val differing = tablesWith(Status.Different)
    val incomplete = unsupportedTables.nonEmpty || manifestProblems.nonEmpty
    val allEqual = !incomplete && differing.isEmpty && manifestEqual
    val (outcome, code) =
      if incomplete then ("UNSUPPORTED", ExitUnsupported)
      else if allEqual then ("EQUAL", ExitEqual)
      else ("DIFFERENT", ExitDifferent)
    val normalized = AlwaysNormalized ++ (if ignoreInputRunIds then OptionNormalized else Vector())
    def manifestVersion(s: Side): ujson.Value =
      strField(s.manifest, "schemaVersion").fold[ujson.Value](ujson.Null)(ujson.Str(_))
    val doc = ujson.Obj(
      "schemaVersion" -> ujson.Str("te-compare-logical-rows-v2"),
      "note" -> ujson.Str(
        "logical-row comparison by test-engineer (SPEC-P6-SCALE-V2 1.4); unchanged schemas by " +
          "run-independent lines, changed schemas by the documented projections; " +
          "stage counter differences are listed by name; tables without a mapping and " +
          "manifest problems are UNSUPPORTED (exit 4), never skipped"
      ),
      "a" -> ujson.Obj(
        "out" -> ujson.Str(outA.toString),
        "runId" -> ujson.Str(a.runId),
        "exportManifestSchemaVersion" -> manifestVersion(a)
      ),
      "b" -> ujson.Obj(
        "out" -> ujson.Str(outB.toString),
        "runId" -> ujson.Str(b.runId),
        "exportManifestSchemaVersion" -> manifestVersion(b)
      ),
      "normalizedFields" -> strs(normalized),
      "tables" -> ujson.Arr.from(entries.map(_._1)),
      "stageCounterDifferences" -> ujson.Arr.from(counterDiffs),
      "manifest" -> ujson.Obj(
        "equal" -> ujson.Bool(manifestEqual),
        "onlyInA" -> strs(ma.diff(mb)),
        "onlyInB" -> strs(mb.diff(ma))
      ),
      "manifestProblems" -> strs(manifestProblems),
      "unsupportedTables" -> strs(unsupportedTables),
      "allEqual" -> ujson.Bool(allEqual),
      "outcome" -> ujson.Str(outcome)
    )
    if ignoreInputRunIds then doc("ignoreProvenanceInputRunIds") = ujson.Bool(true)
    Files.writeString(
      report,
      ujson.write(doc, indent = 2) + "\n",
      UTF_8,
      StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE
    )
    println(s"report: $report")
    println(
      summaryLine(
        allEqual,
        differing,
        unsupportedTables,
        manifestEqual,
        counterDiffs.size,
        manifestProblems.size
      )
    )
    println(s"outcome=$outcome (exit $code)")
    if unsupportedTables.nonEmpty then
      System.err.println(
        s"error: unsupported tables (no logical-row mapping): ${unsupportedTables.mkString(", ")}"
      )
    manifestProblems.foreach(p => System.err.println(s"error: $p"))
    code

  /** The one-line summary: differing and unsupported tables are listed separately. */
  def summaryLine(
      allEqual: Boolean,
      differing: Seq[String],
      unsupportedTables: Seq[String],
      manifestEqual: Boolean,
      counterDifferences: Int,
      manifestProblems: Int
  ): String =
    s"allEqual=$allEqual; tables not equal: ${differing.mkString(", ")}; " +
      s"unsupported tables: ${unsupportedTables.mkString(", ")}; " +
      s"manifest equal=$manifestEqual; stage counter differences: $counterDifferences; " +
      s"manifest problems: $manifestProblems"

  def main(args: Array[String]): Unit =
    val code = parse(args.toVector) match
      case Left(e) =>
        System.err.println(s"error: $e")
        System.err.println(
          "usage: CompareLogicalRows --a /ABSOLUTE/OUT_A --b /ABSOLUTE/OUT_B " +
            "--report /ABSOLUTE/NEW/report.json [--ignore-input-run-ids true|false]"
        )
        2
      case Right((outA, outB, report, ignoreInputRunIds)) =>
        val master = sys.props.getOrElse("spark.master", "local[2]")
        if !master.startsWith("local") then
          System.err.println(s"error: master $master is not local (D8)")
          2
        else
          val owned =
            SparkSession.getActiveSession.isEmpty && SparkSession.getDefaultSession.isEmpty
          val spark = SparkSession
            .builder()
            .appName("te-compare-logical-rows")
            .master(master)
            .config("spark.ui.enabled", "false")
            .config("spark.driver.maxResultSize", "1m")
            .getOrCreate()
          try
            if !sys.props.contains("spark.sql.autoBroadcastJoinThreshold") then
              spark.conf.set("spark.sql.autoBroadcastJoinThreshold", "-1")
            compareRuns(spark, outA, outB, report, ignoreInputRunIds)
          catch
            case NonFatal(e) =>
              System.err.println(s"comparison failed: ${e.getClass.getName}: ${e.getMessage}")
              e.printStackTrace()
              3
          finally if owned then spark.stop()
    if code != 0 then sys.exit(code)

  private def parse(args: Vector[String]): Either[String, (Path, Path, Path, Boolean)] =
    val pairs = args.grouped(2).toVector
    if pairs.exists(_.size != 2) || pairs.exists(p => !p.head.startsWith("--")) then
      Left("options are --name value")
    else
      val o = pairs.map(p => p(0) -> p(1)).toMap
      val unknown = o.keySet -- Set("--a", "--b", "--report", "--ignore-input-run-ids")
      val ignore = o.get("--ignore-input-run-ids").fold(Option(false))(_.toBooleanOption)
      (o.get("--a"), o.get("--b"), o.get("--report")) match
        case _ if unknown.nonEmpty       => Left(s"unknown option ${unknown.mkString(", ")}")
        case _ if ignore.isEmpty         => Left("--ignore-input-run-ids must be true or false")
        case (Some(a), Some(b), Some(r)) =>
          val (pa, pb, pr) = (Path.of(a), Path.of(b), Path.of(r))
          if !(pa.isAbsolute && pb.isAbsolute && pr.isAbsolute) then
            Left("--a, --b and --report must be absolute paths")
          else if !Files.isDirectory(pa) || !Files.isDirectory(pb) then
            Left("--a and --b must be existing output directories")
          else if Files.exists(pr) then Left(s"--report $pr exists (never overwritten)")
          else if pr.getParent == null || !Files.isDirectory(pr.getParent) then
            Left("the directory of --report must exist")
          else Right((pa, pb, pr, ignore.contains(true)))
        case _ => Left("--a, --b and --report are required")
