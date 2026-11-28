package scholarchain.spark.output

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import org.apache.hadoop.fs.{ChecksumFileSystem, FileSystem, Path}

import scholarchain.core.enums.{ConsumerTarget, SourceType}
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.{ConsumerHandoffManifest, ExportManifestV2}
import scholarchain.core.provenance.Provenance
import scholarchain.spark.{Steps, Versions}

/** Job 11 (repair-01): the four consumer-handoff-manifest-v1 descriptors (the course's "load
  * manifests") of ONE export, derived from the export-manifest-v2 bytes READ BACK from storage.
  *
  *   - Pure builder ([[build]]): core `ConsumerHandoffManifest.assemble` per consumer (NEPTUNE,
  *     DYNAMODB, S3_VECTORS, S3_ANALYTICS), with the production table declarations
  *     ([[HandoffDeclarations]]), every export convention referenced, and the SHA-256 of exactly
  *     the manifest bytes. Memberships come from the export's intendedConsumers tags and overlap
  *     (S3_ANALYTICS lists every table). Fails closed on any finding.
  *   - Provenance: the describing step has its OWN run ID (core forbids a run being its own input
  *     and requires the export run ID in inputRunIds): by default [[describingRunId]], a
  *     deterministic UUIDv4-shaped ID derived from the export-manifest SHA-256, so identical
  *     manifest bytes give byte-identical descriptors; the standalone entry point may supply one.
  *     step `spark.consumer-handoff`, inputRunIds = [export run ID].
  *   - Writer ([[write]]):
  *     `<out>/consumer-handoff/{neptune,dynamodb,s3-vectors,s3-analytics}.json`, one canonical JSON
  *     line each; every file is read back, decoded with the core codec (which validates) and
  *     cross-checked against the export manifest and its SHA-256 again. Written through
  *     [[descriptorFileSystem]] (no Hadoop `.crc` sidecars); the directory must then hold exactly
  *     the four files ([[expectedFiles]]), otherwise the write fails.
  *
  * Statuses are fixed: handoffStatus DESCRIBED, loadStatus NOT_LOADED, NOT_CONVERTED, UNVERIFIED.
  * Nothing is converted or loaded; that is Phase 7 work. The in-run writer is called by the entry
  * point only after `Export.crossCheck` passed and the run's gate passed: a gate-failed run writes
  * no descriptor.
  */
