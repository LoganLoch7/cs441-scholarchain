package scholarchain.core.model

import scala.collection.mutable

import scholarchain.core.enums.{DataScope, LoadCompression}
import scholarchain.core.id.{BucketedMultisetDigest, Hashing, RunId}
import scholarchain.core.json.{JsonGuard, RecordCodec, ScholarJson, Wire}
import scholarchain.core.port.{ObjectKey, PortChecks}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, ColumnType, SchemaVersion}
import scholarchain.core.validation.{FindingCode, ValidationFinding}

// Phase 7 load exchange (`load-exchange-manifest-v1`): the contract between the Spark-side
// converter (reads the Phase 6 Parquet export) and storage (has no Parquet reader, depends on core
// only). The two modules exchange this serialized artifact; neither depends on the other.
//
// ARTIFACT LAYOUT (all paths relative to the directory that holds the manifest):
//   load-exchange-manifest.json          one canonical Wire line of LoadExchangeManifest + "\n"
//   <tableName>/<file>.jsonl             compression `none`
//   <tableName>/<file>.jsonl.gz          compression `gzip` (one gzip member per file)
//
// ROW ENCODING `wire-line-v1` (the only encoding; recorded as `rowEncoding`):
//   - A data file, after decompression, is UTF-8 without BOM. It holds exactly `lines` lines; EVERY
//     line (including the last) is terminated by one "\n" (U+000A); there is no "\r", no blank line
//     and no other separator. A file with `lines = 0` is empty (zero bytes after decompression).
//   - One line is one row: the canonical [[Wire]] encoding of the core record whose schema version
//     is the table's `rowSchemaVersion`, i.e. exactly the string `Wire.encode(record)` returns
//     ([[LoadExchangeRows.canonicalLine]] produces it from any JSON object of the row):
//       * one compact JSON object, no insignificant whitespace;
//       * the key `schemaVersion` first (its value = `rowSchemaVersion`), then the record's fields
//         in declaration order = the table's `columns` order without the `pathOnlyColumns`;
//       * a null column (an `Option` field that is `None`) is an ABSENT key; `null` is never
//         written, so nulls stay distinguishable from empty strings, zero and empty arrays;
//       * STRING, stable IDs and enums are JSON strings (an enum is its case name); INT, LONG and
//         DOUBLE are JSON numbers exactly as the shared codec writes them (pinned by
//         `UpickleBehaviourSuite`: a LONG beyond +-2^53 is written as a JSON STRING, a DOUBLE in
//         Java's shortest round-trip form such as `0.62` or `1.0E-7`); BOOLEAN is `true` /
//         `false`; ARRAY is a JSON array in row order; MAP<STRING,_> is a JSON object with keys
//         in code-point order; STRUCT (for example `provenance`, `window`) is a nested object
//         with the same rules. A producer never formats these by hand: it passes any JSON object
//         of the row through [[LoadExchangeRows.canonicalLine]];
//       * `provenance` is the row's own provenance, unchanged from the export (its `runId` is the
//         SOURCE EXPORT run, never the converter run), so every row still traces to its source.
//   - Path-only partition columns of the Parquet export (`windowPartition`) are NOT in a line:
//     they are not record fields; the in-file column (`windowKey`) carries the value. They are
//     listed in `pathOnlyColumns` so that `columns` can equal the source manifest's list exactly.
//   - Line order and the split of a table into files carry no meaning.
//
// VERIFICATION. EVERY step is MANDATORY for a consumer (storage); a consumer that skips one has not
// verified the artifact. All steps are pure functions of this file, shared by every implementation:
//   0. BIND TO THE SOURCE. The consumer reads the bytes of the SOURCE `export-manifest.json` itself
//      (from the export, never from the artifact) and calls
//      [[LoadExchangeManifest.verifyAgainstSource]] with the exchange manifest and those bytes. It
//      hashes the bytes, compares the hash with `sourceExportManifestSha256`, decodes them as
//      export-manifest-v2, and runs `validate` and `crossCheck`. Only this step ties the table
//      names, row schema versions, columns, row counts, digests, `scratchCandidate` and `dataScope`
//      to the source: a manifest that merely validates may still misdescribe its source. The
//      converter runs the same function before it publishes. Everything below uses the
//      [[LoadExchangeManifest.VerifiedSource]] this step returns.
//   1. each listed file is read ONLY through [[LoadExchangeFiles.read]] (bounded decompression,
//      strict line splitting), and has the recorded size, SHA-256 and line count
//      ([[LoadExchangeManifest.checkFile]]); no unlisted file is read;
//   2. each line is canonical for its table AND carries the source export run as its
//      `provenance.runId` ([[LoadExchangeRows.checkLine]] with `sourceExportRunId`). The run check
//      is separate from the digest on purpose: the logical-content digest ignores
//      `provenance.runId`, so without it a rewritten run id would go unnoticed;
//   3. each table's logical-content digest, recomputed from its lines
//      ([[LoadExchangeRows.TableDigest]]), equals the manifest's
//      ([[LoadExchangeManifest.checkTableContent]]). Because step 0 proved that value equal to the
//      SOURCE export manifest's digest of the same table, equal digests mean the artifact holds
//      the same multiset of rows as the Parquet table (barring a SHA-256 collision).

