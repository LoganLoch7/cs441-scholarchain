package scholarchain.entityresolution.resolve

import scala.collection.mutable
import scala.util.control.NonFatal

import upickle.core.{ArrVisitor, ObjVisitor, Visitor}

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.core.json.ScholarJson
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.review.SideContext

/** The only content an adjudicator sees besides the fixed prompt (er-adjudicate-input-v1). Every
  * field is an immutable copy; the adjudicator can never alter a source record.
  */
final case class AdjudicationInput(
    schemaVersion: String,
    pairId: String,
    entityKind: CandidateEntityKind,
    policyVersion: String,
    promptVersion: String,
    sideA: SideContext,
    sideB: SideContext,
    identifiers: Vector[String],
    features: Map[String, Double],
    band: String,
    authoritativeConflicts: Vector[String]
)

object AdjudicationInput:
  given ScholarJson.ReadWriter[Map[String, Double]] = ScholarJson.sortedMapReadWriter[Double]
  given ScholarJson.ReadWriter[AdjudicationInput] = ScholarJson.macroRW

/** What an adjudicator returned. */
enum AdjudicatorReply:
  case Output(text: String)
  case Unavailable(reason: String)
  case Timeout

  /** p0r8 (ER-9): a specific production-adapter failure. `code` must be one of
    * [[Adjudication.AdapterFailureCodes]] (otherwise it is recorded as `LLM_UNAVAILABLE`); the pair
    * stays UNRESOLVED and nothing is cached.
    */
  case Failed(code: String, detail: String)

/** An adjudicator. The default of every run is [[Adjudicator.Unavailable]]; since p0r8 (ER-9) a
  * production adapter ([[BedrockConverseAdjudicator]]) can be selected explicitly with a complete
  * adapter configuration (no live call is ever made by tests: they use a fixture transport).
  * `modelVersion` is recorded in decisions and the cache key; a test double's model version must
  * say that it is a test double. `identityParameters` (run-manifest parameters `er.adjudicator*`)
  * record a production adapter's configuration identity; empty for every other adjudicator.
  */
trait Adjudicator:
  def modelVersion: String
  def adjudicate(prompt: String, input: AdjudicationInput): AdjudicatorReply
  def identityParameters: Map[String, String] = Map.empty

object Adjudicator:
  /** The adjudicator of every real run: always unavailable, so band pairs stay UNRESOLVED. */
  object Unavailable extends Adjudicator:
    val modelVersion: String = "none-unavailable"
    def adjudicate(prompt: String, input: AdjudicationInput): AdjudicatorReply =
      AdjudicatorReply.Unavailable(
        "no adjudicator is configured (default none-unavailable; no call is made)"
      )

/** The implementation identity of the adjudicator a run used, produced by the code, not by a caller
  * string (ER-7, human ruling D; SPEC.md section 25.5):
  *   - `implementation`: the runtime class name of the adjudicator object;
  *   - `coverage`: [[AdjudicatorIdentity.ModuleCoverage]] when that class was loaded from the
  *     module's own code source, so its class file is one of the files the module code digest
  *     (`er.codeDigest`) hashes; [[AdjudicatorIdentity.NotCovered]] otherwise (for example a test
  *     double compiled into test classes).
  *
  * For the current human evaluation only [[Adjudicator.Unavailable]] (`none-unavailable`) is
  * allowed; calibrate, freeze and held-out evaluation refuse anything else. A test double can never
  * be recorded as `none-unavailable` ([[refusal]]). Stronger binding of a future live adapter
  * (model, endpoint and prompt attestation) is DEFERRED and must be completed before any real
  * LLM-adjudicated metric is reported.
  */
final case class AdjudicatorIdentity(implementation: String, coverage: String)

