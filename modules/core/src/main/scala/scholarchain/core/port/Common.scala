package scholarchain.core.port

import java.time.Duration

import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.ScholarJson
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{FindingCode, ValidationFinding}

// Phase 7 ports. `rag` and `services` reach storage ONLY through the traits of this package, and
// `storage` implements them, so neither module depends on the other (CLAUDE.md module boundaries).

/** The one error family of every store / infrastructure port (storage adapters map provider errors
  * onto it). Absence is never an error: lookups return `Option`. Details are bounded diagnostic
  * text written by the adapter; they never hold provider response bodies, credentials or request
  * payloads.
  */
enum PortError:
  case NotFound(what: String)
  case ConditionFailed(detail: String)
  case Throttled(detail: String, retryAfterMs: Option[Long])
  case Unavailable(dependency: String, detail: String)
  case Timeout(dependency: String)
  case AccessDenied(dependency: String)
  case Rejected(code: String, detail: String)
  case Malformed(detail: String)

  /** Whether a bounded retry may succeed (throttling, unavailability, timeout). */
  def retryable: Boolean = this match
    case _: PortError.Throttled | _: PortError.Unavailable | _: PortError.Timeout => true
    case _                                                                        => false

  /** Stable error kind for logs and HTTP mapping (named `errorCode` because the `Rejected` case has
    * its own `code` field).
    */
  def errorCode: String = this match
    case _: PortError.NotFound        => "NOT_FOUND"
    case _: PortError.ConditionFailed => "CONDITION_FAILED"
    case _: PortError.Throttled       => "THROTTLED"
    case _: PortError.Unavailable     => "UNAVAILABLE"
    case _: PortError.Timeout         => "TIMEOUT"
    case _: PortError.AccessDenied    => "ACCESS_DENIED"
    case _: PortError.Rejected        => "REJECTED"
    case _: PortError.Malformed       => "MALFORMED"

object PortError:
  /** A `Rejected` error carrying validation findings (adapters that validate their input).
    *
    * A finding's field and detail can ECHO CALLER INPUT (for example the stable-ID grammar quotes
    * the rejected value), and a port error is logged and returned over HTTP. Every field and detail
    * is therefore passed through `PortChecks.shownText` here: bounded per finding, and every
    * character that is not printable ASCII (control characters, line breaks, non-ASCII) replaced by
    * `?`, so no input can forge a log line or smuggle markup through an error. The findings
    * themselves (and the frozen messages that produce them) are unchanged.
    */
  def rejected(findings: Vector[ValidationFinding]): PortError =
    PortError.Rejected(
      FindingCode.INVARIANT_VIOLATED.toString,
      findings
        .map(f =>
          s"${PortChecks.shownText(f.field, MaxFieldLength)}: " +
            PortChecks.shownText(f.detail, MaxDetailLength)
        )
        .mkString("; ")
        .take(MaxRejectedLength)
    )

  /** Bounds of [[rejected]] (owner-chosen): per finding field and detail, and the whole text. */
  val MaxFieldLength = 64
  val MaxDetailLength = 160
  val MaxRejectedLength = 512

  /** `Rejected("LIMIT_OUT_OF_RANGE", ...)` unless `1 <= limit <= max`. */
  def requireLimit(limit: Int, max: Int): Either[PortError, Int] =
    if limit >= 1 && limit <= max then Right(limit)
    else Left(PortError.Rejected("LIMIT_OUT_OF_RANGE", s"limit $limit must be within 1..$max"))

/** The outcome of an idempotent, content-addressed write. */
enum WriteOutcome:
  case Created
  case AlreadyPresentSameContent

  /** The key exists with different content; nothing was overwritten. */
  case ConflictDifferentContent(existingHash: String)

/** The decision of one versioned replace (`RunLedger.finish`, `QuerySessionStore.update`), shared
  * by every adapter and fake so that all of them answer a RETRY the same way.
  */
enum VersionedWrite[+A]:
  /** The stored value has the expected version and the transition rule holds: write `next` under
    * the condition "stored version = expected version".
    */
  case Apply

  /** The stored value ALREADY EQUALS the request: an earlier attempt of this same write was applied
    * and its acknowledgement was lost. Nothing is written; the caller receives `stored` as a
    * success.
    */
  case AlreadyApplied(stored: A)

  /** The write is refused with this error; nothing is written. */
  case Refuse(error: PortError)

