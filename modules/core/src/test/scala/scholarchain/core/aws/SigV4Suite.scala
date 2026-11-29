package scholarchain.core.aws

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.time.{Instant, LocalDateTime, ZoneOffset}
import java.time.format.DateTimeFormatter

import scala.io.Source

import scholarchain.core.id.Hashing

/** SigV4 against the published AWS known-answer vectors (test resource
  * `aws/sigv4/aws-sigv4-vectors.json`, each vector citing its source). The vectors use the AWS
  * DOCUMENTATION EXAMPLE credentials, which are public and not secrets. Before they were copied
  * into this module every expected signature was re-derived with the independent Python reference
  * in the same directory (`reference_sigv4.py`, standard library only).
  */
class SigV4Suite extends munit.FunSuite:
  import SigV4Suite.*

  private val vectors = ujson.read(resource("aws/sigv4/aws-sigv4-vectors.json"))

  private def credentials(set: String): AwsCredentials =
    val c = vectors("credentialSets")(set).obj
    CredentialsSuite.fakeCredentials(
      c("accessKeyId").str,
      c("secretAccessKey").str,
      c.get("sessionToken").map(_.str),
      None
    )

  test("the vector file holds the 13 signed and 2 canonical-only vectors this suite checks"):
    assertEquals(vectors("signed").arr.size, 13)
    assertEquals(vectors("canonicalOnly").arr.size, 2)

  for v <- vectors("signed").arr do
    test(s"published vector: ${v("name").str} (${v("source").str})"):
      val headers = v("headers").arr.toVector.map(h => h(0).str -> h(1).str)
      val req = HttpRequest(v("method").str, URI(v("url").str), headers, bytes(v("body").str))
      val signed = SigV4.signDetailed(
        req,
        credentials(v("credentials").str),
        v("region").str,
        v("service").str,
        instant(v("amzDate").str),
        s3Mode = v("s3Mode").bool
      )
      val expected = v("expectedSignature").str
      assertEquals(signed.signature, expected)
      assert(signed.request.header("authorization").exists(_.endsWith(s"Signature=$expected")))

  for v <- vectors("canonicalOnly").arr do
    test(s"published vector (canonical URI, single encoding): ${v("name").str}"):
      val uri = URI("https://example.amazonaws.com" + v("rawPath").str)
      val at = instant("20150830T123600Z")
      val headers =
        Vector("host" -> "example.amazonaws.com", "x-amz-date" -> SigV4.amzDate(at))
      val (canonical, signedHeaders) =
        SigV4.canonical("GET", uri, headers, EmptySha256, singleEncodePath = true)
      assertEquals(canonical.split("\n", -1)(1), v("expectedCanonicalUri").str)
      assertEquals(signedHeaders, "host;x-amz-date")
      val (_, signature) =
        val secret = credentials("suite").secretAccessKey
        SigV4.signatureOf(canonical, secret, at, "us-east-1", "service")
      assertEquals(signature, v("expectedSignature").str)

  test("get-vanilla: exact canonical request, string-to-sign scope and authorization header"):
    val req = HttpRequest.get(URI("https://example.amazonaws.com/"))
    val s = SigV4.signDetailed(
      req,
      credentials("suite"),
      "us-east-1",
      "service",
      instant("20150830T123600Z")
    )
    assertEquals(
      s.canonicalRequest,
      Vector(
        "GET",
        "/",
        "",
        "host:example.amazonaws.com",
        "x-amz-date:20150830T123600Z",
        "",
        "host;x-amz-date",
        EmptySha256
      ).mkString("\n")
    )
    assertEquals(
      s.stringToSign.split("\n").take(3).toVector,
      Vector("AWS4-HMAC-SHA256", "20150830T123600Z", "20150830/us-east-1/service/aws4_request")
    )
    assertEquals(
      s.request.header("authorization"),
      Some(
        "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, " +
          "SignedHeaders=host;x-amz-date, " +
          "Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31"
      )
    )

  test("non-S3 paths are double encoded; S3 paths are encoded once"):
    val u = URI("https://example.amazonaws.com/model/a%3Ab/x%20y")
    assertEquals(SigV4.canonicalUri(u, singleEncodePath = false), "/model/a%253Ab/x%2520y")
    assertEquals(SigV4.canonicalUri(u, singleEncodePath = true), "/model/a%3Ab/x%20y")
    assertEquals(SigV4.canonicalUri(URI("https://h"), singleEncodePath = false), "/")

  test("query canonicalisation: decode, RFC 3986 encode, sort; '+' is a literal plus"):
    val u = URI("https://h/?b=2&a=x%2Fy&a=1&c&d=a+b")
    assertEquals(SigV4.canonicalQuery(u), "a=1&a=x%2Fy&b=2&c=&d=a%2Bb")

  test("an explicit default port is removed from the URI and host; :8182 is kept"):
    val req = HttpRequest.get(URI("https://example.amazonaws.com:443/p?q=1"))
    val s = SigV4.signDetailed(req, credentials("suite"), "us-east-1", "service", fixedAt)
    assertEquals(s.request.uri.toString, "https://example.amazonaws.com/p?q=1")
    assertEquals(s.request.header("host"), Some("example.amazonaws.com"))
    val n = HttpRequest.get(URI("https://neptune.invalid:8182/status"))
    val ns = SigV4.signDetailed(n, credentials("suite"), "us-east-1", "neptune-db", fixedAt)
    assertEquals(ns.request.header("host"), Some("neptune.invalid:8182"))

  test("re-signing replaces date, token, host and authorization (idempotent); JDK headers dropped"):
    val req = HttpRequest(
      "POST",
      URI("https://dynamodb.us-east-1.amazonaws.com/"),
      Vector("content-length" -> "2", "Connection" -> "close", "content-type" -> "x/y"),
      bytes("{}")
    )
    val creds = credentials("suite-sts")
    val once = SigV4.sign(req, creds, "us-east-1", "dynamodb", fixedAt)
    val twice = SigV4.sign(once, creds, "us-east-1", "dynamodb", fixedAt)
    assertEquals(once.headers, twice.headers)
    val names = once.headers.map(_._1.toLowerCase)
    assertEquals(names.count(_ == "authorization"), 1)
    assertEquals(names.count(_ == "x-amz-security-token"), 1)
    assert(!names.contains("content-length") && !names.contains("connection"), names)
    val later = SigV4.sign(once, creds, "us-east-1", "dynamodb", fixedAt.plusSeconds(60))
    assertNotEquals(later.header("authorization"), once.header("authorization"))
    assertEquals(later.headers.count(_._1 == "x-amz-date"), 1)

  test("an existing x-amz-content-sha256 (UNSIGNED-PAYLOAD) is kept and used as payload hash"):
    val req = HttpRequest(
      "PUT",
      URI("https://b.s3.us-east-1.amazonaws.com/k"),
      Vector("x-amz-content-sha256" -> "UNSIGNED-PAYLOAD"),
      bytes("payload")
    )
    val s = SigV4.signDetailed(req, credentials("s3doc"), "us-east-1", "s3", fixedAt, s3Mode = true)
    assert(s.canonicalRequest.endsWith("\nUNSIGNED-PAYLOAD"), s.canonicalRequest)
    assertEquals(s.request.headers.count(_._1.equalsIgnoreCase("x-amz-content-sha256")), 1)
    val hashed = SigV4.signDetailed(
      req.copy(headers = Vector.empty),
      credentials("s3doc"),
      "us-east-1",
      "s3",
      fixedAt,
      s3Mode = true
    )
    assertEquals(
      hashed.request.header("x-amz-content-sha256"),
      Some(Hashing.sha256Hex(bytes("payload")))
    )

  test("a different body, region, service or instant gives a different signature"):
    val creds = credentials("suite")
    def sig(body: String, region: String, service: String, at: Instant) =
      val req = HttpRequest("POST", URI("https://h.invalid/"), Vector.empty, bytes(body))
      SigV4.signDetailed(req, creds, region, service, at).signature
    val base = sig("a", "us-east-1", "dynamodb", fixedAt)
    assertEquals(sig("a", "us-east-1", "dynamodb", fixedAt), base)
    val others = Vector(
      sig("b", "us-east-1", "dynamodb", fixedAt),
      sig("a", "us-west-2", "dynamodb", fixedAt),
      sig("a", "us-east-1", "s3vectors", fixedAt),
      sig("a", "us-east-1", "dynamodb", fixedAt.plusSeconds(86400))
    )
    assert(!others.contains(base) && others.distinct.size == others.size, others)

  test("region and service must be scope labels: no header or scope injection"):
    val req = HttpRequest.get(URI("https://h.invalid/"))
    val creds = credentials("suite")
    assertEquals(SigV4.checkScope("us-east-1", "neptune-db"), Right(()))
    for bad <- Vector("", "us-east-1\r\nx-evil: 1", "us east", "US-EAST-1", "a/b", "-a") do
      assert(SigV4.checkScope(bad, "s3").isLeft, bad)
      assert(SigV4.checkScope("us-east-1", bad).isLeft, bad)
      val e = intercept[IllegalArgumentException](SigV4.sign(req, creds, bad, "s3", fixedAt))
      assert(!e.getMessage.contains("evil") && !e.getMessage.contains(creds.accessKeyId))

  test("secret-safe: the secret key is in no output; Signed and the request print no secret"):
    val secret = "SENTINEL-SECRET-KEY-9f3a"
    val token = "SENTINEL-SESSION-TOKEN-71cd"
    val keyId = "SENTINELKEYID0042"
    val creds = CredentialsSuite.fakeCredentials(keyId, secret, Some(token), None)
    val req = HttpRequest(
      "POST",
      URI("https://dynamodb.us-east-1.amazonaws.com/?X-Amz-Signature=SENTINEL-QUERY-77"),
      Vector("content-type" -> "application/x-amz-json-1.0"),
      bytes("""{"TableName":"SENTINEL-BODY-55"}""")
    )
    val s = SigV4.signDetailed(req, creds, "us-east-1", "dynamodb", fixedAt)
    // the secret key never leaves the HMAC
    val everything = Vector(
      s.canonicalRequest,
      s.stringToSign,
      s.signature,
      s.request.headers.mkString("\n"),
      s.request.uri.toString
    ).mkString("\n")
    assert(!everything.contains(secret))
    // what is printed: no key id, token, signature, query value or body text
    val printed = Vector(s.toString, s.request.toString, s"$s", String.valueOf(s.request))
    for p <- printed; leak <- Vector(secret, token, keyId, s.signature, "QUERY-77", "BODY-55") do
      assert(!p.contains(leak), s"leaked $leak in $p")
    assert(s.request.toString.contains("authorization: <redacted>"), s.request.toString)
    assert(s.request.toString.contains("x-amz-security-token: <redacted>"), s.request.toString)
    assertEquals(s.toString, "SigV4.Signed(<redacted>)")
    // the real values are still carried by the request that is sent
    assertEquals(s.request.header("x-amz-security-token"), Some(token))
    assert(s.request.header("authorization").exists(_.contains(s"Credential=$keyId/")))

object SigV4Suite:
  val EmptySha256: String = Hashing.sha256Hex(Array.emptyByteArray)
  val fixedAt: Instant = Instant.parse("2026-11-20T12:00:00Z")

  def bytes(s: String): Array[Byte] = s.getBytes(UTF_8)

  def instant(amzDate: String): Instant =
    LocalDateTime
      .parse(amzDate, DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
      .toInstant(ZoneOffset.UTC)

  def resource(name: String): String =
    val src = Source.fromResource(name)(using scala.io.Codec.UTF8)
    try src.mkString
    finally src.close()
