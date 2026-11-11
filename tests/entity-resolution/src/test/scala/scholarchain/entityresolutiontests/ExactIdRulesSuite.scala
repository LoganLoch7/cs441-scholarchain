package scholarchain.entityresolutiontests

import scholarchain.core.blocking.{CandidateEntityKind, CandidateSignature, ResearcherSignature}
import scholarchain.core.blocking.WorkSignature
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome}
import scholarchain.core.validation.Normalize
import scholarchain.entityresolution.resolve.{AdjudicatorReply, ErScheme, ExtraIdentifier}
import scholarchain.entityresolution.resolve.{ExtraScheme, IdComparison, IdRules, MatchPath}
import scholarchain.entityresolution.resolve.SideIds
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 1: exact-identifier normalisation, entity-type compatibility, and the rule that an
// authoritative-identifier conflict is never ACCEPTED whatever the name / title similarity.
class ExactIdRulesSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK

  private def cmp(
      kind: CandidateEntityKind,
      a: CandidateSignature,
      b: CandidateSignature,
      extras: Vector[ExtraIdentifier] = Vector.empty
  ): IdComparison =
    IdComparison.of(kind, SideIds.of(a, extras), SideIds.of(b, extras))

  private def extra(r: String, scheme: ExtraScheme, raw: String): ExtraIdentifier =
    ExtraIdentifier(ref(r), scheme, raw, "et-test")

  private def norm(raw: String): String = Normalize.doi(raw)._1.value.get

  private def arxivPair(x: String, y: String): IdComparison =
    cmp(W, wsig("dblp:conf/et/X1", arxiv = Vector(x)), wsig("openalex:W2", arxiv = Vector(y)))

  test("DOI resolver prefixes, doi: and letter case normalise to one value") {
    val forms = Vector(
      "https://doi.org/10.5555/ABC.Def",
      "doi:10.5555/abc.DEF",
      " HTTP://DX.DOI.ORG/10.5555/Abc.def "
    )
    val normalized = forms.map(f => Normalize.doi(f)._1.value).distinct
    assertEquals(normalized, Vector(Some("10.5555/abc.def")))
    val a = wsig("dblp:conf/et/D1", dois = Vector(norm(forms(0))))
    val b = wsig("openalex:W1", dois = Vector(norm(forms(2))))
    val c = cmp(W, a, b)
    assertEquals(c.matches, Vector(ErScheme.DOI))
    assert(c.conflicts.isEmpty, c)
  }

  test("arXiv versions of one identifier match on the base and never conflict") {
    val pairs = Vector(
      "2101.01234v1" -> "2101.01234v12",
      "2101.01234v10" -> "2101.01234v2",
      "2101.01234" -> "2101.01234v3",
      "hep-th/9901001v2" -> "hep-th/9901001"
    )
    pairs.foreach { (x, y) =>
      val c = arxivPair(x, y)
      assertEquals(c.matches, Vector(ErScheme.ARXIV), s"$x vs $y")
      assert(c.conflicts.isEmpty, s"$x vs $y: $c")
    }
    val diff = arxivPair("2101.01234v1", "2101.01235v1")
    assertEquals(diff.conflicts, Vector(ErScheme.ARXIV))
    assert(diff.matches.isEmpty, diff)
  }

  test("a DataCite arXiv DOI is the arXiv identifier and never a DOI conflict") {
    val a = wsig("dblp:conf/et/X2", dois = Vector(norm("10.48550/arXiv.2101.01234")))
    val b = wsig(
      "openalex:W3",
      dois = Vector("10.1145/3580305.3599001"),
      arxiv = Vector("2101.01234v3")
    )
    val c = cmp(W, a, b)
    assertEquals(c.matches, Vector(ErScheme.ARXIV))
    assert(!c.conflicts.contains(ErScheme.DOI), c)
  }

  test("an old-style DataCite arXiv DOI with a subject class is still the arXiv ID") {
    // arXiv's canonical pre-2007 form keeps an upper-case subject class: math.GT/0309136. Its
    // DataCite DOI 10.48550/arXiv.math.GT/0309136 is lower-cased by DOI normalisation.
    val arxiv = Normalize.arxiv("math.GT/0309136")._1.value
    assertEquals(arxiv, Some("math.GT/0309136"), "precondition: a valid arXiv identifier")
    val a = wsig("dblp:conf/et/X3", dois = Vector(norm("10.48550/arXiv.math.GT/0309136")))
    val b = wsig("openalex:W4", dois = Vector("10.1007/s00222-003-0001-0"), arxiv = arxiv.toVector)
    val c = cmp(W, a, b)
    assert(!c.conflicts.contains(ErScheme.DOI), s"a DataCite arXiv DOI gave a DOI conflict: $c")
    assertEquals(c.matches, Vector(ErScheme.ARXIV))
  }

  test("ORCID: URL prefix and lower-case x normalise; a bad check digit is missing") {
    val lowerUrl = s"https://orcid.org/${orcidC.toLowerCase}"
    assertEquals(Normalize.orcid(lowerUrl)._1.value, Some(orcidC))
    assertEquals(Normalize.orcid(orcidBadCheck)._1.value, None)
    val w = dblpWork(
      "conf/et/O1",
      "Orcid Normalisation Paper",
      Some("10.5555/o1"),
      Vector(
        "Ann Badcheck" -> Vector(orc -> orcidBadCheck),
        "Bea Lowerx" -> Vector(orc -> lowerUrl)
      )
    )
    val bad = researcherSig(ResearcherSignature.forDblpMention(w, 1).get)
    val lower = researcherSig(ResearcherSignature.forDblpMention(w, 2).get)
    assert(bad.researcher.get.orcids.isEmpty, "an invalid ORCID must not become a value")
    assertEquals(lower.researcher.get.orcids, Vector(orcidC))
    val missing = cmp(R, bad, rsig("source-author:openalex:W5#1", orcids = Vector(orcidA)))
    assert(missing.conflicts.isEmpty && missing.matches.isEmpty, missing)
    val matched = cmp(R, lower, rsig("source-author:openalex:W5#2", orcids = Vector(orcidC)))
    assertEquals(matched.matches, Vector(ErScheme.ORCID))
  }

  test("OpenAlex work IDs conflict when disjoint; an OpenAlex author ID is never a work ID") {
    val a = wsig("openalex:W6", openalex = Vector("W6"))
    val b = wsig("dblp:conf/et/X4", openalex = Vector("W7"))
    assertEquals(cmp(W, a, b).conflicts, Vector(ErScheme.OPENALEX_WORK))
    val w = oaWork(
      "W3000000001",
      "Author Ids Are Not Work Ids",
      None,
      Vector("Cy Example" -> Vector.empty),
      extraIds = Vector(IdentifierScheme.OPENALEX -> "https://openalex.org/A5000000001")
    )
    val s = workSig(WorkSignature.forSourceWork(w).get)
    assertEquals(s.work.get.openalexIds, Vector("W3000000001"))
    assertEquals(SideIds.of(s, Vector.empty).get(ErScheme.OPENALEX_WORK), Vector("W3000000001"))
  }

  test("OpenAlex author and Semantic Scholar author IDs are supporting evidence only") {
    val a = SideIds(
      Map(
        ErScheme.OPENALEX_AUTHOR -> Vector("A1"),
        ErScheme.SEMANTIC_SCHOLAR_AUTHOR -> Vector("11")
      ),
      Vector.empty
    )
    val b = SideIds(
      Map(
        ErScheme.OPENALEX_AUTHOR -> Vector("A2"),
        ErScheme.SEMANTIC_SCHOLAR_AUTHOR -> Vector("12")
      ),
      Vector.empty
    )
    val differ = IdComparison.of(R, a, b)
    assert(differ.conflicts.isEmpty, s"algorithmic author IDs must never conflict: $differ")
    assert(differ.matches.isEmpty, differ)
    val same = IdComparison.of(R, a, a)
    assert(same.matches.isEmpty, s"algorithmic author IDs must never be EXACT_ID: $same")
    assert(same.support.contains("support.OPENALEX_AUTHOR.equal"), same)
  }

  test("schemes of the other entity kind are never compared") {
    val a = SideIds(
      Map(ErScheme.DOI -> Vector("10.5555/x"), ErScheme.ORCID -> Vector(orcidA)),
      Vector.empty
    )
    val b = SideIds(
      Map(ErScheme.DOI -> Vector("10.5555/y"), ErScheme.ORCID -> Vector(orcidB)),
      Vector.empty
    )
    assertEquals(IdComparison.of(R, a, b).conflicts, Vector(ErScheme.ORCID))
    assertEquals(IdComparison.of(W, a, b).conflicts, Vector(ErScheme.DOI))
    val sameDoi = SideIds(Map(ErScheme.DOI -> Vector("10.5555/x")), Vector.empty)
    assert(IdComparison.of(R, sameDoi, sameDoi).matches.isEmpty, "a DOI never matches researchers")
  }

  test("extra identifiers of an incompatible entity type or invalid syntax are dropped") {
    val m = "mention:dblp:conf/et/X5#1"
    val sa = "source-author:openalex:W8#1"
    val w = "dblp:conf/et/X5"
    val hex = "0123456789abcdef0123456789abcdef01234567"
    val extras = Vector(
      extra(m, ExtraScheme.REPOSITORY_URL, "https://doi.org/10.5555/x5"),
      extra(m, ExtraScheme.SEMANTIC_SCHOLAR_PAPER, hex),
      extra(m, ExtraScheme.SEMANTIC_SCHOLAR_AUTHOR, "123"),
      extra(sa, ExtraScheme.SEMANTIC_SCHOLAR_CORPUS, "0123"),
      extra(w, ExtraScheme.SEMANTIC_SCHOLAR_AUTHOR, "123"),
      extra(w, ExtraScheme.SEMANTIC_SCHOLAR_PAPER, hex.dropRight(1)),
      extra(w, ExtraScheme.REPOSITORY_URL, "ftp://example.org/x5")
    )
    val onMention = SideIds.of(rsig(m), extras)
    assert(onMention.values.isEmpty, onMention)
    assertEquals(
      onMention.ignored,
      Vector(
        "incompatible:DOI",
        "incompatible:SEMANTIC_SCHOLAR_AUTHOR",
        "incompatible:SEMANTIC_SCHOLAR_PAPER"
      )
    )
    val onAuthor = SideIds.of(rsig(sa), extras)
    assertEquals(onAuthor.ignored, Vector("invalid:SEMANTIC_SCHOLAR_CORPUS"))
    assert(onAuthor.values.isEmpty, onAuthor)
    val onWork = SideIds.of(wsig(w), extras)
    assert(onWork.values.isEmpty, onWork)
    assertEquals(
      onWork.ignored,
      Vector(
        "incompatible:SEMANTIC_SCHOLAR_AUTHOR",
        "invalid:REPOSITORY_URL",
        "invalid:SEMANTIC_SCHOLAR_PAPER"
      )
    )
  }

  test("Semantic Scholar paper SHAs are case-insensitive; corpus IDs are another namespace") {
    val hex = "0123456789abcdef0123456789abcdef01234567"
    val a = "dblp:conf/et/X6"
    val b = "openalex:W9"
    def s2(x: (ExtraScheme, String), y: (ExtraScheme, String)): IdComparison =
      cmp(W, wsig(a), wsig(b), Vector(extra(a, x._1, x._2), extra(b, y._1, y._2)))
    val paper = ExtraScheme.SEMANTIC_SCHOLAR_PAPER
    val corpus = ExtraScheme.SEMANTIC_SCHOLAR_CORPUS
    assertEquals(
      s2(paper -> hex.toUpperCase, paper -> hex).matches,
      Vector(ErScheme.SEMANTIC_SCHOLAR_PAPER)
    )
    assertEquals(
      s2(paper -> hex, paper -> hex.reverse).conflicts,
      Vector(ErScheme.SEMANTIC_SCHOLAR_PAPER)
    )
    val namespaces = s2(paper -> hex, corpus -> "215416146")
    assert(namespaces.conflicts.isEmpty, s"paper SHA vs corpus ID is not a conflict: $namespaces")
  }

  test("repository URLs are classified by the SPEC URL rule") {
    assertEquals(
      IdRules.classifyUrl("HTTP://DX.DOI.ORG/10.5555/ABC#frag"),
      Some(IdRules.Url.Doi("10.5555/abc"))
    )
    assertEquals(
      IdRules.classifyUrl("https://arxiv.org/pdf/2101.01234v2.pdf"),
      Some(IdRules.Url.Arxiv("2101.01234"))
    )
    assertEquals(
      IdRules.classifyUrl("https://arxiv.org/abs/2101.01234v1?context=cs"),
      Some(IdRules.Url.Arxiv("2101.01234"))
    )
    assertEquals(
      IdRules.classifyUrl(" https://hdl.handle.net/1234/5678/ "),
      Some(IdRules.Url.Handle("1234/5678"))
    )
    assertEquals(
      IdRules.classifyUrl("http://Example.ORG/Paper/?q=1#x"),
      Some(IdRules.Url.Other("https://example.org/Paper"))
    )
    assertEquals(
      IdRules.classifyUrl("https://doi.org/not-a-doi"),
      Some(IdRules.Url.Other("https://doi.org/not-a-doi"))
    )
    assertEquals(IdRules.classifyUrl("ftp://example.org/x"), None)
    assertEquals(IdRules.classifyUrl("example.org/x"), None)
  }

  test("handles are EXACT_ID without conflicts; plain URLs are support only") {
    val a = "dblp:conf/et/U1"
    val b = "openalex:W10"
    val url = ExtraScheme.REPOSITORY_URL
    def urls(x: String, y: String, sb: CandidateSignature = wsig(b)): IdComparison =
      cmp(W, wsig(a), sb, Vector(extra(a, url, x), extra(b, url, y)))
    val handle = urls("https://hdl.handle.net/1/2", "http://hdl.handle.net/1/2/")
    assertEquals(handle.matches, Vector(ErScheme.HANDLE))
    val twoHandles = urls("https://hdl.handle.net/1/2", "https://hdl.handle.net/1/3")
    assert(twoHandles.conflicts.isEmpty && twoHandles.matches.isEmpty, twoHandles)
    val plain = urls("https://example.org/p", "http://EXAMPLE.org/p/")
    assert(plain.matches.isEmpty, s"a plain URL is never EXACT_ID: $plain")
    assert(plain.support.contains("support.REPOSITORY_URL.equal"), plain)
    val withDoi = wsig(b, dois = Vector("10.5555/u1"))
    val viaDoi = urls("https://doi.org/10.5555/U1", "https://example.org/u1", withDoi)
    assertEquals(viaDoi.matches, Vector(ErScheme.DOI))
  }

  // ------------------------------------------------------------------ decisions

  private val conflictTitle = "Exact Duplicate Titles Are Not Identity Evidence"
  private val mC = mention("conf/et/Cf1")
  private val aC = oaAuthor("W8000000001")
  private val conflictData = Data(
    Vector(
      dblpWork(
        "conf/et/Cf1",
        conflictTitle,
        Some("10.5555/cf1"),
        Vector("Grace Hopperton" -> Vector(orc -> orcidA), "Hal Coauthorson" -> Vector.empty)
      )
    ),
    sourceWorks = Vector(
      oaWork(
        "W8000000001",
        conflictTitle,
        Some("10.5555/cf1"),
        Vector("Grace Hopperton" -> Vector(orc -> orcidB), "Hal Coauthorson" -> Vector.empty)
      )
    ),
    candidatePairs = Vector(mC -> aC)
  )

  test("an ORCID conflict is CONFLICT although name, coauthors, DOI and position agree") {
    val d = byRefs(decide(conflictData, ctx(R)), mC, aC)
    assertEquals(d.features.get("work.doiEqual"), Some(1.0), "precondition: same work")
    assertEquals(d.features.get("position.absDiff"), Some(0.0), "precondition: same position")
    assertEquals(d.features.get("name.familyEqual"), Some(1.0), "precondition: same name")
    assertEquals(d.decision.decision, MatchOutcome.CONFLICT)
    assertEquals(d.path, MatchPath.EXACT_ID)
    assert(d.decision.reasonCodes.contains("ORCID_CONFLICT"), d.decision.reasonCodes)
  }

  test("a conflict is never sent to the LLM, even when every pair is in the band") {
    val adj = ScriptedAdjudicator(
      "et-double-accept-all",
      in =>
        AdjudicatorReply.Output(
          s"""{"schemaVersion":"er-adjudicate-output-v1","pairId":"${in.pairId}",""" +
            """"decision":"accept","confidence":1.0,"citedFields":[],"reasonCodes":[],""" +
            """"identifiers":[]}"""
        )
    )
    val c = ctx(R, policy = Some(widePolicy(R)), adjudicator = adj)
    val d = byRefs(decide(conflictData, c), mC, aC)
    assertEquals(d.decision.decision, MatchOutcome.CONFLICT)
    assert(!adj.seen.exists(_.pairId == d.pair.pairId.value), "a CONFLICT pair was sent")
  }

  test("a work DOI conflict is CONFLICT although title, authors and year are identical") {
    val title = "Identical Titles With Different Digital Object Identifiers"
    val authors = Vector("Ivy Example" -> Vector.empty, "Jo Example" -> Vector.empty)
    val data = Data(
      Vector(dblpWork("conf/et/Wc1", title, Some("10.5555/wc1"), authors)),
      sourceWorks = Vector(oaWork("W8000000002", title, Some("10.5555/wc2"), authors)),
      candidatePairs = Vector("dblp:conf/et/Wc1" -> "openalex:W8000000002")
    )
    val d = byRefs(decide(data, ctx(W)), "dblp:conf/et/Wc1", "openalex:W8000000002")
    assertEquals(d.features.get("title.exactEqual"), Some(1.0), "precondition")
    assertEquals(d.decision.decision, MatchOutcome.CONFLICT)
    assert(d.decision.reasonCodes.contains("DOI_CONFLICT"), d.decision.reasonCodes)
  }

  test("one shared ORCID does not override a DBLP pid conflict") {
    def w(key: String, title: String, doi: String, p: String) =
      dblpWork(
        key,
        title,
        Some(doi),
        Vector("Kim Pidmatch" -> Vector(pid -> s"https://dblp.org/pid/$p", orc -> orcidC))
      )
    val data = Data(
      Vector(
        w("conf/et/Pm1", "First Paper On Pid Conflicts", "10.5555/pm1", "71/71"),
        w("conf/et/Pm2", "Second Paper On Pid Conflicts", "10.5555/pm2", "72/72")
      )
    )
    val d = byRefs(decide(data, ctx(R)), mention("conf/et/Pm1"), mention("conf/et/Pm2"))
    assertEquals(d.decision.decision, MatchOutcome.CONFLICT)
    assert(d.decision.reasonCodes.contains("DBLP_PID_CONFLICT"), d.decision.reasonCodes)
    assert(d.decision.reasonCodes.contains("ORCID_MATCH"), d.decision.reasonCodes)
  }

  test("a missing name feature never triggers the name guard; a present one does") {
    def dw(key: String, doi: String, name: String, o: String) =
      dblpWork(key, s"Guard Test Paper $key", Some(doi), Vector(name -> Vector(orc -> o)))
    def ow(wid: String, doi: String, name: String, o: String) =
      oaWork(wid, s"Guard Test Paper $wid", Some(doi), Vector(name -> Vector(orc -> o)))
    val data = Data(
      Vector(
        dw("conf/et/Gn1", "10.5555/gn1", "Hopperton", orcidD),
        dw("conf/et/Gn3", "10.5555/gn3", "Ann Hopperton", orcidE)
      ),
      sourceWorks = Vector(
        ow("W8000000003", "10.5555/gn2", "Xu Wang", orcidD),
        ow("W8000000004", "10.5555/gn4", "Xu Wang", orcidE)
      )
    )
    val ds = decide(data, ctx(R))
    val missing = byRefs(ds, mention("conf/et/Gn1"), oaAuthor("W8000000003"))
    assert(!missing.features.contains("name.familyEqual"), s"precondition: ${missing.features}")
    assertEquals(missing.decision.decision, MatchOutcome.ACCEPTED)
    assertEquals(missing.decision.reasonCodes, Vector("ORCID_MATCH"))
    val present = byRefs(ds, mention("conf/et/Gn3"), oaAuthor("W8000000004"))
    assertEquals(present.features.get("name.familyEqual"), Some(0.0), "precondition")
    assert(present.features.get("name.jw").exists(_ < 0.80), s"precondition: ${present.features}")
    assertEquals(present.decision.decision, MatchOutcome.UNRESOLVED)
    assert(present.decision.reasonCodes.contains("ID_NAME_INCOMPATIBLE"), present.decision)
  }
