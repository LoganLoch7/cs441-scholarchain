package scholarchain.core.model

import java.util.Base64

import scala.util.Try

import scholarchain.core.enums.{ChecksumComputation, ConsumerFormatStatus}
import scholarchain.core.enums.{ConsumerVerificationStatus, DataScope, FileChecksumAlgorithm}
import scholarchain.core.enums.{NativeChecksumAlgorithm, NativeChecksumSource, NativeChecksumType}
import scholarchain.core.enums.OutputKind
import scholarchain.core.id.{FileSetSha256, Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, ColumnType, SchemaVersion}
import scholarchain.core.time.WindowSpec
import scholarchain.core.validation.ValidationFinding

// SPEC-P6-SCALE-V2 section 4. export-manifest-v1 ([[ExportManifest]] and its parts) is unchanged
// and kept to read i08.

/** A storage-native checksum recorded as a separately labelled CROSS-CHECK, never as file evidence
  * and never a substitute for the executor read-back SHA-256 (verified AWS docs, SPEC-P6-SCALE-V2
  * section 4: a multipart SHA-256 is composite-only and ETags are not content digests).
  *
  *   - `valueBase64`: standard base64 with padding; its decoded length is the algorithm's.
  *   - `partCount` is present iff `checksumType == COMPOSITE`.
  *   - A SHA256 FULL_OBJECT value must equal the file's SHA-256 (checked by [[FileChecksum]]).
  */
final case class NativeChecksum(
    algorithm: NativeChecksumAlgorithm,
    checksumType: NativeChecksumType,
    valueBase64: String,
    partCount: Option[Int] = None,
    source: NativeChecksumSource,
    versionId: Option[String] = None
)

