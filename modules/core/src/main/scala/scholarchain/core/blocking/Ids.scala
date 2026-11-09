package scholarchain.core.blocking

import scholarchain.core.id.{CodePointOrder, Hashing, IdGrammar, StableRef}
import scholarchain.core.json.ScholarJson

/** Candidate block: `block:v1:<digest("candidate-block", blockingVersion, renderedKey)>`. */
opaque type BlockId = String

object BlockId:
  private val Prefix = "block:v1:"

  def parse(s: String): Either[String, BlockId] = IdGrammar.hashed("BlockId", Prefix, s)

  def of(blockingVersion: String, renderedKey: String): BlockId =
    Prefix + Hashing.digest("candidate-block", blockingVersion, renderedKey)

  extension (id: BlockId) def value: String = id

  given ScholarJson.ReadWriter[BlockId] =
    ScholarJson.validatedString[BlockId]("BlockId", r => r, parse)

/** Candidate pair: `cand:v1:<digest("candidate-pair", entityKind, a, b)>` for the canonical pair
  * `(a, b)`. It names neither a version nor a run, so one pair has one ID across runs.
  */
opaque type CandidatePairId = String

object CandidatePairId:
  private val Prefix = "cand:v1:"

  def parse(s: String): Either[String, CandidatePairId] =
    IdGrammar.hashed("CandidatePairId", Prefix, s)

  def of(kind: CandidateEntityKind, a: StableRef, b: StableRef): CandidatePairId =
    Prefix + Hashing.digest("candidate-pair", kind.toString, a.value, b.value)

  extension (id: CandidatePairId) def value: String = id

  given ScholarJson.ReadWriter[CandidatePairId] =
    ScholarJson.validatedString[CandidatePairId]("CandidatePairId", r => r, parse)

/** Canonical candidate pairs (blocking-v1). */
object CandidatePair:
  /** `(a, b)` with `a < b` in code-point order; `None` for a self-pair. */
  def canonical(x: StableRef, y: StableRef): Option[(StableRef, StableRef)] =
    val c = CodePointOrder.compare(x.value, y.value)
    if c == 0 then None else if c < 0 then Some((x, y)) else Some((y, x))

  def pairId(kind: CandidateEntityKind, a: StableRef, b: StableRef): CandidatePairId =
    CandidatePairId.of(kind, a, b)
