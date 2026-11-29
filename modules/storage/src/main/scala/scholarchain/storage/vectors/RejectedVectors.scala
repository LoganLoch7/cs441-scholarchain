package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.id.RunId
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.port.{
  PortError,
  VectorKey,
  VectorPutResult,
  VectorRecord,
  VectorRejection,
  VectorWriter
}
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** One vector a load did NOT write, as a durable record (`rejected-vector-v1`, one JSON line per
  * record in the core wire-line form). The loader (step S2) writes these lines to S3 under the
  * `reports/` area, so a rejection is never only a counter.
  *
  *   - `loadRunId`: the load run that submitted the vector; `sourceExportRunId`: the export run the
  *     vector's text comes from (provenance of the rejection);
  *   - `index` and `key`: where the vector was going and its content-derived key;
  *   - `reasonCode`: the code of [[VectorPlanning]] (`DIMENSION_MISMATCH`, `KEY_CONFLICT`,
  *     `SERVICE_REJECTED`, `DUPLICATE_KEY_IN_INPUT`, ...); `reason`: the bounded reason text, which
  *     starts with the code. Neither ever holds vector values, text or a provider reply;
  *   - `textHash`: the hash of the vector's text when the submitted record had one.
  *
  * This shape is defined in storage because only the storage loader writes and reads it. If another
  * module must read it, it has to become a core contract (domain-engineer).
  */
final case class RejectedVectorRecord(
    loadRunId: RunId,
    sourceExportRunId: RunId,
    index: VectorIndexKind,
    key: VectorKey,
    reasonCode: String,
    reason: String,
    textHash: Option[String] = None
)

object RejectedVectorRecord:
  val Schema: SchemaVersion =
    SchemaVersion.parse("rejected-vector-v1").fold(e => throw IllegalStateException(e), identity)

  given rw: ScholarJson.ReadWriter[RejectedVectorRecord] = ScholarJson.macroRW

  private def bad(field: String, detail: String): ValidationFinding =
    ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)

  def validate(r: RejectedVectorRecord): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if !r.reasonCode.matches("[A-Z][A-Z0-9_]{0,63}") then b += bad("reasonCode", "is not a code")
    if r.reason.isBlank || r.reason.length > VectorPutResult.MaxReasonLength ||
      r.reason.exists(_.isControl)
    then b += bad("reason", "must be 1..256 printable characters")
    else if VectorPlanning.codeOf(r.reason) != r.reasonCode then
      b += bad("reason", "does not start with reasonCode")
    if r.loadRunId == r.sourceExportRunId then
      b += bad("loadRunId", "a load run is not the export run")
    b.result()

  given codec: RecordCodec[RejectedVectorRecord] =
    RecordCodec(Schema, rw, validate, provenanceRequired = false)

  /** The record of one rejection of a put. */
  def of(
      loadRunId: RunId,
      sourceExportRunId: RunId,
      index: VectorIndexKind,
      rejection: VectorRejection,
      textHash: Option[String]
  ): RejectedVectorRecord =
    RejectedVectorRecord(
      loadRunId,
      sourceExportRunId,
      index,
      rejection.key,
      VectorPlanning.codeOf(rejection.reason),
      rejection.reason,
      textHash
    )

  /** JSON lines (each ending with `\n`); Left on the first record that fails validation. */
  def encodeLines(
      records: Vector[RejectedVectorRecord]
  ): Either[Vector[ValidationFinding], Array[Byte]] =
    records
      .foldLeft[Either[Vector[ValidationFinding], StringBuilder]](Right(StringBuilder())) {
        (acc, r) =>
          acc.flatMap(sb => Wire.encode(r).map(line => sb.append(line).append('\n')))
      }
      .map(_.toString.getBytes(UTF_8))

  def decodeLines(
      bytes: Array[Byte]
  ): Either[Vector[ValidationFinding], Vector[RejectedVectorRecord]] =
    new String(bytes, UTF_8)
      .split('\n')
      .toVector
      .filter(_.nonEmpty)
      .foldLeft[Either[Vector[ValidationFinding], Vector[RejectedVectorRecord]]](
        Right(Vector.empty)
      ) { (acc, line) =>
        acc.flatMap(v => Wire.decode[RejectedVectorRecord](line).map(v :+ _))
      }

/** Writes ANY number of records through a [[VectorWriter]] (live or fake) in port-sized batches.
  *
  * DUPLICATE KEYS IN THE INPUT are resolved deterministically before anything is sent: the FIRST
  * occurrence of a key (in input order) is submitted; EVERY LATER occurrence is rejected with
  * [[VectorPlanning.DuplicateInput]], whether or not it equals the first. (The port itself refuses
  * a batch with a repeated key as a whole, core `VectorWriter.checkBatch`.)
  *
  * The first occurrences are then put in chunks of at most `VectorWriter.MaxBatch` (500). A failed
  * chunk fails the call (`Left`); chunks already written stay written and repeating the call skips
  * them (idempotent by `VectorWriter.decide`).
  */
object VectorBulkWriter:
  /** `result` accounts for the DISTINCT keys (so `VectorPutResult.validate(result, distinct keys)`
    * holds); `duplicateInputs` has one rejection per later occurrence, in input order; `submitted`
    * = result.total + duplicateInputs.size is the number of input records.
    */
  final case class Result(
      result: VectorPutResult,
      duplicateInputs: Vector[VectorRejection],
      batches: Int
  ):
    def submitted: Int = result.total + duplicateInputs.size
    def allRejections: Vector[VectorRejection] = result.rejected ++ duplicateInputs

  def putAll(
      writer: VectorWriter,
      index: VectorIndexKind,
      records: Vector[VectorRecord]
  ): Either[PortError, Result] =
    val seen = scala.collection.mutable.Set.empty[VectorKey]
    val (first, later) = records.partition(r => seen.add(r.key))
    val duplicates = later.map { r =>
      VectorRejection(
        r.key,
        VectorPlanning.reason(
          VectorPlanning.DuplicateInput,
          "a later occurrence of a key of this input; the first occurrence was submitted"
        )
      )
    }
    val chunks = first.grouped(VectorWriter.MaxBatch).toVector
    chunks
      .foldLeft[Either[PortError, VectorPutResult]](Right(VectorPutResult(0, 0, Vector.empty))) {
        (acc, chunk) =>
          acc.flatMap { done =>
            writer.put(index, chunk).map { r =>
              VectorPutResult(
                done.written + r.written,
                done.skippedUnchanged + r.skippedUnchanged,
                done.rejected ++ r.rejected
              )
            }
          }
      }
      .map(Result(_, duplicates, chunks.size))
