package scholarchain.core.config

import java.nio.file.Paths

import scala.io.Source

import com.typesafe.config.ConfigFactory

import scholarchain.core.time.TimeWindow

class ConfigSuite extends munit.FunSuite:

  private def resource(name: String): String =
    val src = Source.fromResource(name)(using scala.io.Codec.UTF8)
    try src.mkString
    finally src.close()

  private val base = "base-fixture.conf" -> resource("config/base-fixture.conf")
  private def envFile(body: String) =
    "env-fixture.conf" -> s"scholarchain { configVersion = 1\n$body\n}"

  private def load(
      overrides: Map[String, String] = Map.empty,
      env: Map[String, String] = Map.empty,
      environmentFile: Option[(String, String)] = None,
      baseFile: Option[(String, String)] = Some(base)
  ) = ConfigLoader.load(ConfigLoader.Sources(overrides, env, environmentFile, baseFile))

  private def bucket(r: Either[Vector[ConfigError], ScholarChainConfig]): String =
    r.fold(e => fail(e.mkString("\n")), _.storage.rawBucket)

  test("a complete base file loads into the typed configuration"):
    val c = load().fold(e => fail(e.mkString("\n")), identity)
    assertEquals(c.configVersion, 1)
    assertEquals(c.graph.windows, Vector(TimeWindow(2000, 2005), TimeWindow(2006, 2010)))
    assertEquals(c.graph.bridgeParameters, Map("samples" -> "8"))
    assertEquals(c.entityResolution.acceptThreshold, 0.9)
    assertEquals(c.secretRefs, Map("neptuneAuth" -> "fixture/secret-name"))

  test("precedence: override > mapped env variable > environment file > base file"):
    val env = Map("RAW_BUCKET" -> "from-env")
    val file = Some(envFile("storage.rawBucket = \"from-env-file\""))
    val key = "scholarchain.storage.rawBucket"
    assertEquals(bucket(load()), "fixture-raw-base")
    assertEquals(bucket(load(environmentFile = file)), "from-env-file")
    assertEquals(bucket(load(env = env, environmentFile = file)), "from-env")
    assertEquals(bucket(load(Map(key -> "from-override"), env, file)), "from-override")

  test("only mapped environment variables are read"):
    val c =
      load(env = Map("SCHOLARCHAIN_STORAGE_RAWBUCKET" -> "ignored", "AWS_REGION" -> "fixture-env"))
    assertEquals(c.map(_.storage.rawBucket), Right("fixture-raw-base"))
    assertEquals(c.map(_.application.region), Right("fixture-env"))

  test("string overrides of numeric keys are converted and validated"):
    val c = load(Map("scholarchain.neptune.port" -> "8"))
    assertEquals(c.map(_.neptune.port), Right(8))
    val bad = load(Map("scholarchain.neptune.port" -> "eight"))
    assertEquals(bad.left.map(_.map(_.code)), Left(Vector(ConfigErrorCode.WRONG_TYPE)))

  test("core's reference.conf alone is incomplete: every README:1078 value must be supplied"):
    val r = load(baseFile = None)
    val missing = r.left.toOption.get.filter(_.code == ConfigErrorCode.MISSING).map(_.path).toSet
    ConfigLoader.NoDefaultPaths.filterNot(_.endsWith("s3Vectors.indexes")).foreach { p =>
      assert(missing.contains(p), s"$p must be reported missing")
    }

  test("core's reference.conf contains none of the README:1078 values"):
    val reference = ConfigFactory.parseResources(getClass.getClassLoader, "reference.conf")
    ConfigLoader.NoDefaultPaths.foreach(p => assert(!reference.hasPath(p), p))
    assertEquals(reference.getInt("scholarchain.configVersion"), 1)

  test("each supplied file must declare a supported configVersion"):
    val v2 = "v2.conf" -> "scholarchain { configVersion = 2 }"
    assertEquals(
      load(environmentFile = Some(v2)).left.map(_.map(_.code)),
      Left(Vector(ConfigErrorCode.UNSUPPORTED_CONFIG_VERSION))
    )
    val none = "none.conf" -> "scholarchain { storage.rawBucket = x }"
    assertEquals(
      load(environmentFile = Some(none)).left.map(_.map(_.code)),
      Left(Vector(ConfigErrorCode.UNSUPPORTED_CONFIG_VERSION))
    )

  test("all errors are reported together"):
    val file = envFile(
      "entityResolution.acceptThreshold = 1.5\nretrieval.graphLimit = 0\ngraph.windows = [ { startYear = 2010, endYear = 2005 } ]"
    )
    val errors = load(environmentFile = Some(file)).left.toOption.get.map(_.path).toSet
    assert(errors.contains("scholarchain.entityResolution.acceptThreshold"))
    assert(errors.contains("scholarchain.retrieval.graphLimit"))
    assert(errors.contains("scholarchain.graph.windows[0]"))

  test("threshold ordering is enforced: reject <= llmBandMin <= llmBandMax <= accept"):
    val file = envFile("entityResolution.llmBandMin = 0.05")
    val errors = load(environmentFile = Some(file)).left.toOption.get
    assertEquals(errors.map(_.path), Vector("scholarchain.entityResolution"))

  test("secret values are refused; secret references are accepted"):
    val file = envFile(
      "neptune.password = \"FAKE-TEST-VALUE-NOT-A-SECRET\"\nneptune.authSecretRef = \"fixture/ref\""
    )
    val errors = load(environmentFile = Some(file)).left.toOption.get
    assertEquals(
      errors.map(e => e.path -> e.code),
      Vector("scholarchain.neptune.password" -> ConfigErrorCode.SECRET_VALUE_KEY)
    )

  test("secret words are matched anywhere in a case- and separator-normalised segment"):
    val refused = Vector(
      "neptune.accessKeyId",
      "neptune.secretKey",
      "neptune.privateKey",
      "neptune.api_key",
      "aws.aws_secret_access_key",
      "oauth.clientSecretValue",
      "neptune.passphrase",
      "credentials.user",
      "graph.bridgeParameters.apiKey"
    )
    val body = refused.map(k => s"$k = \"FAKE-TEST-VALUE-NOT-A-SECRET\"").mkString("\n")
    val errors = load(environmentFile = Some(envFile(body))).left.toOption.get
    assertEquals(
      errors.filter(_.code == ConfigErrorCode.SECRET_VALUE_KEY).map(_.path).toSet,
      refused.map(k => s"scholarchain.$k").toSet
    )
    assertEquals(errors.map(_.code).toSet, Set(ConfigErrorCode.SECRET_VALUE_KEY))

  test("secret references and reviewed README keys are not refused"):
    val file = envFile(
      "neptune.neptuneSecretRef = \"fixture/ref\"\nsecretRefs.neptune = \"fixture/ref-2\""
    )
    val c = load(environmentFile = Some(file)).fold(e => fail(e.mkString("\n")), identity)
    assertEquals(c.secretRefs.get("neptune"), Some("fixture/ref-2"))
    assertEquals(
      c.retrieval.contextTokenBudget,
      100,
      "retrieval.contextTokenBudget is a schema key"
    )
    assert(!ConfigLoader.namesSecretValue("secretRefs.neptuneToken"))
    assert(!ConfigLoader.namesSecretValue("neptune.neptuneSecretRef"))
    assert(
      ConfigLoader.namesSecretValue("retrieval.contextTokenBudget"),
      "the word matches; the schema path is exempt"
    )
    assert(ConfigLoader.namesSecretValue("x.ACCESS-KEY"))

  test("files are resolved without system environment substitution"):
    val file = envFile("storage.rawBucket = ${PATH}")
    assertEquals(
      load(environmentFile = Some(file)).left.map(_.map(_.code)),
      Left(Vector(ConfigErrorCode.PARSE_ERROR))
    )

  test("loadFiles reads files from disk and reports unreadable ones"):
    val missing = Paths.get("/nonexistent/scholarchain-fixture.conf")
    val r = ConfigLoader.loadFiles(Map.empty, Map.empty, Some(missing), None)
    assertEquals(r.left.map(_.map(_.code)), Left(Vector(ConfigErrorCode.PARSE_ERROR)))
