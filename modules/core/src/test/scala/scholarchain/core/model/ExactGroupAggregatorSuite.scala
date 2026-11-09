package scholarchain.core.model

import scholarchain.core.P4Fixtures
import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.CodePointOrder

/** ExactIdentifierGroup.Aggregator: bounded streaming aggregation equal to ExactIdentifierGroup.of.
  */
class ExactGroupAggregatorSuite extends munit.FunSuite:
  import P4Fixtures.{blockingProvenance, orcid, ref}

  private val doi = IdentifierScheme.DOI
  private val orcidScheme = IdentifierScheme.ORCID
  private val doiValue = "10.1234/x"

  private def sorted(refs: Seq[String]): Vector[String] =
    refs.toVector.sorted(using CodePointOrder.ordering)

  private def aggregator(
      scheme: IdentifierScheme,
      value: String,
      limit: Int,
      refs: Seq[String]
  ): ExactIdentifierGroup.Aggregator =
    val a = ExactIdentifierGroup.Aggregator(scheme, value, limit, blockingProvenance)
    sorted(refs).foreach(r => a.add(ref(r)))
    a

  private def streamed(scheme: IdentifierScheme, value: String, limit: Int, refs: String*) =
    aggregator(scheme, value, limit, refs).result()

  private def inMemory(scheme: IdentifierScheme, value: String, limit: Int, refs: String*) =
    ExactIdentifierGroup.of(scheme, value, refs.reverse.map(ref), limit, blockingProvenance)

  private def m(s: String) = s"mention:dblp:conf/x/$s"

  private val crossrefA1 = "source-author:crossref:10.1/a#1"
  private val crossrefA12 = "source-author:crossref:10.1/a#1#2"
  private val nested = Vector("mention:dblp:a#1", "mention:dblp:a#1#2", "mention:dblp:a#2")
  private val openAlex = IdentifierScheme.OPENALEX
  private val oaAuthors = Vector("source-author:openalex:W1#1", "source-author:openalex:W1#2")
  private val mixedWorks =
    Vector("dblp:conf/x/A", "crossref:10.1234/x", "openalex:W1", "dblp:conf/x/B")

  private val cases: Vector[(IdentifierScheme, String, Int, Vector[String])] = Vector(
    (doi, doiValue, 1, Vector("dblp:conf/x/A")),
    (doi, doiValue, 5, Vector("dblp:conf/x/A", "openalex:W1")),
    (doi, doiValue, 1, Vector("dblp:conf/x/A", "openalex:W1")),
    (doi, doiValue, 1, Vector("dblp:conf/x/A", "dblp:conf/x/B")),
    (doi, doiValue, 2, mixedWorks),
    (orcidScheme, orcid, 1, Vector(m("A#1"), m("B#2"))),
    (orcidScheme, orcid, 1, Vector(m("A#1"), m("Z#1"), m("Z#2"))),
    (orcidScheme, orcid, 2, Vector(m("A#1"), m("A#2"), m("B#1"))),
    (orcidScheme, orcid, 1, Vector(m("A#1"), s"orcid-record:$orcid")),
    (orcidScheme, orcid, 1, Vector(m("A#1"), crossrefA1, crossrefA12)),
    (orcidScheme, orcid, 1, nested),
    (orcidScheme, orcid, 3, nested.take(2)),
    (openAlex, "A1000000002", 1, oaAuthors)
  )

  test("the aggregator equals ExactIdentifierGroup.of on hand-built inputs"):
    for (scheme, value, limit, refs) <- cases do
      val expected = inMemory(scheme, value, limit, refs*)
      assertEquals(streamed(scheme, value, limit, refs*), expected, refs)
      assert(streamed(scheme, value, limit, refs*).isRight, refs)

  test("late members beyond memberLimit flip UNIQUE to CROSS_SOURCE, DUPLICATE and CONFLICT"):
    def status(scheme: IdentifierScheme, value: String, refs: String*) =
      streamed(scheme, value, 1, refs*).map(g => (g.status, g.truncated, g.members.size))
    assertEquals(status(doi, doiValue, "dblp:conf/x/A"), Right((ExactGroupStatus.UNIQUE, false, 1)))
    assertEquals(
      status(doi, doiValue, "dblp:conf/x/A", "openalex:W1"),
      Right((ExactGroupStatus.CROSS_SOURCE, true, 1))
    )
    assertEquals(
      status(doi, doiValue, "dblp:conf/x/A", "dblp:conf/x/B"),
      Right((ExactGroupStatus.DUPLICATE, true, 1))
    )
    assertEquals(
      status(orcidScheme, orcid, m("A#1"), m("Z#1"), m("Z#2")),
      Right((ExactGroupStatus.CONFLICT, true, 1))
    )

  test("a record ID extending another by '#...' does not hide a conflict (nested prefixes)"):
    val a = aggregator(orcidScheme, orcid, 1, nested)
    assertEquals(a.peakOpenRecords, 2)
    assertEquals(a.result().map(_.status), Right(ExactGroupStatus.CONFLICT))
    val b = aggregator(orcidScheme, orcid, 1, nested.take(2))
    assertEquals(b.result().map(_.status), Right(ExactGroupStatus.UNIQUE), "two different works")

  test("consecutive duplicates are skipped; counts are exact distinct counts"):
    val a = ExactIdentifierGroup.Aggregator(doi, doiValue, 5, blockingProvenance)
    Vector("dblp:conf/x/A", "dblp:conf/x/A", "openalex:W1", "openalex:W1").foreach { r =>
      assertEquals(a.add(ref(r)), Vector.empty)
    }
    assertEquals(a.memberCount, 2L)
    val g = a.result()
    assertEquals(g.map(_.memberCount), Right(2L))
    assertEquals(g, inMemory(doi, doiValue, 5, "dblp:conf/x/A", "openalex:W1", "dblp:conf/x/A"))

  test("an order violation is a REJECT finding and the result fails"):
    val a = ExactIdentifierGroup.Aggregator(doi, doiValue, 5, blockingProvenance)
    assertEquals(a.add(ref("openalex:W1")), Vector.empty)
    val f = a.add(ref("dblp:conf/x/A"))
    assertEquals(f.map(_.field), Vector("members[1]"))
    assert(f.forall(_.rejects))
    assert(a.result().isLeft)

  test("exact counts, the canonical retained prefix and the retained bound for a large group"):
    val refs = (1 to 1000).map(i => f"dblp:conf/x/K$i%04d").reverse
    val a = ExactIdentifierGroup.Aggregator(doi, doiValue, 3, blockingProvenance)
    sorted(refs).foreach(r => a.add(ref(r)))
    assertEquals(a.memberCount, 1000L)
    assertEquals(a.retainedSize, 3)
    assertEquals(a.peakOpenRecords, 0)
    val g = a.result()
    assertEquals(
      g.map(_.members.map(_.value)),
      Right(Vector("dblp:conf/x/K0001", "dblp:conf/x/K0002", "dblp:conf/x/K0003"))
    )
    val summary = g.map(x => (x.memberCount, x.truncated, x.status))
    assertEquals(summary, Right((1000L, true, ExactGroupStatus.DUPLICATE)))
    assertEquals(g, ExactIdentifierGroup.of(doi, doiValue, refs.map(ref), 3, blockingProvenance))

  test("author groups keep one open record for distinct works, whatever N"):
    val refs = (1 to 1000).map(i => m(f"W$i%04d#1"))
    val a = aggregator(orcidScheme, orcid, 2, refs)
    assertEquals(a.peakOpenRecords, 1)
    assertEquals(a.retainedSize, 2)
    val summary = a.result().map(g => (g.memberCount, g.status, g.sources))
    assertEquals(summary, Right((1000L, ExactGroupStatus.UNIQUE, Vector(SourceType.DBLP))))

  test("members beyond the listed prefix must fit the scheme too (of and the aggregator)"):
    val refs = Vector("dblp:conf/x/A", m("A#1"))
    val viaOf = inMemory(doi, doiValue, 1, refs*)
    val viaStream = streamed(doi, doiValue, 1, refs*)
    assertEquals(viaOf.left.map(_.map(_.field)), Left(Vector("members[1]")))
    assertEquals(viaStream.left.map(_.map(_.field)), Left(Vector("members[1]")))

  test("invalid limits, non-source refs and reuse after result() fail"):
    assert(streamed(doi, doiValue, 0, "dblp:conf/x/A").isLeft)
    assert(streamed(orcidScheme, orcid, 1, s"orcid:$orcid").isLeft)
    assert(streamed(doi, doiValue, 1).isLeft, "no members")
    val a = aggregator(doi, doiValue, 1, Vector("dblp:conf/x/A"))
    assert(a.result().isRight)
    assert(a.result().isLeft)
    assert(a.add(ref("dblp:conf/x/B")).nonEmpty)
