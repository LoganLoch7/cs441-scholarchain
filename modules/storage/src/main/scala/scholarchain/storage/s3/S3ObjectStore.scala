package scholarchain.storage.s3

import java.io.ByteArrayInputStream
import java.net.URI
import java.util.{Base64, HexFormat, Locale}
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

import scala.util.control.NonFatal

import org.w3c.dom.{Element, Node}

import scholarchain.core.aws.{AwsErrors, HttpRequest, SigV4}
import scholarchain.core.id.Hashing
import scholarchain.core.port.{
  ObjectKey,
  ObjectPage,
  ObjectRef,
  ObjectStore,
  PortError,
  PutMode,
  WriteOutcome
}
import scholarchain.storage.aws.{AwsHttp, ProviderErrors, Retry}

/** Where S3 requests go.
  *
  *   - Default: virtual-hosted style `https://<bucket>.s3.<region>.amazonaws.com/<key>`; a bucket
  *     name containing `.` uses path style `https://s3.<region>.amazonaws.com/<bucket>/<key>` (a
  *     dotted bucket does not match the `*.s3` TLS wildcard certificate). UNVERIFIED: the host
  *     forms are not on the fact sheet.
  *   - `endpointOverride` (`https://host[:port]`; an emulator or a VPC interface endpoint): always
  *     path style. Endpoints come from configuration or injection, never from literals in callers.
  */
final case class S3Endpoints(region: String, endpointOverride: Option[URI] = None):
  private def base(bucket: String): String = endpointOverride match
    case Some(b) => s"${b.getScheme}://${b.getRawAuthority}/$bucket"
    case None    =>
      if bucket.contains('.') then s"https://s3.$region.amazonaws.com/$bucket"
      else s"https://$bucket.s3.$region.amazonaws.com"

  /** The object URI. An [[ObjectKey]] needs no escaping (its grammar is `[A-Za-z0-9/._-]`). */
  def objectUri(key: ObjectKey): URI = URI(s"${base(key.bucket)}/${key.key}")

  /** The bucket root with a raw query (ListObjectsV2). */
  def bucketUri(bucket: String, rawQuery: String): URI = URI(s"${base(bucket)}/?$rawQuery")

/** [[ObjectStore]] over the S3 REST API (SigV4 service `s3`, `s3Mode` signing: single-encoded path
  * and a signed `x-amz-content-sha256`).
  *
  * WRITES
  *   - Every PUT carries `x-amz-checksum-sha256` (base64 of the SHA-256; S3 validates the payload
  *     and rejects a mismatch with `BadDigest`, FACT-SHEET section 5; the base64 form is shown in
  *     samples only) and the user metadata `x-amz-meta-sha256` (lowercase hex; 64 bytes of the 2 KB
  *     user-metadata allowance, FACT-SHEET section 5), which HEAD reports as `ObjectRef.sha256Hex`.
  *   - `CreateOnly` sends `If-None-Match: *` (FACT-SHEET section 5): 200 when the key is absent;
  *     **412** when it exists, and the adapter then compares the existing object's SHA-256 (its
  *     metadata, or its bytes when it has none and the size matches) and answers
  *     `AlreadyPresentSameContent` or `ConflictDifferentContent`, never overwriting; **409** on a
  *     concurrent conditional write, which is retried (the repeat then sees 200 or 412).
  *   - `Overwrite` is a plain PUT (mutable pointers only); repeating it is idempotent.
  *
  * ABSENT: A 404, OR A 403 THAT AN AUTHORIZED LISTING CONFIRMS. The documented service rule: "If
  * you have the s3:ListBucket permission on the bucket, Amazon S3 returns an HTTP status code 404
  * Not Found error"; without it, 403. Which of the two a grant CONDITIONED ON `s3:prefix` gives for
  * a GET / HEAD (which carries no prefix) is UNVERIFIED until a live run (`S3LiveIT` reports what
  * it saw). The policy stays prefix-strict (least privilege), and this adapter works with BOTH
  * answers without ever taking an arbitrary AccessDenied for "absent":
  *   - 404 (not `NoSuchBucket`): absent;
  *   - a GET answered 403 with the error code `AccessDenied`, or a HEAD answered 403 (a HEAD reply
  *     has no body, so any 403): ONE ListObjectsV2 with `prefix` = the EXACT key, `max-keys=1` and
  *     no delimiter (allowed by a policy that grants listing under `<area prefix>runs/`). Such a
  *     listing also returns keys that merely START with the probed key; keys come back in ascending
  *     UTF-8 order and the exact key is the smallest of them, so the one returned key is compared
  *     for EQUALITY. The answer is "absent" ONLY when the listing SUCCEEDS and that key is not the
  *     exact key (or nothing is listed);
  *   - the listing denied, failed or unparseable, or the exact key PRESENT (the object exists but
  *     may not be read): the ORIGINAL `AccessDenied` is returned, unchanged;
  *   - a GET 403 with any other code (bad signature, expired token, ...) is never probed.
  * A race (the object created between the two requests) can only turn "absent" into `AccessDenied`,
  * never the reverse, and nothing in this module deletes. Callers that probe for an object before
  * creating it (the loader's run manifest, read-back, closed-run check and submission journal)
  * therefore work under both answers and still FAIL CLOSED on a real denial.
  * [[missingObjectAnswers]] counts which answers were seen.
  *
  * READS. GET is bounded by `maxBytes`: a larger `Content-Length`, a larger body, or the transport
  * refusing the body size, are all `Rejected("TOO_LARGE")`. Bytes that do not match the object's
  * `x-amz-meta-sha256` are `Malformed`. Listing is ListObjectsV2 (at most 1000 keys per page,
  * FACT-SHEET section 5) with `encoding-type=url`, parsed by a hardened XML parser (no DOCTYPE, no
  * external entities, secure processing); a listed key outside the [[ObjectKey]] grammar fails the
  * page (`Malformed`), it is never silently skipped.
  */
