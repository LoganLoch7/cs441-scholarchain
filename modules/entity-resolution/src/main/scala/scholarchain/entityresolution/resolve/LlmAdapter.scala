package scholarchain.entityresolution.resolve

import java.io.InputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, HttpTimeoutException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.{Duration, Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.concurrent.{
  Callable,
  ExecutionException,
  FutureTask,
  Semaphore,
  TimeUnit,
  TimeoutException
}

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.id.Hashing
import scholarchain.core.provenance.Provenance

// ------------------------------------------------------------------ configuration

/** The production LLM adapter configuration `er-llm-adapter-config-v2` (p0r10, ER-9c; SPEC.md
  * sections 27.4 and 27.9). Every key is REQUIRED and there are NO defaults: an incomplete,
  * extended or malformed file is refused. It holds no credential.
  *
  *   - `provider`: `aws-bedrock-runtime` (the course-named provider; the only dialect implemented);
  *   - `dialect`: `converse` (Bedrock Runtime Converse API);
  *   - `region`: AWS region (for example `us-east-1`; no default);
  *   - `modelId`: the Bedrock model ID or inference profile (no default);
  *   - `endpoint`: exactly `https://bedrock-runtime.<region>.amazonaws.com` or
  *     `https://bedrock-runtime-fips.<region>.amazonaws.com` for the configured region (no path,
  *     query, fragment, user info or explicit port; port 443 is dropped);
  *   - `modelVersionLabel`: must equal [[AdapterConfig.derivedLabel]] of `modelId` (so two models
  *     never share a cache identity); recorded in decisions and the cache key;
  *   - `timeoutMs` (1000..120000): the HARD per-attempt deadline (connect + headers + body);
  *   - `connectTimeoutMs` (100..60000, at most `timeoutMs`);
  *   - `maxResponseBytes` (1024..1048576): the largest accepted response body;
  *   - `maxRetries` (0..3), `retryBackoffMs` (0..10000), `maxOutputTokens` (64..4096).
  */
final case class AdapterConfig(
    provider: String,
    dialect: String,
    region: String,
    modelId: String,
    endpoint: URI,
    modelVersionLabel: String,
    timeoutMs: Int,
    maxRetries: Int,
    retryBackoffMs: Int,
    maxOutputTokens: Int,
    /** SHA-256 of the configuration file bytes (recorded; empty for programmatic configs). */
    fileSha256: String = "",
    connectTimeoutMs: Int,
    maxResponseBytes: Int
)

object AdapterConfig:
  val Schema = "er-llm-adapter-config-v2"

  /** Earlier schemas: refused (v1 had no response bound, connect timeout or host binding). */
  val RetiredSchemas: Vector[String] = Vector("er-llm-adapter-config-v1")

  val Provider = "aws-bedrock-runtime"
  val Dialect = "converse"

  val Keys: Set[String] = Set(
    "schemaVersion",
    "provider",
    "dialect",
    "region",
    "modelId",
    "endpoint",
    "modelVersionLabel",
    "timeoutMs",
    "connectTimeoutMs",
    "maxResponseBytes",
    "maxRetries",
    "retryBackoffMs",
    "maxOutputTokens"
  )

  private val RegionPattern = """[a-z]{2}(-[a-z]+)+-[0-9]{1,2}""".r
  private val ModelIdPattern = """[A-Za-z0-9][A-Za-z0-9._:/-]{0,199}""".r

  /** The only `modelVersionLabel` accepted for `modelId` (ER-9c): the model ID itself when it is
    * already a core label of at most [[Adjudication.MaxModelVersionLength]] characters; otherwise
    * its first 27 characters (every character outside `[0-9A-Za-z._:-]` replaced by `-`), `-` and
    * the first 12 hex digits of the SHA-256 of the model ID. Two different model IDs therefore
    * never share a label, and so never share a cache identity.
    */
  def derivedLabel(modelId: String): String =
    val max = Adjudication.MaxModelVersionLength
    if Provenance.isLabel(modelId) && modelId.length <= max then modelId
    else
      val clean = modelId.map(c =>
        if c.isLetterOrDigit && c < 128 || c == '.' || c == '_' || c == ':' || c == '-' then c
        else '-'
      )
      s"${clean.take(max - 13)}-${Hashing.sha256Hex(modelId.getBytes(UTF_8)).take(12)}"

  /** The only endpoint hosts accepted for a region. */
  def allowedHosts(region: String): Set[String] =
    Set(s"bedrock-runtime.$region.amazonaws.com", s"bedrock-runtime-fips.$region.amazonaws.com")

  /** Parses and validates the configuration text; every finding is reported. */
  def parse(text: String, fileSha256: String = ""): Either[Vector[String], AdapterConfig] =
    Adjudication.jsonDuplicateFinding(text) match
      case Some(e) => Left(Vector(s"adapter config: $e"))
      case None    =>
        ujson.read(text) match
          case o: ujson.Obj =>
            val keys = o.value.keySet.toSet
            val shape = Vector(
              Option.when(keys.diff(Keys).nonEmpty)(
                s"adapter config: unknown keys ${keys.diff(Keys).toVector.sorted.mkString(",")}"
              ),
              Option.when(Keys.diff(keys).nonEmpty)(
                s"adapter config: missing keys ${Keys.diff(keys).toVector.sorted.mkString(",")} " +
                  "(every key is required; there are no defaults)"
              )
            ).flatten
            if shape.nonEmpty then Left(shape)
            else
              def str(k: String) = o.value(k) match
                case ujson.Str(s) => Right(s)
                case _            => Left(s"adapter config: $k must be a string")
              def int(k: String, lo: Int, hi: Int) = o.value(k) match
                case ujson.Num(d) if d == math.floor(d) && d >= lo && d <= hi => Right(d.toInt)
                case _ => Left(s"adapter config: $k must be an integer in [$lo, $hi]")
              val region = str("region").filterOrElse(
                RegionPattern.matches(_),
                "adapter config: region is not an AWS region name"
              )
              val modelId = str("modelId").filterOrElse(
                ModelIdPattern.matches(_),
                "adapter config: modelId is empty or has unsupported characters"
              )
              val timeout = int("timeoutMs", 1000, 120000)
              val fields = Vector(
                "schemaVersion" -> str("schemaVersion").filterOrElse(
                  _ == Schema,
                  s"adapter config: schemaVersion must be $Schema"
                ),
                "provider" -> str("provider").filterOrElse(
                  _ == Provider,
                  s"adapter config: provider must be $Provider (the only provider implemented)"
                ),
                "dialect" -> str("dialect").filterOrElse(
                  _ == Dialect,
                  s"adapter config: dialect must be $Dialect"
                ),
                "region" -> region,
                "modelId" -> modelId,
                "endpoint" -> str("endpoint").flatMap(e =>
                  region.left
                    .map(_ => "adapter config: endpoint cannot be checked without a region")
                    .flatMap(endpointOf(e, _))
                ),
                "modelVersionLabel" -> str("modelVersionLabel").flatMap(l =>
                  modelId.left
                    .map(_ => "adapter config: modelVersionLabel needs a valid modelId")
                    .flatMap(m =>
                      Either.cond(
                        l == derivedLabel(m) && Provenance.isLabel(l) &&
                          !l.trim.equalsIgnoreCase(AdjudicatorIdentity.UnavailableModelVersion),
                        l,
                        s"adapter config: modelVersionLabel must be '${derivedLabel(m)}' (derived " +
                          "from modelId, so two models never share a cache identity)"
                      )
                    )
                ),
                "timeoutMs" -> timeout,
                "connectTimeoutMs" -> int("connectTimeoutMs", 100, 60000).flatMap(c =>
                  Either.cond(
                    timeout.forall(c <= _),
                    c,
                    "adapter config: connectTimeoutMs must not exceed timeoutMs"
                  )
                ),
                "maxResponseBytes" -> int("maxResponseBytes", 1024, 1048576),
                "maxRetries" -> int("maxRetries", 0, 3),
                "retryBackoffMs" -> int("retryBackoffMs", 0, 10000),
                "maxOutputTokens" -> int("maxOutputTokens", 64, 4096)
              )
              val errs = fields.collect { case (_, Left(e)) => e }
              if errs.nonEmpty then Left(errs)
              else
                val v = fields.collect { case (k, Right(x)) => k -> x }.toMap
                def s(k: String) = v(k).asInstanceOf[String]
                def i(k: String) = v(k).asInstanceOf[Int]
                Right(
                  AdapterConfig(
                    s("provider"),
                    s("dialect"),
                    s("region"),
                    s("modelId"),
                    v("endpoint").asInstanceOf[URI],
                    s("modelVersionLabel"),
                    i("timeoutMs"),
                    i("maxRetries"),
                    i("retryBackoffMs"),
                    i("maxOutputTokens"),
                    fileSha256,
                    i("connectTimeoutMs"),
                    i("maxResponseBytes")
                  )
                )
          case _ => Left(Vector("adapter config: not a JSON object"))

  /** The endpoint, bound to the region (ER-9c): https, an allowed host for the region, no user
    * info, path, query, fragment or explicit port other than 443 (which is dropped).
    */
  def endpointOf(s: String, region: String): Either[String, URI] =
    try
      val u = URI(s)
      val host = Option(u.getHost).map(_.toLowerCase).getOrElse("")
      val ok = u.getScheme == "https" && allowedHosts(region)(host) &&
        u.getRawUserInfo == null && u.getRawQuery == null && u.getRawFragment == null &&
        Option(u.getRawPath).forall(p => p.isEmpty || p == "/") &&
        (u.getPort == -1 || u.getPort == 443)
      Either.cond(
        ok,
        URI(s"https://$host"),
        "adapter config: endpoint must be https://bedrock-runtime[-fips]." + region +
          ".amazonaws.com (no path, query, credentials or port other than 443)"
      )
    catch case NonFatal(_) => Left("adapter config: endpoint is not a URI")

  def load(p: Path): Either[Vector[String], AdapterConfig] =
    try
      val bytes = Files.readAllBytes(p)
      parse(new String(bytes, UTF_8), Hashing.sha256Hex(bytes))
    catch case NonFatal(e) => Left(Vector(s"$p: cannot read (${e.getClass.getSimpleName})"))

// ------------------------------------------------------------------ transport

/** One HTTP request (header names as given). `toString` is REDACTED (ER-9c): the values of
  * `authorization` and `x-amz-security-token` are never printed, and the body only by its length.
  */
final case class HttpCall(
    method: String,
    uri: URI,
    headers: Vector[(String, String)],
    body: Array[Byte]
):
  override def toString: String =
    val hs = headers.map { (k, v) =>
      val lk = k.toLowerCase
      if lk == "authorization" || lk == "x-amz-security-token" then s"$k: <redacted>"
      else s"$k: $v"
    }
    s"HttpCall($method $uri, headers [${hs.mkString(", ")}], body ${body.length} bytes)"

/** The outcome of one HTTP exchange. Response header names are lower-cased. */
enum HttpOutcome:
  case Response(status: Int, headers: Map[String, String], body: Array[Byte])
  case TimedOut(detail: String)
  case Failed(detail: String)

  /** ER-9c: the response body exceeded the limit (never read beyond it). */
  case TooLarge(limit: Int)

  /** ER-9c: the calling thread was interrupted (the interrupt flag is restored). */
  case Interrupted(detail: String)

/** The transport of the production adapter: [[JdkHttpTransport]] in production; tests use an
  * offline fixture transport (no network). The adapter bounds every call with a hard deadline and
  * checks the body size again, whatever the transport does.
  */
trait LlmTransport:
  def send(call: HttpCall, timeout: Duration): HttpOutcome

/** The JDK `java.net.http` transport (no dependency). Redirects are never followed; the body is
  * read as a stream and never beyond `maxResponseBytes` + 1 bytes.
  */
final class JdkHttpTransport(connectTimeout: Duration, maxResponseBytes: Int) extends LlmTransport:
  private lazy val client: HttpClient =
    HttpClient
      .newBuilder()
      .connectTimeout(connectTimeout)
      .followRedirects(HttpClient.Redirect.NEVER)
      .build()

  /** Headers the JDK client sets itself (they are signed with the same values). */
  private val Restricted = Set("host", "content-length", "connection", "expect", "upgrade")

  def send(call: HttpCall, timeout: Duration): HttpOutcome =
    try
      val b = HttpRequest
        .newBuilder(call.uri)
        .timeout(timeout)
        .method(call.method, HttpRequest.BodyPublishers.ofByteArray(call.body))
      call.headers.filterNot((k, _) => Restricted(k.toLowerCase)).foreach((k, v) => b.header(k, v))
      val r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream())
      val hs = r.headers().map().asScala.toMap.collect {
        case (k, vs) if !vs.isEmpty => k.toLowerCase -> vs.get(0)
      }
      JdkHttpTransport.readBounded(r.body(), maxResponseBytes) match
        case Right(bytes) => HttpOutcome.Response(r.statusCode(), hs, bytes)
        case Left(_)      => HttpOutcome.TooLarge(maxResponseBytes)
    catch
      case e: HttpTimeoutException => HttpOutcome.TimedOut(e.getClass.getSimpleName)
      case e: InterruptedException =>
        Thread.currentThread().interrupt()
        HttpOutcome.Interrupted(e.getClass.getSimpleName)
      case NonFatal(e) => HttpOutcome.Failed(e.getClass.getSimpleName)