object VersionedWrite:
  /** The decision for replacing `stored` by `next`, in this order:
    *   1. nothing stored: `Refuse(NotFound(what))`;
    *   2. `stored == next`: [[AlreadyApplied]] (idempotent retry; checked BEFORE the version, since
    *      after a lost acknowledgement the stored version is already the new one);
    *   3. stored version != `expectedVersion`: `Refuse(ConditionFailed)` (a concurrent writer);
    *   4. `check(stored, next)` has findings: `Refuse(Rejected)`;
    *   5. otherwise [[Apply]].
    *
    * An adapter that loses the conditional write itself (the store reports a failed condition)
    * re-reads and calls this again with the newly stored value.
    *
    * TWO EDGES of rule 2, both intended and both to be known by callers:
    *   - IDENTICAL CONCURRENT WRITERS. When two writers submit the SAME `next` (equal in every
    *     field), one write is applied and the other is answered [[AlreadyApplied]]: BOTH succeed
    *     and neither learns that the other existed. That is correct for an idempotent write (the
    *     stored state is exactly what each asked for), but it means success is NOT proof of having
    *     been the only writer. A caller that needs exclusivity must make its request
    *     distinguishable (for example a different `attempt`), which turns the second writer into a
    *     `ConditionFailed`.
    *   - NO VERSION BUMP. A request equal to the stored value is answered [[AlreadyApplied]]
    *     whatever `expectedVersion` says, including when `expectedVersion` already equals the
    *     stored version: nothing is written and the stored version stays as it is. "Success" here
    *     means "the stored value is your request", not "a new version was created"; the returned
    *     stored value carries the actual version.
    */
  def decide[A](
      stored: Option[A],
      next: A,
      expectedVersion: Long,
      versionOf: A => Long,
      check: (A, A) => Vector[ValidationFinding],
      what: String
  ): VersionedWrite[A] =
    stored match
      case None                 => VersionedWrite.Refuse(PortError.NotFound(what))
      case Some(s) if s == next => VersionedWrite.AlreadyApplied(s)
      case Some(s) if versionOf(s) != expectedVersion =>
        VersionedWrite.Refuse(
          PortError.ConditionFailed(s"$what: stored version is not the expected version")
        )
      case Some(s) =>
        val findings = check(s, next)
        if findings.isEmpty then VersionedWrite.Apply
        else VersionedWrite.Refuse(PortError.rejected(findings))

/** A bounded retrieval result with its provenance: the query template that produced it (never
  * caller-supplied query text), `producingRunId`, whether the bound truncated it, and the observed
  * latency.
  *
  * `producingRunId` names the DATA the items were read from, per port:
  *   - graph reads (`GraphStore`): the served graph's CONTENT identifier, `GraphRunInfo.graphRunId`
  *     (deterministic from the source export run and the load-exchange manifest SHA-256; it is
  *     neither a load run nor the export run);
  *   - metric cache reads (`ResearcherMetricCache`): the source export run the rows belong to;
  *   - vector reads (`VectorStore`): the run the adapter documents for its index.
  */
final case class Retrieved[A](
    items: Vector[A],
    templateId: String,
    producingRunId: RunId,
    truncated: Boolean,
    latencyMs: Long
):
  def map[B](f: A => B): Retrieved[B] = copy(items = items.map(f))

object Retrieved:
  /** Template IDs are labels such as `graph.coauthor-edges.v1`. */
  def validTemplateId(s: String): Boolean = s.matches("[a-z][a-z0-9-]*(\\.[a-z0-9-]+)*")

  /** Keeps at most `limit` items and records whether any were dropped. */
  def bounded[A](
      all: Vector[A],
      limit: Int,
      templateId: String,
      producingRunId: RunId,
      latencyMs: Long
  ): Retrieved[A] =
    Retrieved(all.take(limit), templateId, producingRunId, all.size > limit, latencyMs)

enum ProbeStatus:
  case UP, DOWN

object ProbeStatus:
  given ScholarJson.ReadWriter[ProbeStatus] =
    ScholarJson.enumReadWriter("ProbeStatus", ProbeStatus.values)

/** A health probe of one dependency (one cheap read-only call). Never throws. */
trait DependencyProbe:
  def name: String
  def probe(timeout: Duration): ProbeStatus

private[core] object PortChecks:
  def bad(field: String, detail: String): ValidationFinding =
    ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)

  /** An UNTRUSTED string made safe to echo in a finding or error: at most `max` characters, and
    * every character outside `[A-Za-z0-9._:-]` replaced by `?` (no control characters, quotes,
    * whitespace or markup can reach a log line through a manifest- or reply-sourced value).
    */
  def shown(s: String, max: Int = 64): String =
    val safe = s
      .take(max)
      .map(c =>
        if (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
          c == '.' || c == '_' || c == ':' || c == '-'
        then c
        else '?'
      )
    if s.length > max then safe + "..." else safe

  /** An UNTRUSTED or input-echoing TEXT made safe to put in an error: at most `max` characters,
    * printable ASCII (space to `~`) kept except `<` and `>`, everything else (control characters,
    * CR, LF, tab, non-ASCII) replaced by `?`. Unlike [[shown]] it keeps spaces and punctuation, so
    * a fixed English message stays readable.
    */
  def shownText(s: String, max: Int): String =
    val safe = s.take(max).map(c => if c >= ' ' && c <= '~' && c != '<' && c != '>' then c else '?')
    if s.length > max then safe + "..." else safe

  def label(field: String, s: String): Vector[ValidationFinding] =
    if Provenance.isLabel(s) then Vector.empty else Vector(bad(field, "is not a label"))

  /** 1..max characters, no control character. */
  def text(field: String, s: String, max: Int): Vector[ValidationFinding] =
    if s.isBlank || s.length > max || s.exists(_.isControl) then
      Vector(bad(field, s"must be 1..$max characters without control characters"))
    else Vector.empty

  def sha256Prefixed(field: String, s: String): Vector[ValidationFinding] =
    if s.startsWith("sha256:") && Hashing.isHex64(s.drop(7)) then Vector.empty
    else Vector(bad(field, "is not sha256:<64 lowercase hex>"))

  def hex64(field: String, s: String): Vector[ValidationFinding] =
    if Hashing.isHex64(s) then Vector.empty else Vector(bad(field, "is not 64 lowercase hex"))

  def nonNegative(field: String, n: Long): Vector[ValidationFinding] =
    if n < 0 then Vector(bad(field, s"$n is negative")) else Vector.empty

  def distinct[A](field: String, xs: Vector[A]): Vector[ValidationFinding] =
    if xs.distinct.size == xs.size then Vector.empty else Vector(bad(field, "duplicate values"))
