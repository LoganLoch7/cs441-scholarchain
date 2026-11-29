package scholarchain.storage.load

import scholarchain.core.enums.{DataScope, DecisionLinkRole, EdgeClass, MentionResolutionStatus}
import scholarchain.core.id.CanonicalPair
import scholarchain.core.model.CoauthoredWithEdge
import scholarchain.storage.neptune.NeptuneGraphModel as M
import scholarchain.storage.testkit.{FixtureData, LoadFixture, MemoryRows, RawRows, Samples}
import scholarchain.storage.testkit.TestKit.right

class GraphValidatorSuite extends munit.FunSuite:
  private val params =
    GraphParams(Samples.loadRun, Samples.exportRun, true, DataScope.SYNTHETIC_FIXTURE)
  private val data = LoadFixture.data

  private def validate(d: FixtureData): GraphValidation =
    right(GraphValidator.validate(MemoryRows(d), params))

  /** The named check failed with exactly `violations`, and no other FAIL check did. */
  private def fails(d: FixtureData, name: String, violations: Long, also: Set[String] = Set.empty) =
    val v = validate(d)
    val check = v.check(name).get
    assertEquals(check.violations, violations, check.toString)
    assert(!v.passed)
    assertEquals(v.failed.map(_.name).toSet, Set(name) ++ also, v.failed.toString)
    v

  test("the consistent fixture passes every check, and every check examined something") {
    val v = validate(data)
    assert(v.passed, v.failed.toString)
    assertEquals(v.checks.map(_.violations).sum, 0L)
    v.checks.foreach(c => assert(c.examined > 0, s"${c.name} examined nothing"))
    assertEquals(v.checks.map(_.name).distinct.size, v.checks.size)
  }

  test("counts per label: one edge per exported per-window edge, never folded") {
    val v = validate(data)
    assertEquals(v.vertexCounts(M.Researcher.label), 8L)
    assertEquals(v.vertexCounts(M.Work.label), 8L)
    assertEquals(v.vertexCounts(M.VenueVertex.label), 2L)
    assertEquals(v.vertexCounts(M.AuthorMention.label), 1L)
    assertEquals(v.vertexCounts(M.GraphRun.label), 1L)
    assertEquals(v.vertexCounts(M.CoauthorSupport.label), data.support.size.toLong)
    assertEquals(v.vertexCounts(M.EdgeEvidence.label), 4L)
    // researchers 0 and 1 collaborate in BOTH windows: two edges with two edge IDs
    assertEquals(v.edgeCounts(M.CoauthoredWith.label), 3L)
    assertEquals(v.edgeCounts(M.SupportedBy.label), data.support.size.toLong)
    assertEquals(v.edgeCounts(M.PublishedIn.label), 8L)
    assertEquals(v.edgeCounts(M.Authored.label), data.authored.size.toLong)
    assertEquals(v.edgeCounts(M.AffiliatedWith.label), 1L)
    assertEquals(v.edgeCounts(M.HasTopic.label), 1L)
  }

  test("the GraphRun describes the load: runs, windows in order, policy, scratch flag, scope") {
    val info = validate(data).info
    assertEquals(info.graphRunId, Samples.loadRun)
    assertEquals(info.sourceExportRunId, Samples.exportRun)
    assertEquals(info.windows, Vector(Samples.early, Samples.late))
    assertEquals(info.policyVersion, Samples.Policy)
    assertEquals(info.scratchCandidate, true)
    assertEquals(info.dataScope, DataScope.SYNTHETIC_FIXTURE)
  }

  test("the J5 shape (no topics, no unresolved mention) passes with empty labels") {
    val v = validate(data.j5Like)
    assert(v.passed, v.failed.toString)
    assertEquals(v.vertexCounts(M.TopicVertex.label), 0L)
    assertEquals(v.vertexCounts(M.AuthorMention.label), 0L)
    assertEquals(v.edgeCounts(M.HasTopic.label), 0L)
  }

  test("coauthor-endpoints: an edge whose researcher vertex is missing") {
    val gone = data.coauthored.head.researcherA
    val d = data.copy(researchers = data.researchers.filterNot(_.researcherId == gone))
    // the same researcher also authored works and has an affiliation, so those edges lose their
    // endpoint too
    val v =
      fails(
        d,
        "coauthor-endpoints",
        2,
        // its mention resolutions lose their researcher as well (endpoint and identity source)
        also = Set(
          "authored-endpoints",
          "relation-endpoints",
          "resolves-to-endpoints",
          "resolves-to-identity"
        )
      )
    assert(v.check("coauthor-endpoints").get.examples.nonEmpty)
  }

  test("authored-endpoints: an AUTHORED edge to a work that is not exported") {
    val d = data.copy(
      works = data.works.filterNot(_.workId == Samples.workIds(3)),
      windows = data.windows
    )
    // the mention resolution of that work loses its Work vertex too
    fails(d, "authored-endpoints", 1, also = Set("resolves-to-endpoints"))
  }

  test("coauthor-canonical-pair is checked by the validator itself") {
    // the core codec already refuses a reversed pair, so a reversed row cannot come from an
    // exchange; the named check is shown to hold for every edge and to count them
    val check = validate(data).check("coauthor-canonical-pair").get
    assertEquals(check.examined, data.coauthored.size.toLong)
    val e = data.coauthored.head
    assert(CanonicalPair.of(e.researcherB, e.researcherA).exists(_.a == e.researcherA))
    assert(
      CoauthoredWithEdge
        .validate(e.copy(researcherA = e.researcherB, researcherB = e.researcherA))
        .nonEmpty
    )
  }

  test("coauthor-window-defined: an edge of a window without a definition row") {
    fails(data.copy(windows = data.windows.take(1)), "coauthor-window-defined", 1)
  }

  test("coauthor-support-count: the count differs from the number of support rows") {
    val missing = data.support.head
    val d = data.copy(support = data.support.tail)
    // the dropped row is also the smallest work of the edge, so the representatives differ too
    val v = fails(d, "coauthor-support-count", 1, also = Set("coauthor-representative-works"))
    assert(v.check("coauthor-support-count").get.examples.contains(missing.edgeId.value))
  }

  test("coauthor-support-years: the edge's years are not the min / max support year") {
    val d = data.copy(support =
      data.support.map(s =>
        if s.edgeId == data.coauthored.head.edgeId then s.copy(year = 2019) else s
      )
    )
    fails(d, "coauthor-support-years", 1)
  }

  test("support-work-exists: a support row names a work that is not exported") {
    // work 1 supports only the first edge; no AUTHORED edge of the fixture ends at work 4..7
    val w = Samples.workIds(1)
    val gone = data.resolutions.filter(_.workId == w).map(_.mentionId).toSet
    val d = data.copy(
      works = data.works.filterNot(_.workId == w),
      authored = data.authored.filterNot(_.workId == w),
      // the mention rows of the removed work go with it, as in a consistent export
      resolutions = data.resolutions.filterNot(_.workId == w),
      decisionLinks = data.decisionLinks.filterNot(l => gone(l.mentionId))
    )
    fails(d, "support-work-exists", 1)
  }

  test("support-edge-exists: a support row of an edge that is not exported") {
    val d = data.copy(coauthored = data.coauthored.tail)
    fails(d, "support-edge-exists", 2)
  }

  test("vertex-ids-unique: one ID in two vertex tables") {
    // an institution row whose ID is the ID of a venue row
    val clash = Samples.institution.copy(institutionId = Samples.venueIds.head)
    val d = data.copy(institutions = data.institutions :+ clash)
    fails(d, "vertex-ids-unique", 1)
  }

  test("vertex-id-namespaces-disjoint: two labels sharing an ID namespace") {
    val other = Samples.institution.copy(institutionId = Samples.ref("venue:fixture:not-a-venue"))
    fails(data.copy(institutions = data.institutions :+ other), "vertex-id-namespaces-disjoint", 1)
  }

  test("edge-ids-unique: the same edge row twice") {
    val d = data.copy(authored = data.authored :+ data.authored.head)
    fails(d, "edge-ids-unique", 1)
  }

  test("relation-endpoints and relation-evidence") {
    fails(data.copy(institutions = Vector.empty), "relation-endpoints", 1)
    fails(data.copy(affiliatedEvidence = data.affiliatedEvidence.tail), "relation-evidence", 1)
    val stray = Samples
      .evidenceOf(
        Samples.relation(
          Samples.ref(Samples.researcherIds(3).value),
          EdgeClass.AFFILIATED_WITH,
          Samples.institutionId,
          Samples.evidenceIds
        ),
        Samples.evidenceIds.take(1)
      )
    fails(
      data.copy(affiliatedEvidence = data.affiliatedEvidence ++ stray),
      "evidence-edge-exists",
      1
    )
  }

  test("graph-policy-single: edges of two graph policy versions") {
    val other = data.authored.head.copy(policyVersion = "er-v2")
    val d = data.copy(authored =
      data.authored.tail :+ other.copy(edgeId =
        scholarchain.core.id.AuthoredEdgeId.of(other.fromId, other.workId, "er-v2")
      )
    )
    fails(d, "graph-policy-single", 1)
  }

  test(
    "a work whose venueId has no venue row: no PUBLISHED_IN edge, a counted warning, no failure"
  ) {
    val kept = data.venues.take(1)
    val v = validate(data.copy(venues = kept))
    assert(v.passed, v.failed.toString)
    val warned = v.check("published-in-venue-exists").get
    assertEquals(warned.severity, CheckSeverity.WARN)
    assertEquals(warned.violations, 4L)
    assertEquals(v.worksWithVenueId, 8L)
    assertEquals(v.worksWithVenueIdButNoVenueRow, 4L)
    assertEquals(v.edgeCounts(M.PublishedIn.label), 4L)
    assertEquals(v.vertexCounts(M.VenueVertex.label), 1L, "no Venue vertex is invented")
    assertEquals(v.venueIds, kept.map(_.venueId.value).toSet)
  }

  test("a table that holds an edge of another type is refused") {
    val d = data.copy(affiliated = data.affiliated ++ data.hasTopic)
    val r = GraphValidator.validate(MemoryRows(d), params)
    assert(r.left.exists(_.code == "WRONG_EDGE_TYPE"), r.toString)
  }

  test("emitted lines follow validation: PUBLISHED_IN only where the venue row exists") {
    val d = data.copy(venues = data.venues.take(1))
    val v = validate(d)
    val group = GraphEmit.Groups.find(_.label == M.PublishedIn.label).get
    val (lines, stats) = right(GraphEmit.lines(group, MemoryRows(d), v))
    assertEquals(lines.size, 4)
    assertEquals(stats.rows, 4L)
    val run = GraphEmit.Groups.find(_.label == M.GraphRun.label).get
    assertEquals(
      right(GraphEmit.lines(run, MemoryRows(d), v))._1.map(_._1),
      Vector(M.graphRunVertexId(v.info))
    )
  }

  // ------------------------------------------------ failing rows of the remaining named checks

  /** The outcome over a [[RawRows]] double: exactly these FAIL checks failed, each with one row. */
  private def failsRaw(rows: TableRows, names: Set[String]): GraphValidation =
    val v = right(GraphValidator.validate(rows, params))
    assertEquals(v.failed.map(_.name).toSet, names, v.failed.toString)
    names.foreach(n => assertEquals(v.check(n).get.violations, 1L, n))
    v

  private def lineOf[A](row: A)(using scholarchain.core.json.RecordCodec[A]): String =
    right(scholarchain.core.json.Wire.encode(row))

  /** The coauthored_with table with its FIRST row replaced by `(line, row)` given as they are. */
  private def coauthoredWith(line: String, row: CoauthoredWithEdge): RawRows =
    val rest = data.coauthored.tail.map(e => lineOf(e) -> (e: Any))
    RawRows(data, Map(ExchangeTables.Coauthored.name -> ((line -> (row: Any)) +: rest)))

  test("coauthor-canonical-pair: a reversed pair (which no codec would let through) is caught") {
    val e = data.coauthored.head
    val reversed = e.copy(researcherA = e.researcherB, researcherB = e.researcherA)
    assert(CoauthoredWithEdge.validate(reversed).nonEmpty, "the core refuses the row")
    // the row cannot be encoded either, so the element does not conform to the model
    val v = failsRaw(
      coauthoredWith(lineOf(e), reversed),
      Set("coauthor-canonical-pair", "model-conformance")
    )
    assertEquals(v.check("coauthor-canonical-pair").get.examples, Vector(e.edgeId.value))
    assert(CanonicalPair.of(e.researcherB, e.researcherA).exists(_.a == e.researcherA))
  }

  test("coauthor-support-ref: a supportRef that is not coauthor-edge-support:<edgeId>") {
    val e = data.coauthored.head
    val wrong = e.copy(supportRef = "coauthor-edge-support:someone-else")
    failsRaw(coauthoredWith(lineOf(e), wrong), Set("coauthor-support-ref", "model-conformance"))
  }

  test("record-is-source-line: the record property must be the source line itself") {
    val e = data.coauthored.head
    // a valid row handed over with a line that is not its canonical wire line
    failsRaw(coauthoredWith(lineOf(e) + " ", e), Set("record-is-source-line"))
  }

  test("model-conformance: a row whose element cannot be built") {
    // researcher 7 has no edge, metric or affiliation in the fixture; NaN cannot be a property
    val isolated = data.researchers(7)
    val broken = isolated.copy(identityConfidence = Double.NaN)
    val rows = data.researchers.map(r =>
      if r == isolated then lineOf(isolated) -> (broken: Any) else lineOf(r) -> (r: Any)
    )
    val v = failsRaw(
      RawRows(data, Map(ExchangeTables.Researchers.name -> rows)),
      Set("model-conformance")
    )
    assertEquals(v.vertexCounts(M.Researcher.label), 7L, "the element is not counted as built")
  }

  test("window-definitions-unique: a window defined twice") {
    fails(data.copy(windows = data.windows :+ data.windows.head), "window-definitions-unique", 1)
  }

  test("author-mention-work-exists: an unresolved mention of a work that is not exported") {
    val other = right(scholarchain.core.id.WorkId.dblp("conf/sample0/NotExported"))
    val stray = Samples.unresolvedMention.copy(
      mentionId = Samples.mentionId(other, 1),
      workId = other,
      position = 1
    )
    fails(data.copy(mentions = data.mentions :+ stray), "author-mention-work-exists", 1)
  }

  test("coauthor-representative-works: representatives that are not the smallest support works") {
    val e = data.coauthored(1)
    assertEquals(e.jointPublicationCount, 1L)
    val wrong = e.copy(representativeWorkIds = Vector(Samples.workIds(5)))
    assert(CoauthoredWithEdge.validate(wrong).isEmpty, "valid on its own; wrong against support")
    fails(
      data.copy(coauthored = data.coauthored.updated(1, wrong)),
      "coauthor-representative-works",
      1
    )
  }

  test("graph-run-valid: a graph run id that is the export run is not a valid pointer") {
    val v = right(
      GraphValidator.validate(MemoryRows(data), params.copy(graphRunId = Samples.exportRun))
    )
    assertEquals(v.failed.map(_.name), Vector("graph-run-valid"))
    assertEquals(validate(data).check("graph-run-valid").map(_.examined), Some(1L))
  }

  test("an empty REQUIRED string property fails; an empty OPTIONAL one is a counted warning") {
    // a venue whose name normalises to the empty string: `normalizedName` is a required lookup
    // property, and the CSV cannot carry an empty string
    val punctuation = Samples.venues.head.copy(
      venueId = Samples.ref("venue:dblp:conf/punctuation"),
      name = "!!!",
      normalizedName = ""
    )
    val v = fails(
      data.copy(venues = data.venues :+ punctuation),
      "empty-string-required-properties",
      1
    )
    assert(v.check("empty-string-required-properties").get.examples.head.contains("Venue"))
    // an optional property (Institution.countryCode) that is empty: WARN, the load is not failed
    val noCountry = Samples.institution.copy(countryCode = Some(""))
    val w = validate(data.copy(institutions = Vector(noCountry)))
    assert(w.passed, w.failed.toString)
    val warned = w.check("empty-string-properties").get
    assertEquals((warned.severity, warned.violations), (CheckSeverity.WARN, 1L))
    assertEquals(validate(data).check("empty-string-required-properties").get.violations, 0L)
  }

  test("DERIVED_FROM stays reserved (an explicit gap): no edge definition, no emitted file set") {
    assertEquals(M.Reserved, Vector("DERIVED_FROM"))
    assert(M.Edges.forall(e => !M.Reserved.contains(e.label)))
    assert(GraphEmit.Groups.forall(g => !M.Reserved.contains(g.label)))
    // and nothing is built from the decision LINK rows: no vertex label has them as its source
    assert(M.Vertices.forall(d => !d.sourceRows.contains("mention_decision_link")))
  }

  // ---------------------------------------------------------------- RESOLVES_TO

  private val resolved = data.resolutions.filter(_.status == MentionResolutionStatus.RESOLVED)

  test(
    "RESOLVES_TO: one MentionResolution vertex and one edge per RESOLVED row, from the row only"
  ) {
    val v = validate(data)
    assertEquals(resolved.size, 5)
    assertEquals(v.vertexCounts(M.MentionResolutionVertex.label), 5L)
    assertEquals(v.edgeCounts(M.ResolvesTo.label), 5L)
    assertEquals(v.mentionResolutionsResolved, 5L)
    assertEquals(v.mentionResolutionsUnresolved, 1L)
    assertEquals(v.mentionDecisionLinkRows, data.decisionLinks.size.toLong)
    assertEquals(v.mentionDecisionLinkRowsJoined, 5L)
    val row = resolved.head
    val line = LoadFixture.lines(Vector(row)).head
    val (vertex, edge) = right(M.mentionResolution(row))
    // deterministic IDs in a namespace of their own
    assertEquals(vertex.id, s"mention-resolution:${row.mentionId.value}")
    assertEquals(edge.id, s"resolves-to:${row.mentionId.value}")
    assertEquals(
      (edge.label, edge.from, edge.to),
      ("RESOLVES_TO", vertex.id, row.researcherId.get.value)
    )
    // provenance: the vertex carries the exported row unchanged, and every scalar is a row field
    import scholarchain.storage.neptune.PropValue.{Real, Str, Whole}
    assertEquals(vertex.props(M.Record), Str(line))
    assertEquals(vertex.props("mentionId"), Str(row.mentionId.value))
    assertEquals(vertex.props("workId"), Str(row.workId.value))
    assertEquals(vertex.props("researcherId"), Str(row.researcherId.get.value))
    assertEquals(vertex.props("identityStatus"), Str(row.identityStatus.get.toString))
    assertEquals(vertex.props("identityConfidence"), Real(row.identityConfidence.get))
    assertEquals(vertex.props("matchDecisionCount"), Whole(row.matchDecisionCount))
    assertEquals(vertex.props("policyVersion"), Str(row.policyVersion))
    assertEquals(vertex.props(M.SourceExportRunId), Str(Samples.exportRun.value))
    assertEquals(edge.props, vertex.props - M.Record)
    assert(M.check(vertex).isRight && M.check(edge).isRight)
    // an UNRESOLVED row resolves to nobody: no vertex, no edge
    assert(M.mentionResolution(data.resolutions.last).isLeft)
  }

  test("RESOLVES_TO: emitted lines are exactly the RESOLVED rows; the J5 shape has no unresolved") {
    val v = validate(data)
    def ids(kind: String, label: String) =
      right(
        GraphEmit.lines(
          GraphEmit.Groups.find(g => g.kind == kind && g.label == label).get,
          MemoryRows(data),
          v
        )
      )._1
        .map(_._1)
        .toSet
    assertEquals(
      ids(GraphEmit.VertexKind, "MentionResolution"),
      resolved.map(r => M.mentionResolutionVertexId(r.mentionId)).toSet
    )
    assertEquals(
      ids(GraphEmit.EdgeKind, "RESOLVES_TO"),
      resolved.map(r => M.resolvesToId(r.mentionId)).toSet
    )
    val j5 = validate(data.j5Like)
    assert(j5.passed, j5.failed.toString)
    assertEquals(j5.mentionResolutionsUnresolved, 0L)
    assertEquals(j5.edgeCounts(M.ResolvesTo.label), 5L)
  }

  test("RESOLVES_TO leaves the per-window COAUTHORED_WITH and SUPPORTED_BY elements as they were") {
    val without = validate(data.copy(resolutions = Vector.empty, decisionLinks = Vector.empty))
    val v = validate(data)
    Vector(M.CoauthoredWith.label, M.SupportedBy.label, M.Authored.label, M.PublishedIn.label)
      .foreach(l => assertEquals(v.edgeCounts(l), without.edgeCounts(l), l))
    assertEquals(
      v.vertexCounts(M.CoauthorSupport.label),
      without.vertexCounts(M.CoauthorSupport.label)
    )
    def coauthorLines(x: GraphValidation, d: FixtureData) =
      Vector("COAUTHORED_WITH", "SUPPORTED_BY").map { label =>
        right(GraphEmit.lines(GraphEmit.Groups.find(_.label == label).get, MemoryRows(d), x))._1
          .map((id, bytes) => id -> bytes.toVector)
      }
    assertEquals(
      coauthorLines(v, data),
      coauthorLines(without, data.copy(resolutions = Vector.empty, decisionLinks = Vector.empty))
    )
  }

  test("resolves-to-endpoints: a RESOLVED row whose researcher is not exported") {
    val gone = Samples.researcherIds(1)
    val d = data.copy(researchers = data.researchers.filterNot(_.researcherId == gone))
    val v = validate(d)
    assertEquals(v.check("resolves-to-endpoints").get.violations, 1L)
    assertEquals(v.check("resolves-to-identity").get.violations, 1L)
    assert(!v.passed)
  }

  test("resolves-to-identity: identity fields that are not the researcher row's") {
    val changed = resolved.head.copy(identityConfidence = Some(0.5))
    val d = data.copy(resolutions = changed +: data.resolutions.tail)
    fails(d, "resolves-to-identity", 1)
  }

  test("resolves-to-authored: a RESOLVED row without its AUTHORED edge, and an edge without rows") {
    val row = resolved.last
    // the row is gone: the AUTHORED edge of its pair has no mention behind it (its links too)
    val noRow = data.copy(
      resolutions = data.resolutions.filterNot(_ == row),
      decisionLinks = data.decisionLinks.filterNot(_.mentionId == row.mentionId)
    )
    fails(noRow, "resolves-to-authored", 1)
    // the edge is gone: the row resolves a mention that authored nothing
    val noEdge = data.copy(authored =
      data.authored.filterNot(e =>
        e.fromId.value == row.researcherId.get.value && e.workId == row.workId
      )
    )
    fails(noEdge, "resolves-to-authored", 1)
  }

  test("resolves-to-decision-count: matchDecisionCount is the number of JOINED link rows") {
    val row = resolved.head
    val joined = data.decisionLinks.filter(l =>
      l.mentionId == row.mentionId && l.linkRole == DecisionLinkRole.JOINED
    )
    assertEquals(joined.size.toLong, row.matchDecisionCount)
    // a JOINED link is missing
    fails(
      data.copy(decisionLinks = data.decisionLinks.filterNot(_ == joined.head)),
      "resolves-to-decision-count",
      1
    )
    // a CONFLICTING link is never counted: removing it changes nothing
    val conflicting = data.decisionLinks.filter(_.linkRole == DecisionLinkRole.CONFLICTING)
    assert(validate(data.copy(decisionLinks = data.decisionLinks.diff(conflicting))).passed)
  }

  test("decision-link-mention-resolved: a link row of a mention without a RESOLVED row") {
    val row = resolved.head
    val d = data.copy(resolutions = data.resolutions.filterNot(_ == row))
    val v = validate(d)
    assertEquals(
      v.check("decision-link-mention-resolved").get.violations,
      data.decisionLinks.count(_.mentionId == row.mentionId).toLong
    )
    assert(!v.passed)
  }

  test("resolution-unresolved-mention-exists: an UNRESOLVED row without its AuthorMention vertex") {
    fails(
      data.copy(mentions = Vector.empty),
      "resolution-unresolved-mention-exists",
      1,
      also = Set("authored-endpoints")
    )
  }
