package scholarchain.entityresolutiontests

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.{Duration, Instant}

import scala.collection.mutable.ArrayBuffer

import scholarchain.entityresolution.resolve.{AdapterConfig, AdjudicationInput, AwsCredentials}
import scholarchain.entityresolution.resolve.{BedrockConverseAdjudicator, CredentialsProvider}
import scholarchain.entityresolution.resolve.{HttpCall, HttpOutcome, LlmTransport}

// OFFLINE fixtures for the bedrock-converse adapter (tests only): a scripted transport that never
// touches the network, obviously FAKE credentials injected through a provider (no environment
// read), and a complete adapter configuration. Nothing here is a real credential or endpoint call.
object AdapterKit:
  // fake values, chosen to be easy to search for in any output
  val FakeAccessKey = "AKIDETFAKEACCESSKEY0"
  val FakeSecret = "et/FAKE+secret/NOT-A-REAL-KEY/0000000000"
  val FakeToken = "et-FAKE-session-token-0000"

  val fakeCreds: AwsCredentials = AwsCredentials(FakeAccessKey, FakeSecret, Some(FakeToken))

  final class CountingProvider(result: => Either[String, AwsCredentials])
      extends CredentialsProvider:
    var calls = 0
    def credentials(): Either[String, AwsCredentials] =
      synchronized(calls += 1)
      result

  def provider: CountingProvider = CountingProvider(Right(fakeCreds))
  def noCredentials: CountingProvider = CountingProvider(Left("et: no credentials (fixture)"))

  /** A scripted offline transport: `script(n)` is the outcome of the n-th call (0-based). */
  final class FixtureTransport(script: Int => HttpOutcome) extends LlmTransport:
    val calls: ArrayBuffer[HttpCall] = ArrayBuffer.empty
    val timeouts: ArrayBuffer[Duration] = ArrayBuffer.empty
    def send(call: HttpCall, timeout: Duration): HttpOutcome =
      val n = synchronized {
        calls += call
        timeouts += timeout
        calls.size - 1
      }
      script(n)

  def always(o: HttpOutcome): FixtureTransport = FixtureTransport(_ => o)

  val at: Instant = Instant.parse("2026-11-09T12:00:00Z")

  val modelId = "anthropic.et-fake-model-v1:0"

  // er-llm-adapter-config-v2 (SPEC 27.9): the label must be the one derived from the model ID
  val label: String = AdapterConfig.derivedLabel(modelId)

  val config: AdapterConfig = AdapterConfig(
    AdapterConfig.Provider,
    AdapterConfig.Dialect,
    "us-east-1",
    modelId,
    URI("https://bedrock-runtime.us-east-1.amazonaws.com"),
    label,
    5000,
    2,
    10,
    256,
    connectTimeoutMs = 2000,
    maxResponseBytes = 65536
  )

  def configJson: ujson.Obj = ujson.Obj(
    "schemaVersion" -> "er-llm-adapter-config-v2",
    "provider" -> AdapterConfig.Provider,
    "dialect" -> AdapterConfig.Dialect,
    "region" -> "us-east-1",
    "modelId" -> modelId,
    "endpoint" -> "https://bedrock-runtime.us-east-1.amazonaws.com",
    "modelVersionLabel" -> label,
    "timeoutMs" -> 5000,
    "connectTimeoutMs" -> 2000,
    "maxResponseBytes" -> 65536,
    "maxRetries" -> 2,
    "retryBackoffMs" -> 10,
    "maxOutputTokens" -> 256
  )

  def configFile(text: String = ujson.write(configJson)): Path =
    val p = Files.createTempFile("et-adapter-config", ".json")
    Files.write(p, text.getBytes(UTF_8))
    p

  def adapter(
      t: LlmTransport,
      creds: CredentialsProvider = provider,
      cfg: AdapterConfig = config,
      maxConcurrent: Int = 1,
      sleeps: ArrayBuffer[Long] = ArrayBuffer.empty
  ): BedrockConverseAdjudicator =
    BedrockConverseAdjudicator(cfg, t, creds, maxConcurrent, () => at, ms => sleeps += ms)

  def output(
      in: AdjudicationInput,
      decision: String,
      confidence: Double = 0.9,
      identifiers: Vector[String] = Vector.empty
  ): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> "er-adjudicate-output-v1",
        "pairId" -> in.pairId,
        "decision" -> decision,
        "confidence" -> confidence,
        "citedFields" -> ujson.Arr(),
        "reasonCodes" -> ujson.Arr("NAME_VARIANT"),
        "identifiers" -> ujson.Arr.from(identifiers)
      )
    )

  def envelope(
      text: String,
      stop: String = "end_turn",
      role: String = "assistant",
      blocks: Int = 1
  ): Array[Byte] =
    ujson
      .write(
        ujson.Obj(
          "output" -> ujson.Obj(
            "message" -> ujson.Obj(
              "role" -> role,
              "content" -> ujson.Arr.from(Vector.fill(blocks)(ujson.Obj("text" -> text)))
            )
          ),
          "stopReason" -> stop,
          "usage" -> ujson.Obj("inputTokens" -> 10, "outputTokens" -> 10)
        )
      )
      .getBytes(UTF_8)

  def ok(body: Array[Byte]): HttpOutcome =
    HttpOutcome.Response(200, Map("content-type" -> "application/json"), body)

  def status(code: Int): HttpOutcome =
    HttpOutcome.Response(code, Map("x-amzn-errortype" -> "EtFixtureError:x"), "{}".getBytes(UTF_8))
