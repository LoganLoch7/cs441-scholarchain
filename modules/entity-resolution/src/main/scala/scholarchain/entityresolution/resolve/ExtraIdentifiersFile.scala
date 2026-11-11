package scholarchain.entityresolution.resolve

import java.nio.file.{Files, Path}
import java.time.Instant

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.blocking.CandidateSignature
import scholarchain.core.id.{Hashing, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.entityresolution.io.RunInputs

/** One line of the module-local extra-identifier input file (`er-extra-identifier-v1`, SPEC.md
  * section 24.6): an identifier that no core contract can carry yet (Semantic Scholar paper /
  * corpus / author IDs, repository URLs; gap G7), asserted by `source` in its record
  * `sourceRecordId`, retrieved at `retrievedAt`.
  */
final case class ExtraIdentifierRecord(
    schemaVersion: String,
    ref: StableRef,
    scheme: ExtraScheme,
    raw: String,
    source: String,
    sourceRecordId: String,
    retrievedAt: String
)

object ExtraIdentifierRecord:
  val Schema = "er-extra-identifier-v1"
  given ScholarJson.ReadWriter[ExtraIdentifierRecord] = ScholarJson.macroRW

/** The loaded extra-identifier file: its identifiers and the SHA-256 of its bytes. */
final case class ExtraIdentifiersInput(extras: Vector[ExtraIdentifier], fileSha256: String)

/** Reader of `RunResolution --extra-identifiers FILE`. Fail closed: any finding refuses the run.
  *   - strict UTF-8 JSON Lines (no empty line, no CR), every line an `er-extra-identifier-v1`;
  *   - `source`: a label (`[A-Z][A-Z0-9_]{1,31}`, for example `SEMANTIC_SCHOLAR`); `sourceRecordId`
  *     and `raw`: non-blank; `retrievedAt`: an ISO-8601 instant;
  *   - `raw` must be a valid value of its scheme (40-hex paper SHA, digit corpus / author IDs, an
  *     http(s) URL);
  *   - no duplicate (ref, scheme, raw) assertion;
  *   - after the inputs are verified ([[checkAgainst]]): every ref is a signature of the run and
  *     the scheme is compatible with its ref kind (a work identifier never lands on a researcher).
  */
object ExtraIdentifiersFile:
  private val SourceLabel = """[A-Z][A-Z0-9_]{1,31}""".r

  private def valid(r: ExtraIdentifierRecord): Boolean =
    r.scheme match
      case ExtraScheme.SEMANTIC_SCHOLAR_PAPER  => IdRules.s2Paper(r.raw).nonEmpty
      case ExtraScheme.SEMANTIC_SCHOLAR_CORPUS => IdRules.digits(r.raw).nonEmpty
      case ExtraScheme.SEMANTIC_SCHOLAR_AUTHOR => IdRules.digits(r.raw).nonEmpty
      case ExtraScheme.REPOSITORY_URL          => IdRules.classifyUrl(r.raw).nonEmpty

  def parse(bytes: Array[Byte], name: String): Either[Vector[String], ExtraIdentifiersInput] =
    RunInputs
      .utf8(bytes)
      .flatMap(RunInputs.lines)
      .left
      .map(e => Vector(s"$name: $e"))
      .flatMap { ls =>
        val parsed = ls.zipWithIndex.map { (l, i) =>
          val at = s"$name:${i + 1}"
          Try(ScholarJson.read[ExtraIdentifierRecord](l)).toEither.left
            .map(e => Vector(s"$at: ${e.getMessage}"))
            .flatMap { r =>
              val errs = Vector(
                Option.when(r.schemaVersion != ExtraIdentifierRecord.Schema)(
                  s"$at: schemaVersion ${r.schemaVersion} is not ${ExtraIdentifierRecord.Schema}"
                ),
                Option.when(!SourceLabel.matches(r.source))(s"$at: source is not a label"),
                Option.when(r.sourceRecordId.trim.isEmpty)(s"$at: sourceRecordId is blank"),
                Option.when(r.raw.trim.isEmpty)(s"$at: raw is blank"),
                Option.when(Try(Instant.parse(r.retrievedAt)).isFailure)(
                  s"$at: retrievedAt is not an ISO-8601 instant"
                ),
                Option.when(r.raw.trim.nonEmpty && !valid(r))(
                  s"$at: '${r.raw}' is not a valid ${r.scheme} value"
                )
              ).flatten
              Either.cond(errs.isEmpty, r, errs)
            }
        }
        val errs = parsed.collect { case Left(e) => e }.flatten
        val recs = parsed.collect { case Right(r) => r }
        val keys = recs.map(r => (r.ref.value, r.scheme, r.raw.trim))
        val dups = keys
          .diff(keys.distinct)
          .distinct
          .map((ref, s, raw) => s"$name: duplicate assertion $s '$raw' for $ref")
        if errs.nonEmpty || dups.nonEmpty then Left(errs ++ dups)
        else
          Right(
            ExtraIdentifiersInput(
              recs.map(r =>
                ExtraIdentifier(r.ref, r.scheme, r.raw, r.source, Some(r.sourceRecordId))
              ),
              Hashing.sha256Hex(bytes)
            )
          )
      }

  def load(path: Path): Either[Vector[String], ExtraIdentifiersInput] =
    val bytes =
      try Right(Files.readAllBytes(path))
      catch case NonFatal(e) => Left(Vector(s"$path: cannot read (${e.getClass.getSimpleName})"))
    bytes.flatMap(parse(_, path.toString))

  /** Every extra must name a signature of the run with a compatible ref kind. */
  def checkAgainst(
      extras: Vector[ExtraIdentifier],
      sigs: Map[String, CandidateSignature]
  ): Vector[String] =
    extras.flatMap { e =>
      sigs.get(e.ref.value) match
        case None    => Vector(s"extra identifier for unknown ref ${e.ref.value}")
        case Some(s) =>
          SideIds
            .of(s, Vector(e))
            .ignored
            .map(i => s"extra identifier ${e.scheme} '${e.raw}' for ${e.ref.value}: $i")
    }
