package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.collection.mutable

import UpstreamOracle.{AffId, optStr}
import PinnedRecords.*

/** OPT-IN (read only) checks of the pinned ER run, its upstream projection and, optionally, a
  * completed real-sample Spark run with `--er-link-run`, against [[UpstreamOracle]]. Every expected
  * value is derived here from the raw JSON lines of the pinned files; nothing is hard-coded from
  * the producers' reports (their reported counts are COMPARED with the derivation).
  *
  * Settings (system property of the test JVM, or environment variable):
  *   - `scholarchain.p6.erFresh` / `SCHOLARCHAIN_P6_ER_FRESH`: the pinned ER run root (holding
  *     `work/` and `researcher/`), e.g. `<er-run-root>`;
  *   - `scholarchain.p6.erExport` / `SCHOLARCHAIN_P6_ER_EXPORT`: the projection run, e.g.
  *     `<projection-run>`;
  *   - optional, for the Spark checks: `scholarchain.p6.erLinkRunOut` /
  *     `SCHOLARCHAIN_P6_ER_LINK_RUN_OUT` (the `--out` of a completed real-sample run with
  *     `--er-link-run` = the projection run) and the S11 ingest setting
  *     (`scholarchain.p6.realSample.ingest` / `SCHOLARCHAIN_P6_REAL_SAMPLE_INGEST`).
  * Without them every test is skipped with an explicit message.
  *
  * Inputs:
  *   - every input directory read here is REQUIRED; a missing one fails the test and names the path
  *     ([[UpstreamOracle.MissingInput]]), it is never read as an empty dataset. There is no
  *     optional input directory. (Optional FIELDS stay optional: `rawAffiliations` of a source
  *     authorship, `joinedBy` of a DBLP work-cluster member.)
  *   - the DBLP `work` dataset is read from the ingest run's ONE extraction route ([[IngestRoute]]:
  *     exactly one of `jobs/dblp-sparql-extract` / `jobs/dblp-xml-extract`, else an explicit
  *     failure); the `jobs/source-normalize` datasets are the same on both routes.
  *   - large datasets are STREAMED line by line and only compact records with the fields the oracle
  *     reads are retained ([[PinnedRecords]]); the researcher decisions (349 MB on the integration
  *     sample) are re-streamed per check and only the decisions that check needs are kept or
  *     aggregated. Large Spark output tables are read partition by partition ([[LargeRows]]), never
  *     collected at once. No expectation is sampled or weakened.
  */
object PinnedUpstream:
  private def setting(prop: String, env: String): Option[String] =
    sys.props.get(prop).orElse(sys.env.get(env)).filter(_.trim.nonEmpty)

  def erFresh: Option[String] = setting("scholarchain.p6.erFresh", "SCHOLARCHAIN_P6_ER_FRESH")
  def erExport: Option[String] = setting("scholarchain.p6.erExport", "SCHOLARCHAIN_P6_ER_EXPORT")
  def linkRunOut: Option[String] =
    setting("scholarchain.p6.erLinkRunOut", "SCHOLARCHAIN_P6_ER_LINK_RUN_OUT")

  def projectionEnabled: Boolean = erFresh.isDefined && erExport.isDefined
  def sparkEnabled: Boolean =
    projectionEnabled && linkRunOut.isDefined && RealSample.setting("ingest").isDefined

  val Skip: String =
    "PinnedUpstreamSuite is opt-in and was SKIPPED: set SCHOLARCHAIN_P6_ER_FRESH and " +
      "SCHOLARCHAIN_P6_ER_EXPORT (and, for the Spark checks, SCHOLARCHAIN_P6_ER_LINK_RUN_OUT and " +
      "SCHOLARCHAIN_P6_REAL_SAMPLE_INGEST), or the scholarchain.p6.* system properties"

  /** Source-reference kinds of a researcher cluster member that become membership rows. */
  val SourceKinds: Set[String] = Set("SOURCE_AUTHOR", "SOURCE_PERSON")

  def isSourceRef(r: String): Boolean =
    r.startsWith("source-author:") || r.startsWith("orcid-record:")

  /** Rows per fetched partition of a large output table (each fetch stays far below the test
    * session's 1 MiB result limit; authorship rows may carry raw strings of up to 2048 units).
    */
  val DecisionLinkRowsPerFetch = 500L
  val AffiliationRowsPerFetch = 200L

  /** At most this many differing rows are printed in a failure message (all are counted). */
  val SampleLimit = 20

