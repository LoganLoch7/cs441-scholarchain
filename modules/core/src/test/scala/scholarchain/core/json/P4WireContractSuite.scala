package scholarchain.core.json

import scholarchain.core.{Fixtures, P4Fixtures}
import scholarchain.core.blocking.*
import scholarchain.core.id.CodePointOrder
import scholarchain.core.model.*
import scholarchain.core.validation.FindingCode

/** Frozen wire examples of the Phase 4 record types (new golden files only) and the provenance gate
  * for each of them.
  */
class P4WireContractSuite extends munit.FunSuite:

  private def frozen[T](name: String, value: T)(using
      RecordCodec[T]
  )(implicit
      loc: munit.Location
  ): Unit =
    test(s"$name: encode is byte-identical to the frozen golden and decodes back"):
      val golden = Fixtures.golden(name)
      assertEquals(Wire.encode(value), Right(golden))
      assertEquals(Wire.decode[T](golden), Right(value))

    test(s"$name: decoding without provenance is rejected"):
      val obj = ujson.read(Fixtures.golden(name)).obj
      obj.remove("provenance")
      assertEquals(
        Wire.decode[T](ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.MISSING_PROVENANCE))
      )

    test(s"$name: another schema version is rejected"):
      val obj = ujson.read(Fixtures.golden(name)).obj
      obj("schemaVersion") = ujson.Str(name.replace("-v1", "-v2"))
      assertEquals(
        Wire.decode[T](ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
      )

  frozen("source-work-v1", P4Fixtures.sourceWork)
  frozen("source-person-v1", P4Fixtures.person)
  frozen("dblp-work-metadata-v1", P4Fixtures.dblpMetadata)
  frozen("exact-identifier-group-v1", P4Fixtures.doiGroup)
  frozen("candidate-signature-v1", P4Fixtures.signature)
  frozen("match-candidate-v1", P4Fixtures.candidate)
  frozen("candidate-block-v1", P4Fixtures.block)
  frozen("candidate-block-member-v1", P4Fixtures.blockMembers(0))
  frozen("blocking-exclusion-v1", P4Fixtures.exclusion)

  test("schema version strings of the Phase 4 records"):
    assertEquals(
      Vector(
        SourceWork.codec,
        SourcePerson.codec,
        DblpWorkMetadata.codec,
        ExactIdentifierGroup.codec,
        CandidateSignature.codec,
        MatchCandidate.codec,
        CandidateBlock.codec,
        CandidateBlockMember.codec,
        BlockingExclusion.codec
      ).map(_.schemaVersion.value),
      Vector(
        "source-work-v1",
        "source-person-v1",
        "dblp-work-metadata-v1",
        "exact-identifier-group-v1",
        "candidate-signature-v1",
        "match-candidate-v1",
        "candidate-block-v1",
        "candidate-block-member-v1",
        "blocking-exclusion-v1"
      )
    )

  test("WorkRecord v1 is unchanged: its golden still round-trips byte for byte"):
    val golden = Fixtures.golden("work-v1")
    assertEquals(Wire.encode(Fixtures.work), Right(golden))

  /** Every leaf and container of a JSON value with a setter, independent of key spelling (feature
    * keys contain dots, so string paths cannot be split).
    */
  private def nodes(v: ujson.Value, path: String): Vector[(String, ujson.Value => Unit)] =
    v match
      case o: ujson.Obj =>
        o.value.toVector.flatMap { (k, x) =>
          ((s"$path.$k", (n: ujson.Value) => o(k) = n)) +: nodes(x, s"$path.$k")
        }
      case a: ujson.Arr =>
        a.value.toVector.zipWithIndex.flatMap { (x, i) =>
          ((s"$path[$i]", (n: ujson.Value) => a(i) = n)) +: nodes(x, s"$path[$i]")
        }
      case _ => Vector.empty

  test("match-candidate-v1: null at every non-Option position is rejected (NULL_VALUE)"):
    val golden = Fixtures.golden("match-candidate-v1")
    val optional = CodecRegistrySuite.optionPaths(P4Fixtures.candidate, "$")
    val count = nodes(ujson.read(golden), "$").size
    assert(count > 20)
    for i <- 0 until count do
      val root = ujson.read(golden)
      val (path, set) = nodes(root, "$")(i)
      if path != "$.schemaVersion" then
        set(ujson.Null)
        val codes = Wire.decode[MatchCandidate](ujson.write(root)).left.map(_.map(_.code))
        if path == "$.provenance" then
          assertEquals(codes, Left(Vector(FindingCode.MISSING_PROVENANCE)), path)
        else if optional(path) then assert(!codes.left.exists(_.contains(FindingCode.NULL_VALUE)))
        else assert(codes.left.exists(_.contains(FindingCode.NULL_VALUE)), s"$path: $codes")

  test("match-candidate-v1: feature keys are written in code-point order"):
    val obj = ujson.read(Fixtures.golden("match-candidate-v1")).obj
    obj("features").obj("zz.guard") = ujson.Num(1)
    obj("features").obj("aa.guard") = ujson.Num(1)
    val decoded = Wire.decode[MatchCandidate](ujson.write(obj))
    assert(decoded.isLeft, "unknown feature keys are rejected by validation")
    val reordered = P4Fixtures.candidate.copy(features =
      scala.collection.immutable.ListMap.from(P4Fixtures.pairFeatures.toVector.reverse)
    )
    val keys = Wire.encode(reordered).map(l => ujson.read(l)("features").obj.keys.toVector)
    assertEquals(keys.map(ks => ks == ks.sorted(using CodePointOrder.ordering)), Right(true))
    assertEquals(Wire.encode(reordered), Right(Fixtures.golden("match-candidate-v1")))
