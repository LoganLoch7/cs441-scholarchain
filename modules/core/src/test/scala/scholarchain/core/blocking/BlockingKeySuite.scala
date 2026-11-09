package scholarchain.core.blocking

import scholarchain.core.Fixtures
import scholarchain.core.P4Fixtures
import scholarchain.core.id.{CodePointOrder, StableRef}

/** blocking-v1 test vectors of the entity-resolution-engineer specification (section 6), each with
  * its exact hand-computed expected value. Non-ASCII inputs are built from code points.
  */
class BlockingKeySuite extends munit.FunSuite:
  private def ref(s: String): StableRef = StableRef.parse(s).toOption.get

  private val workRef = ref("dblp:conf/example/Example2024")

  private def sig(
      names: Vector[String],
      coauthors: Vector[String] = Vector.empty,
      team: Option[Int] = None
  ): ResearcherSignature =
    ResearcherSignature(
      ref = P4Fixtures.mentionRef,
      refKind = RefKind.DBLP_MENTION,
      sourceRecordId = Fixtures.dblpRecord,
      displayNames = names,
      workRef = Some(workRef),
      position = Some(1),
      orcids = Vector.empty,
      dblpPids = Vector.empty,
      coauthorDisplayNames = coauthors,
      teamSize = team,
      affiliations = Vector.empty,
      claimedWorkDois = Vector.empty
    )

  private def k1(name: String): Vector[String] =
    Blocking.researcherKeys(sig(Vector(name))).keys.map(_.render)

  private def k2(name: String, oversize: String): Vector[String] =
    val (kind, payload) = oversize.splitAt(oversize.indexOf(':'))
    val key = BlockKey(kind, Blocking.Levels(kind), payload.drop(1))
    Blocking.researcherFallback(sig(Vector(name)), key, 50).map(_.render)

  private def nameVector(name: String, rn: String, rng: Option[String])(implicit
      loc: munit.Location
  ): Unit =
    test(s"name vector '$name' -> $rn, ${rng.getOrElse("no K2")}"):
      assertEquals(k1(name), Vector(rn))
      rng.foreach(r => assertEquals(k2(name, rn), Vector(r)))

  /** A string from code points; keeps this file ASCII (no non-ASCII literal can be altered). */
  private def cp(points: Int*): String = new String(points.toArray, 0, points.length)

  private val joao = "Jo" + cp(0xe3) + "o Gama 0001"
  private val soren = "S" + cp(0xf8) + "ren Kierkegaard"
  private val lukasz = cp(0x141) + "ukasz Kaiser"
  private val zoe = "Zo" + cp(0xeb) + " " + cp(0xc5) + "ngstr" + cp(0xf6) + "m"
  private val wangWei = cp(0x738b, 0x4f1f)
  private val gaku = cp(0x304c, 0x304f)

  nameVector("Wei Wang 0001", "rn:wang|w", Some("rng:wang|wei"))
  nameVector(joao, "rn:gama|j", Some("rng:gama|joao"))
  nameVector("Ho-Yin Mak", "rn:mak|h", Some("rng:mak|ho"))
  nameVector("Gabriel de Souza P. Moreira", "rn:moreira|g", Some("rng:moreira|gabriel"))
  nameVector("Thomas M. McDonald 0001", "rn:mcdonald|t", Some("rng:mcdonald|thomas"))
  nameVector("Martin Luther King Jr.", "rn:king|m", Some("rng:king|martin"))
  nameVector(soren, "rn:kierkegaard|s", Some("rng:kierkegaard|soren"))
  nameVector(lukasz, "rn:kaiser|l", Some("rng:kaiser|lukasz"))
  nameVector(zoe, "rn:angstrom|z", Some("rng:angstrom|zoe"))

  test("parsed names: homonym suffix kept as data, folds as specified"):
    assertEquals(
      NameFold.parseName("Wei Wang 0001"),
      Right(ParsedName(Vector("wei", "wang"), Some("0001")))
    )
    assertEquals(NameFold.fold(joao), "joao gama 0001")
    assertEquals(NameFold.fold("Ho-Yin Mak"), "ho yin mak")
    assertEquals(NameFold.fold(zoe), "zoe angstrom")
    assertEquals(zoe.codePointCount(0, zoe.length), 12, "built from single code points")
    assertEquals(
      NameFold.parseName("Martin Luther King Jr."),
      Right(ParsedName(Vector("martin", "luther", "king")))
    )

  test("'J. Smith' -> rn:smith|j; no K2, straight to K3"):
    assertEquals(k1("J. Smith"), Vector("rn:smith|j"))
    val s = sig(Vector("J. Smith"), Vector("Lujia Pan"), Some(2))
    val fallback = Blocking.researcherFallback(s, BlockKey("rn", 1, "smith|j"), 50)
    assertEquals(fallback.map(_.render), Vector("rnc:smith|j/pan|l"))

  test("CJK and kana single tokens: rt keys, dakuten kept"):
    assertEquals(k1(wangWei), Vector("rt:" + wangWei))
    assertEquals(k1(gaku), Vector("rt:" + gaku))
    assertEquals(NameFold.fold(gaku), gaku)
    val latinDecomposed = cp(0x61, 0x301) // a + combining acute (a Latin base)
    assertEquals(NameFold.fold(latinDecomposed), "a")
    val kanaDecomposed = cp(0x304b, 0x3099, 0x304f) // ka + combining dakuten (non-Latin), ku
    assertEquals(NameFold.fold(kanaDecomposed), gaku, "the dakuten is kept and recomposed")

  test("degenerate names: NAME_EMPTY, NAME_STOPLISTED, FAMILY_TOO_SHORT"):
    assertEquals(NameFold.parseName("?"), Left(DegenerateReason.NAME_EMPTY))
    assertEquals(NameFold.parseName("Anonymous"), Left(DegenerateReason.NAME_STOPLISTED))
    assertEquals(NameFold.parseName("et al."), Left(DegenerateReason.NAME_STOPLISTED))
    assertEquals(NameFold.parseName("Wei W."), Left(DegenerateReason.FAMILY_TOO_SHORT))
    val r = Blocking.researcherKeys(sig(Vector("Anonymous")))
    assertEquals(r, KeyResult(Vector.empty, Some(DegenerateReason.NAME_STOPLISTED)))

  test("displayOf: 'Wang, Wei' and given 'Jan' / family 'van der Berg'"):
    val wang = NameFold.displayOf(None, None, Some("Wang, Wei"))
    assertEquals(wang, Some("Wei Wang"))
    assertEquals(k1(wang.get), Vector("rn:wang|w"))
    val berg = NameFold.displayOf(Some("Jan"), Some("van der Berg"), None)
    assertEquals(berg, Some("Jan van der Berg"))
    assertEquals(k1(berg.get), Vector("rn:berg|j"))
    assertEquals(k2(berg.get, "rn:berg|j"), Vector("rng:berg|jan"))

  test("ORCID given 'Claudio', family 'Pomo' -> rn:pomo|c; rng:pomo|claudio"):
    val p = P4Fixtures.person.copy(givenNames = Some("Claudio"), familyName = Some("Pomo"))
    val s = ResearcherSignature.forPerson(p).get
    assertEquals(s.displayNames, Vector("Claudio Pomo"))
    assertEquals(
      Blocking.researcherKeys(s).keys.map(_.render),
      Vector("id-orcid:0000-0002-1825-0097", "rn:pomo|c")
    )
    val fallback = Blocking.researcherFallback(s, BlockKey("rn", 1, "pomo|c"), 50)
    assertEquals(fallback.map(_.render), Vector("rng:pomo|claudio"))
    val noK3 = Blocking.researcherFallback(s, BlockKey("rng", 2, "pomo|claudio"), 50)
    assertEquals(noK3, Vector.empty, "no coauthor context for SOURCE_PERSON")

  test("K3: 'Menglin Yang 0001' with coauthors Min Zhou 0006, Lujia Pan, Irwin King"):
    val coauthors = Vector("Min Zhou 0006", "Lujia Pan", "Irwin King")
    val s = sig(Vector("Menglin Yang 0001"), coauthors, Some(4))
    assertEquals(
      Blocking.researcherFallback(s, BlockKey("rn", 1, "yang|m"), 50).map(_.render),
      Vector("rng:yang|menglin")
    )
    assertEquals(
      Blocking.researcherFallback(s, BlockKey("rng", 2, "yang|menglin"), 50).map(_.render),
      Vector("rnc:yang|m/king|i", "rnc:yang|m/pan|l", "rnc:yang|m/zhou|m")
    )
    assertEquals(
      Blocking.researcherFallback(s, BlockKey("rng", 2, "yang|menglin"), 3),
      Vector.empty,
      "team size 4 > coauthorContextMaxTeamSize 3"
    )
    assertEquals(
      Blocking.researcherFallback(s, BlockKey("rnc", 3, "yang|m/king|i"), 50),
      Vector.empty,
      "K3 has no lower level (OVERSIZE_UNRESOLVED)"
    )

  test("single-token fallback rt -> rtc; rdp and identifier keys"):
    val s = sig(Vector(wangWei), Vector("Lujia Pan"), Some(2))
    assertEquals(
      Blocking.researcherFallback(s, BlockKey("rt", 1, wangWei), 50).map(_.render),
      Vector("rtc:" + wangWei + "/pan|l")
    )
    val withIds = sig(Vector("Wei Wang")).copy(
      workDoi = Some("10.1234/a|b"),
      orcids = Vector("0000-0002-1825-0097"),
      dblpPids = Vector("65/4423-1")
    )
    assertEquals(
      Blocking.researcherKeys(withIds).keys.map(k => k.render -> k.level),
      Vector(
        "id-dblp-pid:65/4423-1" -> 0,
        "id-orcid:0000-0002-1825-0097" -> 0,
        "rdp:1|10.1234/a|b" -> 1,
        "rn:wang|w" -> 1
      )
    )

  private def wsig(title: String, year: Option[Int], authors: Vector[String] = Vector.empty) =
    WorkSignature(
      ref = workRef,
      refKind = RefKind.DBLP_WORK,
      sourceRecordId = Fixtures.dblpRecord,
      title = title,
      year = year,
      dois = Vector.empty,
      arxivIds = Vector.empty,
      openalexIds = Vector.empty,
      authorDisplayNames = authors
    )

  private def wt(title: String, year: Option[Int]): Set[String] =
    Blocking.workKeys(wsig(title, year)).keys.map(_.render).toSet

  private val gnp = "Graph Neural Processes for Spatio-Temporal Extrapolation"
  private val gnpAll = "2023|graph neural processes spatio temporal extrapolation"

  test("title vector: Graph Neural Processes ..., 2023 (K1 and K2)"):
    val s = wsig(gnp, Some(2023))
    assertEquals(
      wt(gnp, Some(2023)),
      Set("wt:2023|graph neural processes", "wt:2022|graph neural processes")
    )
    val k2 = Blocking.workFallback(s, BlockKey("wt", 1, "2023|graph neural processes"))
    assertEquals(k2.map(_.render), Vector(s"wtf:$gnpAll"))
    val first = s.copy(authorDisplayNames = Vector("Junfeng Hu"))
    val k3 = Blocking.workFallback(first, BlockKey("wtf", 2, gnpAll))
    assertEquals(k3.map(_.render), Vector(s"wtv:$gnpAll/hu|j"))

  test("title vectors: markup removed; no year gives one '-' key"):
    assertEquals(
      wt("<i>In situ</i> analysis of the brain.", Some(2021)),
      Set("wt:2021|situ analysis brain", "wt:2020|situ analysis brain")
    )
    assertEquals(wt("On the Theory of Everything", None), Set("wt:-|theory everything"))

  test("degenerate titles: TITLE_GENERIC and TITLE_TOO_FEW_TOKENS keep identifier keys"):
    assertEquals(NameFold.titleDegenerate("Preface"), Some(DegenerateReason.TITLE_GENERIC))
    assertEquals(
      NameFold.titleDegenerate("Table of Contents"),
      Some(DegenerateReason.TITLE_GENERIC)
    )
    assertEquals(
      NameFold.titleDegenerate("Learning"),
      Some(DegenerateReason.TITLE_TOO_FEW_TOKENS)
    )
    val r = Blocking.workKeys(wsig("Preface", Some(2020)).copy(dois = Vector("10.1234/x")))
    assertEquals(r.keys, Vector(BlockKey("id-doi", 0, "10.1234/x")))
    assertEquals(r.degenerate, Some(DegenerateReason.TITLE_GENERIC))

  test("eligibility: one DBLP side; same-work DBLP mentions excluded; source pairs not eligible"):
    val a = P4Fixtures.mentionSignature
    val b = P4Fixtures.authorSignature
    val sameWork =
      a.copy(ref = ref("mention:dblp:conf/example/Example2024#2"), position = Some(2))
    val otherWork = sameWork.copy(workRef = Some(ref("dblp:conf/x/Other")))
    val person = ResearcherSignature.forPerson(P4Fixtures.person).get
    assert(Blocking.eligibleResearcher(a, b))
    assert(Blocking.eligibleResearcher(a, person))
    assert(!Blocking.eligibleResearcher(a, sameWork))
    assert(Blocking.eligibleResearcher(a, otherWork))
    assert(!Blocking.eligibleResearcher(b, person))
    assert(!Blocking.eligibleResearcher(a, a))
    val dblpWork = wsig(gnp, Some(2023))
    val source = WorkSignature.forSourceWork(P4Fixtures.sourceWork).get
    assert(Blocking.eligibleWork(dblpWork, source))
    assert(!Blocking.eligibleWork(source, source.copy(ref = ref("openalex:W2"))))

  test("coveredByIdentifierGroup: shared identifier and no conflict; conflicts always emitted"):
    val a = P4Fixtures.mentionSignature.copy(orcids = Vector("0000-0002-1825-0097"))
    val b = P4Fixtures.authorSignature
    assert(Blocking.coveredByIdentifierGroup(a, b))
    assert(!Blocking.coveredByIdentifierGroup(P4Fixtures.mentionSignature, b), "no identifier")
    val conflict = a.copy(dblpPids = Vector("1/2"))
    val other = b.copy(refKind = RefKind.DBLP_MENTION, dblpPids = Vector("3/4"))
    assert(!Blocking.coveredByIdentifierGroup(conflict, other), "pid conflict")
    val w1 = wsig(gnp, Some(2023)).copy(dois = Vector("10.1234/x"))
    assert(Blocking.coveredByIdentifierGroup(w1, w1.copy(arxivIds = Vector("2101.01234"))))
    assert(!Blocking.coveredByIdentifierGroup(w1, w1.copy(dois = Vector("10.1234/y"))))

  test("identity vectors: pairId, blockId and canonical order"):
    val m1 = ref("mention:dblp:conf/kdd/00010PK23#1")
    val m2 = ref("mention:dblp:conf/kdd/00010PK23#2")
    assertEquals(
      CandidatePair.pairId(CandidateEntityKind.RESEARCHER, m1, m2).value,
      "cand:v1:e947728630be5f527e0e8a847e663a6faa139d64b395d77a78a6e90905e586cb"
    )
    assertEquals(
      Blocking.blockId(BlockKey("rn", 1, "wang|w")).value,
      "block:v1:209bc902b8888386ea549d5be1d753799610e3f0785d2257957a5710997ac389"
    )
    val oa = ref("openalex:W1")
    assertEquals(CandidatePair.canonical(oa, m1), Some((m1, oa)))
    assertEquals(CandidatePair.canonical(m1, m1), None)
    assert(CodePointOrder.compare(m1.value, oa.value) < 0, "0x6D < 0x6F")
