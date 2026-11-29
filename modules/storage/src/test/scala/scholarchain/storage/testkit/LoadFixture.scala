package scholarchain.storage.testkit

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.GZIPOutputStream

import scala.collection.mutable

import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.core.time.{WindowInclusionRule, WindowKey, WindowSpec}
import scholarchain.storage.load.{ExchangeSource, ExchangeTables, LoadFailure, TableRef, TableRows}
import scholarchain.storage.testkit.TestKit.right

/** The rows of one synthetic export, table by table (SYNTHETIC_FIXTURE: every identifier is
  * invented). The default value is a small, internally consistent graph with two windows.
  */
final case class FixtureData(
    windows: Vector[WindowDefinition],
    researchers: Vector[ResearcherNode],
    works: Vector[WorkNode],
    mentions: Vector[AuthorMentionNode],
    venues: Vector[Venue],
    institutions: Vector[Institution],
    topics: Vector[Topic],
    authored: Vector[AuthoredEdge],
    coauthored: Vector[CoauthoredWithEdge],
    support: Vector[CoauthorEdgeSupport],
    affiliated: Vector[GraphEdgeV2],
    affiliatedEvidence: Vector[GraphEdgeEvidence],
    hasTopic: Vector[GraphEdgeV2],
    hasTopicEvidence: Vector[GraphEdgeEvidence],
    metrics: Vector[CollaborationMetrics],
    components: Vector[ComponentMembership],
    communityMembers: Vector[CommunityMembership],
    bridges: Vector[BridgeMeasure],
    kCores: Vector[KCore],
    communities: Vector[Community],
    paths: Vector[PathEvidence],
    summaries: Vector[SemanticSummary],
    affiliations: Vector[AuthorshipAffiliation],
    resolutions: Vector[MentionResolution] = Vector.empty,
    decisionLinks: Vector[MentionDecisionLink] = Vector.empty
):
  import LoadFixture.{FixtureTable, lines}
  private val T = ExchangeTables

  private def table[A](ref: TableRef[A], rows: Vector[A], windowed: Boolean = false): FixtureTable =
    FixtureTable(ref.name, ref.rowSchemaVersion, windowed, lines(rows)(using ref.codec))

  /** Every table the loader requires, the windowed ones marked as in the real export. */
  def tables: Vector[FixtureTable] = Vector(
    table(T.Windows, windows),
    table(T.Researchers, researchers),
    table(T.Works, works),
    table(T.AuthorMentions, mentions),
    table(T.Venues, venues),
    table(T.Institutions, institutions),
    table(T.Topics, topics),
    table(T.Authored, authored),
    table(T.Coauthored, coauthored, windowed = true),
    table(T.CoauthorSupport, support, windowed = true),
    table(T.AffiliatedWith, affiliated),
    table(T.AffiliatedWithEvidence, affiliatedEvidence),
    table(T.HasTopic, hasTopic),
    table(T.HasTopicEvidence, hasTopicEvidence),
    table(T.Metrics, metrics, windowed = true),
    table(T.Components, components, windowed = true),
    table(T.CommunityMembers, communityMembers, windowed = true),
    table(T.Bridges, bridges, windowed = true),
    table(T.KCores, kCores, windowed = true),
    table(T.Communities, communities, windowed = true),
    table(T.Paths, paths, windowed = true),
    table(T.Summaries, summaries),
    table(T.Affiliations, affiliations),
    table(T.MentionResolutions, resolutions),
    table(T.MentionDecisionLinks, decisionLinks)
  )

  /** The shape of the J5 export: no topic data and no unresolved mention. */
  def j5Like: FixtureData = copy(
    topics = Vector.empty,
    hasTopic = Vector.empty,
    hasTopicEvidence = Vector.empty,
    mentions = Vector.empty,
    authored = authored.filter(_.resolution == MentionResolutionStatus.RESOLVED),
    resolutions = resolutions.filter(_.status == MentionResolutionStatus.RESOLVED)
  )

