package scholarchain.core.port

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.enums.{DataScope, VectorDataType, VectorDistance, VectorIndexKind}
import scholarchain.core.id.{ChunkId, CommunityId, ResearcherId, RunId, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.{FindingCode, ValidationFinding}

// PROVENANCE OF THE SERVICE LIMITS used as contract bounds in this file (Amazon S3 Vectors). Source:
// the orchestrator's AWS documentation fact sheet of 2026-11-28
// (scholarchain-recovery/p7-2026-11-28/evidence/aws-docs-facts-20261128.md, section 4), which
// quotes the official user guide and API reference. Core itself made no network call.
//   CONFIRMED there: index dimension 1..4096; data type `float32`; distance `cosine` | `euclidean`;
//     PutVectors <= 500 vectors per call; GetVectors <= 100 keys per call; QueryVectors `topK` up
//     to 10,000 but AT MOST 100 results per response page (`nextToken` continues); vector key
//     1..1024 characters; filter operators include `$eq`, `$in`, `$gte`, `$lte`, `$and`, and `$eq`
//     on a list-valued key matches any element.
//   FILTERABLE METADATA SIZE depends on the INDEX MODE: 2 KB in a CLASSIC index, 40 KB in an
//     ENHANCED index (each filterable string value <= 2 KB in both). This contract DELIBERATELY
//     designs for the stricter CLASSIC limit (`VectorMetadata.MaxFilterableBytes` = 2048), so a
//     record that is valid here fits either mode; it is a design choice, not the service maximum.
//   NOT FOUND in the documentation read (still UNVERIFIED): whether an EMPTY LIST is a valid
//     metadata value; `$in` on list-valued keys; whether PutVectors overwrites an existing key;
//     partial failure of a PutVectors batch.
// An adapter must still map a service-side rejection to a per-vector rejection.

/** The vector layout of one index: the embedding model label, dimension, element type, distance
  * metric and whether vectors are unit length. Two specs are [[compatible]] when vectors of one may
  * be compared with vectors of the other; `specVersion` is a descriptive label.
  *
  * Core defines only the LAYOUT. Which provider computes embeddings, and how, is not a core
  * contract in this phase (no embedding-client port exists); `modelId` is an opaque identifier.
  */
final case class EmbeddingSpec(
    modelId: String,
    dimension: Int,
    dataType: VectorDataType,
    distance: VectorDistance,
    normalized: Boolean,
    specVersion: String
):
  def compatible(o: EmbeddingSpec): Boolean =
    modelId == o.modelId && dimension == o.dimension && dataType == o.dataType &&
      distance == o.distance && normalized == o.normalized

  /** The `embeddingModel` label stored with every vector: `<modelId>:<dimension>`. */
  def modelLabel: String = s"$modelId:$dimension"

object EmbeddingSpec:
  /** Upper bound of the dimension (confirmed service limit, see the file comment). */
  val MaxDimension = 4096
  val MaxModelIdLength = 256

  given ScholarJson.ReadWriter[EmbeddingSpec] = ScholarJson.macroRW

  def validate(s: EmbeddingSpec, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if s.modelId.isEmpty || s.modelId.length > MaxModelIdLength ||
      s.modelId.exists(c => c.isWhitespace || c.isControl)
    then
      b += PortChecks.bad(
        s"$field.modelId",
        s"must be 1..$MaxModelIdLength characters without whitespace"
      )
    if s.dimension < 1 || s.dimension > MaxDimension then
      b += PortChecks.bad(s"$field.dimension", s"must be within 1..$MaxDimension")
    b ++= PortChecks.label(s"$field.specVersion", s.specVersion)
    b.result()

/** A vector key: exactly the [[ChunkId]] of the embedded text (`chunk:v1:<64 hex>`), so a key is
  * content-derived, the same in every run, and never reused for other text.
  */
opaque type VectorKey = String

object VectorKey:
  def parse(s: String): Either[String, VectorKey] = ChunkId.parse(s).map(_.value)
  def fromChunk(c: ChunkId): VectorKey = c.value
  extension (k: VectorKey)
    def value: String = k
    def chunkId: ChunkId = ChunkId.parse(k).fold(e => throw IllegalStateException(e), identity)
  given ScholarJson.ReadWriter[VectorKey] =
    ScholarJson.validatedString[VectorKey]("VectorKey", k => k, parse)

/** Metadata stored with each vector.
  *
  * FILTERABLE keys ([[VectorMetadata.FilterableKeys]]; compact, at most
  * [[VectorMetadata.MaxFilterableBytes]] bytes as compact JSON):
  *   - `subjectId`: what the embedded text is about (a researcher, work, community or path ID);
  *   - `documentType`: the `SummaryDocumentType.token` of the text (`researcher-profile`, ...);
  *   - `researcherIds`: the researchers the text concerns (the subject itself for a profile, the
  *     researchers of a path, ...); at most [[VectorMetadata.MaxIds]];
  *   - `windowKey` with `windowStartYear` / `windowEndYear` (all three or none): the window, as its
  *     exact key and as numeric years for range filters;
  *   - `topicIds`, `institutionIds` (each at most [[VectorMetadata.MaxIds]]), `communityId`;
  *   - three DISTINCT source facts, each REQUIRED (no default) and each derived only from the
  *     established provenance of the source export, never invented by the writer:
  *     - `sourceDataset`: the IDENTITY of the source export / dataset the vector was derived from
  *       (a label; the storage loader fills it with the source export run id). It is never a data
  *       scope: `REAL_SAMPLE` is not a dataset identifier;
  *     - `sourceVersion`: the analysis / source VERSION label of the summary row the text came from
  *       (a label, for example `collab-metrics-v1`);
  *     - `dataScope`: the [[scholarchain.core.enums.DataScope]] of the source export (`REAL_SAMPLE`
  *       or `SYNTHETIC_FIXTURE`), written as its enum name.
  *
  * NON-FILTERABLE keys ([[VectorMetadata.NonFilterableKeys]]): the text REFERENCE `textS3Uri` (an
  * `s3://` object address) with `textHash` (`sha256:<hex>` of the text), the `embeddingModel` label
  * and `runId` (the load run that wrote the vector). The embedded text itself is NEVER metadata:
  * the record has no text field, so long text cannot reach the index.
  *
  * EMPTY LISTS ON THE SERVICE WIRE. In this record (and in its core JSON) an empty `researcherIds`,
  * `topicIds` or `institutionIds` is an empty list. Whether the service accepts an empty list as a
  * metadata value is NOT documented (fact sheet, section 4), so an adapter MUST OMIT the key of an
  * empty list when it builds the service request, and read an absent key back as the empty list.
  * [[VectorMetadata.serviceKeys]] names the keys to send.
  */
final case class VectorMetadata(
    subjectId: StableRef,
    documentType: String,
    researcherIds: Vector[ResearcherId],
    windowKey: Option[WindowKey] = None,
    windowStartYear: Option[Int] = None,
    windowEndYear: Option[Int] = None,
    topicIds: Vector[StableRef],
    institutionIds: Vector[StableRef],
    communityId: Option[CommunityId] = None,
    sourceDataset: String,
    sourceVersion: String,
    dataScope: DataScope,
    textS3Uri: String,
    textHash: String,
    embeddingModel: String,
    runId: RunId
)

object VectorMetadata:
  /** Contract bound of the filterable metadata of one vector: 2048 bytes, the CLASSIC-index limit
    * (an ENHANCED index allows 40 KB; this contract deliberately designs for CLASSIC, see the file
    * comment).
    */
  val MaxFilterableBytes = 2048
  val MaxIds = 16
  val MaxEmbeddingModelLength = 300
  val FilterableKeys: Set[String] = Set(
    "subjectId",
    "documentType",
    "researcherIds",
    "windowKey",
    "windowStartYear",
    "windowEndYear",
    "topicIds",
    "institutionIds",
    "communityId",
    "sourceDataset",
    "sourceVersion",
    "dataScope"
  )
  val NonFilterableKeys: Vector[String] =
    Vector("textS3Uri", "textHash", "embeddingModel", "runId")
  val NumericKeys: Set[String] = Set("windowStartYear", "windowEndYear")
  private val DocumentType = "[a-z][a-z0-9-]{0,63}".r

  given rw: ScholarJson.ReadWriter[VectorMetadata] = ScholarJson.macroRW

  /** UTF-8 size of the compact JSON of the filterable keys only. This is an APPROXIMATION of the
    * service's accounting, which is not specified byte for byte in the documentation: it counts key
    * names, punctuation and (unlike what an adapter sends) the `[]` of empty lists, so it errs
    * towards the larger number. A record within the bound here can still be refused by the service;
    * the adapter then reports a per-vector rejection.
    */
  def filterableBytes(m: VectorMetadata): Int =
    val obj = ScholarJson.writeJs(m).obj.filter((k, _) => FilterableKeys(k))
    ujson.write(ujson.Obj.from(obj)).getBytes(UTF_8).length

  /** The metadata keys an adapter sends to the service for `m`: every key of the core JSON except
    * the keys whose value is an EMPTY LIST (omitted, see the class comment), in declaration order.
    */
  def serviceKeys(m: VectorMetadata): Vector[String] =
    ScholarJson
      .writeJs(m)
      .obj
      .toVector
      .collect { case (k, v) if !v.arrOpt.exists(_.isEmpty) => k }

  def validate(m: VectorMetadata, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if !DocumentType.matches(m.documentType) then
      b += PortChecks.bad(s"$field.documentType", "is not [a-z][a-z0-9-]{0,63}")
    (m.windowKey, m.windowStartYear, m.windowEndYear) match
      case (None, None, None)          => ()
      case (Some(k), Some(s), Some(e)) =>
        if s > e then
          b += ValidationFinding.of(
            FindingCode.TIME_WINDOW_INVERTED,
            s"$field.windowStartYear",
            s"windowStartYear $s exceeds windowEndYear $e"
          )
        else if k.window.startYear != s || k.window.endYear != e then
          b += PortChecks.bad(s"$field.windowKey", "does not name windowStartYear..windowEndYear")
      case _ =>
        b += PortChecks.bad(s"$field.windowKey", "windowKey and both window years: all or none")
    Vector("researcherIds" -> m.researcherIds.size, "topicIds" -> m.topicIds.size).foreach {
      (n, size) => if size > MaxIds then b += PortChecks.bad(s"$field.$n", s"more than $MaxIds")
    }
    if m.institutionIds.size > MaxIds then
      b += PortChecks.bad(s"$field.institutionIds", s"more than $MaxIds")
    b ++= PortChecks.distinct(s"$field.researcherIds", m.researcherIds)
    b ++= PortChecks.distinct(s"$field.topicIds", m.topicIds)
    b ++= PortChecks.distinct(s"$field.institutionIds", m.institutionIds)
    b ++= PortChecks.label(s"$field.sourceDataset", m.sourceDataset)
    // a data scope name is not a dataset identity (the two facts must stay distinct)
    if DataScope.values.exists(_.toString == m.sourceDataset) then
      b += PortChecks.bad(s"$field.sourceDataset", "is a data scope name, not a dataset identity")
    b ++= PortChecks.label(s"$field.sourceVersion", m.sourceVersion)
    if ObjectKey.parseS3Uri(m.textS3Uri).isLeft then
      b += PortChecks.bad(s"$field.textS3Uri", "is not a valid s3://<bucket>/<key> URI")
    b ++= PortChecks.sha256Prefixed(s"$field.textHash", m.textHash)
    b ++= PortChecks.text(s"$field.embeddingModel", m.embeddingModel, MaxEmbeddingModelLength)
    val size = filterableBytes(m)
    if size > MaxFilterableBytes then
      b += PortChecks.bad(field, s"filterable metadata is $size bytes > $MaxFilterableBytes")
    b.result()

/** One vector with its key and metadata. */
final case class VectorRecord(key: VectorKey, values: Vector[Float], metadata: VectorMetadata)

object VectorRecord:
  /** Tolerance of the unit-norm check for `normalized` specs. */
  val NormTolerance = 1e-3

  given ScholarJson.ReadWriter[VectorRecord] = ScholarJson.macroRW

  def validate(r: VectorRecord, spec: EmbeddingSpec): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if r.values.size != spec.dimension then
      b += PortChecks.bad("values", s"dimension ${r.values.size} != spec ${spec.dimension}")
    if r.values.exists(v => v.isNaN || v.isInfinite) then
      b += PortChecks.bad("values", "non-finite element")
    else
      val norm = math.sqrt(r.values.iterator.map(v => v.toDouble * v).sum)
      if norm == 0.0 then b += PortChecks.bad("values", "zero vector")
      else if spec.normalized && math.abs(norm - 1.0) > NormTolerance then
        b += PortChecks.bad("values", "norm is not 1 (normalized spec)")
    if r.metadata.embeddingModel != spec.modelLabel then
      b += PortChecks.bad("metadata.embeddingModel", "is not the index spec's model label")
    b ++= VectorMetadata.validate(r.metadata, "metadata")
    b.result()

/** Metadata filters (operators `$eq`, `$in`, `$gte`/`$lte`, `$and`). Only
  * [[VectorMetadata.FilterableKeys]] may be named; ranges only on numeric keys. The three source
  * facts are separate string keys: `sourceDataset` (export identity), `sourceVersion` (version
  * label) and `dataScope` (the `DataScope` enum name, for example `REAL_SAMPLE`). A string filter
  * on a list-valued key (`researcherIds`, `topicIds`, `institutionIds`) matches a vector whose list
  * contains the value (`$eq` on a list is confirmed to match any element; `$in` on a list-valued
  * key was NOT found in the documentation read and stays UNVERIFIED; an adapter that cannot provide
  * a filter must reject it, never ignore it).
  */
enum VectorFilter:
  case Eq(field: String, value: String)
  case In(field: String, values: Vector[String])
  case Range(field: String, min: Option[Int], max: Option[Int])
  case And(filters: Vector[VectorFilter])

object VectorFilter:
  val MaxDepth = 4
  val MaxValues = 50
  val MaxValueLength = 512

  def validate(f: VectorFilter): Vector[ValidationFinding] = check(f, 1)

  private def check(f: VectorFilter, depth: Int): Vector[ValidationFinding] =
    def stringField(n: String) =
      if VectorMetadata.FilterableKeys(n) && !VectorMetadata.NumericKeys(n) then Vector.empty
      else Vector(PortChecks.bad("filter", "names a key that is not a filterable string key"))
    def value(v: String) =
      if v.isEmpty || v.length > MaxValueLength || v.exists(_.isControl) then
        Vector(PortChecks.bad("filter", s"a value must be 1..$MaxValueLength printable characters"))
      else Vector.empty
    if depth > MaxDepth then Vector(PortChecks.bad("filter", s"nesting deeper than $MaxDepth"))
    else
      f match
        case VectorFilter.Eq(n, v)  => stringField(n) ++ value(v)
        case VectorFilter.In(n, vs) =>
          stringField(n) ++ vs.flatMap(value) ++
            (if vs.isEmpty || vs.size > MaxValues then
               Vector(PortChecks.bad("filter", s"an $$in filter needs 1..$MaxValues values"))
             else Vector.empty)
        case VectorFilter.Range(n, lo, hi) =>
          val numeric =
            if VectorMetadata.NumericKeys(n) then Vector.empty
            else Vector(PortChecks.bad("filter", "a range names a key that is not numeric"))
          val bounds = (lo, hi) match
            case (None, None)                => Vector(PortChecks.bad("filter", "empty range"))
            case (Some(a), Some(z)) if a > z => Vector(PortChecks.bad("filter", "inverted range"))
            case _                           => Vector.empty
          numeric ++ bounds
        case VectorFilter.And(fs) =>
          if fs.isEmpty then Vector(PortChecks.bad("filter", "empty conjunction"))
          else fs.flatMap(check(_, depth + 1))

/** One nearest-neighbour hit. `distance` is the index metric (smaller is closer). Similarity is
  * descriptive context, never proof of a graph fact.
  */
final case class VectorHit(
    key: VectorKey,
    distance: Double,
    metadata: VectorMetadata,
    index: VectorIndexKind
)

/** One rejected vector of a batch put: its key and a bounded reason (a code or short message, never
  * vector values, text or a provider response body).
  */
final case class VectorRejection(key: VectorKey, reason: String)

/** The result of one batch put: every input vector is counted exactly once, as written, skipped
  * (already stored unchanged) or rejected. A batch with rejections is still a `Right`: the other
  * vectors were written, and the caller decides whether rejections fail its step.
  */
final case class VectorPutResult(
    written: Int,
    skippedUnchanged: Int,
    rejected: Vector[VectorRejection]
):
  def total: Int = written + skippedUnchanged + rejected.size

object VectorPutResult:
  val MaxReasonLength = 256

  /** Empty iff the result accounts for exactly the `submitted` keys: counts add up, every rejected
    * key was submitted, none is rejected twice, and every reason is bounded printable text.
    */
  def validate(r: VectorPutResult, submitted: Vector[VectorKey]): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if r.written < 0 || r.skippedUnchanged < 0 then b += PortChecks.bad("written", "negative count")
    if r.total != submitted.size then
      b += PortChecks.bad("rejected", s"${r.total} vectors accounted for, ${submitted.size} sent")
    val keys = r.rejected.map(_.key)
    if keys.distinct.size != keys.size then b += PortChecks.bad("rejected", "a key rejected twice")
    if !keys.forall(submitted.contains) then
      b += PortChecks.bad("rejected", "a rejected key was not submitted")
    r.rejected.foreach(x => b ++= PortChecks.text("rejected.reason", x.reason, MaxReasonLength))
    b.result()

/** The idempotency decision for one incoming vector. */
enum VectorPutDecision:
  case Write
  case SkipUnchanged
  case Reject(reason: String)

/** Read access to the vector indexes (rag reads vectors ONLY through this). */
trait VectorStore:
  /** The layout the index was built with (from the load / configuration). */
  def indexSpec(index: VectorIndexKind): EmbeddingSpec

  /** The `topK` nearest vectors. `topK` is 1..min(the configured `retrieval.vectorLimit`,
    * [[VectorStore.MaxTopK]]) ([[VectorStore.requireTopK]]); a larger value, an invalid filter or a
    * vector of the wrong dimension is `Rejected`, never clamped.
    *
    * [[VectorStore.MaxTopK]] is 100: exactly ONE response page of the service. The service itself
    * allows `topK` up to 10,000 but returns at most 100 results per page and continues with
    * `nextToken`; this contract deliberately stays within one page, so an adapter never needs to
    * page for a contract-valid call. An adapter that is nevertheless handed a `nextToken` must
    * follow it until it has `topK` results or the token ends; it must never return a silently
    * shortened page as if it were complete (`Retrieved.truncated` says so otherwise).
    */
  def query(
      index: VectorIndexKind,
      vector: Vector[Float],
      topK: Int,
      filter: Option[VectorFilter]
  ): Either[PortError, Retrieved[VectorHit]]

  /** The stored records of 1..[[VectorStore.MaxGetBatch]] distinct keys ([[VectorStore.checkGet]];
    * more is `Rejected`); unknown keys are omitted.
    */
  def get(
      index: VectorIndexKind,
      keys: Vector[VectorKey]
  ): Either[PortError, Vector[VectorRecord]]

object VectorStore:
  /** Upper bound of one `get`: the GetVectors limit of 100 keys per call (confirmed). */
  val MaxGetBatch = 100

  /** Contract maximum of `topK`: one QueryVectors response page (see [[VectorStore.query]]). */
  val MaxTopK = 100

  /** `Rejected` unless 1..[[MaxGetBatch]] distinct keys are asked for. */
  def checkGet(keys: Vector[VectorKey]): Either[PortError, Vector[VectorKey]] =
    if keys.isEmpty || keys.size > MaxGetBatch then
      Left(PortError.Rejected("BATCH_OUT_OF_RANGE", s"a get names 1..$MaxGetBatch keys"))
    else if keys.distinct.size != keys.size then
      Left(PortError.Rejected("DUPLICATE_KEY", "a vector key occurs twice in the get"))
    else Right(keys)

  /** `Rejected` unless `1 <= topK <= min(configuredLimit, MaxTopK)`. */
  def requireTopK(topK: Int, configuredLimit: Int): Either[PortError, Int] =
    PortError.requireLimit(topK, math.min(configuredLimit, MaxTopK))

/** Write access (storage loader only). Idempotent by [[VectorWriter.decide]]. A record that fails
  * `VectorRecord.validate` against the index spec, or that the service refuses, is reported in
  * `VectorPutResult.rejected`; `Left` is reserved for failures of the whole call.
  */
trait VectorWriter:
  def put(
      index: VectorIndexKind,
      records: Vector[VectorRecord]
  ): Either[PortError, VectorPutResult]

object VectorWriter:
  /** Upper bound of one PUT batch: the PutVectors limit of 500 vectors per call (confirmed). It is
    * NOT the bound of a `get` (see `VectorStore.MaxGetBatch` = 100).
    */
  val MaxBatch = 500

  /** Same key + same `textHash` + same `embeddingModel`: skip. Same key with a different text or
    * model: reject (a stored vector is never overwritten). New key: write.
    *
    * WHAT "SKIP" IGNORES, deliberately: the decision compares ONLY `textHash` and `embeddingModel`.
    * An incoming record whose two values equal the stored ones is skipped EVEN IF its vector values
    * or any other metadata differ, including `runId`. Consequences a caller must know:
    *   - the stored `runId` stays that of the FIRST load that wrote the vector; a later load of the
    *     same text with the same model does not re-stamp it (the vector's provenance is the run
    *     that actually wrote it);
    *   - changed filterable metadata (for example a different `communityId` in a later run) is NOT
    *     applied by a skip; the stored metadata stays as first written;
    *   - different vector values for the same text and model label (a non-deterministic embedding)
    *     are not detected.
    * Updating metadata or superseding stale vectors needs an explicit contract (not part of this
    * phase), never a silent overwrite through `put`.
    */
  def decide(existing: Option[VectorMetadata], incoming: VectorMetadata): VectorPutDecision =
    existing match
      case None                                       => VectorPutDecision.Write
      case Some(e) if e.textHash != incoming.textHash =>
        VectorPutDecision.Reject("key exists with a different textHash")
      case Some(e) if e.embeddingModel != incoming.embeddingModel =>
        VectorPutDecision.Reject("key exists with a different embedding model")
      case Some(_) => VectorPutDecision.SkipUnchanged

  /** `Rejected` unless the batch has 1..[[MaxBatch]] records with distinct keys. */
  def checkBatch(records: Vector[VectorRecord]): Either[PortError, Vector[VectorRecord]] =
    if records.isEmpty || records.size > MaxBatch then
      Left(PortError.Rejected("BATCH_OUT_OF_RANGE", s"a batch has 1..$MaxBatch vectors"))
    else if records.map(_.key).distinct.size != records.size then
      Left(PortError.Rejected("DUPLICATE_KEY", "a vector key occurs twice in the batch"))
    else Right(records)
