package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import scholarchain.core.enums.{IdentifierScheme, MatchOutcome, SourceRefKind, SourceType}
import scholarchain.core.id.{MatchDecisionId, OpenAlexKind, ResearcherId, RunId, SourceRecordId}
import scholarchain.core.id.{SourceRefMembershipId, SourceRefs, StableRef, WorkId, WorkLinkId}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{ExternalIdentifier, SourceAuthor, SourceRefMembership, SourceWork}
import scholarchain.core.model.{UpstreamSchemas, WorkLink}
import scholarchain.core.provenance.{Provenance, RunManifest}
import scholarchain.core.validation.{IdentifierRules, Normalize}

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}
import UpstreamOracle.{AffId, AuthorshipExpectation}

/** SYNTHETIC fixture RA (c13 repair, HA35): authorship-affiliation raw-string selection with
  * invalid raw strings, end to end through the public entry point with `--er-link-run`.
  *
  * DBLP side: W01 (2020; r1, r2, r3) and W02 (2020; r1, r2); researchers r1..r3 ACCEPTED. Source
  * works (OpenAlex), staged as source-work-v1 in the ingest run, plus a SYNTHETIC ER projection run
  * (work-link-v1, source-ref-membership-v1) whose manifest names the fixture's ER researcher and
  * work runs:
  *   - W101 -> W01 (cluster ACCEPTED), authorships:
  *     1. mixed (membership r1): valid, "", three spaces, CR, LF, CRLF, U+0096 inside, 2048 x
  *        (valid), 2049 y, TAB inside, Padded Univ with two leading and trailing spaces (kept
  *        untrimmed), non-ASCII printable;
  *     2. only invalid NON-blank strings plus a blank one (membership r2): CR inside, 2049 z, "";
  *     3. only blank strings: "", " TAB ", CRLF -> NO_AFFILIATION_DATA (still excluded, BLANK);
  *     4. identifier target (ROR) plus invalid raw strings (membership r3): nothing excluded;
  *     5. supplementary characters: 2048 q + NUL (TOO_LONG and CONTROL), 1024 emoji (= 2048 UTF-16
  *        units, valid), 1025 emoji (1025 code points but 2050 units: TOO_LONG), valid non-ASCII;
  *     6. DEL, U+009F, NUL inside -> ONLY_INVALID_RAW_STRINGS;
  *     7. NBSP (valid: not whitespace, not control) and U+001F (blank AND control);
  *     8. nothing at all;
  *   - W102 -> W02 (cluster ACCEPTED): the UNAFFECTED second work (one valid raw string, one ROR);
  *   - W103 (no link) and W104 -> W02 (cluster CONFLICT) with invalid strings: never considered by
  *     the raw rule, so nothing is excluded or counted for them.
  * Every expectation comes from [[UpstreamOracle]] (independent of core's rule functions) and is
  * also hand-computed below; the two must agree before the run output is compared.
  *
  * A CONTROL run stages the same inputs with every invalid raw string removed: everything except
  * authorship_affiliation and the authorship-affiliation counters must be equal by logical rows.
  * Files are written only under the suite's temporary directory.
  */
