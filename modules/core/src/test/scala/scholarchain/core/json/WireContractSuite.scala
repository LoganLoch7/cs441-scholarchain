package scholarchain.core.json

import scholarchain.core.Fixtures
import scholarchain.core.model.*
import scholarchain.core.provenance.RunManifest
import scholarchain.core.validation.FindingCode

/** Frozen wire examples (README:1080). Each golden file under src/test/resources/wire/v1 is the
  * exact byte-for-byte encoding of a fixture; a golden file of a released version is never edited.
  */
class WireContractSuite extends munit.FunSuite:

  private def frozen[T](name: String, value: T)(using
      RecordCodec[T]
  )(implicit
      loc: munit.Location
  ): Unit =
    test(s"$name: encode is byte-identical to the frozen golden and decodes back"):
      val golden = Fixtures.golden(name)
      assertEquals(Wire.encode(value), Right(golden))
      assertEquals(Wire.decode[T](golden), Right(value))

  frozen("work-v1", Fixtures.work)
  frozen("author-mention-v1", Fixtures.mention(1, "Ada Example"))
  frozen("publication-team-v1", PublicationTeam.of(Fixtures.work, Fixtures.dblpProvenance).get)
  frozen("authorship-v1", AuthorshipRecord.forWork(Fixtures.work, Fixtures.dblpProvenance).head)
  frozen("coauthor-pair-candidate-v1", Fixtures.candidate)
  frozen("coauthor-edge-v1", Fixtures.edge)
  frozen("match-decision-v1", Fixtures.matchDecision)
  frozen("run-manifest-v1", Fixtures.manifest)

  //   head -c -1 modules/core/src/test/resources/wire/v1/run-manifest-v1.json | sha256sum
  //   => 7366b9c2f6204a04a4ff65506f8e46ab8dc00b2d6053002dbc0e75dfd9fe9163
  test("RunManifest.hash is the SHA-256 of its canonical wire bytes"):
    assertEquals(
      RunManifest.hash(Fixtures.manifest),
      "sha256:7366b9c2f6204a04a4ff65506f8e46ab8dc00b2d6053002dbc0e75dfd9fe9163"
    )

  test("the run manifest needs no provenance but validates its own fields"):
    assertEquals(RunManifest.validate(Fixtures.manifest), Vector.empty)
    val bad = Fixtures.manifest.copy(
      codeRevision = "HEAD",
      configHash = "md5:00",
      parentRunIds = Vector(Fixtures.runId),
      createdAt = "yesterday"
    )
    assertEquals(
      RunManifest.validate(bad).map(_.field).toSet,
      Set("codeRevision", "configHash", "parentRunIds", "createdAt")
    )

  test("a record with a REJECT finding is never encoded"):
    val reversed = Fixtures.edge.copy(
      researcherA = Fixtures.edge.researcherB,
      researcherB = Fixtures.edge.researcherA
    )
    assertEquals(
      Wire.encode(reversed).left.map(_.map(_.code)),
      Left(Vector(FindingCode.PAIR_ORDER_INVALID))
    )

  test("key order and insignificant whitespace do not matter to the decoder"):
    val obj = ujson.read(Fixtures.golden("coauthor-edge-v1")).obj
    val reordered = ujson.Obj.from(obj.toSeq.reverse)
    assertEquals(
      Wire.decode[CoauthorEdge](ujson.write(reordered, indent = 2)),
      Right(Fixtures.edge)
    )

  test("forward compatibility: an unknown additional key is ignored within a major version"):
    val obj = ujson.read(Fixtures.golden("work-v1")).obj
    obj("futureOptionalField") = ujson.Str("x")
    assertEquals(Wire.decode[WorkRecord](ujson.write(obj)), Right(Fixtures.work))

  test("an absent optional key reads as None; an absent required key is rejected"):
    val obj = ujson.read(Fixtures.golden("work-v1")).obj
    obj.remove("doi")
    assertEquals(Wire.decode[WorkRecord](ujson.write(obj)), Right(Fixtures.work.copy(doi = None)))
    obj.remove("title")
    assertEquals(
      Wire.decode[WorkRecord](ujson.write(obj)).left.map(_.map(_.code)),
      Left(Vector(FindingCode.UNPARSEABLE_RECORD))
    )

  test("unparseable lines, non-object values and unknown enum values are rejected"):
    def codes(s: String) = Wire.decode[CoauthorEdge](s).left.map(_.map(_.code))
    assertEquals(codes("{not json"), Left(Vector(FindingCode.UNPARSEABLE_RECORD)))
    assertEquals(codes("[1,2]"), Left(Vector(FindingCode.UNPARSEABLE_RECORD)))
    val badEnum = Fixtures.golden("coauthor-edge-v1").replace("\"SCHOLARCHAIN\"", "\"S2\"")
    assertEquals(codes(badEnum), Left(Vector(FindingCode.UNKNOWN_ENUM_VALUE)))

  test("every S1 record type requires provenance on the wire (README:1100)"):
    def stripped(name: String): String =
      val obj = ujson.read(Fixtures.golden(name)).obj
      obj.remove("provenance")
      ujson.write(obj)
    val results = Vector(
      Wire.decode[WorkRecord](stripped("work-v1")),
      Wire.decode[AuthorMention](stripped("author-mention-v1")),
      Wire.decode[PublicationTeam](stripped("publication-team-v1")),
      Wire.decode[AuthorshipRecord](stripped("authorship-v1")),
      Wire.decode[CoauthorPairCandidate](stripped("coauthor-pair-candidate-v1")),
      Wire.decode[CoauthorEdge](stripped("coauthor-edge-v1")),
      Wire.decode[MatchDecision](stripped("match-decision-v1"))
    )
    results.foreach(r =>
      assertEquals(r.left.map(_.map(_.code)), Left(Vector(FindingCode.MISSING_PROVENANCE)))
    )
