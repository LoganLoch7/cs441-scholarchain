package scholarchain.entityresolution.io

import scholarchain.core.id.RunId

// HA18: a BOUNDED, invocation-scoped pool of repeated low-cardinality metadata strings (run IDs,
// step names, version labels, snapshots, policy versions) and run-ID lists, so that the records
// decoded in one load share one instance of each identical value instead of one copy per record.
//   - Exact equality only: a value is looked up by String.equals (the identical UTF-16 code-unit
//     sequence). Nothing is trimmed, normalized or case-folded; values that are equal only after
//     Unicode normalization stay separate. The returned instance always equals its argument.
//   - Never String.intern and never static: every ReviewInputs.load creates its own pool, which
//     becomes unreachable when the load returns (only the shared strings stay, referenced by the
//     records that use them).
//   - Bounded (MetadataPool.Limits): once a bound is reached, new values are returned unchanged
//     and are NOT added; values already pooled are still shared.
//   - Not thread-safe; a load reads its datasets sequentially.
// Only the fields chosen by InputSharing are passed here. High-cardinality names, identifiers and
// source text are never pooled.
final class MetadataPool(val limits: MetadataPool.Limits):
  private val strings = new java.util.HashMap[String, String]()
  private val runIdLists = new java.util.HashMap[Vector[RunId], Vector[RunId]]()
  private var chars = 0L

  // pooled entries (strings plus run-ID lists)
  def entries: Int = strings.size + runIdLists.size

  // characters retained by the pooled strings
  def retainedChars: Long = chars

  // every pooled string (tests and audit only)
  def pooledStrings: Vector[String] =
    val b = Vector.newBuilder[String]
    strings.keySet.forEach(s => b += s)
    b.result()

  private def admits(length: Int): Boolean =
    entries < limits.maxPooledEntries && length <= limits.maxStringLength &&
      chars + length <= limits.maxRetainedChars

  // the pooled instance equal to `s`, or `s` itself (added when every bound allows it)
  def share(s: String): String =
    if s == null then s
    else
      val hit = strings.get(s)
      if hit != null then hit
      else
        if admits(s.length) then
          strings.put(s, s)
          chars += s.length
        s

  // the run ID with its text shared; a run ID is its text, so the pooled text is re-typed with
  // the core parser, which returns its argument unchanged
  def shareRunId(r: RunId): RunId =
    val s = r.value
    val t = share(s)
    if t eq s then r else RunId.parse(t).getOrElse(r)

  // the run-ID list with every element shared and, within the bounds (at most maxRunIdListLength
  // elements; one entry), one instance per equal list. A list is pooled only when EVERY element
  // is itself a pooled string, so a pooled list retains no character beyond maxRetainedChars;
  // otherwise the list (elements shared where pooled) is returned without being pooled.
  def shareRunIds(v: Vector[RunId]): Vector[RunId] =
    if v.isEmpty then v
    else
      val hit = runIdLists.get(v)
      if hit != null then hit
      else
        var changed = false
        val elems = v.map { r =>
          val t = shareRunId(r)
          if !(t.value eq r.value) then changed = true
          t
        }
        val result = if changed then elems else v
        val allPooled = result.forall(r => strings.get(r.value) eq r.value)
        val fits = v.size <= limits.maxRunIdListLength && entries < limits.maxPooledEntries
        if allPooled && fits then runIdLists.put(result, result)
        result

object MetadataPool:
  // The bounds of one pool. maxPooledEntries counts pooled strings and run-ID lists together;
  // maxStringLength is the longest string that may be pooled; maxRetainedChars bounds the
  // characters retained by all pooled strings; maxRunIdListLength is the longest run-ID list that
  // may be pooled.
  final case class Limits(
      maxPooledEntries: Int,
      maxStringLength: Int,
      maxRetainedChars: Long,
      maxRunIdListLength: Int
  )

  // Default bounds. The pooled fields are low-cardinality: a load has two input runs (plus their
  // parents), about ten step names and version labels, one or two snapshots and policy versions,
  // so a few dozen distinct values are expected; 4096 entries leave two orders of magnitude of
  // headroom. 128 characters exceed every expected value (core labels are at most 64 characters,
  // run IDs 40). What the pool can retain is exactly: at most maxPooledEntries entries in total
  // (pooled strings plus pooled run-ID lists); pooled strings of at most maxRetainedChars =
  // 131,072 characters in total (at most 256 KiB of string payload), each at most 128
  // characters; and pooled run-ID lists of at most 16 elements, each element a pooled string
  // (already counted), so lists add no characters, only one Vector per list. Beyond any bound,
  // values pass through unchanged and unpooled. 16 elements exceed every run-ID list of a run
  // (pipeline records name one or two input runs).
  val MaxEntries = 4096
  val MaxLength = 128
  val MaxTotalChars: Long = 131072L
  val MaxListLength = 16

  val Default: Limits = Limits(MaxEntries, MaxLength, MaxTotalChars, MaxListLength)

  // no sharing at all (test seam): every value passes through unchanged
  val Disabled: Limits = Limits(0, 0, 0L, 0)