/** One file of a load-exchange table: `path` relative to the manifest's directory (the object-key
  * grammar of [[ObjectKey]]: `[A-Za-z0-9/._-]`, no empty / `.` / `..` segment), the size and
  * SHA-256 of the STORED bytes (after compression), the number of lines and the compression.
  */
final case class LoadFileRef(
    path: String,
    sizeBytes: Long,
    sha256Hex: String,
    lines: Long,
    compression: LoadCompression
)

object LoadFileRef:
  given ScholarJson.ReadWriter[LoadFileRef] = ScholarJson.macroRW

  /** The file-name suffix a compression requires. */
  def suffixOf(c: LoadCompression): String = c match
    case LoadCompression.NONE => ".jsonl"
    case LoadCompression.GZIP => ".jsonl.gz"

  def validate(f: LoadFileRef, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    ObjectKey.checkKey(f.path).left.foreach(e => b += Checks.invariant(s"$field.path", e))
    if !f.path.endsWith(suffixOf(f.compression)) then
      b += Checks.invariant(s"$field.path", s"must end with ${suffixOf(f.compression)}")
    if f.sizeBytes < 0 then b += Checks.invariant(s"$field.sizeBytes", "negative")
    if f.lines < 0 then b += Checks.invariant(s"$field.lines", "negative")
    if f.lines > 0 && f.sizeBytes == 0 then
      b += Checks.invariant(s"$field.sizeBytes", "a file with lines is not empty")
    if !Hashing.isHex64(f.sha256Hex) then
      b += Checks.invariant(s"$field.sha256Hex", "is not 64 lowercase hex")
    b.result()

/** One table of a load exchange.
  *
  *   - `tableName`, `rowSchemaVersion`, `columns` (names, rendered logical types, nullability, type
  *     hints), `rowCount`, `logicalContentDigestVersion` and `logicalContentDigest` are copied from
  *     the source export manifest's table and must equal it ([[LoadExchangeManifest.crossCheck]]).
  *   - `pathOnlyColumns`: the source table's path-only partition columns (in the source's order);
  *     they are in `columns` but not in the lines.
  *   - `files`: every file of the table, each under `<tableName>/`; `rowCount` is the sum of their
  *     `lines`. An empty table (`rowCount = 0`) may have no file.
  */
final case class LoadExchangeTable(
    tableName: String,
    rowSchemaVersion: String,
    columns: Vector[ExportColumn],
    pathOnlyColumns: Vector[String],
    rowCount: Long,
    logicalContentDigestVersion: String,
    logicalContentDigest: String,
    files: Vector[LoadFileRef]
):
  /** The columns that are fields of a line, in line order. */
  def lineColumns: Vector[ExportColumn] = columns.filterNot(c => pathOnlyColumns.contains(c.name))

object LoadExchangeTable:
  val MaxFiles = 4096
  private val TableName = "[a-z][a-z0-9_]{0,63}".r
  private val Sha256 = "sha256:[0-9a-f]{64}".r

  given ScholarJson.ReadWriter[LoadExchangeTable] = ScholarJson.macroRW

  def validate(t: LoadExchangeTable, field: String): Vector[ValidationFinding] =
    def bad(f: String, d: String) = Checks.invariant(s"$field.$f", d)
    val b = Vector.newBuilder[ValidationFinding]
    if !TableName.matches(t.tableName) then b += bad("tableName", "is not [a-z][a-z0-9_]{0,63}")
    val names = t.columns.map(_.name)
    if names.distinct.size != names.size then b += bad("columns", "duplicate column")
    if t.pathOnlyColumns.distinct.size != t.pathOnlyColumns.size then
      b += bad("pathOnlyColumns", "duplicate column")
    if !t.pathOnlyColumns.forall(names.contains) then
      b += bad("pathOnlyColumns", "names a column that is not in columns")
    LoadExchangeRows.schemaOf(t.rowSchemaVersion) match
      case None =>
        b += bad("rowSchemaVersion", "no core row codec is registered for this schema version")
      case Some(schema) =>
        val expected = ExportColumn.fromSchema(schema).map(c => (c.name, c.logicalType, c.nullable))
        if t.lineColumns.map(c => (c.name, c.logicalType, c.nullable)) != expected then
          b += bad("columns", "differ from the core column descriptor of rowSchemaVersion")
    if t.rowCount < 0 then b += bad("rowCount", "negative")
    if t.logicalContentDigestVersion != LogicalContentDigestV2.Version then
      b += bad("logicalContentDigestVersion", s"must be ${LogicalContentDigestV2.Version}")
    if !Sha256.matches(t.logicalContentDigest) then
      b += bad("logicalContentDigest", "is not sha256:<64 lowercase hex>")
    if t.files.size > MaxFiles then b += bad("files", s"more than $MaxFiles files")
    t.files.zipWithIndex.foreach { (f, i) =>
      b ++= LoadFileRef.validate(f, s"$field.files[$i]")
      if !f.path.startsWith(t.tableName + "/") then
        b += bad(s"files[$i].path", "must be under <tableName>/")
    }
    if t.files.forall(_.lines >= 0) && t.files.map(f => BigInt(f.lines)).sum != BigInt(t.rowCount)
    then b += bad("rowCount", "must equal the sum of the files' lines")
    b.result()

/** The manifest of a load exchange (`load-exchange-manifest-v1`): any non-empty subset of the
  * tables of ONE Phase 6 export, re-encoded as JSON Lines (see the file comment for the layout, the
  * row encoding and the verification steps).
  *
  *   - Its own schema version is the wire `schemaVersion` key ([[Wire]] writes it; never a field).
  *   - `runId`: the CONVERTER run (a fresh run, never the export run).
  *   - `sourceExportRunId`, `sourceExportManifestSha256` (64 lowercase hex of the exact bytes of
  *     the source `export-manifest.json`) and `sourceExportManifestSchemaVersion` (exactly
  *     `export-manifest-v2`) bind the artifact to its source.
  *   - `scratchCandidate` and `dataScope` are carried unchanged from the source: a scratch
  *     candidate stays a scratch candidate in every later artifact.
  *   - `rowEncoding`: exactly [[LoadExchangeRows.RowEncoding]].
  *   - Provenance: `provenance.runId == runId` and `provenance.inputRunIds` contains
  *     `sourceExportRunId`.
  *
  * The manifest describes an artifact; it never states that a service loaded it.
  */
final case class LoadExchangeManifest(
    runId: RunId,
    sourceExportRunId: RunId,
    sourceExportManifestSha256: String,
    sourceExportManifestSchemaVersion: String,
    scratchCandidate: Boolean,
    dataScope: DataScope,
    rowEncoding: String,
    tables: Vector[LoadExchangeTable],
    provenance: Provenance
):
  def table(name: String): Option[LoadExchangeTable] = tables.find(_.tableName == name)

object LoadExchangeManifest:
  /** The conventional file name of the manifest in the artifact directory. */
  val FileName = "load-exchange-manifest.json"
  val MaxTables = 256
  val SourceSchemaVersion: String = SchemaVersion.ExportManifestV2.value

  given rw: ScholarJson.ReadWriter[LoadExchangeManifest] = ScholarJson.macroRW

  def validate(m: LoadExchangeManifest): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if m.runId == m.sourceExportRunId then
      b += Checks.invariant("sourceExportRunId", "a load exchange is a new run")
    if !Hashing.isHex64(m.sourceExportManifestSha256) then
      b += Checks.invariant("sourceExportManifestSha256", "is not 64 lowercase hex")
    if m.sourceExportManifestSchemaVersion != SourceSchemaVersion then
      b += Checks.invariant("sourceExportManifestSchemaVersion", s"must be $SourceSchemaVersion")
    if m.rowEncoding != LoadExchangeRows.RowEncoding then
      b += Checks.invariant("rowEncoding", s"must be ${LoadExchangeRows.RowEncoding}")
    if m.tables.isEmpty then b += Checks.invariant("tables", "at least one table")
    if m.tables.size > MaxTables then b += Checks.invariant("tables", s"more than $MaxTables")
    m.tables.zipWithIndex.foreach((t, i) => b ++= LoadExchangeTable.validate(t, s"tables[$i]"))
    if m.tables.map(_.tableName).distinct.size != m.tables.size then
      b += Checks.invariant("tables", "duplicate table name")
    val paths = m.tables.flatMap(_.files.map(_.path))
    if paths.distinct.size != paths.size then b += Checks.invariant("tables", "duplicate file path")
    if paths.contains(FileName) then
      b += Checks.invariant("tables", "the manifest is never listed as a data file")
    if m.provenance.runId != m.runId then
      b += Checks.invariant("provenance.runId", "must equal runId")
    if !m.provenance.inputRunIds.contains(m.sourceExportRunId) then
      b += Checks.invariant("provenance.inputRunIds", "must contain sourceExportRunId")
    b ++= Checks.provenance(m.provenance)
    b.result()

  given codec: RecordCodec[LoadExchangeManifest] =
    RecordCodec(SchemaVersion.LoadExchangeManifest, rw, validate)

  /** Cross-check against the SOURCE export manifest (decoded from the bytes whose SHA-256 is
    * `sourceManifestSha256`). Empty = consistent. Every exchange table must exist in the source
    * with the same row schema version, columns, path-only columns, row count and logical-content
    * digest (version and value); the run, scratch flag and data scope must be the source's. Tables
    * of the source that the exchange does not carry are not findings (any subset is allowed).
    */
  def crossCheck(
      m: LoadExchangeManifest,
      source: ExportManifestV2,
      sourceManifestSha256: String
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if m.sourceExportManifestSha256 != sourceManifestSha256 then
      b += Checks.invariant("sourceExportManifestSha256", "!= SHA-256 of the source manifest bytes")
    if m.sourceExportRunId != source.runId then
      b += Checks.invariant("sourceExportRunId", "!= the source manifest's runId")
    if m.scratchCandidate != source.scratchCandidate then
      b += Checks.invariant("scratchCandidate", "must be carried unchanged from the source")
    if m.dataScope != source.dataScope then
      b += Checks.invariant("dataScope", "must be carried unchanged from the source")
    m.tables.zipWithIndex.foreach { (t, i) =>
      def bad(f: String, d: String) = Checks.invariant(s"tables[$i].$f", d)
      source.tables.find(_.tableName == t.tableName) match
        case None    => b += bad("tableName", "is not a table of the source export")
        case Some(s) =>
          if t.rowSchemaVersion != s.schemaVersion then
            b += bad("rowSchemaVersion", "!= the source table's schemaVersion")
          if t.columns != s.columns then b += bad("columns", "!= the source table's columns")
          val pathOnly = if s.partitionKeysPathOnly then s.partitionKeys else Vector.empty
          if t.pathOnlyColumns != pathOnly then
            b += bad("pathOnlyColumns", "!= the source table's path-only partition keys")
          if t.rowCount != s.rowCount then b += bad("rowCount", "!= the source table's rowCount")
          if t.logicalContentDigestVersion != s.logicalContentDigestVersion then
            b += bad("logicalContentDigestVersion", "!= the source table's digest version")
          if t.logicalContentDigest != s.logicalContentDigest then
            b += bad("logicalContentDigest", "!= the source table's logical-content digest")
    }
    b.result()

  /** Upper bound of the bytes of an exchange manifest or a source export manifest that
    * [[verifyAgainstSource]] accepts.
    */
  val MaxManifestBytes: Int = 16 * 1024 * 1024

  /** Deepest JSON nesting accepted in either manifest (both are shallow by construction). */
  val MaxManifestNesting = 64

  /** Proof that an exchange manifest was verified against the bytes of its source export manifest.
    * It can only be obtained from [[verifyAgainstSource]] (the constructor is not public), so a
    * loader that requires it cannot skip step 0.
    */
  final class VerifiedSource private[LoadExchangeManifest] (
      val manifest: LoadExchangeManifest,
      val source: ExportManifestV2,
      val sourceManifestSha256: String
  ):
    def sourceExportRunId: RunId = manifest.sourceExportRunId
    def scratchCandidate: Boolean = manifest.scratchCandidate
    def dataScope: DataScope = manifest.dataScope

    /** A table of the VERIFIED manifest, by name. */
    def table(tableName: String): Option[LoadExchangeTable] = manifest.table(tableName)

    private def unlisted(field: String, what: String): Vector[ValidationFinding] =
      Vector(Checks.invariant(field, s"$what is not listed in the verified manifest"))

    // The consumer checks, bound to this verified manifest. A consumer that only uses these forms
    // cannot run steps 1-3 without having passed step 0, nor against a table, file, schema version
    // or run id that the verified manifest does not name.

    /** Step 1: `LoadExchangeManifest.checkFile` for a file LISTED under `tableName`. */
    def checkFile(
        tableName: String,
        path: String,
        observed: ObservedFile
    ): Vector[ValidationFinding] =
      table(tableName).flatMap(_.files.find(_.path == path)) match
        case Some(ref) => LoadExchangeManifest.checkFile(ref, observed)
        case None      => unlisted("files", "the file")

    /** Step 2: `LoadExchangeRows.checkLine` with the table's row schema version and the verified
      * source export run.
      */
    def checkLine(tableName: String, line: String): Either[Vector[ValidationFinding], Unit] =
      table(tableName) match
        case Some(t) => LoadExchangeRows.checkLine(t.rowSchemaVersion, line, sourceExportRunId)
        case None    => Left(unlisted("tables", "the table"))

    /** Step 3: `LoadExchangeManifest.checkTableContent` for a LISTED table. */
    def checkTableContent(
        tableName: String,
        observed: LoadExchangeRows.ObservedContent
    ): Vector[ValidationFinding] =
      table(tableName) match
        case Some(t) => LoadExchangeManifest.checkTableContent(t, observed)
        case None    => unlisted("tables", "the table")

    override def toString: String =
      s"VerifiedSource(${manifest.runId.value} <- ${manifest.sourceExportRunId.value})"

  private def text(what: String, bytes: Array[Byte]): Either[Vector[ValidationFinding], String] =
    def fail(detail: String) =
      Left(Vector(ValidationFinding.of(FindingCode.UNPARSEABLE_RECORD, what, detail)))
    if bytes.length > MaxManifestBytes then fail(s"larger than $MaxManifestBytes bytes")
    else
      try
        val decoder = java.nio.charset.StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val s = decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString.stripSuffix("\n")
        // untrusted input: refuse deep nesting before the recursive JSON parser sees it
        if JsonGuard.depthWithin(s, MaxManifestNesting) then Right(s)
        else fail(s"is nested deeper than $MaxManifestNesting levels")
      catch case scala.util.control.NonFatal(_) => fail("is not valid UTF-8")

  /** MANDATORY consumer step 0 (and the converter's last step before publishing). Pure; total.
    *
    *   1. SHA-256 of `sourceManifestBytes` (the exact bytes of the source `export-manifest.json`,
    *      obtained from the EXPORT, not from the artifact) must equal
    *      `m.sourceExportManifestSha256`;
    *   2. those bytes must decode and validate as export-manifest-v2;
    *   3. `validate(m)` must be empty;
    *   4. `crossCheck(m, source, sha)` must be empty.
    *
    * Left = every finding (fields of the source manifest are prefixed `source.`).
    */
  def verifyAgainstSource(
      m: LoadExchangeManifest,
      sourceManifestBytes: Array[Byte]
  ): Either[Vector[ValidationFinding], VerifiedSource] =
    val sha = Hashing.sha256Hex(sourceManifestBytes)
    val own = validate(m).filter(_.rejects)
    val shaFinding =
      Option.when(m.sourceExportManifestSha256 != sha)(
        Checks.invariant("sourceExportManifestSha256", "!= SHA-256 of the source manifest bytes")
      )
    val decodedSource = text("source", sourceManifestBytes)
      .flatMap(s => LoadExchangeRows.guarded(s)(Wire.decode[ExportManifestV2](s)))
    decodedSource match
      case Left(fs) =>
        Left(own ++ shaFinding ++ fs.map(f => f.copy(field = s"source.${f.field}")))
      case Right(source) =>
        val findings = own ++ crossCheck(m, source, sha)
        if findings.isEmpty then Right(VerifiedSource(m, source, sha)) else Left(findings)

  /** [[verifyAgainstSource]] from the bytes of the exchange manifest file (one canonical Wire line,
    * optionally followed by one newline).
    */
  def verifyAgainstSource(
      manifestBytes: Array[Byte],
      sourceManifestBytes: Array[Byte]
  ): Either[Vector[ValidationFinding], VerifiedSource] =
    text("manifest", manifestBytes)
      .flatMap(s => LoadExchangeRows.guarded(s)(Wire.decode[LoadExchangeManifest](s)))
      .flatMap(verifyAgainstSource(_, sourceManifestBytes))

  /** What a consumer observed for one LISTED file, read at exactly its path. `sizeBytes` and
    * `sha256Hex` are of the stored (compressed) bytes; `lines` of the decompressed content.
    */
  final case class ObservedFile(sizeBytes: Long, sha256Hex: String, lines: Long)

  /** Pure check of one listed file against what was read back. Empty = equal. */
  def checkFile(ref: LoadFileRef, o: ObservedFile): Vector[ValidationFinding] =
    val f = s"files[${ref.path}]"
    Vector(
      Option.when(ref.sizeBytes != o.sizeBytes)(
        Checks.invariant(s"$f.sizeBytes", s"${ref.sizeBytes} != ${o.sizeBytes} read back")
      ),
      Option.when(ref.sha256Hex != o.sha256Hex)(
        Checks.invariant(s"$f.sha256Hex", "!= SHA-256 of the bytes read back")
      ),
      Option.when(ref.lines != o.lines)(
        Checks.invariant(s"$f.lines", s"${ref.lines} != ${o.lines} lines read back")
      )
    ).flatten

  /** Pure check of one table against the content recomputed from all of its lines
    * ([[LoadExchangeRows.TableDigest.result]]). Empty = equal.
    */
  def checkTableContent(
      t: LoadExchangeTable,
      observed: LoadExchangeRows.ObservedContent
  ): Vector[ValidationFinding] =
    val f = s"tables[${t.tableName}]"
    Vector(
      Option.when(t.rowCount != observed.rows)(
        Checks.invariant(s"$f.rowCount", s"${t.rowCount} != ${observed.rows} lines read")
      ),
      Option.when(t.logicalContentDigest != observed.logicalContentDigest)(
        Checks.invariant(s"$f.logicalContentDigest", "!= the digest recomputed from the lines")
      )
    ).flatten

/** The row codecs of the load exchange: one per row schema version of the Phase 6 export. Every
  * exported table has an accepted core record with a codec, so no generic row encoding exists.
  */
object LoadExchangeRows:
  /** The row encoding recorded in every manifest (see the file comment). */
  val RowEncoding = "wire-line-v1"

  private final class Row(
      val schema: ColumnSchema,
      val canonical: String => Either[Vector[ValidationFinding], String]
  )

  private def row[T](schema: ColumnSchema)(using codec: RecordCodec[T]): (String, Row) =
    require(schema.schemaVersion == codec.schemaVersion, "descriptor and codec versions differ")
    schema.schemaVersion.value -> Row(schema, json => Wire.decode[T](json).flatMap(Wire.encode(_)))

  private given ColumnType[ExternalIdentifier] = ColumnType.struct[ExternalIdentifier]

  /** Column descriptors of the enrichment entity records (derived here; the records themselves are
    * unchanged and predate the column descriptors).
    */
  val VenueColumns: ColumnSchema = ColumnSchema.derive[Venue](SchemaVersion.Venue)
  val InstitutionColumns: ColumnSchema = ColumnSchema.derive[Institution](SchemaVersion.Institution)
  val TopicColumns: ColumnSchema = ColumnSchema.derive[Topic](SchemaVersion.Topic)

  private val rows: Map[String, Row] = Vector(
    row[WindowDefinition](WindowDefinition.columns),
    row[GraphCoverage](GraphCoverage.columns),
    row[CappedWork](CappedWork.columns),
    row[MentionResolution](MentionResolution.columns),
    row[MentionDecisionLink](MentionDecisionLink.columns),
    row[ResearcherNode](ResearcherNode.columns),
    row[WorkNode](WorkNode.columns),
    row[AuthorMentionNode](AuthorMentionNode.columns),
    row[AuthoredEdge](AuthoredEdge.columns),
    row[CollaborationMetrics](CollaborationMetrics.columns),
    row[MaximumTeamWork](MaximumTeamWork.columns),
    row[CoauthoredWithEdge](CoauthoredWithEdge.columns),
    row[CoauthorEdgeSupport](CoauthorEdgeSupport.columns),
    row[PairReconciliation](PairReconciliation.columns),
    row[IntegrityViolationV2](IntegrityViolationV2.columns),
    row[StageCount](StageCount.columns),
    row[ComponentMembership](ComponentMembership.columns),
    row[ComponentSummary](ComponentSummary.columns),
    row[CommunityMembership](CommunityMembership.columns),
    row[Community](Community.columns),
    row[CrossCommunityEdge](CrossCommunityEdge.columns),
    row[BridgeMeasure](BridgeMeasure.columns),
    row[KCore](KCore.columns),
    row[PathEvidence](PathEvidence.columns),
    row[PathStatistics](PathStatistics.columns),
    row[TemporalDelta](TemporalDelta.columns),
    row[SemanticSummary](SemanticSummary.columns),
    row[Venue](VenueColumns),
    row[Institution](InstitutionColumns),
    row[Topic](TopicColumns),
    row[GraphEdgeV2](GraphEdgeV2.columns),
    row[GraphEdgeEvidence](GraphEdgeEvidence.columns),
    row[ComponentWindowSummary](ComponentWindowSummary.columns),
    row[ResearcherStructureChange](ResearcherStructureChange.columns),
    row[WindowPartitionComparison](WindowPartitionComparison.columns),
    row[AuthorshipAffiliation](AuthorshipAffiliation.columns)
  ).toMap

  /** The supported row schema versions, in code-point order. */
  val supported: Vector[String] = rows.keys.toVector.sorted

  /** The core column descriptor of a row schema version (the line's fields, in line order). */
  def schemaOf(rowSchemaVersion: String): Option[ColumnSchema] =
    rows.get(rowSchemaVersion).map(_.schema)

  private def unsupported(v: String): Vector[ValidationFinding] =
    Vector(
      ValidationFinding.of(
        FindingCode.UNSUPPORTED_SCHEMA_VERSION,
        Wire.SchemaVersionKey,
        s"'${PortChecks.shown(v)}' is not a load-exchange row schema version"
      )
    )

  /** The canonical line of one row given as ANY JSON object text of that row (keys in any order,
    * absent or `null` for a null column of an `Option` field, `schemaVersion` present). The row is
    * decoded with the core codec of `rowSchemaVersion` (strict: duplicate keys, `null` in a
    * non-nullable position, unknown enum values, malformed IDs and every REJECT finding of the
    * record's own validation fail) and encoded again.
    *
    * TOTAL for every input string: it returns a `Left` instead of throwing, including for JSON
    * nested deeper than `JsonGuard.MaxDocumentDepth` (refused before parsing) and for a
    * `StackOverflowError` inside a parser. Only other fatal JVM errors (for example
    * `OutOfMemoryError`) can escape. The same holds for both [[checkLine]] forms and for
    * [[TableDigest.add]].
    */
  def canonicalLine(
      rowSchemaVersion: String,
      json: String
  ): Either[Vector[ValidationFinding], String] =
    rows.get(rowSchemaVersion) match
      case None    => Left(unsupported(rowSchemaVersion))
      case Some(r) => guarded(json)(r.canonical(json))

  private def tooDeep: Vector[ValidationFinding] =
    Vector(
      ValidationFinding.of(
        FindingCode.UNPARSEABLE_RECORD,
        "$",
        s"the JSON is nested deeper than ${JsonGuard.MaxDocumentDepth} levels"
      )
    )

  /** Runs a decode of UNTRUSTED `json`: nesting deeper than `JsonGuard.MaxDocumentDepth` is refused
    * BEFORE any recursive parser runs, and a `StackOverflowError` (which `NonFatal` does not catch)
    * is turned into the same finding. This is what makes the line functions total.
    */
  private[model] def guarded[A](json: String)(
      decode: => Either[Vector[ValidationFinding], A]
  ): Either[Vector[ValidationFinding], A] =
    if !JsonGuard.depthWithin(json, JsonGuard.MaxDocumentDepth) then Left(tooDeep)
    else
      try decode
      catch case _: StackOverflowError => Left(tooDeep)

  /** Right iff `line` is exactly the canonical line of a valid row of `rowSchemaVersion`. */
  def checkLine(rowSchemaVersion: String, line: String): Either[Vector[ValidationFinding], Unit] =
    canonicalLine(rowSchemaVersion, line).flatMap { c =>
      if c == line then Right(())
      else
        Left(
          Vector(
            ValidationFinding.of(
              FindingCode.INVARIANT_VIOLATED,
              "$",
              "the line is a valid row but not its canonical wire-line-v1 encoding"
            )
          )
        )
    }

  /** MANDATORY consumer check of one line (verification step 2): [[checkLine]] AND the row's
    * `provenance.runId` equals `sourceExportRunId` (the run of the verified source manifest). The
    * logical-content digest deliberately ignores `provenance.runId`, so this is the only check that
    * every loaded row names the export run it is said to come from (CLAUDE.md rule 4).
    */
  def checkLine(
      rowSchemaVersion: String,
      line: String,
      sourceExportRunId: RunId
  ): Either[Vector[ValidationFinding], Unit] =
    checkLine(rowSchemaVersion, line).flatMap { _ =>
      val runId =
        try
          ujson
            .read(line)
            .objOpt
            .flatMap(_.get("provenance"))
            .flatMap(_.objOpt)
            .flatMap(_.get("runId"))
            .flatMap(_.strOpt)
        catch
          case scala.util.control.NonFatal(_) => None
          case _: StackOverflowError          => None
      if runId.contains(sourceExportRunId.value) then Right(())
      else
        Left(
          Vector(
            ValidationFinding.of(
              FindingCode.PROVENANCE_INCOMPLETE,
              "provenance.runId",
              "the row's provenance.runId is not the source export run of the manifest"
            )
          )
        )
    }

  /** The content of one table recomputed from its lines. */
  final case class ObservedContent(rows: Long, logicalContentDigest: String)

  /** Recomputes a table's `logical-content-v2` digest from its canonical lines, in any order
    * (duplicates count). Memory: one 64-character hash per DISTINCT line. Not thread-safe.
    */
  final class TableDigest:
    private val counts = mutable.HashMap.empty[String, Long]
    private var n = 0L

    /** Adds one canonical line (as stored in a data file, without its newline). */
    def add(line: String): Either[String, Unit] =
      if !JsonGuard.depthWithin(line, JsonGuard.MaxDocumentDepth) then
        Left(s"the line is nested deeper than ${JsonGuard.MaxDocumentDepth} levels")
      else
        try
          for
            independent <- LogicalContentDigest.runIndependentLine(line)
            hash <- LogicalContentDigestV2.lineHash(independent)
          yield
            counts(hash) = counts.getOrElse(hash, 0L) + 1L
            n += 1
        catch case _: StackOverflowError => Left("the line is nested too deeply")

    def result(): Either[String, ObservedContent] =
      BucketedMultisetDigest
        .ofCounts(LogicalContentDigestV2.Profile, counts.toVector)
        .map(r => ObservedContent(n, "sha256:" + r.hex))
