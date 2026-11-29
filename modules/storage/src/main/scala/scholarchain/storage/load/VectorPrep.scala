package scholarchain.storage.load

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.text.Normalizer

import scala.collection.mutable

import scholarchain.core.enums.*
import scholarchain.core.id.{ChunkId, CodePointOrder, CommunityId, Hashing, ResearcherId, RunId}
import scholarchain.core.id.StableRef
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.model.SemanticSummary
import scholarchain.core.port.{EmbeddingSpec, VectorKey, VectorMetadata, VectorRecord}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}
import scholarchain.storage.vectors.{RejectedVectorRecord, VectorPlanning}

/** What an embedding is computed from. */
final case class EmbeddingInput(chunkId: ChunkId, textHash: String, text: String)

/** A source of vectors for the vector stage. Phase 7 has NO real one (embedding generation is Phase
  * 8); the loader runs without a source by default and then writes no vector at all.
  */
trait VectorSource:
  def spec: EmbeddingSpec

  /** The vector of one text; Left = a bounded reason (the text is recorded as rejected). */
  def embed(input: EmbeddingInput): Either[String, Vector[Float]]

/** CLEARLY LABELLED SYNTHETIC VECTORS, for tests and dry runs only. A vector is a deterministic
  * function of the text HASH (SHA-256 of `SYNTHETIC-TEST-ONLY` + the hash, read as numbers and
  * scaled to unit length); it encodes nothing about the meaning of the text, and a similarity
  * between two of these vectors means nothing. The model ID contains `SYNTHETIC-TEST-ONLY`, and
  * that ID is stored with every vector (`VectorMetadata.embeddingModel`) and in every manifest, so
  * no artifact written with it can be taken for real embeddings.
  */
object SyntheticVectors extends VectorSource:
  val ModelId = "SYNTHETIC-TEST-ONLY-text-hash-v1"
  val Dimension = 8

  val spec: EmbeddingSpec = EmbeddingSpec(
    modelId = ModelId,
    dimension = Dimension,
    dataType = VectorDataType.FLOAT32,
    distance = VectorDistance.COSINE,
    normalized = true,
    specVersion = "synthetic-test-only-1"
  )

  def embed(input: EmbeddingInput): Either[String, Vector[Float]] =
    Right(values(input.textHash, Dimension))

  /** The same labelled synthetic source at another dimension (an index is created with a fixed
    * dimension; a test against it needs vectors of that size). The model ID is unchanged, so the
    * label still says SYNTHETIC-TEST-ONLY.
    */
  def ofDimension(dimension: Int): VectorSource =
    require(dimension >= 1 && dimension <= EmbeddingSpec.MaxDimension, "dimension out of range")
    val sized = spec.copy(dimension = dimension)
    new VectorSource:
      def spec: EmbeddingSpec = sized
      def embed(input: EmbeddingInput): Either[String, Vector[Float]] =
        Right(values(input.textHash, dimension))

  /** `dimension` numbers from SHA-256 blocks of the text hash (block 0 is the plain digest, block
    * `i` adds a counter), scaled to unit length; the first is forced non-zero so that the vector is
    * never zero.
    */
  private def values(textHash: String, dimension: Int): Vector[Float] =
    def block(i: Int): Vector[Double] =
      val seed =
        if i == 0 then s"SYNTHETIC-TEST-ONLY\u0000$textHash"
        else s"SYNTHETIC-TEST-ONLY\u0000$textHash\u0000$i"
      val buffer =
        ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(seed.getBytes(UTF_8)))
      Vector.fill(8)(buffer.getInt.toDouble / Int.MaxValue.toDouble)
    val raw = Iterator.from(0).flatMap(block).take(dimension).toVector
    val nonZero = raw.updated(0, if raw(0) == 0.0 then 1.0 else raw(0))
    val norm = math.sqrt(nonZero.map(v => v * v).sum)
    nonZero.map(v => (v / norm).toFloat)

/** One text that is to be embedded: its vector key, index, metadata and text. The metadata is the
  * core [[VectorMetadata]], so the metadata rules (filterable size, list bounds, no text field) are
  * enforced BEFORE any embedding exists.
  */
