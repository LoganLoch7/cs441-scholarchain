package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.enums.MatchOutcome
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.MatchDecision
import scholarchain.entityresolution.resolve.{ExtraIdentifierRecord, ExtraScheme, RunResolution}
import scholarchain.entityresolutiontests.ErKit.*

// ER-5 ruling (SPEC 24.6): Semantic Scholar and repository-URL identifiers reach the normal
// resolver through RunResolution --extra-identifiers (er-extra-identifier-v1). They drive real
// decisions end to end (match, conflict), a scheme incompatible with its ref's entity type or a
// malformed file fails the run closed, and an identifier on one side only changes nothing.
class ExtraIdentifiersEndToEndSuite extends munit.FunSuite:
  private val runId = "run-c1111111-1111-4111-8111-111111111111"
  private val hex = "0123456789abcdef0123456789abcdef01234567"
  private val names = Vector("Ola Extra" -> noIds, "Per Extra" -> noIds)

  private def title(i: Int) = s"Extra Identifier Paper Number $i"
  private def dw(i: Int) = s"dblp:conf/et/Ex$i"
  private def ow(i: Int) = s"openalex:W930000000$i"

  private val data = Data(
    (1 to 4).toVector.map(i => dblpWork(s"conf/et/Ex$i", title(i), None, names)),
    sourceWorks = (1 to 4).toVector.map(i => oaWork(s"W930000000$i", title(i), None, names)),
    candidatePairs = (1 to 4).toVector.map(i => dw(i) -> ow(i))
  )

  private lazy val runDirs: (Path, Path) =
    writeRuns(Files.createTempDirectory("et-extras-runs"), data)

  // SPEC 27.11: the threshold set in force is p0r12
  private lazy val confW: Path = policyFile("er-resolution-v1.p0r12.work.conf")
  private lazy val confR: Path = policyFile("er-resolution-v1.p0r12.researcher.conf")

  private def record(ref: String, scheme: ExtraScheme, raw: String): ExtraIdentifierRecord =
    ExtraIdentifierRecord(
      ExtraIdentifierRecord.Schema,
      ErKit.ref(ref),
      scheme,
      raw,
      "SEMANTIC_SCHOLAR",
      s"s2-record-$ref",
      "2026-11-09T00:00:00Z"
    )

  private def file(lines: Vector[String]): Path =
    val p = Files.createTempFile("et-extras", ".jsonl")
    Files.write(p, lines.map(_ + "\n").mkString.getBytes(UTF_8))
    p

  private def fileOf(rs: Vector[ExtraIdentifierRecord]): Path = file(rs.map(ScholarJson.write(_)))

  private def run(kind: String, conf: Path, extras: Option[Path]) =
    val out = Files.createTempDirectory("et-extras-out").resolve("out")
    val args = Vector(
      "--kind",
      kind,
      "--config",
      conf.toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      runId,
      "--created-at",
      "2026-11-09T09:00:00Z"
    ) ++ extras.toVector.flatMap(e => Vector("--extra-identifiers", e.toString)) ++
      Vector(runDirs._1.toString, runDirs._2.toString)
    (RunResolution.run(args), out)

  private def decisions(out: Path): Vector[MatchDecision] =
    val text = new String(Files.readAllBytes(out.resolve("match-decision/part-00000.jsonl")), UTF_8)
    text.split("\n").toVector.filter(_.nonEmpty).map(l => right(Wire.decode[MatchDecision](l)))

  private def of(ds: Vector[MatchDecision], i: Int): MatchDecision =
    ds.find(d => Set(d.sourceId.value, d.targetId.value) == Set(dw(i), ow(i))).get

  private val paper = ExtraScheme.SEMANTIC_SCHOLAR_PAPER
  private val url = ExtraScheme.REPOSITORY_URL

  private lazy val baseline: Vector[MatchDecision] =
    val (r, out) = run("WORK", confW, None)
    assert(r.isRight, r.toString)
    decisions(out)

  private lazy val withExtras: Vector[MatchDecision] =
    val extras = fileOf(
      Vector(
        record(dw(1), paper, hex.toUpperCase),
        record(ow(1), paper, hex),
        record(dw(2), paper, hex),
        record(ow(2), paper, hex.reverse),
        record(dw(3), url, "https://hdl.handle.net/1234/ex3"),
        record(ow(3), url, "http://hdl.handle.net/1234/ex3/"),
        record(dw(4), ExtraScheme.SEMANTIC_SCHOLAR_CORPUS, "215416146")
      )
    )
    val (r, out) = run("WORK", confW, Some(extras))
    assert(r.isRight, r.toString)
    decisions(out)

  test("control: without extra identifiers every pair is decided by the bibliographic rule") {
    (1 to 4).foreach { i =>
      val d = of(baseline, i)
      assertEquals(d.decision, MatchOutcome.ACCEPTED, d.reasonCodes)
      assert(!d.reasonCodes.exists(_.startsWith("SEMANTIC_SCHOLAR")), d.reasonCodes)
    }
  }

  test("equal Semantic Scholar paper IDs (any casing) are an EXACT_ID match from the file") {
    val d = of(withExtras, 1)
    assertEquals(d.decision, MatchOutcome.ACCEPTED)
    assert(d.reasonCodes.contains("SEMANTIC_SCHOLAR_PAPER_MATCH"), d.reasonCodes)
    assert(d.rulesFired.contains("path:EXACT_ID"), d.rulesFired)
    assert(d.rulesFired.exists(_.startsWith("extra-source:")), d.rulesFired)
  }

  test("different Semantic Scholar paper IDs are an authoritative CONFLICT") {
    val d = of(withExtras, 2)
    assertEquals(d.decision, MatchOutcome.CONFLICT)
    assert(d.reasonCodes.contains("SEMANTIC_SCHOLAR_PAPER_CONFLICT"), d.reasonCodes)
  }

  test("equal handles from repository URLs are HANDLE_MATCH") {
    val d = of(withExtras, 3)
    assertEquals(d.decision, MatchOutcome.ACCEPTED)
    assert(d.reasonCodes.contains("HANDLE_MATCH"), d.reasonCodes)
  }

  test("an identifier on one side only is missing evidence and changes nothing") {
    val with4 = of(withExtras, 4)
    val without = of(baseline, 4)
    assertEquals(with4.decision, without.decision)
    assertEquals(with4.reasonCodes, without.reasonCodes)
    assertEquals(with4.confidence, without.confidence)
    assertEquals(with4.features, without.features)
  }

  private def refused(why: String, kind: String, conf: Path, f: Path): Unit =
    val (r, out) = run(kind, conf, Some(f))
    assert(r.isLeft, s"$why: the run was accepted")
    assert(!Files.exists(out), s"$why: a refused run wrote output")

  test("an identifier of the wrong entity type, or for an unknown ref, fails the run closed") {
    val m = mention("conf/et/Ex1")
    val author = ExtraScheme.SEMANTIC_SCHOLAR_AUTHOR
    def one(r: ExtraIdentifierRecord) = fileOf(Vector(r))
    refused("paper ID on a mention", "RESEARCHER", confR, one(record(m, paper, hex)))
    refused("author ID on a work", "WORK", confW, one(record(dw(1), author, "12")))
    val doiUrl = "https://doi.org/10.5555/ex1"
    refused("DOI URL on a mention", "RESEARCHER", confR, one(record(m, url, doiUrl)))
    refused("unknown ref", "WORK", confW, one(record("dblp:conf/et/Nowhere", paper, hex)))
  }

  test("a malformed extra-identifier file fails the run closed") {
    val good = record(dw(1), paper, hex)
    val line = ScholarJson.write(good)
    val cases = Vector(
      "wrong schema" -> fileOf(Vector(good.copy(schemaVersion = "er-extra-identifier-v0"))),
      "invalid paper SHA" -> fileOf(Vector(good.copy(raw = hex.dropRight(1)))),
      "blank record ID" -> fileOf(Vector(good.copy(sourceRecordId = " "))),
      "bad retrievedAt" -> fileOf(Vector(good.copy(retrievedAt = "yesterday"))),
      "source not a label" -> fileOf(Vector(good.copy(source = "semantic scholar"))),
      "duplicate assertion" -> file(Vector(line, line)),
      "not JSON" -> file(Vector("{not json")),
      "empty line" -> file(Vector(line, "", line.replace(dw(1), ow(1))))
    )
    cases.foreach((why, f) => refused(why, "WORK", confW, f))
  }
