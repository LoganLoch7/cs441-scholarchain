package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.enums.{IdentifierScheme, MatchOutcome}
import scholarchain.core.id.OpenAlexKind
import scholarchain.core.json.Wire
import scholarchain.core.model.{MatchDecision, WorkRecord}
import scholarchain.entityresolution.resolve.RunResolution
import scholarchain.entityresolutiontests.ErKit.*

// ER-7 ruling E (SPEC 25.7): an OpenAlex work ID supplied through the existing core input path
// WorkRecord.externalIds of a DBLP work reaches the EXACT_ID path end to end (id-openalex-work
// group, OPENALEX_WORK_MATCH); two different W IDs on a supplied pair are OPENALEX_WORK_CONFLICT.
class OpenAlexWorkIdSuite extends munit.FunSuite:
  private val names = Vector("Ola Openalex" -> noIds, "Per Openalex" -> noIds)

  private def withW(w: WorkRecord, wid: String): WorkRecord =
    val url = s"https://openalex.org/$wid"
    val id = ext(IdentifierScheme.OPENALEX, url, w.provenance, Some(OpenAlexKind.WORK))
    w.copy(externalIds = Vector(id))

  private val shared = "Openalex Identifier Shared Paper"
  private val other = "Openalex Identifier Disjoint Paper"
  private val data = Data(
    Vector(
      withW(dblpWork("conf/et/Ow1", shared, None, names), "W9600000001"),
      withW(dblpWork("conf/et/Ow2", other, None, names), "W9600000002")
    ),
    sourceWorks = Vector(
      oaWork("W9600000001", shared, None, names),
      oaWork("W9600000003", other, None, names)
    ),
    candidatePairs = Vector("dblp:conf/et/Ow2" -> "openalex:W9600000003")
  )

  private lazy val decisions: Vector[MatchDecision] =
    val (s, b) = writeRuns(Files.createTempDirectory("et-openalex-runs"), data)
    val out: Path = Files.createTempDirectory("et-openalex-out").resolve("work")
    val args = Vector(
      "--kind",
      "WORK",
      "--config",
      policyFile("er-resolution-v1.p0r12.work.conf").toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      "run-d1111111-1111-4111-8111-111111111111",
      "--created-at",
      "2026-11-09T09:00:00Z",
      s.toString,
      b.toString
    )
    right(RunResolution.run(args))
    val text = new String(Files.readAllBytes(out.resolve("match-decision/part-00000.jsonl")), UTF_8)
    text.split("\n").toVector.filter(_.nonEmpty).map(l => right(Wire.decode[MatchDecision](l)))

  private def of(x: String, y: String): MatchDecision =
    decisions.find(d => Set(d.sourceId.value, d.targetId.value) == Set(x, y)).get

  test("a W ID shared through WorkRecord.externalIds is an EXACT_ID match end to end") {
    val d = of("dblp:conf/et/Ow1", "openalex:W9600000001")
    assertEquals(d.decision, MatchOutcome.ACCEPTED, d.reasonCodes)
    assert(d.reasonCodes.contains("OPENALEX_WORK_MATCH"), d.reasonCodes)
    assert(d.rulesFired.contains("path:EXACT_ID"), d.rulesFired)
    assert(d.rulesFired.contains("group:id-openalex-work:W9600000001"), d.rulesFired)
  }

  test("two different W IDs on a supplied pair are an authoritative CONFLICT") {
    val d = of("dblp:conf/et/Ow2", "openalex:W9600000003")
    assertEquals(d.decision, MatchOutcome.CONFLICT, d.reasonCodes)
    assert(d.reasonCodes.contains("OPENALEX_WORK_CONFLICT"), d.reasonCodes)
  }