final class S3ObjectStore(http: AwsHttp, endpoints: S3Endpoints, retry: Retry) extends ObjectStore:
  import S3ObjectStore.*

  private val dep = "s3"

  def put(
      key: ObjectKey,
      bytes: Array[Byte],
      contentType: String,
      mode: PutMode
  ): Either[PortError, WriteOutcome] =
    checkContentType(contentType).flatMap { _ =>
      val sha = Hashing.sha256Hex(bytes)
      val base = Vector(
        "content-type" -> contentType,
        MetaSha256 -> sha,
        ChecksumSha256 -> Base64.getEncoder.encodeToString(HexFormat.of().parseHex(sha))
      )
      val headers = mode match
        case PutMode.CreateOnly => base :+ ("if-none-match" -> "*")
        case PutMode.Overwrite  => base
      val req = HttpRequest("PUT", endpoints.objectUri(key), headers, bytes)
      // Right(None) = the key exists (412): not an error, and never retried.
      val sent: Either[PortError, Option[WriteOutcome]] = retry.timed()(cap =>
        http.send(req, cap).flatMap { r =>
          if r.status == 200 then Right(Some(WriteOutcome.Created))
          else if r.status == 412 && mode == PutMode.CreateOnly then Right(None)
          else if r.status == 409 then Left(PortError.Unavailable(dep, "HTTP 409 conflict"))
          else Left(ProviderErrors.xmlError(dep, r))
        }
      )
      sent.flatMap {
        case Some(outcome) => Right(outcome)
        case None          => compareExisting(key, sha, bytes.length.toLong)
      }
    }

  private def compareExisting(
      key: ObjectKey,
      sha: String,
      size: Long
  ): Either[PortError, WriteOutcome] =
    head(key).flatMap {
      case None =>
        Left(PortError.ConditionFailed("s3 object reported existing but is absent"))
      case Some(ref) =>
        val existing: Either[PortError, String] = ref.sha256Hex match
          case Some(h)                       => Right(h)
          case None if ref.sizeBytes != size => Right(s"size:${ref.sizeBytes}")
          case None                          =>
            get(key, size).flatMap {
              case Some(b) => Right(Hashing.sha256Hex(b))
              case None    => Left(PortError.ConditionFailed("s3 object vanished"))
            }
        existing.map(S3ObjectStore.decideCreate(_, sha))
    }

  private val absent404 = AtomicInteger()
  private val absent403Listed = AtomicInteger()
  private val denied403 = AtomicInteger()

  /** How missing or denied objects were answered so far (observability; `S3LiveIT` prints it). */
  def missingObjectAnswers: MissingObjectAnswers =
    MissingObjectAnswers(absent404.get(), absent403Listed.get(), denied403.get())

  /** The answer to a 403 on `target`: absent ONLY when one authorized listing of the exact key
    * succeeds and does not return that key (class comment); otherwise `denied`, the error of the
    * 403 itself, unchanged.
    */
  private def absentOrDenied[A](
      target: ObjectKey,
      denied: PortError
  ): Either[PortError, Option[A]] =
    listing(target.bucket, target.key, 1, None) match
      // EQUALITY, not prefix: a longer sibling key that merely starts with the probed key is not it
      case Right(page) if !page.refs.exists(_.key.key == target.key) =>
        absent403Listed.incrementAndGet()
        Right(None)
      case _ =>
        denied403.incrementAndGet()
        Left(denied)

  def get(key: ObjectKey, maxBytes: Long): Either[PortError, Option[Array[Byte]]] =
    if maxBytes < 0 then Left(PortError.Rejected("LIMIT_OUT_OF_RANGE", "maxBytes is negative"))
    else
      val req = HttpRequest.get(endpoints.objectUri(key))
      // an inner Left is a 403 AccessDenied that the listing has to confirm or keep
      val sent: Either[PortError, Either[PortError, Option[Array[Byte]]]] = retry.timed()(cap =>
        http.send(req, cap).flatMap { r =>
          // a missing BUCKET is an error, not an absent object (UNVERIFIED code name `NoSuchBucket`;
          // a HEAD reply has no body, so `head` cannot make this distinction)
          if r.status == 404 && AwsErrors.xmlErrorCode(r.body).contains(NoSuchBucket) then
            Left(PortError.NotFound("s3 bucket"))
          else if r.status == 404 then
            absent404.incrementAndGet()
            Right(Right(None))
          else if r.status == 403 && AwsErrors.xmlErrorCode(r.body).contains(AccessDeniedCode) then
            Right(Left(ProviderErrors.xmlError(dep, r)))
          else if r.status != 200 then Left(ProviderErrors.xmlError(dep, r))
          else
            val declared = r.header("content-length").flatMap(_.trim.toLongOption)
            if declared.exists(_ > maxBytes) || r.body.length.toLong > maxBytes then
              Left(tooLarge(maxBytes))
            else
              r.header(MetaSha256).map(normalHash) match
                case Some(h) if h != Hashing.sha256Hex(r.body) =>
                  Left(PortError.Malformed("s3 object bytes do not match their sha256 metadata"))
                case _ => Right(Right(Some(r.body)))
        }
      )
      sent.flatMap {
        case Right(found) => Right(found)
        case Left(denied) => absentOrDenied(key, denied)
      }

  def head(key: ObjectKey): Either[PortError, Option[ObjectRef]] =
    val req = HttpRequest("HEAD", endpoints.objectUri(key), Vector.empty, Array.emptyByteArray)
    val sent: Either[PortError, Either[PortError, Option[ObjectRef]]] = retry.timed()(cap =>
      http.send(req, cap).flatMap { r =>
        if r.status == 404 then
          absent404.incrementAndGet()
          Right(Right(None))
        // a HEAD reply has no body: any 403 is probed (under bad credentials the listing fails too)
        else if r.status == 403 then Right(Left(ProviderErrors.xmlError(dep, r)))
        else if r.status != 200 then Left(ProviderErrors.xmlError(dep, r))
        else
          r.header("content-length").flatMap(_.trim.toLongOption).filter(_ >= 0) match
            case None       => Left(PortError.Malformed("s3 HEAD reply has no Content-Length"))
            case Some(size) =>
              val sha = r.header(MetaSha256).map(normalHash)
              if sha.exists(h => !Hashing.isHex64(h)) then
                Left(PortError.Malformed("s3 object has a malformed sha256 metadata value"))
              else Right(Right(Some(ObjectRef(key, size, sha))))
      }
    )
    sent.flatMap {
      case Right(found) => Right(found)
      case Left(denied) => absentOrDenied(key, denied)
    }

  def list(
      bucket: String,
      prefix: String,
      limit: Int,
      continuation: Option[String]
  ): Either[PortError, ObjectPage] =
    checkList(bucket, prefix, limit, continuation).flatMap(_ =>
      listing(bucket, prefix, limit, continuation)
    )

  /** One ListObjectsV2 request (no delimiter) for an ALREADY CHECKED bucket and prefix. The port's
    * `list` takes a directory prefix (empty or ending with `/`); the exact-key probe of
    * `absentOrDenied` passes a whole valid object key, which is why it comes here directly.
    */
  private def listing(
      bucket: String,
      prefix: String,
      limit: Int,
      continuation: Option[String]
  ): Either[PortError, ObjectPage] =
    val params = Vector(
      "list-type" -> "2",
      "encoding-type" -> "url",
      "max-keys" -> limit.toString,
      "prefix" -> prefix
    ) ++ continuation.map("continuation-token" -> _).toVector
    val query = params.map((k, v) => s"$k=${SigV4.uriEncode(v)}").mkString("&")
    val req = HttpRequest.get(endpoints.bucketUri(bucket, query))
    retry.timed()(cap =>
      http.send(req, cap).flatMap { r =>
        if r.status != 200 then Left(ProviderErrors.xmlError(dep, r))
        else parseListing(bucket, r.body, prefix)
      }
    )

  /** Reachability of one location (readiness probe): a one-key listing UNDER `prefix`. The prefix
    * is explicit because an IAM policy may allow `s3:ListBucket` only with a prefix condition (the
    * Phase 7 policy allows it under `<area prefix>runs/`); a probe with an empty prefix would then
    * be denied although the store is reachable.
    */
  def ping(bucket: String, prefix: String): Either[PortError, Unit] =
    list(bucket, prefix, 1, None).map(_ => ())