class PinnedUpstreamSuite extends IndependentSparkSuite:
  import PinnedUpstream.{SourceKinds, isSourceRef, SampleLimit}

  override protected def needsSpark: Boolean = PinnedUpstream.sparkEnabled

  private def fresh: Path = Path.of(PinnedUpstream.erFresh.get)
  private def exportDir: Path = Path.of(PinnedUpstream.erExport.get)

  private val intern = Interner()

  private def researcherDecisionDir: Path = fresh.resolve("researcher/match-decision")

  private lazy val workClusters: Vector[WorkCluster] =
    UpstreamOracle.collectJson(fresh.resolve("work/work-cluster"))(c => Some(WorkCluster.of(c)))
  private lazy val workDecisions: Vector[Dec] =
    PinnedRecords.decisions(fresh.resolve("work/match-decision"), intern)(_ => true)
  private lazy val members: Vector[Member] = UpstreamOracle.collectJson(
    fresh.resolve("researcher/researcher-cluster-member")
  )(m => Some(Member.of(m, intern)))
  private lazy val canonical: Vector[Canonical] = UpstreamOracle.collectJson(
    fresh.resolve("researcher/canonical-researcher")
  )(c => Some(Canonical.of(c, intern)))
  private lazy val links: Vector[Link] =
    UpstreamOracle.collectJson(exportDir.resolve("work-link"))(l => Some(Link.of(l)))
  private lazy val memberships: Vector[Membership] = UpstreamOracle.collectJson(
    exportDir.resolve("source-ref-membership")
  )(m => Some(Membership.of(m, intern)))
  private lazy val exportParams: Map[String, String] =
    val file = exportDir.resolve("_manifest/run-manifest.json")
    assert(Files.isRegularFile(file), s"required projection manifest is missing: $file")
    val m = ujson.read(Files.readString(file, UTF_8))
    m("parameters").obj.toMap.map((k, v) => k -> v.str)

  /** ref -> researcher, from EVERY cluster-member row (DBLP mentions included). */
  private lazy val clusterOwner: Map[String, Vector[String]] =
    members
      .map(m => m.ref -> m.researcherId)
      .groupMap(_._1)(_._2)
      .map((r, rs) => r -> rs.distinct)

  /** mention -> researcher by canonical memberMentionIds. */
  private lazy val canonicalOwner: Map[String, Vector[String]] =
    canonical
      .flatMap(c => c.memberMentionIds.map(_ -> c.researcherId))
      .groupMap(_._1)(_._2)
      .map((r, rs) => r -> rs.distinct)

  private def ownerOf(x: String): Vector[String] =
    if x.startsWith("mention:") then canonicalOwner.getOrElse(x, Vector.empty)
    else clusterOwner.getOrElse(x, Vector.empty)

  private def required[A](value: Option[A], what: String): A =
    value.getOrElse(fail(s"$what is missing"))

  private def check(body: => Unit): Unit =
    assume(PinnedUpstream.projectionEnabled, PinnedUpstream.Skip)
    body

  // ---------------------------------------------------------------- work links

  test("PU work-link rows = SOURCE_WORK cluster members; IDs, decisions and statuses re-derived") {
    check {
      val dec = workDecisions.map(d => d.id -> d).toMap
      val expected = for
        c <- workClusters
        m <- c.members
        if m.refKind == "SOURCE_WORK"
      yield (c, m)
      assertEquals(links.size, expected.size)
      assertEquals(links.map(_.linkedRef).distinct.size, links.size, "a linkedRef twice")
      val byRef = links.map(l => l.linkedRef -> l).toMap
      expected.foreach { (c, m) =>
        val ref = m.ref
        val l = byRef.getOrElse(ref, fail(s"no work link for $ref"))
        val joinedBy = required(m.joinedBy, s"joinedBy of SOURCE_WORK member $ref")
        assertEquals(l.workId, c.workId, ref)
        assertEquals(l.policyVersion, c.policyVersion, ref)
        assertEquals(l.linkId, UpstreamOracle.workLinkId(c.workId, ref, c.policyVersion), ref)
        assertEquals(l.matchDecisionId, joinedBy, ref)
        assertEquals(l.clusterIdentityStatus, c.identityStatus, ref)
        assertEquals(l.clusterIdentityConfidence, c.identityConfidence, ref)
        assertEquals(l.erRunId, c.runId, ref)
        assertEquals(l.linkedSource, ref.takeWhile(_ != ':').toUpperCase, ref)
        // the applied decision: ACCEPTED, names the ref, other endpoint in the same cluster
        val d = dec.getOrElse(joinedBy, fail(s"joinedBy of $ref is not a work decision"))
        assertEquals(d.decision, "ACCEPTED", ref)
        assertEquals(l.decision, "ACCEPTED", ref)
        assertEquals(l.decisionConfidence, d.conf, ref)
        val cluster = (c.workId +: c.members.map(_.ref)).toSet
        val o = other(d, ref).getOrElse(fail(s"$ref is not an endpoint of its joinedBy"))
        assert(o != ref && cluster.contains(o), s"$ref: other endpoint $o outside its cluster")
      }
      assertEquals(links.map(_.linkId).distinct.size, links.size)
    }
  }

  test("PU work-link outcome counts re-derived from the pinned files equal the reported counts") {
    check {
      val dec = workDecisions
      val clusterOf: Map[String, Vector[String]] = workClusters
        .flatMap(c => (c.workId +: c.members.map(_.ref)).map(_ -> c.workId))
        .groupMap(_._1)(_._2)
        .map((r, cs) => r -> cs.distinct)
      val refs =
        (clusterOf.keySet ++ dec.flatMap(d => Vector(d.a, d.b))).filterNot(_.startsWith("dblp:"))
      // every decision naming r (indexed instead of scanning all decisions once per ref)
      val naming = byEndpoint(dec)
      val outcomes = refs.toVector.map { r =>
        val named = naming.getOrElse(r, Vector.empty)
        val accepted = named
          .filter(_.decision == "ACCEPTED")
          .flatMap(other(_, r))
          .flatMap(clusterOf.getOrElse(_, Vector.empty))
          .distinct
        val conflicts = named.count(_.decision == "CONFLICT")
        UpstreamOracle
          .classify(clusterOf.getOrElse(r, Vector.empty).size, 0, accepted.size, conflicts)
          .fold(e => fail(s"$r: $e"), identity)
      }
      val counts = outcomes.groupMapReduce(identity)(_ => 1L)(_ + _)
      UpstreamOracle.RefOutcomes.foreach { o =>
        val key = s"count.workLink${UpstreamOracle.camel(o)}"
        assertEquals(exportParams.get(key).map(_.toLong), Some(counts.getOrElse(o, 0L)), key)
      }
      assertEquals(counts.getOrElse("LINKED", 0L), links.size.toLong)
    }
  }

  // ---------------------------------------------------------------- memberships

  test("PU memberships = source cluster members; joinedBy applied within the same researcher") {
    check {
      val expected = members.filter(m => SourceKinds(m.refKind))
      def joinedByOf(e: Member) = required(e.joinedBy, s"joinedBy of member ${e.ref}")
      // only the decisions some source member was joined by are retained (streamed)
      val needed = expected.map(joinedByOf).toSet
      val dec = PinnedRecords
        .decisions(researcherDecisionDir, intern)(d => needed(d.id))
        .map(d => d.id -> d)
        .toMap
      val status = canonical.map(c => c.researcherId -> c).toMap
      assertEquals(memberships.size, expected.size)
      assertEquals(memberships.map(_.ref).distinct.size, memberships.size, "a ref twice")
      val byRef = memberships.map(m => m.ref -> m).toMap
      expected.foreach { e =>
        val ref = e.ref
        val m = byRef.getOrElse(ref, fail(s"no membership for $ref"))
        val researcher = e.researcherId
        val policy = required(e.policyVersion, s"policyVersion of member $ref")
        assertEquals(m.researcherId, researcher, ref)
        assertEquals(m.refKind, e.refKind, ref)
        assertEquals(m.sourceRecordId, required(e.sourceRecordId, s"sourceRecordId of $ref"), ref)
        assertEquals(m.joinedBy, joinedByOf(e), ref)
        assertEquals(m.membershipId, UpstreamOracle.membershipId(researcher, ref, policy), ref)
        assertEquals(m.erRunId, required(e.runId, s"runId of member $ref"), ref)
        val c = status.getOrElse(researcher, fail(s"$researcher is not canonical"))
        assertEquals(m.researcherIdentityStatus, c.identityStatus, ref)
        assertEquals(m.researcherIdentityConfidence, c.identityConfidence, ref)
        if ref.startsWith("source-author:") then
          assertEquals(m.position, Some(ref.substring(ref.lastIndexOf('#') + 1)), ref)
        else assertEquals(m.position, None, ref)
        // joinedBy: ACCEPTED, names the ref, the other endpoint belongs to the same researcher
        val d = dec.getOrElse(joinedByOf(e), fail(s"joinedBy of $ref is not a decision"))
        assertEquals(d.decision, "ACCEPTED", ref)
        val o = other(d, ref).getOrElse(fail(s"$ref is not an endpoint of its joinedBy"))
        assertEquals(ownerOf(o), Vector(researcher), s"$ref joined via $o")
      }
      // CONFLICT researchers with source members are present, with their status (never merged)
      val withSources = expected.map(_.researcherId).toSet
      val rowsOf = memberships.groupBy(_.researcherId)
      val conflictWithSources = canonical
        .filter(_.identityStatus == "CONFLICT")
        .map(_.researcherId)
        .filter(withSources)
      conflictWithSources.foreach { r =>
        val rows = rowsOf.getOrElse(r, Vector.empty)
        assert(rows.nonEmpty, s"CONFLICT researcher $r missing")
        rows.foreach(x => assertEquals(x.researcherIdentityStatus, "CONFLICT", r))
      }
    }
  }

  test("PU membership outcome counts re-derived from the pinned files equal the reported counts") {
    check {
      val memberRefs = members.filter(m => isSourceRef(m.ref)).map(_.ref)
      // constraint-blocked decisions, from the RAW er-cluster-violation-v2 rows of the ER run
      // (modules/entity-resolution/SPEC.md section 9.1: a blocked merge edge gets a
      // cluster-violation record naming the edge, i.e. its decisionId; projection "Outcomes":
      // constraintBlocked means an ACCEPTED decision naming the reference has a cluster-violation
      // record). Reading used: a ref is constraint-blocked by every ACCEPTED decision that names
      // it as an ENDPOINT and whose decisionId has a violation row; `conflictingRefs` (the refs
      // the constraint found in conflict) do not decide it, because the rule says "naming".
      val violationDir = fresh.resolve("researcher/cluster-violation")
      val blockedIds: Set[String] =
        UpstreamOracle.collectJson(violationDir)(v => Some(v("decisionId").str)).toSet
      // streamed: per source ref, the distinct owners of the other endpoints of the ACCEPTED
      // decisions naming it, the number of its constraint-blocked ACCEPTED decisions and the
      // number of CONFLICT decisions naming it (decisions without a source-ref endpoint cannot
      // contribute and are not retained, except violation decisions, checked below)
      val acceptedOwners = mutable.HashMap[String, mutable.HashSet[String]]()
      val blocked = mutable.HashMap[String, Int]()
      val conflicts = mutable.HashMap[String, Int]()
      val decisionRefs = mutable.LinkedHashSet[String]()
      val violationDecisions = mutable.HashMap[String, String]()
      PinnedRecords.foreachDecision(researcherDecisionDir, intern)(d =>
        isSourceRef(d.a) || isSourceRef(d.b) || blockedIds(d.id)
      ) { d =>
        if blockedIds(d.id) then violationDecisions(d.id) = d.decision
        Vector(d.a, d.b).distinct.filter(isSourceRef).foreach { r =>
          decisionRefs += r
          if d.decision == "ACCEPTED" then
            val owners = acceptedOwners.getOrElseUpdate(r, mutable.HashSet[String]())
            other(d, r).foreach(o => owners ++= ownerOf(o))
            if blockedIds(d.id) then blocked(r) = blocked.getOrElse(r, 0) + 1
          else if d.decision == "CONFLICT" then conflicts(r) = conflicts.getOrElse(r, 0) + 1
        }
      }
      // fail closed (same SPEC "Outcomes"): every violation names a known ACCEPTED decision
      val unknown = (blockedIds -- violationDecisions.keySet).toVector.sorted
      assertEquals(unknown, Vector.empty[String], "violations naming no researcher decision")
      val notAccepted = violationDecisions.filter(_._2 != "ACCEPTED").toVector.sorted
      assertEquals(notAccepted, Vector.empty[(String, String)], "violations of non-ACCEPTED")
      val refs = (memberRefs ++ decisionRefs).distinct
      val outcomes = refs.map { r =>
        UpstreamOracle
          .classify(
            clusterOwner.getOrElse(r, Vector.empty).size,
            blocked.getOrElse(r, 0),
            acceptedOwners.get(r).fold(0)(_.size),
            conflicts.getOrElse(r, 0)
          )
          .fold(e => fail(s"$r: $e"), identity)
      }
      val counts = outcomes.groupMapReduce(identity)(_ => 1L)(_ + _)
      UpstreamOracle.RefOutcomes.foreach { o =>
        val key = s"count.sourceRefMembership${UpstreamOracle.camel(o)}"
        assertEquals(exportParams.get(key).map(_.toLong), Some(counts.getOrElse(o, 0L)), key)
      }
      assertEquals(counts.getOrElse("LINKED", 0L), memberships.size.toLong)
    }
  }

  // ---------------------------------------------------------------- Spark run with --er-link-run

  private def sparkCheck(body: => Unit): Unit =
    assume(PinnedUpstream.sparkEnabled, PinnedUpstream.Skip)
    body

  private lazy val run: RunOutput =
    val out = Path.of(PinnedUpstream.linkRunOut.get)
    val summary = out.resolve("run-summary.json")
    assert(Files.isRegularFile(summary), s"required run summary is missing: $summary")
    val runId = ujson.read(Files.readString(summary, UTF_8))("runId").str
    RunOutput(spark, out, runId, exitCode = -1)

  private def ingest: Path = Path.of(RealSample.setting("ingest").get)

  /** RESOLVED mentions of the canonical works (the `work` dataset of the ingest run's ONE DBLP
    * route): mention -> its unique canonical researcher.
    */
  private lazy val resolvedMentions: Map[String, String] =
    val workMentions = mutable.HashSet[String]()
    UpstreamOracle.foreachJson(IngestRoute.dataset(ingest, "work")) { w =>
      w("authors").arr.foreach(a => workMentions += a("mentionId").str)
    }
    canonicalOwner.collect { case (m, Vector(r)) if workMentions(m) => m -> r }

  /** Failure text for a row comparison: counts of missing / unexpected rows and samples. */
  private def rowDiff[A](what: String, missing: Iterable[A], unexpected: Seq[A], extra: Long) =
    val m = missing.map(_.toString).toVector.sorted
    s"$what: ${m.size} expected rows missing (first ${m.take(SampleLimit)}); $extra unexpected " +
      s"rows (first ${unexpected.map(_.toString).take(SampleLimit)})"

  test("PU spark decision links: counterpart outcome counters and rows equal the oracle") {
    sparkCheck {
      val membership = memberships.map(m => m.ref -> m.researcherId).toMap
      val issued = canonical.map(_.researcherId).toSet
      type Row6 = (String, String, String, String, String, String)
      // streamed over the decisions with a RESOLVED-mention endpoint (no other decision is viewed)
      val counts = mutable.HashMap[String, Long]()
      val want = mutable.HashSet[Row6]()
      PinnedRecords.foreachDecision(researcherDecisionDir, intern)(d =>
        resolvedMentions.contains(d.a) || resolvedMentions.contains(d.b)
      ) { d =>
        for
          (m, c) <- Vector(d.a -> d.b, d.b -> d.a)
          r <- resolvedMentions.get(m)
        do
          val looked = UpstreamOracle.lookup(c, resolvedMentions, membership, issued)
          val o = UpstreamOracle.counterpartOutcome(d.decision, r, c, looked)
          counts(o) = counts.getOrElse(o, 0L) + 1L
          if LinkRunRoles.LinkedOutcomes(o) then want += ((m, r, d.id, d.decision, o, c))
      }
      UpstreamOracle.CounterpartOutcomes.foreach { o =>
        val name = s"decisionLink${UpstreamOracle.camel(o)}"
        assertEquals(run.counter(name), Vector(counts.getOrElse(o, 0L)), s"$name; oracle $counts")
      }
      // got (multiset) == want (set): every expected row exactly once, nothing else
      val wantSize = want.size
      val unexpected = Vector.newBuilder[Row6]
      var unexpectedCount = 0L
      LargeRows.foreach(
        run
          .table("mention_decision_link")
          .select(
            "mentionId",
            "researcherId",
            "matchDecisionId",
            "decision",
            "linkRole",
            "counterpartId"
          ),
        PinnedUpstream.DecisionLinkRowsPerFetch
      ) { x =>
        val g = (
          R.str(x, "mentionId"),
          R.str(x, "researcherId"),
          R.str(x, "matchDecisionId"),
          R.str(x, "decision"),
          R.str(x, "linkRole"),
          R.str(x, "counterpartId")
        )
        if !want.remove(g) then
          unexpectedCount += 1
          if unexpectedCount <= SampleLimit then unexpected += g
      }
      assert(
        want.isEmpty && unexpectedCount == 0L,
        rowDiff(
          s"mention_decision_link vs $wantSize oracle rows",
          want,
          unexpected.result(),
          unexpectedCount
        )
      )
    }
  }

  test("PU spark authorship_affiliation: identifier-only rows via ACCEPTED work links") {
    sparkCheck {
      def ids(v: ujson.Value, scheme: String): Vector[String] =
        v("externalIds").arr.toVector
          .filter(_("scheme").str == scheme)
          .flatMap(e => optStr(e, "normalized"))
      // institutions, streamed: (OpenAlex I-ID, ROR) pairs and the names
      val rorPairs = Vector.newBuilder[(String, String)]
      val names = mutable.HashSet[String]()
      UpstreamOracle.foreachJson(ingest.resolve("jobs/source-normalize/institution")) { i =>
        val oa = (ids(i, "OPENALEX") ++ Vector(i("institutionId").str.stripPrefix("openalex:")))
          .filter(_.startsWith("I"))
          .distinct
        rorPairs ++= ids(i, "ROR").headOption.toVector.flatMap(r => oa.map(_ -> r))
        names += i("name").str
      }
      val rorOf: Map[String, String] = rorPairs
        .result()
        .groupMap(_._1)(_._2)
        .collect { case (k, rs) if rs.distinct.size == 1 => k -> rs.head }
      val accepted =
        links.filter(l => l.clusterIdentityStatus == "ACCEPTED" && l.decision == "ACCEPTED")
      val linkOf = accepted.map(l => l.linkedRef -> l).toMap
      val linkOfAny = links.map(l => l.linkedRef -> l).toMap
      val memberOf = memberships.map(m => m.ref -> m).toMap
      type Row7 = (String, String, String, String, Option[String], Option[String], Option[String])
      type Target = (String, Option[String], Option[String])
      // the raw-string rule: only VALID raw strings (not blank, <= 2048 UTF-16 units, no
      // control unit) become rows, with their ORIGINAL index; invalid ones are excluded and counted
      type Expectation = UpstreamOracle.AuthorshipExpectation
      def expectationOf(a: ujson.Value): Expectation =
        val affIds = a("affiliations").arr.toVector.map { e =>
          AffId(e("scheme").str, optStr(e, "normalized"))
        }
        val raws =
          a.obj.get("rawAffiliations").fold(Vector.empty[String])(_.arr.toVector.map(_.str))
        UpstreamOracle.authorship(affIds, raws, rorOf)
      def rowsOf(e: Expectation): Vector[Target] =
        e.matched.map(t => ("MATCHED_BY_IDENTIFIER", Option(t), Option.empty[String])) ++
          e.raw.map((i, s) =>
            ("UNMATCHED_RAW_STRING_ONLY", Option.empty[String], Option(s"$i\u0000$s"))
          )
      // source works, streamed once: the expected rows (a multiset) and, per AUTHORSHIP (source
      // work, position), exactly one outcome (each considered once), derived from the raw lines
      val want = mutable.HashMap[Row7, Int]()
      var wantRows = 0L
      var unresolvedRows = 0L
      val matchedAuthorships = mutable.HashSet[String]()
      val unmatchedAuthorships = mutable.HashSet[String]()
      val unmatchedNames = mutable.HashSet[String]()
      val outcomeCounts = mutable.HashMap[String, Long]()
      var authorships = 0L
      // expectations with excluded strings (the others add nothing to the exclusion counters)
      val withExcluded = Vector.newBuilder[Expectation]
      UpstreamOracle.foreachJson(ingest.resolve("jobs/source-normalize/source-work")) { w =>
        val sourceWork = w("sourceRecordId").str
        val acceptedLink = linkOf.get(sourceWork)
        val anyLink = linkOfAny.get(sourceWork)
        w("authors").arr.foreach { a =>
          acceptedLink.foreach { l =>
            val sar = UpstreamOracle.sourceAuthorRef(sourceWork, a("position").num.toInt)
            rowsOf(expectationOf(a)).foreach { row =>
              val researcher = memberOf.get(sar).map(_.researcherId)
              val r7: Row7 = (l.workId, l.linkId, sar, row._1, row._2, row._3, researcher)
              want(r7) = want.getOrElse(r7, 0) + 1
              wantRows += 1
              if researcher.isEmpty then unresolvedRows += 1
              if row._1 == "MATCHED_BY_IDENTIFIER" then matchedAuthorships += sar
              if row._1 == "UNMATCHED_RAW_STRING_ONLY" then
                unmatchedAuthorships += sar
                row._3.map(_.split('\u0000')(1)).filter(names).foreach(unmatchedNames += _)
            }
          }
          authorships += 1
          val outcome = anyLink match
            case None                                             => "SOURCE_WORK_NOT_LINKED"
            case Some(l) if l.clusterIdentityStatus != "ACCEPTED" =>
              "SOURCE_WORK_LINK_NOT_ACCEPTED"
            case Some(_) =>
              val e = expectationOf(a)
              if e.excluded.nonEmpty then withExcluded += e
              e.outcome
          outcomeCounts(outcome) = outcomeCounts.getOrElse(outcome, 0L) + 1L
        }
      }
      // the output rows, read partition by partition: multiset equality with `want`, and the
      // per-row rules (researcher fields only via membership; IDs by the formula; raw strings
      // never matched)
      val unexpected = Vector.newBuilder[Row7]
      var unexpectedCount = 0L
      val rowProblems = Vector.newBuilder[String]
      var rowProblemCount = 0L
      def problem(p: String): Unit =
        rowProblemCount += 1
        if rowProblemCount <= SampleLimit then rowProblems += p
      val foundNames = mutable.HashSet[String]()
      LargeRows.foreach(
        run.table("authorship_affiliation").drop("provenance"),
        PinnedUpstream.AffiliationRowsPerFetch
      ) { x =>
        val sar = R.str(x, "sourceAuthorRef")
        val rawKey =
          R.optLng(x, "rawAffiliationIndex").map(i => s"$i\u0000${R.str(x, "rawAffiliation")}")
        val g: Row7 = (
          R.str(x, "workId"),
          R.str(x, "workLinkId"),
          sar,
          R.str(x, "targetStatus"),
          R.optStr(x, "institutionId"),
          rawKey,
          R.optStr(x, "researcherId")
        )
        want.get(g) match
          case Some(1) => want -= g
          case Some(n) => want(g) = n - 1
          case None    =>
            unexpectedCount += 1
            if unexpectedCount <= SampleLimit then unexpected += g
        // whatever the data holds: a raw string equal to an institution name stays unmatched
        rawKey.foreach { v =>
          v.indices.filter(v(_) == '\u0000').map(i => v.substring(i + 1)).foreach { s =>
            if unmatchedNames(s) then foundNames += s
          }
        }
        val m = memberOf.get(sar)
        if R.optStr(x, "membershipId") != m.map(_.membershipId) then
          problem(s"$sar: membershipId ${R.optStr(x, "membershipId")}")
        if R.optStr(x, "researcherIdentityStatus") != m.map(_.researcherIdentityStatus) then
          problem(s"$sar: researcherIdentityStatus ${R.optStr(x, "researcherIdentityStatus")}")
        val key = R
          .optStr(x, "institutionId")
          .getOrElse(s"raw:${R.lng(x, "rawAffiliationIndex")}")
        val wantId =
          UpstreamOracle.affiliationId(R.str(x, "workId"), sar, key, R.str(x, "policyVersion"))
        if R.str(x, "affiliationId") != wantId then
          problem(s"$sar: affiliationId ${R.str(x, "affiliationId")}, expected $wantId")
        if R.str(x, "targetStatus") == "UNMATCHED_RAW_STRING_ONLY" &&
          R.optStr(x, "institutionId").nonEmpty
        then problem(s"$sar: raw string matched")
      }
      val missing = want.toVector.flatMap((r, n) => Vector.fill(n)(r))
      assert(
        missing.isEmpty && unexpectedCount == 0L,
        rowDiff(
          s"authorship_affiliation vs $wantRows oracle rows",
          missing,
          unexpected.result(),
          unexpectedCount
        )
      )
      assert(
        rowProblemCount == 0L,
        s"$rowProblemCount row rule violations: ${rowProblems.result()}"
      )
      unmatchedNames.foreach(n => assert(foundNames(n), n))
      def counter(c: String) = run.counter(s"authorshipAffiliation$c")
      // all six outcome categories, zeros included
      UpstreamOracle.AffiliationOutcomes.foreach { o =>
        assertEquals(
          counter(UpstreamOracle.camel(o)),
          Vector(outcomeCounts.getOrElse(o, 0L)),
          s"$o per authorship; oracle $outcomeCounts"
        )
      }
      assertEquals(
        UpstreamOracle.AffiliationOutcomes.map(o => outcomeCounts.getOrElse(o, 0L)).sum,
        authorships
      )
      // excluded raw strings (STRINGS; only authorships of ACCEPTED links without identifier
      // targets), derived from the raw pinned source-work lines
      val (excludedTotal, excludedByReason, withExcludedCount) =
        UpstreamOracle.exclusionCounts(withExcluded.result())
      assertEquals(counter("RawStringsExcluded"), Vector(excludedTotal), "excluded strings")
      UpstreamOracle.ExclusionReasons.foreach { r =>
        assertEquals(
          counter(s"RawStringsExcluded${UpstreamOracle.camel(r)}"),
          Vector(excludedByReason(r)),
          s"excluded strings with reason $r"
        )
      }
      assertEquals(
        counter("AuthorshipsWithExcludedRawStrings"),
        Vector(withExcludedCount),
        "authorships with excluded strings"
      )
      // the rows agree with the per-authorship outcomes
      assertEquals(
        matchedAuthorships.size.toLong,
        outcomeCounts.getOrElse("MATCHED_BY_IDENTIFIER", 0L)
      )
      assertEquals(
        unmatchedAuthorships.size.toLong,
        outcomeCounts.getOrElse("UNMATCHED_RAW_STRING_ONLY", 0L)
      )
      // ResearcherUnresolvedRows stays a ROW count
      assertEquals(counter("ResearcherUnresolvedRows"), Vector(unresolvedRows))
    }
  }