/** An in-memory [[TableRows]] over fixture tables (tests of the pure graph rules). */
final class MemoryRows(data: FixtureData) extends TableRows:
  private val byName = data.tables.map(t => t.name -> t.lines).toMap
  def rows[T](table: TableRef[T])(
      f: (String, T) => Either[LoadFailure, Unit]
  ): Either[LoadFailure, Long] =
    byName(table.name).foldLeft[Either[LoadFailure, Long]](Right(0L)) { (acc, line) =>
      acc.flatMap { n =>
        val row = right(Wire.decode[T](line)(using table.codec))
        f(line, row).map(_ => n + 1)
      }
    }

/** A [[TableRows]] double that BYPASSES THE CODEC for chosen tables: their `(line, row)` pairs are
  * handed out as given, so a test can feed the graph rules a row no exchange could contain (the
  * core codec refuses it) and show that the named check itself catches it.
  */
final class RawRows(base: FixtureData, raw: Map[String, Vector[(String, Any)]]) extends TableRows:
  private val inner = MemoryRows(base)
  def rows[T](table: TableRef[T])(
      f: (String, T) => Either[LoadFailure, Unit]
  ): Either[LoadFailure, Long] =
    raw.get(table.name) match
      case None        => inner.rows(table)(f)
      case Some(pairs) =>
        pairs.foldLeft[Either[LoadFailure, Long]](Right(0L)) { case (acc, (line, row)) =>
          acc.flatMap(n => f(line, row.asInstanceOf[T]).map(_ => n + 1))
        }

/** An exchange artifact held in memory; tests tamper with `files` and `manifest`. */
final class MemoryExchangeSource(
    var manifest: Array[Byte],
    val files: mutable.Map[String, Array[Byte]]
) extends ExchangeSource:
  var opened: Vector[String] = Vector.empty
  def uri: String = "memory://fixture-exchange/"
  def manifestBytes(maxBytes: Int): Either[String, Array[Byte]] =
    if manifest.length > maxBytes then Left("too large") else Right(manifest.clone())
  def open(relativePath: String): Either[String, InputStream] =
    opened = opened :+ relativePath
    files.get(relativePath).map(b => ByteArrayInputStream(b)).toRight("no such file")
  def list(maxEntries: Int): Either[String, Vector[String]] =
    if files.size > maxEntries then Left("too many entries") else Right(files.keys.toVector.sorted)

/** A built fixture exchange: the manifest, its hash, the source export manifest bytes and a fresh
  * in-memory source per call.
  */
final case class BuiltExchange(
    manifest: LoadExchangeManifest,
    manifestBytes: Array[Byte],
    sourceManifestBytes: Array[Byte],
    files: Map[String, Array[Byte]]
):
  def manifestSha256: String = Hashing.sha256Hex(manifestBytes)
  def source(): MemoryExchangeSource =
    MemoryExchangeSource(manifestBytes.clone(), mutable.Map.from(files.view.mapValues(_.clone())))