object RawAffFixture:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tera/W$n%02d"
  val Y2020: Oracle.Window = Oracle.Window("y2020", 2020, 2020)
  val WorkPolicy = "te-er-link-work-v1"
  val ResearcherPolicy = "te-er-link-researcher-v1"
  val ErLinkRun: String = Fixtures.runId(6390L)
  val ProjectionStep = "entity-resolution.upstream-projection"

  /** One source authorship: ROR identifiers (bare normalized IDs), raw strings, membership r(n). */
  final case class SA(
      name: String,
      rors: Vector[String] = Vector(),
      raws: Vector[String] = Vector(),
      member: Option[Int] = None
  )

  /** One OpenAlex source work `openalex:<native>`, linked to (DBLP work, cluster status) or not. */
  final case class SW(native: String, link: Option[(String, String)], authors: Vector[SA]):
    def id: String = s"openalex:$native"

  val Long2048: String = "x" * 2048
  val Long2049: String = "y" * 2049
  val Emoji: String = "😀"
  val Emoji2048Units: String = Emoji * 1024
  val Emoji2050Units: String = Emoji * 1025
  val TooLongAndNul: String = "q" * 2048 + "\u0000"
  // U+00A0 NO-BREAK SPACE, valid (not isBlank)
  val Nbsp: String = 0xa0.toChar.toString

  val works: Vector[SW] = Vector(
    SW(
      "W101",
      Some(wk(1) -> "ACCEPTED"),
      Vector(
        SA(
          "Ann Mixed",
          raws = Vector(
            "Dept A, Univ X",
            "",
            "   ",
            "\r",
            "\n",
            "\r\n",
            "Lab\u0096B",
            Long2048,
            Long2049,
            "Inst\tTab",
            "  Padded Univ  ",
            "Université 中文"
          ),
          member = Some(1)
        ),
        SA("Bob Invalid", raws = Vector("Univ\rCR", "z" * 2049, ""), member = Some(2)),
        SA("Cy Blank", raws = Vector("", " \t ", "\r\n")),
        SA(
          "Di Identified",
          rors = Vector("05dxps055"),
          raws = Vector("\u0096", "", Long2049),
          member = Some(3)
        ),
        SA(
          "Ed Supplementary",
          raws = Vector(TooLongAndNul, Emoji2048Units, Emoji2050Units, "Valid é")
        ),
        SA("Fay Control", raws = Vector("\u007f", "\u009f", "Nul\u0000Byte")),
        SA("Gus Nbsp", raws = Vector(Nbsp, "\u001f")),
        SA("Hal Nothing")
      )
    ),
    SW(
      "W102",
      Some(wk(2) -> "ACCEPTED"),
      Vector(
        SA("Ivy Valid", raws = Vector("Univ Z, Dept 9"), member = Some(1)),
        SA("Jo Ror", rors = Vector("042nb2s44"), member = Some(2))
      )
    ),
    SW("W103", None, Vector(SA("Kim Unlinked", raws = Vector("\r", "Ok Univ")))),
    SW(
      "W104",
      Some(wk(2) -> "CONFLICT"),
      Vector(SA("Lee Conflict", raws = Vector("\u0096", "")))
    )
  )

  /** The same works with every raw string the rule rejects removed (the CONTROL run). */
  def withoutInvalid(ws: Vector[SW]): Vector[SW] =
    ws.map(w =>
      w.copy(authors = w.authors.map(a => a.copy(raws = a.raws.filter(UpstreamOracle.validRaw))))
    )

  val fixture: Fixture = Fixture(
    Vector(
      FWork(wk(1), Some(2020), Vector(Some(r(1)), Some(r(2)), Some(r(3)))),
      FWork(wk(2), Some(2020), Vector(Some(r(1)), Some(r(2))))
    ),
    Vector(1, 2, 3).map(n => FResearcher(r(n))),
    hadoopCap = 10,
    runSeed = 63
  )

  val params: Params = Params(Vector(Y2020), cap = 4)

  // ---------------------------------------------------------------- hand-computed expectations

  /** Outcomes per authorship (12 authorships; 10 considered by the target rule). */
  val HandOutcomes: Map[String, Long] = Map(
    "MATCHED_BY_IDENTIFIER" -> 2L, // W101#4, W102#2
    "UNMATCHED_RAW_STRING_ONLY" -> 4L, // W101#1, #5, #7, W102#1
    "NO_AFFILIATION_DATA" -> 2L, // W101#3, #8
    "SOURCE_WORK_NOT_LINKED" -> 1L, // W103#1
    "SOURCE_WORK_LINK_NOT_ACCEPTED" -> 1L, // W104#1
    "ONLY_INVALID_RAW_STRINGS" -> 2L // W101#2, #6
  )

  /** Excluded strings: #1: 8, #2: 3, #3: 3, #5: 2, #6: 3, #7: 1 (U+001F). */
  val HandExcluded = 20L

  /** BLANK: #1 {2,3,4,5,6}, #2 {3}, #3 {1,2,3}, #7 {2} (U+001F is Java whitespace). TOO_LONG: #1
    * {9}, #2 {2}, #5 {1,3}. CONTROL_CHARACTER: #1 {4,5,6,7,10}, #2 {1}, #3 {2,3}, #5 {1}, #6
    * {1,2,3}, #7 {2}.
    */
  val HandByReason: Map[String, Long] =
    Map("BLANK" -> 10L, "TOO_LONG" -> 4L, "CONTROL_CHARACTER" -> 13L, "UNCLASSIFIED" -> 0L)

  val HandAuthorshipsWithExcluded = 6L

  /** Rows: W101#1 {1,8,11,12}, #4 ROR, #5 {2,4}, #7 {1}, W102#1 {1}, W102#2 ROR. */
  val HandRows = 10L

  /** Rows without researcher: W101#5 (2) and #7 (1). */
  val HandUnresolvedRows = 3L

  // ---------------------------------------------------------------- oracle expectations

  /** One authorship-affiliation-v1 row as compared (affiliationId is checked separately). */
  final case class ARow(
      workId: String,
      workLinkId: String,
      sourceWorkId: String,
      sourceAuthorRef: String,
      position: Long,
      researcherId: Option[String],
      researcherIdentityStatus: Option[String],
      membershipId: Option[String],
      targetStatus: String,
      institutionId: Option[String],
      institutionScheme: Option[String],
      rawAffiliationIndex: Option[Long],
      rawAffiliation: Option[String],
      evidenceBasis: String
  )

  /** (source work, position, outcome, expectation when considered by the target rule). */
  def outcomes(ws: Vector[SW]): Vector[(SW, Int, String, Option[AuthorshipExpectation])] =
    for
      w <- ws
      (a, i) <- w.authors.zipWithIndex
    yield
      val none = Option.empty[AuthorshipExpectation]
      w.link match
        case None                            => (w, i + 1, "SOURCE_WORK_NOT_LINKED", none)
        case Some((_, s)) if s != "ACCEPTED" => (w, i + 1, "SOURCE_WORK_LINK_NOT_ACCEPTED", none)
        case Some(_)                         =>
          val ids = a.rors.map(v => AffId("ROR", Some(v)))
          val e = UpstreamOracle.authorship(ids, a.raws, Map())
          (w, i + 1, e.outcome, Option(e))

  def expectedRows(ws: Vector[SW]): Vector[ARow] =
    for
      (w, position, _, exp) <- outcomes(ws)
      e <- exp.toVector
      (workId, _) <- w.link.toVector
      a = w.authors(position - 1)
      sar = UpstreamOracle.sourceAuthorRef(w.id, position)
      linkId = UpstreamOracle.workLinkId(workId, w.id, WorkPolicy)
      member = a.member.map(n => (r(n), UpstreamOracle.membershipId(r(n), sar, ResearcherPolicy)))
      base = ARow(
        workId,
        linkId,
        w.id,
        sar,
        position.toLong,
        member.map(_._1),
        member.map(_ => "ACCEPTED"),
        member.map(_._2),
        "",
        None,
        None,
        None,
        None,
        "OPENALEX_AUTHORSHIP"
      )
      row <- e.matched.map { t =>
        val scheme = if t.startsWith("institution:ror:") then "ROR" else "OPENALEX"
        base.copy(
          targetStatus = "MATCHED_BY_IDENTIFIER",
          institutionId = Some(t),
          institutionScheme = Some(scheme)
        )
      } ++ e.raw.map((i, s) =>
        base.copy(
          targetStatus = "UNMATCHED_RAW_STRING_ONLY",
          rawAffiliationIndex = Some(i.toLong),
          rawAffiliation = Some(s)
        )
      )
    yield row

  def actualRows(run: RunOutput): Vector[ARow] =
    run.rows("authorship_affiliation").map { x =>
      ARow(
        R.str(x, "workId"),
        R.str(x, "workLinkId"),
        R.str(x, "sourceWorkId"),
        R.str(x, "sourceAuthorRef"),
        R.lng(x, "position"),
        R.optStr(x, "researcherId"),
        R.optStr(x, "researcherIdentityStatus"),
        R.optStr(x, "membershipId"),
        R.str(x, "targetStatus"),
        R.optStr(x, "institutionId"),
        R.optStr(x, "institutionScheme"),
        R.optLng(x, "rawAffiliationIndex"),
        R.optStr(x, "rawAffiliation"),
        R.str(x, "evidenceBasis")
      )
    }

  // ---------------------------------------------------------------- staging (core wire lines)

  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw IllegalArgumentException(s"fixture value rejected: $m"), identity)

  private def rid(s: String): RunId = ok(RunId.parse(s))
  private def ref(s: String): StableRef = ok(StableRef.parse(s))
  private def src(s: String): SourceRecordId = ok(SourceRecordId.parse(s))

  def line[T](value: T)(using RecordCodec[T]): String =
    Wire.encode(value).fold(fs => throw IllegalArgumentException(s"rejected: $fs"), identity)

  private def projection(support: String, policy: String, erRun: String): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = Vector(rid(erRun)),
      supportRef = Some(support),
      step = ProjectionStep,
      stepVersion = "te-fixture-v1",
      policyVersion = Some(policy),
      runId = rid(ErLinkRun)
    )

  def workLinks(ws: Vector[SW], fx: Fixture): Vector[WorkLink] =
    ws.flatMap { w =>
      w.link.map { (dblp, status) =>
        val erRun = fx.runIds.erWork
        val wid = ok(WorkId.parse(dblp))
        val decision = MatchDecisionId.of(ref(dblp), ref(w.id), WorkPolicy, rid(erRun))
        WorkLink(
          linkId = WorkLinkId.of(wid, src(w.id), WorkPolicy),
          workId = wid,
          linkedRef = src(w.id),
          linkedSource = SourceType.OPENALEX,
          matchDecisionId = decision,
          decision = MatchOutcome.ACCEPTED,
          decisionConfidence = 0.99,
          matchPath = "EXACT_ID",
          identifierScheme = Some(IdentifierScheme.DOI),
          clusterIdentityStatus = MatchOutcome.valueOf(status),
          clusterIdentityConfidence = 0.99,
          policyVersion = WorkPolicy,
          erRunId = rid(erRun),
          provenance = projection(decision.value, WorkPolicy, erRun)
        )
      }
    }

  /** Memberships of the authorships with `member = Some(n)`; joinedBy names r(n)'s W01 mention. */
  def memberships(ws: Vector[SW], fx: Fixture): Vector[SourceRefMembership] =
    for
      w <- ws
      (a, i) <- w.authors.zipWithIndex
      n <- a.member.toVector
    yield
      val erRun = fx.runIds.erResearcher
      val researcher = fx.researchers.find(_.id == r(n)).get
      val rId = ok(ResearcherId.parse(researcher.id))
      val sref = ok(SourceRefs.author(src(w.id), i + 1))
      val joinedBy =
        MatchDecisionId.of(ref(s"mention:${wk(1)}#$n"), sref, ResearcherPolicy, rid(erRun))
      SourceRefMembership(
        membershipId = SourceRefMembershipId.of(rId, sref, ResearcherPolicy),
        researcherId = rId,
        ref = sref,
        refKind = SourceRefKind.SOURCE_AUTHOR,
        sourceRecordId = src(w.id),
        position = Some(i + 1),
        joinedBy = joinedBy,
        researcherIdentityStatus = researcher.status,
        researcherIdentityConfidence = researcher.confidence,
        policyVersion = ResearcherPolicy,
        erRunId = rid(erRun),
        provenance = projection(joinedBy.value, ResearcherPolicy, erRun)
      )

  def sourceWork(w: SW, ingestRun: String): SourceWork =
    val id = src(w.id)
    val prov = Provenance(
      sourceType = SourceType.OPENALEX,
      sourceRecordId = Some(id),
      snapshot = Some(Fixtures.Snapshot),
      inputRunIds = Vector.empty,
      step = "hadoop.source-normalize",
      stepVersion = "te-fixture-v1",
      runId = rid(ingestRun)
    )
    def ident(scheme: IdentifierScheme, raw: String, kind: OpenAlexKind) =
      val (text, findings) = IdentifierRules.normalize(scheme, raw, "x", Some(kind)).get
      require(findings.isEmpty && text.value.nonEmpty, s"fixture identifier $scheme $raw")
      ExternalIdentifier(scheme, raw, text.value, prov)
    val title = s"Source work ${w.id}"
    val workIdent =
      ident(IdentifierScheme.OPENALEX, s"https://openalex.org/${w.native}", OpenAlexKind.WORK)
    SourceWork(
      sourceRecordId = id,
      source = SourceType.OPENALEX,
      title = title,
      normalizedTitle = Normalize.title(title),
      externalIds = Vector(workIdent),
      authors = w.authors.zipWithIndex.map { (a, i) =>
        SourceAuthor(
          position = i + 1,
          name = a.name,
          normalizedName = Normalize.name(a.name),
          sourceAuthorIds = Vector.empty,
          affiliations = a.rors.map(v =>
            ident(IdentifierScheme.ROR, s"https://ror.org/$v", OpenAlexKind.INSTITUTION)
          ),
          rawAffiliations = a.raws
        )
      },
      findings = Vector.empty,
      provenance = prov
    )

  def projectionManifest(fx: Fixture): RunManifest =
    RunManifest(
      runId = rid(ErLinkRun),
      parentRunIds = Vector(rid(fx.runIds.erResearcher), rid(fx.runIds.erWork)),
      step = ProjectionStep,
      stepVersion = "te-fixture-v1",
      codeRevision = "0" * 40,
      configVersion = 1,
      configHash = "sha256:" + "0" * 64,
      inputs = Vector.empty,
      parameters = Map(),
      outputSchemaVersions = UpstreamSchemas.ErProjectionOutputSchemaVersions.map(_.value),
      createdAt = "2026-11-11T00:00:00Z"
    )

  /** Writes the source works into the fixture's ingest run and the projection run under the run's
    * own directory; records every written file's bytes in `written`; returns `--er-link-run`.
    */
  def stage(ws: Vector[SW], written: mutable.Map[Path, Array[Byte]])(
      layout: Fixtures.Layout,
      runDir: Path
  ): Vector[String] =
    val fx = fixture
    val link = runDir.resolve("er-link").toAbsolutePath
    def put(file: Path, text: String): Unit =
      Files.createDirectories(file.getParent)
      val bytes = text.getBytes(UTF_8)
      Files.write(file, bytes)
      written(file) = bytes
    def dataset(dir: Path, lines: Vector[String]): Unit =
      put(dir.resolve("part-00000"), if lines.isEmpty then "" else lines.mkString("", "\n", "\n"))
    dataset(
      layout.ingest.resolve("jobs/source-normalize/source-work"),
      ws.map(w => line(sourceWork(w, fx.runIds.ingest)))
    )
    dataset(link.resolve("work-link"), workLinks(ws, fx).map(l => line(l)))
    dataset(link.resolve("source-ref-membership"), memberships(ws, fx).map(m => line(m)))
    put(link.resolve("_manifest/run-manifest.json"), line(projectionManifest(fx)) + "\n")
    Vector("--er-link-run", link.toString)