final case class VectorInput(
    key: VectorKey,
    index: VectorIndexKind,
    metadata: VectorMetadata,
    text: String,
    facts: VectorSourceFacts
)

/** THE THREE SOURCE FACTS of one vector input. They are three different things and are kept apart;
  * each is copied from provenance the exchange artifact itself establishes, never guessed:
  *
  *   - `datasetIdentity`: WHICH DATA the text was built from: the Spark export run (`run-<uuid>`).
  *     It is the summary row's `provenance.runId`, and a row is accepted only when that equals the
  *     `sourceExportRunId` of the verified load-exchange manifest (which also commits to the export
  *     manifest by SHA-256). This is the ONLY dataset identity the exchange establishes for every
  *     summary row: a summary row has no source-system snapshot of its own (`provenance.snapshot`
  *     is absent), and neither manifest names a data set. The source-system snapshots that DO exist
  *     in the artifact (on `work_node` and `institution` rows) are reported per table in the
  *     vector-input manifest ([[VectorManifestSourceFacts.sourceSnapshots]]); they are not
  *     attributed to individual vectors;
  *   - `sourceVersion`: the summary row's `sourceVersion`: the version of the ANALYSIS the text
  *     reports (for example `collab-metrics-v1`, `label-propagation-v2`). Not a data set;
  *   - `dataScope`: the summary row's `dataScope` (`REAL_SAMPLE`, `SYNTHETIC_FIXTURE`, ...): how
  *     much data the export covers. NOT a data-set identifier.
  *
  * IN THE VECTOR METADATA (core `VectorMetadata`) each has its OWN filterable field:
  * `sourceDataset` = `datasetIdentity`, `sourceVersion`, `dataScope` (filters:
  * `VectorFilters.source`, `.sourceVersion`, `.dataScope`). The core record refuses a
  * `sourceDataset` that is the name of a data scope, so the two can no longer be confused. The same
  * three values are repeated here, on every vector-input line, as the record of where each came
  * from.
  */
final case class VectorSourceFacts(
    datasetIdentity: String,
    sourceVersion: String,
    dataScope: DataScope
)

object VectorSourceFacts:
  given ScholarJson.ReadWriter[VectorSourceFacts] = ScholarJson.macroRW

/** One line of the vector-input file (`vector-input-v1`): everything of a [[VectorInput]] except
  * the text and any vector values. The text is ONLY at `metadata.textS3Uri`. `facts` (additive,
  * always written by the loader) holds the three source facts of the input.
  */
final case class VectorInputRecord(
    key: VectorKey,
    index: VectorIndexKind,
    metadata: VectorMetadata,
    facts: Option[VectorSourceFacts] = None
)

object VectorInputRecord:
  val Schema: SchemaVersion =
    SchemaVersion.parse("vector-input-v1").fold(e => throw IllegalStateException(e), identity)
  given rw: ScholarJson.ReadWriter[VectorInputRecord] = ScholarJson.macroRW
  given codec: RecordCodec[VectorInputRecord] = RecordCodec(
    Schema,
    rw,
    r => VectorMetadata.validate(r.metadata, "metadata"),
    provenanceRequired = false
  )

/** Per-index summary of the vector inputs: the rows planned for the index and, per metadata key,
  * how many of them carry a value.
  */
final case class IndexInputSummary(
    index: VectorIndexKind,
    indexName: String,
    source: String,
    rows: Long,
    metadataPresent: Map[String, Long]
)

object IndexInputSummary:
  given ScholarJson.ReadWriter[Map[String, Long]] = ScholarJson.sortedMapReadWriter[Long]
  given ScholarJson.ReadWriter[IndexInputSummary] = ScholarJson.macroRW

/** Rows of one document type that go to no index, and why. */
final case class NotIndexedSummary(documentType: SummaryDocumentType, rows: Long, reason: String)

object NotIndexedSummary:
  given ScholarJson.ReadWriter[NotIndexedSummary] = ScholarJson.macroRW

/** Rows of one exchange table that carry a source-system snapshot label in their provenance. */
final case class SourceSnapshotCount(
    table: String,
    sourceType: String,
    snapshot: String,
    rows: Long
)

object SourceSnapshotCount:
  given ScholarJson.ReadWriter[SourceSnapshotCount] = ScholarJson.macroRW

