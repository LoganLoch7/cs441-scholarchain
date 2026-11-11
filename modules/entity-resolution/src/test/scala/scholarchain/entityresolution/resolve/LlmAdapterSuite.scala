package scholarchain.entityresolution.resolve

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.time.{Duration, Instant}

import scala.collection.mutable

import scholarchain.core.blocking.CandidateEntityKind.RESEARCHER
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.review.ReviewFixtures

/** An offline fixture transport (tests only; NO network): records every call and answers from a
  * script indexed by the attempt number.
  */
final class FixtureTransport(script: (HttpCall, Int) => HttpOutcome) extends LlmTransport:
  val calls: mutable.ArrayBuffer[HttpCall] = mutable.ArrayBuffer.empty
  val timeouts: mutable.ArrayBuffer[Duration] = mutable.ArrayBuffer.empty
  def send(call: HttpCall, timeout: Duration): HttpOutcome =
    calls += call
    timeouts += timeout
    script(call, calls.size - 1)

/** ER-9 (p0r8, SPEC.md section 27.4): the production Bedrock Converse adapter with an offline
  * fixture transport and obviously fake fixture credentials. No live call, no real credential.
  */
class LlmAdapterSuite extends munit.FunSuite:
  private val fakeCreds =
    AwsCredentials("AKIDFIXTUREONLY", "fixture-secret-not-a-real-key", None)
  private object FakeCreds extends CredentialsProvider:
    def credentials(): Either[String, AwsCredentials] = Right(fakeCreds)
  private object NoCreds extends CredentialsProvider:
    def credentials(): Either[String, AwsCredentials] = Left("none (fixture)")

  private val at = Instant.parse("2026-01-02T03:04:05Z")

  private val cfg = AdapterConfig(
    AdapterConfig.Provider,
    AdapterConfig.Dialect,
    "us-east-1",
    "fixture.model-id:0",
    URI("https://bedrock-runtime.us-east-1.amazonaws.com"),
    "fixture-bedrock-label-v1",
    5000,
    2,
    0,
    512,
    // ER-9d: no defaults any more; every value is explicit
    connectTimeoutMs = 5000,
    maxResponseBytes = 65536
  )

  private def adapter(
      t: LlmTransport,
      c: AdapterConfig = cfg,
      creds: CredentialsProvider = FakeCreds
  ): BedrockConverseAdjudicator =
    BedrockConverseAdjudicator(c, t, creds, 1, () => at, _ => ())

  private def envelope(text: String, stop: String = "end_turn"): Array[Byte] =
    ujson
      .write(
        ujson.Obj(
          "output" -> ujson.Obj(
            "message" -> ujson.Obj(
              "role" -> "assistant",
              "content" -> ujson.Arr(ujson.Obj("text" -> text))
            )
          ),
          "stopReason" -> stop,
          "usage" -> ujson.Obj("inputTokens" -> 10, "outputTokens" -> 20, "totalTokens" -> 30)
        )
      )
      .getBytes(UTF_8)

  private def ok(body: Array[Byte]) = HttpOutcome.Response(200, Map.empty, body)

  // the PROBABILISTIC band pair of AdjudicationSuite (two DBLP mentions, no identifiers)
  private val bandAll = ErFixtures.researcherPolicy.copy(
    policyVersion = "er-resolution-v1.t1.researcher",
    thresholdSet = "t1",
    accept = 1.0,
    reject = 0.0,
    llmMin = 0.0,
    llmMax = 1.0
  )
  private val data = ErFixtures.Data(
    Vector(
      ErFixtures.work(
        "conf/fix/P1",
        "Streaming Graph Sketches.",
        Some("10.1000/p1"),
        Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
      ),
      ErFixtures.work(
        "conf/fix/P2",
        "Sketching Dynamic Graphs.",
        Some("10.1000/p2"),
        Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
      )
    ),
    candidatePairs = Vector("mention:dblp:conf/fix/P1#1" -> "mention:dblp:conf/fix/P2#1")
  )
  private lazy val v = ErFixtures.verified(data)
  private lazy val input: AdjudicationInput =
    val p = Resolver.pairs(v, RESEARCHER).head
    Resolver.adjudicationInput(
      v,
      ErFixtures.ctx(RESEARCHER, Some(bandAll)),
      p,
      p.candidate.get.value.features,
      IdComparison.of(RESEARCHER, SideIds.of(p.a, Vector.empty), SideIds.of(p.b, Vector.empty))
    )
  private def decide(a: Adjudicator, max: Int = 200): Decided =
    ErFixtures.byRefs(
      Resolver.decide(v, ErFixtures.ctx(RESEARCHER, Some(bandAll), a, llmMaxPairs = max)),
      "mention:dblp:conf/fix/P1#1",
      "mention:dblp:conf/fix/P2#1"
    )
  private def result(t: LlmTransport): AdjudicationResult =
    Adjudication.run(adapter(t), LlmCache(), input)

  test("ER-9 SigV4: the published AWS example (IAM ListUsers, 2015-08-30) is reproduced exactly") {
    val secret = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"
    val creds = AwsCredentials("AKIDEXAMPLE", secret, None)
    assertEquals(
      SigV4.hex(SigV4.signingKey(secret, "20150830", "us-east-1", "iam")),
      "c4afb1cc5771d871763a393e44b703571b55cc28424d1a5e86da6ed3c154a4b9"
    )
    val s = SigV4.sign(
      "GET",
      URI("https://iam.amazonaws.com/?Action=ListUsers&Version=2010-05-08"),
      Vector("content-type" -> "application/x-www-form-urlencoded; charset=utf-8"),
      Array.emptyByteArray,
      creds,
      "us-east-1",
      "iam",
      Instant.parse("2015-08-30T12:36:00Z")
    )
    assertEquals(
      s.canonicalRequest,
      Vector(
        "GET",
        "/",
        "Action=ListUsers&Version=2010-05-08",
        "content-type:application/x-www-form-urlencoded; charset=utf-8\nhost:iam.amazonaws.com\n" +
          "x-amz-date:20150830T123600Z\n",
        "content-type;host;x-amz-date",
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
      ).mkString("\n")
    )
    assertEquals(
      SigV4.sha256Hex(s.canonicalRequest.getBytes(UTF_8)),
      "f536975d06c0309214f805bb90ccff089219ecd68b2577efef23edd43b7e1a59"
    )
    assertEquals(s.signature, "5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7")
    assert(!s.headers.exists(_._2.contains(secret)), "the secret never appears in a header")
  }

  test("ER-9 request rendering: Converse URI, body and signed headers (self-consistent)") {
    val t = FixtureTransport((_, _) => ok(envelope("{}")))
    val a = adapter(t)
    val call = a.signedCall(Adjudication.PromptText, input, fakeCreds)
    assertEquals(call.method, "POST")
    assertEquals(
      call.uri.toString,
      "https://bedrock-runtime.us-east-1.amazonaws.com/model/fixture.model-id%3A0/converse"
    )
    // the canonical URI encodes the already-encoded path once more (non-S3 services)
    assertEquals(SigV4.canonicalUri(call.uri), "/model/fixture.model-id%253A0/converse")
    val body = ujson.read(new String(call.body, UTF_8))
    assertEquals(body("system")(0)("text").str, Adjudication.PromptText)
    assertEquals(body("messages")(0)("role").str, "user")
    assertEquals(body("messages")(0)("content")(0)("text").str, Adjudication.inputJson(input))
    assertEquals(body("inferenceConfig")("maxTokens").num, 512.0)
    assertEquals(body("inferenceConfig")("temperature").num, 0.0)
    val h = call.headers.toMap
    assertEquals(h("x-amz-date"), "20260102T030405Z")
    assertEquals(h("host"), "bedrock-runtime.us-east-1.amazonaws.com")
    val auth = h("authorization")
    assert(
      auth.startsWith(
        "AWS4-HMAC-SHA256 Credential=AKIDFIXTUREONLY/20260102/us-east-1/bedrock/aws4_request, " +
          "SignedHeaders=accept;content-type;host;x-amz-date, Signature="
      ),
      auth
    )
    // self-consistent: re-signing the same request gives the same signature; another body does not
    val again = SigV4.sign(
      "POST",
      call.uri,
      Vector("content-type" -> "application/json", "accept" -> "application/json"),
      call.body,
      fakeCreds,
      "us-east-1",
      "bedrock",
      at
    )
    assert(auth.endsWith(s"Signature=${again.signature}"), auth)
    val other = SigV4.sign(
      "POST",
      call.uri,
      Vector("content-type" -> "application/json", "accept" -> "application/json"),
      "{}".getBytes(UTF_8),
      fakeCreds,
      "us-east-1",
      "bedrock",
      at
    )
    assertNotEquals(other.signature, again.signature)
    assert(!call.headers.exists(_._2.contains(fakeCreds.secretAccessKey)))
    assertEquals(fakeCreds.toString, "AwsCredentials(<redacted>)")
    // a session token is sent and signed
    val session = AwsCredentials("AKIDFIXTUREONLY", "fixture-secret", Some("fixture-token"))
    val sc = a.signedCall(Adjudication.PromptText, input, session)
    val sh: Map[String, String] = sc.headers.toMap
    assertEquals(sh.get("x-amz-security-token"), Some("fixture-token"))
    assert(sh.get("authorization").exists(_.contains("x-amz-security-token")), sh)
  }

  test("ER-9 successful accept, reject and abstain through the existing validator") {
    def withDecision(d: String) =
      FixtureTransport((_, _) => ok(envelope(Doubles.valid(input, decision = d))))
    val acc = result(withDecision("accept"))
    assertEquals((acc.outcome, acc.code), (MatchOutcome.ACCEPTED, "LLM_ACCEPT"))
    val rej = result(withDecision("reject"))
    assertEquals((rej.outcome, rej.code), (MatchOutcome.REJECTED, "LLM_REJECT"))
    val abs = result(withDecision("abstain"))
    assertEquals((abs.outcome, abs.code), (MatchOutcome.UNRESOLVED, "LLM_ABSTAINED"))
    // the whole decision path: LLM_ADJUDICATED with the adapter's model label
    val d = decide(adapter(withDecision("accept")))
    assertEquals(d.path, MatchPath.LLM_ADJUDICATED)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    assertEquals(
      d.decision.modelOrPromptVersion,
      Some("er-adjudicate-prompt-v1:fixture-bedrock-label-v1")
    )
  }

  test("ER-9 fail closed: envelope, schema, invented identifier, HTTP status, refusal") {
    def r(o: HttpOutcome): AdjudicationResult = result(FixtureTransport((_, _) => o))
    val cases = Vector(
      ok("not json".getBytes(UTF_8)) -> "LLM_MALFORMED_ENVELOPE",
      ok("""{"output":{},"output":{}}""".getBytes(UTF_8)) -> "LLM_MALFORMED_ENVELOPE",
      ok(envelope(Doubles.valid(input), stop = "max_tokens")) -> "LLM_MALFORMED_ENVELOPE",
      ok(envelope(Doubles.valid(input), stop = "guardrail_intervened")) -> "LLM_REFUSED",
      ok(envelope(Doubles.valid(input), stop = "content_filtered")) -> "LLM_REFUSED",
      ok("""{"stopReason":"end_turn"}""".getBytes(UTF_8)) -> "LLM_MALFORMED_ENVELOPE",
      ok(envelope("{\"decision\":\"accept\"}")) -> "LLM_INVALID_OUTPUT",
      ok(envelope("I think they are the same person.")) -> "LLM_INVALID_OUTPUT",
      ok(envelope(Doubles.valid(input, ids = "[\"orcid:0000-0001-0000-0000\"]"))) ->
        "LLM_INVENTED_IDENTIFIER",
      HttpOutcome.Response(400, Map("x-amzn-errortype" -> "ValidationException:x"), Array()) ->
        "LLM_HTTP_CLIENT_ERROR",
      HttpOutcome.Response(403, Map.empty, Array()) -> "LLM_HTTP_CLIENT_ERROR",
      HttpOutcome.Response(429, Map.empty, Array()) -> "LLM_THROTTLED",
      HttpOutcome.Response(302, Map.empty, Array()) -> "LLM_HTTP_UNEXPECTED_STATUS",
      HttpOutcome.Response(500, Map.empty, Array()) -> "LLM_HTTP_SERVER_ERROR",
      HttpOutcome.Response(503, Map.empty, Array()) -> "LLM_HTTP_SERVER_ERROR",
      HttpOutcome.TimedOut("fixture") -> "LLM_TIMEOUT",
      HttpOutcome.Failed("fixture") -> "LLM_TRANSPORT_ERROR"
    )
    cases.foreach { (o, code) =>
      val x = r(o)
      assertEquals(x.code, code, o.toString)
      assertNotEquals(x.outcome, MatchOutcome.ACCEPTED, o.toString)
    }
    // the decision path: an adapter failure is UNRESOLVED on the PROBABILISTIC path, not cached
    val d =
      decide(adapter(FixtureTransport((_, _) => HttpOutcome.Response(429, Map.empty, Array()))))
    assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
    assertEquals(d.decision.reasonCodes, Vector("LLM_THROTTLED"))
    assertEquals(d.path, MatchPath.PROBABILISTIC)
  }

  test("ER-9 retries: only after 5xx, timeout or transport failure; bounded; never after 4xx") {
    def calls(o: HttpOutcome): Int =
      val t = FixtureTransport((_, _) => o)
      result(t)
      t.calls.size
    assertEquals(calls(HttpOutcome.Response(500, Map.empty, Array())), 3, "1 + maxRetries 2")
    assertEquals(calls(HttpOutcome.TimedOut("x")), 3)
    assertEquals(calls(HttpOutcome.Failed("x")), 3)
    assertEquals(calls(HttpOutcome.Response(429, Map.empty, Array())), 1, "no retry on 4xx")
    assertEquals(calls(HttpOutcome.Response(400, Map.empty, Array())), 1)
    assertEquals(calls(ok("not json".getBytes(UTF_8))), 1, "no retry on a malformed reply")
    // a 5xx followed by success: two calls, valid answer
    val t = FixtureTransport((_, i) =>
      if i == 0 then HttpOutcome.Response(503, Map.empty, Array())
      else ok(envelope(Doubles.valid(input)))
    )
    assertEquals(result(t).code, "LLM_ACCEPT")
    assertEquals(t.calls.size, 2)
    // maxRetries 0: one call only; the configured timeout is passed to every attempt
    val t0 = FixtureTransport((_, _) => HttpOutcome.TimedOut("x"))
    Adjudication.run(adapter(t0, cfg.copy(maxRetries = 0)), LlmCache(), input)
    assertEquals(t0.calls.size, 1)
    assertEquals(t0.timeouts.toVector, Vector(Duration.ofMillis(5000)))
    // backoff is requested between attempts (fixture sleeper records it)
    val slept = mutable.ArrayBuffer.empty[Long]
    val tb = FixtureTransport((_, _) => HttpOutcome.Failed("x"))
    Adjudication.run(
      BedrockConverseAdjudicator(
        cfg.copy(retryBackoffMs = 100),
        tb,
        FakeCreds,
        1,
        () => at,
        slept += _
      ),
      LlmCache(),
      input
    )
    assertEquals(slept.toVector, Vector(100L, 200L))
  }

  test("ER-9 cache: a hit is replayed without a call; the model label is part of the key") {
    val t = FixtureTransport((_, _) => ok(envelope(Doubles.valid(input))))
    val cache = LlmCache()
    val a = adapter(t)
    assertEquals(Adjudication.run(a, cache, input).code, "LLM_ACCEPT")
    assertEquals(Adjudication.run(a, cache, input).code, "LLM_ACCEPT")
    assertEquals(t.calls.size, 1, "second call is a cache hit")
    val other = adapter(t, cfg.copy(modelVersionLabel = "fixture-bedrock-label-v2"))
    Adjudication.run(other, cache, input)
    assertEquals(t.calls.size, 2, "another model label misses")
    // failures are never cached
    val f = FixtureTransport((_, _) => HttpOutcome.Response(429, Map.empty, Array()))
    val c2 = LlmCache()
    Adjudication.run(adapter(f), c2, input)
    Adjudication.run(adapter(f), c2, input)
    assertEquals(f.calls.size, 2)
    assertEquals(c2.all, Vector.empty)
  }

  test("ER-9 no credentials and the budget: nothing is sent") {
    val t = FixtureTransport((_, _) => ok(envelope(Doubles.valid(input))))
    val r = Adjudication.run(adapter(t, creds = NoCreds), LlmCache(), input)
    assertEquals(r.code, "LLM_UNAVAILABLE")
    assertEquals(t.calls.size, 0)
    val d = decide(adapter(t), max = 0)
    assertEquals(d.decision.reasonCodes, Vector("LLM_BUDGET"))
    assertEquals(t.calls.size, 0)
  }

  // ------------------------------------------------------------------ configuration

  private val goodConfig: ujson.Obj = ujson.Obj(
    "schemaVersion" -> AdapterConfig.Schema,
    "provider" -> AdapterConfig.Provider,
    "dialect" -> AdapterConfig.Dialect,
    "region" -> "eu-west-1",
    "modelId" -> "fixture.model-id:0",
    "endpoint" -> "https://bedrock-runtime.eu-west-1.amazonaws.com",
    "modelVersionLabel" -> "fixture.model-id:0",
    "timeoutMs" -> 30000,
    "connectTimeoutMs" -> 5000,
    "maxResponseBytes" -> 65536,
    "maxRetries" -> 1,
    "retryBackoffMs" -> 500,
    "maxOutputTokens" -> 512
  )

  test("ER-9 unconfigured or partial configuration is refused (no defaults)") {
    val okc = AdapterConfig.parse(ujson.write(goodConfig))
    assert(okc.isRight, okc.toString)
    assertEquals(
      okc.toOption.get.endpoint.toString,
      "https://bedrock-runtime.eu-west-1.amazonaws.com"
    )
    def without(k: String) = ujson.Obj.from(goodConfig.value.filterNot(_._1 == k))
    AdapterConfig.Keys.foreach { k =>
      val r = AdapterConfig.parse(ujson.write(without(k)))
      assert(r.left.exists(_.exists(_.contains("missing keys"))), s"$k: $r")
    }
    def withV(k: String, v: ujson.Value) = ujson.Obj.from(goodConfig.value.toMap.updated(k, v))
    Vector(
      "endpoint" -> ujson.Str("http://bedrock-runtime.eu-west-1.amazonaws.com"),
      "endpoint" -> ujson.Str("https://bedrock-runtime.eu-west-1.amazonaws.com/x?y=1"),
      "endpoint" -> ujson.Str("https://user:pw@example.invalid"),
      // ER-9c: host bound to the configured region, no explicit port other than 443
      "endpoint" -> ujson.Str("https://bedrock-runtime.us-east-1.amazonaws.com"),
      "endpoint" -> ujson.Str("https://example.invalid"),
      "endpoint" -> ujson.Str("https://bedrock-runtime.eu-west-1.amazonaws.com.evil.invalid"),
      "endpoint" -> ujson.Str("https://bedrock-runtime.eu-west-1.amazonaws.com:8443"),
      "endpoint" -> ujson.Str("https://bedrock-runtime.eu-west-1.amazonaws.com/#f"),
      "modelVersionLabel" -> ujson.Str("fixture-bedrock-label-v1"),
      "connectTimeoutMs" -> ujson.Num(50000),
      "connectTimeoutMs" -> ujson.Num(10),
      "maxResponseBytes" -> ujson.Num(10),
      "maxResponseBytes" -> ujson.Num(2000000),
      "schemaVersion" -> ujson.Str("er-llm-adapter-config-v1"),
      "region" -> ujson.Str(""),
      "modelId" -> ujson.Str(""),
      "provider" -> ujson.Str("openai"),
      "dialect" -> ujson.Str("invoke-model"),
      "modelVersionLabel" -> ujson.Str("none-unavailable"),
      "modelVersionLabel" -> ujson.Str("x" * 80),
      "timeoutMs" -> ujson.Num(10),
      "maxRetries" -> ujson.Num(9),
      "maxOutputTokens" -> ujson.Str("512")
    ).foreach((k, v) => assert(AdapterConfig.parse(ujson.write(withV(k, v))).isLeft, s"$k=$v"))
    assert(AdapterConfig.parse(ujson.write(withV("extra", ujson.Str("x")))).isLeft)
    assert(AdapterConfig.parse("""{"a":1,"a":2}""").isLeft)
    // RunResolution: the adapter needs its config, and a config needs the adapter
    def parse(extra: String*) =
      RunResolution.parseArgs(
        Vector(
          "--kind",
          "RESEARCHER",
          "--config",
          "c.conf",
          "--out",
          "o",
          "--code-revision",
          "0" * 40
        ) ++ extra ++ Vector("a", "b")
      )
    assert(parse().isRight)
    assertEquals(parse().toOption.get.adjudicator, "none-unavailable")
    assert(parse("--adjudicator", "bedrock-converse").isLeft)
    assert(parse("--adapter-config", "x.json").isLeft)
    assert(parse("--adjudicator", "openai").isLeft)
    assert(parse("--adjudicator", "bedrock-converse", "--adapter-config", "x.json").isRight)
  }

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  test("ER-9 a run with the adapter records its identity; evaluation refuses adapter runs") {
    val dirs = ReviewFixtures.writeRuns(Files.createTempDirectory("er9-adapter-runs"))
    val conf = Files.createTempFile("er9-adapter", ".json")
    Files.write(conf, ujson.write(goodConfig).getBytes(UTF_8))
    val args = Vector(
      "--kind",
      "RESEARCHER",
      "--config",
      policyFile("er-resolution-v1.p0r12.researcher.conf").toString,
      "--out",
      Files.createTempDirectory("er9-out").resolve("r").toString,
      "--code-revision",
      "0" * 40,
      "--tree-state",
      "dirty",
      "--adjudicator",
      "bedrock-converse",
      "--adapter-config",
      conf.toString
    ) ++ dirs.map(_.toString)
    val a = ReviewFixtures.right(RunResolution.parseArgs(args))
    val t = FixtureTransport((_, _) => ok(envelope(Doubles.valid(input))))
    val adj = ReviewFixtures.right(RunResolution.adjudicatorFor(a, t, FakeCreds))
    assert(adj.isInstanceOf[BedrockConverseAdjudicator])
    val out = ReviewFixtures.right(RunResolution.resolve(a, adj, Vector.empty))
    val manifestBytes = out.files.find(_._1 == RunOutputs.ManifestFile).get._2
    val m = ReviewFixtures.right(Wire.decode[RunManifest](new String(manifestBytes, UTF_8).trim))
    val p = m.parameters
    assertEquals(p.get("er.adjudicatorModelVersion"), Some("fixture.model-id:0"))
    // ER-9c: configured connect timeout, response limit and config schema are recorded
    assertEquals(p.get("er.adjudicatorConnectTimeoutMs"), Some("5000"))
    assertEquals(p.get("er.adjudicatorMaxResponseBytes"), Some("65536"))
    assertEquals(p.get("er.adjudicatorConfigSchema"), Some("er-llm-adapter-config-v2"))
    assertEquals(
      p.get("er.adjudicatorImplementation"),
      Some(classOf[BedrockConverseAdjudicator].getName)
    )
    assertEquals(p.get("er.adjudicatorImplementationCoverage"), Some("er-module-code-digest"))
    assertEquals(p.get("er.adjudicatorProvider"), Some("aws-bedrock-runtime"))
    assertEquals(p.get("er.adjudicatorDialect"), Some("converse"))
    assertEquals(p.get("er.adjudicatorModelId"), Some("fixture.model-id:0"))
    assertEquals(p.get("er.adjudicatorRegion"), Some("eu-west-1"))
    assertEquals(
      p.get("er.adjudicatorEndpointHost"),
      Some("bedrock-runtime.eu-west-1.amazonaws.com")
    )
    assertEquals(p.get("er.adjudicatorTimeoutMs"), Some("30000"))
    assertEquals(p.get("er.adjudicatorMaxRetries"), Some("1"))
    assertEquals(p.get("er.adjudicatorMaxConcurrentCalls"), Some("1"))
    assert(p.get("er.adjudicatorConfigSha256").exists(_.length == 64))
    assert(p.get("er.adjudicatorPromptSha256").exists(_.length == 64))
    // no credential anywhere in the run's files
    out.files.foreach((n, b) => assert(!new String(b, UTF_8).contains("fixture-secret"), n))
    // evaluation still refuses every run that is not none-unavailable (binding incomplete)
    assert(AdjudicatorIdentity.evaluationFindings(m.runId.value, p).nonEmpty)
    // the default run has none of the adapter keys
    val a0 = ReviewFixtures.right(
      RunResolution.parseArgs(
        args.filterNot(s =>
          s == "--adjudicator" || s == "bedrock-converse" || s == "--adapter-config" || s == conf.toString
        )
      )
    )
    assertEquals(
      ReviewFixtures.right(RunResolution.adjudicatorFor(a0, t, FakeCreds)),
      Adjudicator.Unavailable
    )
  }

  // ------------------------------------------------------------------ ER-9c (p0r10)

  test("ER-9c 1: an oversize response body is refused, never retried, never cached") {
    val small = cfg.copy(maxResponseBytes = 1024)
    val bigBody = envelope(Doubles.valid(input) + (" " * 2000))
    assert(bigBody.length > 1024)
    val t = FixtureTransport((_, _) => ok(bigBody))
    val cache = LlmCache()
    val r = Adjudication.run(adapter(t, small), cache, input)
    assertEquals(r.code, "LLM_RESPONSE_TOO_LARGE")
    assertEquals(r.outcome, MatchOutcome.UNRESOLVED)
    assertEquals(t.calls.size, 1, "no retry")
    assertEquals(cache.all, Vector.empty)
    // a transport that stops reading at the limit reports TooLarge: same code
    val t2 = FixtureTransport((_, _) => HttpOutcome.TooLarge(1024))
    assertEquals(
      Adjudication.run(adapter(t2, small), LlmCache(), input).code,
      "LLM_RESPONSE_TOO_LARGE"
    )
    // the JDK transport's bounded reader (in-memory stream; no socket): never beyond limit + 1
    val okBytes = Array.fill[Byte](1024)(65)
    assertEquals(
      JdkHttpTransport.readBounded(java.io.ByteArrayInputStream(okBytes), 1024).map(_.length),
      Right(1024)
    )
    val consumed = java.util.concurrent.atomic.AtomicLong(0L)
    val endless = new java.io.InputStream:
      def read(): Int =
        consumed.incrementAndGet()
        65
      override def read(b: Array[Byte], off: Int, len: Int): Int =
        consumed.addAndGet(len.toLong)
        java.util.Arrays.fill(b, off, off + len, 65.toByte)
        len
    assert(JdkHttpTransport.readBounded(endless, 1024).isLeft)
    assert(consumed.get <= 1024 + 8192, s"read ${consumed.get} bytes of an endless body")
  }

  test("ER-9c 1: a slow transport is cut at the hard per-attempt deadline") {
    val fast = cfg.copy(timeoutMs = 100, maxRetries = 1)
    val slow = FixtureTransport((_, _) =>
      Thread.sleep(5000)
      ok(envelope(Doubles.valid(input)))
    )
    val t0 = System.nanoTime()
    val r = Adjudication.run(adapter(slow, fast), LlmCache(), input)
    val ms = (System.nanoTime() - t0) / 1000000
    assertEquals(r.code, "LLM_TIMEOUT")
    assertEquals(slow.calls.size, 2, "1 + maxRetries attempts, each cut at the deadline")
    assert(ms < 2000, s"took $ms ms; the deadline is 100 ms per attempt")
  }

  test("ER-9c 4: an interrupt is not retried; the flag is restored; LLM_INTERRUPTED") {
    try
      val t = FixtureTransport((_, _) => HttpOutcome.Interrupted("fixture"))
      val r = Adjudication.run(adapter(t, cfg.copy(maxRetries = 3)), LlmCache(), input)
      assertEquals(r.code, "LLM_INTERRUPTED")
      assertEquals(r.outcome, MatchOutcome.UNRESOLVED)
      assertEquals(t.calls.size, 1, "no retry after an interrupt")
      assert(Thread.interrupted(), "the interrupt flag is restored")
      // an already interrupted caller: nothing is sent
      val t2 = FixtureTransport((_, _) => ok(envelope(Doubles.valid(input))))
      Thread.currentThread().interrupt()
      assertEquals(Adjudication.run(adapter(t2), LlmCache(), input).code, "LLM_INTERRUPTED")
      assertEquals(t2.calls.size, 0)
      assert(Thread.interrupted())
      // an interrupt during the retry backoff stops too
      val t3 = FixtureTransport((_, _) => HttpOutcome.Failed("x"))
      val backoffInterrupts = BedrockConverseAdjudicator(
        cfg.copy(maxRetries = 3),
        t3,
        FakeCreds,
        1,
        () => at,
        _ => throw InterruptedException("fixture")
      )
      assertEquals(Adjudication.run(backoffInterrupts, LlmCache(), input).code, "LLM_INTERRUPTED")
      assertEquals(t3.calls.size, 1)
      assert(Thread.interrupted())
      // an interrupted run writes nothing
      val dirs = ReviewFixtures.writeRuns(Files.createTempDirectory("er9c-int"))
      val out = Files.createTempDirectory("er9c-int-out").resolve("r")
      val args = Vector(
        "--kind",
        "WORK",
        "--config",
        policyFile("er-resolution-v1.p0r12.work.conf").toString,
        "--out",
        out.toString,
        "--code-revision",
        "0" * 40,
        "--tree-state",
        "dirty"
      ) ++ dirs.map(_.toString)
      Thread.currentThread().interrupt()
      val run = RunResolution.run(args)
      assert(Thread.interrupted())
      assert(run.left.exists(_.exists(_.contains("interrupted"))), run.toString)
      assert(!Files.exists(out), "no output written")
    finally Thread.interrupted()
  }

  test("ER-9c 3, 5: endpoint host binding, derived label, connect timeout, redacted call") {
    import AdapterConfig.{derivedLabel, endpointOf}
    assertEquals(
      endpointOf("https://bedrock-runtime.eu-west-1.amazonaws.com:443/", "eu-west-1").map(
        _.toString
      ),
      Right("https://bedrock-runtime.eu-west-1.amazonaws.com")
    )
    assert(endpointOf("https://bedrock-runtime-fips.us-east-1.amazonaws.com", "us-east-1").isRight)
    assert(endpointOf("https://bedrock-runtime-fips.us-east-1.amazonaws.com", "us-west-2").isLeft)
    assert(endpointOf("https://BEDROCK-RUNTIME.eu-west-1.amazonaws.com", "eu-west-1").isRight)
    assert(endpointOf("https://bedrock.eu-west-1.amazonaws.com", "eu-west-1").isLeft)
    // labels: equal to a short model ID; derived and distinct for long ones
    assertEquals(derivedLabel("fixture.model-id:0"), "fixture.model-id:0")
    val a = "anthropic.claude-3-5-sonnet-20240620-v1:0"
    val b = "anthropic.claude-3-5-sonnet-20240620-v2:0"
    assert(a.length > Adjudication.MaxModelVersionLength)
    assertEquals(derivedLabel(a).length, Adjudication.MaxModelVersionLength)
    assertNotEquals(derivedLabel(a), derivedLabel(b))
    assert(scholarchain.core.provenance.Provenance.isLabel(derivedLabel(a)))
    val arn = "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.fixture.model-v1:0"
    assert(scholarchain.core.provenance.Provenance.isLabel(derivedLabel(arn)), derivedLabel(arn))
    // the production transport is built from the configured connect timeout and limit
    assert(RunResolution.jdkTransport(cfg).isInstanceOf[JdkHttpTransport])
    val ids = adapter(FixtureTransport((_, _) => ok(Array()))).identityParameters
    assertEquals(ids.get("er.adjudicatorConnectTimeoutMs"), Some(cfg.connectTimeoutMs.toString))
    assertEquals(ids.get("er.adjudicatorMaxResponseBytes"), Some(cfg.maxResponseBytes.toString))
    // HttpCall.toString never shows the signature or the session token
    val session = AwsCredentials("AKIDFIXTUREONLY", "fixture-secret", Some("fixture-token"))
    val call = adapter(FixtureTransport((_, _) => ok(Array())))
      .signedCall(Adjudication.PromptText, input, session)
    val s = call.toString
    assert(!s.contains("Signature=") && !s.contains("fixture-token"), s)
    assert(s.contains("authorization: <redacted>") && s.contains("x-amz-date: 20260102T030405Z"), s)
    assert(s.contains(s"body ${call.body.length} bytes"), s)
  }

  // ------------------------------------------------------------------ ER-9d (p0r11)

  /** A transport that IGNORES cancellation: every send blocks until [[release]] opens and swallows
    * every interrupt meanwhile. Counts the sends that started and finished.
    */
  private final class StuckTransport extends LlmTransport:
    val release = java.util.concurrent.CountDownLatch(1)
    val started = java.util.concurrent.atomic.AtomicInteger(0)
    val finished = java.util.concurrent.atomic.AtomicInteger(0)
    @volatile var answer: HttpOutcome = HttpOutcome.Failed("stuck fixture")
    def send(call: HttpCall, timeout: Duration): HttpOutcome =
      started.incrementAndGet()
      var done = false
      while !done do
        try
          release.await()
          done = true
        catch case _: InterruptedException => () // ignored on purpose
      finished.incrementAndGet()
      answer

  private def attemptThreads(): Int =
    Thread.getAllStackTraces.keySet.toArray.count {
      case t: Thread => t.getName == "er-llm-adapter-attempt" && t.isAlive
      case _         => false
    }

  private def eventually(what: String)(p: => Boolean): Unit =
    val end = System.nanoTime() + 10000000000L
    while !p && System.nanoTime() < end do Thread.sleep(5)
    assert(p, what)

  private def bounded(t: LlmTransport, c: AdapterConfig, n: Int): BedrockConverseAdjudicator =
    BedrockConverseAdjudicator(c, t, FakeCreds, n, () => at, _ => ())

  test("ER-9d 2: an abandoned worker keeps its slot; exhaustion fails closed; capacity recovers") {
    val stuck = StuckTransport()
    try
      val baseline = attemptThreads()
      val a = bounded(stuck, cfg.copy(timeoutMs = 100, maxRetries = 0), 1)
      assertEquals((a.availableSlots, a.liveWorkers), (1, 0))
      val cache = LlmCache()
      // the first call times out; its worker ignores the cancellation and keeps the slot
      val r1 = Adjudication.run(a, cache, input)
      assertEquals((r1.outcome, r1.code), (MatchOutcome.UNRESOLVED, "LLM_TIMEOUT"))
      assertEquals(stuck.started.get, 1)
      assertEquals((a.availableSlots, a.liveWorkers), (0, 1))
      // repeated calls: every one fails closed with the new code; no worker is started
      (1 to 6).foreach { i =>
        val r = Adjudication.run(a, cache, input)
        assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_CAPACITY_EXHAUSTED"), i)
        assert(Adjudication.AdapterFailureCodes.contains(r.code))
      }
      assertEquals(stuck.started.get, 1, "no replacement worker was spawned")
      assertEquals((a.availableSlots, a.liveWorkers), (0, 1))
      assert(attemptThreads() <= baseline + 1, s"${attemptThreads()} > $baseline + 1")
      assertEquals(cache.all, Vector.empty, "failures are never cached")
      // recovery: the abandoned worker finishes, its slot comes back, a call succeeds
      stuck.answer = ok(envelope(Doubles.valid(input)))
      stuck.release.countDown()
      eventually("the slot is released when the worker finishes")(
        a.availableSlots == 1 && a.liveWorkers == 0
      )
      assertEquals(stuck.finished.get, 1)
      val r2 = Adjudication.run(a, cache, input)
      assertEquals((r2.outcome, r2.code), (MatchOutcome.ACCEPTED, "LLM_ACCEPT"))
      assertEquals(stuck.started.get, 2)
      eventually("the successful worker released its slot")(a.availableSlots == 1)
    finally stuck.release.countDown()
  }

  test("ER-9d 2: a retry after an ignored cancellation never spawns a second worker") {
    val stuck = StuckTransport()
    try
      val a = bounded(stuck, cfg.copy(timeoutMs = 100, maxRetries = 3), 1)
      val t0 = System.nanoTime()
      val r = Adjudication.run(a, LlmCache(), input)
      val ms = (System.nanoTime() - t0) / 1000000
      // attempt 1 timed out; the retry found no free slot within its deadline and stopped there
      assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_CAPACITY_EXHAUSTED"))
      assertEquals(stuck.started.get, 1)
      assertEquals(a.liveWorkers, 1)
      assert(ms < 2000, s"took $ms ms; two 100 ms deadlines")
    finally stuck.release.countDown()
  }

  test("ER-9d 2: worker threads never exceed maxConcurrentCalls (sequential and concurrent)") {
    val stuck = StuckTransport()
    try
      val baseline = attemptThreads()
      val c = cfg.copy(timeoutMs = 50, maxRetries = 1)
      val a = bounded(stuck, c, 3)
      val codes = (1 to 8).map(_ => Adjudication.run(a, LlmCache(), input).code)
      assertEquals(stuck.started.get, 3)
      assertEquals((a.availableSlots, a.liveWorkers), (0, 3))
      assert(codes.forall(Set("LLM_TIMEOUT", "LLM_CAPACITY_EXHAUSTED")), codes.toString)
      assert(codes.drop(3).forall(_ == "LLM_CAPACITY_EXHAUSTED"), codes.toString)
      // concurrent callers on a second adapter with bound 2
      val b = bounded(stuck, c, 2)
      val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
      try
        val fs = (1 to 16).map(_ =>
          pool.submit(new java.util.concurrent.Callable[String]:
            def call(): String = Adjudication.run(b, LlmCache(), input).code)
        )
        val out = fs.map(_.get(30, java.util.concurrent.TimeUnit.SECONDS))
        assert(out.forall(Set("LLM_TIMEOUT", "LLM_CAPACITY_EXHAUSTED")), out.toString)
      finally pool.shutdownNow()
      assertEquals(stuck.started.get, 3 + 2, "bound 2: at most two more workers")
      assertEquals(b.liveWorkers, 2)
      assert(attemptThreads() <= baseline + 5, s"${attemptThreads()} > $baseline + 5")
      stuck.release.countDown()
      eventually("every slot recovers")(
        a.availableSlots == 3 && b.availableSlots == 2 && a.liveWorkers + b.liveWorkers == 0
      )
      assertEquals(stuck.finished.get, 5)
    finally stuck.release.countDown()
  }

  test(
    "ER-9d 2: a cooperative transport frees its slot, so its retry runs (no spurious exhaustion)"
  ) {
    val slow = FixtureTransport((_, _) =>
      Thread.sleep(5000) // interruptible: honours the cancellation
      ok(envelope(Doubles.valid(input)))
    )
    val a = bounded(slow, cfg.copy(timeoutMs = 100, maxRetries = 2), 1)
    (1 to 3).foreach { i =>
      assertEquals(Adjudication.run(a, LlmCache(), input).code, "LLM_TIMEOUT", i)
    }
    assertEquals(slow.calls.size, 9, "3 calls x (1 + maxRetries 2) attempts, each with a worker")
    eventually("the slot comes back")(a.availableSlots == 1 && a.liveWorkers == 0)
  }