object AdjudicatorIdentity:
  val ModuleCoverage = "er-module-code-digest"
  val NotCovered = "not-covered"

  /** The only adjudicator implementation the current human evaluation allows. */
  val UnavailableImplementation: String = Adjudicator.Unavailable.getClass.getName
  val UnavailableModelVersion: String = Adjudicator.Unavailable.modelVersion

  private def codeSource(c: Class[?]): Option[java.net.URI] =
    try
      Option(c.getProtectionDomain.getCodeSource).flatMap(cs => Option(cs.getLocation)).map(_.toURI)
    catch case NonFatal(_) => None

  def of(a: Adjudicator): AdjudicatorIdentity =
    val cls = a.getClass
    val covered = codeSource(cls).exists(u => codeSource(classOf[Adjudicator]).contains(u))
    AdjudicatorIdentity(cls.getName, if covered then ModuleCoverage else NotCovered)

  /** Why an adjudicator may not produce a run: any adjudicator other than
    * [[Adjudicator.Unavailable]] that reports the model version `none-unavailable` (any casing).
    */
  def refusal(a: Adjudicator): Option[String] =
    Option.when(
      a.modelVersion.trim
        .equalsIgnoreCase(UnavailableModelVersion) && !(a eq Adjudicator.Unavailable)
    )(
      s"adjudicator ${a.getClass.getName} reports model version '${a.modelVersion}', which only " +
        s"Adjudicator.Unavailable may record (a test double is never recorded as " +
        s"$UnavailableModelVersion)"
    )

  /** Evaluation findings for one ER run manifest: the run must have recorded the model version
    * `none-unavailable`, the implementation [[UnavailableImplementation]] and module-digest
    * coverage (the code identity checks then bind that class file to the running code).
    */
  def evaluationFindings(runId: String, parameters: Map[String, String]): Vector[String] =
    Vector(
      Option.when(!parameters.get("er.adjudicatorModelVersion").contains(UnavailableModelVersion))(
        s"ER run $runId: adjudicator model ${parameters.getOrElse("er.adjudicatorModelVersion", "missing")}" +
          s" is not $UnavailableModelVersion (the only adjudicator the current evaluation allows)"
      ),
      Option.when(
        !parameters.get("er.adjudicatorImplementation").contains(UnavailableImplementation)
      )(
        s"ER run $runId: adjudicator implementation " +
          s"${parameters.getOrElse("er.adjudicatorImplementation", "missing")} is not " +
          UnavailableImplementation
      ),
      Option.when(
        !parameters.get("er.adjudicatorImplementationCoverage").contains(ModuleCoverage)
      )(
        s"ER run $runId: the adjudicator implementation is not covered by the module code digest"
      )
    ).flatten

/** The validated, mapped result of one adjudication. `code` is the reason code. */
final case class AdjudicationResult(
    outcome: MatchOutcome,
    code: String,
    llmDecision: Option[String],
    llmConfidence: Option[Double],
    detail: String,
    /** Whether the adjudicator returned output (path LLM_ADJUDICATED) or not (PROBABILISTIC). */
    answered: Boolean
)

/** One adjudication record (the llm-adjudication dataset line): a cache entry (`cached`, a VALID
  * output) or an uncached failure record (invalid output; never replayed). `provenance`: the ER run
  * that obtained it (step `entity-resolution.adjudicate`, its input runs and run ID).
  */
final case class LlmCacheEntry(
    schemaVersion: String,
    cacheKey: String,
    pairId: String,
    inputDigest: String,
    promptVersion: String,
    modelVersion: String,
    policyVersion: String,
    rawOutput: String,
    validation: String,
    outcome: MatchOutcome,
    llmDecision: Option[String] = None,
    llmConfidence: Option[Double] = None,
    detail: String,
    cached: Boolean = true,
    provenance: Option[Provenance] = None
)

object LlmCacheEntry:
  val Schema = "er-llm-adjudication-v2"
  given ScholarJson.ReadWriter[LlmCacheEntry] = ScholarJson.macroRW

  /** Validation codes of a VALID output: the only results that are cached and replayed. */
  val ValidCodes: Set[String] =
    Set("LLM_ACCEPT", "LLM_ACCEPT_LOW_CONFIDENCE", "LLM_REJECT", "LLM_ABSTAINED")

/** Deterministic adjudication cache, keyed by input digest, prompt version, model version and
  * policy version (SPEC.md section 11). Only VALID outputs are cached: invalid outputs,
  * unavailability and timeouts are never cached, so a later call is made again. Invalid outputs are
  * kept as uncached failure records for audit only ([[failures]]). A hit is re-validated before use
  * ([[Adjudication.run]]).
  */