/** The source facts of ALL vector inputs of one load, as the vector-input manifest states them.
  *
  *   - `datasetIdentity` and `datasetIdentityBasis`: see [[VectorSourceFacts]]; one value for the
  *     whole load (every accepted row belongs to the one source export);
  *   - `sourceVersions`, `dataScopes`: accepted inputs per distinct row value;
  *   - `sourceSnapshots`: the source-system snapshot labels found in the provenance of the
  *     `work_node` and `institution` rows the plan read (for the J5 export: DBLP and OpenAlex
  *     labels). They are stated per TABLE, as found; no vector claims one of them.
  */
final case class VectorManifestSourceFacts(
    datasetIdentity: String,
    datasetIdentityBasis: String,
    sourceVersions: Map[String, Long],
    dataScopes: Map[String, Long],
    sourceSnapshots: Vector[SourceSnapshotCount]
)

object VectorManifestSourceFacts:
  val Basis =
    "the Spark export run: provenance.runId of every summary row = sourceExportRunId of the " +
      "verified load-exchange manifest; no data-set name or snapshot exists for summary rows"
  given ScholarJson.ReadWriter[Map[String, Long]] = ScholarJson.sortedMapReadWriter[Long]
  given ScholarJson.ReadWriter[VectorManifestSourceFacts] = ScholarJson.macroRW

/** The manifest of the vector inputs of one load (`vector-input-manifest-v1`; storage-local).
  *
  *   - `embeddingStatus`: `NOT_EMBEDDED_PHASE_8` (no vector exists; the load wrote texts and this
  *     manifest only) or `SYNTHETIC_TEST_ONLY` (labelled synthetic vectors were written to a test
  *     target of a DRY RUN; never in a live load). There is no value for real embeddings in Phase
  *     7;
  *   - `sourceFacts` (additive; always written by the loader): [[VectorManifestSourceFacts]];
  *   - `embeddingModel`: the model label of the inputs' metadata (a placeholder when not embedded);
  *   - `paperAbstractFromWorkSummary`: whether WORK_SUMMARY texts (generated summaries, NOT source
  *     abstracts) feed `paper-abstract-v1` (a human ruling on this mapping is pending);
  *   - `indexes`: all five required indexes, the ones without a source included (`NO_SOURCE`);
  *   - `inputsKey` / `inputsSha256` / `inputsRows`: the `vector-input-v1` lines file;
  *   - `textRunId`: the load run under whose `semantic-context/` prefix the texts lie.
  */
final case class VectorInputManifest(
    dryRun: Boolean,
    scratchCandidate: Boolean,
    dataScope: DataScope,
    embeddingStatus: String,
    embeddingModel: String,
    loadRunId: RunId,
    sourceExportRunId: RunId,
    exchangeManifestSha256: String,
    textRunId: RunId,
    paperAbstractFromWorkSummary: Boolean,
    indexes: Vector[IndexInputSummary],
    notIndexed: Vector[NotIndexedSummary],
    rejectedInputs: Long,
    counters: Map[String, Long],
    inputsKey: String,
    inputsSha256: String,
    inputsRows: Long,
    limitations: Vector[String],
    provenance: Provenance,
    sourceFacts: Option[VectorManifestSourceFacts] = None
)

