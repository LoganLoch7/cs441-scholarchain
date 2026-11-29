package scholarchain.storage.testkit

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import scholarchain.core.aws.{HttpOutcome, HttpRequest}

/** In-process Amazon S3 Vectors emulator (`POST /PutVectors | /GetVectors | /QueryVectors |
  * /GetIndex`), no socket.
  *
  * DOCUMENTED behaviour it enforces (fact sheet of 2026-11-28, section 4):
  *   - PutVectors: at most 500 vectors per call; request payload at most 20 MiB
  *     ([[maxPayloadBytes]] can be lowered); vector key 1..1024 characters; the index dimension;
  *     NaN / Infinity and (for cosine) zero vectors rejected; at most 50 metadata keys; FILTERABLE
  *     metadata at most 2 KB (a CLASSIC index; every key that is not declared non-filterable
  *     counts); metadata values are strings, numbers, booleans or lists; an oversize or invalid
  *     request is HTTP 400 `ValidationException`; a successful put answers 200 with an EMPTY body;
  *   - GetVectors: at most 100 keys per call;
  *   - QueryVectors: `topK` 1..10000, at most 100 results per response page ([[pageSize]] can be
  *     lowered) with `nextToken`; filter operators `$eq $in $gte $lte $and $or` (the ones the
  *     adapter may send; any other is refused); `$eq` on a list matches any element;
  *   - errors: 400 ValidationException, 403 AccessDeniedException, 404 NotFoundException.
  * ASSUMPTIONS (NOT documented; chosen to be the UNFAVOURABLE case so the adapter cannot rely on
  * the favourable one):
  *   - an EMPTY LIST as a metadata value is rejected;
  *   - `$in` on a list-valued key is rejected;
  *   - a put of an EXISTING key OVERWRITES it silently ([[overwrites]] counts them);
  *   - a rejected batch is atomic (nothing of it is stored);
  *   - the GetIndex reply shape `{"index": {"dimension", "distanceMetric", "dataType", ...}}`;
  *   - a follow-up query page is the same request plus `nextToken`;
  *   - cosine distance is `1 - cosine similarity`.
  */
