package scholarchain.core.json

import scholarchain.core.{Fixtures, S2Fixtures}
import scholarchain.core.model.*
import scholarchain.core.validation.FindingCode

/** Frozen wire examples for the S2 record types (README:1080) and the provenance gate (README:1100)
  * for every one of them.
  */
class S2WireContractSuite extends munit.FunSuite:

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

  frozen("canonical-researcher-v1", S2Fixtures.researcher)
  frozen("identity-link-v1", S2Fixtures.link)
  frozen("researcher-metrics-v1", S2Fixtures.metrics)
  frozen("venue-v1", S2Fixtures.venue)
  frozen("institution-v1", S2Fixtures.institution)
  frozen("topic-v1", S2Fixtures.topic)
  frozen("graph-node-v1", S2Fixtures.node)
  frozen("graph-edge-v1", S2Fixtures.graphEdge)
  frozen("evidence-v1", S2Fixtures.chunkEvidence)
  frozen("evidence-bundle-v1", S2Fixtures.bundle)
  frozen("query-plan-v1", S2Fixtures.plan)
  frozen("answer-claim-v1", S2Fixtures.claim)
  frozen("answer-response-v1", S2Fixtures.answer)