object VectorInputManifest:
  val Schema: SchemaVersion = SchemaVersion
    .parse("vector-input-manifest-v1")
    .fold(e => throw IllegalStateException(e), identity)
  val NotEmbedded = "NOT_EMBEDDED_PHASE_8"
  val SyntheticTestOnly = "SYNTHETIC_TEST_ONLY"

  /** The `embeddingModel` label of metadata prepared without any embedding. */
  val NotEmbeddedModel = "NOT_EMBEDDED_PHASE_8:0"

  given ScholarJson.ReadWriter[Map[String, Long]] = ScholarJson.sortedMapReadWriter[Long]
  given rw: ScholarJson.ReadWriter[VectorInputManifest] = ScholarJson.macroRW

  def validate(m: VectorInputManifest): Vector[ValidationFinding] =
    def bad(field: String, detail: String) =
      ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)
    val b = Vector.newBuilder[ValidationFinding]
    if m.embeddingStatus != NotEmbedded && m.embeddingStatus != SyntheticTestOnly then
      b += bad("embeddingStatus", "Phase 7 knows NOT_EMBEDDED_PHASE_8 and SYNTHETIC_TEST_ONLY only")
    if m.embeddingStatus == NotEmbedded && m.embeddingModel != NotEmbeddedModel then
      b += bad("embeddingModel", "a manifest without embeddings carries the placeholder label")
    if m.embeddingStatus == SyntheticTestOnly && !m.embeddingModel.contains("SYNTHETIC-TEST-ONLY")
    then b += bad("embeddingModel", "a synthetic model label says SYNTHETIC-TEST-ONLY")
    if m.indexes.map(_.index).toSet != VectorIndexKind.values.toSet then
      b += bad("indexes", "all five required indexes are listed")
    if m.indexes.map(_.rows).sum != m.inputsRows then
      b += bad("inputsRows", "must equal the sum of the indexes' rows")
    if !Hashing.isHex64(m.inputsSha256) || !Hashing.isHex64(m.exchangeManifestSha256) then
      b += bad("inputsSha256", "hashes are 64 lowercase hex")
    if m.provenance.runId != m.loadRunId then b += bad("provenance.runId", "must be loadRunId")
    b ++= Provenance.validate(m.provenance, "provenance")
    b.result()

  given codec: RecordCodec[VectorInputManifest] = RecordCodec(Schema, rw, validate)

/** The plan of the vector stage: the inputs, the rows that go to no index, the rows whose metadata
  * could not be built (each with a rejection record) and the counters of the mapping.
  */
final case class VectorPlan(
    inputs: Vector[VectorInput],
    notIndexed: Vector[NotIndexedSummary],
    rejected: Vector[RejectedVectorRecord],
    counters: Map[String, Long],
    paperAbstractFromWorkSummary: Boolean,
    sourceFacts: VectorManifestSourceFacts
):
  def of(index: VectorIndexKind): Vector[VectorInput] = inputs.filter(_.index == index)

  def summaries: Vector[IndexInputSummary] =
    VectorIndexKind.values.toVector.map { kind =>
      val rows = of(kind)
      val keys = VectorMetadata.FilterableKeys.toVector.sorted ++ VectorMetadata.NonFilterableKeys
      val present = keys.map { k =>
        k -> rows.count(r => VectorMetadata.serviceKeys(r.metadata).contains(k)).toLong
      }.toMap
      val source = VectorIndexKind.sourceOf(kind) match
        case VectorIndexKind.Source.NoSource(_)      => "NO_SOURCE"
        case VectorIndexKind.Source.Documents(types) =>
          if kind == VectorIndexKind.PAPER_ABSTRACT && !paperAbstractFromWorkSummary then
            "DISABLED_BY_FLAG"
          else types.map(_.toString).mkString("+")
      IndexInputSummary(kind, kind.indexName, source, rows.size.toLong, present)
    }

