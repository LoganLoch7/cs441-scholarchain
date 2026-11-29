package scholarchain.core.aws

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.time.{Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.{HexFormat, Locale}

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import scholarchain.core.id.Hashing

/** AWS Signature Version 4 (header form) with JDK crypto only (HMAC-SHA256, SHA-256). Pure and
  * deterministic: the same request, credentials, region, service and instant give the same bytes.
  *
  * Canonical URI:
  *   - default (every service except S3): each segment of the already percent-encoded raw path is
  *     encoded once more ("double encoding"), as the AWS SDKs do; `/model/a%3Ab` signs as
  *     `/model/a%253Ab`;
  *   - `s3Mode`: the decoded path is encoded once with `/` kept, and `x-amz-content-sha256` (the
  *     hex SHA-256 of the body, unless the caller already set it, for example `UNSIGNED-PAYLOAD`)
  *     is added and signed; its value is the payload hash of the canonical request.
  *
  * Canonical query: every `name=value` pair of the raw query is percent-decoded (`+` stays a
  * literal plus), RFC 3986-encoded and sorted. Headers: names lower-cased, values trimmed with
  * inner whitespace runs collapsed, repeated names joined by `,`, sorted by name. `host` is
  * `host[:port]`, with a default port (443 for https, 80 for http) removed from the URI first so
  * that the JDK sends exactly the signed value (Neptune's `:8182` is kept). `content-length`,
  * `connection`, `expect` and `upgrade` are dropped (the JDK client sets them and they are not
  * signed). An existing `authorization`, `x-amz-date`, `x-amz-security-token` or `host` is
  * replaced, so re-signing is idempotent. Session credentials add `x-amz-security-token`.
  *
  * SECRET HANDLING. The secret access key is used only to derive the signing key and is never part
  * of any returned string. The SESSION TOKEN and the access key id, however, are necessarily part
  * of the signed request (`x-amz-security-token`, `authorization`) and of the canonical request
  * text; [[SigV4.Signed]] is therefore a plain class with a redacted `toString`, and
  * [[HttpRequest.toString]] redacts both headers.
  *
  * Verified against the published AWS SigV4 test-suite vectors and the S3 / IAM documentation
  * examples (test resource directory `aws/sigv4`).
  */
object SigV4:
  val Algorithm = "AWS4-HMAC-SHA256"
  private val AmzDate =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
  private val ShortDate = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
  private val Dropped = Set("content-length", "connection", "expect", "upgrade")
  private val Replaced =
    Set("authorization", "x-amz-date", "x-amz-security-token", "host")
  private val ScopePart = "[a-z0-9][a-z0-9-]{0,62}".r
  val ContentSha256 = "x-amz-content-sha256"

  /** The signed request plus the intermediate strings (tests and diagnostics). `canonicalRequest`
    * contains the session token when session credentials were used, and `request` carries the
    * `authorization` header: neither may be logged. `toString` prints none of them.
    */
  final class Signed(
      val request: HttpRequest,
      val canonicalRequest: String,
      val stringToSign: String,
      val signature: String
  ):
    override def toString: String = "SigV4.Signed(<redacted>)"

  /** Left unless `region` and `service` are scope labels (`[a-z0-9][a-z0-9-]{0,62}`), so neither
    * can inject into the credential scope or a header. The values are configuration, not secrets.
    */
  def checkScope(region: String, service: String): Either[String, Unit] =
    if !ScopePart.matches(region) then Left("SigV4 region is not a scope label")
    else if !ScopePart.matches(service) then Left("SigV4 service is not a scope label")
    else Right(())

  /** Signs `req`. Throws `IllegalArgumentException` (with a fixed, value-free message) when
    * [[checkScope]] fails; validate region and service once when an adapter is built.
    */
  def sign(
      req: HttpRequest,
      creds: AwsCredentials,
      region: String,
      service: String,
      at: Instant,
      s3Mode: Boolean = false
  ): HttpRequest = signDetailed(req, creds, region, service, at, s3Mode).request

  def signDetailed(
      req: HttpRequest,
      creds: AwsCredentials,
      region: String,
      service: String,
      at: Instant,
      s3Mode: Boolean = false
  ): Signed =
    checkScope(region, service).left.foreach(e => throw IllegalArgumentException(e))
    val uri = withoutDefaultPort(req.uri)
    val xAmzDate = AmzDate.format(at)
    val date = ShortDate.format(at)
    val kept = req.headers.filterNot { (k, _) =>
      val lk = k.toLowerCase(Locale.ROOT)
      Dropped(lk) || Replaced(lk)
    }
    val contentHash =
      if s3Mode && !kept.exists(_._1.equalsIgnoreCase(ContentSha256)) then
        Vector(ContentSha256 -> Hashing.sha256Hex(req.body))
      else Vector.empty
    val added = Vector("x-amz-date" -> xAmzDate) ++
      creds.sessionToken.map("x-amz-security-token" -> _).toVector ++ contentHash
    val signedInput = (kept ++ added) :+ ("host" -> hostHeader(uri))
    val payloadHash =
      if s3Mode then
        signedInput.collectFirst { case (k, v) if k.equalsIgnoreCase(ContentSha256) => v.trim }.get
      else Hashing.sha256Hex(req.body)
    val (canonicalRequest, signedHeaders) =
      canonical(req.method, uri, signedInput, payloadHash, singleEncodePath = s3Mode)
    val scope = s"$date/$region/$service/aws4_request"
    val (stringToSign, signature) =
      signatureOf(canonicalRequest, creds.secretAccessKey, at, region, service)
    val auth = s"$Algorithm Credential=${creds.accessKeyId}/$scope, " +
      s"SignedHeaders=$signedHeaders, Signature=$signature"
    Signed(
      HttpRequest(req.method, uri, signedInput :+ ("authorization" -> auth), req.body),
      canonicalRequest,
      stringToSign,
      signature
    )

  /** The string to sign and the hex signature of a canonical request. */
  def signatureOf(
      canonicalRequest: String,
      secretAccessKey: String,
      at: Instant,
      region: String,
      service: String
  ): (String, String) =
    val date = ShortDate.format(at)
    val stringToSign = Vector(
      Algorithm,
      AmzDate.format(at),
      s"$date/$region/$service/aws4_request",
      Hashing.sha256Hex(canonicalRequest.getBytes(UTF_8))
    ).mkString("\n")
    (stringToSign, hex(hmac(signingKey(secretAccessKey, date, region, service), stringToSign)))

  /** The `x-amz-date` value of an instant (`yyyyMMdd'T'HHmmss'Z'`, UTC). */
  def amzDate(at: Instant): String = AmzDate.format(at)

  /** The canonical request and the signed-header list for already complete headers (the headers
    * must include `host` and `x-amz-date`). Exposed for the AWS test-suite vectors.
    */
  def canonical(
      method: String,
      uri: URI,
      headers: Vector[(String, String)],
      payloadHash: String,
      singleEncodePath: Boolean
  ): (String, String) =
    val normalised = headers.map((k, v) => k.toLowerCase(Locale.ROOT).trim -> collapse(v))
    val grouped = normalised.groupMap(_._1)(_._2).toVector.sortBy(_._1)
    val canonicalHeaders = grouped.map((k, vs) => s"$k:${vs.mkString(",")}\n").mkString
    val signedHeaders = grouped.map(_._1).mkString(";")
    val request = Vector(
      method,
      canonicalUri(uri, singleEncodePath),
      canonicalQuery(uri),
      canonicalHeaders,
      signedHeaders,
      payloadHash
    ).mkString("\n")
    (request, signedHeaders)

  def canonicalUri(u: URI, singleEncodePath: Boolean): String =
    val p = Option(u.getRawPath).filter(_.nonEmpty).getOrElse("/")
    if singleEncodePath then uriEncode(percentDecode(p), keepSlash = true)
    else p.split("/", -1).map(uriEncode(_)).mkString("/")

  def canonicalQuery(u: URI): String =
    Option(u.getRawQuery)
      .filter(_.nonEmpty)
      .toVector
      .flatMap(_.split("&").toVector)
      .filter(_.nonEmpty)
      .map { kv =>
        val i = kv.indexOf('=')
        val (k, v) = if i < 0 then (kv, "") else (kv.substring(0, i), kv.substring(i + 1))
        (uriEncode(percentDecode(k)), uriEncode(percentDecode(v)))
      }
      .sorted
      .map((k, v) => s"$k=$v")
      .mkString("&")

  /** `host[:port]` of the URI (after [[withoutDefaultPort]]). */
  def hostHeader(u: URI): String =
    if u.getPort == -1 then u.getHost else s"${u.getHost}:${u.getPort}"

  /** The URI without an explicit default port (443 for https, 80 for http); raw parts kept. */
  def withoutDefaultPort(u: URI): URI =
    val scheme = Option(u.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
    val default = (scheme == "https" && u.getPort == 443) || (scheme == "http" && u.getPort == 80)
    if !default then u
    else
      val path = Option(u.getRawPath).getOrElse("")
      val query = Option(u.getRawQuery).fold("")("?" + _)
      URI(s"${u.getScheme}://${u.getHost}$path$query")

  def hmac(key: Array[Byte], data: String): Array[Byte] =
    val m = Mac.getInstance("HmacSHA256")
    m.init(SecretKeySpec(key, "HmacSHA256"))
    m.doFinal(data.getBytes(UTF_8))

  def hex(b: Array[Byte]): String = HexFormat.of().formatHex(b)

  def signingKey(secret: String, date: String, region: String, service: String): Array[Byte] =
    val kDate = hmac(("AWS4" + secret).getBytes(UTF_8), date)
    val kRegion = hmac(kDate, region)
    val kService = hmac(kRegion, service)
    hmac(kService, "aws4_request")

  /** RFC 3986 percent-encoding of every UTF-8 byte except the unreserved `A-Z a-z 0-9 - _ . ~` (and
    * `/` when `keepSlash`), upper-case hex.
    */
  def uriEncode(s: String, keepSlash: Boolean = false): String =
    val sb = StringBuilder()
    s.getBytes(UTF_8).foreach { b =>
      val c = (b & 0xff).toChar
      if (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
        c == '-' || c == '_' || c == '.' || c == '~' || (keepSlash && c == '/')
      then sb += c
      else sb ++= f"%%${b & 0xff}%02X"
    }
    sb.toString

  /** Decodes `%XX` escapes to UTF-8 bytes; everything else (including `+`) is kept literally. A
    * malformed escape is kept as the literal characters.
    */
  def percentDecode(s: String): String =
    val out = ByteArrayOutputStream()
    val bytes = s.getBytes(UTF_8)
    var i = 0
    def hexValue(b: Byte): Int = Character.digit(b.toChar, 16)
    while i < bytes.length do
      val b = bytes(i)
      if b == '%'.toByte && i + 2 < bytes.length &&
        hexValue(bytes(i + 1)) >= 0 && hexValue(bytes(i + 2)) >= 0
      then
        out.write(hexValue(bytes(i + 1)) * 16 + hexValue(bytes(i + 2)))
        i += 3
      else
        out.write(b.toInt)
        i += 1
    new String(out.toByteArray, UTF_8)

  private def collapse(v: String): String = v.trim.replaceAll("\\s+", " ")
