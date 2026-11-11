package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.CandidateEntityKind.{RESEARCHER, WORK}
import scholarchain.core.blocking.{AffiliationCompat, AffiliationCompatibility, CandidateSignature}

/** ER-9 (p0r8, SPEC.md section 27.2): the module-local affiliation feature `er-affiliation-v1`. */
class AffiliationFeatureSuite extends munit.FunSuite:
  private lazy val v = ErFixtures.verified(ErFixtures.base)
  private val mention = "mention:dblp:conf/fix/Example23b#1"
  private val crossref = "source-author:crossref:10.1000/b2#1"

  private def withAff(s: CandidateSignature, affs: Vector[String]): CandidateSignature =
    s.copy(researcher = s.researcher.map(_.copy(affiliations = affs)))

  private def eff(a: Vector[String], b: Vector[String]) =
    AffiliationFeature.effective(
      withAff(v.sigs(mention), a),
      withAff(v.sigs(crossref), b),
      Map.empty
    )

  test("ER-9 matching, differing and normalised affiliations are compared (core function)") {
    val same = eff(Vector("University of Toronto"), Vector("University of Toronto"))
    assertEquals(same.features.get(AffiliationFeature.Key), Some(1.0))
    assertEquals(
      same.rules,
      Vector(
        "affiliation:er-affiliation-v1:compared",
        "er-affiliation:bestPairJaccard=1.000000",
        "er-affiliation:setJaccard=1.000000",
        "affiliation:influence-disabled"
      )
    )
    assertEquals(AffiliationFeature.InfluenceDisabled, "affiliation:influence-disabled")
    val diff = eff(Vector("University of Toronto"), Vector("ETH Zurich"))
    assertEquals(diff.features.get(AffiliationFeature.Key), Some(0.0))
    // normalisation is the core function's (stop words, folding, abbreviations)
    val a = Vector("Univ. of Toronto, Dept. of Computer Science")
    val b = Vector("University of Toronto")
    val n = eff(a, b)
    AffiliationCompatibility.compare(a, b) match
      case AffiliationCompat.Compared(best, _, _, _, _) =>
        assertEquals(n.features.get(AffiliationFeature.Key), Some(best))
        assert(best > 0.0, best.toString)
      case other => fail(s"expected Compared, got $other")
    val folded = eff(Vector("Universität Zürich"), Vector("Universitat Zurich"))
    assertEquals(folded.features.get(AffiliationFeature.Key), Some(1.0))
  }

  test("ER-9 empty or missing affiliations (either side or both) stay missing: nothing fires") {
    Vector(
      (Vector.empty[String], Vector("University of Toronto")),
      (Vector("University of Toronto"), Vector.empty[String]),
      (Vector.empty[String], Vector.empty[String]),
      (Vector("  ", "University"), Vector("University of Toronto")),
      (Vector("---"), Vector("ETH Zurich"))
    ).foreach { (x, y) =>
      val e = eff(x, y)
      assertEquals(e.features, Map.empty[String, Double], s"$x / $y")
      assertEquals(e.rules, Vector.empty, s"$x / $y")
    }
    // work signatures never carry it
    val w = v.sigs.values.filter(_.work.nonEmpty).take(2).toVector
    assertEquals(AffiliationFeature.effective(w(0), w(1), Map.empty).rules, Vector.empty)
  }

  test("ER-9d p0r11 scoring: every affiliation bin contributes exactly 0 (influence disabled)") {
    def pts(x: Double) = Scorer.score(RESEARCHER, Map(AffiliationFeature.Key -> x))
    // the bin the computed value fell in is still recorded, with +0.0
    assertEquals(
      pts(1.0).contributions.map(_.rule),
      Vector("w:er-affiliation.bestPairJaccard:ge0.5:+0.0")
    )
    assertEquals(
      pts(0.3).contributions.map(_.rule),
      Vector("w:er-affiliation.bestPairJaccard:[0.2,0.5):+0.0")
    )
    assertEquals(
      pts(0.0).contributions.map(_.rule),
      Vector("w:er-affiliation.bestPairJaccard:lt0.2:+0.0")
    )
    Vector(0.0, 0.1, 0.19, 0.2, 0.3, 0.49, 0.5, 0.75, 1.0).foreach { x =>
      assertEquals(pts(x).contributions.map(_.points), Vector(0.0), x)
      assertEquals(pts(x).raw, Scorer.Base, x)
      assertEquals(pts(x).confidence, Scorer.score(RESEARCHER, Map.empty).confidence, x)
    }
    assertEquals(Scorer.Affiliation.bins.map(_.points), Vector(0.0, 0.0, 0.0))
    assert(pts(1.0).confidence < 0.5, "agreement alone never reaches any accept band")
    // works never score it; a missing key contributes nothing
    assertEquals(Scorer.score(WORK, Map(AffiliationFeature.Key -> 1.0)).contributions, Vector.empty)
    assertEquals(Scorer.score(RESEARCHER, Map.empty).contributions, Vector.empty)
    // it is not independent evidence for the common-name cap
    assertEquals(IndependentEvidence.of(Map(AffiliationFeature.Key -> 1.0), false), Vector.empty)
    assert(Scorer.rendered.exists(_.startsWith("R:er-affiliation.bestPairJaccard:")))
  }

  test("ER-9 integration through Resolver on a supplied pair whose both sides carry affiliations") {
    // No eligible pair of the NORMAL inputs can have affiliations on both sides: blocking-v1 needs
    // a DBLP-mention side and DBLP mentions carry none. So, as for name order, the pair is a
    // supplied MatchCandidate whose signatures are given affiliations directly (verification is
    // bypassed on purpose: the core signature builders never produce a DBLP affiliation).
    val base = Resolver.decide(v, ErFixtures.ctx(RESEARCHER))
    def decided(a: Vector[String], b: Vector[String]): Decided =
      val v2 = v.copy(sigs =
        v.sigs
          .updated(mention, withAff(v.sigs(mention), a))
          .updated(crossref, withAff(v.sigs(crossref), b))
      )
      ErFixtures.byRefs(Resolver.decide(v2, ErFixtures.ctx(RESEARCHER)), mention, crossref)
    val before = ErFixtures.byRefs(base, mention, crossref)
    assert(!before.decision.rulesFired.exists(_.contains("affiliation")), "missing: nothing fires")
    val same = decided(Vector("University of Toronto"), Vector("University of Toronto"))
    val diff = decided(Vector("University of Toronto"), Vector("ETH Zurich"))
    Vector(same, diff).foreach { d =>
      // the recorded features stay features-v1 (no affiliation key at all)
      assertEquals(d.decision.features, before.decision.features)
      assert(!d.decision.features.keySet.exists(_.contains("affiliation")))
      assertEquals(d.path, before.path)
    }
    // p0r9 (ER-9b): this supplied pair is DETERMINISTIC (same slot of one DOI), so its decision is
    // exactly the one without affiliation; the PROBABILISTIC integration is below
    assertEquals(before.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    Vector(same, diff).foreach { d =>
      assertEquals(d.decision.rulesFired, before.decision.rulesFired)
      assertEquals(d.decision.confidence, before.decision.confidence)
    }
    // a supplied PROBABILISTIC pair (two DBLP mentions of different works) records it (p0r11: with
    // zero influence)
    val p1 = "mention:dblp:conf/fix/P1#1"
    val p2 = "mention:dblp:conf/fix/P2#1"
    val pb = ErFixtures.byRefs(Resolver.decide(allPaths, ErFixtures.ctx(RESEARCHER)), p1, p2)
    assertEquals(pb.path, MatchPath.PROBABILISTIC)
    def prob(a: Vector[String], b: Vector[String]): Decided =
      val v2 = allPaths.copy(sigs =
        allPaths.sigs
          .updated(p1, withAff(allPaths.sigs(p1), a))
          .updated(p2, withAff(allPaths.sigs(p2), b))
      )
      ErFixtures.byRefs(Resolver.decide(v2, ErFixtures.ctx(RESEARCHER)), p1, p2)
    val ps = prob(Vector("University of Toronto"), Vector("University of Toronto"))
    val pd = prob(Vector("University of Toronto"), Vector("ETH Zurich"))
    assert(ps.decision.rulesFired.contains("affiliation:er-affiliation-v1:compared"))
    assert(ps.decision.rulesFired.contains("affiliation:influence-disabled"))
    assert(ps.decision.rulesFired.contains("w:er-affiliation.bestPairJaccard:ge0.5:+0.0"))
    assert(pd.decision.rulesFired.contains("w:er-affiliation.bestPairJaccard:lt0.2:+0.0"))
    assert(pd.decision.rulesFired.contains("affiliation:influence-disabled"))
    Vector(ps, pd).foreach { d =>
      assertEquals(d.score.raw, pb.score.raw)
      assertEquals(d.decision.confidence, pb.decision.confidence)
      assertEquals(d.decision.decision, pb.decision.decision)
      assertEquals(d.path, pb.path)
    }
    assert(!pb.decision.rulesFired.exists(_.contains("affiliation")), "missing records nothing")
    assertEquals(ps.decision.features, pb.decision.features)
    // the exact-ID and deterministic paths never read it: every other pair is unchanged
    val other =
      base.filterNot(d => Set(d.pair.a.ref.value, d.pair.b.ref.value) == Set(mention, crossref))
    val v3 = v.copy(sigs = v.sigs.updated(mention, withAff(v.sigs(mention), Vector("ETH Zurich"))))
    val again = Resolver.decide(v3, ErFixtures.ctx(RESEARCHER))
    other.filter(d => d.path != MatchPath.PROBABILISTIC).foreach { d =>
      val e = ErFixtures.byRefs(again, d.pair.a.ref.value, d.pair.b.ref.value)
      assertEquals(e.decision.decision, d.decision.decision)
      assertEquals(e.path, d.path)
    }
  }

  // ------------------------------------------------------------------ ER-9b (p0r9)

  /** One fixture with every researcher path: EXACT_ID ACCEPTED (one ORCID on two DBLP mentions),
    * EXACT_ID CONFLICT (different ORCIDs on one author slot), EXACT_ID guard-UNRESOLVED (one ORCID,
    * incompatible names), DETERMINISTIC (same slot of one DOI, no ID) and PROBABILISTIC (two DBLP
    * mentions of different works).
    */
  private lazy val allPaths: VerifiedInputs =
    import ErFixtures.{orcidOf, orcidX, orcidY, work}
    import scholarchain.entityresolution.review.ReviewFixtures
    val ada = "Ada Example"
    ErFixtures.verified(
      ErFixtures.Data(
        Vector(
          work(
            "conf/fix/D1",
            "Streaming Graph Sketches.",
            Some("10.1000/d1"),
            Vector(ada -> Vector(orcidOf(orcidX)))
          ),
          work(
            "conf/fix/D2",
            "Sketching Dynamic Graphs.",
            Some("10.1000/d2"),
            Vector(ada -> Vector(orcidOf(orcidX)))
          ),
          work(
            "conf/fix/P1",
            "Graph Partitioning at Scale.",
            Some("10.1000/p1"),
            Vector(ada -> Vector.empty, "Bob Sample" -> Vector.empty)
          ),
          work(
            "conf/fix/P2",
            "Learning Sparse Codes.",
            Some("10.1000/p2"),
            Vector(ada -> Vector.empty, "Bob Sample" -> Vector.empty)
          )
        ),
        Vector(
          ReviewFixtures.openAlexWork(
            "W1000000301",
            "Streaming Graph Sketches",
            "10.1000/d1",
            Vector(ada -> Vector(orcidOf(orcidY)))
          ),
          ReviewFixtures.openAlexWork(
            "W1000000302",
            "Sketching Dynamic Graphs",
            "10.1000/d2",
            Vector("Zed Other" -> Vector(orcidOf(orcidX)))
          ),
          ReviewFixtures.crossrefWork(
            "10.1000/p1",
            "Graph Partitioning at Scale",
            Vector("Ada" -> "Example", "Bob" -> "Sample")
          )
        ),
        candidatePairs = Vector(
          "mention:dblp:conf/fix/D1#1" -> "source-author:openalex:W1000000301#1",
          "mention:dblp:conf/fix/P1#1" -> "source-author:crossref:10.1000/p1#1",
          "mention:dblp:conf/fix/P1#1" -> "mention:dblp:conf/fix/P2#1"
        )
      )
    )

  private def withAllAffiliations(v: VerifiedInputs, affs: String => Vector[String]) =
    v.copy(sigs =
      v.sigs.map((k, s) => k -> (if s.researcher.nonEmpty then withAff(s, affs(k)) else s))
    )

  test("ER-9b p0r9: non-PROBABILISTIC decisions are exactly those without affiliation") {
    val ctx = ErFixtures.ctx(RESEARCHER)
    val base = Resolver.decide(allPaths, ctx)
    val kinds = base.map(d => (d.path, d.decision.decision)).toSet
    Vector(
      (MatchPath.EXACT_ID, scholarchain.core.enums.MatchOutcome.ACCEPTED),
      (MatchPath.EXACT_ID, scholarchain.core.enums.MatchOutcome.CONFLICT),
      (MatchPath.EXACT_ID, scholarchain.core.enums.MatchOutcome.UNRESOLVED),
      (MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, scholarchain.core.enums.MatchOutcome.ACCEPTED)
    ).foreach(k => assert(kinds(k), s"precondition: the fixture has a $k decision: $kinds"))
    assert(base.exists(_.path == MatchPath.PROBABILISTIC), kinds)
    // ER-9c (review finding 7): a deterministic, GUARANTEED mismatch: every signature gets its own
    // distinct significant token, so every compared pair has best-pair Jaccard exactly 0.0
    val keys = allPaths.sigs.keys.toVector.sorted
    val unique = (k: String) => Vector(s"Qzx${keys.indexOf(k)}w")
    base.foreach { d =>
      AffiliationCompatibility.compare(unique(d.pair.a.ref.value), unique(d.pair.b.ref.value)) match
        case AffiliationCompat.Compared(best, _, _, _, _) => assertEquals(best, 0.0, d.pair.pairId)
        case other => fail(s"precondition: compared, got $other")
    }
    val variants = Vector(
      "matching" -> ((_: String) => Vector("University of Toronto")),
      "mismatching" -> unique,
      "one side only" -> ((k: String) =>
        if k.startsWith("mention:") then Vector.empty else Vector("ETH Zurich")
      )
    )
    variants.foreach { (name, affs) =>
      val after = Resolver.decide(withAllAffiliations(allPaths, affs), ctx)
      base.filter(_.path != MatchPath.PROBABILISTIC).foreach { d =>
        val e = ErFixtures.byRefs(after, d.pair.a.ref.value, d.pair.b.ref.value)
        val at = s"$name ${d.path} ${d.decision.decision} ${d.pair.pairId.value}"
        // confidence, score= / scoreConfidence=, contributions, codes, rules: all unchanged
        assertEquals(e.decision.confidence, d.decision.confidence, at)
        assertEquals(e.decision.rulesFired, d.decision.rulesFired, at)
        assertEquals(e.decision.reasonCodes, d.decision.reasonCodes, at)
        assertEquals(e.decision.decision, d.decision.decision, at)
        assertEquals(e.path, d.path, at)
        assertEquals(e.score, d.score, at)
        assert(!e.decision.rulesFired.exists(_.contains("affiliation")), at)
      }
    }
    // the PROBABILISTIC path records it (p0r11: contribution 0, influence-disabled marker)
    val after =
      Resolver.decide(withAllAffiliations(allPaths, _ => Vector("University of Toronto")), ctx)
    base.filter(_.path == MatchPath.PROBABILISTIC).foreach { d =>
      val e = ErFixtures.byRefs(after, d.pair.a.ref.value, d.pair.b.ref.value)
      assertEquals(e.score.raw, d.score.raw)
      assert(e.decision.rulesFired.contains("affiliation:er-affiliation-v1:compared"))
      assert(e.decision.rulesFired.contains(AffiliationFeature.InfluenceDisabled))
    }
  }

  // ------------------------------------------------------------------ ER-9d (p0r11)

  test(
    "ER-9d p0r11: decisions, confidences and bands are identical with and without affiliations"
  ) {
    // two policies: the module defaults, and one whose LLM band covers every confidence (so band
    // selection and the LLM-band path are exercised too; the default adjudicator is unavailable)
    val wide = ErFixtures.researcherPolicy.copy(
      policyVersion = "er-resolution-v1.t1.researcher",
      thresholdSet = "t1",
      accept = 1.0,
      reject = 0.0,
      llmMin = 0.0,
      llmMax = 1.0
    )
    val keys = allPaths.sigs.keys.toVector.sorted
    val variants = Vector[(String, String => Vector[String])](
      "matching" -> (_ => Vector("University of Toronto")),
      "mismatching" -> (k => Vector(s"Qzx${keys.indexOf(k)}w")),
      "partial" -> (k => Vector(if keys.indexOf(k) % 2 == 0 then "Virginia Tech" else "Virginia")),
      "one side only" -> (k => if k.startsWith("mention:") then Vector.empty else Vector("ETH"))
    )
    val noAff = (s: String) => !s.contains("affiliation")
    Vector(ErFixtures.ctx(RESEARCHER), ErFixtures.ctx(RESEARCHER, Some(wide))).foreach { ctx =>
      val base = Resolver.decide(allPaths, ctx)
      assert(base.map(_.path).toSet.size >= 3, base.map(_.path).toString)
      assert(base.forall(!_.decision.rulesFired.exists(_.contains("affiliation"))))
      variants.foreach { (name, affs) =>
        val after = Resolver.decide(withAllAffiliations(allPaths, affs), ctx)
        assertEquals(after.size, base.size, name)
        base.foreach { d =>
          val e = ErFixtures.byRefs(after, d.pair.a.ref.value, d.pair.b.ref.value)
          val at = s"${ctx.policy.thresholdSet} $name ${d.path} ${d.pair.pairId.value}"
          assertEquals(e.decision.decision, d.decision.decision, at)
          assertEquals(e.decision.confidence, d.decision.confidence, at)
          assertEquals(ctx.policy.band(e.score.confidence), ctx.policy.band(d.score.confidence), at)
          assertEquals(e.score.raw, d.score.raw, at)
          assertEquals(e.path, d.path, at)
          assertEquals(e.decision.reasonCodes, d.decision.reasonCodes, at)
          assertEquals(e.decision.features, d.decision.features, at)
          // apart from the affiliation provenance, the recorded rules are the same
          assertEquals(e.decision.rulesFired.filter(noAff), d.decision.rulesFired, at)
          val affRules = e.decision.rulesFired.filterNot(noAff)
          if d.path != MatchPath.PROBABILISTIC then
            assertEquals(affRules, Vector.empty, s"non-probabilistic paths carry none: $at")
          else if affRules.nonEmpty then
            // COMPUTED: compared + values + bin at +0.0 + the explicit marker
            assert(affRules.contains("affiliation:er-affiliation-v1:compared"), at)
            assert(affRules.contains(AffiliationFeature.InfluenceDisabled), at)
            assert(affRules.exists(_.startsWith("er-affiliation:bestPairJaccard=")), at)
            assert(
              affRules.filter(_.startsWith("w:")).forall(_.endsWith(":+0.0")),
              s"$at $affRules"
            )
        }
      }
      // MISSING vs COMPUTED stays auditable on the probabilistic pair (two DBLP mentions)
      val missing = Resolver.decide(withAllAffiliations(allPaths, variants(3)._2), ctx)
      val computed = Resolver.decide(withAllAffiliations(allPaths, variants(0)._2), ctx)
      base.filter(_.path == MatchPath.PROBABILISTIC).foreach { d =>
        val m = ErFixtures.byRefs(missing, d.pair.a.ref.value, d.pair.b.ref.value)
        val c = ErFixtures.byRefs(computed, d.pair.a.ref.value, d.pair.b.ref.value)
        assert(!m.decision.rulesFired.exists(_.contains("affiliation")), "missing: nothing")
        assert(c.decision.rulesFired.contains(AffiliationFeature.InfluenceDisabled), "computed")
      }
    }
  }
