package scholarchain.entityresolution.resolve

import java.nio.file.{Files, Path, Paths}

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.blocking.CandidateEntityKind.{RESEARCHER, WORK}
import scholarchain.core.config.EntityResolutionConfig
import scholarchain.core.id.StableRef
import scholarchain.entityresolution.review.ReviewFixtures.right

/** Identifier rules, entity-type compatibility, er-score-v1 bins and band boundaries. */
class RulesSuite extends munit.FunSuite:
  private def ref(s: String): StableRef = right(StableRef.parse(s))
  private lazy val v = ErFixtures.verified(ErFixtures.base)
  private def sig(r: String) = v.sigs(r)

  test("arXiv ids compare on the version-stripped base; a DataCite arXiv DOI is that arXiv id") {
    assertEquals(IdRules.arxivBase("2301.01234v2"), "2301.01234")
    assertEquals(IdRules.arxivBase("hep-th/9901001v1"), "hep-th/9901001")
    assertEquals(IdRules.arxivBase("2301.01234"), "2301.01234")
    assertEquals(IdRules.arxivOfDoi("10.48550/arxiv.2301.01234"), Some("2301.01234"))
    assertEquals(IdRules.arxivOfDoi("10.1145/3580305.3599578"), None)
    val a = SideIds(Map(ErScheme.ARXIV -> Vector("2301.01234")), Vector.empty)
    val b = SideIds(Map(ErScheme.ARXIV -> Vector("2301.01234")), Vector.empty)
    assertEquals(IdComparison.of(WORK, a, b).matches, Vector(ErScheme.ARXIV))
  }

  test("repository URLs: doi.org and arxiv.org forms map to their schemes, handles are exact") {
    import IdRules.Url.*
    assertEquals(IdRules.classifyUrl("http://dx.doi.org/10.1000/ABC"), Some(Doi("10.1000/abc")))
    assertEquals(
      IdRules.classifyUrl("https://arxiv.org/abs/2301.01234v3"),
      Some(Arxiv("2301.01234"))
    )
    assertEquals(
      IdRules.classifyUrl("https://arxiv.org/pdf/2301.01234v1.pdf"),
      Some(Arxiv("2301.01234"))
    )
    assertEquals(
      IdRules.classifyUrl("https://hdl.handle.net/1234/5678/"),
      Some(Handle("1234/5678"))
    )
    assertEquals(
      IdRules.classifyUrl("HTTP://Example.ORG/Paper?x=1#frag"),
      Some(Other("https://example.org/Paper"))
    )
    assertEquals(IdRules.classifyUrl("ftp://example.org/x"), None)
    assertEquals(IdRules.classifyUrl("not a url"), None)
  }

  test("Semantic Scholar ids normalize strictly; invalid values are dropped and recorded") {
    assertEquals(
      IdRules.s2Paper("ABCDEF0123456789ABCDEF0123456789ABCDEF01"),
      Some("abcdef0123456789abcdef0123456789abcdef01")
    )
    assertEquals(IdRules.s2Paper("xyz"), None)
    assertEquals(IdRules.digits("12345"), Some("12345"))
    assertEquals(IdRules.digits("0123"), None)
    val w = sig("dblp:conf/fix/Example23a")
    val ids = SideIds.of(
      w,
      Vector(ExtraIdentifier(w.ref, ExtraScheme.SEMANTIC_SCHOLAR_PAPER, "bad", "s2"))
    )
    assertEquals(ids.get(ErScheme.SEMANTIC_SCHOLAR_PAPER), Vector.empty)
    assertEquals(ids.ignored, Vector("invalid:SEMANTIC_SCHOLAR_PAPER"))
  }

  test("entity-type compatibility: a work identifier on a researcher ref is ignored and recorded") {
    val m = sig("mention:dblp:conf/fix/Example23a#1")
    val ids = SideIds.of(
      m,
      Vector(
        ExtraIdentifier(m.ref, ExtraScheme.SEMANTIC_SCHOLAR_PAPER, "a" * 40, "s2"),
        ExtraIdentifier(m.ref, ExtraScheme.REPOSITORY_URL, "https://doi.org/10.1000/a1", "x")
      )
    )
    assertEquals(ids.get(ErScheme.SEMANTIC_SCHOLAR_PAPER), Vector.empty)
    assertEquals(ids.get(ErScheme.DOI), Vector.empty)
    assertEquals(ids.ignored, Vector("incompatible:DOI", "incompatible:SEMANTIC_SCHOLAR_PAPER"))
    // and a researcher scheme is never compared for a work pair
    val r = SideIds(Map(ErScheme.ORCID -> Vector("x")), Vector.empty)
    val s = SideIds(Map(ErScheme.ORCID -> Vector("y")), Vector.empty)
    assertEquals(IdComparison.of(WORK, r, s).conflicts, Vector.empty)
    assertEquals(IdComparison.of(RESEARCHER, r, s).conflicts, Vector(ErScheme.ORCID))
  }

  test("Semantic Scholar and repository-URL rules apply when module-local inputs are present") {
    val a = sig("dblp:conf/fix/Example23a")
    val b = sig("openalex:W1000000001")
    val sameS2 = Vector(
      ExtraIdentifier(a.ref, ExtraScheme.SEMANTIC_SCHOLAR_PAPER, "a" * 40, "s2"),
      ExtraIdentifier(b.ref, ExtraScheme.SEMANTIC_SCHOLAR_PAPER, "A" * 40, "s2")
    )
    val c1 = IdComparison.of(WORK, SideIds.of(a, sameS2), SideIds.of(b, sameS2))
    assert(c1.matches.contains(ErScheme.SEMANTIC_SCHOLAR_PAPER))
    val diffS2 = Vector(
      ExtraIdentifier(a.ref, ExtraScheme.SEMANTIC_SCHOLAR_CORPUS, "11", "s2"),
      ExtraIdentifier(b.ref, ExtraScheme.SEMANTIC_SCHOLAR_CORPUS, "12", "s2")
    )
    val c2 = IdComparison.of(WORK, SideIds.of(a, diffS2), SideIds.of(b, diffS2))
    assert(c2.conflicts.contains(ErScheme.SEMANTIC_SCHOLAR_CORPUS))
    val handles = Vector(
      ExtraIdentifier(a.ref, ExtraScheme.REPOSITORY_URL, "https://hdl.handle.net/1/2", "x"),
      ExtraIdentifier(b.ref, ExtraScheme.REPOSITORY_URL, "https://hdl.handle.net/1/3", "x")
    )
    val c3 = IdComparison.of(WORK, SideIds.of(a, handles), SideIds.of(b, handles))
    assert(!c3.conflicts.contains(ErScheme.HANDLE), "different handles are never a conflict")
    assert(c3.support.contains("support.HANDLE.differ"))
    val urls = Vector(
      ExtraIdentifier(a.ref, ExtraScheme.REPOSITORY_URL, "https://example.org/p", "x"),
      ExtraIdentifier(b.ref, ExtraScheme.REPOSITORY_URL, "http://EXAMPLE.org/p/", "x")
    )
    val c4 = IdComparison.of(WORK, SideIds.of(a, urls), SideIds.of(b, urls))
    assert(!c4.matches.contains(ErScheme.REPOSITORY_URL), "plain URLs are supporting only")
    assert(c4.support.contains("support.REPOSITORY_URL.equal"))
  }

  test("one equal authoritative scheme does not hide a conflict in another") {
    val a = SideIds(
      Map(ErScheme.ORCID -> Vector("o1"), ErScheme.DBLP_PID -> Vector("1/1")),
      Vector.empty
    )
    val b = SideIds(
      Map(ErScheme.ORCID -> Vector("o1"), ErScheme.DBLP_PID -> Vector("2/2")),
      Vector.empty
    )
    val c = IdComparison.of(RESEARCHER, a, b)
    assertEquals(c.matches, Vector(ErScheme.ORCID))
    assertEquals(c.conflicts, Vector(ErScheme.DBLP_PID))
  }

  test("missing evidence is neither agreement nor disagreement") {
    val empty = SideIds(Map.empty, Vector.empty)
    val one = SideIds(Map(ErScheme.ORCID -> Vector("o1")), Vector.empty)
    val c = IdComparison.of(RESEARCHER, one, empty)
    assert(c.matches.isEmpty && c.conflicts.isEmpty && c.support.isEmpty)
    val s = Scorer.score(RESEARCHER, Map.empty)
    assertEquals(s.raw, Scorer.Base)
    assertEquals(s.contributions, Vector.empty)
    assertEquals(Scorer.score(WORK, Map.empty).raw, Scorer.Base)
  }

  private def pts(kind: CandidateEntityKind, f: Map[String, Double]): Double =
    Scorer.score(kind, f).raw - Scorer.Base

  test("researcher bins: every boundary") {
    def jw(v: Double) = pts(RESEARCHER, Map("name.jw" -> v))
    assertEquals(jw(0.97), 2.0)
    assertEquals(jw(0.969999), 1.0)
    assertEquals(jw(0.90), 1.0)
    assertEquals(jw(0.899999), 0.0)
    assertEquals(jw(0.80), 0.0)
    assertEquals(jw(0.799999), -3.0)
    def co(v: Double) = pts(RESEARCHER, Map("coauthor.jaccard" -> v, "coauthor.shared" -> 2.0))
    assertEquals(co(0.0), -0.5)
    assertEquals(co(0.000001), 0.5)
    assertEquals(co(0.199999), 0.5)
    assertEquals(co(0.2), 1.5)
    assertEquals(co(0.499999), 1.5)
    assertEquals(co(0.5), 3.0)
    assertEquals(pts(RESEARCHER, Map("name.familyEqual" -> 0.0)), -3.0)
    assertEquals(pts(RESEARCHER, Map("name.initialsCompatible" -> 0.0)), -1.5)
    assertEquals(pts(RESEARCHER, Map("name.firstGivenFull" -> 1.0)), 1.0)
    assertEquals(pts(RESEARCHER, Map("person.claimsWorkDoi" -> 1.0)), 3.0)
    def pos(d: Double) = pts(RESEARCHER, Map("work.doiEqual" -> 1.0, "position.absDiff" -> d))
    assertEquals(pos(0.0), 3.0)
    assertEquals(pos(1.0), -3.0)
    assertEquals(pos(2.0), -5.0)
    assertEquals(pts(RESEARCHER, Map("work.doiEqual" -> 0.0)), 0.0, "different works are neutral")
    assertEquals(pts(RESEARCHER, Map("work.doiEqual" -> 1.0)), 0.0, "no position: no evidence")
    assertEquals(pts(RESEARCHER, Map("coauthor.shared" -> 3.0, "name.tokenJaccard" -> 1.0)), 0.0)
  }

  test("work bins: every boundary") {
    def tj(v: Double) = pts(WORK, Map("title.tokenJaccard" -> v))
    assertEquals(tj(0.9), 3.0)
    assertEquals(tj(0.899999), 1.5)
    assertEquals(tj(0.7), 1.5)
    assertEquals(tj(0.4), -1.0)
    assertEquals(tj(0.399999), -4.0)
    def y(v: Double) = pts(WORK, Map("year.absDiff" -> v))
    assertEquals((y(0), y(1), y(2)), (0.5, 0.0, -2.0))
    def kj(v: Double) = pts(WORK, Map("authors.keyJaccard" -> v))
    assertEquals((kj(0.8), kj(0.5), kj(0.499999)), (2.0, 0.5, -2.0))
    def cnt(v: Double) = pts(WORK, Map("authors.countAbsDiff" -> v))
    assertEquals((cnt(0), cnt(1), cnt(2), cnt(3)), (0.5, 0.0, 0.0, -1.0))
    def ven(v: Double) = pts(WORK, Map("venue.tokenJaccard" -> v))
    assertEquals((ven(0.5), ven(0.1), ven(0.099999)), (0.5, 0.0, -0.5))
    assertEquals(pts(WORK, Map("title.exactEqual" -> 1.0, "authors.firstKeyEqual" -> 0.0)), 0.5)
  }

  test("p0 revision 2: the coauthor bonus bins need coauthor.shared >= 2") {
    def co(j: Double, shared: Option[Double]) =
      pts(RESEARCHER, Map("coauthor.jaccard" -> j) ++ shared.map("coauthor.shared" -> _))
    // one shared coauthor (a tiny coauthor set) never earns +1.5 or +3.0
    assertEquals(co(1.0, Some(1.0)), 0.25)
    assertEquals(co(0.5, Some(1.0)), 0.25)
    assertEquals(co(0.2, Some(1.9)), 0.25)
    assertEquals(co(1.0, None), 0.25, "shared absent: the bonus bins do not apply")
    assertEquals(co(0.0, Some(0.0)), -0.5)
    assertEquals(co(1.0, Some(2.0)), 3.0)
    assertEquals(co(0.3, Some(5.0)), 1.5)
    val rules = Scorer.score(RESEARCHER, Map("coauthor.jaccard" -> 1.0, "coauthor.shared" -> 1.0))
    assertEquals(
      rules.contributions.map(_.rule),
      Vector("w:coauthor.jaccard:gt0.0:+0.25:shared<2.0")
    )
    // a researcher ACCEPT without identifiers cannot rest on one shared coauthor: the strongest
    // name evidence plus a perfect Jaccard over one coauthor stays below the p0 accept threshold
    val f = Map(
      "name.jw" -> 1.0,
      "name.familyEqual" -> 1.0,
      "name.initialsCompatible" -> 1.0,
      "name.firstGivenFull" -> 1.0,
      "coauthor.jaccard" -> 1.0,
      "coauthor.shared" -> 1.0
    )
    assert(Scorer.score(RESEARCHER, f).confidence < ErFixtures.researcherPolicy.accept)
    assert(
      Scorer.score(RESEARCHER, f.updated("coauthor.shared", 2.0)).confidence >=
        ErFixtures.researcherPolicy.accept
    )
  }

  test("p0 revision 2: a DUPLICATE DOI group withholds the same-work bonus, not the penalties") {
    def pos(d: Double, dup: Boolean) =
      Scorer
        .score(
          RESEARCHER,
          Map("work.doiEqual" -> 1.0, "position.absDiff" -> d),
          doiGroupDuplicate = dup
        )
        .raw - Scorer.Base
    assertEquals(pos(0.0, false), 3.0)
    assertEquals(pos(0.0, true), 0.0)
    assertEquals(pos(1.0, true), -3.0)
    assertEquals(pos(2.0, true), -5.0)
    assert(
      Scorer
        .score(RESEARCHER, Map("work.doiEqual" -> 1.0, "position.absDiff" -> 0.0), true)
        .contributions
        .exists(_.rule.endsWith(":doi-group-duplicate"))
    )
  }

  test("confidence is the logistic of the raw score, rounded to 6 decimals; rules are recorded") {
    val s = Scorer.score(RESEARCHER, Map("name.jw" -> 1.0, "name.familyEqual" -> 1.0))
    assertEquals(s.raw, 1.0)
    assertEquals(s.confidence, 0.731059)
    assertEquals(
      s.contributions.map(_.rule),
      Vector("w:name.jw:ge0.97:+2.0", "w:name.familyEqual:eq1.0:+1.0")
    )
  }

  test("bands: every boundary (reject inclusive, accept inclusive, LLM band half-open)") {
    val p = ErFixtures.researcherPolicy
    assertEquals(p.band(0.10), Band.REJECT)
    assertEquals(p.band(0.100001), Band.UNRESOLVED)
    assertEquals(p.band(0.499999), Band.UNRESOLVED)
    assertEquals(p.band(0.50), Band.LLM)
    assertEquals(p.band(0.949999), Band.LLM)
    assertEquals(p.band(0.95), Band.ACCEPT)
    val gap = p.copy(llmMax = 0.90)
    assertEquals(gap.band(0.90), Band.UNRESOLVED)
    assertEquals(gap.band(0.94), Band.UNRESOLVED)
  }

  test(
    "a kind policy needs er-resolution-v1.<set>.<kind>; one kind's file never serves the other"
  ) {
    val er = EntityResolutionConfig("er-resolution-v1.p0r12.researcher", 0.95, 0.1, 0.5, 0.95)
    assert(KindPolicy.fromConfig(RESEARCHER, er).isRight)
    assert(KindPolicy.fromConfig(WORK, er).isLeft)
    assert(KindPolicy.fromConfig(RESEARCHER, er.copy(policyVersion = "er-fixture")).isLeft)
    assertEquals(right(KindPolicy.fromConfig(RESEARCHER, er)).thresholdSet, "p0r12")
  }

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  private def relabel(p: KindPolicy, to: String = "p0r12"): KindPolicy =
    p.copy(policyVersion = p.policyVersion.replace(".p0.", s".$to."), thresholdSet = to)

  test("the module's p0r12 configuration files load through core ConfigLoader (p0 thresholds)") {
    val r =
      right(LoadedPolicy.load(RESEARCHER, policyFile("er-resolution-v1.p0r12.researcher.conf")))
    assertEquals(r.policy, relabel(ErFixtures.researcherPolicy))
    val w = right(LoadedPolicy.load(WORK, policyFile("er-resolution-v1.p0r12.work.conf")))
    assertEquals(w.policy, relabel(ErFixtures.workPolicy))
    assert(LoadedPolicy.load(WORK, policyFile("er-resolution-v1.p0r12.researcher.conf")).isLeft)
    assertEquals(KindPolicy.CurrentThresholdSet, "p0r12")
  }

  test("P5 recovery: p0r12 has the p0r11 thresholds and effective values; only the label differs") {
    Vector(RESEARCHER -> "researcher", WORK -> "work").foreach { (k, n) =>
      val p12 = right(LoadedPolicy.load(k, policyFile(s"er-resolution-v1.p0r12.$n.conf")))
      val old = new String(Files.readAllBytes(policyFile(s"er-resolution-v1.p0r11.$n.conf")))
      // the retired p0r11 file, relabelled in a temporary copy, loads to exactly the p0r12 policy
      val p = Files.createTempFile("er-p0r11-relabelled", ".conf")
      Files.write(p, old.replace(".p0r11.", ".p0r12.").getBytes)
      assertEquals(right(LoadedPolicy.load(k, p)).policy, p12.policy, n)
    }
  }

  test(
    "ER-5 m6 .. P5 recovery: retired sets p0, p0r2 .. p0r11 are refused in every casing"
  ) {
    // superseded files: history, byte-identical, refused for new runs
    val sha0 =
      (n: String) => scholarchain.core.id.Hashing.sha256Hex(Files.readAllBytes(policyFile(n)))
    assertEquals(
      sha0("er-resolution-v1.p0r11.researcher.conf"),
      "7e07f2ba3966ad5bab4d11b9ed3e1740db2fa4b0b10837fd922829b978775524"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r11.work.conf"),
      "e2a2d0e7c733f88da5038a90444c3c04f84262dfc907dfdb0e7a0ae44fd533fb"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r10.researcher.conf"),
      "2d760039d2af1139479632475ad95b65ee679984b1ba44948bfb8fe670ee7d3d"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r10.work.conf"),
      "232b83c39e1e03398c873eeac1f09b3a1243f5b34f54c64e00d082737cb0bcf8"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r9.researcher.conf"),
      "6bc5075f9ac6844643e1da3ac4785f5810e30746b9012b86057e452bb797ea67"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r9.work.conf"),
      "9e68e887ac9c45c57b859bfa01ad6ec00017918bda3ad1c74301c905a5ced610"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r8.researcher.conf"),
      "0eda896502502f1c11437adcf04c82f7ac39f20b165f5e13372801033222ce97"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r8.work.conf"),
      "1163551595b9f6a213d6c6ec5ecc1a39ef96f51caead7a67eb7f1c7d388f6006"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r7.researcher.conf"),
      "63e2476d6c3a0cdc74373dc3a5fa9f8e2a90be6c9142f54e767ef235cd412b09"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r7.work.conf"),
      "ee74a06e4667315ae517a13ca6fd67fd9a42ef5af073b20834cf9c95fd63f6a1"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r6.researcher.conf"),
      "3df703b6330ff5d92212ac78e48e509420b966226e282906865564e5beebf4ee"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r6.work.conf"),
      "27fb48bc0df73f198851d0b532a37193f636e13c96ea1a57d5a766298ce81b85"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r5.researcher.conf"),
      "3133d5697f3c3bb6b0ddc1600672a0bb9f73de19d38b09e68327bbdde7e992d3"
    )
    assertEquals(
      sha0("er-resolution-v1.p0r5.work.conf"),
      "0349097a5e228612eecc169aa76fbef82c5080f181b312e21d07800a18a57e47"
    )
    assert(sha0("er-resolution-v1.p0r4.researcher.conf").startsWith("20211bc1"))
    assert(sha0("er-resolution-v1.p0r4.work.conf").startsWith("66d8012b"))
    assert(sha0("er-resolution-v1.p0r3.researcher.conf").startsWith("308da568"))
    assert(sha0("er-resolution-v1.p0r3.work.conf").startsWith("c89adf9a"))
    assert(sha0("er-resolution-v1.p0r2.researcher.conf").startsWith("5032c705"))
    assert(sha0("er-resolution-v1.p0r2.work.conf").startsWith("46596fab"))
    Vector(
      "p0r3",
      "P0R3",
      "p0R3",
      "p0r4",
      "P0R4",
      "p0R4",
      "p0r5",
      "P0R5",
      "p0R5",
      "P0r5",
      "p0r6",
      "P0R6",
      "p0R6",
      "P0r6",
      "p0r7",
      "P0R7",
      "p0R7",
      "p0r8",
      "P0R8",
      "p0R8",
      "p0r9",
      "P0R9",
      "p0R9",
      "p0r10",
      "P0R10",
      "p0R10",
      "P0r10",
      "p0r11",
      "P0R11",
      "p0R11",
      "P0r11"
    ).foreach { set =>
      assert(KindPolicy.isRetired(set), set)
      assert(KindPolicy.isRetiredVersion(s"er-resolution-v1.$set.work"), set)
      val er =
        EntityResolutionConfig(s"er-resolution-v1.$set.researcher", 0.95, 0.1, 0.5, 0.95)
      assert(KindPolicy.fromConfig(RESEARCHER, er).isLeft, set)
    }
    Vector(
      "p0",
      "p0r2",
      "p0r3",
      "p0r4",
      "p0r5",
      "p0r6",
      "p0r7",
      "p0r8",
      "p0r9",
      "p0r10",
      "p0r11"
    ).foreach { set =>
      Vector(RESEARCHER -> "researcher", WORK -> "work").foreach { (k, n) =>
        val r = LoadedPolicy.load(k, policyFile(s"er-resolution-v1.$set.$n.conf"))
        assert(r.left.exists(_.exists(_.contains("retired"))), s"$set $n: $r")
      }
    }
    Vector("p0", "P0", "p0r2", "P0R2", "p0R2", "P0r2").foreach { set =>
      assert(KindPolicy.isRetired(set), set)
      val er = EntityResolutionConfig(s"er-resolution-v1.$set.researcher", 0.95, 0.1, 0.5, 0.95)
      val r = KindPolicy.fromConfig(RESEARCHER, er)
      assert(r.left.exists(_.exists(_.contains("retired"))), s"$set: $r")
      // a rewritten configuration file with the variant label is refused by the loader too
      val src = new String(Files.readAllBytes(policyFile("er-resolution-v1.p0r12.researcher.conf")))
      val p = Files.createTempFile("er-retired", ".conf")
      Files.write(p, src.replace(".p0r12.", s".$set.").getBytes)
      assert(LoadedPolicy.load(RESEARCHER, p).isLeft, set)
      assert(KindPolicy.isRetiredVersion(s"er-resolution-v1.$set.researcher"), set)
      assert(KindPolicy.isRetiredVersion(s"ER-RESOLUTION-V1.$set"), set)
    }
    Vector("p0r12", "p0r20", "p0r1", "p1", "p0r").foreach(s => assert(!KindPolicy.isRetired(s), s))
    // ER-9d: the retired p0r10 message names its successor
    assert(KindPolicy.retiredMessage("p0r10").contains("p0r10: superseded by p0r11, ER-9d"))
    // P5 recovery: so does the retired p0r11 message
    assert(KindPolicy.retiredMessage("p0r11").contains("p0r11: superseded by p0r12"))
    assert(
      scholarchain.entityresolution.eval.Evaluation
        .combinedVersion(Vector(relabel(ErFixtures.researcherPolicy, "P0R2")))
        .isLeft
    )
    // the superseded files are kept byte-identical as history (SHA-256 cited by earlier runs)
    val sha =
      (n: String) => scholarchain.core.id.Hashing.sha256Hex(Files.readAllBytes(policyFile(n)))
    assert(sha("er-resolution-v1.p0.researcher.conf").startsWith("efcd5562"))
    assert(sha("er-resolution-v1.p0.work.conf").startsWith("d4bba1d0"))
    val kb = Vector(
      KindBlocking(RESEARCHER, "blocking-v1", 200, 50),
      KindBlocking(WORK, "blocking-v1", 200, 50)
    )
    val p0 = Vector(ErFixtures.researcherPolicy, ErFixtures.workPolicy)
    assertNotEquals(
      PolicyDescriptor.of(p0.map(relabel(_, "p0r2")), kb, "m").digest,
      PolicyDescriptor.of(p0.map(relabel(_)), kb, "m").digest
    )
  }

  test("core's threshold ordering rule rejects an incoherent band") {
    val src = new String(Files.readAllBytes(policyFile("er-resolution-v1.p0r12.work.conf")))
    val bad = src.replace("llmBandMin = 0.60", "llmBandMin = 0.99")
    val p = Files.createTempFile("er-bad", ".conf")
    Files.write(p, bad.getBytes)
    assert(LoadedPolicy.load(WORK, p).isLeft)
  }

  test("the policy digest changes with any threshold, the model version or a weight table") {
    val kb = Vector(
      KindBlocking(RESEARCHER, "blocking-v1", 200, 50),
      KindBlocking(WORK, "blocking-v1", 200, 50)
    )
    val ps = Vector(ErFixtures.researcherPolicy, ErFixtures.workPolicy)
    val d0 = PolicyDescriptor.of(ps, kb, "m")
    val d1 = PolicyDescriptor.of(
      Vector(ErFixtures.researcherPolicy.copy(accept = 0.96), ErFixtures.workPolicy),
      kb,
      "m"
    )
    val d2 = PolicyDescriptor.of(ps, kb, "n")
    assertNotEquals(d0.digest, d1.digest)
    assertNotEquals(d0.digest, d2.digest)
    assertEquals(d0.digest, PolicyDescriptor.of(ps.reverse, kb.reverse, "m").digest)
    assert(d0.weights.contains("R:name.jw:ge0.97:2.0"))
    // F4: blocking.maxBlockSize (and the other blocking parameters) are in the digest
    val d3 = PolicyDescriptor.of(ps, kb.updated(0, kb(0).copy(maxBlockSize = 100)), "m")
    assertNotEquals(d0.digest, d3.digest)
    val d4 = PolicyDescriptor.of(ps, kb.updated(1, kb(1).copy(coauthorContextMaxTeamSize = 9)), "m")
    assertNotEquals(d0.digest, d4.digest)
  }

  test("an old-style DataCite arXiv DOI keeps its subject class (lower-cased by DOI rules)") {
    assertEquals(IdRules.arxivOfDoi("10.48550/arxiv.math.gt/0309136"), Some("math.GT/0309136"))
    assertEquals(IdRules.arxivOfDoi("10.48550/arxiv.hep-th/9901001v2"), Some("hep-th/9901001"))
    assertEquals(IdRules.arxivOfDoi("10.48550/arxiv.2301.00001v3"), Some("2301.00001"))
    assertEquals(IdRules.arxivOfDoi("10.48550/arxiv.not-an-id"), None)
  }

  test("refs used in tests parse") {
    assertEquals(
      ref("mention:dblp:conf/fix/Example23a#1").value,
      "mention:dblp:conf/fix/Example23a#1"
    )
  }
