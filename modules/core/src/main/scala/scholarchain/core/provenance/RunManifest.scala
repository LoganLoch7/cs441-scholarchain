package scholarchain.core.provenance

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import scala.util.Try

import scholarchain.core.enums.SourceType
import scholarchain.core.id.{FileSetSha256, Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** One dataset input of a run: source, snapshot label, checksum (`<algorithm>:<hex>`) and URI. For
  * live-API subsets, `retrievedAt` (ISO-8601 instant; informational, never part of any ID) and
  * `selection` (the query or parameters used) may be recorded.
  *
  * Checksum label rule (SPEC-P6-SCALE-V2 section 4.5): the label names the algorithm actually
  * computed. New Phase 6 Spark runs label a set of input files `file-set-sha256-v1:<hex>`
  * ([[DatasetInputChecksum.fileSet]]: path relative to `uri`, size, SHA-256 of the bytes).
  * HISTORICAL: in i01-i08, Spark SCHOLARCHAIN inputs labelled `sha256:` hold the composite
  * `digest("spark-input-set-v1", basename, fileHash, ...)`, not the SHA-256 of any file; those
  * recorded values keep that meaning and are never reinterpreted or rewritten.
  */
final case class DatasetInput(
    sourceType: SourceType,
    snapshot: String,
    checksum: String,
    uri: String,
    retrievedAt: Option[String] = None,
    selection: Option[String] = None
)

object DatasetInput:
  given ScholarJson.ReadWriter[DatasetInput] = ScholarJson.macroRW

/** Checksum values of dataset inputs (label rule of [[DatasetInput]]). */
object DatasetInputChecksum:
  /** `file-set-sha256-v1:<hex>` over (path relative to the input URI, size, file SHA-256). */
  def fileSet(entries: Iterable[FileSetSha256.Entry]): Either[String, String] =
    FileSetSha256.of(entries)

/** Immutable run manifest (README:1095). The stage driver (Hadoop or Spark code) creates a fresh
  * [[RunId]], writes exactly one manifest before any output of the run, and never rewrites it;
  * completion status is recorded elsewhere, never by editing the manifest. Where the manifest is
  * stored, and how write-once is enforced, belongs to the writing stage. Every record of the run
  * refers to it through `provenance.runId`; [[RunManifest.hash]] lets evidence cite its exact
  * bytes. `createdAt` is informational and is never an input of any ID.
  *
  * The manifest is the provenance ANCHOR of a run (human ruling): it has no recursive `provenance`
  * field. Instead it must itself carry everything a provenance chain needs, all as required fields:
  * the run identity (`runId`), the code identity (`codeRevision`, `step`, `stepVersion`), the
  * configuration identity (`configVersion`, `configHash`), and the run's inputs, which are the
  * dataset inputs with their checksums (`inputs`) and/or the parent runs whose outputs it consumed
  * (`parentRunIds`). A manifest with neither dataset inputs nor parent runs is rejected, because
  * nothing would trace the run back to source data.
  */
final case class RunManifest(
    runId: RunId,
    parentRunIds: Vector[RunId],
    step: String,
    stepVersion: String,
    codeRevision: String,
    configVersion: Int,
    configHash: String,
    inputs: Vector[DatasetInput],
    parameters: Map[String, String],
    outputSchemaVersions: Vector[String],
    createdAt: String
)

object RunManifest:
  /** Maps are written in code-point key order (canonical bytes). */
  given ScholarJson.ReadWriter[Map[String, String]] = ScholarJson.sortedMapReadWriter[String]
  given rw: ScholarJson.ReadWriter[RunManifest] = ScholarJson.macroRW

  private val GitSha = "[0-9a-f]{40}".r
  private val Checksum = "[a-z0-9-]+:[0-9a-f]{8,128}".r

  def validate(m: RunManifest): Vector[ValidationFinding] =
    def bad(field: String, detail: String) =
      ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)
    val b = Vector.newBuilder[ValidationFinding]
    if !Provenance.isStep(m.step) then b += bad("step", "not a dotted lowercase name")
    if !Provenance.isLabel(m.stepVersion) then b += bad("stepVersion", "not a label")
    if !GitSha.matches(m.codeRevision) then b += bad("codeRevision", "not a 40-hex git SHA")
    if m.configVersion < 1 then b += bad("configVersion", "must be >= 1")
    if !(m.configHash.startsWith("sha256:") && Hashing.isHex64(m.configHash.drop(7))) then
      b += bad("configHash", "not sha256:<64 hex>")
    if m.parentRunIds.contains(m.runId) then b += bad("parentRunIds", "a run cannot be its parent")
    if m.inputs.isEmpty && m.parentRunIds.isEmpty then
      b += bad("inputs", "a run needs dataset inputs or parent runs to anchor its provenance")
    m.inputs.zipWithIndex.foreach { (in, i) =>
      if !Checksum.matches(in.checksum) then
        b += bad(s"inputs[$i].checksum", "not <algorithm>:<hex>")
      if !Provenance.isLabel(in.snapshot) then b += bad(s"inputs[$i].snapshot", "not a label")
      if in.uri.isBlank then b += bad(s"inputs[$i].uri", "blank")
      in.retrievedAt
        .filter(t => Try(Instant.parse(t)).isFailure)
        .foreach(_ => b += bad(s"inputs[$i].retrievedAt", "not an ISO-8601 instant"))
      in.selection.filter(_.isBlank).foreach(_ => b += bad(s"inputs[$i].selection", "blank"))
    }
    m.outputSchemaVersions.foreach { v =>
      if SchemaVersion.parse(v).isLeft then b += bad("outputSchemaVersions", s"'$v' malformed")
    }
    if Try(Instant.parse(m.createdAt)).isFailure then
      b += bad("createdAt", "not an ISO-8601 instant")
    b.result()

  given codec: RecordCodec[RunManifest] =
    RecordCodec(SchemaVersion.RunManifest, rw, validate, provenanceRequired = false)

  /** `sha256:<hex>` of the manifest's canonical wire bytes. */
  def hash(m: RunManifest): String =
    "sha256:" + Hashing.sha256Hex(ujson.write(Wire.toJson(m)).getBytes(UTF_8))
