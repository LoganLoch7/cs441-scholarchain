package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.CandidateEntityKind.WORK
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome}
import scholarchain.core.model.SourceWork
import scholarchain.core.validation.SourceYear
import scholarchain.entityresolution.resolve.ErFixtures.*
import scholarchain.entityresolution.review.ReviewFixtures

/** Work-version semantics v1 (p0r3, SPEC.md section 24.3) on synthetic decisions (tests only). */
class WorkVersionSuite extends munit.FunSuite:
  private val authors = Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
  private val title = "Streaming Graph Sketches."

  private def withArxiv(w: SourceWork, raw: String): SourceWork =
    w.copy(externalIds =
      w.externalIds :+ ReviewFixtures.ext(IdentifierScheme.ARXIV, raw, w.provenance)
    )

  private def decideOne(d: Data, x: String, y: String): Decided =
    byRefs(decide(d, ctx(WORK)), x, y)

  test("DISTINCT: an arXiv preprint and its published article are never ACCEPTED (exact-ID too)") {
    val corr =
      work("journals/corr/abs-2301-00001", title, Some("10.48550/arXiv.2301.00001"), authors)
    val pub = withArxiv(
      oaWork("W1000000081", "Streaming Graph Sketches", Some("10.1000/pub81"), authors),
      "2301.00001v2"
    )
    val data = Data(
      Vector(corr),
      Vector(pub),
      candidatePairs = Vector("dblp:journals/corr/abs-2301-00001" -> "openalex:W1000000081")
    )
    val d = decideOne(data, "dblp:journals/corr/abs-2301-00001", "openalex:W1000000081")
    assert(d.ids.matches.contains(ErScheme.ARXIV), d.ids)
    assertEquals(d.path, MatchPath.EXACT_ID)
    assertEquals(d.decision.decision, MatchOutcome.REJECTED)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
    assert(d.decision.reasonCodes.contains("ARXIV_MATCH"), "the shared identifier stays recorded")
    assert(
      d.decision.rulesFired.contains(
        "guard.work-version:distinct:preprint-vs-publisher-doi:title-similar"
      ),
      d.decision.rulesFired
    )
    // a preprint-server DOI is a preprint identifier too (p0r6: on a source work; a DBLP
    // inproceedings record whose only DOI is a preprint DOI is MIXED evidence, tested below)
    val pub2 = work("conf/fix/B1", title, Some("10.1000/pub82"), authors)
    val bio =
      oaWork("W1000000082", "Streaming Graph Sketches", Some("10.1101/2023.01.01.1"), authors)
    val d2 = decideOne(
      Data(
        Vector(pub2),
        Vector(bio),
        candidatePairs = Vector("dblp:conf/fix/B1" -> "openalex:W1000000082")
      ),
      "dblp:conf/fix/B1",
      "openalex:W1000000082"
    )
    // ER-5b (SPEC 24.3): a preprint-server DOI against a publisher DOI is version evidence,
    // not an authoritative DOI conflict: REJECTED as distinct
    assertEquals(d2.decision.decision, MatchOutcome.REJECTED, d2.decision.rulesFired)
    assert(d2.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d2.decision.reasonCodes)
    assert(!d2.decision.reasonCodes.contains("DOI_CONFLICT"), d2.decision.reasonCodes)
    assert(d2.decision.rulesFired.contains("exact-id.DOI.preprint-vs-publisher:version-evidence"))
    assert(!d2.decision.rulesFired.contains("exact-id.DOI.conflict"))
  }

  test("ER-6: a preprint-server DOI vs a publisher DOI is DISTINCT at any title; two publishers") {
    val authorsOf = authors
    // p0r5: dissimilar titles still give two distinct publication objects: REJECTED, not CONFLICT
    val pub = work("conf/fix/B2", "Protein Folding at Scale.", Some("10.1000/pub92"), authorsOf)
    val bio =
      oaWork("W1000000092", "Streaming Graph Sketches", Some("10.1101/2023.02.02.1"), authorsOf)
    val d = decideOne(
      Data(
        Vector(pub),
        Vector(bio),
        candidatePairs = Vector("dblp:conf/fix/B2" -> "openalex:W1000000092")
      ),
      "dblp:conf/fix/B2",
      "openalex:W1000000092"
    )
    assertEquals(d.decision.decision, MatchOutcome.REJECTED)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
    assert(!d.decision.reasonCodes.contains("DOI_CONFLICT"))
    assert(d.decision.rulesFired.exists(_.endsWith("preprint-vs-publisher-doi:title-dissimilar")))
    // two different PUBLISHER DOIs stay an authoritative CONFLICT
    val conf = work("conf/fix/B3", "Protein Folding at Scale.", Some("10.1000/b3"), authorsOf)
    val jour = oaWork("W1000000093", "Streaming Graph Sketches", Some("10.1000/pub93"), authorsOf)
    val c = decideOne(
      Data(
        Vector(conf),
        Vector(jour),
        candidatePairs = Vector("dblp:conf/fix/B3" -> "openalex:W1000000093")
      ),
      "dblp:conf/fix/B3",
      "openalex:W1000000093"
    )
    assertEquals(c.decision.decision, MatchOutcome.CONFLICT)
    assert(c.decision.reasonCodes.contains("DOI_CONFLICT"))
    // a preprint side that ALSO carries a publisher DOI is published: two publisher DOIs conflict
    val both = SideIds(
      Map(ErScheme.DOI -> Vector("10.1000/x", "10.1101/2023.1")),
      Vector.empty
    )
    val pubOnly = SideIds(Map(ErScheme.DOI -> Vector("10.1000/y")), Vector.empty)
    val preOnly = SideIds(Map(ErScheme.DOI -> Vector("10.1101/2023.1")), Vector.empty)
    assert(!WorkVersions.doiDisjointnessIsVersion(both, pubOnly))
    assert(!WorkVersions.doiDisjointnessIsVersion(pubOnly, pubOnly))
    assert(WorkVersions.doiDisjointnessIsVersion(preOnly, pubOnly))
    assert(WorkVersions.doiDisjointnessIsVersion(pubOnly, preOnly))
    assert(!WorkVersions.doiDisjointnessIsVersion(preOnly, preOnly), "two preprint DOIs")
  }

  test("conference vs journal with distinct publisher DOIs stays an authoritative CONFLICT") {
    val conf = work("conf/fix/C1", title, Some("10.1000/conf1"), authors)
    val jour = oaWork("W1000000083", "Streaming Graph Sketches", Some("10.1000/jour1"), authors)
    val d = decideOne(
      Data(
        Vector(conf),
        Vector(jour),
        candidatePairs = Vector("dblp:conf/fix/C1" -> "openalex:W1000000083")
      ),
      "dblp:conf/fix/C1",
      "openalex:W1000000083"
    )
    assertEquals(d.decision.decision, MatchOutcome.CONFLICT)
    assert(d.decision.reasonCodes.contains("DOI_CONFLICT"))
    assert(!d.decision.reasonCodes.exists(_.startsWith("WORK_VERSION")))
  }

  test("ER-7 gap 1: a DBLP CoRR record without identifiers vs a publisher DOI is DISTINCT") {
    // p0r5: only POSSIBLE (UNRESOLVED) and only with a highly similar title; p0r6: the DBLP record
    // classification is established preprint evidence, so the pair is REJECTED as distinct
    val corr = work("journals/corr/abs-2302-00002", title, None, authors)
    val pub = oaWork("W1000000084", "Streaming Graph Sketches", Some("10.1000/pub84"), authors)
    val d = decideOne(
      Data(
        Vector(corr),
        Vector(pub),
        candidatePairs = Vector("dblp:journals/corr/abs-2302-00002" -> "openalex:W1000000084")
      ),
      "dblp:journals/corr/abs-2302-00002",
      "openalex:W1000000084"
    )
    assertEquals(d.decision.decision, MatchOutcome.REJECTED, d.decision.rulesFired)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
    assert(!d.decision.reasonCodes.contains("DET_TITLE_YEAR_AUTHORS"), "accept codes are dropped")
    assert(
      d.decision.rulesFired.contains(
        "guard.work-version:distinct:preprint-record-vs-publisher-doi:title-similar"
      ),
      d.decision.rulesFired
    )
    assert(
      d.decision.rulesFired.exists(r =>
        r.startsWith("publication-type:a:preprint[") && r.contains("dblp-corr-key")
      ),
      d.decision.rulesFired
    )
  }

  test("POSSIBLE: a preprint venue label (no identifier, no record class) is never ACCEPTED") {
    val dblp = work("conf/fix/V1", title, Some("10.1000/v1"), authors)
    val oa = oaWork("W1000000080", "Streaming Graph Sketches", None, authors)
      .copy(venueText = Some("arXiv (Cornell University)"))
    val pair = "dblp:conf/fix/V1" -> "openalex:W1000000080"
    val d =
      decideOne(Data(Vector(dblp), Vector(oa), candidatePairs = Vector(pair)), pair._1, pair._2)
    assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED, d.decision.rulesFired)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_POSSIBLE"), d.decision.reasonCodes)
    assert(d.decision.rulesFired.exists(_.contains("venue-label:preprint")), d.decision.rulesFired)
  }

  test("ER-7: year AND venue disagreement is the named provisional rule, not version identity") {
    val dblp = work("conf/fix/V3", title, None, authors, year = 2022)
    val oa = oaWork("W1000000085", "Streaming Graph Sketches", None, authors)
    val pair = Vector("dblp:conf/fix/V3" -> "openalex:W1000000085")
    val d = decideOne(Data(Vector(dblp), Vector(oa), candidatePairs = pair), pair(0)._1, pair(0)._2)
    assertEquals(d.features.get("year.absDiff"), Some(1.0))
    assert(d.features.get("venue.tokenJaccard").exists(_ < 0.1), d.features)
    assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
    assert(d.decision.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"), d.decision.reasonCodes)
    assert(!d.decision.reasonCodes.exists(_.startsWith("WORK_VERSION")), d.decision.reasonCodes)
    assert(
      d.decision.rulesFired.contains("guard.work-provisional:year-and-venue-disagree"),
      d.decision.rulesFired
    )
    assert(!d.decision.rulesFired.exists(_.startsWith("guard.work-version:")))
    // control: the same records with equal years differ only in venue formatting: one work
    val same = decideOne(
      Data(Vector(work("conf/fix/V3", title, None, authors)), Vector(oa), candidatePairs = pair),
      pair(0)._1,
      pair(0)._2
    )
    assertEquals(same.decision.decision, MatchOutcome.ACCEPTED)
    assert(!same.decision.reasonCodes.exists(_.startsWith("WORK_VERSION")))
    assert(!same.decision.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"))
  }

  test("one preprint: arXiv revisions of one base are ONE work; duplicate catalog records too") {
    val corr =
      work("journals/corr/abs-2301-00003", title, Some("10.48550/arXiv.2301.00003"), authors)
    val pre =
      withArxiv(oaWork("W1000000086", "Streaming Graph Sketches", None, authors), "2301.00003v3")
    val d = decideOne(
      Data(
        Vector(corr),
        Vector(pre),
        candidatePairs = Vector("dblp:journals/corr/abs-2301-00003" -> "openalex:W1000000086")
      ),
      "dblp:journals/corr/abs-2301-00003",
      "openalex:W1000000086"
    )
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    assert(d.decision.reasonCodes.contains("ARXIV_MATCH"))
    // one publisher DOI on two catalog records whose years differ (online vs issue year)
    val dblp = work("conf/fix/D4", title, Some("10.1000/d4"), authors)
    val oa = oaWork("W1000000087", "Streaming Graph Sketches", Some("10.1000/d4"), authors)
      .copy(year = Some(SourceYear("2024", Some(2024))))
    val e = decideOne(Data(Vector(dblp), Vector(oa)), "dblp:conf/fix/D4", "openalex:W1000000087")
    assertEquals(e.decision.decision, MatchOutcome.ACCEPTED)
    assertEquals(e.path, MatchPath.EXACT_ID)
  }

  test("an LLM accept for a version-evidenced pair is overridden (defense in depth)") {
    // two works without identifiers in the LLM band; the adjudicator double always accepts
    val a = work("conf/fix/L1", title, None, authors)
    val b = oaWork("W1000000088", "Streaming Graph Sketching", None, authors)
    val data = Data(
      Vector(a),
      Vector(b),
      candidatePairs = Vector("dblp:conf/fix/L1" -> "openalex:W1000000088")
    )
    val v = verified(data)
    val bandAll = workPolicy.copy(accept = 1.0, reject = 0.0, llmMin = 0.0, llmMax = 1.0)
    val accept = Doubles.output(i =>
      Doubles.valid(i, cited = "[\"sideA.workTitle\"]", codes = "[\"TITLE_VARIANT\"]")
    )
    val c = ctx(WORK, Some(bandAll), accept)
    val p = Resolver.pairs(v, WORK).find(_.pairId.value.nonEmpty).get
    val plain = Resolver.decideWithVersion(v, c, p, VersionEvidence.Absent)
    assertEquals(plain.decision.decision, MatchOutcome.ACCEPTED, "control: the double accepts")
    val possible = VersionEvidence(VersionLevel.POSSIBLE, "test")
    val o = Resolver.decideWithVersion(v, c, p, possible)
    assertEquals(o.decision.decision, MatchOutcome.UNRESOLVED)
    assert(o.decision.reasonCodes.contains("WORK_VERSION_POSSIBLE"), o.decision.reasonCodes)
    assert(!o.decision.reasonCodes.contains("LLM_ACCEPT"))
    assert(o.decision.rulesFired.contains("guard.work-version:llm-accept-overridden"))
    val distinct = VersionEvidence(VersionLevel.DISTINCT, "test")
    assertEquals(
      Resolver.decideWithVersion(v, c, p, distinct).decision.decision,
      MatchOutcome.REJECTED
    )
    // and the normal path never sends a version-evidenced pair: a CoRR-key preprint vs a DOI
    val corr = work("journals/corr/abs-2303-00004", title, None, authors)
    val pub = oaWork("W1000000089", "Streaming Graph Sketches", Some("10.1000/pub89"), authors)
    val calls = Doubles.output(Doubles.valid(_))
    val ds = decide(
      Data(
        Vector(corr),
        Vector(pub),
        candidatePairs = Vector("dblp:journals/corr/abs-2303-00004" -> "openalex:W1000000089")
      ),
      ctx(WORK, Some(bandAll), calls)
    )
    assertEquals(calls.calls, 0)
    assert(ds.forall(_.decision.decision != MatchOutcome.ACCEPTED))
  }

  test("missing evidence never establishes a version relationship") {
    val sig = (r: String) => verified(base).sigs(r)
    val a = sig("dblp:conf/fix/Example23a")
    val b = sig("openalex:W1000000001")
    val empty = SideIds(Map.empty, Vector.empty)
    assertEquals(WorkVersions.of(a, b, empty, empty, Map.empty, false), VersionEvidence.Absent)
    val ids = SideIds(Map(ErScheme.ARXIV -> Vector("2301.00001")), Vector.empty)
    val pubIds = SideIds(Map(ErScheme.DOI -> Vector("10.1000/x")), Vector.empty)
    // p0r5 (ER-6, M-1): identifier-type distinctness is DISTINCT in every title band
    Vector(
      Map.empty[String, Double] -> "title-absent",
      Map("title.tokenJaccard" -> 0.9) -> "title-similar",
      Map("title.tokenJaccard" -> 0.89) -> "title-dissimilar",
      Map("title.tokenJaccard" -> 0.0) -> "title-dissimilar"
    ).foreach { (f, band) =>
      val e = WorkVersions.of(a, b, ids, pubIds, f, true)
      assertEquals(e.level, VersionLevel.DISTINCT, f.toString)
      assertEquals(e.reason, s"preprint-vs-publisher-doi:$band")
      assertEquals(WorkVersions.of(a, b, pubIds, ids, f, true).level, VersionLevel.DISTINCT)
    }
    // the identifier-less partial rules keep the title condition
    val noIds = SideIds(Map.empty, Vector.empty)
    assertEquals(WorkVersions.of(a, b, noIds, noIds, Map.empty, false), VersionEvidence.Absent)
    // year difference alone, or venue difference alone, is not evidence
    val f = Map("title.tokenJaccard" -> 1.0, "year.absDiff" -> 3.0)
    assertEquals(WorkVersions.of(a, b, empty, empty, f, false).level, VersionLevel.NONE)
    val g = Map("title.tokenJaccard" -> 1.0, "venue.tokenJaccard" -> 0.0)
    assertEquals(WorkVersions.of(a, b, empty, empty, g, false).level, VersionLevel.NONE)
    assert(WorkVersions.isPreprintDoi("10.1101/2020.01.01.1"))
    assert(!WorkVersions.isPreprintDoi("10.1145/3580305.3599256"))
  }

  test(
    "ER-6 M-1: an arXiv-only preprint vs a publisher-DOI record sharing the arXiv ID, any title"
  ) {
    // title.tokenJaccard 0.75 (between the 0.5 title guard and 0.9): ACCEPTED as EXACT_ID before
    Vector(
      "W1000000094" -> "Streaming Graph Sketches for Dynamic Data",
      "W1000000095" -> "Streaming Graph Sketches Revisited"
    ).foreach { (wid, otherTitle) =>
      val corr =
        work("journals/corr/abs-2301-00005", title, Some("10.48550/arXiv.2301.00005"), authors)
      val pub =
        withArxiv(oaWork(wid, otherTitle, Some(s"10.1000/$wid"), authors), "2301.00005v2")
      val d = decideOne(
        Data(
          Vector(corr),
          Vector(pub),
          candidatePairs = Vector("dblp:journals/corr/abs-2301-00005" -> s"openalex:$wid")
        ),
        "dblp:journals/corr/abs-2301-00005",
        s"openalex:$wid"
      )
      val tj = d.features.get("title.tokenJaccard")
      assert(tj.exists(v => v >= 0.5 && v < 0.9), s"precondition: $tj")
      assert(d.ids.matches.contains(ErScheme.ARXIV))
      assertEquals(d.path, MatchPath.EXACT_ID)
      assertEquals(d.decision.decision, MatchOutcome.REJECTED, d.decision.rulesFired)
      assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"))
      assert(
        d.decision.rulesFired.contains(
          "guard.work-version:distinct:preprint-vs-publisher-doi:title-dissimilar"
        ),
        d.decision.rulesFired
      )
    }
  }

  test(
    "ER-6 M-1: an arXiv-only preprint vs a publisher-DOI record, no shared ID, is never ACCEPTED"
  ) {
    val corr =
      work("journals/corr/abs-2301-00006", title, Some("10.48550/arXiv.2301.00006"), authors)
    val pub =
      oaWork("W1000000096", "Streaming Graph Sketches Revisited", Some("10.1000/p96"), authors)
    val acceptAll = workPolicy.copy(accept = 0.0, reject = 0.0, llmMin = 0.0, llmMax = 0.0)
    val pair = "dblp:journals/corr/abs-2301-00006" -> "openalex:W1000000096"
    val ds = decide(
      Data(Vector(corr), Vector(pub), candidatePairs = Vector(pair)),
      ctx(WORK, Some(acceptAll))
    )
    val d = byRefs(ds, pair._1, pair._2)
    assert(d.ids.matches.isEmpty && d.ids.conflicts.isEmpty, d.ids)
    assertEquals(d.path, MatchPath.PROBABILISTIC)
    assertEquals(d.decision.decision, MatchOutcome.REJECTED, "an accept-all band never accepts it")
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"))
  }

  test("ER-6 m-6: C5 keeps a preprint-only and a publisher-DOI work out of one cluster") {
    // an identifier-less DBLP anchor ACCEPTED (synthetically) for both
    val anchor = work("conf/fix/A9", title, None, authors)
    val pre =
      withArxiv(oaWork("W1000000097", "Streaming Graph Sketches", None, authors), "2301.00007")
    val pub = oaWork("W1000000098", "Streaming Graph Sketches", Some("10.1000/p98"), authors)
    val v = verified(Data(Vector(anchor), Vector(pre, pub)))
    val ds = Vector(
      fake(
        v,
        "dblp:conf/fix/A9",
        "openalex:W1000000097",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.99,
        workPolicy
      ),
      fake(
        v,
        "dblp:conf/fix/A9",
        "openalex:W1000000098",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.98,
        workPolicy
      )
    )
    val sigs = v.in.signatures.map(_.value).filter(_.work.nonEmpty)
    val (clusters, applied, violations) = Clustering.cluster(WORK, sigs, ds, Vector.empty)
    assertEquals(applied.size, 1)
    assertEquals(
      violations.map(_.constraint),
      Vector(ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT)
    )
    assert(
      !clusters.exists(c =>
        c.contains("openalex:W1000000097") && c.contains("openalex:W1000000098")
      ),
      clusters
    )
    assertEquals(
      violations.head.conflictingRefs,
      Vector("openalex:W1000000097", "openalex:W1000000098")
    )
    // control: two published records (same DOI class) may share the anchor
    val pub2 = ReviewFixtures.crossrefWork(
      "10.1000/p98",
      "Streaming Graph Sketches",
      Vector("Ada" -> "Example", "Bob" -> "Sample")
    )
    val v2 = verified(Data(Vector(anchor), Vector(pub, pub2)))
    val ds2 = Vector(
      fake(
        v2,
        "dblp:conf/fix/A9",
        "openalex:W1000000098",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.99,
        workPolicy
      ),
      fake(
        v2,
        "dblp:conf/fix/A9",
        "crossref:10.1000/p98",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.98,
        workPolicy
      )
    )
    val sigs2 = v2.in.signatures.map(_.value).filter(_.work.nonEmpty)
    assertEquals(Clustering.cluster(WORK, sigs2, ds2, Vector.empty)._3, Vector.empty)
  }

  // ------------------------------------------------------------------ ER-7 (p0r6, SPEC 25.2)

  private def withOpenAlex(w: scholarchain.core.model.WorkRecord, wid: String) =
    w.copy(externalIds =
      w.externalIds :+ ReviewFixtures.ext(
        IdentifierScheme.OPENALEX,
        s"https://openalex.org/$wid",
        w.provenance,
        Some(scholarchain.core.id.OpenAlexKind.WORK)
      )
    )

  private val acceptAll = workPolicy.copy(accept = 0.0, reject = 0.0, llmMin = 0.0, llmMax = 0.0)
  private val bandAll = workPolicy.copy(accept = 1.0, reject = 0.0, llmMin = 0.0, llmMax = 1.0)

  test("ER-7 gap 1: record-level preprint evidence is DISTINCT on every path, at any title") {
    val corrRule =
      (band: String) => s"guard.work-version:distinct:preprint-record-vs-publisher-doi:$band"
    // DETERMINISTIC: exact title, year, author list (no identifier on the CoRR record)
    val corr = work("journals/corr/abs-2304-00001", title, None, authors)
    val cr = ReviewFixtures.crossrefWork(
      "10.1000/g1",
      "Streaming Graph Sketches",
      Vector("Ada" -> "Example", "Bob" -> "Sample")
    )
    val p1 = "dblp:journals/corr/abs-2304-00001" -> "crossref:10.1000/g1"
    val d1 = decideOne(Data(Vector(corr), Vector(cr), candidatePairs = Vector(p1)), p1._1, p1._2)
    assertEquals(d1.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, d1.decision.rulesFired)
    assertEquals(d1.decision.decision, MatchOutcome.REJECTED)
    assert(d1.decision.rulesFired.contains(corrRule("title-similar")), d1.decision.rulesFired)
    // PROBABILISTIC: a dissimilar title (p0r5 needed tokenJaccard >= 0.9) under an accept-all band
    val pub =
      oaWork("W1000000071", "Streaming Graph Sketches Revisited Again", Some("10.1000/g2"), authors)
    val p2 = "dblp:journals/corr/abs-2304-00001" -> "openalex:W1000000071"
    val d2 = byRefs(
      decide(
        Data(Vector(corr), Vector(pub), candidatePairs = Vector(p2)),
        ctx(WORK, Some(acceptAll))
      ),
      p2._1,
      p2._2
    )
    assert(d2.features.get("title.tokenJaccard").exists(_ < 0.9), d2.features)
    assertEquals(d2.path, MatchPath.PROBABILISTIC)
    assertEquals(d2.decision.decision, MatchOutcome.REJECTED, "an accept-all band never accepts it")
    assert(d2.decision.rulesFired.contains(corrRule("title-dissimilar")), d2.decision.rulesFired)
    // EXACT_ID: the CoRR record and the publisher-DOI record share an OpenAlex work ID
    val corrW =
      withOpenAlex(work("journals/corr/abs-2304-00003", title, None, authors), "W1000000073")
    val pubW = oaWork("W1000000073", "Streaming Graph Sketches", Some("10.1000/g3"), authors)
    val d3 = decideOne(
      Data(Vector(corrW), Vector(pubW)),
      "dblp:journals/corr/abs-2304-00003",
      "openalex:W1000000073"
    )
    assert(d3.ids.matches.contains(ErScheme.OPENALEX_WORK), d3.ids)
    assertEquals(d3.path, MatchPath.EXACT_ID)
    assertEquals(d3.decision.decision, MatchOutcome.REJECTED, d3.decision.rulesFired)
    assert(d3.decision.reasonCodes.contains("OPENALEX_WORK_MATCH"), "the shared ID stays recorded")
    // LLM band: an accept-all adjudicator is never consulted, the pair is REJECTED
    val calls = Doubles.output(Doubles.valid(_))
    val d4 = byRefs(
      decide(
        Data(Vector(corr), Vector(pub), candidatePairs = Vector(p2)),
        ctx(WORK, Some(bandAll), calls)
      ),
      p2._1,
      p2._2
    )
    assertEquals(calls.calls, 0)
    assertEquals(d4.decision.decision, MatchOutcome.REJECTED)
    // p0r7 (ER-8 m3): an established distinct-version path keeps its work-version name
    assert(d4.decision.rulesFired.contains("llm:not-sent:work-version"), d4.decision.rulesFired)
    // the DBLP sidecar classification (article in CoRR) is record evidence under any key
    val s = verified(Data(Vector(work("journals/fix/J1", title, None, authors)))).sigs(
      "dblp:journals/fix/J1"
    )
    val none = SideIds(Map.empty, Vector.empty)
    val corrSidecar =
      RecordEvidence(Some(scholarchain.core.model.DblpRecordType.ARTICLE), Some("CoRR"))
    assertEquals(
      WorkVersions.publicationType(s, none, corrSidecar).preprintRecord,
      Vector("dblp-corr-journal")
    )
    assertEquals(WorkVersions.publicationClass(s, none, corrSidecar), Some("preprint"))
    val journal = RecordEvidence(Some(scholarchain.core.model.DblpRecordType.ARTICLE), Some("TKDE"))
    assertEquals(WorkVersions.publicationClass(s, none, journal), Some("published"))
  }

  test("ER-7 gap 1: a DBLP inproceedings record vs an arXiv-only preprint is DISTINCT") {
    val conf = work("conf/fix/I1", title, None, authors)
    val pre =
      withArxiv(oaWork("W1000000074", "Streaming Graph Sketches", None, authors), "2304.00004")
    val d = decideOne(
      Data(
        Vector(conf),
        Vector(pre),
        candidatePairs = Vector("dblp:conf/fix/I1" -> "openalex:W1000000074")
      ),
      "dblp:conf/fix/I1",
      "openalex:W1000000074"
    )
    assertEquals(d.decision.decision, MatchOutcome.REJECTED, d.decision.rulesFired)
    assert(
      d.decision.rulesFired.contains(
        "guard.work-version:distinct:preprint-vs-published-record:title-similar"
      ),
      d.decision.rulesFired
    )
    // contradictory evidence: a DBLP inproceedings record whose only identifier is that arXiv ID
    // is MIXED: no class is established, so the shared arXiv ID is never accepted on it either
    // (UNRESOLVED, partial evidence), and it is not REJECTED as distinct
    val mixed = arxivDblp("conf/fix/I2", "2304.00005v1")
    val pre2 =
      withArxiv(oaWork("W1000000075", "Streaming Graph Sketches", None, authors), "2304.00005v2")
    val m = decideOne(
      Data(
        Vector(mixed),
        Vector(pre2),
        candidatePairs = Vector("dblp:conf/fix/I2" -> "openalex:W1000000075")
      ),
      "dblp:conf/fix/I2",
      "openalex:W1000000075"
    )
    assert(m.ids.matches.contains(ErScheme.ARXIV), m.ids)
    assertEquals(m.decision.decision, MatchOutcome.UNRESOLVED, m.decision.rulesFired)
    assert(m.decision.reasonCodes.contains("WORK_VERSION_POSSIBLE"), m.decision.reasonCodes)
    assert(
      m.decision.rulesFired.exists(_.startsWith("publication-type:a:mixed[")),
      m.decision.rulesFired
    )
  }

  private def arxivDblp(key: String, arxiv: String) =
    work(key, title, None, authors).copy(arxivId =
      Some(scholarchain.core.validation.SourceText(arxiv, Some(arxiv)))
    )

  test(
    "ER-7 gap 2: an arXiv record and a preprint-server-DOI record are never automatically apart"
  ) {
    // both are preprints: no version rule fires; the ordinary rules decide
    val corr =
      work("journals/corr/abs-2304-00006", title, Some("10.48550/arXiv.2304.00006"), authors)
    val bio =
      oaWork("W1000000076", "Streaming Graph Sketches", Some("10.1101/2023.04.06.1"), authors)
    val pair = "dblp:journals/corr/abs-2304-00006" -> "openalex:W1000000076"
    val d =
      decideOne(Data(Vector(corr), Vector(bio), candidatePairs = Vector(pair)), pair._1, pair._2)
    assert(!d.decision.reasonCodes.exists(_.startsWith("WORK_VERSION")), d.decision.reasonCodes)
    assert(d.ids.conflicts.isEmpty, "an arXiv ID and a preprint DOI never conflict")
    // ordinary rules: the deterministic bibliographic rule (same title, year, authors)
    assertEquals(d.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    // ... and never automatically one: with another title the score decides (here: not accepted)
    val bio2 =
      oaWork("W1000000077", "Protein Folding at Scale", Some("10.1101/2023.04.07.1"), authors)
    val pair2 = "dblp:journals/corr/abs-2304-00006" -> "openalex:W1000000077"
    val e = decideOne(
      Data(Vector(corr), Vector(bio2), candidatePairs = Vector(pair2)),
      pair2._1,
      pair2._2
    )
    assert(!e.decision.reasonCodes.exists(_.startsWith("WORK_VERSION")), e.decision.reasonCodes)
    assertNotEquals(e.decision.decision, MatchOutcome.ACCEPTED)
    // in clustering both are the preprint class: C5 never separates them
    val v = verified(Data(Vector(corr), Vector(bio)))
    assertEquals(
      WorkVersions.publicationClass(
        v.sigs(pair._1),
        SideIds.of(v.sigs(pair._1), Vector.empty),
        v.recordOf(v.sigs(pair._1))
      ),
      Some("preprint")
    )
    assertEquals(
      WorkVersions.publicationClass(v.sigs(pair._2), SideIds.of(v.sigs(pair._2), Vector.empty)),
      Some("preprint")
    )
  }

  test("ER-7 gap 1: C5 uses the record classes (also through a third record)") {
    // a DBLP CoRR anchor WITHOUT identifiers (preprint by record) and a publisher-DOI record
    val anchor = work("journals/corr/abs-2304-00008", title, None, authors)
    val pub = oaWork("W1000000078", "Streaming Graph Sketches", Some("10.1000/g8"), authors)
    val pre = oaWork("W1000000079", "Streaming Graph Sketches", None, authors)
    val v = verified(Data(Vector(anchor), Vector(pub, pre)))
    val ds = Vector(
      fake(
        v,
        "dblp:journals/corr/abs-2304-00008",
        "openalex:W1000000079",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.99,
        workPolicy
      ),
      fake(
        v,
        "dblp:journals/corr/abs-2304-00008",
        "openalex:W1000000078",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.98,
        workPolicy
      )
    )
    val sigs = v.in.signatures.map(_.value).filter(_.work.nonEmpty)
    val c5 = Vector(ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT)
    // p0r6: the CoRR key (record evidence, no identifier) blocks the publisher record, which
    // would otherwise join the preprint record through the anchor (p0r5: identifiers only)
    val (_, _, viol) = Clustering.cluster(WORK, sigs, ds, Vector.empty, v.records)
    assertEquals(viol.map(_.constraint), c5)
    assertEquals(viol.head.pairId, ds(1).pair.pairId.value)
    val cr = Clustering.works(v, ctx(WORK), ds)
    assertEquals(cr.violations.map(_.constraint), c5)
    assert(
      !cr.clusters.exists(c =>
        c.contains("dblp:journals/corr/abs-2304-00008") && c.contains("openalex:W1000000078")
      ),
      cr.clusters
    )
    // the DBLP sidecar classification (article in CoRR) under another key: only the record map
    // knows it; without it the anchor has no class and nothing is blocked
    // (the publisher record is a Crossref record: two OpenAlex records would be kept apart by C1)
    val a2 = work("journals/fix/A8", title, None, authors)
    val pubCr = ReviewFixtures.crossrefWork(
      "10.1000/g8b",
      "Streaming Graph Sketches",
      Vector("Ada" -> "Example", "Bob" -> "Sample")
    )
    val v2 = verified(Data(Vector(a2), Vector(pubCr, pre)))
    val ds2 = Vector(
      fake(
        v2,
        "dblp:journals/fix/A8",
        "openalex:W1000000079",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.99,
        workPolicy
      ),
      fake(
        v2,
        "dblp:journals/fix/A8",
        "crossref:10.1000/g8b",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.98,
        workPolicy
      )
    )
    val sigs2 = v2.in.signatures.map(_.value).filter(_.work.nonEmpty)
    assertEquals(Clustering.cluster(WORK, sigs2, ds2, Vector.empty)._3, Vector.empty)
    val corrSidecar = Map(
      "dblp:journals/fix/A8" ->
        RecordEvidence(Some(scholarchain.core.model.DblpRecordType.ARTICLE), Some("CoRR"))
    )
    assertEquals(
      Clustering.cluster(WORK, sigs2, ds2, Vector.empty, corrSidecar)._3.map(_.constraint),
      c5
    )
    // a DBLP inproceedings anchor without identifiers (published by record) never takes an
    // arXiv-only preprint record (works() uses the verified DBLP sidecars)
    val a3 = work("conf/fix/A7", title, None, authors)
    val arx =
      withArxiv(oaWork("W1000000070", "Streaming Graph Sketches", None, authors), "2304.00009")
    val v3 = verified(Data(Vector(a3), Vector(arx)))
    val ds3 = Vector(
      fake(
        v3,
        "dblp:conf/fix/A7",
        "openalex:W1000000070",
        MatchOutcome.ACCEPTED,
        MatchPath.EXACT_ID,
        0.99,
        workPolicy
      )
    )
    assertEquals(Clustering.works(v3, ctx(WORK), ds3).violations.map(_.constraint), c5)
  }