class RawAffiliationSelectionAdversarialSuite extends IndependentSparkSuite:
  import RawAffFixture.*

  private val writtenAdversarial = mutable.LinkedHashMap[Path, Array[Byte]]()
  private val writtenControl = mutable.LinkedHashMap[Path, Array[Byte]]()

  private lazy val adversarial: RunOutput = runAnalysis(
    fixture,
    params,
    "raw-aff-adversarial",
    Fixtures.runId(6311L),
    stage(works, writtenAdversarial)
  )
  private lazy val control: RunOutput = runAnalysis(
    fixture,
    params,
    "raw-aff-control",
    Fixtures.runId(6312L),
    stage(withoutInvalid(works), writtenControl)
  )

  private def assertCompleted(run: RunOutput, label: String): Unit =
    assertEquals(run.exitCode, 0, s"$label: run aborted or failed (output ${run.out})")
    assert(run.gatePassed, s"$label: ${run.gateReasons.mkString("; ")}")
    assertEquals(run.gateReasons, Vector.empty[String], label)
    // the run really consumed the projection run
    assertEquals(run.runManifest("parameters")("spark.erLinkRunId").str, ErLinkRun, label)

  private def counter(run: RunOutput, suffix: String): Vector[Long] =
    run.counter(s"authorshipAffiliation$suffix")

  // ---------------------------------------------------------------- RA0: pure checks

  test("RA0 oracle = hand-computed expectations; staged lines carry the strings; IDs by formula") {
    val considered = outcomes(works)
    val counts = considered.groupMapReduce(_._3)(_ => 1L)(_ + _)
    UpstreamOracle.AffiliationOutcomes.foreach { o =>
      assertEquals(counts.getOrElse(o, 0L), HandOutcomes(o), o)
    }
    val (total, byReason, withExcluded) =
      UpstreamOracle.exclusionCounts(considered.flatMap(_._4))
    assertEquals(total, HandExcluded)
    assertEquals(byReason, HandByReason)
    assertEquals(withExcluded, HandAuthorshipsWithExcluded)
    val rows = expectedRows(works)
    assertEquals(rows.size.toLong, HandRows)
    assertEquals(rows.count(_.researcherId.isEmpty).toLong, HandUnresolvedRows)
    // original indices of the mixed authorship (gaps kept, never renumbered), exact strings
    val mixed = rows.filter(_.sourceAuthorRef == "source-author:openalex:W101#1")
    assertEquals(mixed.flatMap(_.rawAffiliationIndex), Vector(1L, 8L, 11L, 12L))
    assertEquals(mixed.flatMap(_.rawAffiliation)(1), Long2048)
    assertEquals(mixed.flatMap(_.rawAffiliation)(2), "  Padded Univ  ")
    // the staged source-work lines really contain every adversarial string, unchanged
    val ws = works.map(w => ujson.read(line(sourceWork(w, fixture.runIds.ingest))))
    works.zip(ws).foreach { (w, j) =>
      w.authors.zipWithIndex.foreach { (a, i) =>
        val got = j("authors")(i)("rawAffiliations").arr.toVector.map(_.str)
        assertEquals(got, a.raws, s"${w.id}#${i + 1}")
      }
    }
    // no staged line contains a raw line break (one record per line)
    works.foreach { w =>
      val l = line(sourceWork(w, fixture.runIds.ingest))
      assert(!l.exists(c => c == '\n' || c == '\r'), w.id)
    }
    // staged IDs equal the independent formulas
    workLinks(works, fixture).foreach { l =>
      assertEquals(
        l.linkId.value,
        UpstreamOracle.workLinkId(l.workId.value, l.linkedRef.value, WorkPolicy)
      )
    }
    memberships(works, fixture).foreach { m =>
      assertEquals(
        m.membershipId.value,
        UpstreamOracle.membershipId(m.researcherId.value, m.ref.value, ResearcherPolicy)
      )
    }
  }

  // ---------------------------------------------------------------- RA1: run completes

  test("RA1 the run with invalid raw strings completes: exit 0, gate passed, no abort") {
    assertCompleted(adversarial, "adversarial")
  }

  // ---------------------------------------------------------------- RA2: exact rows

  test("RA2 authorship_affiliation rows = oracle: valid strings only, original index, exact") {
    val run = adversarial
    assertCompleted(run, "adversarial")
    val got = actualRows(run)
    val want = expectedRows(works)
    assertEquals(got.sortBy(_.toString), want.sortBy(_.toString))
    // every emitted raw string obeys the rule (checked without the oracle's helper)
    got.flatMap(_.rawAffiliation).foreach { s =>
      assert(!s.isBlank, "blank raw string emitted")
      assert(s.length <= 2048, s"raw string of length ${s.length} emitted")
      assert(!s.exists(Character.isISOControl), s"control character emitted: ${s.take(40)}")
    }
    // boundary strings survive exactly (no trimming, truncation or replacement)
    val raws = got.flatMap(_.rawAffiliation).toSet
    Vector(Long2048, Emoji2048Units, "  Padded Univ  ", Nbsp, "Université 中文")
      .foreach(s => assert(raws(s), s"missing exact string of length ${s.length}"))
    Vector(Long2049, Emoji2050Units, TooLongAndNul, "Lab\u0096B", "Inst\tTab", "\u001f")
      .foreach(s => assert(!raws(s), s"excluded string of length ${s.length} emitted"))
    // nothing for the never-considered works, nothing raw for the identifier authorship
    assert(!got.exists(r => Set("openalex:W103", "openalex:W104")(r.sourceWorkId)))
    assertEquals(
      got.filter(_.sourceAuthorRef == "source-author:openalex:W101#4").map(_.targetStatus),
      Vector("MATCHED_BY_IDENTIFIER")
    )
    // IDs by the independent formula (raw targets keyed raw:<ORIGINAL index>)
    run.rows("authorship_affiliation").foreach { x =>
      val sar = R.str(x, "sourceAuthorRef")
      val key = R.optStr(x, "institutionId").getOrElse(s"raw:${R.lng(x, "rawAffiliationIndex")}")
      assertEquals(
        R.str(x, "affiliationId"),
        UpstreamOracle.affiliationId(R.str(x, "workId"), sar, key, R.str(x, "policyVersion")),
        sar
      )
    }
    assertEquals(got.size.toLong, HandRows)
  }

  // ---------------------------------------------------------------- RA3: outcome counters

  test("RA3 six outcome counters per authorship = oracle (incl. ONLY_INVALID_RAW_STRINGS)") {
    val run = adversarial
    assertCompleted(run, "adversarial")
    val counts = outcomes(works).groupMapReduce(_._3)(_ => 1L)(_ + _)
    UpstreamOracle.AffiliationOutcomes.foreach { o =>
      assertEquals(counter(run, UpstreamOracle.camel(o)), Vector(counts.getOrElse(o, 0L)), o)
      assertEquals(counter(run, UpstreamOracle.camel(o)), Vector(HandOutcomes(o)), s"$o (hand)")
    }
    assertEquals(counter(run, "OnlyInvalidRawStrings"), Vector(2L))
    assertEquals(counter(run, "Authorships"), Vector(HandOutcomes.values.sum))
    assertEquals(counter(run, "Rows"), Vector(HandRows))
    assertEquals(counter(run, "ResearcherUnresolvedRows"), Vector(HandUnresolvedRows))
  }

  // ---------------------------------------------------------------- RA4: exclusion counters

  test("RA4 excluded raw-string counters (strings, per reason, authorships) = oracle") {
    val run = adversarial
    assertCompleted(run, "adversarial")
    val (total, byReason, withExcluded) =
      UpstreamOracle.exclusionCounts(outcomes(works).flatMap(_._4))
    assertEquals(counter(run, "RawStringsExcluded"), Vector(total), "total")
    assertEquals(counter(run, "RawStringsExcluded"), Vector(HandExcluded), "total (hand)")
    UpstreamOracle.ExclusionReasons.foreach { r =>
      val name = s"RawStringsExcluded${UpstreamOracle.camel(r)}"
      assertEquals(counter(run, name), Vector(byReason(r)), r)
      assertEquals(counter(run, name), Vector(HandByReason(r)), s"$r (hand)")
    }
    assertEquals(counter(run, "RawStringsExcludedUnclassified"), Vector(0L))
    assertEquals(counter(run, "AuthorshipsWithExcludedRawStrings"), Vector(withExcluded))
    assertEquals(
      counter(run, "AuthorshipsWithExcludedRawStrings"),
      Vector(HandAuthorshipsWithExcluded)
    )
  }

  // ---------------------------------------------------------------- RA5: inputs unchanged

  test("RA5 the staged source-work and projection input files are byte-unchanged after the run") {
    val run = adversarial
    assertCompleted(run, "adversarial")
    assert(writtenAdversarial.nonEmpty)
    writtenAdversarial.foreach { (file, bytes) =>
      assert(Files.isRegularFile(file), s"$file missing after the run")
      assert(java.util.Arrays.equals(Files.readAllBytes(file), bytes), s"$file changed")
    }
    // no file was added to (or removed from) the staged input directories
    writtenAdversarial.keys.map(_.getParent).toVector.distinct.foreach { dir =>
      val listing = Files.list(dir)
      val names =
        try listing.iterator().asScala.map(_.getFileName.toString).toVector.sorted
        finally listing.close()
      val want = writtenAdversarial.keys.filter(_.getParent == dir).map(_.getFileName.toString)
      assertEquals(names, want.toVector.sorted, dir.toString)
    }
  }

  // ---------------------------------------------------------------- RA6: nothing else changes

  test("RA6 vs the run WITHOUT the invalid strings: works, researchers, every other table equal") {
    val a = adversarial
    val b = control
    assertCompleted(a, "adversarial")
    assertCompleted(b, "control")
    // the control run itself follows the oracle and excludes nothing
    assertEquals(
      actualRows(b).sortBy(_.toString),
      expectedRows(withoutInvalid(works)).sortBy(_.toString)
    )
    assertEquals(counter(b, "RawStringsExcluded"), Vector(0L))
    assertEquals(counter(b, "OnlyInvalidRawStrings"), Vector(0L))
    assertEquals(counter(b, "Authorships"), counter(a, "Authorships"))
    // logical rows of every table: only authorship_affiliation and stage_count may differ
    val report = tmpRoot.resolve("raw-aff-compare.json")
    val code = CompareLogicalRows.compareRuns(spark, a.out, b.out, report)
    val doc = ujson.read(Files.readString(report, UTF_8))
    assertEquals(doc("unsupportedTables").arr.size, 0, ujson.write(doc("unsupportedTables")))
    assertEquals(doc("manifestProblems").arr.size, 0, ujson.write(doc("manifestProblems")))
    val allowed = Set("authorship_affiliation", "stage_count")
    doc("tables").arr.foreach { t =>
      val table = t("table").str
      if !allowed(table) then
        assert(t.obj.contains("comparison"), t.toString)
        assertEquals(t("comparison")("equal").bool, true, t.toString)
    }
    assert(doc("tables").arr.exists(_("table").str == "authorship_affiliation"))
    assertEquals(code, CompareLogicalRows.ExitDifferent, ujson.write(doc("tables")).take(4000))
    // stage counters: equal except the authorship-affiliation ones
    def others(run: RunOutput): Map[(String, String, Option[String]), Long] =
      run.stageCounts
        .filterNot(_._2.startsWith("authorshipAffiliation"))
        .map(c => (c._1, c._2, c._3) -> c._4)
        .toMap
    assertEquals(others(a), others(b))
    // the unaffected second work: identical rows (IDs included) in both runs
    def w102(run: RunOutput) = run
      .rows("authorship_affiliation")
      .filter(x => R.str(x, "sourceWorkId") == "openalex:W102")
      .map(_.toString)
      .sorted
    assertEquals(w102(a), w102(b))
    assertEquals(w102(a).size, 2)
    // the adversarial work's researchers keep their rows where a valid string or ID exists
    val researchersA = actualRows(a).flatMap(_.researcherId).toSet
    assertEquals(researchersA, Set(r(1), r(2), r(3)))
  }
