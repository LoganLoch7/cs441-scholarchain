package scholarchain.core.aws

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.{Duration, Instant}

import scala.collection.mutable

import scholarchain.core.aws.SigV4Suite.bytes

/** Credential providers with FAKE credentials and FAKE transports only. Nothing here reads the
  * process environment, `~/.aws`, `.env*` or any real credential: every provider is given an
  * explicit `env` map, and token files are temporary files written by the test.
  *
  * Covers the reviewed requirements: (a) container endpoint restrictions and no redirects, (b) the
  * authorization token file, (c) secret-safe diagnostics (sentinel values), (d) bounded replies and
  * time-outs, (e) expiry and refresh.
  */
class CredentialsSuite extends munit.FunSuite:
  import ContainerCredentialsProvider.*
  import CredentialsSuite.*

  private val t0 = Instant.parse("2026-11-28T12:00:00Z")

  private def tempFile(content: Array[Byte]): Path =
    val p = Files.createTempFile("scholarchain-token-fixture", ".txt")
    Files.write(p, content)
    p.toFile.deleteOnExit()
    p

  // ---------- AwsCredentials ----------

  test("AwsCredentials: toString is redacted; it is not a case class; validAt honours expiry"):
    val c = fakeCredentials(KeyId, Secret, Some(Token), Some(t0.plusSeconds(600)))
    assertEquals(c.toString, "AwsCredentials(<redacted>)")
    assertNoSecret(s"$c ${Right(c)} ${Some(c)} ${Vector(c)}")
    assert(!(c: Any).isInstanceOf[Product], "a case class would expose its fields")
    assert(c.validAt(t0, Duration.ofMinutes(5)))
    assert(!c.validAt(t0, Duration.ofMinutes(10)))
    assert(!c.validAt(t0.plusSeconds(600), Duration.ZERO))
    assert(
      fakeCredentials(KeyId, Secret, None, None).validAt(t0.plusSeconds(1L << 40), Duration.ZERO)
    )

  test("AwsCredentials.of refuses empty parts, whitespace and control characters, without echo"):
    assert(AwsCredentials.of(KeyId, Secret, Some(Token), None).isRight)
    val bad = Vector(
      AwsCredentials.of("", Secret, None, None),
      AwsCredentials.of(KeyId, "", None, None),
      AwsCredentials.of(s"$KeyId\r\nx-evil: 1", Secret, None, None),
      AwsCredentials.of(KeyId, s"$Secret\n", None, None),
      AwsCredentials.of(KeyId, Secret, Some(s"$Token extra"), None),
      AwsCredentials.of(KeyId, Secret, Some(""), None),
      AwsCredentials.of(KeyId, Secret + NonAscii, None, None)
    )
    bad.foreach { r =>
      assert(r.isLeft, r.toString)
      assertNoSecret(r.toString)
    }

  // ---------- environment ----------

  test("EnvironmentCredentialsProvider reads the three variables at call time"):
    val env = mutable.Map(
      "AWS_ACCESS_KEY_ID" -> KeyId,
      "AWS_SECRET_ACCESS_KEY" -> Secret,
      "AWS_SESSION_TOKEN" -> Token
    )
    val p = EnvironmentCredentialsProvider(env.get)
    val c = p.credentials().fold(e => fail(e), identity)
    assertEquals((c.accessKeyId, c.secretAccessKey, c.sessionToken), (KeyId, Secret, Some(Token)))
    assertEquals(c.expiration, None)
    env("AWS_ACCESS_KEY_ID") = "ROTATEDKEYID"
    env -= "AWS_SESSION_TOKEN"
    val rotated = p.credentials().fold(e => fail(e), identity)
    assertEquals((rotated.accessKeyId, rotated.sessionToken), ("ROTATEDKEYID", None))

  test("EnvironmentCredentialsProvider: missing or malformed variables fail without any value"):
    def failure(env: Map[String, String]) =
      EnvironmentCredentialsProvider(env.get).credentials().left.toOption.getOrElse(fail("Right"))
    assert(failure(Map.empty).contains("AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY"))
    assert(failure(Map("AWS_ACCESS_KEY_ID" -> KeyId)).contains("AWS_SECRET_ACCESS_KEY is not set"))
    assert(failure(Map("AWS_SECRET_ACCESS_KEY" -> Secret)).contains("AWS_ACCESS_KEY_ID is not set"))
    assert(
      failure(Map("AWS_ACCESS_KEY_ID" -> "", "AWS_SECRET_ACCESS_KEY" -> Secret)).contains("not set")
    )
    val injected = failure(
      Map("AWS_ACCESS_KEY_ID" -> s"$KeyId\r\nx: y", "AWS_SECRET_ACCESS_KEY" -> Secret)
    )
    assert(injected.startsWith("environment: access key id"), injected)
    Vector(
      failure(Map("AWS_ACCESS_KEY_ID" -> KeyId)),
      failure(Map("AWS_SECRET_ACCESS_KEY" -> Secret)),
      injected,
      failure(
        Map(
          "AWS_ACCESS_KEY_ID" -> KeyId,
          "AWS_SECRET_ACCESS_KEY" -> Secret,
          "AWS_SESSION_TOKEN" -> s"$Token\n$Token"
        )
      )
    ).foreach(assertNoSecret)

  // ---------- (a) endpoint restrictions ----------

  test("(a) relative URI: always http://169.254.170.2, must start with '/', authority is fixed"):
    import ContainerCredentialsEndpoint.relative
    assertEquals(
      relative("/v2/credentials/abc-123").map(_.toString),
      Right("http://169.254.170.2/v2/credentials/abc-123")
    )
    assertEquals(relative("/x?a=b").map(_.getHost), Right("169.254.170.2"))
    // none of these can move the request to another host
    for bad <- Vector("v2/credentials", "@evil.invalid/x", "//evil.invalid/x", ":8080/x", "") do
      relative(bad) match
        case Right(u) => assertEquals(u.getHost, "169.254.170.2", bad)
        case Left(_)  => ()
    assert(relative("v2/credentials").isLeft)
    assert(relative("@evil.invalid/x").isLeft)
    assertEquals(relative("//evil.invalid/x").map(_.getHost), Right("169.254.170.2"))
    for bad <- Vector("/a b", "/a\r\nHost: evil.invalid", "/a\\b", "/a\u0000", "/" + "a" * 3000) do
      assert(relative(bad).isLeft, bad)

  test("(a) full URI: https to any host; plain http only to the loopback and ECS/EKS literals"):
    import ContainerCredentialsEndpoint.{full, isPlainHttpHost}
    val allowed = Vector(
      "https://credentials.example.invalid/creds",
      "https://169.254.169.254/x",
      "http://169.254.170.2/v2/credentials/id",
      "http://169.254.170.23/v1/credentials",
      "http://[fd00:ec2::23]/v1/credentials",
      "http://[FD00:EC2::23]/v1/credentials",
      "http://127.0.0.1:8080/creds",
      "http://127.255.255.254/creds",
      "http://[::1]:9000/creds",
      "HTTP://127.0.0.1/creds"
    )
    allowed.foreach(u => assert(full(u).isRight, u))
    val refused = Vector(
      "http://example.invalid/creds", // any other host over plain http
      "http://localhost/creds", // a NAME is never resolved (stricter than the SDKs)
      "http://localhost.evil.invalid/creds",
      "http://169.254.169.254/latest/meta-data/", // instance metadata is not a container host
      "http://169.254.170.3/creds",
      "http://169.254.170.2.evil.invalid/creds",
      "http://127.0.0.1.evil.invalid/creds",
      "http://10.0.0.1/creds",
      "http://128.0.0.1/creds",
      "http://127.1/creds", // non-canonical loopback spellings
      "http://127.0.0.256/creds",
      "http://127.00.0.1/creds",
      "http://0x7f.0.0.1/creds",
      "http://2130706433/creds",
      "http://[::2]/creds",
      "http://[0:0:0:0:0:0:0:1]/creds",
      "http://[::ffff:127.0.0.1]/creds",
      "http://[fd00:ec2::24]/creds",
      "http://169.254.170.2@evil.invalid/creds", // user info
      "http://user:pw@127.0.0.1/creds",
      "https://user:pw@credentials.example.invalid/creds",
      "http://127.0.0.1/creds#frag",
      "ftp://127.0.0.1/creds", // other schemes
      "file:///var/run/creds",
      "gopher://127.0.0.1/",
      "//127.0.0.1/creds",
      "127.0.0.1/creds",
      "http:///creds",
      "http://127.0.0.1/a b",
      "http://127.0.0.1/a\r\nHost: evil.invalid",
      ""
    )
    refused.foreach(u => assert(full(u).isLeft, s"accepted: $u"))
    assert(
      isPlainHttpHost("127.0.0.1") && isPlainHttpHost("[::1]") && isPlainHttpHost("169.254.170.2")
    )
    assert(!isPlainHttpHost("localhost") && !isPlainHttpHost("::1") && !isPlainHttpHost(""))

  test("(a) an endpoint error never repeats the configured URI"):
    val leaky = "http://example.invalid/creds?token=SENTINEL-URI-TOKEN"
    val e = ContainerCredentialsEndpoint.full(leaky).left.toOption.getOrElse(fail("accepted"))
    assert(!e.contains("SENTINEL") && !e.contains("example.invalid"), e)

  test("(a) the provider validates the endpoint itself: a refused URI sends NO request"):
    val transport = RecordingTransport(_ => okReply(Some(t0.plusSeconds(3600))))
    def run(env: Map[String, String]) =
      ContainerCredentialsProvider(transport, env.get, Clock.fixed(t0), Timeout).credentials()
    assert(run(Map(FullUriVar -> "http://example.invalid/creds")).isLeft)
    assert(run(Map(FullUriVar -> "http://localhost/creds")).isLeft)
    assert(run(Map(RelativeUriVar -> "no-leading-slash")).isLeft)
    assert(run(Map.empty).left.exists(_.contains("neither")))
    assertEquals(transport.requests.size, 0)

  test("(a) the relative form wins over the full form; an empty variable counts as unset"):
    val transport = RecordingTransport(_ => okReply(Some(t0.plusSeconds(3600))))
    val both = Map(RelativeUriVar -> "/v2/creds/task", FullUriVar -> "https://other.invalid/c")
    val p = ContainerCredentialsProvider(transport, both.get, Clock.fixed(t0), Timeout)
    assert(p.credentials().isRight)
    assertEquals(
      transport.requests.map(_.uri.toString),
      Vector("http://169.254.170.2/v2/creds/task")
    )
    val onlyFull = Map(RelativeUriVar -> "", FullUriVar -> "https://other.invalid/c")
    val q = ContainerCredentialsProvider(transport, onlyFull.get, Clock.fixed(t0), Timeout)
    assert(q.configured && q.credentials().isRight)
    assertEquals(transport.requests.last.uri.toString, "https://other.invalid/c")
    assert(
      !ContainerCredentialsProvider(transport, Map.empty.get, Clock.fixed(t0), Timeout).configured
    )

  test("(a) no redirect is followed: a 3xx reply is a failure and nothing else is requested"):
    for status <- Vector(301, 302, 303, 307, 308) do
      val transport = RecordingTransport(_ =>
        HttpOutcome.Response(
          status,
          Map("location" -> Vector("http://evil.invalid/steal")),
          bytes(replyJson(Some(t0.plusSeconds(3600))))
        )
      )
      val p = ContainerCredentialsProvider(
        transport,
        Map(RelativeUriVar -> "/creds", TokenVar -> AuthToken).get,
        Clock.fixed(t0),
        Timeout
      )
      val r = p.credentials()
      assertEquals(r.left.toOption, Some(s"container: endpoint returned HTTP $status"))
      assertEquals(transport.requests.size, 1, "a second request was made")
      assertEquals(transport.requests.head.uri.getHost, "169.254.170.2")

  // ---------- (b) authorization token ----------

  test("(b) the token file is re-read on every fetch, so a rotated token is used"):
    val file = tempFile(bytes("FILE-TOKEN-ONE\n"))
    val transport = RecordingTransport(_ => okReply(None)) // no Expiration: never cached
    val p = ContainerCredentialsProvider(
      transport,
      Map(FullUriVar -> "http://169.254.170.23/v1/credentials", TokenFileVar -> file.toString).get,
      Clock.fixed(t0),
      Timeout
    )
    assert(p.credentials().isRight)
    Files.write(file, bytes("FILE-TOKEN-TWO"))
    assert(p.credentials().isRight)
    assertEquals(
      transport.requests.map(_.header("authorization")),
      Vector(Some("FILE-TOKEN-ONE"), Some("FILE-TOKEN-TWO"))
    )

  test("(b) the token file takes precedence over the inline token; no fallback when it fails"):
    val file = tempFile(bytes("FROM-FILE"))
    val transport = RecordingTransport(_ => okReply(None))
    def provider(env: Map[String, String]) =
      ContainerCredentialsProvider(transport, env.get, Clock.fixed(t0), Timeout)
    val base = Map(RelativeUriVar -> "/creds")
    assert(
      provider(base ++ Map(TokenFileVar -> file.toString, TokenVar -> "FROM-VAR"))
        .credentials()
        .isRight
    )
    assertEquals(transport.requests.last.header("authorization"), Some("FROM-FILE"))
    assert(provider(base ++ Map(TokenVar -> "FROM-VAR")).credentials().isRight)
    assertEquals(transport.requests.last.header("authorization"), Some("FROM-VAR"))
    assert(provider(base).credentials().isRight)
    assertEquals(transport.requests.last.header("authorization"), None)
    // an unreadable or empty file is a failure; the inline variable is NOT used instead
    val sent = transport.requests.size
    val missing = file.resolveSibling("scholarchain-no-such-token-file")
    val unreadable =
      provider(base ++ Map(TokenFileVar -> missing.toString, TokenVar -> "FROM-VAR")).credentials()
    assert(unreadable.left.exists(_.contains("cannot read the token file")), unreadable.toString)
    val empty = tempFile(bytes(" \r\n\t"))
    val emptied =
      provider(base ++ Map(TokenFileVar -> empty.toString, TokenVar -> "FROM-VAR")).credentials()
    assert(emptied.left.exists(_.contains("is empty")), emptied.toString)
    assertEquals(transport.requests.size, sent, "a request was sent without a valid token")

  test("(b) the token file is bounded: at most MaxTokenBytes are accepted and read"):
    val exact = tempFile(Array.fill(MaxTokenBytes)('a'.toByte))
    assertEquals(readTokenFile(exact).map(_.length), Right(MaxTokenBytes))
    val over = tempFile(Array.fill(MaxTokenBytes + 1)('a'.toByte))
    assert(readTokenFile(over).left.exists(_.contains("larger than")))
    val huge = tempFile(Array.fill(4 * 1024 * 1024)('a'.toByte))
    assert(readTokenFile(huge).left.exists(_.contains("larger than")))
    val transport = RecordingTransport(_ => okReply(None))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/creds", TokenFileVar -> huge.toString).get,
      Clock.fixed(t0),
      Timeout
    )
    assert(p.credentials().isLeft)
    assertEquals(transport.requests.size, 0)
    // an inline token is bounded the same way
    val inline = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/creds", TokenVar -> "a" * (MaxTokenBytes + 1)).get,
      Clock.fixed(t0),
      Timeout
    )
    assert(inline.credentials().left.exists(_.contains("larger than")))
    assertEquals(transport.requests.size, 0)

  test("(b) a token with CR, LF or a control character is refused (header injection)"):
    val transport = RecordingTransport(_ => okReply(None))
    val injections = Vector(
      s"$AuthToken\r\nX-Evil: 1",
      s"$AuthToken\nX-Evil: 1",
      s"$AuthToken\rX-Evil: 1",
      s"$AuthToken\u0000",
      s"$AuthToken\u007f",
      AuthToken + NonAscii
    )
    for raw <- injections do
      val file = tempFile(raw.getBytes(UTF_8))
      for env <- Vector(Map(TokenFileVar -> file.toString), Map(TokenVar -> raw)) do
        val p = ContainerCredentialsProvider(
          transport,
          (env + (RelativeUriVar -> "/creds")).get,
          Clock.fixed(t0),
          Timeout
        )
        val r = p.credentials()
        assert(r.isLeft, raw.map(_.toInt).toString)
        assertNoSecret(r.toString)
    assertEquals(transport.requests.size, 0, "an injected token reached the transport")
    // surrounding whitespace (a trailing newline of a file) is removed, inner spaces are kept
    assertEquals(token(TokenFileVar, bytes(" \tBearer abc.def \r\n")), Right("Bearer abc.def"))

  test("(b)+(c) the token never appears in an error: bad file content, bad path, bad reply"):
    val file = tempFile(bytes(s"$AuthToken\r\nX-Evil: 1"))
    val failures = Vector[HttpTransport](
      RecordingTransport(_ => HttpOutcome.Failed(s"SENTINEL detail $AuthToken")),
      RecordingTransport(_ => HttpOutcome.TimedOut(s"SENTINEL detail $AuthToken")),
      RecordingTransport(_ => HttpOutcome.Response(500, Map.empty, bytes(AuthToken))),
      RecordingTransport(_ => throw IllegalStateException(s"SENTINEL thrown $AuthToken"))
    ).map { t =>
      ContainerCredentialsProvider(
        t,
        Map(RelativeUriVar -> "/creds", TokenVar -> AuthToken).get,
        Clock.fixed(t0),
        Timeout
      ).credentials()
    } :+ ContainerCredentialsProvider(
      RecordingTransport(_ => okReply(None)),
      Map(RelativeUriVar -> "/creds", TokenFileVar -> file.toString).get,
      Clock.fixed(t0),
      Timeout
    ).credentials()
    failures.foreach { r =>
      assert(r.isLeft, r.toString)
      assertNoSecret(r.toString)
      assert(!r.toString.contains(file.toString), "the token file path is in the error")
    }

  // ---------- (c) secret-safe diagnostics ----------

  test("(c) no secret in any failure text, whatever the endpoint replies"):
    val replies = Vector[Array[Byte]](
      bytes(
        s"""{"AccessKeyId":"$KeyId","SecretAccessKey":"$Secret","Token":"$Token","Expiration":"soon"}"""
      ),
      bytes(s"""{"AccessKeyId":"$KeyId","SecretAccessKey":"$Secret","Expiration":12}"""),
      bytes(
        s"""{"AccessKeyId":"$KeyId","SecretAccessKey":"$Secret","Token":"$Token"""
      ), // truncated
      bytes(s"""["$KeyId","$Secret","$Token"]"""),
      bytes(s"""{"AccessKeyId":"$KeyId"}"""),
      bytes(s"""{"SecretAccessKey":"$Secret"}"""),
      bytes(s"""{"AccessKeyId":"$KeyId","SecretAccessKey":7,"Token":"$Token"}"""),
      bytes(s"""{"AccessKeyId":"$KeyId","SecretAccessKey":"$Secret\\r\\nX-Evil: 1"}"""),
      bytes(s"""{"AccessKeyId":"$KeyId","SecretAccessKey":"$Secret","Token":"$Token bad"}"""),
      bytes(s"$KeyId $Secret $Token"),
      Array.fill(MaxReplyBytes + 1)('a'.toByte)
    )
    for body <- replies do
      val parsed = parseReply(body)
      assert(parsed.isLeft, String(body.take(60), UTF_8))
      assertNoSecret(parsed.toString)
      val viaProvider = ContainerCredentialsProvider(
        RecordingTransport(_ => HttpOutcome.Response(200, Map.empty, body)),
        Map(RelativeUriVar -> "/creds", TokenVar -> AuthToken).get,
        Clock.fixed(t0),
        Timeout
      ).credentials()
      assert(viaProvider.isLeft)
      assertNoSecret(viaProvider.toString)

  test("(c) a successful result prints nothing secret; the request sent prints no token"):
    val transport = RecordingTransport(_ => okReply(Some(t0.plusSeconds(3600))))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/creds", TokenVar -> AuthToken).get,
      Clock.fixed(t0),
      Timeout
    )
    val r = p.credentials()
    assert(r.isRight)
    assertNoSecret(r.toString)
    assertNoSecret(transport.requests.head.toString)
    assertEquals(transport.requests.head.header("Authorization"), Some(AuthToken))
    assertNoSecret(okReply(Some(t0)).toString)
    assertNoSecret(p.toString)

  test("(c) the chain reports every reason and none of them holds a secret"):
    val failing: AwsCredentialsProvider = () => Left("fixture: first provider has nothing")
    val throwing: AwsCredentialsProvider = () => throw IllegalStateException(s"boom $Secret")
    val ok = AwsCredentialsProvider.static(fakeCredentials(KeyId, Secret, None, None))
    assertEquals(
      CredentialsChain(Vector(failing, ok)).credentials().map(_.accessKeyId),
      Right(KeyId)
    )
    assertEquals(
      CredentialsChain(Vector(throwing, ok)).credentials().map(_.accessKeyId),
      Right(KeyId)
    )
    val all = CredentialsChain(Vector(failing, throwing)).credentials()
    assertEquals(
      all.left.toOption,
      Some("fixture: first provider has nothing; provider failed (IllegalStateException)")
    )
    assertNoSecret(all.toString)
    assertEquals(
      CredentialsChain(Vector.empty).credentials().left.toOption,
      Some("no credential provider configured")
    )

  test("the chain built from an env map: environment first, then the container endpoint"):
    val transport =
      RecordingTransport(_ => okReply(Some(t0.plusSeconds(3600)), keyId = "CONTAINERKEY"))
    def chain(env: Map[String, String]) =
      CredentialsChain.of(env.get, transport, Clock.fixed(t0), Timeout).credentials()
    val envCreds = Map("AWS_ACCESS_KEY_ID" -> KeyId, "AWS_SECRET_ACCESS_KEY" -> Secret)
    assertEquals(
      chain(envCreds ++ Map(RelativeUriVar -> "/creds")).map(_.accessKeyId),
      Right(KeyId)
    )
    assertEquals(transport.requests.size, 0, "the container endpoint was asked although env won")
    assertEquals(chain(Map(RelativeUriVar -> "/creds")).map(_.accessKeyId), Right("CONTAINERKEY"))
    val none = chain(Map.empty)
    assert(
      none.left.exists(e => e.contains("environment:") && e.contains("container:")),
      none.toString
    )

  // ---------- review 01 additions ----------

  test("(a) further endpoint forms: trailing dot, zone id, escaped host, backslash, bad port"):
    import ContainerCredentialsEndpoint.full
    val refused = Vector(
      "http://127.0.0.1./creds", // trailing-dot host
      "http://169.254.170.2./creds",
      "https://credentials.example.invalid./creds",
      "http://[::1%25lo]/creds", // IPv6 zone id
      "http://[fe80::1%25eth0]/creds",
      "http://%31%32%37.0.0.1/creds", // percent-encoded host
      "http://127.0.0.1%2f@evil.invalid/creds",
      "http://127.0.0.1\\@evil.invalid/creds", // backslash
      "http:\\\\127.0.0.1\\creds",
      "http://127.0.0.1:0/creds", // port 0
      "http://127.0.0.1:65536/creds", // port out of range
      "http://127.0.0.1:99999/creds",
      "https://credentials.example.invalid:0/creds",
      "http://127.0.0.1:-1/creds",
      "http://127.0.0.1:8o80/creds"
    )
    refused.foreach(u => assert(full(u).isLeft, s"accepted: $u"))
    assert(full("http://127.0.0.1:65535/creds").isRight)
    assert(full("http://127.0.0.1:1/creds").isRight)
    assert(!ContainerCredentialsEndpoint.isPlainHttpHost("127.0.0.1."))
    assert(!ContainerCredentialsEndpoint.isPlainHttpHost("[::1%lo]"))

  test("(b) the token file path must be absolute"):
    val transport = RecordingTransport(_ => okReply(None))
    for relative <- Vector("token.txt", "./token.txt", "../token.txt", "var/run/token") do
      val p = ContainerCredentialsProvider(
        transport,
        Map(RelativeUriVar -> "/creds", TokenFileVar -> relative, TokenVar -> "FROM-VAR").get,
        Clock.fixed(t0),
        Timeout
      )
      val r = p.credentials()
      assert(r.left.exists(_.contains("must be an absolute path")), r.toString)
      assert(!r.toString.contains(relative), "the path is in the error")
      assert(readTokenFile(java.nio.file.Paths.get(relative)).isLeft)
    assertEquals(transport.requests.size, 0)

  test("(b) the token file must resolve to a regular file: a directory is refused"):
    val dir = Files.createTempDirectory("scholarchain-token-dir-fixture")
    dir.toFile.deleteOnExit()
    val direct = readTokenFile(dir)
    assertEquals(direct.left.toOption, Some("container: the token file is not a regular file"))
    val transport = RecordingTransport(_ => okReply(None))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/creds", TokenFileVar -> dir.toString).get,
      Clock.fixed(t0),
      Timeout
    )
    assert(p.credentials().left.exists(_.contains("not a regular file")))
    assertEquals(transport.requests.size, 0)

  test("(b) a symbolic link to a regular token file is followed (EKS projected tokens)"):
    val target = tempFile(bytes("LINKED-TOKEN\n"))
    val link = target.resolveSibling(s"scholarchain-token-link-${System.nanoTime()}")
    val linked =
      try
        Files.createSymbolicLink(link, target)
        true
      catch case scala.util.control.NonFatal(_) => false
    assume(linked, "this file system cannot create symbolic links; test skipped")
    link.toFile.deleteOnExit()
    assertEquals(readTokenFile(link).map(b => String(b, UTF_8)), Right("LINKED-TOKEN\n"))
    val transport = RecordingTransport(_ => okReply(None))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/creds", TokenFileVar -> link.toString).get,
      Clock.fixed(t0),
      Timeout
    )
    assert(p.credentials().isRight)
    assertEquals(transport.requests.last.header("authorization"), Some("LINKED-TOKEN"))
    // a link to a directory is still not a regular file
    val dir = Files.createTempDirectory("scholarchain-token-dir-fixture")
    dir.toFile.deleteOnExit()
    val dirLink = target.resolveSibling(s"scholarchain-token-dirlink-${System.nanoTime()}")
    Files.createSymbolicLink(dirLink, dir)
    dirLink.toFile.deleteOnExit()
    assert(readTokenFile(dirLink).left.exists(_.contains("not a regular file")))

  test("credentials can only be built through the checked constructor"):
    // `new AwsCredentials(...)` does not compile outside the companion (private constructor)
    assert(
      compileErrors("""new AwsCredentials("k", "s", None, None)""").nonEmpty,
      "the AwsCredentials constructor is public"
    )
    assert(compileErrors("""AwsCredentials("k", "s", None, None)""").nonEmpty)
    assert(AwsCredentials.of("k", "s", None, None).isRight)

  test("a deeply nested reply is refused before parsing (no stack overflow)"):
    val deep = ("[" * 200000) + ("]" * 200000)
    assert(deep.length > MaxReplyBytes)
    val within = ("[" * 20000) + ("]" * 20000)
    assert(within.length <= MaxReplyBytes)
    assertEquals(
      parseReply(bytes(within)).left.toOption,
      Some("container: reply is nested too deeply")
    )
    val nestedObject = """{"AccessKeyId":""" + ("{\"a\":" * 5000) + "1" + ("}" * 5000) + "}"
    assertEquals(
      parseReply(bytes(nestedObject)).left.toOption,
      Some("container: reply is nested too deeply")
    )
    assert(JsonGuard.depthWithin("""{"a":"[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[["}""", 2))
    assert(JsonGuard.depthWithin("""{"a":"\"[[[[["}""", 1))
    assert(!JsonGuard.depthWithin("[[[1]]]", 2) && JsonGuard.depthWithin("[[[1]]]", 3))

  // ---------- (d) bounded replies and time-outs ----------

  test("(d) an oversized reply, a time-out, a failure and an interrupt are failures"):
    val outcomes = Vector[(HttpOutcome, String)](
      HttpOutcome.TooLarge(MaxReplyBytes) -> s"container: reply larger than $MaxReplyBytes bytes",
      HttpOutcome.TimedOut("x") -> "container: endpoint timed out",
      HttpOutcome.Failed("x") -> "container: transport failed",
      HttpOutcome.Interrupted("x") -> "container: interrupted",
      HttpOutcome.Response(200, Map.empty, Array.fill(MaxReplyBytes + 1)(' '.toByte)) ->
        s"container: reply larger than $MaxReplyBytes bytes",
      HttpOutcome.Response(404, Map.empty, Array.emptyByteArray) ->
        "container: endpoint returned HTTP 404"
    )
    for (outcome, expected) <- outcomes do
      val p = ContainerCredentialsProvider(
        RecordingTransport(_ => outcome),
        Map(RelativeUriVar -> "/creds").get,
        Clock.fixed(t0),
        Timeout
      )
      // in its own thread: an interrupted fetch (correctly) leaves the caller's interrupt flag set
      assertEquals(inThread(p.credentials()).get(10, Wait).left.toOption, Some(expected))

  test("(d) the configured time-out is the one handed to the transport"):
    val transport = RecordingTransport(_ => okReply(None))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/creds").get,
      Clock.fixed(t0),
      Duration.ofMillis(750)
    )
    assert(p.credentials().isRight)
    assertEquals(transport.timeouts, Vector(Duration.ofMillis(750)))
    assertEquals(MaxReplyBytes, 64 * 1024)
    assertEquals(MaxTokenBytes, 16 * 1024)

  // ---------- (e) expiry and refresh ----------

  test("(e) cached until Expiration minus the refresh margin, then refreshed"):
    val clock = SteppingClock(t0)
    var n = 0
    val transport = RecordingTransport { _ =>
      n += 1
      okReply(Some(clock.now().plusSeconds(3600)), keyId = s"KEY$n")
    }
    val p = ContainerCredentialsProvider(transport, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    clock.advance(Duration.ofMinutes(54)) // 6 minutes left: still outside the margin
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assertEquals(transport.requests.size, 1)
    clock.advance(Duration.ofMinutes(1)) // exactly 5 minutes left: refresh
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY2"))
    assertEquals(transport.requests.size, 2)
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY2"))
    assertEquals(transport.requests.size, 2)

  test("(e) a failed refresh keeps valid cached credentials; expired ones are never returned"):
    val clock = SteppingClock(t0)
    var healthy = true
    val transport = RecordingTransport { _ =>
      if healthy then okReply(Some(t0.plusSeconds(3600)), keyId = "KEY1")
      else HttpOutcome.Failed("down")
    }
    val p = ContainerCredentialsProvider(transport, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    healthy = false
    clock.advance(Duration.ofMinutes(57)) // 3 minutes left: refresh is tried, fails, cache serves
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assertEquals(transport.requests.size, 2)
    clock.advance(Duration.ofSeconds(151)) // 29 seconds left: inside the expiry guard
    assertEquals(p.credentials().left.toOption, Some("container: transport failed"))
    clock.advance(Duration.ofMinutes(10)) // long expired
    assertEquals(p.credentials().left.toOption, Some("container: transport failed"))
    healthy = true
    clock.advance(FailureBackoff) // past the failure back-off: a fetch is made again
    assertEquals(
      p.credentials().left.toOption,
      Some("container: the endpoint returned credentials that are expired or about to be")
    )

  test("(e) failure back-off: no new fetch for FailureBackoff; callers are answered at once"):
    val clock = SteppingClock(t0)
    var healthy = false
    val transport = RecordingTransport { _ =>
      if healthy then okReply(Some(clock.now().plusSeconds(3600)), keyId = "KEY1")
      else HttpOutcome.TimedOut("down")
    }
    val p = ContainerCredentialsProvider(transport, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    assertEquals(p.credentials().left.toOption, Some("container: endpoint timed out"))
    assertEquals(transport.requests.size, 1)
    // many callers inside the back-off window: the recorded failure, and NO further fetch
    for _ <- 1 to 50 do
      assertEquals(p.credentials().left.toOption, Some("container: endpoint timed out"))
    clock.advance(FailureBackoff.minusMillis(1))
    assert(p.credentials().isLeft)
    assertEquals(transport.requests.size, 1, "a fetch was made inside the back-off window")
    // even a recovered endpoint is not asked before the window ends
    healthy = true
    assert(p.credentials().isLeft)
    assertEquals(transport.requests.size, 1)
    clock.advance(Duration.ofMillis(1))
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assertEquals(transport.requests.size, 2)
    // a success clears the back-off; the cache now serves
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assertEquals(transport.requests.size, 2)

  test("(e) back-off with a still-valid cache: the cache answers and the endpoint is left alone"):
    val clock = SteppingClock(t0)
    var healthy = true
    val transport = RecordingTransport { _ =>
      if healthy then okReply(Some(t0.plusSeconds(3600)), keyId = "KEY1")
      else HttpOutcome.Failed("down")
    }
    val p = ContainerCredentialsProvider(transport, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    assert(p.credentials().isRight)
    healthy = false
    clock.advance(Duration.ofMinutes(56)) // inside the refresh margin: one failed refresh
    for _ <- 1 to 20 do assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assertEquals(transport.requests.size, 2, "every caller triggered its own failed fetch")
    clock.advance(FailureBackoff)
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assertEquals(transport.requests.size, 3)

  test("(e) validity is judged on the clock AFTER the fetch, not before it"):
    // the fetch itself takes 40 seconds of (fake) time; the reply expires 60 seconds after t0
    val clock = SteppingClock(t0)
    val slow = RecordingTransport { _ =>
      clock.advance(Duration.ofSeconds(40))
      okReply(Some(t0.plusSeconds(60)))
    }
    val p = ContainerCredentialsProvider(slow, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    // judged at t0 the reply would be valid (60 s > 30 s guard); at t0 + 40 s only 20 s remain
    assertEquals(
      p.credentials().left.toOption,
      Some("container: the endpoint returned credentials that are expired or about to be")
    )

  test("(e) one fetch never waits longer than MaxFetchTimeout, below the expiry guard"):
    assert(MaxFetchTimeout.compareTo(ExpiryGuard) < 0)
    val transport = RecordingTransport(_ => okReply(None))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      Duration.ofMinutes(5)
    )
    assert(p.credentials().isRight)
    assertEquals(transport.timeouts, Vector(MaxFetchTimeout))

  // ---------- review 03 (A4): single-flight refresh ----------

  /** A fake transport whose reply is produced by `reply(n)` (n = 1 for the first request) and
    * which, while `gate` is closed, BLOCKS every request from the `blockFrom`-th on. Thread-safe;
    * no network.
    */
  private final class GatedTransport(blockFrom: Int, reply: Int => HttpOutcome)
      extends HttpTransport:
    val requests = java.util.concurrent.atomic.AtomicInteger(0)
    val entered = java.util.concurrent.CountDownLatch(1)
    val gate = java.util.concurrent.CountDownLatch(1)
    def send(req: HttpRequest, timeout: Duration): HttpOutcome =
      val n = requests.incrementAndGet()
      if n >= blockFrom then
        entered.countDown()
        gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
      reply(n)

  private def inThread[A](body: => A): java.util.concurrent.FutureTask[A] =
    val task = java.util.concurrent.FutureTask[A](() => body)
    val t = Thread(task, "credentials-fixture")
    t.setDaemon(true)
    t.start()
    task

  private val Wait = java.util.concurrent.TimeUnit.SECONDS

  test("(e) single-flight: valid cached credentials are returned while ONE refresher fetches"):
    val clock = SteppingClock(t0)
    val transport = GatedTransport(
      blockFrom = 2,
      n => okReply(Some(t0.plusSeconds(3600L * n)), keyId = s"KEY$n")
    )
    val p = ContainerCredentialsProvider(transport, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    clock.advance(Duration.ofMinutes(57)) // 3 minutes left: inside the refresh window
    val refresher = inThread(p.credentials())
    assert(transport.entered.await(10, Wait), "the refresher never started its fetch")
    // the refresher is blocked in its fetch; every other caller is answered from the cache
    val others = Vector.fill(8)(inThread(p.credentials()))
    for o <- others do assertEquals(o.get(10, Wait).map(_.accessKeyId), Right("KEY1"))
    for _ <- 1 to 50 do assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    assert(!refresher.isDone, "the refresher finished although its fetch is blocked")
    assertEquals(transport.requests.get, 2, "a second fetch was started while one was in flight")
    transport.gate.countDown()
    assertEquals(refresher.get(10, Wait).map(_.accessKeyId), Right("KEY2"))
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY2"))
    assertEquals(transport.requests.get, 2)

  test("(e) single-flight: credentials inside the expiry guard are NOT served; callers wait"):
    val clock = SteppingClock(t0)
    val transport = GatedTransport(
      blockFrom = 2,
      n => okReply(Some(t0.plusSeconds(3600L * n)), keyId = s"KEY$n")
    )
    val p = ContainerCredentialsProvider(transport, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    clock.advance(Duration.ofSeconds(3580)) // 20 seconds left: inside the 30 s expiry guard
    val refresher = inThread(p.credentials())
    assert(transport.entered.await(10, Wait))
    val waiter = inThread(p.credentials())
    // the waiter must not be handed the nearly expired KEY1: it is still waiting
    intercept[java.util.concurrent.TimeoutException](
      waiter.get(300, java.util.concurrent.TimeUnit.MILLISECONDS)
    )
    transport.gate.countDown()
    assertEquals(refresher.get(10, Wait).map(_.accessKeyId), Right("KEY2"))
    assertEquals(waiter.get(10, Wait).map(_.accessKeyId), Right("KEY2"))
    assertEquals(transport.requests.get, 2, "the waiter started its own fetch")

  test("(e) single-flight: waiters of a FAILED fetch get its failure; no thundering herd"):
    val transport = GatedTransport(blockFrom = 1, _ => HttpOutcome.TimedOut("down"))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      Timeout
    )
    val refresher = inThread(p.credentials())
    assert(transport.entered.await(10, Wait))
    val waiters = Vector.fill(12)(inThread(p.credentials()))
    Thread.sleep(200) // let the waiters reach the provider (they block there: nothing is cached)
    assert(waiters.forall(!_.isDone), "a caller was answered although nothing was available")
    transport.gate.countDown()
    val expected = Some("container: endpoint timed out")
    assertEquals(refresher.get(10, Wait).left.toOption, expected)
    for w <- waiters do assertEquals(w.get(10, Wait).left.toOption, expected)
    assertEquals(transport.requests.get, 1, "every waiter repeated the failed fetch")

  // ---------- review 05 (S2): bounded wait, interrupted refresher, flag always cleared ----------

  test("(e) S2a: a waiter does not wait for ever on a refresher that never returns"):
    // the transport ignores its time-out and blocks until the test releases it
    val transport = GatedTransport(blockFrom = 1, _ => okReply(Some(t0.plusSeconds(3600))))
    val short = Duration.ofMillis(200)
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      short
    )
    val refresher = inThread(p.credentials())
    assert(transport.entered.await(10, Wait))
    val started = System.nanoTime()
    val waiters = Vector.fill(4)(inThread(p.credentials()))
    for w <- waiters do
      assertEquals(w.get(20, Wait).left.toOption, Some("container: refresh timed out"))
    val waitedMs = (System.nanoTime() - started) / 1000000
    // one bounded wait (fetch time-out + slack), not less: the waiters did wait for the refresher
    assert(waitedMs >= short.plus(WaiterSlack).toMillis - 50, s"waited only $waitedMs ms")
    assert(!refresher.isDone, "the blocked refresher finished")
    assertEquals(transport.requests.get, 1, "a waiter started a concurrent fetch")
    // a caller arriving now also gets the bounded failure, still without a second fetch
    assertEquals(inThread(p.credentials()).get(20, Wait).left.toOption, Some(RefreshTimedOut))
    assertEquals(transport.requests.get, 1)
    // once the refresher returns, its result is published and served normally
    transport.gate.countDown()
    assertEquals(refresher.get(10, Wait).map(_.accessKeyId), Right(KeyId))
    assertEquals(p.credentials().map(_.accessKeyId), Right(KeyId))
    assertEquals(transport.requests.get, 1)

  test("(e) S2b: an interrupted refresher records no back-off and keeps its interrupt flag"):
    for throwing <- Vector(false, true) do
      val calls = java.util.concurrent.atomic.AtomicInteger(0)
      val transport = new HttpTransport:
        def send(req: HttpRequest, timeout: Duration): HttpOutcome =
          if calls.incrementAndGet() == 1 then
            if throwing then throw InterruptedException("fixture interrupt")
            else HttpOutcome.Interrupted("fixture")
          else okReply(Some(t0.plusSeconds(3600)))
      // a fixed clock: any recorded back-off would still be active for the second call
      val p = ContainerCredentialsProvider(
        transport,
        Map(RelativeUriVar -> "/c").get,
        Clock.fixed(t0),
        Timeout
      )
      val first = inThread {
        val r = p.credentials()
        (r, Thread.currentThread().isInterrupted)
      }.get(10, Wait)
      assertEquals(first._1.left.toOption, Some("container: interrupted"), s"throwing=$throwing")
      assert(first._2, "the refresher's interrupt flag was not restored")
      // another caller, immediately afterwards: it fetches and succeeds; it does NOT inherit
      // "interrupted" from a back-off
      assertEquals(p.credentials().map(_.accessKeyId), Right(KeyId), s"throwing=$throwing")
      assertEquals(calls.get, 2)
      assert(!Thread.currentThread().isInterrupted, "the interrupt leaked to another thread")

  test("(e) S2b: an interrupted refresher with still-valid cached credentials returns them"):
    val clock = SteppingClock(t0)
    val calls = java.util.concurrent.atomic.AtomicInteger(0)
    val transport = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        if calls.incrementAndGet() == 2 then HttpOutcome.Interrupted("fixture")
        else okReply(Some(t0.plusSeconds(3600L * calls.get)), keyId = s"KEY${calls.get}")
    val p = ContainerCredentialsProvider(transport, Map(RelativeUriVar -> "/c").get, clock, Timeout)
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY1"))
    clock.advance(Duration.ofMinutes(57))
    assertEquals(inThread(p.credentials()).get(10, Wait).map(_.accessKeyId), Right("KEY1"))
    // no back-off was recorded: the very next call refreshes
    assertEquals(p.credentials().map(_.accessKeyId), Right("KEY3"))
    assertEquals(calls.get, 3)

  test("(e) S2d: a clock that throws while publishing cannot leave the in-flight flag set"):
    // now() call 1: the decision; call 2: the publication after the fetch, which throws
    val nowCalls = java.util.concurrent.atomic.AtomicInteger(0)
    val clock = new Clock:
      def now(): Instant =
        if nowCalls.incrementAndGet() == 2 then throw IllegalStateException("fixture clock failure")
        else t0
    val transport = RecordingTransport(_ => okReply(Some(t0.plusSeconds(3600))))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      clock,
      Duration.ofMillis(200)
    )
    intercept[IllegalStateException](p.credentials())
    // had the flag stayed set, this caller would wait and end as "refresh timed out"
    val next = inThread(p.credentials()).get(20, Wait)
    assertEquals(next.map(_.accessKeyId), Right(KeyId))
    assertEquals(transport.requests.size, 2)

  test("(e) S2d: an error thrown out of the fetch clears the flag and records no back-off"):
    val calls = java.util.concurrent.atomic.AtomicInteger(0)
    val transport = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        if calls.incrementAndGet() == 1 then throw LinkageError("fixture fatal error")
        else okReply(Some(t0.plusSeconds(3600)))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      Duration.ofMillis(200)
    )
    // caught by hand: munit's `intercept` does not catch JVM-fatal errors
    val thrown =
      try
        p.credentials()
        None
      catch case e: LinkageError => Some(e.getMessage)
    assertEquals(thrown, Some("fixture fatal error"))
    assertEquals(inThread(p.credentials()).get(20, Wait).map(_.accessKeyId), Right(KeyId))
    assertEquals(calls.get, 2)

  test("(e) single-flight: a transport that throws still releases the waiters"):
    val entered = java.util.concurrent.CountDownLatch(1)
    val gate = java.util.concurrent.CountDownLatch(1)
    val transport = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        entered.countDown()
        gate.await(20, Wait)
        throw IllegalStateException(s"boom $Secret")
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      Timeout
    )
    val refresher = inThread(p.credentials())
    assert(entered.await(10, Wait))
    val waiter = inThread(p.credentials())
    gate.countDown()
    for r <- Vector(refresher, waiter) do
      val result = r.get(10, Wait)
      assertEquals(result.left.toOption, Some("container: transport failed"))
      assertNoSecret(result.toString)

  test("the guard has one home: core.json.JsonGuard; core.aws.JsonGuard forwards to it"):
    assert(scholarchain.core.aws.JsonGuard eq scholarchain.core.json.JsonGuard)
    assertEquals(scholarchain.core.aws.JsonGuard.MaxDepth, 32)
    assert(scholarchain.core.aws.JsonGuard.depthWithin("[[1]]", 2))

  test("(e) concurrent callers trigger ONE fetch"):
    val started = java.util.concurrent.CountDownLatch(1)
    val fetches = java.util.concurrent.atomic.AtomicInteger(0)
    val transport = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        fetches.incrementAndGet()
        Thread.sleep(100) // hold the lock long enough for every caller to queue behind it
        okReply(Some(t0.plusSeconds(3600)))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      Timeout
    )
    val results = java.util.concurrent.ConcurrentLinkedQueue[Either[String, AwsCredentials]]()
    val call: Runnable = () =>
      started.await()
      results.add(p.credentials())
      ()
    val threads = Vector.fill(16)(Thread(call))
    threads.foreach(_.start())
    started.countDown()
    threads.foreach(_.join(10000))
    assertEquals(results.size, 16)
    assert(results.stream().allMatch(_.isRight))
    assertEquals(fetches.get, 1, "concurrent callers each fetched")

  test("(e) a reply that is already expired, or about to be, is refused"):
    for expiry <- Vector(t0.minusSeconds(1), t0, t0.plusSeconds(30)) do
      val p = ContainerCredentialsProvider(
        RecordingTransport(_ => okReply(Some(expiry))),
        Map(RelativeUriVar -> "/c").get,
        Clock.fixed(t0),
        Timeout
      )
      assert(p.credentials().left.exists(_.contains("expired or about to be")), expiry.toString)
    val fine = ContainerCredentialsProvider(
      RecordingTransport(_ => okReply(Some(t0.plusSeconds(31)))),
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      Timeout
    )
    assert(fine.credentials().isRight)

  test("(e) a reply without Expiration is returned but never cached"):
    val transport = RecordingTransport(_ => okReply(None))
    val p = ContainerCredentialsProvider(
      transport,
      Map(RelativeUriVar -> "/c").get,
      Clock.fixed(t0),
      Timeout
    )
    assertEquals(p.credentials().map(_.expiration), Right(None))
    assert(p.credentials().isRight)
    assertEquals(transport.requests.size, 2)

  test("parseReply reads the documented fields; Expiration is an ISO-8601 instant"):
    val c = parseReply(bytes(replyJson(Some(t0)))).fold(e => fail(e), identity)
    assertEquals(
      (c.accessKeyId, c.secretAccessKey, c.sessionToken, c.expiration),
      (KeyId, Secret, Some(Token), Some(t0))
    )
    val noToken = parseReply(bytes(s"""{"AccessKeyId":"$KeyId","SecretAccessKey":"$Secret"}"""))
    assertEquals(noToken.map(c => (c.sessionToken, c.expiration)), Right((None, None)))

