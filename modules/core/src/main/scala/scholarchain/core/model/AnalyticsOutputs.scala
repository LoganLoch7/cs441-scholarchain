package scholarchain.core.model

import scala.util.control.NonFatal

import scholarchain.core.enums.{CollaborationMetric, ConsumerFormatStatus, ConsumerTarget}
import scholarchain.core.enums.{ConsumerVerificationStatus, DataScope, KeyRole, OutputKind}
import scholarchain.core.enums.{SummaryDocumentType, TemporalLimitation}
import scholarchain.core.id.{ChunkId, CodePointOrder, Hashing, RunId, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, ColumnType, SchemaVersion}
import scholarchain.core.time.{WindowKey, WindowSpec}
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Change of one metric of one subject between two windows (D4, D6).
  *
  *   - A value is `None` when the subject is ABSENT from that window; absent is never 0.
  *   - `limitations` must contain every window limitation of [[WindowKey.comparability]] and may
  *     add others (INCOMPLETE_GRAPH, UNCONVERGED_INPUT, DIFFERENT_METRIC_VERSION).
  *   - `comparable` iff `limitations` is empty: a non-comparable delta always states why.
  *   - `delta = laterValue - earlierValue` iff comparable and both values are present.
  *   - `dataScope`: REAL_SAMPLE deltas are descriptive only; D4 forbids claims of temporal change
  *     from the real sample (enforced by review and reporting, not by this record).
  */
final case class TemporalDelta(
    subjectId: StableRef,
    metric: CollaborationMetric,
    earlierWindowKey: WindowKey,
    laterWindowKey: WindowKey,
    earlierValue: Option[Double] = None,
    laterValue: Option[Double] = None,
    delta: Option[Double] = None,
    comparable: Boolean,
    limitations: Vector[TemporalLimitation],
    dataScope: DataScope,
    metricVersion: String,
    provenance: Provenance
)

