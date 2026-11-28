package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

/** test-engineer's independent oracle of SPEC-P6-UPSTREAM-LINKS (including its raw-string rule for
  * affiliations), written from the specification text only. It calls no core or Spark
  * implementation under test: no `WorkLinkId`, `SourceRefMembership`,
  * `AuthorshipAffiliation.targetsFor` / `rawAffiliationFindings` / `isValidRawAffiliation` /
  * `rawAffiliationExclusions`, `CounterpartLookup`, `UpstreamRefOutcome.classify`, ... It uses the
  * [[ScaleOracle.digest]] reference and plain JSON (ujson) reading of raw lines.
  */
object UpstreamOracle:
  // ---------------------------------------------------------------- ID formulas (1, 2, 3)

  def matchDecisionId(source: String, target: String, policy: String, runId: String): String =
    "match:v1:" + ScaleOracle.digest("match-decision", source, target, policy, runId)

  def workLinkId(workId: String, linkedRef: String, policy: String): String =
    "work-link:v1:" + ScaleOracle.digest("work-link", workId, linkedRef, policy)

  def membershipId(researcherId: String, ref: String, policy: String): String =
    "source-ref-membership:v1:" +
      ScaleOracle.digest("source-ref-membership", researcherId, ref, policy)

  def affiliationId(workId: String, sourceAuthorRef: String, targetKey: String, policy: String) =
    "authorship-affiliation:v1:" +
      ScaleOracle.digest("authorship-affiliation", workId, sourceAuthorRef, targetKey, policy)

  def sourceAuthorRef(sourceWorkId: String, position: Int): String =
    s"source-author:$sourceWorkId#$position"

  /** "FOO_BAR_BAZ" -> "FooBarBaz" (the StageCount counter suffix of an outcome category). */
  def camel(token: String): String =
    token.toLowerCase.split('_').filter(_.nonEmpty).map(_.capitalize).mkString

  // ---------------------------------------------------------------- outcome classification (5)

  /** UpstreamRefOutcome of one ref (SPEC 5, precedence LINKED > CLUSTER_CONSTRAINT_BLOCKED >
    * AMBIGUOUS > CONFLICTING > UNMATCHED). Left: a ref in two clusters, or an ACCEPTED decision to
    * exactly one cluster that was neither applied nor explained by a constraint.
    */
  def classify(
      memberships: Int,
      constraintBlocked: Int,
      acceptedTargetClusters: Int,
      conflictDecisions: Int
  ): Either[String, String] =
    if memberships > 1 then Left(s"ref in $memberships clusters")
    else if memberships == 1 then Right("LINKED")
    else if constraintBlocked > 0 then Right("CLUSTER_CONSTRAINT_BLOCKED")
    else if acceptedTargetClusters > 1 then Right("AMBIGUOUS")
    else if conflictDecisions > 0 then Right("CONFLICTING")
    else if acceptedTargetClusters == 1 then Left("ACCEPTED decision neither applied nor explained")
    else Right("UNMATCHED")

  val RefOutcomes: Vector[String] =
    Vector("LINKED", "CLUSTER_CONSTRAINT_BLOCKED", "AMBIGUOUS", "CONFLICTING", "UNMATCHED")

  // ---------------------------------------------------------------- counterpart rule (4)

  /** One decision viewed from a RESOLVED mention endpoint (researcher `owner`), with the
    * counterpart's lookup result (`counterpartResearcher`: mention owner, membership researcher or
    * the issued ID itself; None when not resolvable). Returns the CounterpartOutcome.
    */
  def counterpartOutcome(
      decision: String,
      owner: String,
      counterpart: String,
      counterpartResearcher: Option[String]
  ): String =
    if Oracle.malformed(counterpart) then "INVALID_COUNTERPART"
    else
      (decision, counterpartResearcher) match
        case ("CONFLICT", _)                     => "CONFLICTING"
        case ("ACCEPTED", Some(r)) if r == owner => "JOINED"
        case ("ACCEPTED", Some(_))               => "NOT_JOINED_DIFFERENT_RESEARCHER"
        case ("ACCEPTED", None)                  => "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"
        case _                                   => "NOT_LINKED_OTHER_DECISION"

  val CounterpartOutcomes: Vector[String] = Vector(
    "JOINED",
    "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE",
    "CONFLICTING",
    "NOT_JOINED_DIFFERENT_RESEARCHER",
    "NOT_LINKED_OTHER_DECISION",
    "INVALID_COUNTERPART"
  )

  /** The lookup of SPEC 4: a resolved DBLP mention -> its researcher; a source-author: /
    * orcid-record: ref -> its membership researcher; an issued ResearcherId -> itself; else None.
    * The prefix never decides.
    */
  def lookup(
      ref: String,
      mentionOwner: Map[String, String],
      membership: Map[String, String],
      issued: Set[String]
  ): Option[String] =
    mentionOwner.get(ref).orElse(membership.get(ref)).orElse(Option.when(issued(ref))(ref))

  // ---------------------------------------------------------------- affiliation targets (3)

  /** One affiliation identifier of a source authorship as written (scheme, normalized value). */
  final case class AffId(scheme: String, normalized: Option[String])

  /** Identifier-only targets of SPEC 3 (rules 1-4): distinct institution IDs in code-point order
    * and the number of skipped identifiers. Raw strings are never consulted.
    */
  def targets(ids: Seq[AffId], rorOfOpenAlex: Map[String, String]): (Vector[String], Int) =
    val mapped = ids.map {
      case AffId("OPENALEX", Some(i)) if i.startsWith("I") =>
        Some(rorOfOpenAlex.get(i).fold(s"institution:openalex:$i")(r => s"institution:ror:$r"))
      case AffId("ROR", Some(r)) => Some(s"institution:ror:$r")
      case _                     => None
    }
    (
      mapped.flatten.distinct.sorted(using ScaleOracle.CodePointOrdering).toVector,
      mapped.count(_.isEmpty)
    )

  // ---------------------------------------------------------------- raw-string rule (3, rule 5)

  /** Maximum UTF-16 length of an emitted raw affiliation string (SPEC 3). */
  val MaxRawLength = 2048

  /** The RawAffiliationExclusion reasons in their written order (SPEC 5); UNCLASSIFIED can never
    * arise from this oracle (the three conditions below ARE the rule), so its counter must be 0.
    */
  val ExclusionReasons: Vector[String] =
    Vector("BLANK", "TOO_LONG", "CONTROL_CHARACTER", "UNCLASSIFIED")

  /** The six AffiliationOutcome categories (SPEC 5; one per authorship considered). */
  val AffiliationOutcomes: Vector[String] = Vector(
    "MATCHED_BY_IDENTIFIER",
    "UNMATCHED_RAW_STRING_ONLY",
    "NO_AFFILIATION_DATA",
    "SOURCE_WORK_NOT_LINKED",
    "SOURCE_WORK_LINK_NOT_ACCEPTED",
    "ONLY_INVALID_RAW_STRINGS"
  )

  /** A control code unit as SPEC 3 lists it: U+0000-U+001F or U+007F-U+009F (written out here, not
    * delegated to Character.isISOControl).
    */
  def isControlUnit(c: Char): Boolean =
    (c >= '\u0000' && c <= '\u001f') || (c >= '\u007f' && c <= '\u009f')

  /** Reasons why `s` fails the rawAffiliation rule (empty = the string is valid): BLANK
    * (String.isBlank), TOO_LONG (more than 2048 UTF-16 code units), CONTROL_CHARACTER (any control
    * code unit). Several reasons can apply to one string.
    */
  def rawReasons(s: String): Vector[String] =
    Vector(
      Option.when(s.isBlank)("BLANK"),
      Option.when(s.length > MaxRawLength)("TOO_LONG"),
      Option.when(s.exists(isControlUnit))("CONTROL_CHARACTER")
    ).flatten

  def validRaw(s: String): Boolean = rawReasons(s).isEmpty

  /** The expected treatment of one authorship of a linked, cluster-ACCEPTED source work:
    *   - `outcome`: MATCHED_BY_IDENTIFIER, UNMATCHED_RAW_STRING_ONLY, ONLY_INVALID_RAW_STRINGS or
    *     NO_AFFILIATION_DATA;
    *   - `matched`: the identifier targets (institution IDs), when any;
    *   - `raw`: (ORIGINAL 1-based index, exact string) of every valid raw string (no identifier
    *     target only);
    *   - `excluded`: (original 1-based index, reasons) of every invalid raw string (no identifier
    *     target only; blank strings included). With identifier targets nothing is excluded.
    */
  final case class AuthorshipExpectation(
      outcome: String,
      matched: Vector[String],
      raw: Vector[(Int, String)],
      excluded: Vector[(Int, Vector[String])]
  )

  def authorship(
      ids: Seq[AffId],
      raws: Seq[String],
      rorOfOpenAlex: Map[String, String]
  ): AuthorshipExpectation =
    val (ts, _) = targets(ids, rorOfOpenAlex)
    if ts.nonEmpty then AuthorshipExpectation("MATCHED_BY_IDENTIFIER", ts, Vector(), Vector())
    else
      val indexed = raws.toVector.zipWithIndex.map((s, i) => (i + 1, s))
      val valid = indexed.filter((_, s) => validRaw(s))
      val excluded = indexed.collect { case (i, s) if !validRaw(s) => (i, rawReasons(s)) }
      val outcome =
        if valid.nonEmpty then "UNMATCHED_RAW_STRING_ONLY"
        else if raws.exists(s => !s.isBlank) then "ONLY_INVALID_RAW_STRINGS"
        else "NO_AFFILIATION_DATA"
      AuthorshipExpectation(outcome, Vector(), valid, excluded)

  /** The expected rows of one authorship: Left(institution IDs) when matched, else Right((original
    * 1-based raw index, exact raw string)) for every VALID raw string (possibly none).
    */
  def affiliationRows(
      ids: Seq[AffId],
      raws: Seq[String],
      rorOfOpenAlex: Map[String, String]
  ): Either[Vector[String], Vector[(Int, String)]] =
    val a = authorship(ids, raws, rorOfOpenAlex)
    if a.matched.nonEmpty then Left(a.matched) else Right(a.raw)

  /** Expected exclusion counters over the given authorship expectations (STRINGS, not authorships):
    * (total, per reason in [[ExclusionReasons]] order, authorships with >= 1).
    */
  def exclusionCounts(as: Seq[AuthorshipExpectation]): (Long, Map[String, Long], Long) =
    val all = as.flatMap(_.excluded)
    val perReason = ExclusionReasons.map(r => r -> all.count(_._2.contains(r)).toLong).toMap
    (all.size.toLong, perReason, as.count(_.excluded.nonEmpty).toLong)

  // ---------------------------------------------------------------- raw line reading

  /** A REQUIRED input directory does not exist: the test fails explicitly and names the path. A
    * missing directory is never read as an empty input (a wrong path must not pass vacuously).
    */
  final class MissingInput(val path: Path)
      extends AssertionError(s"required input directory is missing: $path")

  /** `dir` when it is a directory; otherwise the test fails with [[MissingInput]]. */
  def requireDir(dir: Path): Path =
    if !Files.isDirectory(dir) then throw MissingInput(dir)
    dir

  /** Data files of a REQUIRED dataset directory in path order (`_*` and `.*` files skipped, as
    * Spark does).
    */
  def dataFiles(dir: Path): Vector[Path] =
    val walk = Files.walk(requireDir(dir))
    try
      walk
        .iterator()
        .asScala
        .filter(p => Files.isRegularFile(p))
        .filterNot { p =>
          val n = p.getFileName.toString
          n.startsWith("_") || n.startsWith(".")
        }
        .toVector
        .sortBy(_.toString)
    finally walk.close()

  /** Streams the non-blank data lines of a REQUIRED dataset directory, one line at a time, in the
    * same order and with the same line splitting as the earlier full reader (`readAllLines`); the
    * dataset is never held in memory.
    */
  def foreachLine(dir: Path)(f: String => Unit): Unit =
    dataFiles(dir).foreach { p =>
      val reader = Files.newBufferedReader(p, UTF_8)
      try
        var line = reader.readLine()
        while line != null do
          if line.trim.nonEmpty then f(line)
          line = reader.readLine()
      finally reader.close()
    }

  /** Streams the data lines as JSON; each parsed line is dropped after `f` returns. */
  def foreachJson(dir: Path)(f: ujson.Value => Unit): Unit =
    foreachLine(dir)(line => f(ujson.read(line)))

  /** Streams the data lines and RETAINS only what `keep` extracts from each line (compact records
    * with the fields an oracle needs; None drops the line).
    */
  def collectJson[A](dir: Path)(keep: ujson.Value => Option[A]): Vector[A] =
    val b = Vector.newBuilder[A]
    foreachJson(dir)(v => keep(v).foreach(b += _))
    b.result()

  /** Every data line of a REQUIRED dataset directory, parsed (small datasets only; large ones are
    * streamed with [[foreachJson]] / [[collectJson]]). A missing directory fails explicitly.
    */
  def jsonLines(dir: Path): Vector[ujson.Value] = collectJson(dir)(Some(_))

  def optStr(v: ujson.Value, k: String): Option[String] =
    v.obj.get(k).flatMap(_.strOpt)
