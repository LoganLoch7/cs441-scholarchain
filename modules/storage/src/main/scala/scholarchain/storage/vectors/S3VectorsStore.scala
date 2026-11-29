package scholarchain.storage.vectors

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.aws.HttpRequest
import scholarchain.core.enums.{VectorDataType, VectorDistance, VectorIndexKind}
import scholarchain.core.id.RunId
import scholarchain.core.json.ScholarJson
import scholarchain.core.port.{
  EmbeddingSpec,
  PortError,
  Retrieved,
  VectorFilter,
  VectorHit,
  VectorKey,
  VectorMetadata,
  VectorPutResult,
  VectorRecord,
  VectorRejection,
  VectorStore,
  VectorWriter
}
import scholarchain.storage.aws.{AwsHttp, JsonBodies, ProviderErrors, Retry, Ticker}

/** Request and reply shapes of the Amazon S3 Vectors API (FACT-SHEET section 4: `POST /PutVectors`,
  * `/QueryVectors`, `/GetVectors`, `/GetIndex` on `s3vectors.<region>.api.aws`).
  */
object S3VectorsWire:
  /** Metadata keys whose value is a list: an EMPTY list is omitted on the wire (whether the service
    * accepts an empty list is not documented; core `VectorMetadata.serviceKeys`) and an absent key
    * reads back as the empty list.
    */
  val ListKeys: Vector[String] = Vector("researcherIds", "topicIds", "institutionIds")

  def floats(values: Vector[Float]): ujson.Value =
    ujson.Obj("float32" -> ujson.Arr.from(values.map(f => ujson.Num(f.toDouble))))

  /** The metadata object sent to the service: exactly the keys of `VectorMetadata.serviceKeys` (16
    * at most, under the documented 50 keys per vector), absent Options omitted, empty lists
    * omitted. `sourceDataset`, `sourceVersion` and `dataScope` (the enum name) are always sent and
    * read back as strings. No text is ever metadata: only `textS3Uri` and `textHash` refer to it.
    */
  def metadataJson(m: VectorMetadata): ujson.Obj =
    val all = ScholarJson.writeJs(m).obj
    ujson.Obj.from(VectorMetadata.serviceKeys(m).map(k => k -> all(k)))

  /** The inverse of [[metadataJson]]. Left (a fixed text, never the content) when a required key is
    * missing, a value has the wrong type or the decoded metadata fails the core validation (for
    * example a `textS3Uri` that is not an `s3://` object address).
    */
  def readMetadata(v: ujson.Value): Either[String, VectorMetadata] = v match
    case o: ujson.Obj =>
      val filled = ujson.Obj.from(
        o.value.toVector ++ ListKeys.filterNot(o.value.contains).map(_ -> ujson.Arr())
      )
      // the JSON reader is lenient (it would read the string "2015" as a number), so the value
      // TYPES are checked first: numeric keys are whole numbers, list keys are lists of strings,
      // every other known key is a string
      val typed = filled.value.forall { (k, x) =>
        if VectorMetadata.NumericKeys(k) then x.numOpt.exists(_.isWhole)
        else if ListKeys.contains(k) then x.arrOpt.exists(_.forall(_.strOpt.isDefined))
        else if VectorMetadata.FilterableKeys(k) || VectorMetadata.NonFilterableKeys.contains(k)
        then x.strOpt.isDefined
        else true
      }
      val decoded =
        if !typed then Left("vector metadata has a value of the wrong type")
        else
          try Right(ScholarJson.read[VectorMetadata](filled))
          catch case NonFatal(_) => Left("vector metadata does not decode")
      decoded.flatMap { m =>
        if VectorMetadata.validate(m, "metadata").isEmpty then Right(m)
        else Left("vector metadata is invalid")
      }
    case _ => Left("vector metadata is not an object")

  def readFloats(v: ujson.Value): Either[String, Vector[Float]] = v match
    case o: ujson.Obj =>
      o.value.get("float32") match
        case Some(ujson.Arr(xs)) =>
          val fs = xs.toVector.collect { case ujson.Num(d) => d.toFloat }
          if fs.size != xs.size then Left("non-numeric vector element")
          // a number outside the float32 range becomes an infinity when narrowed
          else if fs.exists(f => f.isNaN || f.isInfinite) then Left("non-finite vector element")
          else Right(fs)
        case _ => Left("vector data has no float32 array")
    case _ => Left("vector data is not an object")

  private def op(field: String, operator: String, value: ujson.Value): ujson.Value =
    ujson.Obj(field -> ujson.Obj(operator -> value))

  private def combine(operator: String, parts: Vector[ujson.Value]): ujson.Value =
    if parts.size == 1 then parts.head else ujson.Obj(operator -> ujson.Arr.from(parts))

  /** The service filter of a (valid) core filter, using documented forms only (FACT-SHEET section
    * 4: operators `$eq $ne $gt $gte $lt $lte $in $nin $exists $and $or`; `$eq` on a list matches
    * any element):
    *   - `Eq` -> `{field: {"$eq": value}}` (on a list-valued key: any element equals the value);
    *   - `In` on a scalar key -> `{field: {"$in": [...]}}`;
    *   - `In` on a LIST-valued key -> `{"$or": [{field: {"$eq": v}}, ...]}`, because `$in` on a
    *     list-valued key is not documented while `$eq` on one is;
    *   - `Range` -> one condition per bound (`$gte`, `$lte`), joined by `$and` when both are given
    *     (two operators in one field object are not documented);
    *   - `And` -> `{"$and": [...]}`; a one-element combination is sent as its element.
    * Every core filter is translated: none is ever dropped or weakened.
    */
  def filterJson(f: VectorFilter): ujson.Value = f match
    case VectorFilter.Eq(n, v)                          => op(n, "$eq", ujson.Str(v))
    case VectorFilter.In(n, vs) if ListKeys.contains(n) =>
      combine("$or", vs.map(v => op(n, "$eq", ujson.Str(v))))
    case VectorFilter.In(n, vs)        => op(n, "$in", ujson.Arr.from(vs.map(ujson.Str(_))))
    case VectorFilter.Range(n, lo, hi) =>
      combine(
        "$and",
        lo.map(v => op(n, "$gte", ujson.Num(v.toDouble))).toVector ++
          hi.map(v => op(n, "$lte", ujson.Num(v.toDouble)))
      )
    case VectorFilter.And(fs) => combine("$and", fs.map(filterJson))

  def vectorJson(r: VectorRecord): ujson.Obj =
    ujson.Obj(
      "key" -> r.key.value,
      "data" -> floats(r.values),
      "metadata" -> metadataJson(r.metadata)
    )

  def size(v: ujson.Value): Int = ujson.write(v).getBytes(UTF_8).length