object JdkHttpTransport:
  /** Reads at most `max` + 1 bytes and closes the stream: Right(bytes) when the body has at most
    * `max` bytes, Left(max + 1) as soon as it exceeds them (the rest is never read).
    */
  def readBounded(in: InputStream, max: Int): Either[Long, Array[Byte]] =
    try
      val buf = java.io.ByteArrayOutputStream()
      val chunk = new Array[Byte](8192)
      var total = 0L
      var n = in.read(chunk)
      while n >= 0 && total <= max do
        buf.write(chunk, 0, n)
        total += n
        if total <= max then n = in.read(chunk)
      if total > max then Left(total) else Right(buf.toByteArray)
    finally in.close()

// ------------------------------------------------------------------ credentials

/** AWS credentials. Never logged, recorded or cached: `toString` is redacted. */
final class AwsCredentials(
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: Option[String]
):
  override def toString: String = "AwsCredentials(<redacted>)"

/** Where the adapter obtains credentials, at call time. */
trait CredentialsProvider:
  def credentials(): Either[String, AwsCredentials]

/** The production provider: the standard AWS credential environment variables, read at call time
  * (human-managed; CLAUDE.md rule 5). Nothing is read from files and nothing is retained.
  */
object EnvironmentCredentialsProvider extends CredentialsProvider:
  def credentials(): Either[String, AwsCredentials] =
    val env = System.getenv()
    (Option(env.get("AWS_ACCESS_KEY_ID")), Option(env.get("AWS_SECRET_ACCESS_KEY"))) match
      case (Some(a), Some(s)) if a.nonEmpty && s.nonEmpty =>
        Right(AwsCredentials(a, s, Option(env.get("AWS_SESSION_TOKEN")).filter(_.nonEmpty)))
      case _ => Left("no AWS credentials in the environment")

