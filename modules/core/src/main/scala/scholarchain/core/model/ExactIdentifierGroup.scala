package scholarchain.core.model

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{CodePointOrder, OpenAlexId, OpenAlexKind, RefTarget, SourceRefs}
import scholarchain.core.id.StableRef
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{IdentifierRules, ValidationFinding}

/** Status of an exact-identifier group (Phase 4, D-c), always derived from ALL members (also when
  * the listed members are truncated). Precedence, highest first:
  *
  *   - CONFLICT: two members are different author positions of the SAME source record (one
  *     identifier on two authors of one work).
  *   - DUPLICATE: two members are different work records of the SAME source (one identifier on two
  *     records of one source, for example two DBLP keys with one DOI).
  *   - CROSS_SOURCE: members from two or more sources, with no conflict or duplicate.
  *   - UNIQUE: members from one source only, with no conflict or duplicate (a single record, or one
  *     person's author positions on different works of one source).
  */
enum ExactGroupStatus:
  case UNIQUE, CROSS_SOURCE, DUPLICATE, CONFLICT

object ExactGroupStatus:
  given ScholarJson.ReadWriter[ExactGroupStatus] =
    ScholarJson.enumReadWriter("ExactGroupStatus", ExactGroupStatus.values)

/** All source-level references that carry one exact normalized identifier (Phase 4, D-c). This is
  * evidence for entity resolution, NOT a MatchDecision: it carries no decision, confidence or
  * threshold, and core never merges its members.
  *
  * Supported schemes (v1): work level DOI, ARXIV and OPENALEX work IDs (`W...`), whose members are
  * work records ([[RefTarget.Record]] of DBLP, OpenAlex or Crossref); author level ORCID and
  * OPENALEX author IDs (`A...`), whose members are author positions (DBLP mentions,
  * `source-author:` refs) and, for ORCID only, the ORCID person record `orcid-record:<iD>` of the
  * same iD. `normalizedValue` must already be in the scheme's normalized form. A member that does
  * not fit the scheme is rejected at any position, also beyond the listed prefix (`of` and
  * `Aggregator`); groups of valid members are unchanged by this rule.
  *
  *   - `members`: distinct, in code-point order; at most the producer's member limit, the
  *     code-point-smallest members when cut;
  *   - `memberCount`: the true number of members; `truncated == (memberCount > members.size)`;
  *   - `sources`: the distinct sources of ALL members (also those cut by the limit), ordered by
  *     wire name in code-point order;
  *   - `status`: derived from ALL members before truncation.
  *
  * Complete membership for Phase 5 exists only for schemes with a blocking-v1 identifier key kind:
  * ORCID (`id-orcid`), DBLP_PID (`id-dblp-pid`), DOI (`id-doi`), ARXIV (`id-arxiv`) and OPENALEX
  * work IDs (`id-openalex-work`). For those, it is the candidate-block-member dataset
  * (`CandidateBlockMember` lines, never truncated) of the CandidateBlock with status
  * IDENTIFIER_GROUP whose key is this identifier, read by `blockId` in numeric ordinal order and
  * used only after `CandidateBlockMembers.Verifier` accepted it. For every other scheme (for
  * example OPENALEX author IDs, which have no `id-*` kind in blocking-v1), truncated members are
  * disclosed by `memberCount` and `truncated` but are not recoverable in blocking-v1.
  */
final case class ExactIdentifierGroup(
    scheme: IdentifierScheme,
    normalizedValue: String,
    members: Vector[StableRef],
    memberCount: Long,
    truncated: Boolean,
    sources: Vector[SourceType],
    status: ExactGroupStatus,
    provenance: Provenance
)

