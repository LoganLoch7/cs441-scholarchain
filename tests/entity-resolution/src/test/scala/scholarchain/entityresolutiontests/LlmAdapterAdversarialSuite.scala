package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.resolve.{AdapterConfig, Adjudication, AdjudicationInput}
import scholarchain.entityresolution.resolve.{AdjudicationResult, Adjudicator, AdjudicatorIdentity}
import scholarchain.entityresolution.resolve.{AdjudicatorReply, BedrockConverseAdjudicator}
import scholarchain.entityresolution.resolve.{CodeIdentity, HttpOutcome, LlmCache, MatchPath}
import scholarchain.entityresolution.resolve.{RunOutputs, RunResolution, SigV4}
import scholarchain.entityresolutiontests.AdapterKit.*
import scholarchain.entityresolutiontests.ErKit.*

// ER-9 (SPEC 27.4), independent adversarial coverage of the bedrock-converse adapter. OFFLINE ONLY:
// every call goes to AdapterKit.FixtureTransport; credentials are obviously fake and injected
// through a provider (the environment is never read); JdkHttpTransport is never constructed and
// RunResolution.run is never invoked with the adapter (only parseArgs / adjudicatorFor / resolve).
class LlmAdapterAdversarialSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val m = mention("conf/et/Ad1")
  private val a = oaAuthor("W9910000001")

  // one name-only researcher pair: PROBABILISTIC, in the LLM band under the wide policy
  private val data = Data(
    Vector(dblpWork("conf/et/Ad1", "Adapter Paper One", None, Vector("Eva Adapter" -> noIds))),
    sourceWorks =
      Vector(oaWork("W9910000001", "Another Adapter Title", None, Vector("Eva Adapter" -> noIds))),
    candidatePairs = Vector(m -> a)
  )

  private lazy val input: AdjudicationInput =
    val adj = ScriptedAdjudicator("et-capture-double", _ => AdjudicatorReply.Timeout)
    decide(data, ctx(R, policy = Some(widePolicy(R)), adjudicator = adj))
    assertEquals(adj.seen.size, 1, "precondition: the pair is in the LLM band")
    adj.seen.head

  private def run(adj: Adjudicator, cache: LlmCache = LlmCache()): AdjudicationResult =
    Adjudication.run(adj, cache, input)

  private def body(decision: String) = ok(envelope(output(input, decision)))

  // ------------------------------------------------------------------ request rendering, SigV4

  test("SigV4: the published AWS signing-key example is reproduced") {
    val k =
      SigV4.signingKey("wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "20150830", "us-east-1", "iam")
    assertEquals(SigV4.hex(k), "c4afb1cc5771d871763a393e44b703571b55cc28424d1a5e86da6ed3c154a4b9")
  }

  test(
    "request: POST to /model/<encoded modelId>/converse with the fixed prompt and temperature 0"
  ) {
    val ad = adapter(always(body("accept")))
    val call = ad.signedCall(Adjudication.PromptText, input, fakeCreds)
    assertEquals(call.method, "POST")
    assertEquals(
      call.uri.toString,
      "https://bedrock-runtime.us-east-1.amazonaws.com/model/anthropic.et-fake-model-v1%3A0/converse"
    )
    assert(SigV4.canonicalUri(call.uri).contains("%253A0"), SigV4.canonicalUri(call.uri))
    val js = ujson.read(new String(call.body, UTF_8))
    assertEquals(js("system")(0)("text").str, Adjudication.PromptText)
    assertEquals(js("messages").arr.size, 1)
    assertEquals(js("messages")(0)("role").str, "user")
    assertEquals(js("messages")(0)("content")(0)("text").str, Adjudication.inputJson(input))
    assertEquals(js("inferenceConfig")("temperature").num, 0.0)
    assertEquals(js("inferenceConfig")("maxTokens").num, 256.0)
    val h = call.headers.map((k, v) => k.toLowerCase -> v).toMap
    assertEquals(h.get("content-type"), Some("application/json"))
    assertEquals(h.get("accept"), Some("application/json"))
    assertEquals(h.get("host"), Some("bedrock-runtime.us-east-1.amazonaws.com"))
    assertEquals(h.get("x-amz-date"), Some("20261109T120000Z"))
    assertEquals(h.get("x-amz-security-token"), Some(FakeToken))
    val auth = h("authorization")
    assert(
      auth.startsWith(
        s"AWS4-HMAC-SHA256 Credential=$FakeAccessKey/20261109/us-east-1/bedrock/aws4_request, " +
          "SignedHeaders=accept;content-type;host;x-amz-date;x-amz-security-token, Signature="
      ),
      auth
    )
    assert(auth.split("Signature=")(1).matches("[0-9a-f]{64}"), auth)
    call.headers.foreach((k, v) => assert(!v.contains(FakeSecret), s"secret in header $k"))
  }

  test("request signing is deterministic for fixed time and credentials, and time-sensitive") {
    val ad = adapter(always(body("accept")))
    val c1 = ad.signedCall(Adjudication.PromptText, input, fakeCreds)
    val c2 = ad.signedCall(Adjudication.PromptText, input, fakeCreds)
    assertEquals(c1.headers, c2.headers)
    assert(java.util.Arrays.equals(c1.body, c2.body))
    val later = BedrockConverseAdjudicator(
      config,
      always(body("accept")),
      provider,
      1,
      () => at.plusSeconds(1)
    ).signedCall(Adjudication.PromptText, input, fakeCreds)
    def sig(hs: Vector[(String, String)]) = hs.find(_._1 == "authorization").get._2
    assertNotEquals(sig(later.headers), sig(c1.headers))
  }

  // ------------------------------------------------------------------ success mapping

  test("success: accept / reject / abstain map through the existing validator") {
    val cases = Vector(
      "accept" -> (MatchOutcome.ACCEPTED, "LLM_ACCEPT"),
      "reject" -> (MatchOutcome.REJECTED, "LLM_REJECT"),
      "abstain" -> (MatchOutcome.UNRESOLVED, "LLM_ABSTAINED")
    )
    cases.foreach { (d, expected) =>
      val t = always(body(d))
      val r = run(adapter(t))
      assertEquals((r.outcome, r.code), expected, d)
      assertEquals(t.calls.size, 1)
      assertEquals(t.timeouts.toVector, Vector(Duration.ofMillis(5000)))
    }
    val low = run(adapter(always(ok(envelope(output(input, "accept", confidence = 0.5))))))
    assertEquals((low.outcome, low.code), (MatchOutcome.UNRESOLVED, "LLM_ACCEPT_LOW_CONFIDENCE"))
  }

  test("success through the resolver: the decision path is LLM_ADJUDICATED") {
    val t = always(body("accept"))
    val ds = decide(data, ctx(R, policy = Some(widePolicy(R)), adjudicator = adapter(t)))
    val d = byRefs(ds, m, a)
    assertEquals(d.path, MatchPath.LLM_ADJUDICATED, d.decision.reasonCodes)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    assertEquals(t.calls.size, 1)
  }

  // ------------------------------------------------------------------ fail closed

  private def failsClosed(
      why: String,
      t: AdapterKit.FixtureTransport,
      code: String,
      calls: Int
  ): Unit =
    val cache = LlmCache()
    val r = run(adapter(t), cache)
    assertEquals(r.outcome, MatchOutcome.UNRESOLVED, s"$why: $r")
    assertEquals(r.code, code, s"$why: $r")
    assertEquals(t.calls.size, calls, s"$why: attempts")
    assertEquals(cache.all, Vector.empty, s"$why: a failure was cached")

  test("malformed envelopes are LLM_MALFORMED_ENVELOPE, never retried, never cached") {
    val text = output(input, "accept")
    val cases = Vector(
      "not JSON" -> ok("not json".getBytes(UTF_8)),
      "duplicate keys" -> ok(
        ("""{"stopReason":"end_turn","stopReason":"end_turn","output":{"message":{"role":""" +
          """"assistant","content":[{"text":"x"}]}}}""").getBytes(UTF_8)
      ),
      "max_tokens" -> ok(envelope(text, stop = "max_tokens")),
      "tool_use" -> ok(envelope(text, stop = "tool_use")),
      "no stopReason" -> ok(
        """{"output":{"message":{"role":"assistant","content":[]}}}""".getBytes(UTF_8)
      ),
      "two text blocks" -> ok(envelope(text, blocks = 2)),
      "no text block" -> ok(envelope(text, blocks = 0)),
      "user role" -> ok(envelope(text, role = "user")),
      "array body" -> ok("[]".getBytes(UTF_8))
    )
    cases.foreach((why, o) => failsClosed(why, always(o), "LLM_MALFORMED_ENVELOPE", 1))
  }

  test("schema-invalid output and invented identifiers fail closed and are not cached") {
    val cache = LlmCache()
    val r1 = run(adapter(always(ok(envelope("{}")))), cache)
    assertEquals((r1.outcome, r1.code), (MatchOutcome.UNRESOLVED, "LLM_INVALID_OUTPUT"))
    val invented = output(input, "accept", identifiers = Vector("orcid:0000-0002-1825-0097"))
    val r2 = run(adapter(always(ok(envelope(invented)))), cache)
    assertEquals((r2.outcome, r2.code), (MatchOutcome.UNRESOLVED, "LLM_INVENTED_IDENTIFIER"))
    assertEquals(cache.all, Vector.empty, "an invalid output was cached")
    assertEquals(cache.failures.size, 2, "invalid outputs are kept as uncached failure records")
  }

  test("refusals are LLM_REFUSED") {
    Vector("guardrail_intervened", "content_filtered").foreach { s =>
      failsClosed(s, always(ok(envelope(output(input, "accept"), stop = s))), "LLM_REFUSED", 1)
    }
  }

  test("4xx (incl. 429) and other statuses are never retried") {
    failsClosed("400", always(status(400)), "LLM_HTTP_CLIENT_ERROR", 1)
    failsClosed("403", always(status(403)), "LLM_HTTP_CLIENT_ERROR", 1)
    failsClosed("429", always(status(429)), "LLM_THROTTLED", 1)
    failsClosed("302", always(status(302)), "LLM_HTTP_UNEXPECTED_STATUS", 1)
    failsClosed("100", always(status(100)), "LLM_HTTP_UNEXPECTED_STATUS", 1)
  }

  test("5xx, timeout and transport errors: bounded retries with linear backoff, then UNRESOLVED") {
    val cases = Vector(
      ("500", status(500), "LLM_HTTP_SERVER_ERROR"),
      ("503", status(503), "LLM_HTTP_SERVER_ERROR"),
      ("timeout", HttpOutcome.TimedOut("fixture"), "LLM_TIMEOUT"),
      ("transport", HttpOutcome.Failed("fixture"), "LLM_TRANSPORT_ERROR")
    )
    cases.foreach { (why, o, code) =>
      val t = always(o)
      val sleeps = ArrayBuffer.empty[Long]
      val cache = LlmCache()
      val r = Adjudication.run(adapter(t, sleeps = sleeps), cache, input)
      assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, code), why)
      assertEquals(t.calls.size, 3, s"$why: maxRetries 2 means 3 attempts")
      assertEquals(sleeps.toVector, Vector(10L, 20L), s"$why: backoff")
      assertEquals(cache.all, Vector.empty)
    }
    // a transport that throws is a transport failure, not a crash
    val throwing = AdapterKit.FixtureTransport(_ => throw IllegalStateException("fixture"))
    failsClosed("throws", throwing, "LLM_TRANSPORT_ERROR", 3)
    // 5xx then success
    val t = AdapterKit.FixtureTransport(n => if n == 0 then status(502) else body("accept"))
    val r = run(adapter(t))
    assertEquals((r.outcome, r.code, t.calls.size), (MatchOutcome.ACCEPTED, "LLM_ACCEPT", 2))
    // maxRetries 0
    val t0 = always(status(500))
    val r0 = run(adapter(t0, cfg = config.copy(maxRetries = 0)))
    assertEquals((r0.code, t0.calls.size), ("LLM_HTTP_SERVER_ERROR", 1))
  }

  test("no credentials: nothing is sent, LLM_UNAVAILABLE") {
    val t = always(body("accept"))
    val creds = noCredentials
    val r = run(adapter(t, creds = creds))
    assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_UNAVAILABLE"))
    assertEquals(t.calls.size, 0)
    assertEquals(creds.calls, 1)
  }

  test("every failure through the resolver stays UNRESOLVED on the PROBABILISTIC path") {
    val failures = Vector(
      status(400),
      status(429),
      status(500),
      HttpOutcome.TimedOut("x"),
      HttpOutcome.Failed("x"),
      ok(envelope(output(input, "accept"), stop = "max_tokens")),
      ok(envelope(output(input, "accept"), stop = "guardrail_intervened"))
    )
    failures.foreach { o =>
      val ds = decide(data, ctx(R, policy = Some(widePolicy(R)), adjudicator = adapter(always(o))))
      val d = byRefs(ds, m, a)
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED, s"$o: ${d.decision.reasonCodes}")
      assertEquals(d.path, MatchPath.PROBABILISTIC, s"$o")
    }
  }

  test("an adapter failure code outside the adapter set is recorded as LLM_UNAVAILABLE") {
    val odd = ScriptedAdjudicator("et-odd-double", _ => AdjudicatorReply.Failed("LLM_ACCEPT", "x"))
    val r = run(odd)
    assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_UNAVAILABLE"))
  }

  // ------------------------------------------------------------------ cache, budget, concurrency

  test("failures are never cached; a valid answer is cached under the unchanged key") {
    val cache = LlmCache()
    val t = AdapterKit.FixtureTransport(n => if n == 0 then status(500) else body("reject"))
    val ad = adapter(t, cfg = config.copy(maxRetries = 0))
    assertEquals(run(ad, cache).code, "LLM_HTTP_SERVER_ERROR")
    assertEquals(run(ad, cache).code, "LLM_REJECT")
    assertEquals(t.calls.size, 2, "the failure was cached")
    val hit = run(ad, cache)
    assertEquals(hit.code, "LLM_REJECT")
    assertEquals(t.calls.size, 2, "a valid answer was not served from the cache")
    val key = Adjudication.cacheKey(
      Adjudication.inputDigest(input),
      input.promptVersion,
      AdapterKit.label,
      input.policyVersion
    )
    assertEquals(cache.all.map(_.cacheKey), Vector(key))
    // another model version label is another cache identity (programmatic config, not parsed)
    val t2 = always(body("reject"))
    val otherLabel = AdapterConfig.derivedLabel("anthropic.et-fake-model-v2:0")
    val other = run(adapter(t2, cfg = config.copy(modelVersionLabel = otherLabel)), cache)
    assertEquals(other.code, "LLM_REJECT")
    assertEquals(t2.calls.size, 1, "a different model version label hit the cache")
  }

  test("the per-run budget bounds calls: llmMaxPairs 0 sends nothing") {
    val t = always(body("accept"))
    val c = ctx(R, policy = Some(widePolicy(R)), adjudicator = adapter(t), llmMaxPairs = 0)
    val d = byRefs(decide(data, c), m, a)
    assertEquals(t.calls.size, 0)
    assertNotEquals(d.decision.decision, MatchOutcome.ACCEPTED)
  }

  test("the concurrent-call bound is enforced; it must be at least 1") {
    def maxInFlight(bound: Int): Int =
      val now = AtomicInteger(0)
      val peak = AtomicInteger(0)
      val t = AdapterKit.FixtureTransport { _ =>
        val n = now.incrementAndGet()
        peak.accumulateAndGet(n, (x, y) => math.max(x, y))
        Thread.sleep(40)
        now.decrementAndGet()
        body("abstain")
      }
      val ad = adapter(t, maxConcurrent = bound)
      val threads =
        (1 to 6).map(_ => Thread(() => { ad.adjudicate(Adjudication.PromptText, input); () }))
      threads.foreach(_.start())
      threads.foreach(_.join(10000))
      assertEquals(t.calls.size, 6)
      peak.get
    assertEquals(maxInFlight(1), 1)
    assert(maxInFlight(2) <= 2)
    intercept[IllegalArgumentException](adapter(always(body("accept")), maxConcurrent = 0))
  }

  // ------------------------------------------------------------------ configuration

  private def parse(o: ujson.Obj) = AdapterConfig.parse(ujson.write(o))

  test("configuration: the complete file parses; every key is required; no extra key") {
    val c = AdapterConfig.load(configFile())
    assert(c.isRight, c.toString)
    assertEquals(c.map(_.copy(fileSha256 = "")), Right(config))
    assert(c.exists(_.fileSha256.matches("[0-9a-f]{64}")), c.toString)
    AdapterConfig.Keys.foreach { k =>
      val o = configJson
      o.value.remove(k)
      assert(parse(o).isLeft, s"missing $k accepted")
    }
    val extra = configJson
    extra("apiKey") = "x"
    assert(parse(extra).isLeft, "an extra key was accepted")
    val dup = ujson.write(configJson).replaceFirst("\\{", "{\"region\":\"eu-west-1\",")
    assert(AdapterConfig.parse(dup).isLeft, "a duplicate key was accepted")
    assert(AdapterConfig.parse("[]").isLeft)
    assert(AdapterConfig.parse("").isLeft)
  }

  test("configuration: out-of-range, mistyped and forbidden values are refused") {
    val bad: Vector[(String, ujson.Value)] = Vector(
      "schemaVersion" -> "er-llm-adapter-config-v0",
      // ER-9c (SPEC 27.9): v1 files are refused as a schema mismatch
      "schemaVersion" -> "er-llm-adapter-config-v1",
      "schemaVersion" -> "er-llm-adapter-config-v3",
      // the label must be derived from the model ID (two models never share a label)
      "modelVersionLabel" -> "et-fake-model-1",
      "modelVersionLabel" -> AdapterConfig.derivedLabel("anthropic.et-fake-model-v2:0"),
      "connectTimeoutMs" -> 99,
      "connectTimeoutMs" -> 60001,
      "connectTimeoutMs" -> 5001,
      "connectTimeoutMs" -> "2000",
      "maxResponseBytes" -> 1023,
      "maxResponseBytes" -> 1048577,
      "maxResponseBytes" -> 4096.5,
      "provider" -> "openai",
      "dialect" -> "invoke-model",
      "region" -> "US-EAST-1",
      "region" -> "",
      "modelId" -> "",
      "modelId" -> "has space",
      "endpoint" -> "http://bedrock-runtime.us-east-1.amazonaws.com",
      "endpoint" -> "https://bedrock-runtime.us-east-1.amazonaws.com/model",
      "endpoint" -> "https://bedrock-runtime.us-east-1.amazonaws.com?x=1",
      "endpoint" -> "https://user:pw@bedrock-runtime.us-east-1.amazonaws.com",
      "endpoint" -> "bedrock-runtime.us-east-1.amazonaws.com",
      "modelVersionLabel" -> "none-unavailable",
      "modelVersionLabel" -> "NONE-UNAVAILABLE",
      "modelVersionLabel" -> "",
      "modelVersionLabel" -> ("x" * 65),
      "timeoutMs" -> 999,
      "timeoutMs" -> 120001,
      "timeoutMs" -> 1500.5,
      "timeoutMs" -> "5000",
      "maxRetries" -> -1,
      "maxRetries" -> 4,
      "retryBackoffMs" -> -1,
      "retryBackoffMs" -> 10001,
      "maxOutputTokens" -> 63,
      "maxOutputTokens" -> 4097
    )
    bad.foreach { (k, v) =>
      val o = configJson
      o(k) = v
      assert(parse(o).isLeft, s"$k = $v accepted")
    }
    // ER-9c changed expectation: timeoutMs 1000 is accepted only with connectTimeoutMs <= 1000
    // (the fixture's connectTimeoutMs is 2000), so that edge sets both
    val edges: Vector[Vector[(String, ujson.Value)]] = Vector(
      Vector("timeoutMs" -> 1000, "connectTimeoutMs" -> 1000),
      Vector("timeoutMs" -> 120000, "connectTimeoutMs" -> 60000),
      Vector("connectTimeoutMs" -> 100),
      Vector("connectTimeoutMs" -> 5000),
      Vector("maxResponseBytes" -> 1024),
      Vector("maxResponseBytes" -> 1048576),
      Vector("maxRetries" -> 0),
      Vector("maxRetries" -> 3),
      Vector("retryBackoffMs" -> 0),
      Vector("maxOutputTokens" -> 64),
      Vector("maxOutputTokens" -> 4096),
      Vector("endpoint" -> "https://bedrock-runtime.us-east-1.amazonaws.com/")
    )
    edges.foreach { kvs =>
      val o = configJson
      kvs.foreach((k, v) => o(k) = v)
      assert(parse(o).isRight, s"control: $kvs refused: ${parse(o)}")
    }
  }

  test("configuration: the endpoint host is bound to the region (FIPS allowed, port 443 dropped)") {
    def endpoint(e: String, region: String = "us-east-1") =
      val o = configJson
      o("endpoint") = e
      o("region") = region
      parse(o)
    val refused = Vector(
      "https://bedrock-runtime.us-west-2.amazonaws.com",
      "https://bedrock-runtime.us-east-1.amazonaws.com.evil.example",
      "https://bedrock-runtime.us-east-1.amazonaws.co",
      "https://bedrock-runtime-us-east-1.amazonaws.com",
      "https://evil-bedrock-runtime.us-east-1.amazonaws.com",
      "https://bedrock.us-east-1.amazonaws.com",
      "https://bedrock-runtime-fips.us-west-2.amazonaws.com",
      "https://bedrock-runtime.us-east-1.amazonaws.com:8443",
      "https://bedrock-runtime.us-east-1.amazonaws.com:80",
      "https://user@bedrock-runtime.us-east-1.amazonaws.com",
      "https://bedrock-runtime.us-east-1.amazonaws.com/x",
      "https://bedrock-runtime.us-east-1.amazonaws.com?a=b",
      "https://bedrock-runtime.us-east-1.amazonaws.com#frag",
      "http://bedrock-runtime.us-east-1.amazonaws.com",
      "https://127.0.0.1",
      "https://localhost"
    )
    refused.foreach(e => assert(endpoint(e).isLeft, s"accepted endpoint $e"))
    val fips = endpoint("https://bedrock-runtime-fips.us-east-1.amazonaws.com")
    assertEquals(
      fips.map(_.endpoint.toString),
      Right("https://bedrock-runtime-fips.us-east-1.amazonaws.com")
    )
    val p443 = endpoint("https://bedrock-runtime.us-east-1.amazonaws.com:443")
    assertEquals(
      p443.map(_.endpoint.toString),
      Right("https://bedrock-runtime.us-east-1.amazonaws.com")
    )
    val upper = endpoint("https://BEDROCK-RUNTIME.US-EAST-1.AMAZONAWS.COM")
    assertEquals(upper.map(_.endpoint.getHost), Right("bedrock-runtime.us-east-1.amazonaws.com"))
    val west = endpoint("https://bedrock-runtime.us-west-2.amazonaws.com", "us-west-2")
    assert(west.isRight, west.toString)
    // the request goes to the bound host only
    val ad = adapter(always(body("accept")), cfg = right(p443))
    assertEquals(ad.requestUri.getHost, "bedrock-runtime.us-east-1.amazonaws.com")
    assertEquals(ad.requestUri.getPort, -1)
  }

  test("configuration: the derived label is the only label; two model IDs never share one") {
    val ids = Vector(
      "anthropic.et-fake-model-v1:0",
      "anthropic.et-fake-model-v2:0",
      "arn:aws:bedrock:us-east-1:000000000000:inference-profile/us.et-fake-model-v1:0",
      "arn:aws:bedrock:us-east-1:000000000000:inference-profile/us.et-fake-model-v1:1",
      "x" * 120,
      "x" * 119 + "y",
      "et/model/with/slashes",
      "et.model.with.slashes"
    )
    val labels = ids.map(AdapterConfig.derivedLabel)
    assertEquals(labels.distinct.size, ids.size, ids.zip(labels).mkString("\n"))
    labels.foreach { l =>
      assert(l.length <= Adjudication.MaxModelVersionLength, l)
      assert(!l.equalsIgnoreCase("none-unavailable"), l)
    }
    ids.foreach { id =>
      val o = configJson
      o("modelId") = id
      o("modelVersionLabel") = AdapterConfig.derivedLabel(id)
      assert(parse(o).isRight, s"control: $id with its derived label: ${parse(o)}")
    }
  }

  // ------------------------------------------------------------------ RunResolution

  private lazy val runDirs: (Path, Path) =
    writeRuns(Files.createTempDirectory("et-adapter-runs"), data)
  private lazy val confR: Path = policyFile("er-resolution-v1.p0r12.researcher.conf")

  private def args(
      extra: Vector[String],
      out: Path = Files.createTempDirectory("et-ad").resolve("o")
  ) =
    Vector(
      "--kind",
      "RESEARCHER",
      "--config",
      confR.toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      "run-e2222222-2222-4222-8222-222222222222",
      "--created-at",
      "2026-11-09T12:00:00Z"
    ) ++ extra ++ Vector(runDirs._1.toString, runDirs._2.toString)

  test(
    "RunResolution: the default adjudicator is none-unavailable; partial selections are refused"
  ) {
    val d = RunResolution.parseArgs(args(Vector.empty))
    assertEquals(d.map(_.adjudicator), Right("none-unavailable"))
    val noTransport =
      RunResolution.adjudicatorFor(right(d), throw AssertionError("built"), provider)
    assert(noTransport.exists(_ eq Adjudicator.Unavailable), noTransport.toString)
    val cfg = configFile().toString
    Vector(
      Vector("--adjudicator", "bedrock-converse"),
      Vector("--adapter-config", cfg),
      Vector("--adjudicator", "none-unavailable", "--adapter-config", cfg),
      Vector("--adjudicator", "openai-chat"),
      Vector("--adjudicator", "BEDROCK-CONVERSE", "--adapter-config", cfg),
      Vector("--adjudicator", "bedrock-converse", "--adjudicator", "bedrock-converse")
    ).foreach(e => assert(RunResolution.parseArgs(args(e)).isLeft, s"accepted: $e"))
    val sel = right(
      RunResolution.parseArgs(
        args(Vector("--adjudicator", "bedrock-converse", "--adapter-config", cfg))
      )
    )
    val ad = RunResolution.adjudicatorFor(sel, always(body("accept")), provider)
    ad match
      case Right(b: BedrockConverseAdjudicator) =>
        assertEquals(b.maxConcurrentCalls, 1, "the p0r12 bound is operations.maxConcurrentLlmCalls")
        assertEquals(b.modelVersion, AdapterKit.label)
      case other => fail(s"not the adapter: $other")
    val v1 = configJson
    v1("schemaVersion") = "er-llm-adapter-config-v1"
    v1.value.remove("connectTimeoutMs")
    v1.value.remove("maxResponseBytes")
    Vector(
      configFile("""{"schemaVersion":"er-llm-adapter-config-v2"}"""),
      configFile(ujson.write(v1))
    ).foreach { badCfg =>
      val selBad = right(
        RunResolution.parseArgs(
          args(Vector("--adjudicator", "bedrock-converse", "--adapter-config", badCfg.toString))
        )
      )
      assert(RunResolution.adjudicatorFor(selBad, always(body("accept")), provider).isLeft)
    }
  }

  private def manifestOf(files: Vector[(String, Array[Byte])]): RunManifest =
    val bytes = files.find(_._1 == RunOutputs.ManifestFile).map(_._2).getOrElse(fail("no manifest"))
    right(Wire.decode[RunManifest](new String(bytes, UTF_8).stripSuffix("\n")))

  test("a full resolve with the adapter records its identity, no credential, and is unevaluable") {
    val cfgPath = configFile()
    val sel = right(
      RunResolution.parseArgs(
        args(Vector("--adjudicator", "bedrock-converse", "--adapter-config", cfgPath.toString))
      )
    )
    val t = always(body("accept"))
    val adj = right(RunResolution.adjudicatorFor(sel, t, provider))
    val out = right(RunResolution.resolve(sel, adj, Vector.empty))
    val p = manifestOf(out.files).parameters
    val expected = Map(
      "er.adjudicatorProvider" -> "aws-bedrock-runtime",
      "er.adjudicatorDialect" -> "converse",
      "er.adjudicatorModelId" -> "anthropic.et-fake-model-v1:0",
      "er.adjudicatorRegion" -> "us-east-1",
      "er.adjudicatorEndpointHost" -> "bedrock-runtime.us-east-1.amazonaws.com",
      "er.adjudicatorPromptSha256" -> Hashing.sha256Hex(Adjudication.PromptText.getBytes(UTF_8)),
      "er.adjudicatorConfigSchema" -> "er-llm-adapter-config-v2",
      "er.adjudicatorTimeoutMs" -> "5000",
      "er.adjudicatorConnectTimeoutMs" -> "2000",
      "er.adjudicatorMaxResponseBytes" -> "65536",
      "er.adjudicatorMaxRetries" -> "2",
      "er.adjudicatorRetryBackoffMs" -> "10",
      "er.adjudicatorMaxOutputTokens" -> "256",
      "er.adjudicatorMaxConcurrentCalls" -> "1",
      "er.adjudicatorConfigSha256" -> Hashing.sha256Hex(Files.readAllBytes(cfgPath)),
      "er.adjudicatorModelVersion" -> AdapterKit.label,
      "er.adjudicatorImplementation" -> classOf[BedrockConverseAdjudicator].getName,
      "er.jdk" -> CodeIdentity.jdkDescription
    )
    expected.foreach((k, v) => assertEquals(p.get(k), Some(v), k))
    out.files.foreach { (n, b) =>
      val s = new String(b, UTF_8)
      Vector(FakeSecret, FakeAccessKey, FakeToken).foreach(x =>
        assert(!s.contains(x), s"$n has a credential")
      )
    }
    val findings = AdjudicatorIdentity.evaluationFindings("et-run", p)
    assert(findings.nonEmpty, "evaluation would accept an adapter run")
  }

  test("evaluation accepts only none-unavailable runs: test doubles and the adapter are refused") {
    val base = right(RunResolution.parseArgs(args(Vector.empty)))
    val plain = right(RunResolution.resolve(base, Adjudicator.Unavailable, Vector.empty))
    val pp = manifestOf(plain.files).parameters
    assertEquals(AdjudicatorIdentity.evaluationFindings("et-plain", pp), Vector.empty)
    assert(!pp.keySet.exists(_.startsWith("er.adjudicatorProvider")), pp.keySet)
    assertEquals(pp.get("er.jdk"), Some(CodeIdentity.jdkDescription))
    val double = ScriptedAdjudicator("et-eval-double", _ => AdjudicatorReply.Timeout)
    val dbl = right(RunResolution.resolve(base, double, Vector.empty))
    val dp = manifestOf(dbl.files).parameters
    assert(AdjudicatorIdentity.evaluationFindings("et-double", dp).nonEmpty, "double accepted")
    val impostor = ScriptedAdjudicator("none-unavailable", _ => AdjudicatorReply.Timeout)
    assert(RunResolution.resolve(base, impostor, Vector.empty).isLeft, "impostor accepted")
  }
