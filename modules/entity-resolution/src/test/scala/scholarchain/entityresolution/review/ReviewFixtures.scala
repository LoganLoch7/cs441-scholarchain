package scholarchain.entityresolution.review

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.blocking.*
import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.*
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.core.validation.{IdentifierRules, Normalize, SourceText, SourceYear}

/** Synthetic fixtures (tests only). Every record, name and identifier is invented, except the ORCID
  * iDs 0000-0002-1825-0097 and 0000-0001-5109-3700 (ORCID documentation examples). Derived records
  * are computed with the core blocking functions, so they are internally consistent; tests then
  * break one property at a time.
  */
object ReviewFixtures:
  def right[A](e: Either[?, A]): A = e match
    case Right(a) => a
    case Left(e)  => throw IllegalStateException(e.toString)

  val sourceRunId: RunId = right(RunId.parse("run-11111111-1111-4111-8111-111111111111"))
  val blockingRunId: RunId = right(RunId.parse("run-22222222-2222-4222-8222-222222222222"))
  val snapshot = "fixture-snapshot-1"
  val orcidAda = "0000-0002-1825-0097"
  val orcidOther = "0000-0001-5109-3700"

  def sourceProv(t: SourceType, id: SourceRecordId): Provenance =
    Provenance(
      t,
      sourceRecordId = Some(id),
      snapshot = Some(snapshot),
      inputRunIds = Vector.empty,
      step = "hadoop.fixture-extract",
      stepVersion = "0.1.0",
      runId = sourceRunId
    )

  val derivedProv: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(sourceRunId),
    step = "hadoop.candidate-blocking",
    stepVersion = "0.1.0",
    runId = blockingRunId
  )

  def ext(
      scheme: IdentifierScheme,
      raw: String,
      p: Provenance,
      kind: Option[OpenAlexKind] = None
  ): ExternalIdentifier =
    ExternalIdentifier(
      scheme,
      raw,
      IdentifierRules.normalize(scheme, raw, "x", kind).flatMap(_._1.value),
      p
    )

  def doi(raw: String): SourceText = Normalize.doi(raw)._1

  def dblpWork(
      key: String,
      title: String,
      doiRaw: String,
      authors: Vector[(String, Vector[(IdentifierScheme, String)])]
  ): WorkRecord =
    val id = right(WorkId.dblp(key))
    val sid = right(SourceRecordId.of(SourceType.DBLP, key))
    val p = sourceProv(SourceType.DBLP, sid)
    WorkRecord(
      workId = id,
      source = SourceType.DBLP,
      sourceRecordId = sid,
      title = title,
      normalizedTitle = Normalize.title(title),
      year = Some(SourceYear("2023", Some(2023))),
      doi = Some(doi(doiRaw)),
      authors = authors.zipWithIndex.map { case ((name, ids), i) =>
        AuthorMention(
          right(AuthorMentionId.of(id, i + 1)),
          id,
          i + 1,
          name,
          Normalize.name(name),
          ids.map((s, raw) => ext(s, raw, p)),
          p
        )
      },
      externalIds = Vector.empty,
      findings = Vector.empty,
      provenance = p
    )

  /** The DBLP sidecar of a fixture work: `inproceedings` in FIXCONF, except a `journals/corr/` key,
    * which DBLP classifies as an `article` in the journal CoRR (a preprint record, p0r6).
    */
  def meta(w: WorkRecord): DblpWorkMetadata =
    val corr = w.workId.value.startsWith("dblp:journals/corr/")
    DblpWorkMetadata(
      w.workId,
      w.sourceRecordId,
      if corr then DblpRecordType.ARTICLE else DblpRecordType.INPROCEEDINGS,
      booktitle = Option.when(!corr)("FIXCONF"),
      journal = Option.when(corr)("CoRR"),
      ee = w.doi.flatMap(_.value).map(d => s"https://doi.org/$d").toVector,
      urls = Vector.empty,
      provenance = sourceProv(SourceType.DBLP, w.sourceRecordId)
    )

  def openAlexWork(
      wid: String,
      title: String,
      doiRaw: String,
      authors: Vector[(String, Vector[(IdentifierScheme, String)])]
  ): SourceWork =
    val sid = right(SourceRecordId.of(SourceType.OPENALEX, wid))
    val p = sourceProv(SourceType.OPENALEX, sid)
    SourceWork(
      sourceRecordId = sid,
      source = SourceType.OPENALEX,
      title = title,
      normalizedTitle = Normalize.title(title),
      year = Some(SourceYear("2023", Some(2023))),
      doi = Some(doi(doiRaw)),
      externalIds = Vector(
        ext(IdentifierScheme.OPENALEX, s"https://openalex.org/$wid", p, Some(OpenAlexKind.WORK))
      ),
      venueText = Some("Fixture Conference"),
      authors = authors.zipWithIndex.map { case ((name, ids), i) =>
        SourceAuthor(
          i + 1,
          name,
          Normalize.name(name),
          ids.map((s, raw) => ext(s, raw, p, Some(OpenAlexKind.AUTHOR))),
          Vector.empty,
          Vector("Example University, Example City")
        )
      },
      findings = Vector.empty,
      provenance = p
    )

  def crossrefWork(doiRaw: String, title: String, authors: Vector[(String, String)]): SourceWork =
    val sid = right(SourceRecordId.of(SourceType.CROSSREF, doiRaw))
    val p = sourceProv(SourceType.CROSSREF, sid)
    SourceWork(
      sourceRecordId = sid,
      source = SourceType.CROSSREF,
      title = title,
      normalizedTitle = Normalize.title(title),
      year = Some(SourceYear("2023", Some(2023))),
      doi = Some(doi(doiRaw)),
      externalIds = Vector.empty,
      venueText = Some("Proceedings of the Fixture Conference"),
      authors = authors.zipWithIndex.map { case ((g, f), i) =>
        SourceAuthor(
          i + 1,
          s"$g $f",
          Normalize.name(s"$g $f"),
          Vector.empty,
          Vector.empty,
          Vector.empty,
          givenName = Some(g),
          familyName = Some(f)
        )
      },
      findings = Vector.empty,
      provenance = p
    )

  def person(orcid: String, g: String, f: String, dois: Vector[String]): SourcePerson =
    val sid = right(SourceRecordId.of(SourceType.ORCID, orcid))
    SourcePerson(
      sourceRecordId = sid,
      orcid = Normalize.orcid(orcid)._1,
      givenNames = Some(g),
      familyName = Some(f),
      workDois = dois.map(doi),
      employments = Vector.empty,
      findings = Vector.empty,
      provenance = sourceProv(SourceType.ORCID, sid)
    )

  private val pid = IdentifierScheme.DBLP_PID
  private val orc = IdentifierScheme.ORCID
  private val oax = IdentifierScheme.OPENALEX

  val works: Vector[WorkRecord] = Vector(
    dblpWork(
      "conf/fix/Example23a",
      "Graph Neural Processes for Spatio Temporal Extrapolation.",
      "https://doi.org/10.1000/a1",
      Vector(
        "Ada Example" -> Vector(pid -> "https://dblp.org/pid/1/1", orc -> orcidAda),
        "Bob Sample" -> Vector(pid -> "https://dblp.org/pid/2/2")
      )
    ),
    dblpWork(
      "conf/fix/Example23b",
      "Learning Sparse Hash Codes Quickly.",
      "https://doi.org/10.1000/b2",
      Vector(
        "Ada Example" -> Vector(pid -> "https://dblp.org/pid/4/4"),
        "Cy Third" -> Vector(pid -> "https://dblp.org/pid/3/3")
      )
    ),
    dblpWork(
      "conf/fix/Fourth23",
      "Counting Triangles in Streaming Graphs.",
      "https://doi.org/10.1000/c3",
      Vector(
        "Dan Fourth" -> Vector(pid -> "https://dblp.org/pid/5/5"),
        "Eve Fifth" -> Vector(pid -> "https://dblp.org/pid/6/6", orc -> orcidOther)
      )
    )
  )

  val sourceWorks: Vector[SourceWork] = Vector(
    openAlexWork(
      "W1000000001",
      "Graph Neural Processes for Spatio-Temporal Extrapolation",
      "10.1000/a1",
      Vector(
        "Ada Example" -> Vector(oax -> "https://openalex.org/A1000000002", orc -> orcidAda),
        "Bob Sample" -> Vector.empty
      )
    ),
    crossrefWork(
      "10.1000/b2",
      "Learning Sparse Hash Codes Quickly",
      Vector("Ada" -> "Example", "Cy" -> "Third")
    ),
    openAlexWork(
      "W1000000003",
      "Counting Triangles in Streaming Graphs",
      "10.1000/c3",
      Vector(
        "Dan Fourth" -> Vector.empty,
        "Eve Fifth" -> Vector(orc -> s"https://orcid.org/$orcidOther")
      )
    )
  )

  val persons: Vector[SourcePerson] =
    Vector(person(orcidAda, "Ada", "Example", Vector("10.1000/a1")))

  val metadata: Vector[DblpWorkMetadata] = works.map(meta)

  /** Signatures exactly as the core builders produce them. */
  val signatures: Vector[CandidateSignature] =
    val r = works.flatMap(w =>
      w.authors.flatMap(m => ResearcherSignature.forDblpMention(w, m.position))
    ) ++
      sourceWorks.flatMap(w =>
        w.authors.flatMap(a => ResearcherSignature.forSourceAuthor(w, a.position))
      ) ++
      persons.flatMap(ResearcherSignature.forPerson)
    val ws =
      works.flatMap(w => WorkSignature.forDblpWork(w, metadata.find(_.workId == w.workId))) ++
        sourceWorks.flatMap(WorkSignature.forSourceWork)
    r.map(s =>
      CandidateSignature(
        s.ref,
        CandidateEntityKind.RESEARCHER,
        researcher = Some(s),
        signatureDigest = CandidateSignature.digestOf(s),
        blockingVersion = Blocking.Version,
        runId = blockingRunId,
        provenance = derivedProv
      )
    ) ++ ws.map(s =>
      CandidateSignature(
        s.ref,
        CandidateEntityKind.WORK,
        work = Some(s),
        signatureDigest = CandidateSignature.digestOf(s),
        blockingVersion = Blocking.Version,
        runId = blockingRunId,
        provenance = derivedProv
      )
    )

  private def keysOf(s: CandidateSignature): Vector[BlockKey] =
    s.researcher
      .map(r => Blocking.researcherKeys(r).keys)
      .orElse(s.work.map(w => Blocking.workKeys(w).keys))
      .getOrElse(Vector.empty)

  /** Identifier-group blocks and their members (complete, canonical order). */
  val idGroups: Vector[(CandidateBlock, Vector[CandidateBlockMember])] =
    signatures
      .flatMap(s => keysOf(s).filter(_.level == 0).map(k => k -> s.ref))
      .groupMap(_._1)(_._2)
      .toVector
      .sortBy(_._1.render)
      .map { (k, refs) =>
        val sorted = refs.distinct.sortBy(_.value)(using CodePointOrder.ordering)
        val id = BlockId.of(Blocking.Version, k.render)
        val block = CandidateBlock(
          blockId = id,
          blockingVersion = Blocking.Version,
          entityKind = Blocking.entityKindOf(k.kind).get,
          kind = k.kind,
          level = 0,
          renderedKey = k.render,
          status = BlockStatus.IDENTIFIER_GROUP,
          memberCount = sorted.size.toLong,
          membersDigest = CandidateBlockMembers.digest(Blocking.Version, id, sorted),
          eligiblePairCount = 0,
          emittedPairCount = 0,
          coveredPairCount = 0,
          maxBlockSize = 200,
          runId = blockingRunId,
          provenance = derivedProv
        )
        val members = sorted.zipWithIndex.map((r, i) =>
          CandidateBlockMember(id, i + 1L, r, Blocking.Version, blockingRunId, derivedProv)
        )
        (block, members)
      }

  val exactGroups: Vector[ExactIdentifierGroup] =
    idGroups.flatMap { (b, ms) =>
      val scheme = b.kind match
        case "id-orcid"         => Some(IdentifierScheme.ORCID)
        case "id-doi"           => Some(IdentifierScheme.DOI)
        case "id-arxiv"         => Some(IdentifierScheme.ARXIV)
        case "id-openalex-work" => Some(IdentifierScheme.OPENALEX)
        case _                  => None
      scheme.map(s =>
        right(
          ExactIdentifierGroup.of(
            s,
            b.renderedKey.substring(b.kind.length + 1),
            ms.map(_.ref),
            1000,
            derivedProv
          )
        )
      )
    }

  def sig(ref: String): CandidateSignature = signatures.find(_.ref.value == ref).get

  /** The one MatchCandidate: DBLP Ada (pid 4/4, no ORCID) x Crossref Ada of the same work. */
  val candidate: MatchCandidate =
    val (a, b) = CandidatePair
      .canonical(
        sig("mention:dblp:conf/fix/Example23b#1").ref,
        sig("source-author:crossref:10.1000/b2#1").ref
      )
      .get
    val sa = sig(a.value)
    val sb = sig(b.value)
    val pairId = CandidatePairId.of(CandidateEntityKind.RESEARCHER, a, b)
    val keys = Vector("rdp:1|10.1000/b2", "rn:example|a").sorted(using CodePointOrder.ordering)
    MatchCandidate(
      pairId = pairId,
      entityKind = CandidateEntityKind.RESEARCHER,
      refA = a,
      refB = b,
      refKindA = sa.researcher.get.refKind,
      refKindB = sb.researcher.get.refKind,
      sourceRecordIdA = sa.researcher.get.sourceRecordId,
      sourceRecordIdB = sb.researcher.get.sourceRecordId,
      blockKeys = keys,
      blockIds = keys.map(BlockId.of(Blocking.Version, _)),
      features = CandidateFeatures.researcher(sa.researcher.get, sb.researcher.get, 50),
      blockingVersion = Blocking.Version,
      featureVersion = CandidateFeatures.Version,
      normalizeVersion = "normalize-v1",
      signatureDigestA = sa.signatureDigest,
      signatureDigestB = sb.signatureDigest,
      inputDigest = MatchCandidate.inputDigest(
        pairId,
        sa.signatureDigest,
        sb.signatureDigest,
        CandidateFeatures.Version
      ),
      datasetSnapshot = snapshot,
      runId = blockingRunId,
      provenance = derivedProv
    )

  // ------------------------------------------------------------------ run directories on disk

  private def lines[T](records: Vector[T])(using RecordCodec[T]): String =
    records.map(r => right(Wire.encode(r)) + "\n").mkString

  private def write(p: Path, s: String): Unit =
    Files.createDirectories(p.getParent)
    Files.write(p, s.getBytes(UTF_8))

  final case class DatasetFile(
      job: String,
      dataset: String,
      schema: String,
      content: String,
      records: Int
  )

  def manifest(runId: RunId, parents: Vector[RunId], params: Map[String, String]): RunManifest =
    RunManifest(
      runId = runId,
      parentRunIds = parents,
      step = "hadoop.fixture",
      stepVersion = "0.1.0",
      codeRevision = "0123456789abcdef0123456789abcdef01234567",
      configVersion = 1,
      configHash = "sha256:" + "0" * 64,
      inputs =
        if parents.isEmpty then
          Vector(DatasetInput(SourceType.DBLP, snapshot, "sha256:" + "1" * 64, "file:///fixture"))
        else Vector.empty,
      parameters = params,
      outputSchemaVersions = Vector("work-v1"),
      createdAt = "2026-11-08T00:00:00Z"
    )

  def writeRun(
      root: Path,
      runId: RunId,
      parents: Vector[RunId],
      params: Map[String, String],
      files: Vector[DatasetFile]
  ): Path =
    val dir = root.resolve(s"run=${runId.value}")
    write(
      dir.resolve("_manifest/run-manifest.json"),
      right(Wire.encode(manifest(runId, parents, params))) + "\n"
    )
    val entries = files.map(f =>
      ujson.Obj(
        "job" -> f.job,
        "dataset" -> f.dataset,
        "schemaVersion" -> f.schema,
        "path" -> s"jobs/${f.job}/${f.dataset}",
        "records" -> f.records
      )
    )
    write(
      dir.resolve("_export/datasets.json"),
      ujson.write(
        ujson.Obj(
          "schemaVersion" -> "hadoop-export-index-v1",
          "runId" -> runId.value,
          "datasets" -> ujson.Arr.from(entries)
        ),
        indent = 2
      )
    )
    files.foreach { f =>
      write(dir.resolve(s"jobs/${f.job}/_SUCCESS"), "")
      val ds = dir.resolve(s"jobs/${f.job}/${f.dataset}")
      Files.createDirectories(ds)
      if f.content.nonEmpty then write(ds.resolve("part-r-00000"), f.content)
    }
    dir

  def df[T](job: String, dataset: String, records: Vector[T])(using
      c: RecordCodec[T]
  ): DatasetFile =
    DatasetFile(job, dataset, c.schemaVersion.value, lines(records), records.size)

  /** Writes the two fixture runs below `root`; `blockingOverride` replaces blocking datasets,
    * `sourceOverride` (ER-8) replaces source datasets.
    */
  def writeRuns(
      root: Path,
      blockingOverride: Map[(String, String), DatasetFile] = Map.empty,
      sourceOverride: Map[(String, String), DatasetFile] = Map.empty
  ): Vector[Path] =
    val s = writeRun(
      root,
      sourceRunId,
      Vector.empty,
      Map.empty,
      Vector(
        df("dblp-sparql-extract", "work", works),
        df("dblp-sparql-extract", "dblp-work-metadata", metadata),
        df("source-normalize", "source-work", sourceWorks),
        df("source-normalize", "source-person", persons)
      ).map(f => sourceOverride.getOrElse((f.job, f.dataset), f))
    )
    val base = Vector(
      df("candidate-signature", "candidate-signature", signatures),
      df("blocking-level-1", "candidate-block", idGroups.map(_._1)),
      df("blocking-level-1", "candidate-block-member", idGroups.flatMap(_._2)),
      df("blocking-level-2", "candidate-block", Vector.empty[CandidateBlock]),
      df("blocking-level-2", "candidate-block-member", Vector.empty[CandidateBlockMember]),
      df("blocking-level-3", "candidate-block", Vector.empty[CandidateBlock]),
      df("blocking-level-3", "candidate-block-member", Vector.empty[CandidateBlockMember]),
      df("exact-identifier", "exact-identifier-group", exactGroups),
      df("candidate-join", "match-candidate", Vector(candidate))
    ).map(f => blockingOverride.getOrElse((f.job, f.dataset), f))
    val b = writeRun(
      root,
      blockingRunId,
      Vector(sourceRunId),
      Map(
        "blocking.coauthorContextMaxTeamSize" -> "50",
        "blocking.maxBlockSize" -> "200",
        "blocking.version" -> Blocking.Version
      ),
      base
    )
    Vector(s, b)
