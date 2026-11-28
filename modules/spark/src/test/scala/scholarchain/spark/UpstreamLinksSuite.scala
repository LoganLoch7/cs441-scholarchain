package scholarchain.spark

import org.apache.spark.sql.functions.col

import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.spark.io.UpstreamFrames
import scholarchain.spark.jobs.{Canonical, Enrichment, Upstream}
import scholarchain.spark.output.{Tables, Validation}
import scholarchain.spark.schema.SparkSchemas

/** Consumers of the ER projection (`--er-link-run`, core SPEC-P6-UPSTREAM-LINKS) over the SYNTHETIC
  * fixture U1 (expected values derived by hand in U1's doc and checked against the core oracle):
  * decision links through source-ref-membership-v1, authorship-affiliation-v1, and outputs
  * unchanged without the projection.
  */
class UpstreamLinksSuite extends SparkSuite:
  private lazy val ctx = Params.ctx(Params.params(cap = 10), pairs = Vector((F1.R(4), F1.R(7))))
  private lazy val plain = U1.fixture.frames
  private lazy val withLinks = plain.copy(upstream = Some(U1.frames()))

  private def roles(c: Canonical.Result): Set[(String, String, String)] =
    c.tables(Tables.MentionDecisionLinkT.name)
      .select("mentionId", "counterpartId", "linkRole")
      .collect()
      .toSet
      .map(r => (r.getString(0), r.getString(1), r.getString(2)))

  private def counter(cs: Vector[(String, Long)], name: String): Long =
    cs.find(_._1 == name).getOrElse(fail(s"counter $name missing: ${cs.map(_._1)}"))._2

  test(
    "decision links: membership makes JOINED only for the same researcher; different researcher, " +
      "unresolved and CONFLICT counterparts as the core oracle; every CounterpartOutcome counted"
  ) {
    val c = Canonical.run(ctx, withLinks)
    val got = roles(c)
    // hand-derived (U1 doc)
    assert(got.contains((U1.m(1, 1), U1.author(U1.W1, 1), "JOINED")), got)
    assert(got.contains((U1.m(5, 1), U1.PersonRef, "JOINED")), got)
    assert(
      got.contains((U1.m(8, 1), U1.author(U1.W8, 1), "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE")),
      got
    )
    assert(got.contains((U1.m(8, 2), U1.author(U1.W8, 2), "CONFLICTING")), got)
    assert(!got.exists(t => t._1 == U1.m(4, 1) && t._2 == U1.author(U1.Cr, 1)), got)
    // core oracle: CounterpartLookup.of over (RESOLVED mention owner, membership index, issued)
    val fx = U1.fixture
    val issued = fx.researchers.map(_.id).toSet
    val members = CounterpartLookup.membershipIndex(U1.memberships).fold(e => fail(e), identity)
    val lookup = CounterpartLookup.of(
      m => fx.owner(m.value).map(r => ResearcherId.parse(r).toOption.get),
      ref => members.get(ref.value),
      id => issued(id.value)
    )
    val viewed = fx.decisions.flatMap { (s, t, o) =>
      Vector((s, t), (t, s)).flatMap { (endpoint, counterpart) =>
        fx.owner(endpoint).map { owner =>
          val res = MentionDecisionLink.resolveCounterpart(counterpart, lookup)
          val outcome = MatchOutcome.valueOf(o)
          val mr = ResearcherId.parse(owner).toOption.get
          (endpoint, counterpart, CounterpartLookup.outcome(outcome, mr, res))
        }
      }
    }
    val expectedRows = viewed.flatMap((e, cp, o) => o.linkRole.map(r => (e, cp, r.toString))).toSet
    assertEquals(got, expectedRows)
    val expectedCounts =
      CounterpartOutcome.values.toVector.map(o => o.counter -> viewed.count(_._3 == o).toLong)
    expectedCounts.foreach((name, n) => assertEquals(counter(c.counters, name), n, name))
    // hand-derived totals (U1 doc): 5 JOINED, 2 unresolved, 2 CONFLICTING, 3 different
    // researcher, 1 REJECTED, 0 invalid
    assertEquals(
      expectedCounts.map(_._2),
      Vector(5L, 2L, 2L, 3L, 1L, 0L),
      CounterpartOutcome.values.toVector.map(_.counter).toString
    )
    // matchDecisionCount counts JOINED only
    assertEquals(counter(c.counters, "matchDecisionLinksJoined"), 5L)
    val mdc = c
      .tables(Tables.MentionResolutionT.name)
      .select("mentionId", "matchDecisionCount")
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap
    assertEquals(mdc(U1.m(1, 1)), 1L) // JOINED via membership; the R1 vs R2 decision is not
    assertEquals(mdc(U1.m(5, 1)), 1L)
    assertEquals(mdc(U1.m(4, 1)), 0L) // a different researcher never joins
    assertEquals(mdc(U1.m(8, 2)), 0L) // CONFLICTING never counts
  }

  test("without the projection: the earlier lookup, no CounterpartOutcome counters") {
    val c = Canonical.run(ctx, plain)
    val got = roles(c)
    assert(
      got.contains((U1.m(1, 1), U1.author(U1.W1, 1), "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE")),
      got
    )
    assert(
      got.contains((U1.m(4, 1), U1.author(U1.Cr, 1), "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"))
    )
    assert(got.contains((U1.m(5, 1), U1.PersonRef, "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE")))
    assertEquals(counter(c.counters, "matchDecisionLinksJoined"), 3L)
    assert(!c.counters.exists(_._1.startsWith("decisionLink")), c.counters.map(_._1))
  }

  test(
    "authorship-affiliation-v1: ROR and OpenAlex identifiers only, raw string never name-matched, " +
      "ACCEPTED links only, researcher only through membership; every AffiliationOutcome counted"
  ) {
    val c = Canonical.run(ctx, withLinks)
    val e = Enrichment.run(ctx, withLinks, c)
    val institutions = e.tables(Tables.InstitutionT.name)
    val res = Upstream.affiliations(ctx, withLinks, withLinks.upstream.get, institutions)
    val rows = res.table.collect().toVector
    def byPos(p: Int) = rows.filter(_.getAs[Int]("position") == p)
    val ror1 = ReferenceEntityIds.rorInstitution(F1.Ror).toOption.get.value
    val ror2 = ReferenceEntityIds.rorInstitution(F1.OtherRor).toOption.get.value
    // #1 matched by the OpenAlex ID through the institution record's ROR; researcher R1
    assertEquals(byPos(1).map(_.getAs[String]("institutionId")), Vector(ror1))
    assertEquals(byPos(1).map(_.getAs[String]("institutionScheme")), Vector("ROR"))
    assertEquals(byPos(1).map(_.getAs[String]("researcherId")), Vector(F1.R(1)))
    // #2 matched by ROR; no membership: researcher fields absent
    assertEquals(byPos(2).map(_.getAs[String]("institutionId")), Vector(ror2))
    assertEquals(byPos(2).map(_.getAs[String]("researcherId")), Vector(null))
    assertEquals(byPos(2).map(_.getAs[String]("membershipId")), Vector(null))
    // #3 OpenAlex ID without a ROR; a CONFLICT researcher keeps its status
    assertEquals(byPos(3).map(_.getAs[String]("institutionId")), Vector("institution:openalex:I2"))
    assertEquals(byPos(3).map(_.getAs[String]("institutionScheme")), Vector("OPENALEX"))
    assertEquals(byPos(3).map(_.getAs[String]("researcherIdentityStatus")), Vector("CONFLICT"))
    // #4 the raw string equals the institution node's name and stays UNMATCHED
    assert(
      institutions.where(col("name") === "Institution 1").count() == 1L,
      "the raw string equals an institution name"
    )
    assertEquals(
      byPos(4).map(r =>
        (
          r.getAs[String]("targetStatus"),
          r.getAs[String]("institutionId"),
          r.getAs[String]("rawAffiliation")
        )
      ),
      Vector(("UNMATCHED_RAW_STRING_ONLY", null, "Institution 1"))
    )
    // #5 no data: no row; #6 two identifiers of one institution: one row, raw string not emitted
    assertEquals(byPos(5), Vector.empty)
    assertEquals(byPos(6).map(_.getAs[String]("institutionId")), Vector(ror1))
    assertEquals(byPos(6).map(_.getAs[String]("rawAffiliation")), Vector(null))
    // only the ACCEPTED-cluster link produced rows; evidence basis and work
    assertEquals(rows.map(_.getAs[String]("sourceWorkId")).toSet, Set(U1.W1.value))
    assert(rows.forall(_.getAs[String]("evidenceBasis") == "OPENALEX_AUTHORSHIP"))
    assert(rows.forall(_.getAs[String]("workId") == Ids.work(1)))
    // core oracle: targetsFor / build over the linked ACCEPTED source work
    val link = U1.workLinks.head
    val members = U1.memberships.map(m => m.ref.value -> m).toMap
    val rorOf = Map("I1" -> F1.Ror)
    val sw = U1.sourceWorks.head
    val expectedIds = sw.authors.flatMap { a =>
      val ref = SourceRefs.author(sw.sourceRecordId, a.position).toOption.get.value
      AuthorshipAffiliation
        .targetsFor(a, rorOf.get)
        .targets
        .map(t =>
          AuthorshipAffiliationId
            .of(link.workId, StableRef.parse(ref).toOption.get, t.key, Versions.EnrichmentPolicy)
            .value ->
            members.get(ref).map(_.researcherId.value).orNull
        )
    }.toSet
    assertEquals(
      rows.map(r => r.getAs[String]("affiliationId") -> r.getAs[String]("researcherId")).toSet,
      expectedIds
    )
    // every row passes core validation (logical content)
    val check = Validation.check(
      SparkSchemas.conform(res.table, Tables.AuthorshipAffiliationT.struct),
      Tables.AuthorshipAffiliationT
    )
    assertEquals((check.rows, check.rejected), (5L, 0L), check.rejectSamples)
    // counters (U1 doc)
    val cs = res.counters
    Vector(
      AffiliationOutcome.MATCHED_BY_IDENTIFIER -> 4L,
      AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY -> 1L,
      AffiliationOutcome.NO_AFFILIATION_DATA -> 1L,
      AffiliationOutcome.SOURCE_WORK_NOT_LINKED -> 2L,
      AffiliationOutcome.SOURCE_WORK_LINK_NOT_ACCEPTED -> 1L
    ).foreach((o, n) => assertEquals(counter(cs, o.counter), n, o.counter))
    assertEquals(counter(cs, AffiliationOutcome.ResearcherUnresolvedRowsCounter), 3L)
    assertEquals(counter(cs, "authorshipAffiliationRows"), 5L)
    assertEquals(counter(cs, "authorshipAffiliationAuthorships"), 9L)
    assertEquals(counter(cs, "authorshipAffiliationTargetsWithoutInstitutionNode"), 2L)
    assertEquals(counter(cs, "authorshipAffiliationSkippedIdentifiers"), 0L)
    assertEquals(counter(cs, "upstreamWorkLinksClusterAccepted"), 1L)
    // AFFILIATED_WITH (ORCID employment) is unchanged by the projection
    val plainE = Enrichment.run(ctx, plain, Canonical.run(ctx, plain))
    assertEquals(
      e.tables(Tables.AffiliatedWithT.name).select("edgeId").collect().toSet,
      plainE.tables(Tables.AffiliatedWithT.name).select("edgeId").collect().toSet
    )
  }

  test(
    "outputs: without the projection every table is as before; empty projection frames change " +
      "nothing; the projection changes only the decision-link tables and adds " +
      "authorship_affiliation"
  ) {
    def digests(out: Pipeline.Output): Map[String, String] =
      out.tables.map { (name, df) =>
        val spec = Tables.byName(name)
        val c = Validation.check(SparkSchemas.conform(df, spec.struct), spec)
        assertEquals(c.rejected, 0L, s"$name: ${c.rejectSamples}")
        name -> c.logicalContentDigest
      }
    val none = Pipeline.run(ctx, plain)
    val dNone = digests(none)
    assertEquals(
      dNone.keySet,
      (Tables.all.map(_.name).toSet - "integrity_violation" - "stage_count")
    )
    val empty =
      Pipeline.run(ctx, plain.copy(upstream = Some(U1.frames(Vector(), Vector(), Vector()))))
    val dEmpty = digests(empty)
    assertEquals(dEmpty - Tables.AuthorshipAffiliationT.name, dNone)
    def existing(o: Pipeline.Output) =
      o.stageCounts
        .filterNot(s =>
          s.counter.startsWith("decisionLink") || s.counter.startsWith("authorshipAffiliation") ||
            s.counter.startsWith("upstream")
        )
        .map(s => (s.stage, s.counter, s.windowKey.map(_.value), s.value))
    assertEquals(existing(empty), existing(none))
    assert(!none.stageCounts.exists(_.counter.startsWith("decisionLink")))
    val full = Pipeline.run(ctx, withLinks)
    val dFull = digests(full)
    val changed = dNone.keySet.filter(t => dFull(t) != dNone(t))
    assertEquals(
      changed,
      Set(
        Tables.MentionDecisionLinkT.name,
        Tables.MentionResolutionT.name,
        Tables.AuthoredEdgeT.name
      )
    )
    assert(dFull.contains(Tables.AuthorshipAffiliationT.name))
    // no integrity violation (authorship_affiliation references included)
    assertEquals(full.violations.count(), 0L)
  }

  test(
    "review round 7, finding 1: projection rows whose provenance.runId is another export run of " +
      "the same ER parents are counted input defects; the unmixed export has none"
  ) {
    def defects(u: UpstreamFrames, exportRun: String = U1.ErLinkRun) =
      Upstream.inputDefects(
        plain.copy(upstream = Some(u)),
        E2EInputs.ErResearcher,
        E2EInputs.ErWork,
        exportRun
      )
    // unmixed: every row produced by the export run that contains it
    assertEquals(defects(U1.frames()), Vector.empty)
    // mixed: one work-link row and two membership rows from the other export (same ER runs, same
    // decisions and identities; only provenance.runId differs)
    val mixed = U1.frames(
      links = U1.workLinks.head +: U1.workLinks.tail.map(U1.producedBy(_, U1.OtherErLinkRun)),
      members = U1.memberships.take(3) ++
        U1.memberships.drop(3).map(U1.producedBy(_, U1.OtherErLinkRun))
    )
    def foreign(links: Int, members: Int) = Vector(
      s"${Upstream.ForeignWorkLinkRowsDefect}: $links",
      s"${Upstream.ForeignMembershipRowsDefect}: $members"
    )
    assertEquals(defects(mixed), foreign(1, 2))
    // the other export, read as itself, is unmixed only when ALL its rows name it
    val other = U1.frames(
      links = U1.workLinks.map(U1.producedBy(_, U1.OtherErLinkRun)),
      members = U1.memberships.map(U1.producedBy(_, U1.OtherErLinkRun))
    )
    assertEquals(defects(other, U1.OtherErLinkRun), Vector.empty)
    assertEquals(defects(other), foreign(2, 5))
  }
