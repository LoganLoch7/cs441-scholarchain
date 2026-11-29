package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.id.Hashing
import scholarchain.core.port.PortError
import scholarchain.core.validation.ValidationFinding

// Phase 7, step S2: the LOADER. Shared small types of the package.
//
// WHAT A LOAD IS IN PHASE 7. Every target of a load is an injected port. The compositions that
// have ever RUN are in-memory fakes, a local directory mirror and (in tests) the live adapters over
// in-process emulators. A LIVE load path exists (`LoadOptions.live`, see `Loader`; composed by
// `RunLoad --live` behind its gates), and it has never been run against AWS. An artifact says
// `dryRun = false` only when a caller composed a live part; a dry-run artifact never says that a
// service was loaded.

/** Why a load stopped. */
enum FailureKind:
  /** The exchange artifact is not what its manifests say (CLI exit 4). Nothing was written. */
  case VERIFICATION

  /** A caller-chosen bound was exceeded (CLI exit 3). Nothing was truncated. */
  case BOUNDS

  /** The request is refused before any work (CLI exit 3). */
  case REFUSED

  /** A load step failed; the ledger entry of the step is FAILED (CLI exit 1). */
  case STEP

/** A failure of a load. `detail` is bounded printable text built from codes, counts and sanitised
  * identifiers; it never holds row payloads, provider replies or credentials.
  */
final case class LoadFailure(kind: FailureKind, code: String, detail: String):
  def shown: String = s"${kind.toString}/$code: $detail"

object LoadFailure:
  def verification(code: String, detail: String): LoadFailure =
    LoadFailure(FailureKind.VERIFICATION, code, LoadText.bounded(detail, 480))
  def bounds(detail: String): LoadFailure =
    LoadFailure(FailureKind.BOUNDS, "BOUNDS_EXCEEDED", LoadText.bounded(detail, 480))
  def refused(code: String, detail: String): LoadFailure =
    LoadFailure(FailureKind.REFUSED, code, LoadText.bounded(detail, 480))
  def step(code: String, detail: String): LoadFailure =
    LoadFailure(FailureKind.STEP, code, LoadText.bounded(detail, 480))

  /** A port error as a step failure: the error kind and the adapter's bounded detail. */
  def ofPort(what: String, e: PortError): LoadFailure =
    step(e.errorCode, s"$what: ${LoadText.portDetail(e)}")

/** Text helpers: everything a load echoes into a ledger entry, a report or a log goes through
  * these.
  */
object LoadText:
  /** Printable and at most `max` characters (control characters become `?`). */
  def bounded(s: String, max: Int): String =
    val clean = s.map(c => if c.isControl then '?' else c)
    if clean.length > max then clean.take(max - 3) + "..." else clean

  /** An UNTRUSTED value (from a file) made safe to echo: `[A-Za-z0-9._:/#|-]`, at most `max`. */
  def shown(s: String, max: Int = 96): String =
    val safe = s
      .take(max)
      .map(c =>
        if (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
          "._:/#|-".indexOf(c.toInt) >= 0
        then c
        else '?'
      )
    if s.length > max then safe + "..." else safe

  /** Codes and fields of findings (never the offending values beyond the core's own bounded
    * detail).
    */
  def findings(fs: Vector[ValidationFinding], max: Int = 4): String =
    val head = fs
      .take(max)
      .map(f => s"${f.code} ${shown(f.field, 64)} (${bounded(f.detail, 96)})")
      .mkString("; ")
    if fs.size > max then s"$head; and ${fs.size - max} more" else head

  def portDetail(e: PortError): String = e match
    case PortError.NotFound(w)         => bounded(w, 200)
    case PortError.ConditionFailed(d)  => bounded(d, 200)
    case PortError.Throttled(d, _)     => bounded(d, 200)
    case PortError.Unavailable(dep, d) => bounded(s"$dep $d", 200)
    case PortError.Timeout(dep)        => bounded(dep, 200)
    case PortError.AccessDenied(dep)   => bounded(dep, 200)
    case PortError.Rejected(code, d)   => bounded(s"$code $d", 200)
    case PortError.Malformed(d)        => bounded(d, 200)

  /** `sha256:<hex>` of the NUL-joined parts (content hashes of ledger entries). */
  def contentHash(domain: String, parts: String*): String =
    "sha256:" + Hashing.digest(domain, parts*)

  def sha256Of(text: String): String = Hashing.sha256Hex(text.getBytes(UTF_8))

/** Caller-chosen bounds of one load. EVERY bound refuses (fail closed); none truncates: a table cut
  * to its first N rows would no longer have the verified digest, and its edges would point at
  * vertices that were cut away.
  *
  *   - `maxFiles`, `maxFileBytes` (stored bytes of one data file), `maxDecompressedFileBytes`,
  *     `maxLineBytes`: bounds of reading (`LoadExchangeFiles.Limits`);
  *   - `maxRowsPerTable`, `maxTotalRows`, `maxTotalBytes` (sum of stored file sizes): bounds of the
  *     exchange as its manifest declares it, checked BEFORE a data file is opened;
  *   - `maxDurationMs`: wall bound of the whole load, measured on the injected ticker and checked
  *     between files and steps.
  */
final case class LoadBounds(
    maxFiles: Int,
    maxFileBytes: Long,
    maxDecompressedFileBytes: Long,
    maxLineBytes: Int,
    maxRowsPerTable: Long,
    maxTotalRows: Long,
    maxTotalBytes: Long,
    maxDurationMs: Long
)

object LoadBounds:
  private val MiB = 1024L * 1024L

  /** Sized for a bounded LOCAL load of a sample export (a design choice, not a service limit). */
  val Default: LoadBounds = LoadBounds(
    maxFiles = 512,
    maxFileBytes = 256 * MiB,
    maxDecompressedFileBytes = 512 * MiB,
    maxLineBytes = 1024 * 1024,
    maxRowsPerTable = 1000000L,
    maxTotalRows = 5000000L,
    maxTotalBytes = 2048 * MiB,
    maxDurationMs = 30L * 60L * 1000L
  )

  def check(b: LoadBounds): Either[LoadFailure, LoadBounds] =
    if b.maxFiles < 1 || b.maxFileBytes < 1 || b.maxDecompressedFileBytes < 1 ||
      b.maxLineBytes < 1 || b.maxRowsPerTable < 1 || b.maxTotalRows < 1 || b.maxTotalBytes < 1 ||
      b.maxDurationMs < 1
    then Left(LoadFailure.refused("INVALID_BOUNDS", "every load bound must be positive"))
    else if b.maxFileBytes > Int.MaxValue - 16 then
      Left(
        LoadFailure.refused("INVALID_BOUNDS", "maxFileBytes must fit one in-memory byte array")
      )
    else Right(b)
