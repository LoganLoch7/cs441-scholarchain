package scholarchain.storage.contract

import scholarchain.core.enums.EdgeClass
import scholarchain.core.id.CodePointOrder
import scholarchain.core.port.{GraphPathFact, GraphStore, PortError, Retrieved}
import scholarchain.core.validation.Normalize
import scholarchain.storage.graph.GraphData
import scholarchain.storage.memory.InMemoryGraph
import scholarchain.storage.neptune.{NeptuneGraphStore, OpenCypherClient}
import scholarchain.storage.testkit.{FakeTicker, NeptuneEmulator, Samples, TestKit}
import scholarchain.storage.testkit.TestKit.right

/** The GraphStore port contract, run against the in-memory graph and the Neptune adapter over its
  * emulator, both serving `Samples.graph`. `fresh(graphLimit, budget)` configures the bounds.
  */
abstract class GraphStoreContract extends munit.FunSuite:
  def fresh(
      graphLimit: Int = 20,
      expansionBudget: Int = 1000,
      data: GraphData = Samples.graph
  ): GraphStore

  import Samples.{early, late, researcherIds as r, workIds}

  private def rejected(result: Either[PortError, Any], code: String): Unit = result match
    case Left(PortError.Rejected(c, _)) if c == code => ()
    case other => fail(s"expected Rejected($code), got $other")

  private def provenance[A](got: Retrieved[A]): Unit =
    assertEquals(got.producingRunId, Samples.loadRun)
    assert(Retrieved.validTemplateId(got.templateId), got.templateId)

  test("graphRun names the load run, the export run, the windows and the scratch flag") {
    assertEquals(fresh().graphRun(), Right(Samples.graphInfo))
  }

  test("researchers: rows unchanged, in request order, unknown IDs omitted") {
    val got = right(fresh().researchers(Vector(r(3), r(0))))
    assertEquals(got.items, Vector(Samples.researchers(3), Samples.researchers(0)))
    assertEquals(got.truncated, false)
    provenance(got)
    val unknown = Samples.ref("venue:dblp:conf/nowhere")
    assertEquals(
      right(fresh().venues(Vector(unknown, Samples.venueIds(0)))).items,
      Vector(Samples.venues(0))
    )
  }

  test("ID batches are bounded: empty, more than 100 or repeated IDs are rejected") {
    val store = fresh()
    rejected(store.researchers(Vector.empty), "BATCH_OUT_OF_RANGE")
    rejected(store.researchers(Vector.fill(101)(r(0))), "BATCH_OUT_OF_RANGE")
    rejected(store.works(Vector(workIds(0), workIds(0))), "DUPLICATE_KEY")
  }

  test("works, author mentions, venues, institutions and topics are served by ID") {
    val store = fresh()
    assertEquals(
      right(store.works(Vector(workIds(1), workIds(0)))).items,
      Vector(Samples.works(1), Samples.works(0))
    )
    assertEquals(
      right(store.authorMentions(Vector(Samples.unresolvedMention.mentionId))).items,
      Vector(Samples.unresolvedMention)
    )
    assertEquals(right(store.venues(Samples.venueIds)).items, Samples.venues)
    assertEquals(
      right(store.institutions(Vector(Samples.institutionId))).items,
      Vector(Samples.institution)
    )
    assertEquals(right(store.topics(Vector(Samples.topicId))).items, Vector(Samples.topic))
  }

  test("researchersByName: equal normalised names, by researcherId; the limit truncates") {
    val store = fresh()
    val expected =
      Samples.researchers.take(2).sortBy(_.researcherId.value)(using CodePointOrder.ordering)
    val ada = Normalize.name("Ada Example")
    val both = right(store.researchersByName(ada, 5))
    assertEquals(both.items, expected)
    assertEquals(both.truncated, false)
    val one = right(store.researchersByName(ada, 1))
    assertEquals(one.items, expected.take(1))
    assertEquals(one.truncated, true)
    assertEquals(right(store.researchersByName("nobody here", 5)).items, Vector.empty)
    // the lookup is by the NORMALISED name: the display form does not match
    assertEquals(right(store.researchersByName("Ada  EXAMPLE!", 5)).items, Vector.empty)
    rejected(store.researchersByName(" ", 5), "NAME_OUT_OF_RANGE")
    rejected(store.researchersByName(ada, 0), "LIMIT_OUT_OF_RANGE")
    rejected(store.researchersByName(ada, 21), "LIMIT_OUT_OF_RANGE")
  }

  test(
    "authoredBy and authorsOf: AUTHORED edges of a researcher, a mention and a work, by edgeId"
  ) {
    val store = fresh()
    val byResearcher = right(store.authoredBy(Samples.ref(r(0).value), 10))
    val expected =
      Samples.authored
        .filter(_.fromId.value == r(0).value)
        .sortBy(_.edgeId.value)(using CodePointOrder.ordering)
    assertEquals(byResearcher.items, expected)
    assertEquals(byResearcher.items.size, 4)
    assertEquals(right(store.authoredBy(Samples.ref(r(0).value), 3)).truncated, true)
    val byMention =
      right(store.authoredBy(Samples.ref(Samples.unresolvedMention.mentionId.value), 10))
    assertEquals(byMention.items, Vector(Samples.authoredUnresolved))
    val ofWork = right(store.authorsOf(workIds(0), 10))
    assertEquals(ofWork.items.toSet, Samples.authored.filter(_.workId == workIds(0)).toSet)
    assertEquals(ofWork.items.size, 3)
    assertEquals(ofWork.items, ofWork.items.sortBy(_.edgeId.value)(using CodePointOrder.ordering))
    provenance(ofWork)
  }

  test("coauthorEdges: one window only, by count descending then edgeId; the limit truncates") {
    val store = fresh()
    val edges = right(store.coauthorEdges(r(0), early, 10))
    val expected = Samples.coauthoredEarly
      .filter(e => e.researcherA == r(0) || e.researcherB == r(0))
      .sorted(using GraphStore.edgeOrdering)
    assertEquals(edges.items, expected)
    assertEquals(edges.items.map(_.jointPublicationCount), Vector(3L, 3L, 1L))
    assertEquals(edges.truncated, false)
    val cut = right(store.coauthorEdges(r(0), early, 2))
    assertEquals(cut.items, expected.take(2))
    assertEquals(cut.truncated, true)
    assertEquals(right(store.coauthorEdges(r(0), late, 10)).items, Samples.coauthoredLate)
    assertEquals(right(store.coauthorEdges(r(6), early, 10)).items, Vector.empty)
    rejected(store.coauthorEdges(r(0), early, 21), "LIMIT_OUT_OF_RANGE")
  }

  test("coauthorEdge: the edge of an unordered pair in one window, whichever end is named first") {
    val store = fresh()
    val edge = Samples.edgeBetween(0, 2, early)
    assertEquals(store.coauthorEdge(r(0), r(2), early), Right(Some(edge)))
    assertEquals(store.coauthorEdge(r(2), r(0), early), Right(Some(edge)))
    assertEquals(store.coauthorEdge(r(0), r(2), late), Right(None))
    assertEquals(store.coauthorEdge(r(0), r(4), early), Right(None))
    assertEquals(store.coauthorEdge(r(0), r(0), early), Right(None))
    assertEquals(edge.representativeWorkIds.size, 1)
  }

  test("edgeSupport: the works behind an edge, per-edge limit, truncation flag") {
    val store = fresh()
    val strong = Samples.edgeBetween(0, 1, early)
    val weak = Samples.edgeBetween(1, 2, early)
    val all = right(store.edgeSupport(Vector(weak.edgeId, strong.edgeId), 5))
    assertEquals(all.items, Samples.supportOf(weak) ++ Samples.supportOf(strong))
    assertEquals(all.truncated, false)
    val cut = right(store.edgeSupport(Vector(strong.edgeId, weak.edgeId), 2))
    assertEquals(cut.items, Samples.supportOf(strong).take(2) ++ Samples.supportOf(weak))
    assertEquals(cut.truncated, true)
    provenance(cut)
    rejected(store.edgeSupport(Vector.empty, 2), "BATCH_OUT_OF_RANGE")
    rejected(store.edgeSupport(Vector(strong.edgeId), 0), "LIMIT_OUT_OF_RANGE")
  }

  test("relations and edgeEvidence: AFFILIATED_WITH and HAS_TOPIC only") {
    val store = fresh()
    val from = Samples.ref(r(0).value)
    assertEquals(
      right(store.relations(from, EdgeClass.AFFILIATED_WITH, 5)).items,
      Vector(Samples.affiliation)
    )
    assertEquals(
      right(store.relations(from, EdgeClass.HAS_TOPIC, 5)).items,
      Vector(Samples.hasTopic)
    )
    assertEquals(
      right(store.relations(Samples.ref(r(1).value), EdgeClass.HAS_TOPIC, 5)).items,
      Vector.empty
    )
    rejected(store.relations(from, EdgeClass.COAUTHORED_WITH, 5), "UNSUPPORTED_EDGE_TYPE")
    rejected(store.relations(from, EdgeClass.PUBLISHED_IN, 5), "UNSUPPORTED_EDGE_TYPE")
    val evidence =
      right(store.edgeEvidence(Vector(Samples.affiliation.edgeId, Samples.hasTopic.edgeId), 2))
    assertEquals(
      evidence.items,
      Samples.evidenceOf(Samples.affiliation, Samples.evidenceIds.take(2)) ++
        Samples.evidenceOf(Samples.hasTopic, Samples.evidenceIds.take(1))
    )
    assertEquals(evidence.truncated, true)
  }

  test("worksPublishedIn: the derived PUBLISHED_IN read backwards, by workId") {
    val store = fresh()
    val venue = Samples.venueIds(0)
    val expected = Samples.works.filter(_.venueId.contains(venue))
    assertEquals(expected.size, 4)
    assertEquals(right(store.worksPublishedIn(venue, 10)).items, expected)
    val cut = right(store.worksPublishedIn(venue, 3))
    assertEquals(cut.items, expected.take(3))
    assertEquals(cut.truncated, true)
    assertEquals(
      right(store.worksPublishedIn(Samples.ref("venue:dblp:conf/nowhere"), 3)).items,
      Vector.empty
    )
  }

  test("shortestPath: a shortest path within maxHops, as a valid path fact") {
    val store = fresh()
    val path = right(store.shortestPath(r(0), r(4), 6, early)).get
    assertEquals(path.researcherIds, Vector(r(0), r(2), r(3), r(4)))
    assertEquals(
      path.edgeIds,
      Vector(
        Samples.edgeBetween(0, 2, early),
        Samples.edgeBetween(2, 3, early),
        Samples.edgeBetween(3, 4, early)
      )
        .map(_.edgeId)
    )
    assertEquals(path.windowKey, early)
    assertEquals(path.producingRunId, Samples.loadRun)
    assertEquals(GraphPathFact.validate(path), Vector.empty)
    assertEquals(right(store.shortestPath(r(4), r(0), 3, early)).map(_.hops), Some(3))
    assertEquals(right(store.shortestPath(r(0), r(1), 1, early)).map(_.hops), Some(1))
  }

  test("shortestPath: a completed search without a path is None; from == to is the one-node path") {
    val store = fresh()
    assertEquals(store.shortestPath(r(0), r(4), 2, early), Right(None))
    assertEquals(store.shortestPath(r(0), r(6), 6, early), Right(None))
    assertEquals(store.shortestPath(r(0), r(2), 6, late), Right(None))
    assertEquals(
      store.shortestPath(r(6), r(6), 1, early),
      Right(Some(GraphPathFact(Vector(r(6)), Vector.empty, early, Samples.loadRun)))
    )
    rejected(store.shortestPath(r(0), r(1), 0, early), "HOPS_OUT_OF_RANGE")
    rejected(store.shortestPath(r(0), r(1), GraphStore.MaxPathHops + 1, early), "HOPS_OUT_OF_RANGE")
  }

  test("shortestPath: an exhausted expansion budget is BUDGET_EXCEEDED, never None") {
    // researcher 0 has three edges in the early window: a budget of two cannot expand it
    val tight = fresh(expansionBudget = 2)
    assertEquals(tight.shortestPath(r(0), r(4), 6, early), Left(GraphStore.budgetExceeded))
    assertEquals(tight.shortestPath(r(0), r(6), 6, early), Left(GraphStore.budgetExceeded))
    // the late window has one edge at each end: the same budget completes the search
    assertEquals(tight.shortestPath(r(0), r(1), 1, late).map(_.map(_.hops)), Right(Some(1)))
    // level 1 reads 3 edges, level 2 reads 2 + 3 + 1 = 6: nine edges complete a two-level search
    assertEquals(
      fresh(expansionBudget = 9).shortestPath(r(0), r(3), 2, early).map(_.map(_.hops)),
      Right(Some(2))
    )
    assertEquals(
      fresh(expansionBudget = 8).shortestPath(r(0), r(3), 2, early),
      Left(GraphStore.budgetExceeded)
    )
  }

final class InMemoryGraphStoreContractSuite extends GraphStoreContract:
  def fresh(graphLimit: Int, expansionBudget: Int, data: GraphData): GraphStore =
    right(InMemoryGraph.of(data, graphLimit, expansionBudget, FakeTicker()))

object NeptuneFixture:
  def emulator(data: GraphData = Samples.graph, signed: Boolean = true): NeptuneEmulator =
    val e = NeptuneEmulator(signed)
    e.seed(data)
    e

  def client(e: NeptuneEmulator, sign: Boolean = true): OpenCypherClient =
    OpenCypherClient(TestKit.http(e, "neptune-db", sign = sign), e.endpoint, TestKit.quickRetry)

  def store(
      e: NeptuneEmulator,
      graphLimit: Int = 20,
      expansionBudget: Int = 1000
  ): NeptuneGraphStore =
    right(NeptuneGraphStore.of(client(e), graphLimit, expansionBudget, FakeTicker()))

final class NeptuneGraphStoreContractSuite extends GraphStoreContract:
  def fresh(graphLimit: Int, expansionBudget: Int, data: GraphData): GraphStore =
    NeptuneFixture.store(NeptuneFixture.emulator(data), graphLimit, expansionBudget)