/** Bounds of the S3 Vectors adapter. Service limits (FACT-SHEET section 4): PutVectors at most 500
  * vectors per call, GetVectors at most 100 keys per call, request payload at most 20 MiB,
  * QueryVectors at most 100 results per response page. `maxPayloadBytes` defaults to 16 MiB, a
  * margin under the 20 MiB limit (the adapter measures the JSON body it sends; headers and any
  * service-side accounting are not measured). A setting may be LOWER than the service limit (tests
  * lower them to exercise splitting), never higher.
  */
final case class S3VectorsSettings(
    maxPutBatch: Int = S3VectorsSettings.ServiceMaxPutBatch,
    maxGetKeys: Int = S3VectorsSettings.ServiceMaxGetKeys,
    maxPayloadBytes: Int = 16 * 1024 * 1024,
    maxIsolationCalls: Int = 64,
    maxQueryPages: Int = 64
)

object S3VectorsSettings:
  val ServiceMaxPutBatch = 500
  val ServiceMaxGetKeys = 100
  val ServiceMaxPayloadBytes: Int = 20 * 1024 * 1024

  def check(s: S3VectorsSettings): Either[String, S3VectorsSettings] =
    if s.maxPutBatch < 1 || s.maxPutBatch > ServiceMaxPutBatch then
      Left(s"maxPutBatch must be within 1..$ServiceMaxPutBatch")
    else if s.maxGetKeys < 1 || s.maxGetKeys > ServiceMaxGetKeys then
      Left(s"maxGetKeys must be within 1..$ServiceMaxGetKeys")
    else if s.maxPayloadBytes < 1024 || s.maxPayloadBytes > ServiceMaxPayloadBytes then
      Left(s"maxPayloadBytes must be within 1024..$ServiceMaxPayloadBytes")
    else if s.maxIsolationCalls < 0 || s.maxQueryPages < 1 then
      Left("maxIsolationCalls must be >= 0 and maxQueryPages >= 1")
    else Right(s)

