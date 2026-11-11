package scholarchain.entityresolutiontests

import scholarchain.core.blocking.{AffiliationCompat, AffiliationCompatibility}
import scholarchain.core.blocking.{AffiliationMissingSide, CandidateEntityKind, RefKind}
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.resolve.{AffiliationFeature, Decided, KindPolicy, MatchPath}
import scholarchain.entityresolution.resolve.{AdjudicatorReply, Resolver, VerifiedInputs}
import scholarchain.entityresolutiontests.ErKit.*

// ER-9 (SPEC 27.2), independent adversarial coverage of core affiliation-compat-v1 and the
// module-local er-affiliation-v1 feature, on SYNTHETIC records only. Real-shaped inputs carry no
// affiliation on DBLP mentions, so the resolver tests supply affiliations directly on the two
// signatures of a verified input (the only way both sides of an eligible pair can carry one).
class AffiliationAdversarialSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private def cmp(a: Vector[String], b: Vector[String]) = AffiliationCompatibility.compare(a, b)

  private def compared(c: AffiliationCompat): AffiliationCompat.Compared = c match
    case x: AffiliationCompat.Compared => x
    case other                         => fail(s"expected Compared, got $other")

  // ------------------------------------------------------------------ core affiliation-compat-v1

  test("core: matching affiliations (word order, stop words) are best-pair 1.0") {
    val c = compared(cmp(Vector("University of Tartu"), Vector("Tartu University")))
    assertEquals((c.bestPairJaccard, c.setJaccard), (1.0, 1.0))
  }

  test("core: differing affiliations are COMPARED with 0.0, not missing") {
    val c = compared(cmp(Vector("University of Tartu"), Vector("University of Oxford")))
    assertEquals((c.bestPairJaccard, c.setJaccard), (0.0, 0.0))
    assert(c.bestPairs.nonEmpty, "a 0.0 comparison still names its best pairs")
  }

  test("core: normalised variants (case, accents, punctuation, initials) agree") {
    val pairs = Vector(
      Vector("Universität München") -> Vector("UNIVERSITAT MUNCHEN"),
      Vector("Dept. of C.S., ETH Zürich") -> Vector("eth zurich"),
      Vector("Universidad de Chile") -> Vector("UNIVERSIDAD  DE  CHILE!")
    )
    // documented limit: a possessive is split ("king s"), the lone "s" dropped, so "King's" and
    // "Kings" do not share that token
    val kings = compared(cmp(Vector("King's College London"), Vector("Kings College London")))
    assertEqualsDouble(kings.bestPairJaccard, 1.0 / 3.0, 1e-6)
    pairs.foreach { (a, b) =>
      val c = compared(cmp(a, b))
      assert(c.bestPairJaccard >= 0.5, s"$a vs $b: $c")
    }
    assertEquals(compared(cmp(pairs(1)._1, pairs(1)._2)).bestPairJaccard, 1.0)
  }

  test("core: empty, blank, punctuation-only, stop-only and initials-only sides are missing") {
    val usable = Vector("University of Tartu")
    val unusable = Vector(
      Vector.empty[String],
      Vector(""),
      Vector("   "),
      Vector("--- / ,"),
      Vector("University of the Department"),
      Vector("J. K."),
      Vector("", " ", "Institute", "A.")
    )
    unusable.foreach { u =>
      assertEquals(cmp(u, usable), AffiliationCompat.Missing(AffiliationMissingSide.LEFT), u)
      assertEquals(cmp(usable, u), AffiliationCompat.Missing(AffiliationMissingSide.RIGHT), u)
      assertEquals(cmp(u, u), AffiliationCompat.Missing(AffiliationMissingSide.BOTH), u)
    }
  }

  test("core: multi-affiliation sides use the best pair; the set Jaccard uses every token") {
    val c = compared(cmp(Vector("Tartu", "Oxford"), Vector("University of Oxford")))
    assertEquals(c.bestPairJaccard, 1.0)
    assertEquals(c.bestPairs.map(p => (p.leftIndex, p.rightIndex)), Vector((1, 0)))
    assertEquals(c.setJaccard, 0.5)
    // an unusable string does not shift the indices of the usable ones
    val d = compared(cmp(Vector("", "Oxford"), Vector("Oxford")))
    assertEquals(d.bestPairs.map(p => (p.leftIndex, p.rightIndex)), Vector((1, 0)))
  }

  test("core: compare is symmetric under mirror") {
    val sides = Vector(
      Vector("Tartu", "Oxford"),
      Vector("University of Oxford", "Tartu Observatory"),
      Vector(""),
      Vector("ETH Zurich", "Oxford"),
      Vector.empty[String]
    )
    for a <- sides; b <- sides do assertEquals(cmp(b, a), cmp(a, b).mirror, s"$a vs $b")
  }

  // ------------------------------------------------------------------ resolver integration

  private val nameOnlyM = mention("conf/et/Af1")
  private val nameOnlyA = oaAuthor("W9900000001")
  private val exactM = mention("conf/et/Af2")
  private val exactP = s"orcid-record:$orcidA"
  private val conflictM = mention("conf/et/Af4")
  private val conflictP = s"orcid-record:$orcidC"
  private val detM = mention("conf/et/Af3")
  private val detA = oaAuthor("W9900000003")
  // a shared ORCID with an incompatible name: EXACT_ID guard-UNRESOLVED (ID_NAME_INCOMPATIBLE)
  private val guardM = mention("conf/et/Af5")
  private val guardP = s"orcid-record:$orcidD"

  private val data = Data(
    Vector(
      dblpWork("conf/et/Af1", "Affiliation Paper One", None, Vector("Kai Affilson" -> noIds)),
      dblpWork(
        "conf/et/Af2",
        "Affiliation Paper Two",
        None,
        Vector("Ana Exacto" -> Vector(orc -> orcidA))
      ),
      dblpWork(
        "conf/et/Af3",
        "Affiliation Paper Three",
        Some("10.5555/af3"),
        Vector("Lea Determ" -> noIds)
      ),
      dblpWork(
        "conf/et/Af4",
        "Affiliation Paper Four",
        None,
        Vector("Rui Conflik" -> Vector(orc -> orcidB))
      ),
      dblpWork(
        "conf/et/Af5",
        "Affiliation Paper Five",
        None,
        Vector("Bob Guardname" -> Vector(orc -> orcidD))
      )
    ),
    sourceWorks = Vector(
      oaWork(
        "W9900000001",
        "Unrelated Other Title Entirely",
        None,
        Vector("Kai Affilson" -> noIds)
      ),
      oaWork(
        "W9900000003",
        "Affiliation Paper Three",
        Some("10.5555/af3"),
        Vector("Lea Determ" -> noIds)
      )
    ),
    persons = Vector(
      person(orcidA, "Ana", "Exacto", Vector.empty),
      person(orcidC, "Rui", "Conflik", Vector.empty),
      person(orcidD, "Zed", "Quixotewski", Vector.empty)
    ),
    candidatePairs = Vector(nameOnlyM -> nameOnlyA, detM -> detA, conflictM -> conflictP)
  )

  private lazy val base: VerifiedInputs = verified(data)

  private def withAff(v: VerifiedInputs, affs: Map[String, Vector[String]]): VerifiedInputs =
    v.copy(sigs = v.sigs.map { (k, s) =>
      k -> affs.get(k).fold(s)(a => s.copy(researcher = s.researcher.map(_.copy(affiliations = a))))
    })

  private def decideOn(v: VerifiedInputs, policy: Option[KindPolicy] = None): Vector[Decided] =
    Resolver.decide(v, ctx(R, policy = policy))

  private def pair(v: VerifiedInputs, x: String, y: String, policy: Option[KindPolicy] = None) =
    byRefs(decideOn(v, policy), x, y)

  private def affRules(d: Decided): Vector[String] =
    d.decision.rulesFired.filter(r => r.contains("affiliation") || r.contains("er-affiliation"))

  private val tartu = Vector("University of Tartu")
  private val oxford = Vector("University of Oxford")
  private val tartuOxford = Vector("Tartu Oxford Observatory Hill Street")

  test("precondition: real-shaped inputs carry no DBLP mention affiliation; nothing fires") {
    base.sigs.values.filter(_.researcher.exists(_.refKind == RefKind.DBLP_MENTION)).foreach { s =>
      assertEquals(s.researcher.get.affiliations, Vector.empty[String], s.ref.value)
    }
    decideOn(base).foreach(d =>
      assertEquals(affRules(d), Vector.empty[String], d.pair.pairId.value)
    )
    val d = pair(base, nameOnlyM, nameOnlyA)
    assertEquals(d.path, MatchPath.PROBABILISTIC, d.decision.rulesFired)
  }

  private def scoreDelta(affA: Vector[String], affB: Vector[String]): (Decided, Decided) =
    val b = pair(base, nameOnlyM, nameOnlyA)
    val v = withAff(base, Map(nameOnlyM -> affA, nameOnlyA -> affB))
    (b, pair(v, nameOnlyM, nameOnlyA))

  // HUMAN RULING (ER-9d, SPEC 27.10): every affiliation bin scores 0.0 pending a validated
  // policy. CHANGED EXPECTATIONS: a match was +0.5 and a mismatch -0.5 under p0r8-p0r10; both are
  // now exactly 0. The comparison is still computed and recorded, followed by the marker rule
  // `affiliation:influence-disabled`.
  private val Marker = "affiliation:influence-disabled"

  private def assertComputedButInert(why: String, d: Decided): Unit =
    val rules = d.decision.rulesFired
    val compared = rules.indexOf("affiliation:er-affiliation-v1:compared")
    val best = rules.indexWhere(_.startsWith("er-affiliation:bestPairJaccard="))
    val set = rules.indexWhere(_.startsWith("er-affiliation:setJaccard="))
    val marker = rules.indexOf(Marker)
    assert(compared >= 0 && best >= 0 && set >= 0, s"$why: comparison not recorded: ${affRules(d)}")
    assert(
      marker > compared && marker > best && marker > set,
      s"$why: the influence-disabled marker is missing or not after the comparison: ${affRules(d)}"
    )
    val c = d.score.contributions.filter(_.rule.startsWith(s"w:${AffiliationFeature.Key}:"))
    assert(c.forall(_.points == 0.0), s"$why: an affiliation contribution is not zero: $c")
    assert(!d.decision.features.contains(AffiliationFeature.Key), d.decision.features)

  // everything that decides or reports the pair is identical with and without affiliations
  private def assertNoInfluence(why: String, b: Decided, d: Decided): Unit =
    assertEquals(d.path, b.path, why)
    assertEquals(d.decision.decision, b.decision.decision, why)
    assertEquals(d.decision.confidence, b.decision.confidence, why)
    assertEquals(d.decision.reasonCodes, b.decision.reasonCodes, why)
    assertEquals(d.decision.features, b.decision.features, why)
    assertEqualsDouble(d.score.raw, b.score.raw, 0.0, why)
    assertEqualsDouble(d.score.confidence, b.score.confidence, 0.0, why)
    assertEquals(d.llm, b.llm, why)
    // the only difference allowed in the fired rules is the recorded affiliation comparison
    val notAff = (r: String) => !r.contains("affiliation")
    assertEquals(d.decision.rulesFired.filter(notAff), b.decision.rulesFired.filter(notAff), why)
    assertEquals(
      d.score.contributions.filterNot(_.rule.contains("affiliation")),
      b.score.contributions,
      why
    )

  private val rejectAll =
    KindPolicy(R, "er-resolution-v1.etrej.researcher", "etrej", 2.0, 1.0, 2.0, 2.0)
  private val acceptAllR =
    KindPolicy(R, "er-resolution-v1.etacc.researcher", "etacc", 0.0, -1.0, 2.0, 2.0)

  test("ruling: matching, middle and differing affiliations change nothing (bins are 0.0)") {
    val values = Vector(
      "match" -> Vector("Tartu University"),
      "middle" -> tartuOxford, // Jaccard 0.2, the former [0.2, 0.5) bin
      "mismatch" -> oxford
    )
    val policies = Vector(
      "p0r12" -> None,
      "accept-all" -> Some(acceptAllR),
      "reject-all" -> Some(rejectAll),
      "LLM band" -> Some(widePolicy(R))
    )
    for (vLabel, aff) <- values; (pLabel, policy) <- policies do
      val why = s"$vLabel / $pLabel"
      val b = pair(base, nameOnlyM, nameOnlyA, policy)
      val v = withAff(base, Map(nameOnlyM -> tartu, nameOnlyA -> aff))
      val d = pair(v, nameOnlyM, nameOnlyA, policy)
      assertComputedButInert(why, d)
      assertNoInfluence(why, b, d)
      // the band follows the unchanged confidence
      val kp = policy.getOrElse(researcherP0)
      assertEquals(kp.band(d.score.confidence), kp.band(b.score.confidence), why)
  }

  test("ruling: in the LLM band the adjudicator sees exactly the same input") {
    def seen(v: VerifiedInputs) =
      val adj = ScriptedAdjudicator("et-aff-double", _ => AdjudicatorReply.Timeout)
      Resolver.decide(v, ctx(R, policy = Some(widePolicy(R)), adjudicator = adj))
      adj.seen.toVector
    val before = seen(base)
    assert(before.nonEmpty, "precondition: a pair reaches the adjudicator")
    Vector(tartu, oxford).foreach { r =>
      val v = withAff(base, Map(nameOnlyM -> tartu, nameOnlyA -> r))
      assertEquals(seen(v), before, s"affiliations changed the adjudication input ($r)")
    }
  }

  test("a missing side (or both) adds nothing and records no rule, not even the marker") {
    Vector(
      (Vector.empty[String], tartu),
      (tartu, Vector("  ", "University")),
      (Vector("J. K."), Vector("of the"))
    ).foreach { (a, bAff) =>
      val (b, d) = scoreDelta(a, bAff)
      assertEquals(affRules(d), Vector.empty[String], s"$a vs $bAff")
      assert(!d.decision.rulesFired.contains(Marker), s"$a vs $bAff")
      assertEquals(d.score, b.score, s"$a vs $bAff")
      assertEquals(d.decision.decision, b.decision.decision)
      assertEquals(d.decision.rulesFired, b.decision.rulesFired)
      assertEquals(d.decision.reasonCodes, b.decision.reasonCodes)
    }
  }

  // CHANGED EXPECTATION: before the ruling, matching affiliations raised the confidence
  // (asserted `>`); now the confidence is identical. The cap assertions are unchanged.
  test("affiliation agreement never ACCEPTs alone and is no independent evidence (cap)") {
    val (b, d) = scoreDelta(tartu, tartu)
    assertEqualsDouble(d.score.confidence, b.score.confidence, 0.0)
    assertNotEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.rulesFired)
    // with every confidence in the accept band, a name-only pair is capped with or without
    // matching affiliations: affiliation is never independent evidence
    val v = withAff(base, Map(nameOnlyM -> tartu, nameOnlyA -> tartu))
    Vector(base, v).foreach { vv =>
      val x = pair(vv, nameOnlyM, nameOnlyA, Some(acceptAllR))
      assertNotEquals(x.decision.decision, MatchOutcome.ACCEPTED, x.decision.rulesFired)
      assert(
        x.decision.rulesFired.contains("cap.researcher.no-independent-evidence"),
        x.decision.rulesFired
      )
      assert(
        !x.decision.rulesFired.exists(r =>
          r.startsWith("independent-evidence:") && r.contains("affiliation")
        ),
        x.decision.rulesFired
      )
    }
  }

  test("exact-ID, guard, authoritative CONFLICT and deterministic paths ignore affiliations") {
    val pairs =
      Vector((exactM, exactP), (conflictM, conflictP), (detM, detA), (guardM, guardP))
    val before = pairs.map((x, y) => pair(base, x, y))
    assertEquals(before(0).path, MatchPath.EXACT_ID, before(0).decision.rulesFired)
    assertEquals(before(0).decision.decision, MatchOutcome.ACCEPTED, before(0).decision.rulesFired)
    assertEquals(before(1).decision.decision, MatchOutcome.CONFLICT, before(1).decision.reasonCodes)
    assertEquals(before(1).path, MatchPath.EXACT_ID, before(1).decision.rulesFired)
    assertEquals(
      before(2).path,
      MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
      before(2).decision.rulesFired
    )
    // reviewer finding 7: the EXACT_ID guard-UNRESOLVED branch (records score.confidence)
    assertEquals(before(3).path, MatchPath.EXACT_ID, before(3).decision.rulesFired)
    assertEquals(
      before(3).decision.decision,
      MatchOutcome.UNRESOLVED,
      before(3).decision.reasonCodes
    )
    assert(
      before(3).decision.reasonCodes.contains("ID_NAME_INCOMPATIBLE"),
      before(3).decision.reasonCodes
    )
    // SPEC 27.2 / 27.8: "The exact-ID, guard and deterministic paths never read it; the
    // authoritative-identifier rules stay above it." Every recorded field below, including the
    // fired rules and the whole score, must equal the baseline. Every mismatch of every pair is
    // collected first, so one failing pair does not hide the result for the others.
    val mismatches = Vector(("mismatch", oxford), ("match", tartu)).flatMap { (label, r) =>
      val l = tartu
      val v = withAff(
        base,
        Map(
          exactM -> l,
          exactP -> r,
          conflictM -> l,
          conflictP -> r,
          detM -> l,
          detA -> r,
          guardM -> l,
          guardP -> r
        )
      )
      pairs.zip(before).flatMap { case ((x, y), b) =>
        val d = pair(v, x, y)
        def diff(field: String, now: Any, was: Any) =
          Option.when(now != was)(s"$label $x x $y [${b.path}]: $field $was -> $now")
        Vector(
          diff("path", d.path, b.path),
          diff("outcome", d.decision.decision, b.decision.decision),
          diff("confidence", d.decision.confidence, b.decision.confidence),
          diff("reasonCodes", d.decision.reasonCodes, b.decision.reasonCodes),
          diff("rulesFired", d.decision.rulesFired, b.decision.rulesFired),
          diff("score", d.score, b.score),
          diff("features", d.decision.features, b.decision.features)
        ).flatten
      }
    }
    assertEquals(mismatches, Vector.empty[String], mismatches.mkString("\n"))
  }

  test("work signatures are never scored on affiliation") {
    val works = base.sigs.values.filter(_.work.nonEmpty).toVector
    assert(works.size >= 2)
    val f = Map("title.tokenJaccard" -> 1.0)
    val e = AffiliationFeature.effective(works(0), works(1), f)
    assertEquals(e, AffiliationFeature.Effective(f, Vector.empty))
  }