object CredentialsSuite:
  // Sentinel values: obviously fake, and searched for in every diagnostic string.
  val KeyId = "SENTINELKEYID0001"
  val Secret = "SENTINEL-SECRET-ACCESS-KEY-aa11"
  val Token = "SENTINEL-SESSION-TOKEN-bb22"
  val AuthToken = "SENTINEL-AUTHORIZATION-TOKEN-cc33"
  val Timeout: Duration = Duration.ofSeconds(2)

  /** One non-ASCII character (U+00E9), built from its code point so the source stays ASCII. */
  val NonAscii: String = String.valueOf(233.toChar)

  /** Fake credentials through the only constructor path there is (`AwsCredentials.of`). */
  def fakeCredentials(
      keyId: String,
      secret: String,
      token: Option[String],
      expiration: Option[Instant]
  ): AwsCredentials =
    AwsCredentials.of(keyId, secret, token, expiration).fold(e => throw AssertionError(e), identity)

  def assertNoSecret(text: String): Unit =
    for s <- Vector(KeyId, Secret, Token, AuthToken, "SENTINEL") do
      if text.contains(s) then throw AssertionError(s"a secret sentinel leaked into: $text")

  def replyJson(expiration: Option[Instant], keyId: String = KeyId): String =
    val exp = expiration.fold("")(e => s""","Expiration":"$e"""")
    s"""{"AccessKeyId":"$keyId","SecretAccessKey":"$Secret","Token":"$Token"$exp}"""

  def okReply(expiration: Option[Instant], keyId: String = KeyId): HttpOutcome =
    HttpOutcome.Response(
      200,
      Map("content-type" -> Vector("application/json")),
      replyJson(expiration, keyId).getBytes(UTF_8)
    )

  /** A fake transport: records every request and time-out, answers with `reply`. No network. */
  final class RecordingTransport(reply: HttpRequest => HttpOutcome) extends HttpTransport:
    private val seen = mutable.ArrayBuffer.empty[(HttpRequest, Duration)]
    def requests: Vector[HttpRequest] = seen.map(_._1).toVector
    def timeouts: Vector[Duration] = seen.map(_._2).toVector
    def send(req: HttpRequest, timeout: Duration): HttpOutcome =
      seen += ((req, timeout))
      reply(req)

  final class SteppingClock(start: Instant) extends Clock:
    private var current = start
    def now(): Instant = current
    def advance(d: Duration): Unit = current = current.plus(d)
