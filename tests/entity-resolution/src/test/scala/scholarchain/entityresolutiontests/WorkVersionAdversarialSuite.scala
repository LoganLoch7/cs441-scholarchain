package scholarchain.entityresolutiontests

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome}
import scholarchain.core.model.{DblpRecordType, SourceWork, WorkRecord}
import scholarchain.core.validation.Normalize
import scholarchain.entityresolution.resolve.{AdjudicatorReply, ClusterConstraint, Clustering}
import scholarchain.entityresolution.resolve.{Decided, MatchPath, RunContext}
import scholarchain.entityresolutiontests.ErKit.*

// ER-5 human ruling (SPEC 24.3), work-version semantics v1: distinct publication objects are
// distinct works (REJECTED on every path); partial evidence is never ACCEPTED and never sent to
// the LLM; arXiv revisions of one base are one work; duplicate catalog records are one work; year
// or venue disagreement alone establishes nothing; two publisher DOIs stay CONFLICT.
class WorkVersionAdversarialSuite extends munit.FunSuite:
  private val W = CandidateEntityKind.WORK
  private val authors = Vector("Una Versioned" -> noIds, "Vic Versioned" -> noIds)
  private val more = authors :+ ("Wes Versioned" -> noIds)

  // A DBLP record (sidecar type inproceedings, a published RECORD under p0r6) or, with `corr`, a
  // DBLP CoRR record (`journals/corr/...`, a preprint RECORD; SPEC 25.2).
  private def dblp(
      key: String,
      title: String,
      doi: Option[String],
      arxiv: Option[String] = None,
      corr: Boolean = false
  ) =
    val w = dblpWork(if corr then s"journals/corr/$key" else s"conf/et/$key", title, doi, authors)
    w.copy(arxivId = arxiv.map(a => Normalize.arxiv(a)._1))

  private def oa(
      wid: String,
      title: String,
      doi: Option[String],
      arxiv: Option[String] = None,
      year: Option[Int] = Some(2023),
      venue: Option[String] = None,
      names: Vector[Author] = authors
  ): SourceWork =
    val ids = arxiv.toVector.map(a => IdentifierScheme.ARXIV -> s"arXiv:$a")
    val w = oaWork(wid, title, doi, names, year = year, extraIds = ids)
    venue.fold(w)(v => w.copy(venueText = Some(v)))

  private def pairOf(d: WorkRecord, s: SourceWork) =
    d.workId.value -> s.sourceRecordId.value

  private def decideOne(d: WorkRecord, s: SourceWork, c: RunContext = ctx(W)): Decided =
    val data = Data(Vector(d), sourceWorks = Vector(s), candidatePairs = Vector(pairOf(d, s)))
    val (x, y) = pairOf(d, s)
    byRefs(decide(data, c), x, y)

  // every work-version and provisional work code (WORK_VERSION_*, WORK_YEAR_AND_VENUE_DISAGREE)
  private def versionCodes(d: Decided) = d.decision.reasonCodes.filter(_.startsWith("WORK_"))

  test("a preprint and its published article sharing an arXiv ID are REJECTED (EXACT_ID path)") {
    val title = "Version Semantics For Preprints And Articles"
    val d = decideOne(
      dblp("Pv1", title, Some("10.5555/pv1"), Some("2201.01234v1")),
      oa("W9100000001", title, None, Some("2201.01234v2"))
    )
    assert(d.decision.reasonCodes.contains("ARXIV_MATCH"), s"precondition: ${d.decision}")
    assertEquals(d.path, MatchPath.EXACT_ID)
    assertEquals(d.decision.decision, MatchOutcome.REJECTED)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
  }

  test("a DataCite arXiv DOI preprint against its published DOI is REJECTED, not CONFLICT") {
    val title = "Version Semantics For DataCite Preprints"
    val d = decideOne(
      dblp("Pv2", title, Some("10.5555/pv2"), Some("2201.02222v1")),
      oa("W9100000002", title, Some("10.48550/arXiv.2201.02222"))
    )
    assertEquals(d.decision.decision, MatchOutcome.REJECTED)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
  }

  test("a preprint-server DOI against a publisher DOI is REJECTED as distinct, not CONFLICT") {
    // SPEC 24.3: DISTINCT covers a preprint-server DOI (10.1101/...) with no publisher DOI against
    // a publisher DOI; the authoritative CONFLICT row covers two different PUBLISHER DOIs only.
    val title = "Version Semantics For Preprint Server Records"
    val d = decideOne(
      dblp("Pv3", title, Some("10.5555/pv3")),
      oa("W9100000003", title, Some("10.1101/2023.01.01.000003"))
    )
    assertEquals(d.decision.decision, MatchOutcome.REJECTED, d.decision.reasonCodes)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
  }

  test("two different publisher DOIs (conference vs journal) stay CONFLICT") {
    val title = "Version Semantics For Conference And Journal"
    val d = decideOne(
      dblp("Pv4", title, Some("10.5555/pv4a")),
      oa("W9100000004", title, Some("10.5555/pv4b"))
    )
    assertEquals(d.decision.decision, MatchOutcome.CONFLICT)
    assert(d.decision.reasonCodes.contains("DOI_CONFLICT"), d.decision.reasonCodes)
  }

  // p0r6 (SPEC 25.2): an inproceedings record with only an arXiv ID is MIXED; the DBLP side of a
  // pure preprint pair is therefore a CoRR record, as in the ruling (arXiv revisions = one preprint)
  test("arXiv revisions v1 and v2 of one base are ONE preprint work") {
    val title = "Version Semantics For Arxiv Revisions"
    val d = decideOne(
      dblp("abs-2201-05555", title, None, Some("2201.05555v1"), corr = true),
      oa("W9100000005", title, None, Some("2201.05555v2"))
    )
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.reasonCodes)
    assertEquals(d.decision.reasonCodes, Vector("ARXIV_MATCH"))
  }

  test("duplicate catalog records (one DOI, other year and venue) are one work") {
    val title = "Version Semantics For Duplicate Catalog Records"
    val d = decideOne(
      dblp("Pv6", title, Some("10.5555/pv6")),
      oa("W9100000006", title, Some("10.5555/pv6"), year = Some(2024))
    )
    assert(d.features.get("year.absDiff").contains(1.0), s"precondition: ${d.features}")
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.reasonCodes)
    assertEquals(versionCodes(d), Vector.empty)
  }

  // p0r6 (SPEC 25.2): year AND venue disagreeing is the named provisional rule, not version identity
  test("year or venue alone establishes nothing; together only the provisional UNRESOLVED") {
    val title = "Version Semantics For Years And Venues"
    def run(key: String, wid: String, year: Int, venue: Option[String]) =
      decideOne(dblp(key, title, None), oa(wid, title, None, year = Some(year), venue = venue))
    val yearOnly = run("Pv7", "W9100000007", 2024, Some("ETCONF"))
    assertEquals(versionCodes(yearOnly), Vector.empty, yearOnly.decision.reasonCodes)
    val venueOnly = run("Pv8", "W9100000008", 2023, None)
    assert(venueOnly.features.get("venue.tokenJaccard").exists(_ < 0.1), "precondition")
    assertEquals(versionCodes(venueOnly), Vector.empty, venueOnly.decision.reasonCodes)
    val both = run("Pv9", "W9100000009", 2024, None)
    assertEquals(versionCodes(both), Vector("WORK_YEAR_AND_VENUE_DISAGREE"))
    assertEquals(both.decision.decision, MatchOutcome.UNRESOLVED)
    val rule = "guard.work-provisional:year-and-venue-disagree"
    assert(both.decision.rulesFired.contains(rule), both.decision.rulesFired)
  }

  // ER-6 M-1 (human ruling 4, SPEC 24.11): identifier-type distinctness holds in EVERY title band
  private val distinctRule = "guard.work-version:distinct:preprint-vs-publisher-doi"

  private def assertDistinct(d: Decided, band: String): Unit =
    assertEquals(d.decision.decision, MatchOutcome.REJECTED, d.decision.reasonCodes)
    assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
    assert(d.decision.rulesFired.contains(s"$distinctRule:$band"), d.decision.rulesFired)

  test("dissimilar titles: a preprint against a publisher DOI is still distinct (REJECTED)") {
    val d = decideOne(
      dblp("Pva", "Graph Partitioning With Spectral Methods", Some("10.5555/pva")),
      oa("W9100000010", "Learning Rates For Stochastic Optimisers", None, Some("2201.07777"))
    )
    assertDistinct(d, "title-dissimilar")
  }

  test("a shared arXiv ID at title Jaccard ~0.6 with one publisher DOI is never ACCEPTED") {
    val d = decideOne(
      dblp("Pvd", "Quantum Lattice Sieve Methods", Some("10.5555/pvd"), Some("2202.01111v1")),
      oa("W9100000013", "Quantum Lattice Sieve Heuristics", None, Some("2202.01111v2"))
    )
    val j = d.features.get("title.tokenJaccard")
    assert(j.exists(x => x >= 0.5 && x < 0.9), s"precondition: Jaccard in [0.5, 0.9): $j")
    assert(d.decision.reasonCodes.contains("ARXIV_MATCH"), "precondition: the arXiv ID is shared")
    assertEquals(d.path, MatchPath.EXACT_ID)
    assertDistinct(d, "title-dissimilar")
  }

  test("a shared arXiv ID without any title feature and one publisher DOI is never ACCEPTED") {
    val d = decideOne(
      dblp("Pve", "Of", Some("10.5555/pve"), Some("2202.02222v1")),
      oa("W9100000014", "On", None, Some("2202.02222v1"))
    )
    assert(!d.features.contains("title.tokenJaccard"), s"precondition: ${d.features}")
    assertDistinct(d, "title-absent")
  }

  test("arXiv-only vs publisher DOI, no shared ID, high score: an LLM accept never wins") {
    val adj = ScriptedAdjudicator(
      "et-double-accept-all",
      in =>
        AdjudicatorReply.Output(
          s"""{"schemaVersion":"er-adjudicate-output-v1","pairId":"${in.pairId}",""" +
            """"decision":"accept","confidence":1.0,"citedFields":[],"reasonCodes":[],""" +
            """"identifiers":[]}"""
        )
    )
    val title = "Spectral Graph Sparsification Streaming Updates"
    val d = decideOne(
      dblp("Pvf", title, Some("10.5555/pvf")),
      oa("W9100000015", s"$title Revisited", None, Some("2202.03333")),
      ctx(W, adjudicator = adj)
    )
    val j = d.features.get("title.tokenJaccard")
    assert(j.exists(x => x >= 0.7 && x < 0.9), s"precondition: Jaccard ~0.85: $j")
    assertDistinct(d, "title-dissimilar")
    assert(!adj.seen.exists(_.pairId == d.pair.pairId.value), "a distinct pair was sent")
  }

  test("C5: a DBLP anchor never puts a preprint-only and a publisher-DOI record in one work") {
    val title = "Cluster Constraint Five Paper"
    // Only one OpenAlex record: two OpenAlex records carry disjoint OpenAlex W IDs, which C1
    // (SPEC 9.2) blocks on its own and would mask C5. The publisher-DOI record and the second
    // preprint-only record (a preprint-server DOI, SPEC 24.3) are Crossref records.
    // p0r6 (SPEC 25.2, Clustering (C5)): the anchor is a CoRR record (a preprint RECORD without
    // identifiers), so it takes both preprints; an inproceedings anchor would be a published
    // record and C5 would refuse the arXiv-only record. The records reach C5 through
    // `Clustering.works` (VerifiedInputs.records), as in a real run.
    val names = Vector("Una" -> "Versioned", "Vic" -> "Versioned")
    val data = Data(
      Vector(dblp("abs-2203-04444", title, None, corr = true)),
      sourceWorks = Vector(
        oa("W9100000020", title, None, Some("2203.04444")),
        crossrefWork("10.5555/c5q", title, names),
        crossrefWork("10.1101/2023.03.04444", title, names)
      )
    )
    val v = verified(data)
    val anchor = "dblp:journals/corr/abs-2203-04444"
    val pre = "openalex:W9100000020"
    val pub = "crossref:10.5555/c5q"
    val pre2 = "crossref:10.1101/2023.03.04444"
    val ok = MatchOutcome.ACCEPTED
    def acc(x: String) = fake(v, anchor, x, ok, MatchPath.EXACT_ID, 0.99, workP0)
    val orders = Vector(Vector(pre, pub), Vector(pub, pre), Vector(pre, pre2, pub))
    orders.foreach { o =>
      val r = Clustering.works(v, ctx(W), o.map(acc))
      assert(!r.clusters.exists(c => c.contains(pre) && c.contains(pub)), s"$o: ${r.clusters}")
      assert(
        r.violations.exists(_.constraint == ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT),
        s"$o: ${r.violations}"
      )
    }
    val same = Clustering.works(v, ctx(W), Vector(acc(pre), acc(pre2)))
    val together = same.clusters
    assert(together.exists(c => Set(anchor, pre, pre2).forall(c.contains)), "control: one class")
    assert(same.violations.isEmpty, s"control: two preprints were blocked: ${same.violations}")
    // the same edges with an inproceedings anchor: the arXiv-only record is refused (p0r6)
    val pubData = data.copy(works = Vector(dblp("C5a", title, None)))
    val pv = verified(pubData)
    val pubAnchor = "dblp:conf/et/C5a"
    def accPub(x: String) = fake(pv, pubAnchor, x, ok, MatchPath.EXACT_ID, 0.99, workP0)
    val viaPub = Clustering.works(pv, ctx(W), Vector(accPub(pre), accPub(pre2)))
    val pubJoined = viaPub.clusters.exists(c => c.contains(pubAnchor) && c.contains(pre))
    assert(!pubJoined, viaPub.clusters)
    assert(
      viaPub.violations.exists(_.constraint == ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT),
      viaPub.violations
    )
  }

  // ------------------------------------------------------------------ p0r6 publication object

  private def acceptAll =
    ScriptedAdjudicator(
      "et-double-accept-all",
      in =>
        AdjudicatorReply.Output(
          s"""{"schemaVersion":"er-adjudicate-output-v1","pairId":"${in.pairId}",""" +
            """"decision":"accept","confidence":1.0,"citedFields":[],"reasonCodes":[],""" +
            """"identifiers":[]}"""
        )
    )

  test("a CoRR record without identifiers vs a publisher-DOI record is never ACCEPTED, any path") {
    val rule = "guard.work-version:distinct:preprint-record-vs-publisher-doi"
    // low title similarity, under an accept-all LLM double and a band covering every score
    val adj = acceptAll
    val wide = ctx(W, policy = Some(widePolicy(W)), adjudicator = adj)
    val low = decideOne(
      dblp("abs-2204-01111", "Graph Partitioning With Spectral Methods", None, corr = true),
      oa("W9100000030", "Learning Rates For Stochastic Optimisers", Some("10.5555/pvh")),
      wide
    )
    assertEquals(low.decision.decision, MatchOutcome.REJECTED, low.decision.reasonCodes)
    assert(low.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), low.decision.reasonCodes)
    assert(low.decision.rulesFired.contains(s"$rule:title-dissimilar"), low.decision.rulesFired)
    assert(!adj.seen.exists(_.pairId == low.pair.pairId.value), "a distinct pair was sent")
    // identical title, year and authors: the deterministic rule would accept without the guard
    val title = "Record Level Preprint Evidence Paper"
    val same = decideOne(
      dblp("abs-2204-02222", title, None, corr = true),
      oa("W9100000031", title, Some("10.5555/pvi"))
    )
    assertEquals(same.decision.decision, MatchOutcome.REJECTED, same.decision.reasonCodes)
    assert(same.decision.rulesFired.contains(s"$rule:title-similar"), same.decision.rulesFired)
  }

  test("C5 through a third record: a CoRR or inproceedings anchor separates the classes") {
    val title = "Cluster Constraint Record Classes Paper"
    val names = Vector("Una" -> "Versioned", "Vic" -> "Versioned")
    val data = Data(
      Vector(dblp("abs-2205-01111", title, None, corr = true), dblp("C5b", title, None)),
      sourceWorks = Vector(
        oa("W9100000032", title, None, Some("2205.01111")),
        crossrefWork("10.5555/c5r", title, names)
      )
    )
    val v = verified(data)
    val corrAnchor = "dblp:journals/corr/abs-2205-01111"
    val pubAnchor = "dblp:conf/et/C5b"
    val pre = "openalex:W9100000032"
    val pub = "crossref:10.5555/c5r"
    def acc(x: String, y: String) =
      fake(v, x, y, MatchOutcome.ACCEPTED, MatchPath.EXACT_ID, 0.99, workP0)
    def run(edges: Vector[(String, String)]) =
      Clustering.works(v, ctx(W), edges.map((x, y) => acc(x, y)))
    def joined(cs: Vector[Vector[String]], x: String, y: String) =
      cs.exists(c => c.contains(x) && c.contains(y))
    val c5 = ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT
    val viaCorr = run(Vector(corrAnchor -> pre, corrAnchor -> pub))
    assert(joined(viaCorr.clusters, corrAnchor, pre), viaCorr.clusters)
    assert(!joined(viaCorr.clusters, corrAnchor, pub), viaCorr.clusters)
    assert(!joined(viaCorr.clusters, pre, pub), viaCorr.clusters)
    assert(viaCorr.violations.exists(_.constraint == c5), viaCorr.violations)
    val viaPub = run(Vector(pubAnchor -> pre, pubAnchor -> pub))
    assert(joined(viaPub.clusters, pubAnchor, pub), viaPub.clusters)
    assert(!joined(viaPub.clusters, pubAnchor, pre), viaPub.clusters)
    assert(!joined(viaPub.clusters, pre, pub), viaPub.clusters)
    assert(viaPub.violations.exists(_.constraint == c5), viaPub.violations)
  }

  test("an arXiv-only and a preprint-server-DOI-only record are never automatically apart") {
    val title = "Two Preprint Servers One Paper"
    val d = decideOne(
      dblp("abs-2206-01111", title, None, Some("2206.01111"), corr = true),
      oa("W9100000033", title, Some("10.1101/2022.06.01.000001"))
    )
    assertNotEquals(d.decision.decision, MatchOutcome.REJECTED, d.decision.reasonCodes)
    assertNotEquals(d.decision.decision, MatchOutcome.CONFLICT, d.decision.reasonCodes)
    assertEquals(versionCodes(d), Vector.empty, d.decision.reasonCodes)
  }

  test("MIXED records (contradictory evidence) never establish distinctness") {
    // an inproceedings record whose only identifier is an arXiv ID, and a CoRR record with a
    // publisher DOI, are MIXED (SPEC 25.2): partial evidence on both sides, no class
    val (t1, t2) = ("Graph Partitioning With Spectral Methods", "Learning Rates For Optimisers")
    val mixedA = dblp("Pvj", t1, None, Some("2207.01111"))
    val lowA = decideOne(mixedA, oa("W9100000034", t2, Some("10.5555/pvj")))
    assert(!lowA.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), lowA.decision.reasonCodes)
    val (t3, t4) = ("Sparse Tensor Kernels For GPUs", "Bandit Pricing Under Drift")
    val mixedB = dblp("abs-2207-02222", t3, Some("10.5555/pvk"), corr = true)
    val lowB = decideOne(mixedB, oa("W9100000035", t4, None, Some("2207.02222")))
    assert(!lowB.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), lowB.decision.reasonCodes)
    val title = "Mixed Evidence At High Similarity"
    val high = decideOne(
      dblp("Pvl", title, None, Some("2207.03333")),
      oa("W9100000036", title, Some("10.5555/pvl"))
    )
    assertNotEquals(high.decision.decision, MatchOutcome.ACCEPTED, high.decision.reasonCodes)
    assert(!high.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), high.decision.reasonCodes)
  }

  test("version-evidenced pairs in the LLM band are never sent; an LLM accept cannot win") {
    val adj = ScriptedAdjudicator(
      "et-double-accept-all",
      in =>
        AdjudicatorReply.Output(
          s"""{"schemaVersion":"er-adjudicate-output-v1","pairId":"${in.pairId}",""" +
            """"decision":"accept","confidence":1.0,"citedFields":[],"reasonCodes":[],""" +
            """"identifiers":[]}"""
        )
    )
    val c = ctx(W, policy = Some(widePolicy(W)), adjudicator = adj)
    val title = "Version Semantics Under A Wide Band"
    val preprint = oa("W9100000011", title, None, Some("2201.08888"), names = more)
    val distinct = decideOne(dblp("Pvb", title, Some("10.5555/pvb")), preprint, c)
    assertEquals(distinct.decision.decision, MatchOutcome.REJECTED, distinct.decision.reasonCodes)
    // p0r6: year AND venue disagreeing is the provisional rule (WORK_YEAR_AND_VENUE_DISAGREE)
    val later = oa("W9100000012", title, None, year = Some(2024), names = more)
    val provisional = decideOne(dblp("Pvc", title, None), later, c)
    val pc = provisional.decision
    assertEquals(pc.decision, MatchOutcome.UNRESOLVED, pc.reasonCodes)
    assertEquals(versionCodes(provisional), Vector("WORK_YEAR_AND_VENUE_DISAGREE"))
    // p0r6 POSSIBLE: a preprint venue LABEL (no identifier) against a published DBLP record
    val label = oa("W9100000016", title, None, venue = Some("arXiv preprint"), names = more)
    val possible = decideOne(dblp("Pvg", title, None), label, c)
    assertEquals(possible.decision.decision, MatchOutcome.UNRESOLVED, possible.decision.reasonCodes)
    assertEquals(versionCodes(possible), Vector("WORK_VERSION_POSSIBLE"))
    val sent = adj.seen.map(_.pairId).toSet
    val pairs = Vector(distinct, provisional, possible).map(_.pair.pairId.value)
    assert(pairs.forall(p => !sent(p)), sent)
  }

  // m6 (SPEC 25.2): the CoRR classification by the verified DBLP sidecar, end to end from the run
  // inputs (dblp-work-metadata -> VerifiedInputs -> Resolver): an `article` in the journal CoRR
  // (any casing) under a NON-CoRR key is a preprint RECORD; another journal, or an inproceedings
  // record naming CoRR, is a published record
  test("a CoRR journal sidecar under a non-CoRR key is a preprint record on the decision path") {
    val title = "Sidecar Classified Preprint Records"
    def run(key: String, wid: String, kind: DblpRecordType, journal: String): Decided =
      val d = dblpWork(s"journals/et/$key", title, None, authors)
      val m = meta(d).copy(recordType = kind, booktitle = None, journal = Some(journal))
      val s = oa(wid, title, Some(s"10.5555/${key.toLowerCase}"))
      val data = Data(
        Vector(d),
        sourceWorks = Vector(s),
        candidatePairs = Vector(pairOf(d, s)),
        metadata = Vector(m)
      )
      val (x, y) = pairOf(d, s)
      byRefs(decide(data, ctx(W)), x, y)
    val tag = "dblp-corr-journal"
    def corrTagged(d: Decided) =
      d.decision.rulesFired.exists(r => r.startsWith("publication-type:") && r.contains(tag))
    val rule = "guard.work-version:distinct:preprint-record-vs-publisher-doi:title-similar"
    val corr = Vector("CoRR", "corr", "CORR").zipWithIndex.map { (j, i) =>
      run(s"Sc$i", s"W910000004$i", DblpRecordType.ARTICLE, j)
    }
    corr.foreach { d =>
      assertEquals(d.decision.decision, MatchOutcome.REJECTED, d.decision.reasonCodes)
      assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), d.decision.reasonCodes)
      assert(d.decision.rulesFired.contains(rule), d.decision.rulesFired)
      assert(corrTagged(d), d.decision.rulesFired)
    }
    // controls: the same record as an article in another journal, and as an inproceedings
    // record whose (odd) journal field says CoRR, are published records: no version evidence
    val controls = Vector(
      run("Sd0", "W9100000050", DblpRecordType.ARTICLE, "Journal Of Example Studies"),
      run("Sd1", "W9100000051", DblpRecordType.INPROCEEDINGS, "CoRR")
    )
    controls.foreach { d =>
      assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.reasonCodes)
      assertEquals(versionCodes(d), Vector.empty, d.decision.reasonCodes)
      assert(!corrTagged(d), d.decision.rulesFired)
    }
  }