final class LlmCache(initial: Iterable[LlmCacheEntry] = Nil):
  private val entries = mutable.LinkedHashMap.from(
    initial
      .filter(e => e.cached && LlmCacheEntry.ValidCodes(e.validation))
      .map(e => e.cacheKey -> e)
  )
  private val failed = mutable.ArrayBuffer.empty[LlmCacheEntry]
  def get(key: String): Option[LlmCacheEntry] = entries.get(key)

  /** Caches a VALID entry; an entry with a failure code is recorded as an uncached failure. */
  def put(e: LlmCacheEntry): Unit =
    if LlmCacheEntry.ValidCodes(e.validation) then entries.update(e.cacheKey, e.copy(cached = true))
    else failed += e.copy(cached = false)

  /** Drops a cache entry that failed re-validation. */
  def evict(key: String): Unit = entries.remove(key)

  def all: Vector[LlmCacheEntry] =
    entries.values.toVector.sortBy(_.cacheKey)(using CodePointOrder.ordering)

  /** Uncached failure records (invalid outputs), in the order they were obtained. */
  def failures: Vector[LlmCacheEntry] = failed.toVector

  /** Every record of the llm-adjudication dataset: cache entries, then failure records. */
  def records: Vector[LlmCacheEntry] = all ++ failures

