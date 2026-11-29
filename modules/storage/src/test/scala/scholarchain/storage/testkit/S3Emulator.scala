package scholarchain.storage.testkit

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

import scala.collection.mutable

import scholarchain.core.aws.{HttpOutcome, HttpRequest, SigV4}
import scholarchain.core.id.{CodePointOrder, Hashing}

/** In-process S3 emulator (path style, `https://s3.emulator.test/<bucket>/<key>`), no socket.
  *
  * DOCUMENTED behaviour it enforces (fact sheet of 2026-11-28, section 5):
  *   - `If-None-Match: *` on PUT: 200 when the key is absent, 412 `PreconditionFailed` when
  *     present; a 409 `ConditionalRequestConflict` can be injected for a concurrent conditional
  *     write ([[conflictNextConditionalPut]]);
  *   - `x-amz-checksum-sha256` is validated against the body; a mismatch is 400 `BadDigest`;
  *   - user metadata (`x-amz-meta-*`, names + values) above 2 KB is refused;
  *   - ListObjectsV2 returns at most 1000 keys per page, in key order, with `IsTruncated` and
  *     `NextContinuationToken`.
  * ASSUMPTIONS (not on the fact sheet): the XML shapes of the listing and of error bodies, the
  * `MetadataTooLarge` code, 404 codes `NoSuchKey` / `NoSuchBucket`, HEAD returning user metadata,
  * `encoding-type=url` percent-encoding keys, the opaque continuation token.
  */