/** [[VectorStore]] and [[VectorWriter]] over Amazon S3 Vectors (JSON over HTTPS, SigV4; the signing
  * service name `s3vectors` is the documented namespace / IAM prefix, the explicit signing name is
  * UNVERIFIED).
  *
  * INDEXES. The five index names are the FIXED core names (`VectorIndexKind.indexName`); the store
  * is built only when the configured names equal them (`StorageFactory` fails closed). Before the
  * first write to an index, [[verifyIndex]] reads it with GetIndex and refuses the write unless its
  * dimension, distance metric and data type equal the `EmbeddingSpec` (the result is remembered per
  * index). UNVERIFIED: the GetIndex reply shape `{"index": {"dimension", "distanceMetric",
  * "dataType"}}` (the operation is on the fact sheet, its reply fields are not).
  *
  * PUT (`VectorWriter.put`, at most 500 records with distinct keys, core `checkBatch`):
  *   1. client validation ([[VectorPlanning.clientRejection]]) -> per-vector rejections;
  *   2. READ BEFORE WRITE: GetVectors (metadata only, at most 100 keys per call) of the valid keys,
  *      then core `VectorWriter.decide`: an identical stored vector is skipped, one with another
  *      text or model is rejected, a new key is written. Whether PutVectors overwrites an existing
  *      key is NOT documented. The adapter never uses a put to REPLACE DIFFERENT content: the read
  *      decides first. It DOES re-send a key with IDENTICAL content in two cases, and there it
  *      relies on such a re-put being accepted and harmless (UNVERIFIED against the service): (a) a
  *      retry after a lost acknowledgement (the first request was applied, its reply never
  *      arrived), and (b) the halving of a refused sub-batch (step 4), whose vectors may have been
  *      partly applied. THIS READ-THEN-WRITE IS NOT ATOMIC: two concurrent writers of the same new
  *      key can both write it. With identical content that is harmless; with different content the
  *      later one wins unnoticed. One loader per index at a time is the operating assumption (the
  *      loader's run ledger step provides it);
  *   3. PutVectors in sub-batches of at most `maxPutBatch` vectors and `maxPayloadBytes` bytes; a
  *      single vector above the payload bound is rejected ([[VectorPlanning.PayloadTooLarge]]);
  *   4. a sub-batch the service refuses with HTTP 400 `ValidationException` (the documented error
  *      of an invalid vector; FACT-SHEET section 4) is ISOLATED: it is halved and re-sent until the
  *      refused vectors are single (rejected with [[VectorPlanning.ServiceRejected]]), using at
  *      most `maxIsolationCalls` extra calls PER SUB-BATCH (one sub-batch with many bad vectors
  *      cannot use up the budget of the next). What is not isolated within the budget is reported
  *      as [[VectorPlanning.ServiceRejectedBatch]]: that is NOT a finding about any one vector (the
  *      rest of that group may be perfectly valid) and the group is safe to submit again. ANY OTHER
  *      HTTP 400 (a malformed request, an unknown error type) is a failure of the whole call
  *      (`Left`): it says nothing about a vector, so no vector is blamed for it. Other sub-batches
  *      are unaffected. Whether a refused PutVectors batch is atomic is NOT documented.
  * Throttling, 5xx and timeouts are retried (bounded). Any other failure fails the whole call
  * (`Left`); sub-batches already written stay written and a repeat of the call skips them. After a
  * lost-acknowledgement retry the outcome is right and the `written` count still counts the vector
  * once.
  *
  * QUERY. `topK` is 1..min(configured `retrieval.vectorLimit`, 100); the service returns at most
  * 100 results per page and continues with `nextToken`, which the adapter follows until it has
  * `topK` hits or the token ends (at most `maxQueryPages` pages; UNVERIFIED: that a follow-up page
  * repeats the request with `nextToken` added). Hits are re-sorted by distance, then key.
  */