/** LLM adjudication (SPEC.md section 11): strict JSON validation and fail-closed mapping. */
object Adjudication:
  val PromptText: String =
    "You compare two scholarly records and decide whether they describe the same " +
      "entity (a researcher or a work). Use ONLY the JSON input. Answer with exactly one JSON " +
      "object and nothing else: {\"schemaVersion\":\"er-adjudicate-output-v1\",\"pairId\":" +
      "<the input pairId>,\"decision\":\"accept\"|\"reject\"|\"abstain\",\"confidence\":<0..1>," +
      "\"citedFields\":[<input field paths you relied on>],\"reasonCodes\":[<codes>]," +
      "\"identifiers\":[<identifiers from the input you relied on>]}. Never introduce an " +
      "identifier that is not in the input. Abstain when the evidence is insufficient."

  val OutputKeys: Set[String] =
    Set(
      "schemaVersion",
      "pairId",
      "decision",
      "confidence",
      "citedFields",
      "reasonCodes",
      "identifiers"
    )

  val Decisions: Set[String] = Set("accept", "reject", "abstain")

  val ReasonCodes: Set[String] = Set(
    "NAME_VARIANT",
    "NAME_MISMATCH",
    "SAME_COAUTHORS",
    "DIFFERENT_COAUTHORS",
    "SAME_WORK_SAME_POSITION",
    "DIFFERENT_POSITION",
    "TITLE_VARIANT",
    "TITLE_MISMATCH",
    "YEAR_MISMATCH",
    "VENUE_MATCH",
    "AFFILIATION_MATCH",
    "INSUFFICIENT_EVIDENCE"
  )

  /** p0r8 (ER-9): the reason codes a production adapter failure may record (all UNRESOLVED, never
    * cached, never sent again within the call).
    */
  val AdapterFailureCodes: Set[String] = Set(
    "LLM_TRANSPORT_ERROR",
    "LLM_THROTTLED",
    "LLM_HTTP_CLIENT_ERROR",
    "LLM_HTTP_SERVER_ERROR",
    "LLM_HTTP_UNEXPECTED_STATUS",
    "LLM_MALFORMED_ENVELOPE",
    "LLM_REFUSED",
    // p0r10 (ER-9c)
    "LLM_RESPONSE_TOO_LARGE",
    "LLM_INTERRUPTED",
    // p0r11 (ER-9d)
    "LLM_CAPACITY_EXHAUSTED"
  )

  /** A duplicate object key anywhere in `raw` (a parsed ujson.Obj would keep one silently), or
    * `not JSON`; None when `raw` is JSON without duplicate keys (ER-9: shared by the adapter's
    * envelope and configuration readers).
    */
  private[resolve] def jsonDuplicateFinding(raw: String): Option[String] =
    try
      ujson.Readable.fromString(raw).transform(DupScan)
      None
    catch
      case d: Duplicate => Some(s"duplicate key '${d.path}'")
      case NonFatal(e)  => Some(s"not JSON (${e.getClass.getSimpleName})")

  /** The MatchDecision `modelOrPromptVersion` of an LLM decision. */
  def modelOrPromptVersion(modelVersion: String): String = s"${ErVersions.Prompt}:$modelVersion"

  /** The longest model version whose `modelOrPromptVersion` is a core label (64 characters). */
  val MaxModelVersionLength: Int = 64 - ErVersions.Prompt.length - 1

  def inputJson(input: AdjudicationInput): String = ScholarJson.write(input)

  def inputDigest(input: AdjudicationInput): String =
    Hashing.digest("er-llm-input", inputJson(input))

  def cacheKey(
      inputDigest: String,
      promptVersion: String,
      modelVersion: String,
      policyVersion: String
  ): String =
    Hashing.digest("er-llm-cache", inputDigest, promptVersion, modelVersion, policyVersion)

  private final class Duplicate(val path: String) extends RuntimeException(path, null, false, false)

  private def nonString(): Nothing = throw IllegalStateException("object keys must be strings")

  private object KeyVisitor extends ujson.JsVisitor[Any, String]:
    def visitArray(length: Int, index: Int): ArrVisitor[Any, String] = nonString()
    def visitJsonableObject(length: Int, index: Int): ObjVisitor[Any, String] = nonString()
    def visitNull(index: Int): String = nonString()
    def visitFalse(index: Int): String = nonString()
    def visitTrue(index: Int): String = nonString()
    def visitFloat64StringParts(s: CharSequence, decIndex: Int, expIndex: Int, index: Int): String =
      nonString()
    def visitString(s: CharSequence, index: Int): String = s.toString

  /** Rejects duplicate keys (a parsed ujson.Obj would silently keep one of them). */
  private object DupScan extends ujson.JsVisitor[Any, Unit]:
    def visitArray(length: Int, index: Int): ArrVisitor[Any, Unit] = new ArrVisitor[Any, Unit]:
      def subVisitor: Visitor[?, ?] = DupScan
      def visitValue(v: Any, index: Int): Unit = ()
      def visitEnd(index: Int): Unit = ()
    def visitJsonableObject(length: Int, index: Int): ObjVisitor[Any, Unit] =
      new ObjVisitor[Any, Unit]:
        private val seen = mutable.HashSet.empty[String]
        def visitKey(index: Int): Visitor[?, ?] = KeyVisitor
        def visitKeyValue(v: Any): Unit =
          if !seen.add(v.toString) then throw Duplicate(v.toString)
        def subVisitor: Visitor[?, ?] = DupScan
        def visitValue(v: Any, index: Int): Unit = ()
        def visitEnd(index: Int): Unit = ()
    def visitNull(index: Int): Unit = ()
    def visitFalse(index: Int): Unit = ()
    def visitTrue(index: Int): Unit = ()
    def visitFloat64StringParts(s: CharSequence, decIndex: Int, expIndex: Int, index: Int): Unit =
      ()
    def visitString(s: CharSequence, index: Int): Unit = ()

  /** Whether a cited field path exists in the input and is non-empty there. `features.<key>` names
    * one feature key (keys contain dots); other paths are dotted object paths.
    */
  def citedFieldPresent(input: AdjudicationInput, path: String): Boolean =
    if path.startsWith("features.") then input.features.contains(path.stripPrefix("features."))
    else
      val js = ScholarJson.writeJs(input)
      path.split('.').toVector.foldLeft[Option[ujson.Value]](Some(js)) { (cur, seg) =>
        cur.flatMap {
          case o: ujson.Obj => o.value.get(seg)
          case _            => None
        }
      } match
        case Some(ujson.Str(s))  => s.nonEmpty
        case Some(ujson.Arr(xs)) => xs.nonEmpty
        case Some(ujson.Num(_))  => true
        case Some(_: ujson.Obj)  => true
        case Some(ujson.Bool(_)) => true
        case _                   => false

  private def invalid(code: String, detail: String) =
    AdjudicationResult(MatchOutcome.UNRESOLVED, code, None, None, detail, answered = true)

  /** Validates raw output against er-adjudicate-output-v1 and maps it to an outcome. Any failure is
    * UNRESOLVED; nothing but a fully valid `accept` with confidence >= the minimum and no
    * authoritative conflict in the input can become ACCEPTED.
    */
  def validate(input: AdjudicationInput, raw: String): AdjudicationResult =
    val parsed =
      try
        ujson.Readable.fromString(raw).transform(DupScan)
        Right(ujson.read(raw))
      catch
        case d: Duplicate => Left(s"duplicate key '${d.path}'")
        case NonFatal(e)  => Left(s"not JSON (${e.getClass.getSimpleName})")
    parsed match
      case Left(err)           => invalid("LLM_INVALID_OUTPUT", err)
      case Right(o: ujson.Obj) =>
        val keys = o.value.keySet.toSet
        def str(k: String): Option[String] = o.value.get(k).collect { case ujson.Str(s) => s }
        def strs(k: String): Option[Vector[String]] = o.value.get(k).collect {
          case ujson.Arr(xs) if xs.forall(_.isInstanceOf[ujson.Str]) => xs.map(_.str).toVector
        }
        val confidence = o.value.get("confidence").collect {
          case ujson.Num(d) if !d.isNaN && !d.isInfinite => d
        }
        if keys != OutputKeys then
          val extra = keys.diff(OutputKeys).toVector.sorted
          val missing = OutputKeys.diff(keys).toVector.sorted
          invalid(
            "LLM_INVALID_OUTPUT",
            s"keys: extra [${extra.mkString(",")}] missing [${missing.mkString(",")}]"
          )
        else if !str("schemaVersion").contains(ErVersions.AdjudicateOutput) then
          invalid("LLM_INVALID_OUTPUT", "schemaVersion")
        else if !str("pairId").contains(input.pairId) then
          invalid("LLM_INVALID_OUTPUT", "pairId is not the input's")
        else if !str("decision").exists(Decisions.contains) then
          invalid("LLM_INVALID_OUTPUT", "decision not in accept|reject|abstain")
        else if !confidence.exists(c => c >= 0.0 && c <= 1.0) then
          invalid("LLM_INVALID_OUTPUT", "confidence is not a number in [0, 1]")
        else
          (strs("citedFields"), strs("reasonCodes"), strs("identifiers")) match
            case (Some(cited), Some(codes), Some(ids)) =>
              val badCited = cited.filterNot(citedFieldPresent(input, _))
              val badCodes = codes.filterNot(ReasonCodes.contains)
              val invented = ids.filterNot(input.identifiers.contains)
              val decision = str("decision").get
              val c = confidence.get
              if invented.nonEmpty then
                invalid("LLM_INVENTED_IDENTIFIER", s"not in the input: ${invented.mkString(" ")}")
              else if badCited.nonEmpty then
                invalid("LLM_INVALID_OUTPUT", s"cited fields absent: ${badCited.mkString(" ")}")
              else if badCodes.nonEmpty then
                invalid("LLM_INVALID_OUTPUT", s"reason codes unknown: ${badCodes.mkString(" ")}")
              else if decision == "accept" && input.authoritativeConflicts.nonEmpty then
                invalid(
                  "LLM_CONFLICTING_EVIDENCE",
                  "accept contradicts an authoritative-ID conflict: " +
                    input.authoritativeConflicts.mkString(" ")
                )
              else
                decision match
                  case "accept" if c >= PolicyConstants.LlmAcceptMinConfidence =>
                    AdjudicationResult(
                      MatchOutcome.ACCEPTED,
                      "LLM_ACCEPT",
                      Some(decision),
                      Some(c),
                      "valid",
                      answered = true
                    )
                  case "accept" =>
                    AdjudicationResult(
                      MatchOutcome.UNRESOLVED,
                      "LLM_ACCEPT_LOW_CONFIDENCE",
                      Some(decision),
                      Some(c),
                      "valid",
                      answered = true
                    )
                  case "reject" =>
                    AdjudicationResult(
                      MatchOutcome.REJECTED,
                      "LLM_REJECT",
                      Some(decision),
                      Some(c),
                      "valid",
                      answered = true
                    )
                  case _ =>
                    AdjudicationResult(
                      MatchOutcome.UNRESOLVED,
                      "LLM_ABSTAINED",
                      Some(decision),
                      Some(c),
                      "valid",
                      answered = true
                    )
            case _ =>
              invalid(
                "LLM_INVALID_OUTPUT",
                "citedFields, reasonCodes and identifiers must be string arrays"
              )
      case Right(_) => invalid("LLM_INVALID_OUTPUT", "not a JSON object")

  /** Adjudicates one eligible pair through the cache. A pair with an authoritative conflict is
    * never sent (it is CONFLICT before this point); this is checked again here.
    */
  def run(
      adjudicator: Adjudicator,
      cache: LlmCache,
      input: AdjudicationInput,
      provenance: Option[Provenance] = None
  ): AdjudicationResult =
    if input.authoritativeConflicts.nonEmpty then
      AdjudicationResult(
        MatchOutcome.UNRESOLVED,
        "LLM_CONFLICTING_EVIDENCE",
        None,
        None,
        "not sent: authoritative-ID conflict",
        answered = false
      )
    else if !Provenance.isLabel(adjudicator.modelVersion) ||
      !Provenance.isLabel(Adjudication.modelOrPromptVersion(adjudicator.modelVersion))
    then
      AdjudicationResult(
        MatchOutcome.UNRESOLVED,
        "LLM_UNAVAILABLE",
        None,
        None,
        s"adjudicator model version is not a label of at most $MaxModelVersionLength characters " +
          "(MatchDecision.modelOrPromptVersion must stay a core label)",
        answered = false
      )
    else
      val digest = inputDigest(input)
      val key = cacheKey(digest, input.promptVersion, adjudicator.modelVersion, input.policyVersion)
      // a hit is re-validated: its key fields must be this call's and its raw output must still
      // validate to the stored result; otherwise it is evicted and the adjudicator is called again
      val hit = cache.get(key).filter { e =>
        val again = validate(input, e.rawOutput)
        e.cacheKey == key && e.inputDigest == digest && e.pairId == input.pairId &&
        e.promptVersion == input.promptVersion && e.modelVersion == adjudicator.modelVersion &&
        e.policyVersion == input.policyVersion && LlmCacheEntry.ValidCodes(again.code) &&
        again.code == e.validation && again.outcome == e.outcome &&
        again.llmDecision == e.llmDecision && again.llmConfidence == e.llmConfidence
      }
      if hit.isEmpty then cache.evict(key)
      hit match
        case Some(e) =>
          AdjudicationResult(
            e.outcome,
            e.validation,
            e.llmDecision,
            e.llmConfidence,
            s"cache hit (re-validated): ${e.detail}",
            answered = true
          )
        case None =>
          val reply =
            try adjudicator.adjudicate(PromptText, input)
            catch case NonFatal(e) => AdjudicatorReply.Unavailable(e.getClass.getSimpleName)
          reply match
            case AdjudicatorReply.Unavailable(reason) =>
              AdjudicationResult(
                MatchOutcome.UNRESOLVED,
                "LLM_UNAVAILABLE",
                None,
                None,
                reason,
                answered = false
              )
            case AdjudicatorReply.Timeout =>
              AdjudicationResult(
                MatchOutcome.UNRESOLVED,
                "LLM_TIMEOUT",
                None,
                None,
                "timeout",
                answered = false
              )
            case AdjudicatorReply.Failed(code, detail) =>
              AdjudicationResult(
                MatchOutcome.UNRESOLVED,
                if AdapterFailureCodes(code) then code else "LLM_UNAVAILABLE",
                None,
                None,
                detail,
                answered = false
              )
            case AdjudicatorReply.Output(text) =>
              val r = validate(input, text)
              cache.put(
                LlmCacheEntry(
                  LlmCacheEntry.Schema,
                  key,
                  input.pairId,
                  digest,
                  input.promptVersion,
                  adjudicator.modelVersion,
                  input.policyVersion,
                  text,
                  r.code,
                  r.outcome,
                  r.llmDecision,
                  r.llmConfidence,
                  r.detail,
                  cached = LlmCacheEntry.ValidCodes(r.code),
                  provenance = provenance
                )
              )
              r