/** Builds the vector inputs of the `semantic_summary` rows, using ONLY fields of verified rows.
  *
  * METADATA MAPPING (a key is absent, or an empty list, when the row has no real source for it)
  *   - `subjectId`, `documentType` (`SummaryDocumentType.token`): the summary row itself;
  *   - `windowKey`, `windowStartYear`, `windowEndYear`: the row's `windowKey` and the years of its
  *     `window_definition` row. A row naming a window WITHOUT a definition row is rejected
  *     (`WINDOW_NOT_DEFINED`); WORK_SUMMARY rows are unwindowed and carry none of the three;
  *   - `researcherIds`: RESEARCHER_PROFILE: the subject (rejected with `SUBJECT_NOT_A_RESEARCHER`
  *     when the subject is no researcher ID). PATH_EXPLANATION: `path_evidence.researcherPath` of
  *     the subject path, or its source and target researcher when the path was not found (rejected
  *     with `PATH_NOT_EXPORTED` when no such path row exists). Other types: empty;
  *   - `communityId`: COMMUNITY_PROFILE: the subject, ONLY when its `community` row exists with
  *     status CONVERGED. RESEARCHER_PROFILE: the researcher's `community_membership` of the same
  *     window, ONLY when its status is CONVERGED. A non-CONVERGED row is a diagnostic, never an
  *     accepted community, so the key stays absent. Counted separately: the row is not CONVERGED
  *     (`communityIdAbsentNotConverged`), a profile has no membership row at all
  *     (`communityIdAbsentNoMembershipRow`), a community profile has no community row
  *     (`communityIdAbsentNoRow`);
  *   - `institutionIds`: from `authorship_affiliation` rows with `targetStatus`
  *     MATCHED_BY_IDENTIFIER (identifier-derived institution IDs listed on OpenAlex / Crossref
  *     authorships; per-publication evidence, NOT employment). WORK_SUMMARY: the institutions on
  *     the work's authorships. RESEARCHER_PROFILE: the institutions on the researcher's authorships
  *     of works whose year lies in the profile's window (rows without a `researcherId`, and works
  *     without a year, contribute nothing). At most 16 (the contract bound): the code-point
  *     smallest 16, truncations counted. `affiliated_with` (ORCID employment, explicitly "not an
  *     affiliation at publication time", unwindowed) is NOT mixed in;
  *   - `topicIds`: always empty. The `topic`, `has_topic` and `has_topic_evidence` tables of the
  *     accepted export are empty (missing source);
  *   - `sourceDataset`: the DATASET IDENTITY of the row, i.e. the Spark export run ID
  *     ([[VectorSourceFacts.datasetIdentity]]): the row's `provenance.runId`, which must equal the
  *     source export run of the verified exchange (otherwise the row is rejected,
  *     `ROW_NOT_OF_SOURCE_EXPORT`). It is NOT the data scope (`REAL_SAMPLE` is a scope, not a data
  *     set; mapping version 1 stored the scope here) and NOT the row's `sourceVersion` (an analysis
  *     version);
  *   - `sourceVersion`: the row's `sourceVersion` (the analysis version the text reports);
  *   - `dataScope`: the row's `dataScope`, which must be the data scope of the verified exchange
  *     when the caller states it (otherwise the row is rejected, `DATA_SCOPE_MISMATCH`). All three
  *     are filterable and count toward the 2,048-byte filterable budget, which
  *     `VectorMetadata.validate` checks: a row that does not fit is rejected, never cut;
  *   - `textS3Uri`, `textHash`: the text object the loader wrote and the row's `textHash`;
  *   - `embeddingModel`: the vector source's model label, or `NOT_EMBEDDED_PHASE_8:0`;
  *   - `runId`: the load run.
  *
  * INDEX: core `VectorIndexKind.assignmentOf(documentType)`. A NotIndexed type is counted with the
  * core's reason, never dropped silently. `paper-abstract-v1` receives WORK_SUMMARY texts only when
  * `paperAbstractFromWorkSummary` is true; when false those rows are counted as not indexed.
  * `topic-institution-summary-v1` has NO SOURCE.
  */