object LoadFixture:
  import Samples.*

  final case class FixtureTable(
      name: String,
      rowSchemaVersion: String,
      windowed: Boolean,
      lines: Vector[String]
  )

  def lines[A](rows: Vector[A])(using RecordCodec[A]): Vector[String] =
    rows.map(r => right(Wire.encode(r)))

  def gzip(bytes: Array[Byte]): Array[Byte] =
    val out = ByteArrayOutputStream()
    val gz = GZIPOutputStream(out)
    gz.write(bytes)
    gz.close()
    out.toByteArray

  // ---------------------------------------------------------------- rows

  private def r(i: Int): ResearcherId = researcherIds(i)

  def windowDefinition(key: WindowKey, inWindow: Long): WindowDefinition =
    WindowDefinition(
      right(
        WindowSpec.of(
          WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1,
          key.window,
          s"${key.window.startYear}-${key.window.endYear}"
        )
      ),
      canonicalWorks = works.size.toLong,
      worksInWindow = inWindow,
      excludedUnknownYear = 0,
      worksOutsideWindow = works.size.toLong - inWindow,
      duplicateWorkLinesRemoved = 0,
      dataScope = DataScope.SYNTHETIC_FIXTURE,
      provenance = spark
    )

  /** An edge whose `count` works are the first `count` sample works, all of `year`. */
  def edge(i: Int, j: Int, key: WindowKey, count: Int, year: Int): CoauthoredWithEdge =
    coauthored(r(i), r(j), key, count)
      .copy(firstCollaborationYear = year, lastCollaborationYear = year)

  def supportRows(e: CoauthoredWithEdge): Vector[CoauthorEdgeSupport] =
    workIds.take(e.jointPublicationCount.toInt).map { w =>
      CoauthorEdgeSupport(e.edgeId, e.windowKey, w, e.firstCollaborationYear, spark)
    }

  val edges: Vector[CoauthoredWithEdge] = Vector(
    edge(0, 1, early, 2, 2018),
    edge(1, 2, early, 1, 2018),
    edge(0, 1, late, 1, 2021)
  )

  val topicEdge: GraphEdgeV2 =
    relation(ref(workIds(0).value), EdgeClass.HAS_TOPIC, topicId, evidenceIds.take(1))

  private val lpa = LabelPropagationParameters(1.0, 20, 4)

  val communityRow: Community = Community(
    communityId = communityId(early, r(0)),
    windowKey = early,
    algorithmVersion = LabelPropagation.AlgorithmVersion,
    parametersDigest = lpa.digest,
    minimumMember = r(0),
    size = 3,
    internalEdgeCount = 2,
    internalWeight = 3,
    status = CommunityStatus.CONVERGED,
    iterations = 3,
    iterationCap = 20,
    cycleLookback = 4,
    assignmentSource = CommunityAssignmentSource.LABEL_PROPAGATION,
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = spark
  )

  private val PathAlgorithm = "bounded-bfs-fixture-v1"

  /** A FOUND path between researchers 0 and 1 of the early window (one edge). */
  val pathRow: PathEvidence =
    val e = edges.head
    PathEvidence(
      pathId = PathId.of(early, e.researcherA, e.researcherB, 6, PathAlgorithm),
      windowKey = early,
      sourceResearcherId = e.researcherA,
      targetResearcherId = e.researcherB,
      maxDepth = 6,
      status = PathStatus.FOUND,
      distance = Some(1),
      researcherPath = Vector(e.researcherA, e.researcherB),
      edgePath = Vector(e.edgeId),
      componentStatus = ConvergenceStatus.CONVERGED,
      algorithmVersion = PathAlgorithm,
      graphCompleteness = GraphCompleteness.COMPLETE,
      policyVersion = Policy,
      provenance = spark
    )

  def summary(
      subject: StableRef,
      documentType: SummaryDocumentType,
      key: Option[WindowKey],
      text: String
  ): SemanticSummary =
    SemanticSummary(
      chunkId = ChunkId.of(subject, "fixture-v1", documentType.token, None, text),
      subjectId = subject,
      documentType = documentType,
      windowKey = key,
      sourceVersion = "fixture-v1",
      text = text,
      textHash = Hashing.textHash(text),
      factIds = Vector(subject),
      generatorVersion = "fixture-generator-v1",
      templateVersion = "fixture-template-v1",
      dataScope = DataScope.SYNTHETIC_FIXTURE,
      provenance = spark
    )

  val profile0: SemanticSummary = summary(
    ref(r(0).value),
    SummaryDocumentType.RESEARCHER_PROFILE,
    Some(early),
    "Synthetic profile of researcher zero, with a comma, a \"quote\" and café."
  )
  val profile1: SemanticSummary = summary(
    ref(r(1).value),
    SummaryDocumentType.RESEARCHER_PROFILE,
    Some(early),
    "Synthetic profile of researcher one."
  )
  val workSummary: SemanticSummary = summary(
    ref(workIds(0).value),
    SummaryDocumentType.WORK_SUMMARY,
    None,
    "Synthetic generated summary of work zero (not an abstract)."
  )
  val communitySummary: SemanticSummary = summary(
    ref(communityRow.communityId.value),
    SummaryDocumentType.COMMUNITY_PROFILE,
    Some(early),
    "Synthetic profile of one community."
  )
  val pathSummary: SemanticSummary = summary(
    ref(pathRow.pathId.value),
    SummaryDocumentType.PATH_EXPLANATION,
    Some(early),
    "Synthetic explanation of one path."
  )
  val componentSummary: SemanticSummary = summary(
    ref(component(r(0), early).componentId.value),
    SummaryDocumentType.COMPONENT_PROFILE,
    Some(early),
    "Synthetic profile of one component (no index is defined for it)."
  )

  /** An identifier-matched authorship affiliation of researcher 0 on work 0. */
  val affiliationRow: AuthorshipAffiliation =
    val sourceWork = right(SourceRecordId.of(SourceType.OPENALEX, "W100"))
    val authorRef = right(SourceRefs.author(sourceWork, 1))
    val policy = "enrichment-v1"
    AuthorshipAffiliation(
      affiliationId =
        AuthorshipAffiliationId.of(workIds(0), authorRef, institutionId.value, policy),
      workId = workIds(0),
      workLinkId = WorkLinkId.of(workIds(0), sourceWork, policy),
      sourceWorkId = sourceWork,
      sourceAuthorRef = authorRef,
      position = 1,
      researcherId = Some(r(0)),
      researcherIdentityStatus = Some(MatchOutcome.ACCEPTED),
      membershipId = Some(SourceRefMembershipId.of(r(0), authorRef, policy)),
      targetStatus = AffiliationTargetStatus.MATCHED_BY_IDENTIFIER,
      institutionId = Some(institutionId),
      institutionScheme = Some(IdentifierScheme.ROR),
      evidenceBasis = AffiliationEvidenceBasis.OPENALEX_AUTHORSHIP,
      policyVersion = policy,
      provenance = spark
    )

  /** One RESOLVED `mention_resolution` row per RESOLVED AUTHORED edge (each edge has ONE mention;
    * the mention position is the researcher's index + 1, so mentions of one work are distinct), and
    * the UNRESOLVED row of the unresolved mention.
    */
  val resolutions: Vector[MentionResolution] =
    authored.collect {
      case e if e.resolution == MentionResolutionStatus.RESOLVED =>
        val researcher = right(ResearcherId.parse(e.fromId.value))
        MentionResolution(
          mentionId = mentionId(e.workId, researcherIds.indexOf(researcher) + 1),
          workId = e.workId,
          status = MentionResolutionStatus.RESOLVED,
          researcherId = Some(researcher),
          identityStatus = e.identityStatus,
          identityConfidence = e.identityConfidence,
          matchDecisionCount = e.matchDecisionCount,
          policyVersion = Policy,
          provenance = spark
        )
    } :+ MentionResolution(
      mentionId = unresolvedMention.mentionId,
      workId = unresolvedMention.workId,
      status = MentionResolutionStatus.UNRESOLVED,
      unresolvedReason = Some(UnresolvedReason.NOT_IN_ANY_CANONICAL_RESEARCHER),
      matchDecisionCount = 0,
      policyVersion = Policy,
      provenance = spark
    )

  /** The link rows of one resolved mention: `joined` JOINED rows and one CONFLICTING row. */
  def decisionLinksOf(r: MentionResolution, joined: Int): Vector[MentionDecisionLink] =
    val researcher = r.researcherId.get
    def link(n: Int, outcome: MatchOutcome, role: DecisionLinkRole): MentionDecisionLink =
      val tag = Hashing.sha256Hex(r.mentionId.value.getBytes(UTF_8)).take(10)
      val counterpart = ref(s"source-author:openalex:W$tag#$n")
      MentionDecisionLink(
        mentionId = r.mentionId,
        researcherId = researcher,
        matchDecisionId =
          MatchDecisionId.of(ref(r.mentionId.value), counterpart, Policy, upstreamRun),
        decision = outcome,
        linkRole = role,
        counterpartId = counterpart,
        provenance = spark
      )
    (1 to joined).toVector.map(link(_, MatchOutcome.ACCEPTED, DecisionLinkRole.JOINED)) :+
      link(joined + 1, MatchOutcome.CONFLICT, DecisionLinkRole.CONFLICTING)

  val decisionLinks: Vector[MentionDecisionLink] =
    resolutions
      .filter(_.status == MentionResolutionStatus.RESOLVED)
      .flatMap(r => decisionLinksOf(r, r.matchDecisionCount.toInt))

  /** Researchers 0 and 2 are CONVERGED in the early window; researcher 1 is CAP_REACHED. */
  private val metricRows3: Vector[ResearcherMetricRow] =
    metricRows(r(0), early) ++ metricRows(r(1), early, CommunityStatus.CAP_REACHED) ++
      metricRows(r(2), early) ++ metricRows(r(0), late)

  val data: FixtureData = FixtureData(
    windows = Vector(windowDefinition(early, works.size.toLong), windowDefinition(late, 0)),
    researchers = researchers,
    works = works,
    mentions = Vector(unresolvedMention),
    venues = venues,
    institutions = Vector(institution),
    topics = Vector(topic),
    authored = authored,
    coauthored = edges,
    support = edges.flatMap(supportRows),
    affiliated = Vector(affiliation),
    affiliatedEvidence = evidenceOf(affiliation, evidenceIds),
    hasTopic = Vector(topicEdge),
    hasTopicEvidence = evidenceOf(topicEdge, evidenceIds.take(1)),
    metrics = metricRows3.collect { case ResearcherMetricRow.Metrics(x) => x },
    components = metricRows3.collect { case ResearcherMetricRow.Component(x) => x },
    communityMembers = metricRows3.collect { case ResearcherMetricRow.CommunityMember(x) => x },
    bridges = metricRows3.collect { case ResearcherMetricRow.Bridge(x) => x },
    kCores = metricRows3.collect { case ResearcherMetricRow.Core(x) => x },
    communities = Vector(communityRow),
    paths = Vector(pathRow),
    summaries = Vector(
      profile0,
      profile1,
      workSummary,
      communitySummary,
      pathSummary,
      componentSummary
    ),
    affiliations = Vector(affiliationRow),
    resolutions = resolutions,
    decisionLinks = decisionLinks
  )

  // ---------------------------------------------------------------- exchange artifact

  private def digestOf(ls: Vector[String]): String =
    right(LogicalContentDigestV2.of(ls.map(l => right(LogicalContentDigest.runIndependentLine(l)))))

  private val emptyFileSet: String = right(FileSetSha256.of(Vector.empty))

  /** Builds the artifact of `tables` and a MATCHING synthetic export-manifest-v2 (storage cannot
    * run the Spark converter). `gzipTables` are written as `.jsonl.gz`; `linesPerFile` splits a
    * table into several files.
    */
  def build(
      tables: Vector[FixtureTable],
      scratchCandidate: Boolean = true,
      dataScope: DataScope = DataScope.SYNTHETIC_FIXTURE,
      gzipTables: Set[String] = Set.empty,
      linesPerFile: Int = 1000
  ): BuiltExchange =
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    val exchangeTables = Vector.newBuilder[LoadExchangeTable]
    val sourceTables = Vector.newBuilder[ExportTableV2]
    tables.foreach { t =>
      val schema = LoadExchangeRows.schemaOf(t.rowSchemaVersion).get
      val columns = ExportColumn.fromSchema(schema) ++
        (if t.windowed then Vector(ExportColumn("windowPartition", "STRING", nullable = false))
         else Vector.empty)
      val pathOnly = if t.windowed then Vector("windowPartition") else Vector.empty
      val compression =
        if gzipTables(t.name) then LoadCompression.GZIP else LoadCompression.NONE
      val refs = t.lines.grouped(linesPerFile).zipWithIndex.toVector.map { (chunk, i) =>
        val raw = chunk.map(_ + "\n").mkString.getBytes(UTF_8)
        val stored = if compression == LoadCompression.GZIP then gzip(raw) else raw
        val path = f"${t.name}/part-$i%05d${LoadFileRef.suffixOf(compression)}"
        files(path) = stored
        LoadFileRef(
          path,
          stored.length.toLong,
          Hashing.sha256Hex(stored),
          chunk.size.toLong,
          compression
        )
      }
      val digest = digestOf(t.lines)
      exchangeTables += LoadExchangeTable(
        t.name,
        t.rowSchemaVersion,
        columns,
        pathOnly,
        t.lines.size.toLong,
        LogicalContentDigestV2.Version,
        digest,
        refs
      )
      val rows = t.lines.size.toLong
      sourceTables += ExportTableV2(
        tableName = t.name,
        schemaVersion = t.rowSchemaVersion,
        outputKind = OutputKind.ANALYTICAL_PARQUET,
        format = "parquet",
        columns = columns,
        partitionKeys = pathOnly,
        partitionKeysPathOnly = t.windowed,
        keyColumns = Vector.empty,
        partitions =
          if rows == 0 then Vector.empty
          else
            Vector(
              ExportPartitionV2(
                pathOnly.map(ExportPartitionValue(_, "fixture")),
                rows,
                1,
                emptyFileSet
              )
            )
        ,
        rowCount = rows,
        fileCount = if rows == 0 then 0 else 1,
        fileSetDigest = emptyFileSet,
        logicalContentDigestVersion = LogicalContentDigestV2.Version,
        logicalContentDigest = digest,
        emptyReason = Option.when(rows == 0)("fixture: no rows"),
        intendedConsumers = Vector.empty
      )
    }
    val sources = sourceTables.result()
    val entries = sources.map(_.fileCount).sum
    val exportManifest = ExportManifestV2(
      runId = exportRun,
      scratchCandidate = scratchCandidate,
      dataScope = dataScope,
      layout = "fixture-layout",
      windows = Vector.empty,
      tables = sources,
      checksumFiles =
        if entries == 0 then Vector.empty
        else
          Vector(
            ChecksumFileRef(
              "_checksums/part-00000.txt",
              64,
              "c" * 64,
              ChecksumComputation.DRIVER_BOUNDED,
              entries
            )
          )
      ,
      checksumEntryCount = entries,
      conventions = Vector("synthetic fixture"),
      provenance = spark
    )
    val sourceBytes = (right(Wire.encode(exportManifest)) + "\n").getBytes(UTF_8)
    val manifest = LoadExchangeManifest(
      runId = converterRun,
      sourceExportRunId = exportRun,
      sourceExportManifestSha256 = Hashing.sha256Hex(sourceBytes),
      sourceExportManifestSchemaVersion = "export-manifest-v2",
      scratchCandidate = scratchCandidate,
      dataScope = dataScope,
      rowEncoding = LoadExchangeRows.RowEncoding,
      tables = exchangeTables.result(),
      provenance = scholarchain.core.provenance.Provenance(
        SourceType.SCHOLARCHAIN,
        inputRunIds = Vector(exportRun),
        step = "spark.load-exchange",
        stepVersion = "fixture-converter-v1",
        runId = converterRun
      )
    )
    BuiltExchange(
      manifest,
      (right(Wire.encode(manifest)) + "\n").getBytes(UTF_8),
      sourceBytes,
      files.toMap
    )

  lazy val exchange: BuiltExchange =
    build(data.tables, gzipTables = Set("institution"), linesPerFile = 4)
