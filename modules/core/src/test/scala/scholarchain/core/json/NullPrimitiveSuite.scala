package scholarchain.core.json

import scholarchain.core.Fixtures
import scholarchain.core.model.*
import scholarchain.core.validation.FindingCode

/** Re-review R1: JSON null in a primitive (Int/Long/Double) field. uPickle returns
  * `null.asInstanceOf[T]`, which unboxes to 0 / 0.0, so a walk of the decoded value cannot see it.
  * (No contract type has a Boolean field.)
  */
class NullPrimitiveSuite extends munit.FunSuite:

  private def withNull(name: String, path: String*): String =
    val root = ujson.read(Fixtures.golden(name))
    path.init.foldLeft(root)((v, k) => v(k))(path.last) = ujson.Null
    ujson.write(root)

  private def codes[T](line: String)(using RecordCodec[T]) =
    Wire.decode[T](line).left.map(_.map(_.code))

  test("null confidence (Double) is rejected, not read as 0.0"):
    assertEquals(
      codes[MatchDecision](withNull("match-decision-v1", "confidence")),
      Left(Vector(FindingCode.NULL_VALUE))
    )

  test("null window startYear / endYear (Int) are rejected, not read as 0"):
    for k <- Vector("startYear", "endYear") do
      assertEquals(
        codes[CoauthorEdge](withNull("coauthor-edge-v1", "window", k)),
        Left(Vector(FindingCode.NULL_VALUE)),
        k
      )

  test("null ResearcherMetrics counts (Long) and averages (Double) are rejected"):
    for k <- Vector("publicationCount", "totalCoauthorOccurrences", "averageCoauthorsPerPaper") do
      assertEquals(
        codes[ResearcherMetrics](withNull("researcher-metrics-v1", k)),
        Left(Vector(FindingCode.NULL_VALUE)),
        k
      )

  test("null in a primitive inside a nested record and an array element"):
    val e = Fixtures.edge
    assertEquals(
      codes[CoauthorEdge](withNull("coauthor-edge-v1", "provenance", "supportRef")),
      Right(e.copy(provenance = e.provenance.copy(supportRef = None))),
      "a nested Option field: null reads as None"
    )
    val root = ujson.read(Fixtures.golden("work-v1"))
    root("authors")(0)("position") = ujson.Null
    assertEquals(codes[WorkRecord](ujson.write(root)), Left(Vector(FindingCode.NULL_VALUE)))

  test("the reported null path names the field"):
    assertEquals(
      Wire
        .decode[MatchDecision](withNull("match-decision-v1", "confidence"))
        .left
        .map(_.map(_.field)),
      Left(Vector("$.confidence"))
    )