final class S3Emulator extends Emulator:
  val service = "s3"
  val endpoint: URI = URI("https://s3.emulator.test")

  private final case class Stored(
      bytes: Array[Byte],
      contentType: String,
      meta: Map[String, String]
  )
  private val buckets = mutable.Map.empty[String, mutable.Map[String, Stored]]

  /** The next conditional PUT answers 409 once, without writing. */
  var conflictNextConditionalPut = false

  /** Replies served AFTER a successful PUT has been stored (a lost acknowledgement). */
  val commitThenFail: mutable.Queue[HttpOutcome] = mutable.Queue.empty

  /** Listing pages are cut at this many keys even when `max-keys` asks for more. */
  var pageCap = 1000

  /** PREFIX-STRICT MODE (an ASSUMPTION about S3 under an `s3:ListBucket` grant conditioned on
    * `s3:prefix`; UNVERIFIED): a GET / HEAD of a MISSING key answers 403 `AccessDenied` instead of
    * 404 (the HEAD without a body). Off = the 404 service mode.
    */
  var missingKeyAnswers403 = false

  /** When set, a listing is allowed only with a `prefix` that starts with one of these (the
    * `<area prefix>runs/` patterns of the policy); any other listing is 403 `AccessDenied`.
    */
  var listablePrefixes: Option[Vector[String]] = None

  /** Every listing is 403 `AccessDenied`. */
  var denyListing = false

  /** Keys whose GET / HEAD is 403 `AccessDenied` although the object EXISTS. */
  val unreadableKeys: mutable.Set[String] = mutable.Set.empty

  def createBucket(name: String): Unit = synchronized(
    buckets.getOrElseUpdate(name, mutable.Map.empty)
  )

  /** Replaces the stored bytes without touching the metadata (integrity tests). */
  def tamper(bucket: String, key: String, bytes: Array[Byte]): Unit = synchronized {
    val b = buckets(bucket)
    b(key) = b(key).copy(bytes = bytes)
  }

  /** Stores an object that carries no ScholarChain metadata (written by something else). */
  def putForeign(bucket: String, key: String, bytes: Array[Byte]): Unit = synchronized {
    buckets(bucket)(key) = Stored(bytes, "application/octet-stream", Map.empty)
  }

  def objectCount(bucket: String): Int = synchronized(buckets.get(bucket).fold(0)(_.size))

  private def error(status: Int, code: String): HttpOutcome =
    // the message deliberately echoes a marker: an adapter must never copy it into an error
    TestKit.text(
      status,
      s"<?xml version=\"1.0\"?><Error><Code>$code</Code><Message>emulator-message ${TestKit.SentinelToken}</Message></Error>"
    )

  protected def unsigned: HttpOutcome = error(403, "AccessDenied")

  protected def handle(req: HttpRequest): HttpOutcome =
    val segments = req.uri.getRawPath.stripPrefix("/").split("/", 2).toVector
    val bucketName = segments.headOption.getOrElse("")
    val key = segments.lift(1).getOrElse("")
    buckets.get(bucketName) match
      case None         => error(404, "NoSuchBucket")
      case Some(bucket) =>
        (req.method, key.isEmpty) match
          case ("GET", true) =>
            list(bucketName, bucket, TestKit.form(Option(req.uri.getRawQuery).getOrElse("")))
          case ("PUT", false)  => put(bucket, key, req)
          case ("GET", false)  => get(bucket, key, withBody = true)
          case ("HEAD", false) => get(bucket, key, withBody = false)
          case _               => error(405, "MethodNotAllowed")

  private def put(bucket: mutable.Map[String, Stored], key: String, req: HttpRequest): HttpOutcome =
    val meta = req.headers.collect {
      case (k, v) if k.toLowerCase.startsWith("x-amz-meta-") => k.toLowerCase -> v
    }.toMap
    val metaBytes =
      meta.map((k, v) => k.stripPrefix("x-amz-meta-").length + v.getBytes(UTF_8).length).sum
    val conditional = req.header("if-none-match").contains("*")
    val checksumOk = req.header("x-amz-checksum-sha256").forall { c =>
      c == Base64.getEncoder.encodeToString(
        java.util.HexFormat.of().parseHex(Hashing.sha256Hex(req.body))
      )
    }
    if !req.header("x-amz-content-sha256").contains(Hashing.sha256Hex(req.body)) then
      error(400, "XAmzContentSHA256Mismatch")
    else if !checksumOk then error(400, "BadDigest")
    else if metaBytes > 2048 then error(400, "MetadataTooLarge")
    else if conditional && conflictNextConditionalPut then
      conflictNextConditionalPut = false
      error(409, "ConditionalRequestConflict")
    else if conditional && bucket.contains(key) then error(412, "PreconditionFailed")
    else
      bucket(key) = Stored(req.body, req.header("content-type").getOrElse(""), meta)
      if commitThenFail.nonEmpty then commitThenFail.dequeue()
      else HttpOutcome.Response(200, Map.empty, Array.emptyByteArray)

  private def get(
      bucket: mutable.Map[String, Stored],
      key: String,
      withBody: Boolean
  ): HttpOutcome =
    def denied: HttpOutcome =
      if withBody then error(403, "AccessDenied")
      else HttpOutcome.Response(403, Map.empty, Array.emptyByteArray)
    bucket.get(key) match
      case None if missingKeyAnswers403 => denied
      case None                         =>
        if withBody then error(404, "NoSuchKey")
        else HttpOutcome.Response(404, Map.empty, Array.emptyByteArray)
      case Some(_) if unreadableKeys(key) => denied
      case Some(o)                        =>
        val headers = o.meta.map((k, v) => k -> Vector(v)) ++ Map(
          "content-length" -> Vector(o.bytes.length.toString),
          "content-type" -> Vector(o.contentType)
        )
        HttpOutcome.Response(200, headers, if withBody then o.bytes else Array.emptyByteArray)

  private def escape(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  private def list(
      bucketName: String,
      bucket: mutable.Map[String, Stored],
      query: Map[String, String]
  ): HttpOutcome =
    val asked = query.getOrElse("prefix", "")
    if !query.get("list-type").contains("2") then error(400, "InvalidArgument")
    else if denyListing || listablePrefixes.exists(ps => !ps.exists(asked.startsWith)) then
      error(403, "AccessDenied")
    else
      val prefix = query.getOrElse("prefix", "")
      val maxKeys = math.min(
        pageCap,
        math.min(1000, query.get("max-keys").flatMap(_.toIntOption).getOrElse(1000))
      )
      val after =
        query.get("continuation-token").map(t => new String(Base64.getDecoder.decode(t), UTF_8))
      val all = bucket.keys.toVector
        .filter(_.startsWith(prefix))
        .sorted(using CodePointOrder.ordering)
        .filter(k => after.forall(a => CodePointOrder.compare(k, a) > 0))
      val page = all.take(maxKeys)
      val truncated = all.size > maxKeys
      val encode: String => String =
        if query.get("encoding-type").contains("url") then SigV4.uriEncode(_, keepSlash = true)
        else identity
      val contents = page.map { k =>
        s"<Contents><Key>${escape(encode(k))}</Key><Size>${bucket(k).bytes.length}</Size>" +
          "<ETag>&quot;emulator-etag&quot;</ETag></Contents>"
      }.mkString
      val next =
        if truncated then
          val token = Base64.getEncoder.encodeToString(page.last.getBytes(UTF_8))
          s"<NextContinuationToken>$token</NextContinuationToken>"
        else ""
      TestKit.text(
        200,
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
          "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
          s"<Name>$bucketName</Name><Prefix>${escape(prefix)}</Prefix><KeyCount>${page.size}</KeyCount>" +
          s"<MaxKeys>$maxKeys</MaxKeys><IsTruncated>$truncated</IsTruncated>$contents$next" +
          "</ListBucketResult>"
      )