object ExactIdentifierGroup:
  given rw: ScholarJson.ReadWriter[ExactIdentifierGroup] = ScholarJson.macroRW

  private enum Level:
    case WORK, AUTHOR

  private def level(scheme: IdentifierScheme, value: String): Option[Level] = scheme match
    case IdentifierScheme.DOI | IdentifierScheme.ARXIV => Some(Level.WORK)
    case IdentifierScheme.ORCID                        => Some(Level.AUTHOR)
    case IdentifierScheme.OPENALEX                     =>
      OpenAlexId.kindOf(value) match
        case Some(OpenAlexKind.WORK)   => Some(Level.WORK)
        case Some(OpenAlexKind.AUTHOR) => Some(Level.AUTHOR)
        case _                         => None
    case _ => None

  def sortedSources(sources: Iterable[SourceType]): Vector[SourceType] =
    sources.toVector.distinct.sortBy(_.toString)(using CodePointOrder.ordering)

  /** Two members are different author positions of one source record. */
  def hasConflict(targets: Vector[RefTarget]): Boolean =
    targets
      .flatMap(_.authorSlot)
      .groupBy(_._1)
      .exists((_, slots) => slots.map(_._2).distinct.size > 1)

  /** Two members are different work records of one source. */
  def hasDuplicate(targets: Vector[RefTarget]): Boolean =
    targets
      .collect { case r: RefTarget.Record => r }
      .groupBy(_.source)
      .exists((_, records) => records.distinct.size > 1)

  /** The status of a complete member list. */
  def deriveStatus(targets: Vector[RefTarget]): ExactGroupStatus =
    if hasConflict(targets) then ExactGroupStatus.CONFLICT
    else if hasDuplicate(targets) then ExactGroupStatus.DUPLICATE
    else if targets.map(_.source).distinct.size > 1 then ExactGroupStatus.CROSS_SOURCE
    else ExactGroupStatus.UNIQUE

  /** Whether a classified member fits the scheme's level (and, for an ORCID person, its iD). */
  private def fits(scheme: IdentifierScheme, value: String, t: RefTarget): Boolean =
    (level(scheme, value), t) match
      case (Some(Level.WORK), _: RefTarget.Record)         => true
      case (Some(Level.AUTHOR), _: RefTarget.Mention)      => true
      case (Some(Level.AUTHOR), _: RefTarget.SourceAuthor) => true
      case (Some(Level.AUTHOR), RefTarget.Person(o))       =>
        scheme == IdentifierScheme.ORCID && o == value
      case _ => false

  private def misfit(index: Long): ValidationFinding =
    Checks.invariant(s"members[$index]", "member does not fit the scheme")

  private def notSourceLevel: ValidationFinding =
    Checks.invariant("members", "every member must be a source-level reference")

  private def badLimit: ValidationFinding = Checks.invariant("memberLimit", "must be >= 1")

  /** Builds a group in memory from ALL its member refs (any order, duplicates allowed): the status
    * and sources are derived from all of them, then at most `memberLimit` refs (a producer
    * configuration value, never a core constant) are listed. Every member must fit the scheme, also
    * those beyond the listed prefix. For large groups use [[Aggregator]], which gives the same
    * result in bounded memory.
    */
  def of(
      scheme: IdentifierScheme,
      normalizedValue: String,
      allMembers: Iterable[StableRef],
      memberLimit: Int,
      provenance: Provenance
  ): Either[Vector[ValidationFinding], ExactIdentifierGroup] =
    if memberLimit < 1 then Left(Vector(badLimit))
    else
      val sorted = allMembers.toVector.distinct.sortBy(_.value)(using CodePointOrder.ordering)
      val targets = sorted.flatMap(SourceRefs.classify)
      if targets.size != sorted.size then Left(Vector(notSourceLevel))
      else
        val cutMisfits = targets.zipWithIndex.collect {
          case (t, i) if i >= memberLimit && !fits(scheme, normalizedValue, t) => misfit(i.toLong)
        }
        val group = ExactIdentifierGroup(
          scheme,
          normalizedValue,
          sorted.take(memberLimit),
          sorted.size.toLong,
          sorted.size > memberLimit,
          sortedSources(targets.map(_.source)),
          deriveStatus(targets),
          provenance
        )
        val rejects = cutMisfits ++ validate(group).filter(_.rejects)
        if rejects.isEmpty then Right(group) else Left(rejects)

  /** Streaming, bounded-memory form of [[of]] for one group, giving the same group.
    *
    * Members must be added in canonical code-point order of their refs (UTF-8 byte order); a ref
    * equal to the previous one is a duplicate and is skipped, a smaller one is an order violation
    * (a REJECT finding, and [[result]] fails). State is bounded independently of the number of
    * members N:
    *
    *   - the first `memberLimit` refs (the listed prefix);
    *   - one flag per SourceType for the sources and one for record members per source (DUPLICATE);
    *   - a stack of the author records whose ref prefix (`mention:<workId>#` or
    *     `source-author:<sourceRecordId>#`) covers the current ref (CONFLICT).
    *
    * Why the stack is enough: all refs sharing a prefix form one contiguous range in code-point
    * order, so a record whose prefix stops covering the current ref can never get another member.
    * The open prefixes are prefixes of one another and strictly longer each, so the stack depth is
    * at most the ref length (StableRef grammar: at most 512 characters), whatever N is. It is
    * usually 1; it exceeds 1 only when one record ID extends another by `#...` (for example
    * Crossref DOIs containing `#`).
    */
  final class Aggregator(
      scheme: IdentifierScheme,
      normalizedValue: String,
      memberLimit: Int,
      provenance: Provenance
  ):
    private val retained = Vector.newBuilder[StableRef]
    private var retainedCount = 0
    private var count = 0L
    private var last: Option[String] = None
    private val sourceSeen = Array.fill(SourceType.values.length)(false)
    private val recordSeen = Array.fill(SourceType.values.length)(false)
    private var duplicate = false
    private var conflict = false
    private val open = scala.collection.mutable.ArrayBuffer.empty[String]
    private var peakOpen = 0
    private val errors = Vector.newBuilder[ValidationFinding]
    private var failed = false
    private var finished = false

    if memberLimit < 1 then
      errors += badLimit
      failed = true

    private def reject(f: ValidationFinding): Vector[ValidationFinding] =
      errors += f
      failed = true
      Vector(f)

    /** Adds the next member in canonical order; returns this call's findings. */
    def add(ref: StableRef): Vector[ValidationFinding] =
      val order = last.map(CodePointOrder.compare(_, ref.value)).getOrElse(-1)
      if finished then reject(Checks.invariant("members", "member after result()"))
      else if order == 0 then Vector.empty
      else if order > 0 then
        reject(Checks.invariant(s"members[$count]", "members must be in code-point order"))
      else
        SourceRefs.classify(ref) match
          case None    => reject(notSourceLevel)
          case Some(t) =>
            val findings =
              if count >= memberLimit && !fits(scheme, normalizedValue, t) then
                reject(misfit(count))
              else Vector.empty
            observe(ref.value, t)
            if retainedCount < memberLimit then
              retained += ref
              retainedCount += 1
            count += 1
            last = Some(ref.value)
            findings

    private def observe(value: String, t: RefTarget): Unit =
      val source = t.source.ordinal
      sourceSeen(source) = true
      t match
        case _: RefTarget.Record =>
          if recordSeen(source) then duplicate = true
          recordSeen(source) = true
        case _ => ()
      while open.nonEmpty && !value.startsWith(open.last) do open.remove(open.length - 1)
      val prefix = t match
        case RefTarget.Mention(id)        => Some(s"mention:${id.workId.value}#")
        case RefTarget.SourceAuthor(w, _) => Some(s"${SourceRefs.AuthorPrefix}${w.value}#")
        case _                            => None
      prefix.foreach { p =>
        if open.contains(p) then conflict = true
        else
          open += p
          peakOpen = math.max(peakOpen, open.length)
      }

    /** Distinct members added so far. */
    def memberCount: Long = count

    /** Refs currently retained (at most `memberLimit`). */
    def retainedSize: Int = retainedCount

    /** Author-record prefixes currently open, and the most ever open at once. */
    def openRecords: Int = open.length
    def peakOpenRecords: Int = peakOpen

    /** The group of all added members; may be called once. */
    def result(): Either[Vector[ValidationFinding], ExactIdentifierGroup] =
      if finished then Left(Vector(Checks.invariant("members", "result() called twice")))
      else
        finished = true
        val sources =
          sortedSources(SourceType.values.toVector.filter(s => sourceSeen(s.ordinal)))
        val status =
          if conflict then ExactGroupStatus.CONFLICT
          else if duplicate then ExactGroupStatus.DUPLICATE
          else if sources.size > 1 then ExactGroupStatus.CROSS_SOURCE
          else ExactGroupStatus.UNIQUE
        val group = ExactIdentifierGroup(
          scheme,
          normalizedValue,
          retained.result(),
          count,
          count > retainedCount.toLong,
          sources,
          status,
          provenance
        )
        val rejects = errors.result() ++ validate(group).filter(_.rejects)
        if rejects.isEmpty && !failed then Right(group) else Left(rejects)

  def validate(g: ExactIdentifierGroup): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val lvl = level(g.scheme, g.normalizedValue)
    if lvl.isEmpty then
      b += Checks.invariant("scheme", s"${g.scheme} has no exact-identifier group in v1")
    else if !IdentifierRules.isNormalized(g.scheme, g.normalizedValue) then
      b += Checks.invariant("normalizedValue", "not in the scheme's normalized form")
    val values = g.members.map(_.value)
    if values.isEmpty then b += Checks.invariant("members", "a group needs members")
    if values != values.distinct.sorted(using CodePointOrder.ordering) then
      b += Checks.invariant("members", "must be distinct and in code-point order")
    if g.memberCount < g.members.size.toLong then
      b += Checks.invariant("memberCount", "smaller than the number of listed members")
    val targets = g.members.zipWithIndex.flatMap { (m, i) =>
      val t = SourceRefs.classify(m)
      if !t.exists(fits(g.scheme, g.normalizedValue, _)) then b += misfit(i.toLong)
      t.toVector
    }
    if g.sources != sortedSources(g.sources) then
      b += Checks.invariant("sources", "must be distinct and ordered by wire name")
    if g.truncated != (g.memberCount > g.members.size.toLong) then
      b += Checks.invariant("truncated", "truncated iff memberCount > members.size")
    if targets.size == g.members.size && values.nonEmpty then
      val derived = sortedSources(targets.map(_.source))
      val duplicateOk = Set(ExactGroupStatus.DUPLICATE, ExactGroupStatus.CONFLICT)
      // truncated: the listed members must not contradict the status derived from all members
      if g.truncated && !derived.forall(g.sources.contains) then
        b += Checks.invariant("sources", "must include the sources of the listed members")
      if g.truncated && hasConflict(targets) && g.status != ExactGroupStatus.CONFLICT then
        b += Checks.invariant("status", "the listed members conflict: CONFLICT")
      if g.truncated && hasDuplicate(targets) && !duplicateOk(g.status) then
        b += Checks.invariant("status", "the listed members are duplicates: DUPLICATE")
      // complete: sources and status are re-derived
      if !g.truncated && g.sources != derived then
        b += Checks.invariant("sources", "must be the sources of the members")
      if !g.truncated && g.status != deriveStatus(targets) then
        b += Checks.invariant("status", s"expected ${deriveStatus(targets)}")
    if g.provenance.sourceType != SourceType.SCHOLARCHAIN then
      b += Checks.invariant("provenance.sourceType", "a group is derived: SCHOLARCHAIN")
    b ++= Checks.provenance(g.provenance)
    b.result()

  given codec: RecordCodec[ExactIdentifierGroup] =
    RecordCodec(SchemaVersion.ExactIdentifierGroup, rw, validate)