object TemporalDelta:
  given rw: ScholarJson.ReadWriter[TemporalDelta] = ScholarJson.macroRW

  def validate(t: TemporalDelta): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.label("metricVersion", t.metricVersion)
    Vector("earlierValue" -> t.earlierValue, "laterValue" -> t.laterValue, "delta" -> t.delta)
      .foreach((f, v) => v.foreach(x => b ++= Checks.finite(f, x)))
    if t.earlierWindowKey.window.startYear >= t.laterWindowKey.window.startYear &&
      t.earlierWindowKey != t.laterWindowKey
    then b += Checks.invariant("earlierWindowKey", "must start before laterWindowKey")
    val required = WindowKey.comparability(t.earlierWindowKey, t.laterWindowKey)
    if !required.forall(t.limitations.contains) then
      b += Checks.invariant("limitations", "must include every window limitation")
    if t.limitations.distinct.size != t.limitations.size then
      b += Checks.invariant("limitations", "duplicate limitation")
    if t.comparable != t.limitations.isEmpty then
      b += Checks.invariant("comparable", "comparable iff there is no limitation")
    val expectDelta = t.comparable && t.earlierValue.nonEmpty && t.laterValue.nonEmpty
    (expectDelta, t.delta) match
      case (true, Some(d)) =>
        val expected = t.laterValue.get - t.earlierValue.get
        if math
            .abs(d - expected) > AnalyticsChecks.RatioTolerance * math.max(1.0, math.abs(expected))
        then b += Checks.invariant("delta", "must equal laterValue - earlierValue")
      case (false, None) => ()
      case _             =>
        b += Checks.invariant("delta", "present iff comparable and both values are present")
    b ++= Checks.provenance(t.provenance)
    b.result()

  given codec: RecordCodec[TemporalDelta] = RecordCodec(SchemaVersion.TemporalDelta, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[TemporalDelta](SchemaVersion.TemporalDelta)

/** A deterministic, template-generated text summary of graph facts (input for later embedding; it
  * is NOT an embedding and no vector exists for it in Phase 6).
  *
  *   - `chunkId = ChunkId.of(subjectId, sourceVersion, documentType.token, None, text)`;
  *   - `textHash = Hashing.textHash(text)`;
  *   - `factIds`: the stable IDs of the facts the text states (metric rows, edges, paths, ...),
  *     non-empty, distinct, code-point order, at most [[SemanticSummary.MaxFacts]];
  *   - `generatorVersion` / `templateVersion` identify the deterministic generator (no LLM);
  *   - `dataScope = SYNTHETIC_FIXTURE` for summaries of synthetic fixtures.
  */
final case class SemanticSummary(
    chunkId: ChunkId,
    subjectId: StableRef,
    documentType: SummaryDocumentType,
    windowKey: Option[WindowKey] = None,
    sourceVersion: String,
    text: String,
    textHash: String,
    factIds: Vector[StableRef],
    generatorVersion: String,
    templateVersion: String,
    dataScope: DataScope,
    provenance: Provenance
)

object SemanticSummary:
  given rw: ScholarJson.ReadWriter[SemanticSummary] = ScholarJson.macroRW
  val MaxTextLength = 4000
  val MaxFacts = 256

  def validate(s: SemanticSummary): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val labels = Checks.label("sourceVersion", s.sourceVersion)
    b ++= labels
    b ++= Checks.label("generatorVersion", s.generatorVersion)
    b ++= Checks.label("templateVersion", s.templateVersion)
    if s.text.isBlank || s.text.length > MaxTextLength then
      b += Checks.invariant("text", s"must be non-blank and at most $MaxTextLength characters")
    if Hashing.textHash(s.text) != s.textHash then
      b += Checks.invariant("textHash", "textHash != Hashing.textHash(text)")
    if labels.isEmpty &&
      ChunkId.of(s.subjectId, s.sourceVersion, s.documentType.token, None, s.text) != s.chunkId
    then b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "chunkId", "chunkId != formula")
    if s.factIds.isEmpty || s.factIds.size > MaxFacts then
      b += Checks.invariant("factIds", s"must hold 1..$MaxFacts fact IDs")
    b ++= AnalyticsChecks.sortedDistinct("factIds", s.factIds.map(_.value))
    b ++= Checks.provenance(s.provenance)
    b.result()

  given codec: RecordCodec[SemanticSummary] =
    RecordCodec(SchemaVersion.SemanticSummary, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[SemanticSummary](SchemaVersion.SemanticSummary)

/** One column of an exported table: name, rendered [[scholarchain.core.schema.LogicalType]],
  * nullability and an optional consumer type HINT (a hint, never a verified mapping).
  */
final case class ExportColumn(
    name: String,
    logicalType: String,
    nullable: Boolean,
    typeHint: Option[String] = None
)

object ExportColumn:
  given ScholarJson.ReadWriter[ExportColumn] = ScholarJson.macroRW

  def fromSchema(schema: ColumnSchema): Vector[ExportColumn] =
    schema.columns.map(c => ExportColumn(c.name, c.logicalType.render, c.nullable))

/** An ID or foreign-key column and the node/table label it refers to. */
final case class ExportKeyColumn(column: String, role: KeyRole, targetLabel: String)

object ExportKeyColumn:
  given ScholarJson.ReadWriter[ExportKeyColumn] = ScholarJson.macroRW

final case class ExportPartitionValue(key: String, value: String)

object ExportPartitionValue:
  given ScholarJson.ReadWriter[ExportPartitionValue] = ScholarJson.macroRW

/** One written file: path relative to the export root, row count, SHA-256 of its bytes. */
final case class ExportFile(path: String, rowCount: Long, sha256: String)

object ExportFile:
  given ScholarJson.ReadWriter[ExportFile] = ScholarJson.macroRW

/** One partition: its values (in `partitionKeys` order) and files. */
final case class ExportPartition(
    values: Vector[ExportPartitionValue],
    rowCount: Long,
    files: Vector[ExportFile]
)

object ExportPartition:
  given ScholarJson.ReadWriter[ExportPartition] = ScholarJson.macroRW

/** One intended consumer of a table (D9). Phase 6 writes NOT_CONVERTED and UNVERIFIED. VERIFIED
  * requires `verificationRef` (a reference to the consumer-requirements verification); CONVERTED is
  * only possible for a SERVICE_NATIVE_LOAD table. There is no "ready" state.
  */
final case class IntendedConsumer(
    consumer: ConsumerTarget,
    consumerFormatStatus: ConsumerFormatStatus,
    verificationStatus: ConsumerVerificationStatus,
    verificationRef: Option[String] = None
)

object IntendedConsumer:
  given ScholarJson.ReadWriter[IntendedConsumer] = ScholarJson.macroRW

/** One exported table. `partitionKeysPathOnly`: the partition key values live only in the directory
  * path, not inside the files (true iff there are partition keys). `logicalContentDigest` is
  * [[LogicalContentDigest]] over the table's rows; it compares logical contents, never Parquet
  * bytes. `emptyReason` is present iff `rowCount == 0` (for example the Topic table: missing
  * source).
  */
final case class ExportTable(
    tableName: String,
    schemaVersion: String,
    outputKind: OutputKind,
    format: String,
    columns: Vector[ExportColumn],
    partitionKeys: Vector[String],
    partitionKeysPathOnly: Boolean,
    keyColumns: Vector[ExportKeyColumn],
    partitions: Vector[ExportPartition],
    rowCount: Long,
    logicalContentDigest: String,
    emptyReason: Option[String] = None,
    intendedConsumers: Vector[IntendedConsumer]
)

object ExportTable:
  given ScholarJson.ReadWriter[ExportTable] = ScholarJson.macroRW

/** A window of the export with its population counts (D6). */
final case class ExportWindow(
    window: WindowSpec,
    canonicalWorks: Long,
    worksInWindow: Long,
    excludedUnknownYear: Long,
    worksOutsideWindow: Long
)

object ExportWindow:
  given ScholarJson.ReadWriter[ExportWindow] = ScholarJson.macroRW

/** Descriptive manifest of one Phase 6 export (D9). It describes analytical outputs and their
  * intended consumers; it never claims that anything can be loaded into a service. `layout` states
  * the directory layout, `conventions` lists the stated conventions (for example the undirected
  * COAUTHORED_WITH rule and the null-plus-status encoding of undefined values).
  * `scratchCandidate = true` marks output of an unapplied candidate; then every consumer must be
  * UNVERIFIED.
  */
final case class ExportManifest(
    runId: RunId,
    scratchCandidate: Boolean,
    dataScope: DataScope,
    layout: String,
    windows: Vector[ExportWindow],
    tables: Vector[ExportTable],
    conventions: Vector[String],
    provenance: Provenance
)

object ExportManifest:
  given rw: ScholarJson.ReadWriter[ExportManifest] = ScholarJson.macroRW

  private val ColumnName = "[a-z][A-Za-z0-9]{0,63}".r
  private val TableName = "[a-z][a-z0-9_]{0,63}".r
  private val Sha256 = "sha256:[0-9a-f]{64}".r

  def validateTable(t: ExportTable, field: String, scratch: Boolean): Vector[ValidationFinding] =
    def bad(f: String, d: String) = Checks.invariant(s"$field.$f", d)
    val b = Vector.newBuilder[ValidationFinding]
    if !TableName.matches(t.tableName) then b += bad("tableName", "not a lowercase table name")
    if SchemaVersion.parse(t.schemaVersion).isLeft then b += bad("schemaVersion", "malformed")
    if t.format.isBlank then b += bad("format", "blank")
    if t.outputKind == OutputKind.ANALYTICAL_PARQUET && t.format != "parquet" then
      b += bad("format", "ANALYTICAL_PARQUET tables are parquet")
    val names = t.columns.map(_.name)
    if names.isEmpty then b += bad("columns", "no columns")
    if names.distinct.size != names.size then b += bad("columns", "duplicate column")
    names.filterNot(ColumnName.matches).foreach(n => b += bad("columns", s"'$n' is not camelCase"))
    t.columns.foreach(c => if c.logicalType.isBlank then b += bad("columns", s"${c.name} type"))
    if !t.partitionKeys.forall(names.contains) then b += bad("partitionKeys", "unknown column")
    if t.partitionKeysPathOnly != t.partitionKeys.nonEmpty then
      b += bad("partitionKeysPathOnly", "true iff there are partition keys")
    t.keyColumns.foreach { k =>
      if !names.contains(k.column) then b += bad("keyColumns", s"unknown column '${k.column}'")
      if k.targetLabel.isBlank then b += bad("keyColumns", "blank targetLabel")
    }
    t.partitions.zipWithIndex.foreach { (p, i) =>
      if p.values.map(_.key) != t.partitionKeys then
        b += bad(s"partitions[$i].values", "must follow partitionKeys")
      if p.files.map(_.rowCount).sum != p.rowCount then
        b += bad(s"partitions[$i].rowCount", "must equal the sum of its files")
      p.files.foreach { f =>
        if f.path.isBlank || f.path.startsWith("/") || f.path.contains("..") then
          b += bad(s"partitions[$i].files", s"'${f.path}' is not a relative path")
        if !Sha256.matches(f.sha256) then b += bad(s"partitions[$i].files", "sha256 malformed")
        if f.rowCount < 0 then b += bad(s"partitions[$i].files", "negative rowCount")
      }
    }
    if t.partitions.map(_.rowCount).sum != t.rowCount then
      b += bad("rowCount", "must equal the sum of its partitions")
    if !Sha256.matches(t.logicalContentDigest) then
      b += bad("logicalContentDigest", "not sha256:<64 hex>")
    if (t.rowCount == 0) != t.emptyReason.nonEmpty then
      b += bad("emptyReason", "present iff the table is empty")
    t.emptyReason.filter(_.isBlank).foreach(_ => b += bad("emptyReason", "blank"))
    if t.intendedConsumers.map(_.consumer).distinct.size != t.intendedConsumers.size then
      b += bad("intendedConsumers", "duplicate consumer")
    t.intendedConsumers.foreach { c =>
      val f = s"intendedConsumers.${c.consumer}"
      if (c.verificationStatus == ConsumerVerificationStatus.VERIFIED) !=
          c.verificationRef.exists(!_.isBlank)
      then b += bad(f, "VERIFIED iff a verification reference is present")
      if c.consumerFormatStatus == ConsumerFormatStatus.CONVERTED &&
        t.outputKind != OutputKind.SERVICE_NATIVE_LOAD
      then b += bad(f, "only a SERVICE_NATIVE_LOAD table is converted")
      if scratch && c.verificationStatus != ConsumerVerificationStatus.UNVERIFIED then
        b += bad(f, "a scratch candidate cannot be verified for a consumer")
    }
    b.result()

  def validate(m: ExportManifest): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if m.provenance.runId != m.runId then
      b += Checks.invariant("runId", "must equal provenance.runId")
    if m.layout.isBlank then b += Checks.invariant("layout", "blank")
    if m.tables.isEmpty then b += Checks.invariant("tables", "no tables")
    if m.tables.map(_.tableName).distinct.size != m.tables.size then
      b += Checks.invariant("tables", "duplicate table name")
    m.tables.zipWithIndex.foreach((t, i) =>
      b ++= validateTable(t, s"tables[$i]", m.scratchCandidate)
    )
    if m.windows.map(_.window.windowKey).distinct.size != m.windows.size then
      b += Checks.invariant("windows", "duplicate window")
    m.windows.zipWithIndex.foreach { (w, i) =>
      b ++= WindowSpec.validate(w.window, s"windows[$i].window")
      if BigInt(w.worksInWindow) + w.excludedUnknownYear + w.worksOutsideWindow != w.canonicalWorks
      then b += Checks.invariant(s"windows[$i]", "population counts do not add up")
      if Vector(w.canonicalWorks, w.worksInWindow, w.excludedUnknownYear, w.worksOutsideWindow)
          .exists(_ < 0)
      then b += Checks.invariant(s"windows[$i]", "negative count")
    }
    m.conventions.foreach(c => if c.isBlank then b += Checks.invariant("conventions", "blank"))
    b ++= Checks.provenance(m.provenance)
    b.result()

  given codec: RecordCodec[ExportManifest] =
    RecordCodec(SchemaVersion.ExportManifest, rw, validate)

  private given ColumnType[ExportColumn] = ColumnType.struct[ExportColumn]
  private given ColumnType[ExportKeyColumn] = ColumnType.struct[ExportKeyColumn]
  private given ColumnType[ExportPartitionValue] = ColumnType.struct[ExportPartitionValue]
  private given ColumnType[ExportFile] = ColumnType.struct[ExportFile]
  private given ColumnType[ExportPartition] = ColumnType.struct[ExportPartition]
  private given ColumnType[IntendedConsumer] = ColumnType.struct[IntendedConsumer]
  private given ColumnType[ExportTable] = ColumnType.struct[ExportTable]
  private given ColumnType[ExportWindow] = ColumnType.struct[ExportWindow]
  val columns: ColumnSchema = ColumnSchema.derive[ExportManifest](SchemaVersion.ExportManifest)

/** Run-independent logical-content digest of a table (D7: determinism is compared on logical
  * contents, never on Parquet bytes), version `logical-content-v1`:
  *
  *   1. each row is its canonical Wire line (`Wire.encode`) with the key `provenance.runId` removed
  *      ([[runIndependentLine]]), so two runs with equal logical output agree. The row is REJECTED
  *      (Left) when it has no string `provenance.runId`, or when that run ID, or its UUID part
  *      without the `run-` prefix, occurs anywhere else in the encoded row (for example inside a
  *      `supportRef`, a path or a label). Run-dependent values therefore cannot silently enter the
  *      digest: Phase 6 pointers must be run-independent (for example
  *      `CoauthoredWithEdge.supportRefFor`), and a producer must treat a rejection as a failure,
  *      never skip the row;
  *   2. the lines are sorted in code-point order (duplicates kept);
  *   3. digest = `sha256:` + `digest("logical-content-v1", line1, ..., lineN, N)`.
  *
  * [[Builder]] streams step 3 over lines already sorted (for example by Spark) and rejects unsorted
  * input.
  */
object LogicalContentDigest:
  val Version = "logical-content-v1"

  def runIndependentLine(line: String): Either[String, String] =
    try
      ujson.read(line) match
        case obj: ujson.Obj =>
          obj.value.get("provenance") match
            case Some(p: ujson.Obj) =>
              p.value.remove("runId") match
                case Some(ujson.Str(runId)) =>
                  val rest = ujson.write(obj)
                  val uuid = runId.stripPrefix("run-")
                  if rest.contains(runId) || (uuid.nonEmpty && rest.contains(uuid)) then
                    Left(s"the row embeds its own run ID $runId outside provenance.runId")
                  else Right(rest)
                case _ => Left("the row has no string provenance.runId")
            case _ => Left("the row has no provenance object")
        case _ => Left("the row is not a JSON object")
    catch case NonFatal(e) => Left(String.valueOf(e.getMessage))

  final class Builder:
    private val digest = Hashing.IncrementalDigest(Version)
    private var previous: Option[String] = None
    private var count = 0L

    def add(line: String): Either[String, Unit] =
      if previous.exists(p => CodePointOrder.compare(p, line) > 0) then
        Left("lines must be added in code-point order")
      else
        digest.add(line)
        previous = Some(line)
        count += 1
        Right(())

    def result(): String =
      digest.add(count.toString)
      "sha256:" + digest.hex()

  def of(runIndependentLines: Iterable[String]): String =
    val builder = Builder()
    runIndependentLines.toVector.sorted(using CodePointOrder.ordering).foreach(builder.add)
    builder.result()
