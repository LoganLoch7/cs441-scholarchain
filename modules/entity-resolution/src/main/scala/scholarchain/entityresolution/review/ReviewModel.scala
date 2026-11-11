package scholarchain.entityresolution.review

import scholarchain.core.blocking.{CandidateEntityKind, RefKind}
import scholarchain.core.json.ScholarJson
import scholarchain.entityresolution.io.{InputFile, Origin}

/** Review-queue versions (SPEC.md section 13). Changing a seed, a share, a stratum definition or a
  * cap is a new queue version; it is never done after labels exist.
  */
object QueueDesign:
  val QueueVersion = "er-review-v1"
  val PairSchema = "er-review-pair-v1"
  val ManifestSchema = "er-review-manifest-v1"
  val BuilderVersion = "er-review-builder-1"

  /** Fixed before any label exists; never searched or tuned. */
  val SplitSeed = "er-review-v1/split/seed-1"
  val SampleSeed = "er-review-v1/sample/seed-1"

  /** Held-out share of split-unit weight (refs): 2/5, calibration 3/5. */
  val HeldOutNumerator = 2
  val HeldOutDenominator = 5

  val QueueFile = "review-queue.jsonl"
  val ManifestFile = "queue-manifest.json"
  val CalibrationCsv = "review-calibration.csv"
  val HeldOutCsv = "review-held-out.csv"

/** Calibration (policy development) or held-out (evaluation only, sealed until a policy is frozen).
  */
enum ReviewSplit(val wire: String):
  case CALIBRATION extends ReviewSplit("calibration")
  case HELD_OUT extends ReviewSplit("held-out")

object ReviewSplit:
  given ScholarJson.ReadWriter[ReviewSplit] =
    ScholarJson.enumReadWriter("ReviewSplit", ReviewSplit.values)

/** Whether blocking-v1 produced the pair: a MatchCandidate, co-membership of a verified
  * IDENTIFIER_GROUP block, both, or neither. Needed for candidate-generation coverage.
  */
enum GeneratedBy:
  case MATCH_CANDIDATE, IDENTIFIER_GROUP, MATCH_CANDIDATE_AND_IDENTIFIER_GROUP, NOT_GENERATED

object GeneratedBy:
  given ScholarJson.ReadWriter[GeneratedBy] =
    ScholarJson.enumReadWriter("GeneratedBy", GeneratedBy.values)

/** Sampling strata, in priority order per entity kind (a pair belongs to the first that matches).
  */
enum Stratum(val kind: CandidateEntityKind, val description: String):
  case R_ID_CONFLICT_BLOCKED
      extends Stratum(
        CandidateEntityKind.RESEARCHER,
        "MatchCandidate with an ORCID or DBLP-pid conflict (authoritative-ID conflict)"
      )
  case R_BLOCKED_CANDIDATE
      extends Stratum(
        CandidateEntityKind.RESEARCHER,
        "MatchCandidate without an ID conflict (hard: blocking found it, no ID decides it)"
      )
  case R_ID_CONFLICT_OTHER
      extends Stratum(
        CandidateEntityKind.RESEARCHER,
        "not a MatchCandidate; ORCID or DBLP-pid conflict, and a shared verified ID group, " +
          "family name equal or name.jw >= 0.85"
      )
  case R_EXACT_ID
      extends Stratum(
        CandidateEntityKind.RESEARCHER,
        "co-members of a verified id-orcid / id-dblp-pid group, no conflict (easy positive)"
      )
  case R_SAME_WORK_OTHER_POSITION
      extends Stratum(
        CandidateEntityKind.RESEARCHER,
        "same DOI-identified work, different author position (expected negative)"
      )
  case R_SAME_FAMILY_NOT_BLOCKED
      extends Stratum(
        CandidateEntityKind.RESEARCHER,
        "not generated; family name equal (ambiguous-looking)"
      )
  case R_SIMILAR_NAME_NOT_BLOCKED
      extends Stratum(
        CandidateEntityKind.RESEARCHER,
        "not generated; name.jw >= 0.80 or name.tokenJaccard >= 0.5 (similar or reordered name)"
      )
  case R_RANDOM
      extends Stratum(CandidateEntityKind.RESEARCHER, "any other eligible pair (random negative)")
  case W_ID_CONFLICT_BLOCKED
      extends Stratum(CandidateEntityKind.WORK, "MatchCandidate with a DOI or arXiv conflict")
  case W_BLOCKED_CANDIDATE
      extends Stratum(CandidateEntityKind.WORK, "MatchCandidate without an ID conflict")
  case W_ID_CONFLICT_OTHER
      extends Stratum(
        CandidateEntityKind.WORK,
        "not a MatchCandidate; DOI or arXiv conflict, and a shared verified ID group or " +
          "title.tokenJaccard >= 0.5"
      )
  case W_EXACT_ID
      extends Stratum(
        CandidateEntityKind.WORK,
        "co-members of a verified id-doi / id-arxiv / id-openalex-work group (easy positive)"
      )
  case W_SIMILAR_TITLE_NOT_BLOCKED
      extends Stratum(
        CandidateEntityKind.WORK,
        "not generated; title.tokenJaccard >= 0.1 or title.jw >= 0.75"
      )
  case W_RANDOM
      extends Stratum(CandidateEntityKind.WORK, "any other eligible pair (random negative)")