object NativeChecksum:
  given ScholarJson.ReadWriter[NativeChecksum] = ScholarJson.macroRW
  private val Base64Pattern = "([A-Za-z0-9+/]{4})*([A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?".r

  def decoded(n: NativeChecksum): Option[Array[Byte]] =
    if !Base64Pattern.matches(n.valueBase64) || n.valueBase64.isEmpty then None
    else Try(Base64.getDecoder.decode(n.valueBase64)).toOption

  def validate(n: NativeChecksum, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    decoded(n) match
      case None    => b += Checks.invariant(s"$field.valueBase64", "not standard padded base64")
      case Some(v) =>
        if v.length != n.algorithm.byteLength then
          b += Checks.invariant(
            s"$field.valueBase64",
            s"${n.algorithm} decodes to ${n.algorithm.byteLength} bytes, got ${v.length}"
          )
    if (n.checksumType == NativeChecksumType.COMPOSITE) != n.partCount.nonEmpty then
      b += Checks.invariant(s"$field.partCount", "present iff COMPOSITE")
    n.partCount
      .filter(_ < 1)
      .foreach(_ => b += Checks.invariant(s"$field.partCount", "must be >= 1"))
    n.versionId
      .filter(_.isBlank)
      .foreach(_ => b += Checks.invariant(s"$field.versionId", "blank"))
    b.result()

/** One exported data file (file-checksum-v1), one row in the distributed checksum side dataset
  * under `run_id=<runId>/_checksums/` (never one in-memory list). The side files carry whatever
  * names the writer produced; the manifest lists them verbatim ([[ChecksumFileRef]]).
  *
  *   - `path`: relative to the run root, [[FileSetSha256.pathError]] rules.
  *   - `sha256`: 64 lowercase hex (no prefix) of EXACTLY the file's bytes read back from storage;
  *     `sizeBytes` is the number of bytes hashed. Every ETag form (32 hex, quoted, `-<parts>`
  *     suffix, base64) fails this grammar: an ETag is never file evidence.
  *   - `computedBy`: EXECUTOR_STREAM, or DRIVER_BOUNDED only for files of at most 16 MiB.
  *   - `nativeCrossCheck`: optional storage-native value (separately labelled, never a substitute).
  */
final case class FileChecksum(
    path: String,
    tableName: String,
    partitionValues: Vector[ExportPartitionValue],
    rowCount: Long,
    sizeBytes: Long,
    sha256: String,
    algorithm: FileChecksumAlgorithm,
    computedBy: ChecksumComputation,
    nativeCrossCheck: Option[NativeChecksum] = None,
    provenance: Provenance
)

object FileChecksum:
  given rw: ScholarJson.ReadWriter[FileChecksum] = ScholarJson.macroRW
  val DriverBoundedMaxBytes: Long = 16L * 1024 * 1024
  private val TableName = "[a-z][a-z0-9_]{0,63}".r

  def entry(f: FileChecksum): FileSetSha256.Entry =
    FileSetSha256.Entry(f.path, f.sizeBytes, f.sha256)

  def validate(f: FileChecksum): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    FileSetSha256.pathError(f.path).foreach(e => b += Checks.invariant("path", e))
    if f.path.startsWith(ExportManifestV2.ChecksumDirectory) then
      b += Checks.invariant("path", "a checksum side file is never itself a data-file entry")
    if !TableName.matches(f.tableName) then b += Checks.invariant("tableName", "not a table name")
    b ++= Checks.nonNegative("rowCount", f.rowCount)
    b ++= Checks.nonNegative("sizeBytes", f.sizeBytes)
    if !Hashing.isHex64(f.sha256) then
      b += Checks.invariant("sha256", "not 64 lowercase hex of the file bytes (never an ETag)")
    if f.computedBy == ChecksumComputation.DRIVER_BOUNDED && f.sizeBytes > DriverBoundedMaxBytes
    then b += Checks.invariant("computedBy", "DRIVER_BOUNDED only for files <= 16 MiB")
    f.nativeCrossCheck.foreach { n =>
      val found = NativeChecksum.validate(n, "nativeCrossCheck")
      b ++= found
      if found.isEmpty && n.algorithm == NativeChecksumAlgorithm.SHA256 &&
        n.checksumType == NativeChecksumType.FULL_OBJECT && Hashing.isHex64(f.sha256)
      then
        val native = NativeChecksum.decoded(n).map(java.util.HexFormat.of().formatHex(_))
        if !native.contains(f.sha256) then
          b += Checks.invariant(
            "nativeCrossCheck",
            "SHA256 FULL_OBJECT cross-check differs from the read-back SHA-256"
          )
    }
    b ++= Checks.provenance(f.provenance)
    b.result()

  given codec: RecordCodec[FileChecksum] = RecordCodec(SchemaVersion.FileChecksum, rw, validate)

  private given ColumnType[ExportPartitionValue] = ColumnType.struct[ExportPartitionValue]
  private given ColumnType[NativeChecksum] = ColumnType.struct[NativeChecksum]
  val columns: ColumnSchema = ColumnSchema.derive[FileChecksum](SchemaVersion.FileChecksum)

/** One partition of an export-manifest-v2 table: values (in `partitionKeys` order), rows, files and
  * the file-set-sha256-v1 digest over exactly its files. The file list lives only in the checksum
  * side dataset.
  */
final case class ExportPartitionV2(
    values: Vector[ExportPartitionValue],
    rowCount: Long,
    fileCount: Long,
    fileSetDigest: String
)

object ExportPartitionV2:
  given ScholarJson.ReadWriter[ExportPartitionV2] = ScholarJson.macroRW

/** One exported table of export-manifest-v2. Compared with v1: `logicalContentDigestVersion` is
  * explicit (registered: `logical-content-v2`), `fileCount` and `fileSetDigest` (over all files of
  * the table) are added, and partitions carry counts and digests instead of file lists.
  */
final case class ExportTableV2(
    tableName: String,
    schemaVersion: String,
    outputKind: OutputKind,
    format: String,
    columns: Vector[ExportColumn],
    partitionKeys: Vector[String],
    partitionKeysPathOnly: Boolean,
    keyColumns: Vector[ExportKeyColumn],
    partitions: Vector[ExportPartitionV2],
    rowCount: Long,
    fileCount: Long,
    fileSetDigest: String,
    logicalContentDigestVersion: String,
    logicalContentDigest: String,
    emptyReason: Option[String] = None,
    intendedConsumers: Vector[IntendedConsumer]
)

object ExportTableV2:
  given ScholarJson.ReadWriter[ExportTableV2] = ScholarJson.macroRW

/** One file of the checksum side dataset itself, hashed by read-back (SPEC-P6-SCALE-V2 4.4.1).
  *
  *   - `path`: the file's ACTUAL produced path relative to the run root, recorded verbatim:
  *     `_checksums/<name>`, one safe segment ([[ExportManifestV2.checksumFileNameError]]). The
  *     extension carries no meaning (`part-*.jsonl` in i09-i11, the writer's `part-*.txt` in later
  *     runs); the bytes are always uncompressed UTF-8 JSON Lines of file-checksum-v1.
  *   - `sizeBytes` / `sha256`: exactly the bytes read back; `entryCount`: its non-empty lines.
  *
  * Consumers read exactly the listed paths (never a glob or an extension filter) and verify each
  * one with [[ExportManifestV2.checkChecksumFile]].
  */
final case class ChecksumFileRef(
    path: String,
    sizeBytes: Long,
    sha256: String,
    computedBy: ChecksumComputation,
    entryCount: Long
)

object ChecksumFileRef:
  given ScholarJson.ReadWriter[ChecksumFileRef] = ScholarJson.macroRW

/** Descriptive manifest of one export, version `export-manifest-v2`. As v1, plus the checksum side
  * dataset (`checksumFiles`, `checksumEntryCount`) and per-table/partition file counts and file-set
  * digests. The manifest file itself is outside every file set (hashed by the evidence tooling).
  *
  * HA7 (SPEC 4.4.1): `checksumFiles` publishes the actual produced side-file names verbatim; no
  * extension is assumed. This is a name-pattern statement only, so the version stays
  * `export-manifest-v2` and the i09-i11 manifests (`_checksums/part-*.jsonl`) keep their meaning.
  */
final case class ExportManifestV2(
    runId: RunId,
    scratchCandidate: Boolean,
    dataScope: DataScope,
    layout: String,
    windows: Vector[ExportWindow],
    tables: Vector[ExportTableV2],
    checksumFiles: Vector[ChecksumFileRef],
    checksumEntryCount: Long,
    conventions: Vector[String],
    provenance: Provenance
)

object ExportManifestV2:
  given rw: ScholarJson.ReadWriter[ExportManifestV2] = ScholarJson.macroRW

  val ChecksumDirectory = "_checksums/"
  val MaxChecksumFiles = 4096
  val LogicalDigestVersions: Vector[String] = Vector(LogicalContentDigestV2.Version)

  private val ColumnName = "[a-z][A-Za-z0-9]{0,63}".r
  private val TableName = "[a-z][a-z0-9_]{0,63}".r
  private val Sha256 = "sha256:[0-9a-f]{64}".r

  /** The single-segment name grammar of a checksum side file under [[ChecksumDirectory]]: it starts
    * with a letter or digit (so Hadoop/Spark hidden and metadata files such as `_SUCCESS` or
    * `.part-00000.txt.crc` never qualify) and continues with letters, digits, `.`, `_` or `-`; at
    * most 255 characters. No extension is required or interpreted.
    */
  private val ChecksumFileName = "[A-Za-z0-9][A-Za-z0-9._-]{0,254}".r

  /** Why `path` is not an admissible checksum side file path, if it is not: it must be
    * `_checksums/<name>` (exactly one segment below the directory, [[ChecksumFileName]] grammar)
    * and pass [[FileSetSha256.pathError]] (relative, no traversal, no control characters).
    */
  def checksumFileNameError(path: String): Option[String] =
    FileSetSha256
      .pathError(path)
      .orElse(
        Option.when(!path.startsWith(ChecksumDirectory))(s"must be under $ChecksumDirectory")
      )
      .orElse {
        val name = path.drop(ChecksumDirectory.length)
        Option.when(!ChecksumFileName.matches(name))(
          s"'$name' is not one safe file name directly under $ChecksumDirectory " +
            "(letter or digit first, then [A-Za-z0-9._-], at most 255 characters)"
        )
      }

  /** What a consumer observed for one LISTED checksum side file, read at exactly its path. */
  final case class ObservedChecksumFile(sizeBytes: Long, sha256: String, entryCount: Long)

  /** Pure check of one listed checksum file against the bytes read back at its recorded path. */
  def checkChecksumFile(ref: ChecksumFileRef, o: ObservedChecksumFile): Vector[ValidationFinding] =
    val f = s"checksumFiles[${ref.path}]"
    Vector(
      Option.when(ref.sizeBytes != o.sizeBytes)(
        Checks.invariant(s"$f.sizeBytes", s"${ref.sizeBytes} != ${o.sizeBytes} read back")
      ),
      Option.when(ref.sha256 != o.sha256)(
        Checks.invariant(s"$f.sha256", "!= SHA-256 of the bytes read back")
      ),
      Option.when(ref.entryCount != o.entryCount)(
        Checks.invariant(s"$f.entryCount", s"${ref.entryCount} != ${o.entryCount} lines")
      )
    ).flatten

  /** Whether a run-root-relative path under [[ChecksumDirectory]] is Hadoop/Spark hidden or
    * metadata (its first segment below the directory starts with `.` or `_`).
    */
  def isHiddenChecksumEntry(path: String): Boolean =
    path.startsWith(ChecksumDirectory) &&
      path.drop(ChecksumDirectory.length).headOption.exists(c => c == '.' || c == '_')

  /** Compares the listed checksum files with the visible files actually present under
    * [[ChecksumDirectory]] (`ps`: run-root-relative paths of every file found there, at any depth).
    * Only Hadoop/Spark hidden or metadata entries, whose first segment below the directory starts
    * with `.` or `_` (`_SUCCESS`, `.part-00000.txt.crc`), are ignored. Every listed file must be
    * present, and every other file is reported as unlisted: the listed set is the whole side
    * dataset.
    */
  def checkChecksumListing(m: ExportManifestV2, ps: Iterable[String]): Vector[ValidationFinding] =
    val listed = m.checksumFiles.map(_.path).toSet
    val under = ps.iterator.filter(_.startsWith(ChecksumDirectory))
    val visible = under.filterNot(isHiddenChecksumEntry).toSet
    val missing = (listed -- visible).toVector.sorted
    val unlisted = (visible -- listed).toVector.sorted
    missing.map(p => Checks.invariant("checksumFiles", s"listed file '$p' is not present")) ++
      unlisted.map(p => Checks.invariant("checksumFiles", s"present file '$p' is not listed"))

  /** Observed summary of one partition, computed distributedly from the checksum side dataset. */
  final case class Observed(fileCount: Long, rowSum: Long, fileSetDigest: String)

  /** Pure per-partition cross-check of the manifest against the checksum side dataset. */
  def checkPartition(p: ExportPartitionV2, observed: Observed): Vector[ValidationFinding] =
    Vector(
      Option.when(p.fileCount != observed.fileCount)(
        Checks.invariant("fileCount", s"${p.fileCount} != ${observed.fileCount} checksum rows")
      ),
      Option.when(p.rowCount != observed.rowSum)(
        Checks.invariant("rowCount", s"${p.rowCount} != ${observed.rowSum} rows in its files")
      ),
      Option.when(p.fileSetDigest != observed.fileSetDigest)(
        Checks.invariant("fileSetDigest", "!= file-set-sha256-v1 of the checksum rows")
      )
    ).flatten

  def validateTable(t: ExportTableV2, field: String, scratch: Boolean): Vector[ValidationFinding] =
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
      if p.rowCount < 0 || p.fileCount < 0 then b += bad(s"partitions[$i]", "negative count")
      if !FileSetSha256.isValue(p.fileSetDigest) then
        b += bad(s"partitions[$i].fileSetDigest", "not file-set-sha256-v1:<64 hex>")
    }
    if t.partitions.map(p => BigInt(p.rowCount)).sum != BigInt(t.rowCount) then
      b += bad("rowCount", "must equal the sum of its partitions")
    if t.partitions.map(p => BigInt(p.fileCount)).sum != BigInt(t.fileCount) then
      b += bad("fileCount", "must equal the sum of its partitions")
    if !FileSetSha256.isValue(t.fileSetDigest) then
      b += bad("fileSetDigest", "not file-set-sha256-v1:<64 hex>")
    if !LogicalDigestVersions.contains(t.logicalContentDigestVersion) then
      b += bad("logicalContentDigestVersion", s"must be one of ${LogicalDigestVersions.mkString}")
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

  def validate(m: ExportManifestV2): Vector[ValidationFinding] =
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
    if m.checksumFiles.size > MaxChecksumFiles then
      b += Checks.invariant("checksumFiles", s"at most $MaxChecksumFiles checksum files")
    if m.checksumFiles.map(_.path).distinct.size != m.checksumFiles.size then
      b += Checks.invariant("checksumFiles", "duplicate path")
    m.checksumFiles.zipWithIndex.foreach { (c, i) =>
      val f = s"checksumFiles[$i]"
      checksumFileNameError(c.path).foreach(e => b += Checks.invariant(s"$f.path", e))
      if c.sizeBytes < 0 || c.entryCount < 0 then b += Checks.invariant(f, "negative count")
      if !Hashing.isHex64(c.sha256) then b += Checks.invariant(s"$f.sha256", "not 64 lowercase hex")
      if c.computedBy == ChecksumComputation.DRIVER_BOUNDED &&
        c.sizeBytes > FileChecksum.DriverBoundedMaxBytes
      then b += Checks.invariant(s"$f.computedBy", "DRIVER_BOUNDED only for files <= 16 MiB")
    }
    val tableFiles = m.tables.map(t => BigInt(t.fileCount)).sum
    if BigInt(m.checksumEntryCount) != tableFiles then
      b += Checks.invariant("checksumEntryCount", "must equal the sum of table fileCounts")
    if BigInt(m.checksumEntryCount) != m.checksumFiles.map(c => BigInt(c.entryCount)).sum then
      b += Checks.invariant("checksumEntryCount", "must equal the sum of checksum file entries")
    m.conventions.foreach(c => if c.isBlank then b += Checks.invariant("conventions", "blank"))
    b ++= Checks.provenance(m.provenance)
    b.result()

  /** Whether a data-file entry would be self-referential (a checksum side file listed as data). */
  def isChecksumPath(path: String): Boolean = path.startsWith(ChecksumDirectory)

  given codec: RecordCodec[ExportManifestV2] =
    RecordCodec(SchemaVersion.ExportManifestV2, rw, validate)

  private given ColumnType[ExportColumn] = ColumnType.struct[ExportColumn]
  private given ColumnType[ExportKeyColumn] = ColumnType.struct[ExportKeyColumn]
  private given ColumnType[ExportPartitionValue] = ColumnType.struct[ExportPartitionValue]
  private given ColumnType[ExportPartitionV2] = ColumnType.struct[ExportPartitionV2]
  private given ColumnType[IntendedConsumer] = ColumnType.struct[IntendedConsumer]
  private given ColumnType[ExportTableV2] = ColumnType.struct[ExportTableV2]
  private given ColumnType[ExportWindow] = ColumnType.struct[ExportWindow]
  private given ColumnType[ChecksumFileRef] = ColumnType.struct[ChecksumFileRef]
  val columns: ColumnSchema = ColumnSchema.derive[ExportManifestV2](SchemaVersion.ExportManifestV2)