object VectorPrep:
  /** The version of the mapping above. It is part of the content hash of the vector steps, so
    * inputs prepared under one mapping are never taken for inputs of another: CHANGE IT WITH ANY
    * CHANGE OF THE MAPPING.
    */
  val MappingVersion = "vector-metadata-mapping-v3"

  val RowNotOfSourceExport = "ROW_NOT_OF_SOURCE_EXPORT"
  val DataScopeMismatch = "DATA_SCOPE_MISMATCH"
  val WindowNotDefined = "WINDOW_NOT_DEFINED"
  val SubjectNotAResearcher = "SUBJECT_NOT_A_RESEARCHER"
  val PathNotExported = "PATH_NOT_EXPORTED"
  val InvalidMetadata = "INVALID_METADATA"
  val TextHashMismatch = "TEXT_HASH_MISMATCH"

  /** The bytes of a text object: the NFC form in UTF-8, i.e. exactly the bytes whose SHA-256 is the
    * row's `textHash` (core `Hashing.textHash`), so a reader can check the object against the hash
    * without knowing about normalisation.
    */
  def textBytes(text: String): Array[Byte] =
    Normalizer.normalize(text, Normalizer.Form.NFC).getBytes(UTF_8)

  /** The object name of a chunk's text: `chunk-v1-<64 hex>.txt` (a chunk ID has `:`, which is
    * outside the object-key grammar).
    */
  def textName(chunkId: ChunkId): String = chunkId.value.replace(':', '-') + ".txt"

  private def capped(ids: Iterable[String]): (Vector[String], Boolean) =
    val all = ids.toVector.distinct.sorted(using CodePointOrder.ordering)
    (all.take(VectorMetadata.MaxIds), all.size > VectorMetadata.MaxIds)

  def plan(
      rows: TableRows,
      loadRunId: RunId,
      sourceExportRunId: RunId,
      embeddingModel: String,
      paperAbstractFromWorkSummary: Boolean,
      textUri: ChunkId => Either[String, String],
      exportDataScope: Option[DataScope] = None
  ): Either[LoadFailure, VectorPlan] =
    val T = ExchangeTables
    val ok: Either[LoadFailure, Unit] = Right(())
    val windows = mutable.HashMap.empty[String, (Int, Int)]
    val memberships = mutable.HashMap.empty[(String, String), (CommunityId, CommunityStatus)]
    val communities = mutable.HashMap.empty[String, CommunityStatus]
    val paths = mutable.HashMap.empty[String, Vector[ResearcherId]]
    val workYear = mutable.HashMap.empty[String, Option[Int]]
    val workInstitutions = mutable.HashMap.empty[String, Set[String]]
    val institutionRows = mutable.HashSet.empty[String]
    // researcher -> (work, institution) pairs from identifier-matched authorship affiliations
    val researcherAffiliations = mutable.HashMap.empty[String, Vector[(String, String)]]
    val counters = mutable.LinkedHashMap.empty[String, Long]
    def count(name: String, n: Long = 1): Unit = counters(name) = counters.getOrElse(name, 0L) + n
    Vector(
      "summaryRows",
      "communityIdAbsentNotConverged",
      "communityIdAbsentNoRow",
      "communityIdAbsentNoMembershipRow",
      "pathResearcherIdsTruncated",
      "institutionIdsTruncated",
      "institutionIdsDistinct",
      "institutionIdsWithoutInstitutionRow",
      "affiliationRowsMatchedByIdentifier",
      "affiliationRowsMatchedWithResearcher",
      "textsNotNfc"
    ).foreach(count(_, 0))

    val sourceVersions = mutable.HashMap.empty[String, Long]
    val dataScopes = mutable.HashMap.empty[String, Long]
    // (table, sourceType, snapshot) -> rows, from the provenance of the rows read below
    val snapshots = mutable.LinkedHashMap.empty[(String, String, String), Long]
    def snapshot(table: String, p: Provenance): Unit =
      p.snapshot.foreach { label =>
        val k = (table, p.sourceType.toString, label)
        snapshots(k) = snapshots.getOrElse(k, 0L) + 1
      }
    val inputs = Vector.newBuilder[VectorInput]
    val rejected = Vector.newBuilder[RejectedVectorRecord]
    val notIndexed = mutable.LinkedHashMap.empty[SummaryDocumentType, (Long, String)]

    def reject(s: SemanticSummary, index: VectorIndexKind, code: String, detail: String): Unit =
      rejected += RejectedVectorRecord(
        loadRunId,
        sourceExportRunId,
        index,
        VectorKey.fromChunk(s.chunkId),
        code,
        VectorPlanning.reason(code, detail),
        Some(s.textHash)
      )

    def build(s: SemanticSummary, index: VectorIndexKind): Unit =
      val subject = s.subjectId.value
      val window: Either[String, Option[(scholarchain.core.time.WindowKey, Int, Int)]] =
        s.windowKey match
          case None    => Right(None)
          case Some(k) =>
            windows.get(k.value).map((a, z) => Some((k, a, z))).toRight(WindowNotDefined)
      val researchers: Either[String, Vector[ResearcherId]] = s.documentType match
        case SummaryDocumentType.RESEARCHER_PROFILE =>
          ResearcherId.parse(subject).left.map(_ => SubjectNotAResearcher).map(Vector(_))
        case SummaryDocumentType.PATH_EXPLANATION =>
          paths.get(subject).toRight(PathNotExported).map { members =>
            // a path longer than the metadata bound keeps its first 16 members; that is counted,
            // because a researcher filter then misses the members that were cut
            if members.size > VectorMetadata.MaxIds then count("pathResearcherIdsTruncated")
            members.take(VectorMetadata.MaxIds)
          }
        case _ => Right(Vector.empty)
      val community: Option[CommunityId] = s.documentType match
        case SummaryDocumentType.COMMUNITY_PROFILE =>
          communities.get(subject) match
            case Some(CommunityStatus.CONVERGED) => CommunityId.parse(subject).toOption
            case Some(_)                         => count("communityIdAbsentNotConverged"); None
            case None                            => count("communityIdAbsentNoRow"); None
        case SummaryDocumentType.RESEARCHER_PROFILE =>
          s.windowKey.flatMap(k => memberships.get((subject, k.value))) match
            case Some((id, CommunityStatus.CONVERGED)) => Some(id)
            case Some(_) => count("communityIdAbsentNotConverged"); None
            case None    => count("communityIdAbsentNoMembershipRow"); None
        case _ => None
      val (institutions, truncated) = s.documentType match
        case SummaryDocumentType.WORK_SUMMARY =>
          capped(workInstitutions.getOrElse(subject, Set.empty))
        case SummaryDocumentType.RESEARCHER_PROFILE =>
          val inWindow = researcherAffiliations.getOrElse(subject, Vector.empty).collect {
            case (work, institution)
                if s.windowKey.exists(k => k.includes(workYear.getOrElse(work, None))) =>
              institution
          }
          capped(inWindow)
        case _ => (Vector.empty, false)
      if truncated then count("institutionIdsTruncated")
      val built =
        for
          _ <- Either.cond(s.provenance.runId == sourceExportRunId, (), RowNotOfSourceExport)
          _ <- Either.cond(exportDataScope.forall(_ == s.dataScope), (), DataScopeMismatch)
          w <- window
          rs <- researchers
          uri <- textUri(s.chunkId).left.map(_ => InvalidMetadata)
          _ <- Either.cond(Hashing.textHash(s.text) == s.textHash, (), TextHashMismatch)
          institutionRefs <- institutions
            .foldLeft[Either[String, Vector[StableRef]]](Right(Vector.empty)) { (acc, id) =>
              acc.flatMap(v => StableRef.parse(id).left.map(_ => InvalidMetadata).map(v :+ _))
            }
        yield VectorMetadata(
          subjectId = s.subjectId,
          documentType = s.documentType.token,
          researcherIds = rs,
          windowKey = w.map(_._1),
          windowStartYear = w.map(_._2),
          windowEndYear = w.map(_._3),
          topicIds = Vector.empty,
          institutionIds = institutionRefs,
          communityId = community,
          sourceDataset = sourceExportRunId.value,
          sourceVersion = s.sourceVersion,
          dataScope = s.dataScope,
          textS3Uri = uri,
          textHash = s.textHash,
          embeddingModel = embeddingModel,
          runId = loadRunId
        )
      built match
        case Left(code) => reject(s, index, code, "the metadata of the text cannot be built")
        case Right(m)   =>
          val findings = VectorMetadata.validate(m, "metadata")
          if findings.nonEmpty then
            reject(
              s,
              index,
              InvalidMetadata,
              findings.map(f => s"${f.field} ${f.detail}").mkString("; ")
            )
          else
            sourceVersions(s.sourceVersion) = sourceVersions.getOrElse(s.sourceVersion, 0L) + 1
            dataScopes(s.dataScope.toString) = dataScopes.getOrElse(s.dataScope.toString, 0L) + 1
            inputs += VectorInput(
              VectorKey.fromChunk(s.chunkId),
              index,
              m,
              s.text,
              VectorSourceFacts(sourceExportRunId.value, s.sourceVersion, s.dataScope)
            )

    val read =
      for
        _ <- rows.rows(T.Windows) { (_, w) =>
          windows(w.window.windowKey.value) = (w.window.startYear, w.window.endYear)
          ok
        }
        _ <- rows.rows(T.CommunityMembers) { (_, m) =>
          memberships((m.researcherId.value, m.windowKey.value)) = (m.communityId, m.status)
          ok
        }
        _ <- rows.rows(T.Communities) { (_, c) =>
          communities(c.communityId.value) = c.status
          ok
        }
        _ <- rows.rows(T.Paths) { (_, p) =>
          paths(p.pathId.value) =
            if p.researcherPath.nonEmpty then p.researcherPath
            else Vector(p.sourceResearcherId, p.targetResearcherId)
          ok
        }
        _ <- rows.rows(T.Works) { (_, w) =>
          workYear(w.workId.value) = w.year
          snapshot(T.Works.name, w.provenance)
          ok
        }
        _ <- rows.rows(T.Institutions) { (_, i) =>
          institutionRows += i.institutionId.value
          snapshot(T.Institutions.name, i.provenance)
          ok
        }
        _ <- rows.rows(T.Affiliations) { (_, a) =>
          if a.targetStatus == AffiliationTargetStatus.MATCHED_BY_IDENTIFIER then
            a.institutionId.foreach { institution =>
              count("affiliationRowsMatchedByIdentifier")
              val work = a.workId.value
              workInstitutions(work) =
                workInstitutions.getOrElse(work, Set.empty) + institution.value
              a.researcherId.foreach { r =>
                count("affiliationRowsMatchedWithResearcher")
                researcherAffiliations(r.value) = researcherAffiliations.getOrElse(
                  r.value,
                  Vector.empty
                ) :+ (work -> institution.value)
              }
            }
          ok
        }
        _ <- rows.rows(T.Summaries) { (_, s) =>
          count("summaryRows")
          if Normalizer.normalize(s.text, Normalizer.Form.NFC) != s.text then count("textsNotNfc")
          VectorIndexKind.assignmentOf(s.documentType) match
            case VectorIndexKind.Assignment.NotIndexed(reason) =>
              val (n, _) = notIndexed.getOrElse(s.documentType, (0L, reason))
              notIndexed(s.documentType) = (n + 1, reason)
            case VectorIndexKind.Assignment.Index(kind) =>
              if kind == VectorIndexKind.PAPER_ABSTRACT && !paperAbstractFromWorkSummary then
                val reason =
                  "paper-abstract-v1 is not fed from generated work summaries (flag off; ruling pending)"
                val (n, _) = notIndexed.getOrElse(s.documentType, (0L, reason))
                notIndexed(s.documentType) = (n + 1, reason)
              else build(s, kind)
          ok
        }
      yield ()
    read.map { _ =>
      val planned = inputs.result()
      // an identifier-derived institution ID need not have an institution row (export convention)
      val used = planned.flatMap(_.metadata.institutionIds.map(_.value)).distinct
      count("institutionIdsDistinct", used.size.toLong)
      count("institutionIdsWithoutInstitutionRow", used.count(!institutionRows.contains(_)).toLong)
      VectorPlan(
        planned,
        notIndexed.toVector.map((t, v) => NotIndexedSummary(t, v._1, v._2)),
        rejected.result(),
        counters.toMap,
        paperAbstractFromWorkSummary,
        VectorManifestSourceFacts(
          sourceExportRunId.value,
          VectorManifestSourceFacts.Basis,
          sourceVersions.toMap,
          dataScopes.toMap,
          snapshots.toVector
            .map { case ((table, sourceType, label), n) =>
              SourceSnapshotCount(table, sourceType, label, n)
            }
            .sortBy(s => (s.table, s.sourceType, s.snapshot))
        )
      )
    }

  /** The records of one index with their vectors; a text the source cannot embed is a rejection. */
  def embed(
      inputs: Vector[VectorInput],
      source: VectorSource,
      loadRunId: RunId,
      sourceExportRunId: RunId
  ): (Vector[VectorRecord], Vector[RejectedVectorRecord]) =
    val records = Vector.newBuilder[VectorRecord]
    val rejected = Vector.newBuilder[RejectedVectorRecord]
    inputs.foreach { in =>
      source.embed(EmbeddingInput(in.key.chunkId, in.metadata.textHash, in.text)) match
        case Right(values) => records += VectorRecord(in.key, values, in.metadata)
        case Left(why)     =>
          rejected += RejectedVectorRecord(
            loadRunId,
            sourceExportRunId,
            in.index,
            in.key,
            "EMBEDDING_FAILED",
            VectorPlanning.reason("EMBEDDING_FAILED", why),
            Some(in.metadata.textHash)
          )
    }
    (records.result(), rejected.result())