object ConsumerHandoff:
  /** The run ID of the describing step for an export manifest with this SHA-256 (64 hex): the first
    * 16 bytes of SHA-256("consumer-handoff-run-id-v1|" + sha) with the UUID version 4 and variant
    * bits set. Deterministic; never equal to the export run ID except by a SHA-256 collision.
    */
  def describingRunId(exportManifestSha256: String): RunId =
    val h = java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(s"consumer-handoff-run-id-v1|$exportManifestSha256".getBytes(UTF_8))
    h(6) = ((h(6) & 0x0f) | 0x40).toByte
    h(8) = ((h(8) & 0x3f) | 0x80).toByte
    val bb = java.nio.ByteBuffer.wrap(h, 0, 16)
    val uuid = UUID(bb.getLong, bb.getLong)
    RunId.fromUuid(uuid).fold(e => throw IllegalStateException(e), identity)

  def provenance(exportRunId: RunId, runId: RunId, exportManifestSha256: String): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = Vector(exportRunId),
      supportRef = Some(s"export-manifest-sha256:$exportManifestSha256"),
      step = Steps.ConsumerHandoff,
      stepVersion = Versions.ConsumerHandoffStepVersion,
      policyVersion = Some(Versions.Policy),
      runId = runId
    )

  /** The descriptors of every consumer in [[HandoffDeclarations.FileNames]] order, or the findings
    * (fail closed).
    */
  def build(
      source: ExportManifestV2,
      exportManifestSha256: String,
      runId: Option[RunId] = None
  ): Either[Vector[String], Vector[ConsumerHandoffManifest]] =
    val describing = runId.getOrElse(describingRunId(exportManifestSha256))
    val prov = provenance(source.runId, describing, exportManifestSha256)
    val built = HandoffDeclarations.FileNames.map { (c, _) =>
      c -> ConsumerHandoffManifest.assemble(
        source,
        exportManifestSha256,
        HandoffDeclarations.ExportManifestPath,
        c,
        HandoffDeclarations.Compression,
        source.conventions.indices.toVector,
        HandoffDeclarations.declarationsFor(source, c),
        HandoffDeclarations.consumerRequirements(c),
        prov
      )
    }
    val findings = built.flatMap { (c, r) =>
      r.left.toOption.toVector.flatten.map(f => s"$c: ${f.field}: ${f.detail}")
    }
    if findings.nonEmpty then Left(findings)
    else Right(built.flatMap(_._2.toOption))

  /** Decodes export-manifest bytes (one canonical JSON line, an optional trailing newline). */
  def decodeExportManifest(bytes: Array[Byte]): Either[String, ExportManifestV2] =
    Wire
      .decode[ExportManifestV2](String(bytes, UTF_8).stripSuffix("\n"))
      .left
      .map(fs => fs.map(f => s"${f.field}: ${f.detail}").mkString("; "))

  /** One written descriptor: consumer, path, SHA-256 of its bytes read back, its member tables. */
  final case class Written(consumer: ConsumerTarget, path: String, sha256: String, tables: Int)

  private def readAll(fs: FileSystem, p: Path): Array[Byte] =
    val in = fs.open(p)
    try in.readAllBytes()
    finally in.close()

  /** Builds and writes the four descriptors under `<outRoot>/consumer-handoff/` from the export
    * manifest `exportManifestBytes` (exactly the bytes read back from storage). The directory must
    * not exist. Each file is read back, decoded (core validation) and cross-checked; any failure
    * throws (IllegalStateException). Returns what was written, in FileNames order.
    */
  def write(
      fs: FileSystem,
      outRoot: Path,
      exportManifestBytes: Array[Byte],
      runId: Option[RunId] = None
  ): Vector[Written] =
    val sha = Hashing.sha256Hex(exportManifestBytes)
    val source = decodeExportManifest(exportManifestBytes)
      .fold(e => throw IllegalStateException(s"export manifest invalid: $e"), identity)
    val manifests = build(source, sha, runId)
      .fold(
        errs => throw IllegalStateException(s"consumer handoff: ${errs.mkString("; ")}"),
        identity
      )
    val dir = fs.makeQualified(Path(outRoot, HandoffDeclarations.Directory))
    val wfs = descriptorFileSystem(fs)
    if wfs.exists(dir) then throw IllegalStateException(s"$dir already exists")
    if !wfs.mkdirs(dir) then throw IllegalStateException(s"$dir could not be created")
    val names = HandoffDeclarations.FileNames.toMap
    val written = manifests.map { m =>
      val line = Wire
        .encode(m)
        .fold(f => throw IllegalStateException(s"consumer handoff ${m.consumer}: $f"), identity)
      val p = Path(dir, names(m.consumer))
      val out = wfs.create(p, false)
      try out.write((line + "\n").getBytes(UTF_8))
      finally out.close()
      val back = readAll(wfs, p)
      val decoded = Wire
        .decode[ConsumerHandoffManifest](String(back, UTF_8).stripSuffix("\n"))
        .fold(f => throw IllegalStateException(s"$p read back invalid: $f"), identity)
      val cross = ConsumerHandoffManifest.crossCheck(decoded, source, sha)
      if cross.nonEmpty || decoded != m then
        throw IllegalStateException(s"$p read back differs or fails the cross-check: $cross")
      val rel = s"${HandoffDeclarations.Directory}/${names(m.consumer)}"
      Written(m.consumer, rel, Hashing.sha256Hex(back), m.tables.size)
    }
    val present = directoryEntries(wfs, dir)
    if present != expectedFiles then
      throw IllegalStateException(
        s"$dir must hold exactly ${expectedFiles.mkString(", ")}; found ${present.mkString(", ")}"
      )
    written

  /** The four descriptor file names, sorted: the exact content of `<out>/consumer-handoff/`. */
  val expectedFiles: Vector[String] = HandoffDeclarations.FileNames.map(_._2).sorted

  /** Every entry name directly under `dir` (hidden names included), sorted. */
  def directoryEntries(fs: FileSystem, dir: Path): Vector[String] =
    fs.listStatus(dir).toVector.map(_.getPath.getName).sorted

  /** The file system the descriptors are written and read back through: for a checksummed file
    * system (the Hadoop local file system) its raw file system, so no `.crc` sidecar is written
    * next to a descriptor (each descriptor carries its own binding: the export-manifest SHA-256 and
    * the read-back cross-check). Any other file system (for example S3A) is used as given. The
    * shared instance is never reconfigured (no `setWriteChecksum` on a cached file system).
    */
  def descriptorFileSystem(fs: FileSystem): FileSystem =
    fs match
      case c: ChecksumFileSystem => c.getRawFileSystem
      case other                 => other