object Stratum:
  given ScholarJson.ReadWriter[Stratum] = ScholarJson.enumReadWriter("Stratum", Stratum.values)

/** Human-readable source context of one side of a pair, taken from the validated source records
  * (never from features). Identifier values are normalized when valid, otherwise `<raw> [invalid]`.
  */
final case class SideContext(
    ref: String,
    refKind: RefKind,
    source: String,
    sourceRecordId: String,
    displayNames: Vector[String],
    position: Option[Int] = None,
    teamSize: Option[Int] = None,
    coauthors: Vector[String],
    authors: Vector[String],
    workRecordId: Option[String] = None,
    workTitle: Option[String] = None,
    workYear: Option[String] = None,
    venue: Option[String] = None,
    doi: Option[String] = None,
    arxivIds: Vector[String],
    orcids: Vector[String],
    openalexIds: Vector[String],
    dblpPids: Vector[String],
    dblpKey: Option[String] = None,
    affiliations: Vector[String],
    claimedWorkDois: Vector[String],
    urls: Vector[String]
)

object SideContext:
  given ScholarJson.ReadWriter[SideContext] = ScholarJson.macroRW

/** One review pair (er-review-pair-v1). It carries NO feature, score, prediction or decision. */
final case class ReviewPair(
    schemaVersion: String,
    queueVersion: String,
    reviewPairId: String,
    entityKind: CandidateEntityKind,
    split: ReviewSplit,
    splitUnit: String,
    stratum: Stratum,
    generatedBy: GeneratedBy,
    blockKeys: Vector[String],
    identifierGroupKeys: Vector[String],
    refA: String,
    refB: String,
    refKindA: RefKind,
    refKindB: RefKind,
    sourceRecordIdA: String,
    sourceRecordIdB: String,
    signatureDigestA: String,
    signatureDigestB: String,
    sideA: SideContext,
    sideB: SideContext,
    datasetSnapshot: String,
    inputRunIds: Vector[String],
    inputSetDigest: String,
    evidence: Vector[Origin]
)

object ReviewPair:
  given ScholarJson.ReadWriter[ReviewPair] = ScholarJson.macroRW

final case class InputRunInfo(
    runId: String,
    step: String,
    stepVersion: String,
    parentRunIds: Vector[String],
    manifestSha256: String
)

object InputRunInfo:
  given ScholarJson.ReadWriter[InputRunInfo] = ScholarJson.macroRW

final case class SplitUnitInfo(unitId: String, split: ReviewSplit, refs: Int, nodes: Int)

object SplitUnitInfo:
  given ScholarJson.ReadWriter[SplitUnitInfo] = ScholarJson.macroRW

/** Per kind, stratum and split: eligible pairs available, the cap, and pairs selected. */
final case class StratumCount(
    entityKind: CandidateEntityKind,
    stratum: Stratum,
    split: ReviewSplit,
    available: Int,
    cap: Option[Int] = None,
    selected: Int
)

object StratumCount:
  given ScholarJson.ReadWriter[StratumCount] = ScholarJson.macroRW

final case class CellCount(
    entityKind: CandidateEntityKind,
    stratum: Stratum,
    split: ReviewSplit,
    generatedBy: GeneratedBy,
    pairs: Int
)

object CellCount:
  given ScholarJson.ReadWriter[CellCount] = ScholarJson.macroRW

/** Eligible pairs per kind and generator, split by whether both sides fall in one split. */
final case class UniverseCount(
    entityKind: CandidateEntityKind,
    generatedBy: GeneratedBy,
    eligible: Int,
    crossSplitExcluded: Int
)

object UniverseCount:
  given ScholarJson.ReadWriter[UniverseCount] = ScholarJson.macroRW

final case class OutputFile(name: String, sha256: String, records: Int)

object OutputFile:
  given ScholarJson.ReadWriter[OutputFile] = ScholarJson.macroRW

/** The queue manifest (er-review-manifest-v1): inputs, design, counts and output digests. It has no
  * timestamp, so identical inputs give identical bytes.
  */
final case class QueueManifest(
    schemaVersion: String,
    queueVersion: String,
    builderVersion: String,
    blockingVersion: String,
    featureVersion: String,
    splitSeed: String,
    sampleSeed: String,
    heldOutShare: String,
    blinding: String,
    datasetSnapshot: String,
    inputRuns: Vector[InputRunInfo],
    inputFiles: Vector[InputFile],
    inputSetDigest: String,
    verifiedBlocks: Int,
    verifiedMembers: Int,
    units: Vector[SplitUnitInfo],
    universe: Vector[UniverseCount],
    strata: Vector[StratumCount],
    cells: Vector[CellCount],
    notes: Vector[String],
    outputs: Vector[OutputFile]
)

object QueueManifest:
  given ScholarJson.ReadWriter[QueueManifest] = ScholarJson.macroRW
