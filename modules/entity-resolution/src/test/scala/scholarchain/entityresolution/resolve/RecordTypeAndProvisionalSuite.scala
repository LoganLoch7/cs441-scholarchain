package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.CandidateEntityKind.WORK
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.model.DblpRecordType
import scholarchain.entityresolution.eval.ErRun
import scholarchain.entityresolution.resolve.ErFixtures.*

/** ER-8 (p0r7, SPEC.md sections 26.3 and 26.5):
  *   - DBLP `inproceedings` versus `article` ALONE never establishes distinct publication versions,
  *     on any path (exact-ID, deterministic, probabilistic, LLM band) or in clustering;
  *   - m3: the provisional year-and-venue decisions record no "work-version" rule string; the
  *     established publication-type paths keep theirs; evaluation recognises both as
  *     rule-forbids-accept.
  */
class RecordTypeAndProvisionalSuite extends munit.FunSuite:
  private val authors = Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
  private val title = "Streaming Graph Sketches."
  private val conf = "conf/fix/R1"
  private val jour = "journals/fix/R2"
  private val pair = s"dblp:$conf" -> s"dblp:$jour"
  private val types = Map(
    s"dblp:$conf" -> DblpRecordType.INPROCEEDINGS,
    s"dblp:$jour" -> DblpRecordType.ARTICLE
  )
  private val acceptAll = workPolicy.copy(accept = 0.0, reject = 0.0, llmMin = 0.0, llmMax = 0.0)
  private val bandAll = workPolicy.copy(accept = 1.0, reject = 0.0, llmMin = 0.0, llmMax = 1.0)

  private def data(a: scholarchain.core.model.WorkRecord, b: scholarchain.core.model.WorkRecord) =
    Data(Vector(a, b), candidatePairs = Vector(pair), recordTypes = types)

  private def noVersionRule(d: Decided): Unit =
    assert(!d.decision.reasonCodes.exists(_.startsWith("WORK_VERSION")), d.decision.reasonCodes)
    assert(!d.decision.rulesFired.exists(_.contains("work-version")), d.decision.rulesFired)
    assertNotEquals(d.decision.decision, MatchOutcome.REJECTED)

  test("ER-8: the two records are classified published / published (record type only)") {
    val v = verified(data(work(conf, title, None, authors), work(jour, title, None, authors)))
    val a = v.sigs(pair._1)
    val b = v.sigs(pair._2)
    val none = SideIds(Map.empty, Vector.empty)
    val ta = WorkVersions.publicationType(a, none, v.recordOf(a))
    val tb = WorkVersions.publicationType(b, none, v.recordOf(b))
    assertEquals(ta.publishedRecord, Vector("dblp-record-type:inproceedings"))
    assertEquals(tb.publishedRecord, Vector("dblp-record-type:article"))
    assertEquals(ta.established, Some("published"))
    assertEquals(tb.established, Some("published"))
    val f = Map("title.tokenJaccard" -> 1.0, "year.absDiff" -> 0.0, "venue.tokenJaccard" -> 0.0)
    assertEquals(
      WorkVersions.of(a, b, none, none, f, false, v.recordOf(a), v.recordOf(b)).level,
      VersionLevel.NONE
    )
  }

  test("ER-8: inproceedings vs article alone is never DISTINCT on any path") {
    // DETERMINISTIC: same title, year and author list, no identifier
    val det = byRefs(
      decide(data(work(conf, title, None, authors), work(jour, title, None, authors)), ctx(WORK)),
      pair._1,
      pair._2
    )
    assertEquals(det.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, det.decision.rulesFired)
    assertEquals(det.decision.decision, MatchOutcome.ACCEPTED)
    noVersionRule(det)
    // EXACT_ID: both records carry one DOI (one ID on two DBLP records: a DUPLICATE group, so
    // the exact-ID guard keeps it UNRESOLVED; never REJECTED as a version)
    val ex = byRefs(
      decide(
        data(
          work(conf, title, Some("10.1000/rt1"), authors),
          work(jour, title, Some("10.1000/rt1"), authors)
        ),
        ctx(WORK)
      ),
      pair._1,
      pair._2
    )
    assertEquals(ex.path, MatchPath.EXACT_ID)
    assert(ex.decision.reasonCodes.contains("DOI_MATCH"), ex.decision.reasonCodes)
    assertEquals(ex.decision.decision, MatchOutcome.UNRESOLVED, ex.decision.rulesFired)
    assert(ex.decision.reasonCodes.contains("ID_GROUP_DUPLICATE"), ex.decision.reasonCodes)
    noVersionRule(ex)
    // PROBABILISTIC: another title (no deterministic rule) under an accept-all band: ACCEPTED
    val other = "Streaming Graph Sketches for Dynamic Streams."
    val pr = byRefs(
      decide(
        data(work(conf, title, None, authors), work(jour, other, None, authors)),
        ctx(WORK, Some(acceptAll))
      ),
      pair._1,
      pair._2
    )
    assertEquals(pr.path, MatchPath.PROBABILISTIC)
    assertEquals(pr.decision.decision, MatchOutcome.ACCEPTED)
    noVersionRule(pr)
    // LLM band: the pair IS sent (no version evidence keeps it out); the double accepts
    val calls = Doubles.output(i =>
      Doubles.valid(i, cited = "[\"sideA.workTitle\"]", codes = "[\"TITLE_VARIANT\"]")
    )
    val llm = byRefs(
      decide(
        data(work(conf, title, None, authors), work(jour, other, None, authors)),
        ctx(WORK, Some(bandAll), calls)
      ),
      pair._1,
      pair._2
    )
    assertEquals(calls.calls, 1)
    assertEquals(llm.path, MatchPath.LLM_ADJUDICATED)
    noVersionRule(llm)
  }

  test("ER-8: in clustering, record type alone is no C5 case; two DBLP works never merge") {
    val v = verified(data(work(conf, title, None, authors), work(jour, title, None, authors)))
    val d = fake(
      v,
      pair._1,
      pair._2,
      MatchOutcome.ACCEPTED,
      MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
      0.98,
      workPolicy
    )
    val cr = Clustering.works(v, ctx(WORK), Vector(d))
    assertEquals(
      cr.violations.map(_.constraint),
      Vector(ClusterConstraint.DBLP_DUPLICATE_CANDIDATE)
    )
    assert(!cr.clusters.exists(c => c.contains(pair._1) && c.contains(pair._2)), cr.clusters)
  }

  // ------------------------------------------------------------------ m3

  test("ER-8 m3: provisional year-and-venue decisions record no work-version rule string") {
    val dblp = work("conf/fix/V3", title, None, authors, year = 2022)
    val oa = oaWork("W1000000085", "Streaming Graph Sketches", None, authors)
    val p = "dblp:conf/fix/V3" -> "openalex:W1000000085"
    val dat = Data(Vector(dblp), Vector(oa), candidatePairs = Vector(p))
    // the LLM band path: never sent, named provisional
    val calls = Doubles.output(Doubles.valid(_))
    val band = byRefs(decide(dat, ctx(WORK, Some(bandAll), calls)), p._1, p._2)
    assertEquals(calls.calls, 0)
    assertEquals(band.decision.decision, MatchOutcome.UNRESOLVED)
    assert(band.decision.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"))
    assert(band.decision.rulesFired.contains("llm:not-sent:work-provisional"))
    assert(!band.decision.rulesFired.exists(_.contains("work-version")), band.decision.rulesFired)
    // the LLM override (defense in depth) with provisional evidence, on a band pair that has no
    // version evidence of its own (so it reaches the adjudicator)
    val v = verified(
      Data(
        Vector(work("conf/fix/L1", title, None, authors)),
        Vector(oaWork("W1000000088", "Streaming Graph Sketching", None, authors)),
        candidatePairs = Vector("dblp:conf/fix/L1" -> "openalex:W1000000088")
      )
    )
    val accept = Doubles.output(i =>
      Doubles.valid(i, cited = "[\"sideA.workTitle\"]", codes = "[\"TITLE_VARIANT\"]")
    )
    val c = ctx(WORK, Some(bandAll), accept)
    val pi = Resolver.pairs(v, WORK).head
    val control = Resolver.decideWithVersion(v, c, pi, VersionEvidence.Absent)
    assertEquals(control.decision.decision, MatchOutcome.ACCEPTED, "control: the double accepts")
    val ve = VersionEvidence(VersionLevel.YEAR_AND_VENUE, "year-and-venue-disagree")
    val o = Resolver.decideWithVersion(v, c, pi, ve)
    assertEquals(o.decision.decision, MatchOutcome.UNRESOLVED)
    assert(o.decision.rulesFired.contains("guard.work-provisional:llm-accept-overridden"))
    assert(!o.decision.rulesFired.exists(_.contains("work-version")), o.decision.rulesFired)
    assert(!o.decision.reasonCodes.exists(_.contains("VERSION")), o.decision.reasonCodes)
    // evaluation recognises both as rule-forbids-accept
    Vector(band, o).foreach(d => assert(right(ErRun.parse(d.decision)).acceptBlocked, d.decision))
    // the established publication-type paths keep their names
    val possible = Resolver.decideWithVersion(v, c, pi, VersionEvidence(VersionLevel.POSSIBLE, "x"))
    assert(possible.decision.rulesFired.contains("guard.work-version:llm-accept-overridden"))
    assert(right(ErRun.parse(possible.decision)).acceptBlocked)
    assertEquals(ve.notSentRule, "llm:not-sent:work-provisional")
    assertEquals(
      VersionEvidence(VersionLevel.DISTINCT, "x").notSentRule,
      "llm:not-sent:work-version"
    )
    assertEquals(
      VersionEvidence(VersionLevel.POSSIBLE, "x").notSentRule,
      "llm:not-sent:work-version"
    )
  }

  private def right[A](e: Either[?, A]): A = e match
    case Right(a) => a
    case Left(x)  => fail(s"unexpected Left: $x")