// ------------------------------------------------------------------ AWS Signature Version 4

/** AWS Signature Version 4 with JDK crypto (HMAC-SHA256, SHA-256). Pure and deterministic. */
object SigV4:
  val Algorithm = "AWS4-HMAC-SHA256"
  private val AmzDate = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
  private val ShortDate = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)

  def sha256Hex(b: Array[Byte]): String = Hashing.sha256Hex(b)

  def hmac(key: Array[Byte], data: String): Array[Byte] =
    val m = Mac.getInstance("HmacSHA256")
    m.init(SecretKeySpec(key, "HmacSHA256"))
    m.doFinal(data.getBytes(UTF_8))

  def hex(b: Array[Byte]): String = b.map(x => f"${x & 0xff}%02x").mkString

  /** RFC 3986 percent-encoding of every byte except the unreserved `A-Z a-z 0-9 - _ . ~` (and `/`
    * when `keepSlash`), upper-case hex, over the UTF-8 bytes.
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

  def signingKey(secret: String, date: String, region: String, service: String): Array[Byte] =
    val kDate = hmac(("AWS4" + secret).getBytes(UTF_8), date)
    val kRegion = hmac(kDate, region)
    val kService = hmac(kRegion, service)
    hmac(kService, "aws4_request")

  /** The canonical URI of a non-S3 service: every segment of the (already encoded) raw path is
    * encoded once more.
    */
  def canonicalUri(u: URI): String =
    val p = Option(u.getRawPath).filter(_.nonEmpty).getOrElse("/")
    p.split("/", -1).map(uriEncode(_)).mkString("/")

  def canonicalQuery(u: URI): String =
    Option(u.getRawQuery)
      .filter(_.nonEmpty)
      .toVector
      .flatMap(_.split("&").toVector)
      .map { kv =>
        val i = kv.indexOf('=')
        val (k, v) = if i < 0 then (kv, "") else (kv.substring(0, i), kv.substring(i + 1))
        def dec(x: String) = java.net.URLDecoder.decode(x.replace("+", "%2B"), UTF_8)
        (uriEncode(dec(k)), uriEncode(dec(v)))
      }
      .sorted
      .map((k, v) => s"$k=$v")
      .mkString("&")

  final case class Signed(
      headers: Vector[(String, String)],
      canonicalRequest: String,
      stringToSign: String,
      signature: String
  )

  /** Signs a request: adds `host`, `x-amz-date` (and `x-amz-security-token` for session
    * credentials) to `headers`, signs every header, and returns the full header list including
    * `authorization`. The secret never appears in any returned string.
    */
  def sign(
      method: String,
      uri: URI,
      headers: Vector[(String, String)],
      payload: Array[Byte],
      creds: AwsCredentials,
      region: String,
      service: String,
      at: Instant
  ): Signed =
    val amzDate = AmzDate.format(at)
    val date = ShortDate.format(at)
    val host = if uri.getPort == -1 then uri.getHost else s"${uri.getHost}:${uri.getPort}"
    val extra = Vector("x-amz-date" -> amzDate) ++
      creds.sessionToken.map("x-amz-security-token" -> _).toVector
    val all = (headers ++ extra :+ ("host" -> host))
      .map((k, v) => k.toLowerCase.trim -> v.trim.replaceAll("\\s+", " "))
    val grouped = all.groupMap(_._1)(_._2).toVector.sortBy(_._1)
    val canonicalHeaders = grouped.map((k, vs) => s"$k:${vs.mkString(",")}\n").mkString
    val signedHeaders = grouped.map(_._1).mkString(";")
    val canonicalRequest = Vector(
      method,
      canonicalUri(uri),
      canonicalQuery(uri),
      canonicalHeaders,
      signedHeaders,
      sha256Hex(payload)
    ).mkString("\n")
    val scope = s"$date/$region/$service/aws4_request"
    val stringToSign =
      Vector(Algorithm, amzDate, scope, sha256Hex(canonicalRequest.getBytes(UTF_8))).mkString("\n")
    val signature = hex(
      hmac(signingKey(creds.secretAccessKey, date, region, service), stringToSign)
    )
    val auth = s"$Algorithm Credential=${creds.accessKeyId}/$scope, " +
      s"SignedHeaders=$signedHeaders, Signature=$signature"
    Signed(
      headers ++ extra ++ Vector("host" -> host, "authorization" -> auth),
      canonicalRequest,
      stringToSign,
      signature
    )

