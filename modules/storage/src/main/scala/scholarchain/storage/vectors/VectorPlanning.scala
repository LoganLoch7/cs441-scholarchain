package scholarchain.storage.vectors

import scholarchain.core.enums.VectorDistance
import scholarchain.core.id.{CodePointOrder, CommunityId, ResearcherId, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.core.port.{
  EmbeddingSpec,
  PortError,
  VectorFilter,
  VectorHit,
  VectorKey,
  VectorMetadata,
  VectorPutDecision,
  VectorRecord,
  VectorRejection,
  VectorStore,
  VectorWriter
}
import scholarchain.core.time.WindowKey

/** The rules every vector adapter (S3 Vectors and the in-memory fake) applies identically: the
  * client-side validation of a record, the idempotency decision (core `VectorWriter.decide`), the
  * checks of a query and the order of hits.
  *
  * REJECTION REASONS are `CODE` or `CODE: bounded detail` (printable, at most 256 characters, never
  * vector values, text or a provider reply). Codes: [[DimensionMismatch]], [[NonFinite]],
  * [[ZeroVector]], [[MetadataTooLarge]], [[InvalidRecord]] (client validation), [[KeyConflict]]
  * (idempotency: the key is stored with another text or model), [[PayloadTooLarge]],
  * [[ServiceRejected]] and [[ServiceRejectedBatch]] (S3 Vectors adapter), [[DuplicateInput]]
  * ([[VectorBulkWriter]]).
  */
object VectorPlanning:
  val DimensionMismatch = "DIMENSION_MISMATCH"
  val NonFinite = "NON_FINITE_VALUE"
  val ZeroVector = "ZERO_VECTOR"
  val MetadataTooLarge = "METADATA_TOO_LARGE"
  val InvalidRecord = "INVALID_RECORD"
  val KeyConflict = "KEY_CONFLICT"
  val PayloadTooLarge = "PAYLOAD_TOO_LARGE"
  val ServiceRejected = "SERVICE_REJECTED"
  val ServiceRejectedBatch = "SERVICE_REJECTED_BATCH"
  val DuplicateInput = "DUPLICATE_KEY_IN_INPUT"

  val QueryTemplateId = "vectors.query.v1"

  /** A reason made printable and bounded (`VectorPutResult.validate` requires both). */
  def reason(code: String, detail: String = ""): String =
    val text = if detail.isEmpty then code else s"$code: $detail"
    text.map(c => if c.isControl then '?' else c).take(256)

  /** The code of a reason (the part before `:`). */
  def codeOf(reason: String): String = reason.takeWhile(_ != ':')

  /** Why a record cannot be written to an index of `spec`, or None. In this order: wrong dimension;
    * NaN / Infinity; zero vector (the service rejects all three, FACT-SHEET section 4: "cosine zero
    * vectors and NaN/Infinity rejected"; the core contract refuses a zero vector for every metric);
    * filterable metadata above the CLASSIC-index budget of 2048 bytes (a deliberate design bound,
    * see core `VectorMetadata.MaxFilterableBytes`); any other finding of `VectorRecord.validate`.
    */
  def clientRejection(r: VectorRecord, spec: EmbeddingSpec): Option[String] =
    if r.values.size != spec.dimension then
      Some(reason(DimensionMismatch, s"${r.values.size} values, index dimension ${spec.dimension}"))
    else if r.values.exists(v => v.isNaN || v.isInfinite) then Some(reason(NonFinite))
    else if r.values.forall(_ == 0.0f) then Some(reason(ZeroVector))
    else
      val size = VectorMetadata.filterableBytes(r.metadata)
      if size > VectorMetadata.MaxFilterableBytes then
        Some(
          reason(
            MetadataTooLarge,
            s"filterable metadata $size bytes > ${VectorMetadata.MaxFilterableBytes}"
          )
        )
      else
        val findings = VectorRecord.validate(r, spec)
        Option.when(findings.nonEmpty)(
          reason(InvalidRecord, findings.map(f => s"${f.field} ${f.detail}").mkString("; "))
        )

  /** The plan of one batch with distinct keys. */
  final case class Plan(
      toWrite: Vector[VectorRecord],
      skippedUnchanged: Int,
      rejected: Vector[VectorRejection]
  )

  /** Step 1 of a put: the records that pass [[clientRejection]] and the rejections of the rest. */
  def validate(
      spec: EmbeddingSpec,
      records: Vector[VectorRecord]
  ): (Vector[VectorRecord], Vector[VectorRejection]) =
    val checked = records.map(r => r -> clientRejection(r, spec))
    (
      checked.collect { case (r, None) => r },
      checked.collect { case (r, Some(why)) => VectorRejection(r.key, why) }
    )

  /** Step 2: core `VectorWriter.decide` of every valid record against the stored metadata. */
  def decide(valid: Vector[VectorRecord], existing: Map[VectorKey, VectorMetadata]): Plan =
    val decided = valid.map(r => r -> VectorWriter.decide(existing.get(r.key), r.metadata))
    Plan(
      decided.collect { case (r, VectorPutDecision.Write) => r },
      decided.count(_._2 == VectorPutDecision.SkipUnchanged),
      decided.collect { case (r, VectorPutDecision.Reject(why)) =>
        VectorRejection(r.key, reason(KeyConflict, why))
      }
    )

  /** Rejections in the order of the submitted records (deterministic results). */
  def inInputOrder(
      records: Vector[VectorRecord],
      rejected: Vector[VectorRejection]
  ): Vector[VectorRejection] =
    val position = records.map(_.key).zipWithIndex.toMap
    rejected.sortBy(r => position.getOrElse(r.key, Int.MaxValue))

  /** The checks of one query: `topK` within 1..min(configured limit, core `MaxTopK`), a finite
    * vector of the index dimension that is not all zero, and a valid filter. Never clamped.
    */
  def checkQuery(
      spec: EmbeddingSpec,
      vector: Vector[Float],
      topK: Int,
      vectorLimit: Int,
      filter: Option[VectorFilter]
  ): Either[PortError, Unit] =
    VectorStore.requireTopK(topK, vectorLimit).flatMap { _ =>
      if vector.size != spec.dimension then
        Left(
          PortError.Rejected(
            DimensionMismatch,
            s"${vector.size} values, index dimension ${spec.dimension}"
          )
        )
      else if vector.exists(v => v.isNaN || v.isInfinite) then
        Left(PortError.Rejected(NonFinite, "the query vector has a non-finite element"))
      else if vector.forall(_ == 0.0f) then
        Left(PortError.Rejected(ZeroVector, "the query vector is all zero"))
      else
        val findings = filter.toVector.flatMap(VectorFilter.validate)
        if findings.isEmpty then Right(()) else Left(PortError.rejected(findings))
    }

  /** Hit order: distance ascending, then key in code-point order (total and stable). */
  val hitOrdering: Ordering[VectorHit] = (a: VectorHit, b: VectorHit) =>
    val byDistance = java.lang.Double.compare(a.distance, b.distance)
    if byDistance != 0 then byDistance else CodePointOrder.compare(a.key.value, b.key.value)

  /** The distance the in-memory fake reports. ASSUMPTION (not on the fact sheet): cosine distance
    * is `1 - cosine similarity` and euclidean distance is the L2 norm of the difference; the live
    * service's exact scale is whatever it returns.
    */
  def distance(metric: VectorDistance, a: Vector[Float], b: Vector[Float]): Double =
    val pairs = a.zip(b)
    metric match
      case VectorDistance.COSINE =>
        val dot = pairs.map((x, y) => x.toDouble * y).sum
        val na = math.sqrt(a.map(x => x.toDouble * x).sum)
        val nb = math.sqrt(b.map(x => x.toDouble * x).sum)
        if na == 0.0 || nb == 0.0 then 1.0 else 1.0 - dot / (na * nb)
      case VectorDistance.EUCLIDEAN =>
        math.sqrt(pairs.map((x, y) => (x.toDouble - y) * (x.toDouble - y)).sum)

  /** Whether stored metadata satisfies a (valid) filter: the reference semantics of the in-memory
    * fake. A string condition on a list-valued key holds when the list contains the value.
    */
  def matches(f: VectorFilter, m: VectorMetadata): Boolean =
    val json = ScholarJson.writeJs(m).obj
    def strings(field: String): Vector[String] = json.get(field) match
      case Some(ujson.Str(s))  => Vector(s)
      case Some(ujson.Arr(xs)) => xs.toVector.collect { case ujson.Str(s) => s }
      case _                   => Vector.empty
    def number(field: String): Option[Double] = json.get(field).collect { case ujson.Num(n) => n }
    f match
      case VectorFilter.Eq(n, v)         => strings(n).contains(v)
      case VectorFilter.In(n, vs)        => strings(n).exists(vs.contains)
      case VectorFilter.Range(n, lo, hi) =>
        number(n).exists(x => lo.forall(_ <= x) && hi.forall(_ >= x))
      case VectorFilter.And(fs) => fs.forall(matches(_, m))

/** The filters the retrieval layer needs, as core [[VectorFilter]] values (so they are validated by
  * the core and translated by the adapter like any other filter).
  */
object VectorFilters:
  /** Texts that concern a researcher (`researcherIds` contains the ID). */
  def researcher(id: ResearcherId): VectorFilter = VectorFilter.Eq("researcherIds", id.value)

  /** Texts of exactly one window. */
  def window(key: WindowKey): VectorFilter = VectorFilter.Eq("windowKey", key.value)

  /** Texts whose window lies inside `[fromYear, toYear]`. */
  def yearWindow(fromYear: Int, toYear: Int): VectorFilter =
    VectorFilter.And(
      Vector(
        VectorFilter.Range("windowStartYear", Some(fromYear), None),
        VectorFilter.Range("windowEndYear", None, Some(toYear))
      )
    )

  /** Texts of one DATASET IDENTITY (in a load: the source export run id). Not a data scope and not
    * a source version: those have filters of their own below.
    */
  def source(sourceDataset: String): VectorFilter = VectorFilter.Eq("sourceDataset", sourceDataset)

  /** Texts built by one analysis version (the summary row's `sourceVersion`). */
  def sourceVersion(version: String): VectorFilter = VectorFilter.Eq("sourceVersion", version)

  /** Texts of one data scope (`REAL_SAMPLE`, `SYNTHETIC_FIXTURE`, ...; the enum name). */
  def dataScope(scope: scholarchain.core.enums.DataScope): VectorFilter =
    VectorFilter.Eq("dataScope", scope.toString)
  def topic(id: StableRef): VectorFilter = VectorFilter.Eq("topicIds", id.value)
  def institution(id: StableRef): VectorFilter = VectorFilter.Eq("institutionIds", id.value)
  def community(id: CommunityId): VectorFilter = VectorFilter.Eq("communityId", id.value)

  /** `token` is a core `SummaryDocumentType.token`. */
  def documentType(token: String): VectorFilter = VectorFilter.Eq("documentType", token)

  def all(filters: VectorFilter*): VectorFilter = VectorFilter.And(filters.toVector)
