package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat

import scholarchain.core.enums.{IdentifierScheme, MatchOutcome, SourceType}
import scholarchain.core.id.{AuthorMentionId, MatchDecisionId, ResearcherId, RunId}
import scholarchain.core.id.{SourceRecordId, StableRef, WorkId}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{AuthorMention, CanonicalResearcher, CoauthorPairCandidate}
import scholarchain.core.model.{ExternalIdentifier, Institution, MatchDecision}
import scholarchain.core.model.{SourceEmployment, SourcePerson, WorkRecord}
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.core.validation.{Normalize, YearPolicy}

/** SYNTHETIC input fixtures written exactly where `scholarchain.spark.io.InputPaths` reads them:
  * Phase 4 ingest run (`jobs/dblp-sparql-extract/work`, `.../dblp-work-metadata`,
  * `jobs/coauthor-pair-expansion/coauthor-pair-candidate`, `jobs/source-normalize/{source-person,
  * institution}`), the ER researcher run (`canonical-researcher`, `match-decision`), plus a
  * `_manifest/run-manifest.json` for each of the four runs. Every line is encoded with the core
  * codecs (`Wire.encode`), so a fixture line is valid input by construction. All files live under a
  * test-owned temporary directory.
  */
object Fixtures:
  val Snapshot = "dblp-te-fixture"

  /** One canonical work: `authors(i)` is the researcher listing mention i+1, or None (no canonical
    * researcher lists it: unresolved). `lines` > 1 writes identical duplicate work lines.
    */
  final case class FWork(
      workId: String,
      year: Option[Int],
      authors: Vector[Option[String]],
      lines: Int = 1
  ):
    def mentionId(position: Int): String = s"mention:$workId#$position"

  final case class FResearcher(
      id: String,
      status: MatchOutcome = MatchOutcome.ACCEPTED,
      confidence: Double = 0.95
  )

  /** One ER match decision between two stable references (mention IDs or researcher IDs). */
  final case class FDecision(source: String, target: String, outcome: MatchOutcome)

  /** One SYNTHETIC ORCID person record (source-person-v1, `orcid:<orcid>`): `orcid` is a valid iD
    * (see [[orcid]]); `rors` are its employments in order, each a bare normalized ROR ID (written
    * as `https://ror.org/<id>` with source `ROR`) or None (an undisambiguated organization).
    */
  final case class FPerson(orcid: String, rors: Vector[Option[String]])

  /** One SYNTHETIC institution record (institution-v1, `openalex:<openAlexId>`) with one ROR
    * identifier `ror` (bare normalized ID, written as `https://ror.org/<id>`).
    */
  final case class FInstitution(openAlexId: String, name: String, ror: String)

  /** `extraCandidates` (workId, positionA, positionB) are emitted once more on top of the
    * Hadoop-style candidates, WITHOUT a duplicate work line behind them. `extraMembers` (researcher
    * -> mention IDs) are listed as members of that canonical researcher in addition to its work
    * mentions; a mention no work has is a DANGLING member (it never enters `resolution`).
    *
    * Enrichment inputs (HA6 hub fixture; all empty by default, so every earlier fixture writes the
    * same bytes as before): `orcids` (researcher -> ORCID iDs) become ORCID external identifiers of
    * that canonical researcher; `persons` and `institutions` are written as the source-person and
    * institution datasets of the ingest run (empty files otherwise).
    */
  final case class Fixture(
      works: Vector[FWork],
      researchers: Vector[FResearcher],
      hadoopCap: Int,
      runSeed: Int,
      decisions: Vector[FDecision] = Vector.empty,
      extraCandidates: Vector[(String, Int, Int)] = Vector.empty,
      extraMembers: Map[String, Vector[String]] = Map.empty,
      orcids: Map[String, Vector[String]] = Map.empty,
      persons: Vector[FPerson] = Vector.empty,
      institutions: Vector[FInstitution] = Vector.empty
  ):
    /** Removed duplicate lines per work (the evidence for DUPLICATE_WORK_LINE). */
    def removedLines: Map[String, Int] = works.map(w => w.workId -> (w.lines - 1)).toMap

    /** The decisions as the oracle sees them (IDs by the core MatchDecisionId formula). */
    def oracleDecisions: Vector[Oracle.Decision] =
      decisions.map { d =>
        Oracle.Decision(decisionId(d, this), d.source, d.target, d.outcome.toString)
      }

    def resolution: Map[String, Option[String]] =
      works.flatMap(w => w.authors.zipWithIndex.map((r, i) => w.mentionId(i + 1) -> r)).toMap

    def members: Map[String, Vector[String]] =
      val fromWorks = resolution.toVector.collect { case (m, Some(r)) => r -> m }
      val extra = extraMembers.toVector.flatMap((r, ms) => ms.map(r -> _))
      (fromWorks ++ extra)
        .groupBy(_._1)
        .map((r, ms) => r -> ms.map(_._2).distinct.sorted)

    def oracleWorks: Vector[Oracle.Work] =
      works.map { w =>
        Oracle.Work(
          w.workId,
          w.year,
          w.authors.zipWithIndex.map((r, i) => Oracle.Mention(w.mentionId(i + 1), r))
        )
      }

    /** Hadoop-style candidates: every position pair of every work LINE with at most hadoopCap
      * mentions.
      */
    def candidates: Vector[(String, String, String)] =
      works.flatMap { w =>
        val n = w.authors.size
        if n > hadoopCap then Vector.empty
        else
          val one = for
            i <- (1 to n).toVector
            j <- ((i + 1) to n).toVector
          yield (w.workId, w.mentionId(i), w.mentionId(j))
          Vector.fill(w.lines)(one).flatten
      } ++ extraCandidates.map { (wid, a, b) =>
        (wid, s"mention:$wid#$a", s"mention:$wid#$b")
      }

    def runIds: RunIds = RunIds.of(runSeed)

  final case class RunIds(ingest: String, derive: String, erResearcher: String, erWork: String):
    def all: Vector[String] = Vector(ingest, derive, erResearcher, erWork)

  object RunIds:
    def of(seed: Int): RunIds =
      def id(k: Int): String = runId(seed.toLong * 10L + k.toLong)
      RunIds(id(1), id(2), id(3), id(4))

  /** A valid v4-shaped run ID with a readable number. */
  def runId(n: Long): String = f"run-00000000-0000-4000-8000-$n%012d"

  /** Readable researcher IDs whose code-point order is numeric order. */
  def scId(n: Int): String = f"sc-researcher:v1:$n%064x"

  /** Hash-like researcher IDs (high entropy; used for the driver-guard graph). */
  def hashedId(n: Int): String =
    val md = MessageDigest.getInstance("SHA-256")
    "sc-researcher:v1:" + HexFormat.of().formatHex(md.digest(s"te-guard-$n".getBytes(UTF_8)))

  /** A valid ORCID iD (ISO 7064 MOD 11-2 check character) numbered `n` in the 0000-0002 block:
    * `0000-0002-nnnn-nnnc`. Fixed width, so code-point order of the iDs is numeric order of `n`.
    */
  def orcid(n: Int): String =
    require(n >= 0 && n <= 9999999, s"ORCID number $n is outside 0..9999999")
    val base = f"00000002$n%07d"
    val total = base.foldLeft(0)((acc, c) => (acc + (c - '0')) * 2)
    val result = (12 - total % 11) % 11
    val d = base + (if result == 10 then "X" else result.toString)
    s"${d.substring(0, 4)}-${d.substring(4, 8)}-${d.substring(8, 12)}-${d.substring(12, 16)}"

  final case class Layout(ingest: Path, derive: Path, erResearcher: Path, erWork: Path)

  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw IllegalArgumentException(s"fixture value rejected: $m"), identity)

  private def line[T](value: T)(using RecordCodec[T]): String =
    Wire.encode(value).fold(fs => throw IllegalArgumentException(s"rejected: $fs"), identity)

  private def rid(s: String): RunId = ok(RunId.parse(s))

  private def dblpProvenance(workId: String, step: String, run: String): Provenance =
    Provenance(
      sourceType = SourceType.DBLP,
      sourceRecordId = Some(ok(SourceRecordId.parse(workId))),
      snapshot = Some(Snapshot),
      inputRunIds = Vector.empty,
      step = step,
      stepVersion = "te-fixture-v1",
      runId = rid(run)
    )

  def workRecord(w: FWork, ingestRun: String): WorkRecord =
    val wid = ok(WorkId.parse(w.workId))
    val prov = dblpProvenance(w.workId, "hadoop.dblp-sparql-extract", ingestRun)
    val (year, findings) = Normalize.year(w.year.map(_.toString), YearPolicy(1900, 2100))
    val title = s"Synthetic fixture work ${w.workId}"
    val authors = w.authors.indices.toVector.map { i =>
      val name = s"Author ${i + 1} of ${w.workId}"
      AuthorMention(
        mentionId = ok(AuthorMentionId.of(wid, i + 1)),
        workId = wid,
        position = i + 1,
        name = name,
        normalizedName = Normalize.name(name),
        sourceAuthorIds = Vector.empty,
        provenance = prov
      )
    }
    WorkRecord(
      workId = wid,
      source = SourceType.DBLP,
      sourceRecordId = ok(SourceRecordId.parse(w.workId)),
      title = title,
      normalizedTitle = Normalize.title(title),
      year = year,
      authors = authors,
      externalIds = Vector.empty,
      findings = findings,
      provenance = prov
    )

  private def researcher(
      r: FResearcher,
      members: Vector[String],
      ids: RunIds,
      orcids: Vector[String]
  ) =
    val provenance = Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = Vector(rid(ids.ingest)),
      step = "entity-resolution.researcher",
      stepVersion = "te-fixture-v1",
      policyVersion = Some("te-er-fixture-v1"),
      runId = rid(ids.erResearcher)
    )
    val externalIds = orcids.map { o =>
      require(Normalize.orcid(o)._1.value.contains(o), s"fixture ORCID $o is not normalized")
      ExternalIdentifier(IdentifierScheme.ORCID, o, Some(o), provenance)
    }
    CanonicalResearcher(
      researcherId = ok(ResearcherId.parse(r.id)),
      displayName = s"Researcher ${r.id.takeRight(8)}",
      externalIds = externalIds,
      memberMentionIds = members.map(m => ok(AuthorMentionId.parse(m))),
      identityConfidence = r.confidence,
      identityStatus = r.status,
      policyVersion = "te-er-fixture-v1",
      provenance = provenance
    )

  private def sourceProvenance(source: SourceType, id: SourceRecordId, run: String): Provenance =
    Provenance(
      sourceType = source,
      sourceRecordId = Some(id),
      snapshot = Some(Snapshot),
      inputRunIds = Vector.empty,
      step = "hadoop.source-normalize",
      stepVersion = "te-fixture-v1",
      runId = rid(run)
    )

  private def rorRaw(ror: String): String =
    val raw = s"https://ror.org/$ror"
    require(Normalize.ror(raw, "ror")._1.value.contains(ror), s"fixture ROR $ror is not valid")
    raw

  /** A source-person-v1 record of `p` (every employment ROR checked by the core rule). */
  def personRecord(p: FPerson, ingestRun: String): SourcePerson =
    val (text, findings) = Normalize.orcid(p.orcid)
    require(findings.isEmpty && text.value.contains(p.orcid), s"fixture ORCID ${p.orcid}")
    val id = ok(SourceRecordId.of(SourceType.ORCID, p.orcid))
    val prov = sourceProvenance(SourceType.ORCID, id, ingestRun)
    val employments = p.rors.zipWithIndex.map {
      case (Some(ror), i) =>
        val (e, fs) = SourceEmployment.of(
          Some(s"Organization $ror"),
          Some(rorRaw(ror)),
          Some("ROR"),
          s"employments[$i]",
          prov
        )
        require(fs.isEmpty, s"fixture employment $ror: $fs")
        e
      case (None, _) => SourceEmployment(organizationName = Some("Undisambiguated organization"))
    }
    SourcePerson(
      sourceRecordId = id,
      orcid = text,
      givenNames = Some("Synthetic"),
      familyName = Some(s"Person ${p.orcid}"),
      creditName = None,
      workDois = Vector.empty,
      employments = employments,
      findings = Vector.empty,
      provenance = prov
    )

  /** An institution-v1 record of `i` (OpenAlex source record, one ROR identifier). */
  def institutionRecord(i: FInstitution, ingestRun: String): Institution =
    val id = ok(SourceRecordId.of(SourceType.OPENALEX, i.openAlexId))
    val prov = sourceProvenance(SourceType.OPENALEX, id, ingestRun)
    val ror = ExternalIdentifier(IdentifierScheme.ROR, rorRaw(i.ror), Some(i.ror), prov)
    Institution(
      institutionId = ok(StableRef.parse(id.value)),
      name = i.name,
      normalizedName = Normalize.name(i.name),
      countryCode = None,
      externalIds = Vector(ror),
      provenance = prov
    )

  private val ErPolicy = "te-er-fixture-v1"

  /** The decision ID of a fixture decision (core MatchDecisionId formula, ER researcher run). */
  def decisionId(d: FDecision, fx: Fixture): String =
    val source = ok(StableRef.parse(d.source))
    val target = ok(StableRef.parse(d.target))
    MatchDecisionId.of(source, target, ErPolicy, rid(fx.runIds.erResearcher)).value

  private def decision(d: FDecision, fx: Fixture): MatchDecision =
    val run = rid(fx.runIds.erResearcher)
    MatchDecision(
      decisionId = ok(MatchDecisionId.parse(decisionId(d, fx))),
      sourceId = ok(StableRef.parse(d.source)),
      targetId = ok(StableRef.parse(d.target)),
      features = Map.empty,
      rulesFired = Vector.empty,
      decision = d.outcome,
      confidence = 0.9,
      reasonCodes = Vector.empty,
      policyVersion = ErPolicy,
      decidedAt = "2026-11-11T00:00:00Z",
      runId = run,
      provenance = Provenance(
        sourceType = SourceType.SCHOLARCHAIN,
        inputRunIds = Vector(rid(fx.runIds.ingest)),
        step = "entity-resolution.match",
        stepVersion = "te-fixture-v1",
        policyVersion = Some(ErPolicy),
        runId = run
      )
    )

  private def candidate(wid: String, year: Option[Int], a: String, b: String, run: String) =
    val ma = ok(AuthorMentionId.parse(a))
    val mb = ok(AuthorMentionId.parse(b))
    CoauthorPairCandidate(
      workId = ok(WorkId.parse(wid)),
      year = year,
      mentionA = ma,
      positionA = ma.position,
      mentionB = mb,
      positionB = mb.position,
      provenance = dblpProvenance(wid, "hadoop.coauthor-pair-expansion", run)
    )

  private def manifest(
      run: String,
      parents: Vector[String],
      step: String,
      parameters: Map[String, String]
  ): RunManifest =
    RunManifest(
      runId = rid(run),
      parentRunIds = parents.map(rid),
      step = step,
      stepVersion = "te-fixture-v1",
      codeRevision = "0" * 40,
      configVersion = 1,
      configHash = "sha256:" + "0" * 64,
      inputs =
        if parents.nonEmpty then Vector.empty
        else
          Vector(
            DatasetInput(
              SourceType.DBLP,
              Snapshot,
              "sha256:" + "0" * 64,
              "file:///synthetic-test-engineer-fixture"
            )
          )
      ,
      parameters = parameters,
      outputSchemaVersions = Vector("work-v1"),
      createdAt = "2026-11-11T00:00:00Z"
    )

  def writeLines(dir: Path, lines: Seq[String]): Unit =
    Files.createDirectories(dir)
    val text = if lines.isEmpty then "" else lines.mkString("", "\n", "\n")
    Files.write(dir.resolve("part-00000"), text.getBytes(UTF_8))

  private def writeManifest(runDir: Path, m: RunManifest): Unit =
    val dir = Files.createDirectories(runDir.resolve("_manifest"))
    Files.write(dir.resolve("run-manifest.json"), (line(m) + "\n").getBytes(UTF_8))

  /** Writes the four run directories of `fx` under `root` (a test temporary directory). */
  def write(root: Path, fx: Fixture): Layout =
    val ids = fx.runIds
    val layout = Layout(
      root.resolve("ingest"),
      root.resolve("derive"),
      root.resolve("er-researcher"),
      root.resolve("er-work")
    )
    val workLines = fx.works.flatMap(w => Vector.fill(w.lines)(line(workRecord(w, ids.ingest))))
    val years = fx.works.map(w => w.workId -> w.year).toMap
    val candidateLines =
      fx.candidates.map((w, a, b) => line(candidate(w, years(w), a, b, ids.ingest)))
    val members = fx.members
    val researcherLines = fx.researchers
      .filter(r => members.contains(r.id))
      .map(r => line(researcher(r, members(r.id), ids, fx.orcids.getOrElse(r.id, Vector.empty))))
    val personLines = fx.persons.map(p => line(personRecord(p, ids.ingest)))
    val institutionLines = fx.institutions.map(i => line(institutionRecord(i, ids.ingest)))
    val ingestJobs = layout.ingest.resolve("jobs")
    val candidateDir = ingestJobs.resolve("coauthor-pair-expansion/coauthor-pair-candidate")
    writeLines(ingestJobs.resolve("dblp-sparql-extract/work"), workLines)
    writeLines(ingestJobs.resolve("dblp-sparql-extract/dblp-work-metadata"), Vector.empty)
    writeLines(candidateDir, candidateLines)
    writeLines(ingestJobs.resolve("source-normalize/source-person"), personLines)
    writeLines(ingestJobs.resolve("source-normalize/institution"), institutionLines)
    writeLines(layout.erResearcher.resolve("canonical-researcher"), researcherLines)
    writeLines(
      layout.erResearcher.resolve("match-decision"),
      fx.decisions.map(d => line(decision(d, fx)))
    )
    Files.createDirectories(layout.derive)
    Files.createDirectories(layout.erWork)
    val cap = Map("ingestion.maxPairExpansionTeamSize" -> fx.hadoopCap.toString)
    writeManifest(layout.ingest, manifest(ids.ingest, Vector.empty, "hadoop.ingest", cap))
    writeManifest(layout.derive, manifest(ids.derive, Vector(ids.ingest), "hadoop.derive", Map()))
    writeManifest(
      layout.erResearcher,
      manifest(ids.erResearcher, Vector(ids.ingest), "entity-resolution.researcher", Map())
    )
    writeManifest(
      layout.erWork,
      manifest(ids.erWork, Vector(ids.ingest), "entity-resolution.work", Map())
    )
    layout

  /** Analysis parameters of one run (every value explicit; nothing defaults inside the job). */
  final case class Params(
      windows: Vector[Oracle.Window],
      cap: Int,
      representativeLimit: Int = 2,
      maximumTeamLimit: Int = 2,
      componentCap: Int = 30,
      kcoreCap: Int = 30,
      selfWeight: Double = 1.0,
      communityCap: Int = 20,
      lookback: Int = 4,
      maxDepth: Int = 4,
      sampleSize: Int = 100,
      seed: Long = 42L,
      percentile: Double = 0.9,
      exactMax: Int = 1000,
      pathPairs: Vector[(String, String)] = Vector.empty,
      rowsPerFile: Option[Long] = None,
      edgeEvidenceLimit: Option[Int] = None,
      communityAlgorithm: Option[String] = None
  ):
    def windowsArg: String = windows.map(w => s"${w.label}=${w.start}-${w.end}").mkString(";")

    /** The optional c2 options (absent by default, so the argument list is the milestone's).
      * `communityAlgorithm` (HA51, label-propagation-v2 suites) is passed verbatim as
      * `--community-algorithm` (absent by default: every earlier argument vector is unchanged).
      */
    def optionalArgs: Vector[String] =
      rowsPerFile.toVector.flatMap(r => Vector("--rows-per-file", r.toString)) ++
        edgeEvidenceLimit.toVector.flatMap(k =>
          Vector("--edge-evidence-representative-limit", k.toString)
        ) ++
        communityAlgorithm.toVector.flatMap(a => Vector("--community-algorithm", a))

  /** Command-line arguments of `RunCollaborationAnalysis` for one fixture run. */
  def args(
      layout: Layout,
      out: Path,
      checkpoint: Path,
      runId: String,
      p: Params,
      pairsFile: Path
  ): Vector[String] =
    if p.pathPairs.nonEmpty then
      writeText(pairsFile, p.pathPairs.map((s, t) => s"$s $t").mkString("", "\n", "\n"))
    Vector(
      "--ingest-run" -> layout.ingest.toString,
      "--derive-run" -> layout.derive.toString,
      "--er-researcher-run" -> layout.erResearcher.toString,
      "--er-work-run" -> layout.erWork.toString,
      "--out" -> out.toString,
      "--code-revision" -> "0" * 40,
      "--tree-state" -> "unknown",
      "--windows" -> p.windowsArg,
      "--max-pair-expansion-team-size" -> p.cap.toString,
      "--representative-work-limit" -> p.representativeLimit.toString,
      "--maximum-team-representative-limit" -> p.maximumTeamLimit.toString,
      "--component-iteration-cap" -> p.componentCap.toString,
      "--kcore-iteration-cap" -> p.kcoreCap.toString,
      "--community-self-weight" -> p.selfWeight.toString,
      "--community-iteration-cap" -> p.communityCap.toString,
      "--community-cycle-lookback" -> p.lookback.toString,
      "--path-max-depth" -> p.maxDepth.toString,
      "--path-sample-size" -> p.sampleSize.toString,
      "--path-sample-seed" -> p.seed.toString,
      "--effective-diameter-percentile" -> p.percentile.toString,
      "--exact-path-max-scope-size" -> p.exactMax.toString,
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true",
      "--checkpoint-dir" -> checkpoint.toString,
      "--run-id" -> runId,
      "--created-at" -> "2026-11-11T00:00:00Z"
    ).flatMap((k, v) => Vector(k, v)) ++
      (if p.pathPairs.nonEmpty then Vector("--path-pairs", pairsFile.toString) else Vector.empty) ++
      p.optionalArgs

  def writeText(file: Path, text: String): Unit =
    Files.createDirectories(file.getParent)
    Files.write(file, text.getBytes(UTF_8))