/** Counters of [[S3ObjectStore.missingObjectAnswers]]: keys reported absent by a 404, keys reported
  * absent by a 403 that an authorized listing confirmed, and 403 answers kept as `AccessDenied`.
  */
final case class MissingObjectAnswers(absentBy404: Int, absentBy403AndListing: Int, denied403: Int)

object S3ObjectStore:
  /** User metadata header holding the lowercase hex SHA-256 of the object bytes. */
  val MetaSha256 = "x-amz-meta-sha256"
  val ChecksumSha256 = "x-amz-checksum-sha256"
  val NoSuchBucket = "NoSuchBucket"

  /** The S3 error code of a denied request: the only GET 403 that is probed by a listing. */
  val AccessDeniedCode = "AccessDenied"

  /** ListObjectsV2 page bound (FACT-SHEET section 5) = the port's list bound. */
  val MaxListKeys = 1000
  val MaxContentTypeLength = 256
  val MaxContinuationLength = 4096

  /** Hash comparison form: trimmed, lower case. */
  def normalHash(h: String): String = h.trim.toLowerCase(Locale.ROOT)

  /** THE create-only decision over an existing object, shared with the in-memory fake. */
  def decideCreate(existingHash: String, newSha256Hex: String): WriteOutcome =
    if normalHash(existingHash) == normalHash(newSha256Hex) then
      WriteOutcome.AlreadyPresentSameContent
    else WriteOutcome.ConflictDifferentContent(existingHash)

  def checkContentType(contentType: String): Either[PortError, String] =
    if contentType.isEmpty || contentType.length > MaxContentTypeLength ||
      contentType.exists(c => c < ' ' || c > '~')
    then
      Left(
        PortError.Rejected(
          "BAD_CONTENT_TYPE",
          s"content type must be 1..$MaxContentTypeLength printable ASCII characters"
        )
      )
    else Right(contentType)

  def checkContinuation(token: Option[String]): Either[PortError, Unit] =
    if token.forall(t => t.nonEmpty && t.length <= MaxContinuationLength && !t.exists(_.isControl))
    then Right(())
    else Left(invalidList("the continuation token is empty, too long or has control characters"))

  private def invalidList(detail: String): PortError =
    PortError.Rejected("INVALID_LIST_REQUEST", detail)

  /** The checks of one `list` call, shared with the in-memory fake: a valid bucket, a valid key
    * prefix, `limit` within 1..[[MaxListKeys]] and a usable continuation token.
    */
  def checkList(
      bucket: String,
      prefix: String,
      limit: Int,
      continuation: Option[String]
  ): Either[PortError, Unit] =
    for
      _ <- ObjectKey.checkBucket(bucket).left.map(invalidList)
      _ <- ObjectKey.checkPrefix(prefix).left.map(invalidList)
      _ <- PortError.requireLimit(limit, MaxListKeys)
      _ <- checkContinuation(continuation)
    yield ()

  /** `Rejected("TOO_LARGE")` of a bounded get (shared with the in-memory fake). */
  def tooLarge(maxBytes: Long): PortError =
    PortError.Rejected("TOO_LARGE", s"object is larger than $maxBytes bytes")

  /** A hardened DOM parser: a DOCTYPE is refused outright (so no internal or external entity can be
    * declared), external entities and XInclude are off, secure processing is on.
    */
  private[s3] def parseXml(bytes: Array[Byte]): Either[String, Element] =
    try
      val f = DocumentBuilderFactory.newInstance()
      f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      f.setFeature("http://xml.org/sax/features/external-general-entities", false)
      f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
      f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
      f.setXIncludeAware(false)
      f.setExpandEntityReferences(false)
      f.setNamespaceAware(true)
      val builder = f.newDocumentBuilder()
      // no parser diagnostics on stderr: a diagnostic could quote the document
      builder.setErrorHandler(null)
      Right(builder.parse(ByteArrayInputStream(bytes)).getDocumentElement)
    catch case NonFatal(e) => Left(s"unparseable XML (${e.getClass.getSimpleName})")

  private def children(e: Element, name: String): Vector[Element] =
    val nodes = e.getChildNodes
    (0 until nodes.getLength).toVector.map(nodes.item).collect {
      case c: Element if c.getNodeType == Node.ELEMENT_NODE && c.getLocalName == name => c
    }

  private def text(e: Element, name: String): Option[String] =
    children(e, name).headOption.map(_.getTextContent)

  /** Parses a ListObjectsV2 result (keys URL-encoded by `encoding-type=url`) of a listing under
    * `prefix`. A key that does not start with the requested prefix is `Malformed` (the reply does
    * not answer the request). OPERATIONAL RULE: ONE listed key outside the [[ObjectKey]] grammar
    * fails the WHOLE page, and with it every listing of that prefix, until the object is removed or
    * renamed by a human; nothing is skipped silently. Prefixes this module lists must therefore
    * hold only objects written through this adapter (whose keys follow the grammar).
    */
  def parseListing(
      bucket: String,
      body: Array[Byte],
      prefix: String = ""
  ): Either[PortError, ObjectPage] =
    parseXml(body).left.map(e => PortError.Malformed(s"s3 listing: $e")).flatMap { root =>
      if root.getLocalName != "ListBucketResult" then
        Left(PortError.Malformed("s3 listing: root element is not ListBucketResult"))
      else
        val refs = children(root, "Contents").map { c =>
          val key = text(c, "Key").map(SigV4.percentDecode)
          val size = text(c, "Size").flatMap(_.trim.toLongOption)
          (key, size) match
            case (Some(k), Some(s)) if s >= 0 => ObjectKey.of(bucket, k).map(ObjectRef(_, s, None))
            case _                            => Left("entry without Key or Size")
        }
        val bad = refs.count(_.isLeft)
        val truncated = text(root, "IsTruncated").map(_.trim).contains("true")
        val next = text(root, "NextContinuationToken").map(_.trim).filter(_.nonEmpty)
        val foreign = refs.count(_.exists(r => !r.key.key.startsWith(prefix)))
        if bad > 0 then
          Left(PortError.Malformed(s"s3 listing: $bad entries are outside the ObjectKey grammar"))
        else if foreign > 0 then
          Left(PortError.Malformed(s"s3 listing: $foreign keys are outside the requested prefix"))
        else if truncated && next.isEmpty then
          Left(PortError.Malformed("s3 listing: truncated without NextContinuationToken"))
        else if next.exists(t => checkContinuation(Some(t)).isLeft) then
          Left(PortError.Malformed("s3 listing: unusable NextContinuationToken"))
        else
          Right(ObjectPage(refs.collect { case Right(r) => r }, if truncated then next else None))
    }