final class S3VectorsStore(
    http: AwsHttp,
    endpoint: URI,
    vectorBucket: String,
    specs: Map[VectorIndexKind, EmbeddingSpec],
    vectorLimit: Int,
    servingRunId: RunId,
    retry: Retry,
    ticker: Ticker,
    settings: S3VectorsSettings
) extends VectorStore
    with VectorWriter:
  import S3VectorsWire.*
  require(VectorIndexKind.values.forall(specs.contains), "a spec is required for every index")
  require(S3VectorsSettings.check(settings).isRight, "invalid S3 Vectors settings")

  private val dep = "s3vectors"
  private val verified = mutable.Set.empty[VectorIndexKind]

  /** One call. `Right(Left(code))` is an HTTP 400 `ValidationException` refusal of THIS request
    * (never retried); `Left` is every other failure after the bounded retry, any other HTTP 400
    * included.
    */
  private def call(opName: String, body: ujson.Obj): Either[PortError, Either[String, ujson.Obj]] =
    val uri = URI(s"${endpoint.toString.stripSuffix("/")}/$opName")
    val req =
      HttpRequest("POST", uri, Vector("content-type" -> "application/json"), JsonBodies.bytes(body))
    retry.timed()(cap =>
      http.send(req, cap).flatMap { r =>
        if r.status == 200 then JsonBodies.parseObjectOrEmpty(dep, r.body).map(Right(_))
        else
          ProviderErrors.jsonError(dep, r) match
            case PortError.Rejected(code, _)
                if r.status == 400 && code == S3VectorsStore.ValidationError =>
              Right(Left(code))
            case e => Left(e)
      }
    )

  private def callOk(opName: String, body: ujson.Obj): Either[PortError, ujson.Obj] =
    call(opName, body).flatMap {
      case Right(o)   => Right(o)
      case Left(code) =>
        Left(PortError.Rejected(code, s"$dep refused the $opName request (HTTP 400)"))
    }

  private def target(index: VectorIndexKind): ujson.Obj =
    ujson.Obj("vectorBucketName" -> vectorBucket, "indexName" -> index.indexName)

  def indexSpec(index: VectorIndexKind): EmbeddingSpec = specs(index)

  /** Reads the live index (GetIndex) and compares it with the spec; see the class comment. */
  def verifyIndex(index: VectorIndexKind): Either[PortError, Unit] =
    val spec = specs(index)
    callOk("GetIndex", target(index)).flatMap { reply =>
      val described = reply.value.get("index").collect { case o: ujson.Obj => o }
      val dimension = described.flatMap(_.value.get("dimension")).collect {
        case ujson.Num(n) if n.isWhole => n.toInt
      }
      val metric = described
        .flatMap(_.value.get("distanceMetric"))
        .collect { case ujson.Str(s) => s }
        .flatMap(VectorDistance.fromToken)
      val dataType = described
        .flatMap(_.value.get("dataType"))
        .collect { case ujson.Str(s) => s }
        .flatMap(VectorDataType.fromToken)
      (dimension, metric, dataType) match
        case (Some(d), Some(m), Some(t)) =>
          if d == spec.dimension && m == spec.distance && t == spec.dataType then
            synchronized(verified += index)
            Right(())
          else
            Left(
              PortError.Rejected(
                "INDEX_SPEC_MISMATCH",
                s"index ${index.indexName} is $d/${m.token}/${t.token}, the spec is " +
                  s"${spec.dimension}/${spec.distance.token}/${spec.dataType.token}"
              )
            )
        case _ =>
          Left(
            PortError.Malformed(s"$dep GetIndex reply lacks dimension, distanceMetric or dataType")
          )
    }

  private def ensureVerified(index: VectorIndexKind): Either[PortError, Unit] =
    if synchronized(verified(index)) then Right(()) else verifyIndex(index)

  // ---------------------------------------------------------------- reads

  private def entries(reply: ujson.Obj): Either[PortError, Vector[ujson.Obj]] =
    reply.value.get("vectors") match
      case Some(ujson.Arr(xs)) =>
        val objs = xs.toVector.collect { case o: ujson.Obj => o }
        if objs.size == xs.size then Right(objs)
        else Left(PortError.Malformed(s"$dep reply has a vector that is not an object"))
      case None    => Right(Vector.empty)
      case Some(_) => Left(PortError.Malformed(s"$dep reply 'vectors' is not an array"))

  private def keyOf(o: ujson.Obj): Either[PortError, VectorKey] =
    o.value.get("key") match
      case Some(ujson.Str(k)) =>
        VectorKey.parse(k).left.map(_ => PortError.Malformed(s"$dep vector key is not a chunk id"))
      case _ => Left(PortError.Malformed(s"$dep vector without a key"))

  private def metaOf(o: ujson.Obj): Either[PortError, VectorMetadata] =
    o.value
      .get("metadata")
      .toRight("vector without metadata")
      .flatMap(readMetadata)
      .left
      .map(e => PortError.Malformed(s"$dep $e"))

  private def collect[A](
      objs: Vector[ujson.Obj]
  )(f: ujson.Obj => Either[PortError, A]): Either[PortError, Vector[A]] =
    objs.foldLeft[Either[PortError, Vector[A]]](Right(Vector.empty)) { (acc, o) =>
      acc.flatMap(v => f(o).map(v :+ _))
    }

  def query(
      index: VectorIndexKind,
      vector: Vector[Float],
      topK: Int,
      filter: Option[VectorFilter]
  ): Either[PortError, Retrieved[VectorHit]] =
    val started = ticker.nanos()
    VectorPlanning.checkQuery(specs(index), vector, topK, vectorLimit, filter).flatMap { _ =>
      val body = target(index)
      body("topK") = topK
      body("queryVector") = floats(vector)
      body("returnMetadata") = true
      body("returnDistance") = true
      filter.foreach(f => body("filter") = filterJson(f))
      queryPages(index, body, topK).map { hits =>
        Retrieved(
          hits.sorted(using VectorPlanning.hitOrdering).take(topK),
          VectorPlanning.QueryTemplateId,
          servingRunId,
          truncated = false,
          Ticker.elapsedMs(started, ticker.nanos())
        )
      }
    }

  private def queryPages(
      index: VectorIndexKind,
      body: ujson.Obj,
      topK: Int
  ): Either[PortError, Vector[VectorHit]] =
    var hits = Vector.empty[VectorHit]
    var token: Option[String] = None
    var pages = 0
    var done = false
    var failure: Option[PortError] = None
    while !done && failure.isEmpty do
      val request = ujson.Obj.from(body.value.toVector ++ token.map("nextToken" -> ujson.Str(_)))
      pages += 1
      callOk("QueryVectors", request).flatMap(reply =>
        parseHits(reply, index).map(_ -> reply)
      ) match
        case Left(e)              => failure = Some(e)
        case Right((page, reply)) =>
          hits = hits ++ page
          token = reply.value.get("nextToken").collect { case ujson.Str(t) if t.nonEmpty => t }
          done = token.isEmpty || hits.size >= topK
          if !done && pages >= settings.maxQueryPages then
            failure = Some(PortError.Malformed(s"$dep query paging did not end"))
    failure match
      case Some(e) => Left(e)
      case None    =>
        if hits.map(_.key).distinct.size != hits.size then
          Left(PortError.Malformed(s"$dep query returned a key twice"))
        else Right(hits)

  private def parseHits(
      reply: ujson.Obj,
      index: VectorIndexKind
  ): Either[PortError, Vector[VectorHit]] =
    entries(reply).flatMap(collect(_) { o =>
      for
        k <- keyOf(o)
        m <- metaOf(o)
        d <- o.value.get("distance") match
          case Some(ujson.Num(x)) if !x.isNaN && !x.isInfinite => Right(x)
          case _ => Left(PortError.Malformed(s"$dep hit without a finite distance"))
      yield VectorHit(k, d, m, index)
    })

  def get(
      index: VectorIndexKind,
      keys: Vector[VectorKey]
  ): Either[PortError, Vector[VectorRecord]] =
    VectorStore.checkGet(keys).flatMap { ks =>
      fetch(index, ks, withData = true).flatMap { found =>
        collect(found.map(_._3)) { o =>
          o.value.get("data") match
            case None    => Left(PortError.Malformed(s"$dep vector without data"))
            case Some(d) =>
              readFloats(d).left.map(e => PortError.Malformed(s"$dep $e")).flatMap { values =>
                if values.size == specs(index).dimension then Right(values)
                else Left(PortError.Malformed(s"$dep vector of another dimension than the index"))
              }
        }.map(values => found.zip(values).map { case ((k, m, _), v) => VectorRecord(k, v, m) })
      }
    }

  /** GetVectors in chunks of at most `maxGetKeys` keys; found vectors in request order. A returned
    * key that was not asked for, or a key returned twice, is `Malformed` (never silently reduced to
    * one of the two).
    */
  private def fetch(
      index: VectorIndexKind,
      keys: Vector[VectorKey],
      withData: Boolean
  ): Either[PortError, Vector[(VectorKey, VectorMetadata, ujson.Obj)]] =
    val order = keys.zipWithIndex.toMap
    val chunks = keys.grouped(settings.maxGetKeys).toVector
    chunks
      .foldLeft[Either[PortError, Vector[(VectorKey, VectorMetadata, ujson.Obj)]]](
        Right(Vector.empty)
      ) { (acc, chunk) =>
        acc.flatMap { done =>
          val body = target(index)
          body("keys") = ujson.Arr.from(chunk.map(k => ujson.Str(k.value)))
          body("returnData") = withData
          body("returnMetadata") = true
          callOk("GetVectors", body).flatMap(entries).flatMap { objs =>
            collect(objs)(o => for k <- keyOf(o); m <- metaOf(o) yield (k, m, o)).flatMap { got =>
              if got.exists(t => !chunk.contains(t._1)) then
                Left(PortError.Malformed(s"$dep returned a key that was not asked for"))
              else Right(done ++ got)
            }
          }
        }
      }
      .flatMap { found =>
        if found.map(_._1).distinct.size != found.size then
          Left(PortError.Malformed(s"$dep returned a key twice"))
        else Right(found.sortBy(t => order(t._1)))
      }

  /** The stored metadata of the keys that exist (no vector data is downloaded). */
  def existingMetadata(
      index: VectorIndexKind,
      keys: Vector[VectorKey]
  ): Either[PortError, Map[VectorKey, VectorMetadata]] =
    if keys.isEmpty then Right(Map.empty)
    else fetch(index, keys.distinct, withData = false).map(_.map(t => t._1 -> t._2).toMap)

  // ---------------------------------------------------------------- writes

  def put(
      index: VectorIndexKind,
      records: Vector[VectorRecord]
  ): Either[PortError, VectorPutResult] =
    for
      batch <- VectorWriter.checkBatch(records)
      _ <- ensureVerified(index)
      (valid, invalid) = VectorPlanning.validate(specs(index), batch)
      existing <- existingMetadata(index, valid.map(_.key))
      plan = VectorPlanning.decide(valid, existing)
      refused <- write(index, plan.toWrite)
    yield VectorPutResult(
      plan.toWrite.size - refused.size,
      plan.skippedUnchanged,
      VectorPlanning.inInputOrder(batch, invalid ++ plan.rejected ++ refused)
    )

  /** Sub-batches of `toWrite` in order: at most `maxPutBatch` vectors and `maxPayloadBytes` bytes
    * each (the body's fixed part included). Returns the sub-batches and the vectors that do not fit
    * a request alone.
    */
  private def subBatches(
      index: VectorIndexKind,
      toWrite: Vector[VectorRecord]
  ): (Vector[Vector[(VectorRecord, ujson.Obj)]], Vector[VectorRecord]) =
    val envelope = {
      val e = target(index)
      e("vectors") = ujson.Arr()
      size(e)
    }
    val budget = settings.maxPayloadBytes - envelope
    val batches = Vector.newBuilder[Vector[(VectorRecord, ujson.Obj)]]
    val tooLarge = Vector.newBuilder[VectorRecord]
    var current = Vector.empty[(VectorRecord, ujson.Obj)]
    var bytes = 0
    toWrite.foreach { r =>
      val json = vectorJson(r)
      val cost = size(json) + 1 // the separating comma
      if cost > budget then tooLarge += r
      else
        if current.size >= settings.maxPutBatch || bytes + cost > budget then
          batches += current
          current = Vector.empty
          bytes = 0
        current = current :+ (r -> json)
        bytes += cost
    }
    if current.nonEmpty then batches += current
    (batches.result(), tooLarge.result())

  private def write(
      index: VectorIndexKind,
      toWrite: Vector[VectorRecord]
  ): Either[PortError, Vector[VectorRejection]] =
    val (batches, tooLarge) = subBatches(index, toWrite)
    val oversize = tooLarge.map { r =>
      VectorRejection(
        r.key,
        VectorPlanning.reason(
          VectorPlanning.PayloadTooLarge,
          s"one vector exceeds the request bound of ${settings.maxPayloadBytes} bytes"
        )
      )
    }
    // the isolation budget of the sub-batch being written (reset for every top-level sub-batch)
    var isolationCalls = settings.maxIsolationCalls

    def send(
        batch: Vector[(VectorRecord, ujson.Obj)]
    ): Either[PortError, Either[String, ujson.Obj]] =
      val body = target(index)
      body("vectors") = ujson.Arr.from(batch.map(_._2))
      call("PutVectors", body)

    def isolate(
        batch: Vector[(VectorRecord, ujson.Obj)],
        code: String
    ): Either[PortError, Vector[VectorRejection]] =
      if batch.size == 1 then
        Right(
          Vector(
            VectorRejection(
              batch.head._1.key,
              VectorPlanning.reason(VectorPlanning.ServiceRejected, code)
            )
          )
        )
      else if isolationCalls < 2 then
        val why = VectorPlanning.reason(
          VectorPlanning.ServiceRejectedBatch,
          s"$code (group not isolated; retryable: not a finding about this vector)"
        )
        Right(batch.map((r, _) => VectorRejection(r.key, why)))
      else
        isolationCalls -= 2
        val (left, right) = batch.splitAt(batch.size / 2)
        for
          a <- attempt(left)
          b <- attempt(right)
        yield a ++ b

    def attempt(
        batch: Vector[(VectorRecord, ujson.Obj)]
    ): Either[PortError, Vector[VectorRejection]] =
      send(batch).flatMap {
        case Right(_)   => Right(Vector.empty)
        case Left(code) => isolate(batch, code)
      }

    batches
      .foldLeft[Either[PortError, Vector[VectorRejection]]](Right(oversize)) { (acc, batch) =>
        acc.flatMap { done =>
          isolationCalls = settings.maxIsolationCalls
          attempt(batch).map(done ++ _)
        }
      }

object S3VectorsStore:
  /** FACT-SHEET section 4: endpoint `s3vectors.<region>.api.aws`. */
  def endpointFor(region: String): URI = URI(s"https://s3vectors.$region.api.aws")

  /** SigV4 signing name used (UNVERIFIED; `s3vectors` is the documented namespace). */
  val SigningService = "s3vectors"

  /** The error type of an invalid vector (FACT-SHEET section 4: ValidationException, HTTP 400). */
  val ValidationError = "ValidationException"