// ------------------------------------------------------------------ the adapter

/** The production adjudicator for the Amazon Bedrock Runtime Converse API (p0r8, ER-9; bounded in
  * p0r10, ER-9c; SPEC.md sections 27.4 and 27.9). Provider-neutral parts: the fixed prompt
  * [[Adjudication.PromptText]] (prompt version `er-adjudicate-prompt-v1`) and the input JSON are
  * rendered into the request; the reply text goes back to [[Adjudication.run]], which validates it
  * with the EXISTING strict validator and caches only valid outputs (cache identity unchanged:
  * input digest, prompt version, model version label, policy version).
  *
  * Bounded invocation:
  *   - at most `maxConcurrentCalls` worker threads exist at any time (configuration
  *     `operations.maxConcurrentLlmCalls`; p0r11, ER-9d): a worker holds its slot until its thread
  *     actually finishes, also after its attempt timed out; the calling thread waits for a free
  *     slot at most until the attempt's deadline (no thread started, nothing queued), and when none
  *     frees the attempt fails closed with `LLM_CAPACITY_EXHAUSTED` (never retried); slots recover
  *     when occupied workers finish;
  *   - every attempt runs on its worker thread under a HARD deadline of `timeoutMs` covering
  *     connect, headers and body (`FutureTask.get(timeout)`); at the deadline the attempt is
  *     cancelled and the worker interrupted. Cancellation is a request, not a guarantee of
  *     termination: a transport that ignores it keeps running (and keeps its slot);
  *   - a response body larger than `maxResponseBytes` is refused (`LLM_RESPONSE_TOO_LARGE`; the JDK
  *     transport never reads beyond the limit);
  *   - at most `maxRetries` further attempts, ONLY after a timeout, a transport failure or an HTTP
  *     5xx (never after a 4xx, including 429, an oversize body or an interrupt);
  *   - an interrupt of the calling thread stops the adapter at once: no retry, the interrupt flag
  *     is restored, `LLM_INTERRUPTED` (later pairs of the run also stop with it).
  *
  * Everything that is not a well-formed successful Converse reply fails closed with a specific code
  * ([[Adjudication.AdapterFailureCodes]], `LLM_TIMEOUT`, `LLM_UNAVAILABLE` without credentials):
  * the pair stays UNRESOLVED and is never ACCEPTED. Neither credentials nor response bodies are
  * ever logged, recorded or cached.
  */
