package scholarchain.core.config

import scala.io.Source

import com.typesafe.config.ConfigFactory

import scholarchain.core.enums.VectorDistance

/** Phase 7 configuration: additive OPTIONAL keys only. A configuration without them loads exactly
  * as before; with them they are typed and validated; none has a default; none is a secret.
  */
class Phase7ConfigSuite extends munit.FunSuite:

  private def resource(name: String): String =
    val src = Source.fromResource(name)(using scala.io.Codec.UTF8)
    try src.mkString
    finally src.close()

  private val base = "base-fixture.conf" -> resource("config/base-fixture.conf")
  private def envFile(body: String) =
    "env-fixture.conf" -> s"scholarchain { configVersion = 1\n$body\n}"

  private def load(body: String = "", required: Set[ConfigSection] = Set.empty) =
    ConfigLoader.loadRequiring(
      ConfigLoader.Sources(
        environmentFile = Option.when(body.nonEmpty)(envFile(body)),
        baseFile = Some(base)
      ),
      required
    )

  private def ok(body: String, required: Set[ConfigSection] = Set.empty): ScholarChainConfig =
    load(body, required).fold(e => fail(e.mkString("\n")), identity)

  private def errors(body: String, required: Set[ConfigSection] = Set.empty) =
    load(body, required).left.toOption.getOrElse(fail("loaded")).map(e => e.path -> e.code)

  private val Layout =
    """storage.layout {
      |  raw { bucket = "fixture-raw-base", prefix = "raw/" }
      |  curated { bucket = "fixture-curated", prefix = "curated/" }
      |  graph { bucket = "fixture-graph", prefix = "graph/" }
      |  semanticContext { bucket = "fixture-rag", prefix = "semantic-context/" }
      |  reports { bucket = "fixture-curated", prefix = "reports/" }
      |  logs { bucket = "fixture-curated", prefix = "" }
      |}""".stripMargin
  private val Tables =
    """dynamoTables {
      |  runLedger = "fixture-run-ledger"
      |  artifactRegistry = "fixture-artifact-registry"
      |  evidence = "fixture-evidence-bundles"
      |  entityLinkCache = "fixture-entity-link-cache"
      |  querySessions = "fixture-query-sessions"
      |  researcherMetrics = "fixture-researcher-metric-cache"
      |}""".stripMargin
  private val Neptune =
    """neptune.iamAuth = true
      |neptune.loaderRoleArn = "arn:aws:iam::000000000000:role/fixture-neptune-loader"
      |neptune.bulkLoadS3Prefix = "s3://fixture-graph/graph/bulk-load/"""".stripMargin
  private val Vectors =
    """s3Vectors.dimension = 1024
      |s3Vectors.distanceMetric = "cosine"""".stripMargin
  private val All = Vector(Layout, Tables, Neptune, Vectors).mkString("\n")

  test("without the Phase 7 keys the configuration loads exactly as before (all absent)"):
    val before = ConfigLoader.load(ConfigLoader.Sources(baseFile = Some(base)))
    val c = before.fold(e => fail(e.mkString("\n")), identity)
    assertEquals(load(), before, "load and loadRequiring(Set.empty) agree")
    assertEquals(c.dynamoTables, None)
    assertEquals(c.storage.layout, None)
    assertEquals(
      (c.neptune.iamAuth, c.neptune.loaderRoleArn, c.neptune.bulkLoadS3Prefix),
      (None, None, None)
    )
    assertEquals((c.s3Vectors.dimension, c.s3Vectors.distanceMetric), (None, None))
    // every pre-existing value is what it was
    assertEquals(c.storage.rawBucket, "fixture-raw-base")
    assertEquals(
      (c.neptune.endpoint, c.neptune.port, c.neptune.queryTimeoutMs),
      ("fixture-neptune.invalid", 1, 1000)
    )
    assertEquals(c.s3Vectors.vectorBucket, "fixture-vectors")
    assertEquals(c.s3Vectors.indexes.abstracts, "fixture-abstracts")
    assertEquals(c.secretRefs, Map("neptuneAuth" -> "fixture/secret-name"))
    // the positional constructors of the earlier shape still compile and mean the same
    assertEquals(NeptuneConfig("e", 1, 2), NeptuneConfig("e", 1, 2, None, None, None))
    assertEquals(StorageConfig("a", "b", "c", "d").layout, None)
    assertEquals(S3VectorsConfig("v", c.s3Vectors.indexes).dimension, None)

  test("all Phase 7 keys load into the typed configuration"):
    val c = ok(All, ConfigSection.values.toSet)
    assertEquals(
      c.dynamoTables,
      Some(
        DynamoTablesConfig(
          runLedger = "fixture-run-ledger",
          artifactRegistry = "fixture-artifact-registry",
          evidence = "fixture-evidence-bundles",
          entityLinkCache = "fixture-entity-link-cache",
          querySessions = "fixture-query-sessions",
          researcherMetrics = "fixture-researcher-metric-cache"
        )
      )
    )
    val layout = c.storage.layout.getOrElse(fail("no layout"))
    assertEquals(layout.raw, S3LocationConfig("fixture-raw-base", "raw/"))
    assertEquals(layout.semanticContext, S3LocationConfig("fixture-rag", "semantic-context/"))
    assertEquals(layout.logs, S3LocationConfig("fixture-curated", ""))
    assertEquals(
      layout.productElementNames.toVector,
      Vector("raw", "curated", "graph", "semanticContext", "reports", "logs")
    )
    assertEquals(c.neptune.iamAuth, Some(true))
    assertEquals(
      c.neptune.loaderRoleArn,
      Some("arn:aws:iam::000000000000:role/fixture-neptune-loader")
    )
    assertEquals(c.neptune.bulkLoadS3Prefix, Some("s3://fixture-graph/graph/bulk-load/"))
    assertEquals(c.s3Vectors.dimension, Some(1024))
    assertEquals(c.s3Vectors.distanceMetric, Some(VectorDistance.COSINE))
    assertEquals(
      ok("s3Vectors.distanceMetric = euclidean").s3Vectors.distanceMetric,
      Some(VectorDistance.EUCLIDEAN)
    )
    assertEquals(ok("neptune.iamAuth = false").neptune.iamAuth, Some(false))

  test("each section is optional by default and required on demand; missing keys are MISSING"):
    import ConfigErrorCode.MISSING
    assertEquals(
      errors("", Set(ConfigSection.DYNAMO_TABLES)),
      Vector(
        "runLedger",
        "artifactRegistry",
        "evidence",
        "entityLinkCache",
        "querySessions",
        "researcherMetrics"
      ).map(k => s"scholarchain.dynamoTables.$k" -> MISSING)
    )
    assertEquals(errors("", Set(ConfigSection.S3_LAYOUT)).size, 12)
    assert(errors("", Set(ConfigSection.S3_LAYOUT)).forall(_._2 == MISSING))
    assertEquals(
      errors("", Set(ConfigSection.NEPTUNE_RUNTIME)),
      Vector("scholarchain.neptune.iamAuth" -> MISSING)
    )
    assertEquals(
      errors("", Set(ConfigSection.NEPTUNE_BULK_LOAD)),
      Vector(
        "scholarchain.neptune.loaderRoleArn" -> MISSING,
        "scholarchain.neptune.bulkLoadS3Prefix" -> MISSING
      )
    )
    assertEquals(
      errors("", Set(ConfigSection.VECTOR_RUNTIME)),
      Vector(
        "scholarchain.s3Vectors.dimension" -> MISSING,
        "scholarchain.s3Vectors.distanceMetric" -> MISSING
      )
    )
    // a present but incomplete block is incomplete even when not required
    assertEquals(
      errors("""dynamoTables { runLedger = "fixture-run-ledger" }""").map(_._2).distinct,
      Vector(MISSING)
    )
    assertEquals(errors("""storage.layout { raw { bucket = "fixture-raw-base" } }""").size, 11)
    // each section loads on its own
    assert(load(Tables, Set(ConfigSection.DYNAMO_TABLES)).isRight)
    assert(load(Layout, Set(ConfigSection.S3_LAYOUT)).isRight)
    assert(load(Vectors, Set(ConfigSection.VECTOR_RUNTIME)).isRight)
    assert(
      load(Neptune, Set(ConfigSection.NEPTUNE_RUNTIME, ConfigSection.NEPTUNE_BULK_LOAD)).isRight
    )

  test("values are validated: table names, buckets, prefixes, ARN, dimension, metric, booleans"):
    import ConfigErrorCode.{INVALID_VALUE, WRONG_TYPE}
    def one(body: String, path: String, code: ConfigErrorCode = INVALID_VALUE) =
      assertEquals(errors(body), Vector(s"scholarchain.$path" -> code), body)
    one(Tables.replace("fixture-run-ledger", "no"), "dynamoTables.runLedger")
    one(Tables.replace("fixture-run-ledger", "has space"), "dynamoTables.runLedger")
    one(Tables.replace("fixture-run-ledger", "fixture-evidence-bundles"), "dynamoTables")
    one(Layout.replace("\"fixture-graph\"", "\"Not_A_Bucket\""), "storage.layout.graph.bucket")
    one(Layout.replace("\"graph/\"", "\"graph\""), "storage.layout.graph.prefix")
    one(Layout.replace("\"graph/\"", "\"/graph/\""), "storage.layout.graph.prefix")
    one(Layout.replace("\"graph/\"", "\"a/../b/\""), "storage.layout.graph.prefix")
    one("neptune.loaderRoleArn = \"fixture-role\"", "neptune.loaderRoleArn")
    one("neptune.loaderRoleArn = \"arn:aws:iam::12345:role/x\"", "neptune.loaderRoleArn")
    one("neptune.loaderRoleArn = \"arn:aws:s3:::fixture-bucket\"", "neptune.loaderRoleArn")
    one("neptune.bulkLoadS3Prefix = \"s3://fixture-graph/graph\"", "neptune.bulkLoadS3Prefix")
    one("neptune.bulkLoadS3Prefix = \"https://fixture-graph/graph/\"", "neptune.bulkLoadS3Prefix")
    one("neptune.bulkLoadS3Prefix = \"s3://Not_A_Bucket/graph/\"", "neptune.bulkLoadS3Prefix")
    one("neptune.iamAuth = \"maybe\"", "neptune.iamAuth", WRONG_TYPE)
    one("s3Vectors.dimension = 0", "s3Vectors.dimension")
    one("s3Vectors.dimension = 4097", "s3Vectors.dimension")
    one("s3Vectors.dimension = \"wide\"", "s3Vectors.dimension", WRONG_TYPE)
    one("s3Vectors.distanceMetric = \"dotproduct\"", "s3Vectors.distanceMetric")
    one("s3Vectors.distanceMetric = \"COSINE\"", "s3Vectors.distanceMetric")
    assertEquals(ok("s3Vectors.dimension = 4096").s3Vectors.dimension, Some(4096))
    assertEquals(
      ok("neptune.bulkLoadS3Prefix = \"s3://fixture-graph/\"").neptune.bulkLoadS3Prefix,
      Some("s3://fixture-graph/")
    )

  test("core's reference.conf has no default for any Phase 7 path, and no secret is configurable"):
    val reference = ConfigFactory.parseResources(getClass.getClassLoader, "reference.conf")
    ConfigLoader.Phase7NoDefaultPaths.foreach(p => assert(!reference.hasPath(p), p))
    assertEquals(ConfigLoader.Phase7NoDefaultPaths.size, 7)
    // credentials are never configuration: a secret-looking key under the new sections is refused
    import ConfigErrorCode.SECRET_VALUE_KEY
    for body <- Vector(
        "dynamoTables.accessKey = \"x\"",
        "neptune.password = \"x\"",
        "s3Vectors.secretAccessKey = \"x\"",
        "storage.layout.raw.sessionToken = \"x\"",
        "aws { accessKeyId = \"x\", secretAccessKey = \"y\" }"
      )
    do assert(errors(All + "\n" + body).exists(_._2 == SECRET_VALUE_KEY), body)
    // the new keys themselves are not mistaken for secrets
    assert(ConfigLoader.Phase7NoDefaultPaths.forall(p => !ConfigLoader.namesSecretValue(p)))
    for key <- Vector(
        "dynamoTables.querySessions",
        "dynamoTables.entityLinkCache",
        "neptune.loaderRoleArn",
        "storage.layout.semanticContext.prefix"
      )
    do assert(!ConfigLoader.namesSecretValue(key), key)

  test("the Phase 7 keys add no environment-variable mapping and no default path change"):
    assertEquals(ConfigLoader.EnvironmentVariables.size, 11)
    assertEquals(ConfigLoader.NoDefaultPaths.size, 22)
    assertEquals(ConfigLoader.SupportedVersions, Set(1))
    val env = Map("NEPTUNE_IAM_AUTH" -> "true", "S3_VECTORS_DIMENSION" -> "8")
    val c = ConfigLoader.load(ConfigLoader.Sources(environment = env, baseFile = Some(base)))
    assertEquals(c.map(_.neptune.iamAuth), Right(None))
    assertEquals(c.map(_.s3Vectors.dimension), Right(None))
    val viaOverride = ConfigLoader.load(
      ConfigLoader.Sources(
        overrides = Map("scholarchain.s3Vectors.dimension" -> "8"),
        baseFile = Some(base)
      )
    )
    assertEquals(viaOverride.map(_.s3Vectors.dimension), Right(Some(8)))