final class S3VectorsEmulator extends Emulator:
  val service = "s3vectors"
  val endpoint: URI = URI("https://s3vectors.emulator.test")

  private final class Index(val dimension: Int, val metric: String, val nonFilterable: Set[String]):
    val vectors: mutable.Map[String, ujson.Obj] = mutable.Map.empty

  private val indexes = mutable.Map.empty[(String, String), Index]

  var maxPayloadBytes: Int = 20 * 1024 * 1024
  var pageSize = 100

  /** Keys the service refuses (a batch containing one is a 400). */
  val rejectKeys: mutable.Set[String] = mutable.Set.empty
  var overwrites = 0

  /** Outcomes a PutVectors call returns AFTER it stored its vectors (lost acknowledgements). */
  val commitThenFail: mutable.Queue[HttpOutcome] = mutable.Queue.empty

  /** The next GetVectors reply repeats its first vector (a malformed reply). */
  var duplicateNextGet = false

  /** (operation, request body) of every handled call. */
  val calls: mutable.Buffer[(String, ujson.Value)] = mutable.ArrayBuffer.empty

  def createIndex(
      bucket: String,
      name: String,
      dimension: Int,
      metric: String,
      nonFilterable: Set[String] = Set("textS3Uri", "textHash", "embeddingModel", "runId")
  ): Unit = synchronized(indexes((bucket, name)) = Index(dimension, metric, nonFilterable))

  def stored(bucket: String, name: String): Map[String, ujson.Obj] =
    synchronized(indexes((bucket, name)).vectors.toMap)

  /** Stores a vector without any check (tests of malformed stored data). */
  def putRaw(bucket: String, name: String, vector: ujson.Obj): Unit =
    synchronized(indexes((bucket, name)).vectors(vector("key").str) = vector)

  def callsOf(op: String): Vector[ujson.Value] = synchronized(calls.toVector.collect {
    case (`op`, b) => b
  })

  private def err(status: Int, t: String): HttpOutcome =
    // the message and field list deliberately echo a marker: never copied into an error
    TestKit.json(
      status,
      ujson.Obj(
        "message" -> s"emulator-message ${TestKit.SentinelToken}",
        "fieldList" -> ujson.Arr(ujson.Obj("path" -> "vectors", "message" -> TestKit.SentinelToken))
      ),
      Map("x-amzn-errortype" -> Vector(t))
    )

  private val invalid = err(400, "ValidationException")

  protected def unsigned: HttpOutcome = err(403, "AccessDeniedException")

  protected def handle(req: HttpRequest): HttpOutcome =
    val op = req.uri.getPath.stripPrefix("/")
    if req.method != "POST" || !req.header("content-type").contains("application/json") then invalid
    else if req.body.length > maxPayloadBytes then invalid
    else
      val body = TestKit.bodyJson(req)
      calls += (op -> body)
      val target = for
        b <- body.obj.get("vectorBucketName").flatMap(_.strOpt)
        n <- body.obj.get("indexName").flatMap(_.strOpt)
      yield (b, n)
      target.flatMap(indexes.get) match
        case None        => if target.isEmpty then invalid else err(404, "NotFoundException")
        case Some(index) =>
          op match
            case "PutVectors"   => put(index, body)
            case "GetVectors"   => get(index, body)
            case "QueryVectors" => query(index, body)
            case "GetIndex"     =>
              TestKit.json(
                200,
                ujson.Obj(
                  "index" -> ujson.Obj(
                    "indexName" -> target.get._2,
                    "vectorBucketName" -> target.get._1,
                    "dimension" -> index.dimension,
                    "distanceMetric" -> index.metric,
                    "dataType" -> "float32"
                  )
                )
              )
            case _ => err(404, "NotFoundException")

  private def floats(v: ujson.Value): Option[Vector[Double]] =
    v.objOpt.flatMap(_.get("float32")).flatMap(_.arrOpt).map(_.toVector.flatMap(_.numOpt)).filter {
      fs =>
        v("float32").arr.size == fs.size
    }

  private def validMetadataValue(v: ujson.Value): Boolean = v match
    case ujson.Str(_) | ujson.Num(_) | ujson.Bool(_) => true
    case ujson.Arr(xs)                               => xs.nonEmpty && xs.forall(_.strOpt.isDefined)
    case _                                           => false

  private def validVector(index: Index, v: ujson.Value): Boolean =
    val key = v.objOpt.flatMap(_.get("key")).flatMap(_.strOpt)
    val data = v.objOpt.flatMap(_.get("data")).flatMap(floats)
    val meta = v.objOpt.flatMap(_.get("metadata")).flatMap(_.objOpt)
    val filterable = meta.map { m =>
      ujson
        .write(ujson.Obj.from(m.filterNot((k, _) => index.nonFilterable(k))))
        .getBytes(UTF_8)
        .length
    }
    key.exists(k => k.nonEmpty && k.length <= 1024 && !rejectKeys(k)) &&
    data.exists { d =>
      d.size == index.dimension && d.forall(x => !x.isNaN && !x.isInfinite) &&
      !(index.metric == "cosine" && d.forall(_ == 0.0))
    } &&
    meta.forall(m => m.size <= 50 && m.values.forall(validMetadataValue)) &&
    filterable.forall(_ <= 2048)

  private def put(index: Index, body: ujson.Value): HttpOutcome =
    body.obj.get("vectors").flatMap(_.arrOpt).map(_.toVector) match
      case Some(vs) if vs.nonEmpty && vs.size <= 500 && vs.forall(validVector(index, _)) =>
        vs.foreach { v =>
          if index.vectors.contains(v("key").str) then overwrites += 1
          index.vectors(v("key").str) = ujson.Obj.from(v.obj)
        }
        // a lost acknowledgement: the vectors ARE stored, the caller sees the queued outcome
        if commitThenFail.nonEmpty then commitThenFail.dequeue()
        else HttpOutcome.Response(200, Map.empty, Array.emptyByteArray)
      case _ => invalid

  private def shape(v: ujson.Obj, body: ujson.Value): ujson.Obj =
    val out = ujson.Obj("key" -> v("key"))
    if body.obj.get("returnData").exists(_.bool) then out("data") = v("data")
    if body.obj.get("returnMetadata").exists(_.bool) then
      v.value.get("metadata").foreach(m => out("metadata") = m)
    out

  private def get(index: Index, body: ujson.Value): HttpOutcome =
    body.obj.get("keys").flatMap(_.arrOpt).map(_.toVector.flatMap(_.strOpt)) match
      case Some(keys) if keys.nonEmpty && keys.size <= 100 =>
        // found vectors come back in REVERSE request order: the adapter must order them itself
        val found = keys.reverse.flatMap(index.vectors.get).map(shape(_, body))
        val sent = if duplicateNextGet then found ++ found.take(1) else found
        duplicateNextGet = false
        TestKit.json(200, ujson.Obj("vectors" -> ujson.Arr.from(sent)))
      case _ => invalid

  /** None when the filter uses a form this emulator refuses. */
  private def matches(filter: ujson.Value, meta: ujson.Obj): Option[Boolean] =
    def all(parts: Iterable[Option[Boolean]], and: Boolean): Option[Boolean] =
      val vs = parts.toVector
      if vs.isEmpty || vs.exists(_.isEmpty) then None
      else Some(if and then vs.forall(_.get) else vs.exists(_.get))
    filter.objOpt.filter(_.size == 1).map(_.head) match
      case Some(("$and", ujson.Arr(fs))) => all(fs.map(matches(_, meta)), and = true)
      case Some(("$or", ujson.Arr(fs)))  => all(fs.map(matches(_, meta)), and = false)
      case Some((field, cond: ujson.Obj)) if !field.startsWith("$") && cond.value.size == 1 =>
        val stored = meta.value.get(field)
        cond.value.head match
          case ("$eq", ujson.Str(v)) =>
            Some(stored.exists {
              case ujson.Str(s)  => s == v
              case ujson.Arr(xs) => xs.exists(_.strOpt.contains(v))
              case _             => false
            })
          case ("$in", ujson.Arr(vs)) if vs.nonEmpty =>
            stored match
              case Some(ujson.Arr(_)) => None // `$in` on a list-valued key: undocumented, refused
              case Some(ujson.Str(s)) => Some(vs.exists(_.strOpt.contains(s)))
              case _                  => Some(false)
          case ("$gte", ujson.Num(v)) => Some(stored.flatMap(_.numOpt).exists(_ >= v))
          case ("$lte", ujson.Num(v)) => Some(stored.flatMap(_.numOpt).exists(_ <= v))
          case _                      => None
      case _ => None

  private def distance(index: Index, a: Vector[Double], b: Vector[Double]): Double =
    if index.metric == "cosine" then
      val dot = a.zip(b).map(_ * _).sum
      1.0 - dot / (math.sqrt(a.map(x => x * x).sum) * math.sqrt(b.map(x => x * x).sum))
    else math.sqrt(a.zip(b).map((x, y) => (x - y) * (x - y)).sum)

  private def query(index: Index, body: ujson.Value): HttpOutcome =
    val topK = body.obj.get("topK").flatMap(_.numOpt).map(_.toInt)
    val vector = body.obj.get("queryVector").flatMap(floats)
    val filter = body.obj.get("filter")
    val offset = body.obj.get("nextToken").flatMap(_.strOpt).flatMap(_.toIntOption).getOrElse(0)
    (topK, vector) match
      case (Some(k), Some(q)) if k >= 1 && k <= 10000 && q.size == index.dimension =>
        val empty = ujson.Obj()
        val candidates = index.vectors.values.toVector.map { v =>
          val meta =
            v.value.get("metadata").flatMap(_.objOpt).map(ujson.Obj.from(_)).getOrElse(empty)
          (v, filter.fold(Option(true))(matches(_, meta)))
        }
        if filter.isDefined && (candidates
            .exists(_._2.isEmpty) || matches(filter.get, empty).isEmpty && candidates.isEmpty)
        then invalid
        else
          val ranked = candidates
            .collect { case (v, Some(true)) => (v, distance(index, q, floats(v("data")).get)) }
            .sortBy((v, d) => (d, v("key").str))
            .take(k)
          val page = ranked.slice(offset, offset + pageSize)
          val reply = ujson.Obj(
            "vectors" -> ujson.Arr.from(page.reverse.map { (v, d) =>
              val out = shape(v, body)
              if body.obj.get("returnDistance").exists(_.bool) then out("distance") = d
              out
            }),
            "distanceMetric" -> index.metric
          )
          if offset + pageSize < ranked.size then reply("nextToken") = (offset + pageSize).toString
          TestKit.json(200, reply)
      case _ => invalid