final class BedrockConverseAdjudicator(
    val config: AdapterConfig,
    transport: LlmTransport,
    credentialsProvider: CredentialsProvider,
    val maxConcurrentCalls: Int,
    clock: () => Instant = () => Instant.now(),
    sleep: Long => Unit = ms => if ms > 0 then Thread.sleep(ms)
) extends Adjudicator:
  require(maxConcurrentCalls >= 1, "maxConcurrentCalls must be >= 1")

  val modelVersion: String = config.modelVersionLabel

  /** Worker capacity (p0r11, ER-9d): at most `maxConcurrentCalls` worker threads exist at any time.
    * A slot is taken before a worker thread is started and released ONLY when that thread actually
    * finishes (also when its attempt timed out or was cancelled and the transport ignored the
    * cancellation: such an abandoned worker keeps its slot). No queue exists; no replacement thread
    * is ever started beyond the bound.
    */
  private val slots = Semaphore(maxConcurrentCalls)
  private val live = java.util.concurrent.atomic.AtomicInteger(0)

  /** Free worker slots now (audit and tests). */
  def availableSlots: Int = slots.availablePermits()

  /** Worker threads of this adapter still running (audit and tests). */
  def liveWorkers: Int = live.get()

  /** The signing service name of Bedrock Runtime. */
  val Service = "bedrock"

  override def identityParameters: Map[String, String] = Map(
    "er.adjudicatorProvider" -> config.provider,
    "er.adjudicatorDialect" -> config.dialect,
    "er.adjudicatorConfigSchema" -> AdapterConfig.Schema,
    "er.adjudicatorModelId" -> config.modelId,
    "er.adjudicatorRegion" -> config.region,
    "er.adjudicatorEndpointHost" -> config.endpoint.getHost,
    "er.adjudicatorPromptSha256" -> Hashing.sha256Hex(Adjudication.PromptText.getBytes(UTF_8)),
    "er.adjudicatorTimeoutMs" -> config.timeoutMs.toString,
    "er.adjudicatorConnectTimeoutMs" -> config.connectTimeoutMs.toString,
    "er.adjudicatorMaxResponseBytes" -> config.maxResponseBytes.toString,
    "er.adjudicatorMaxRetries" -> config.maxRetries.toString,
    "er.adjudicatorRetryBackoffMs" -> config.retryBackoffMs.toString,
    "er.adjudicatorMaxOutputTokens" -> config.maxOutputTokens.toString,
    "er.adjudicatorMaxConcurrentCalls" -> maxConcurrentCalls.toString,
    "er.adjudicatorConfigSha256" -> config.fileSha256
  )

  /** The Converse request URI: `<endpoint>/model/<url-encoded modelId>/converse`. */
  def requestUri: URI =
    URI(
      s"https://${config.endpoint.getRawAuthority}/model/${SigV4.uriEncode(config.modelId)}/converse"
    )

  /** The Converse request body: the fixed prompt as the system prompt, the input JSON as the one
    * user message, deterministic inference settings.
    */
  def requestBody(prompt: String, input: AdjudicationInput): Array[Byte] =
    ujson
      .write(
        ujson.Obj(
          "system" -> ujson.Arr(ujson.Obj("text" -> prompt)),
          "messages" -> ujson.Arr(
            ujson.Obj(
              "role" -> "user",
              "content" -> ujson.Arr(ujson.Obj("text" -> Adjudication.inputJson(input)))
            )
          ),
          "inferenceConfig" -> ujson.Obj(
            "maxTokens" -> config.maxOutputTokens,
            "temperature" -> 0
          )
        )
      )
      .getBytes(UTF_8)

  /** The signed request of one attempt. */
  def signedCall(prompt: String, input: AdjudicationInput, creds: AwsCredentials): HttpCall =
    val body = requestBody(prompt, input)
    val uri = requestUri
    val base = Vector("content-type" -> "application/json", "accept" -> "application/json")
    val s = SigV4.sign("POST", uri, base, body, creds, config.region, Service, clock())
    HttpCall("POST", uri, s.headers, body)

  /** The reply text of a successful Converse response, or the failure code and detail. */
  def parseEnvelope(body: Array[Byte]): Either[(String, String), String] =
    val text =
      try Right(new String(body, UTF_8))
      catch case NonFatal(_) => Left(("LLM_MALFORMED_ENVELOPE", "body is not UTF-8"))
    text.flatMap { t =>
      Adjudication.jsonDuplicateFinding(t) match
        case Some(e) => Left(("LLM_MALFORMED_ENVELOPE", e))
        case None    =>
          ujson.read(t) match
            case o: ujson.Obj =>
              val stop = o.value.get("stopReason").collect { case ujson.Str(s) => s }
              val content = for
                out <- o.value.get("output").collect { case x: ujson.Obj => x }
                msg <- out.value.get("message").collect { case x: ujson.Obj => x }
                if msg.value.get("role").contains(ujson.Str("assistant"))
                arr <- msg.value.get("content").collect { case ujson.Arr(xs) => xs.toVector }
              yield arr
              stop match
                case Some("guardrail_intervened") | Some("content_filtered") =>
                  Left(("LLM_REFUSED", s"stopReason ${stop.get}"))
                case Some("end_turn") =>
                  content match
                    case Some(Vector(b: ujson.Obj)) if b.value.keySet == Set("text") =>
                      b.value("text") match
                        case ujson.Str(s) => Right(s)
                        case _ => Left(("LLM_MALFORMED_ENVELOPE", "text is not a string"))
                    case _ =>
                      Left(
                        ("LLM_MALFORMED_ENVELOPE", "output.message.content is not one text block")
                      )
                case Some(other) =>
                  Left(("LLM_MALFORMED_ENVELOPE", s"stopReason $other (incomplete answer)"))
                case None => Left(("LLM_MALFORMED_ENVELOPE", "no stopReason"))
            case _ => Left(("LLM_MALFORMED_ENVELOPE", "not a JSON object"))
    }

  private def interrupted(where: String): AdjudicatorReply =
    Thread.currentThread().interrupt()
    AdjudicatorReply.Failed("LLM_INTERRUPTED", s"interrupted ($where); not retried")

  /** One attempt under the hard deadline, or None when no worker slot became free within that
    * deadline (ER-9d). The CALLING thread waits for a slot at most until the attempt's deadline (no
    * worker is started and nothing is queued while it waits); the transport then gets only the time
    * left of the same deadline, so waiting plus sending never exceeds `timeoutMs`. The transport
    * runs on a NEW daemon worker thread that holds one slot until it finishes; at the deadline the
    * attempt is cancelled (the worker is interrupted) and counts as a timeout. A cancellation is a
    * request: a transport that ignores it keeps running and keeps its slot.
    */
  private def bounded(req: HttpCall, timeout: Duration): Option[HttpOutcome] =
    val deadline = System.nanoTime() + timeout.toNanos
    val acquired =
      try Right(slots.tryAcquire(timeout.toNanos, TimeUnit.NANOSECONDS))
      catch case e: InterruptedException => Left(HttpOutcome.Interrupted(e.getClass.getSimpleName))
    val leftNs = deadline - System.nanoTime()
    acquired match
      case Left(interrupt)                 => Some(interrupt)
      case Right(false)                    => None
      case Right(true) if leftNs < 1000000 =>
        // a slot freed only at the very end of the deadline: no time is left to send
        slots.release()
        None
      case Right(true) => Some(run(req, timeout, leftNs))

  /** Runs one attempt on a new worker thread that already holds a slot (see [[bounded]]). The
    * transport is told the configured `timeout` (its own connect/read bound); the hard cut is the
    * remaining `leftNs` of the attempt's deadline.
    */
  private def run(req: HttpCall, timeout: Duration, leftNs: Long): HttpOutcome =
    val task = FutureTask[HttpOutcome](new Callable[HttpOutcome]:
      def call(): HttpOutcome = transport.send(req, timeout))
    val worker = Thread(
      () =>
        try task.run()
        finally
          live.decrementAndGet()
          slots.release()
      ,
      "er-llm-adapter-attempt"
    )
    worker.setDaemon(true)
    live.incrementAndGet()
    val started =
      try
        worker.start()
        true
      catch
        case NonFatal(_) =>
          live.decrementAndGet()
          slots.release()
          false
    if !started then HttpOutcome.Failed("worker thread not started")
    else
      try task.get(leftNs, TimeUnit.NANOSECONDS)
      catch
        case _: TimeoutException =>
          task.cancel(true)
          HttpOutcome.TimedOut(s"hard deadline ${config.timeoutMs} ms")
        case e: InterruptedException =>
          task.cancel(true)
          HttpOutcome.Interrupted(e.getClass.getSimpleName)
        case e: ExecutionException =>
          HttpOutcome.Failed(
            Option(e.getCause).map(_.getClass.getSimpleName).getOrElse("failed")
          )
        case _: java.util.concurrent.CancellationException =>
          HttpOutcome.Failed("cancelled")

  def adjudicate(prompt: String, input: AdjudicationInput): AdjudicatorReply =
    if Thread.currentThread().isInterrupted then interrupted("before the call")
    else
      credentialsProvider.credentials() match
        case Left(reason) => AdjudicatorReply.Unavailable(s"adapter not called: $reason")
        case Right(creds) =>
          val timeout = Duration.ofMillis(config.timeoutMs.toLong)
          def attempt(n: Int): AdjudicatorReply =
            val call = signedCall(prompt, input, creds)
            bounded(call, timeout) match
              case None =>
                // ER-9d: fail closed at once; never retried (a retry would need another worker)
                AdjudicatorReply.Failed(
                  "LLM_CAPACITY_EXHAUSTED",
                  s"all $maxConcurrentCalls adapter worker slot(s) stayed occupied until the " +
                    s"${config.timeoutMs} ms attempt deadline (abandoned workers keep theirs until " +
                    "they finish); not retried"
                )
              case Some(outcome) =>
                def retry(last: AdjudicatorReply): AdjudicatorReply =
                  if n < config.maxRetries then
                    val slept =
                      try
                        sleep(config.retryBackoffMs.toLong * (n + 1))
                        true
                      catch case _: InterruptedException => false
                    if slept && !Thread.currentThread().isInterrupted then attempt(n + 1)
                    else interrupted("during the retry backoff")
                  else last
                outcome match
                  case HttpOutcome.Response(_, _, body) if body.length > config.maxResponseBytes =>
                    AdjudicatorReply.Failed(
                      "LLM_RESPONSE_TOO_LARGE",
                      s"body ${body.length} bytes > ${config.maxResponseBytes}"
                    )
                  case HttpOutcome.Response(status, _, body) if status >= 200 && status < 300 =>
                    parseEnvelope(body) match
                      case Right(text)         => AdjudicatorReply.Output(text)
                      case Left((code, cause)) => AdjudicatorReply.Failed(code, cause)
                  case HttpOutcome.Response(429, hs, _) =>
                    AdjudicatorReply.Failed("LLM_THROTTLED", s"HTTP 429 ${errType(hs)}")
                  case HttpOutcome.Response(status, hs, _) if status >= 400 && status < 500 =>
                    AdjudicatorReply.Failed("LLM_HTTP_CLIENT_ERROR", s"HTTP $status ${errType(hs)}")
                  case HttpOutcome.Response(status, hs, _) if status >= 500 && status < 600 =>
                    retry(
                      AdjudicatorReply.Failed(
                        "LLM_HTTP_SERVER_ERROR",
                        s"HTTP $status ${errType(hs)} after ${n + 1} attempt(s)"
                      )
                    )
                  case HttpOutcome.Response(status, _, _) =>
                    AdjudicatorReply.Failed("LLM_HTTP_UNEXPECTED_STATUS", s"HTTP $status")
                  case HttpOutcome.TooLarge(limit) =>
                    AdjudicatorReply.Failed("LLM_RESPONSE_TOO_LARGE", s"body > $limit bytes")
                  case HttpOutcome.Interrupted(_) => interrupted("during the call")
                  case HttpOutcome.TimedOut(_)    => retry(AdjudicatorReply.Timeout)
                  case HttpOutcome.Failed(detail) =>
                    retry(
                      AdjudicatorReply.Failed(
                        "LLM_TRANSPORT_ERROR",
                        s"$detail after ${n + 1} attempt(s)"
                      )
                    )
          attempt(0)

  private def errType(hs: Map[String, String]): String =
    hs.get("x-amzn-errortype").map(_.takeWhile(_ != ':')).getOrElse("")
