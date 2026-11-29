package scholarchain.core.config

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.typesafe.config.{Config, ConfigException, ConfigFactory, ConfigParseOptions}
import com.typesafe.config.ConfigResolveOptions

import scholarchain.core.blocking.Blocking
import scholarchain.core.enums.VectorDistance
import scholarchain.core.port.ObjectKey
import scholarchain.core.time.TimeWindow

/** Loads [[ScholarChainConfig]] from layered sources (README:1078).
  *
  * Precedence, highest first:
  *   1. explicit overrides passed by the caller (for example job-driver arguments);
  *   2. environment variables, ONLY through the fixed [[ConfigLoader.EnvironmentVariables]] mapping
  *      (names as in README:2639-2674);
  *   3. the environment file (for example `<env>.conf`; owned outside core);
  *   4. the base file (`application.conf`; owned outside core);
  *   5. core's `reference.conf`, which holds no value from the README:1078 list.
  *
  * Every supplied file must declare a supported `scholarchain.configVersion`. Files are resolved
  * without system environment substitution, so the mapping table is the only route from the
  * environment. Secrets are references only: every key path is checked segment by segment, after
  * lowercasing and removing `_`, `-` and `.`, for a [[ConfigLoader.SecretWords]] word anywhere in
  * the segment. A match is refused (`SECRET_VALUE_KEY`) unless the key lives under
  * `scholarchain.secretRefs` or its last segment ends with `SecretRef`. The reviewed schema keys
  * read by this loader (for example `retrieval.contextTokenBudget`, README:2668) are exempt by
  * exact path. All errors are reported together.
  *
  * Threshold ordering (`rejectThreshold <= llmBandMin <= llmBandMax <= acceptThreshold`) is a
  * STRUCTURAL constraint of the shared configuration contract only: a configuration that violates
  * it cannot describe a coherent decision band. Choosing the threshold values, justifying and
  * evaluating them (README:2682) and implementing match decisions remain entity-resolution
  * responsibilities.
  */
object ConfigLoader:
  val Root = "scholarchain"
  val SupportedVersions: Set[Int] = Set(1)

  val EnvironmentVariables: Vector[(String, String)] = Vector(
    "scholarchain.application.environment" -> "SCHOLARCHAIN_ENVIRONMENT",
    "scholarchain.application.region" -> "AWS_REGION",
    "scholarchain.storage.rawBucket" -> "RAW_BUCKET",
    "scholarchain.storage.curatedBucket" -> "CURATED_BUCKET",
    "scholarchain.storage.graphBucket" -> "GRAPH_BUCKET",
    "scholarchain.storage.ragBucket" -> "RAG_BUCKET",
    "scholarchain.neptune.endpoint" -> "NEPTUNE_ENDPOINT",
    "scholarchain.s3Vectors.vectorBucket" -> "VECTOR_BUCKET",
    "scholarchain.models.embeddingModel" -> "EMBEDDING_MODEL_ID",
    "scholarchain.models.synthesisModel" -> "SYNTHESIS_MODEL_ID",
    "scholarchain.models.verificationModel" -> "VERIFICATION_MODEL_ID"
  )

  /** Config paths that must never have a default in core (README:1078). */
  val NoDefaultPaths: Vector[String] = Vector(
    "application.region",
    "storage.rawBucket",
    "storage.curatedBucket",
    "storage.graphBucket",
    "storage.ragBucket",
    "neptune.endpoint",
    "s3Vectors.vectorBucket",
    "s3Vectors.indexes",
    "entityResolution.acceptThreshold",
    "entityResolution.rejectThreshold",
    "entityResolution.llmBandMin",
    "entityResolution.llmBandMax",
    "models.embeddingModel",
    "models.synthesisModel",
    "models.verificationModel",
    "graph.windows",
    "graph.bridgeAlgorithm",
    "graph.bridgeParameters",
    // Phase 4 limits and versions: evaluation configuration (README:2682), never core defaults
    "ingestion.maxPairExpansionTeamSize",
    "blocking.version",
    "blocking.maxBlockSize",
    "blocking.coauthorContextMaxTeamSize"
  ).map(p => s"$Root.$p")

  /** Text sources; `None` means the layer is absent. */
  final case class Sources(
      overrides: Map[String, String] = Map.empty,
      environment: Map[String, String] = Map.empty,
      environmentFile: Option[(String, String)] = None,
      baseFile: Option[(String, String)] = None
  )

  def loadFiles(
      overrides: Map[String, String],
      environment: Map[String, String],
      environmentFile: Option[Path],
      baseFile: Option[Path]
  ): Either[Vector[ConfigError], ScholarChainConfig] =
    def read(p: Path): Either[ConfigError, (String, String)] =
      try Right(p.toString -> new String(Files.readAllBytes(p), UTF_8))
      catch
        case NonFatal(e) => Left(ConfigError(p.toString, ConfigErrorCode.PARSE_ERROR, e.toString))
    val env = environmentFile.map(read)
    val base = baseFile.map(read)
    val ioErrors = (env.toVector ++ base.toVector).collect { case Left(e) => e }
    if ioErrors.nonEmpty then Left(ioErrors)
    else
      load(
        Sources(
          overrides,
          environment,
          env.flatMap(_.toOption),
          base.flatMap(_.toOption)
        )
      )

  /** Phase 7 config paths. All are OPTIONAL for [[load]] (a configuration without them parses
    * exactly as before) and none may ever have a default in core's reference.conf; a process that
    * needs one names its section in [[loadRequiring]].
    */
  val Phase7NoDefaultPaths: Vector[String] = Vector(
    "storage.layout",
    "neptune.iamAuth",
    "neptune.loaderRoleArn",
    "neptune.bulkLoadS3Prefix",
    "s3Vectors.dimension",
    "s3Vectors.distanceMetric",
    "dynamoTables"
  ).map(p => s"$Root.$p")

  /** Upper bound of `s3Vectors.dimension` (confirmed service limit, as `EmbeddingSpec`). */
  val MaxVectorDimension = 4096

  /** Loads the configuration; the optional Phase 7 sections are read only when present. */
  def load(sources: Sources): Either[Vector[ConfigError], ScholarChainConfig] =
    loadRequiring(sources, Set.empty)

  /** Like [[load]], but every section in `required` must be present and complete (a process names
    * the sections it needs, for example `Set(DYNAMO_TABLES, S3_LAYOUT)`); each missing key is
    * reported as `MISSING`.
    */
  def loadRequiring(
      sources: Sources,
      required: Set[ConfigSection]
  ): Either[Vector[ConfigError], ScholarChainConfig] =
    val parsed =
      Vector(sources.environmentFile, sources.baseFile).flatten.map((name, text) =>
        parseFile(name, text)
      )
    val fileErrors = parsed.collect { case Left(e) => e }.flatten
    if fileErrors.nonEmpty then Left(fileErrors)
    else
      val files = parsed.collect { case Right(c) => c }
      val reference = ConfigFactory.parseResources(getClass.getClassLoader, "reference.conf")
      val envLayer = ConfigFactory.parseMap(
        EnvironmentVariables
          .flatMap((path, name) => sources.environment.get(name).map(v => path -> (v: AnyRef)))
          .toMap
          .asJava,
        "environment variables"
      )
      val overrideLayer =
        ConfigFactory.parseMap(
          sources.overrides.view.mapValues(v => v: AnyRef).toMap.asJava,
          "overrides"
        )
      val layers = Vector(overrideLayer, envLayer) ++ files :+ reference
      try
        val merged = layers.reduceLeft(_.withFallback(_)).resolve(ConfigResolveOptions.noSystem())
        extract(merged, required)
      catch
        case e: ConfigException =>
          Left(Vector(ConfigError(Root, ConfigErrorCode.PARSE_ERROR, e.getMessage)))

  private def parseFile(name: String, text: String): Either[Vector[ConfigError], Config] =
    try
      val c =
        ConfigFactory.parseString(text, ConfigParseOptions.defaults().setOriginDescription(name))
      val path = s"$Root.configVersion"
      if !c.hasPath(path) then
        Left(
          Vector(ConfigError(path, ConfigErrorCode.UNSUPPORTED_CONFIG_VERSION, s"$name has none"))
        )
      else
        val v = c.getValue(path).unwrapped()
        v match
          case n: java.lang.Integer if SupportedVersions(n.intValue) => Right(c)
          case other                                                 =>
            Left(
              Vector(
                ConfigError(
                  path,
                  ConfigErrorCode.UNSUPPORTED_CONFIG_VERSION,
                  s"$name declares $other; supported: ${SupportedVersions.mkString(",")}"
                )
              )
            )
    catch
      case e: ConfigException =>
        Left(Vector(ConfigError(name, ConfigErrorCode.PARSE_ERROR, e.getMessage)))

  /** Secret words, matched anywhere in a normalised key segment. */
  val SecretWords: Vector[String] = Vector(
    "password",
    "passwd",
    "passphrase",
    "secret",
    "token",
    "apikey",
    "accesskey",
    "secretkey",
    "privatekey",
    "credential",
    "clientsecret",
    "sessionkey",
    "signingkey"
  )

  private def normalisedSegment(s: String): String =
    s.toLowerCase(java.util.Locale.ROOT).filterNot(c => c == '_' || c == '-' || c == '.')

  /** Whether a key path (relative to `scholarchain`) names a secret VALUE. References are allowed:
    * keys under `secretRefs` and keys whose last segment ends with `SecretRef`.
    */
  def namesSecretValue(key: String): Boolean =
    val segments = key.split('.').toVector
    val isReference = segments.headOption.contains("secretRefs") ||
      segments.lastOption.exists(normalisedSegment(_).endsWith("secretref"))
    !isReference && segments.exists(seg => SecretWords.exists(normalisedSegment(seg).contains))

  private def extract(
      c: Config,
      required: Set[ConfigSection]
  ): Either[Vector[ConfigError], ScholarChainConfig] =
    val r = Reader(c)
    def p(s: String) = s"$Root.$s"
    // An optional Phase 7 value: read when present, or when its section is required (then a
    // missing key is reported as MISSING by the read itself).
    def opt[A](path: String, needed: Boolean)(read: String => A): Option[A] =
      if needed || c.hasPath(p(path)) then Some(read(p(path))) else None
    def location(path: String): S3LocationConfig =
      S3LocationConfig(r.bucket(s"$path.bucket"), r.keyPrefix(s"$path.prefix"))
    val version = r.int(p("configVersion"))
    if !SupportedVersions(version) then
      r.error(p("configVersion"), ConfigErrorCode.UNSUPPORTED_CONFIG_VERSION, s"$version")
    val cfg = ScholarChainConfig(
      configVersion = version,
      application =
        ApplicationConfig(r.str(p("application.environment")), r.str(p("application.region"))),
      storage = StorageConfig(
        r.str(p("storage.rawBucket")),
        r.str(p("storage.curatedBucket")),
        r.str(p("storage.graphBucket")),
        r.str(p("storage.ragBucket")),
        opt("storage.layout", required(ConfigSection.S3_LAYOUT)) { path =>
          S3LayoutConfig(
            raw = location(s"$path.raw"),
            curated = location(s"$path.curated"),
            graph = location(s"$path.graph"),
            semanticContext = location(s"$path.semanticContext"),
            reports = location(s"$path.reports"),
            logs = location(s"$path.logs")
          )
        }
      ),
      neptune = NeptuneConfig(
        r.str(p("neptune.endpoint")),
        r.positiveInt(p("neptune.port")),
        r.positiveInt(p("neptune.queryTimeoutMs")),
        opt("neptune.iamAuth", required(ConfigSection.NEPTUNE_RUNTIME))(r.bool),
        opt("neptune.loaderRoleArn", required(ConfigSection.NEPTUNE_BULK_LOAD))(r.roleArn),
        opt("neptune.bulkLoadS3Prefix", required(ConfigSection.NEPTUNE_BULK_LOAD))(r.s3Prefix)
      ),
      s3Vectors = S3VectorsConfig(
        r.str(p("s3Vectors.vectorBucket")),
        VectorIndexes(
          r.str(p("s3Vectors.indexes.researchers")),
          r.str(p("s3Vectors.indexes.communities")),
          r.str(p("s3Vectors.indexes.abstracts")),
          r.str(p("s3Vectors.indexes.paths")),
          r.str(p("s3Vectors.indexes.topicInstitutions"))
        ),
        opt("s3Vectors.dimension", required(ConfigSection.VECTOR_RUNTIME))(r.dimension),
        opt("s3Vectors.distanceMetric", required(ConfigSection.VECTOR_RUNTIME))(path =>
          r.token(path, VectorDistance.fromToken, "cosine|euclidean")
            .getOrElse(VectorDistance.COSINE)
        )
      ),
      entityResolution = EntityResolutionConfig(
        r.str(p("entityResolution.policyVersion")),
        r.unit(p("entityResolution.acceptThreshold")),
        r.unit(p("entityResolution.rejectThreshold")),
        r.unit(p("entityResolution.llmBandMin")),
        r.unit(p("entityResolution.llmBandMax"))
      ),
      retrieval = RetrievalConfig(
        r.positiveInt(p("retrieval.graphLimit")),
        r.positiveInt(p("retrieval.vectorLimit")),
        r.positiveInt(p("retrieval.contextTokenBudget")),
        r.str(p("retrieval.fusionPolicyVersion"))
      ),
      models = ModelsConfig(
        r.str(p("models.embeddingModel")),
        r.str(p("models.synthesisModel")),
        r.str(p("models.verificationModel"))
      ),
      operations = OperationsConfig(
        r.positiveInt(p("operations.synchronousDeadlineMs")),
        r.nonNegativeInt(p("operations.maxWorkflowRetries")),
        r.positiveInt(p("operations.maxConcurrentLlmCalls"))
      ),
      graph = GraphConfig(
        r.windows(p("graph.windows")),
        r.str(p("graph.bridgeAlgorithm")),
        r.strMap(p("graph.bridgeParameters")),
        r.positiveInt(p("graph.representativeWorkLimit"))
      ),
      ingestion = IngestionConfig(
        r.positiveInt(p("ingestion.largeTeamThreshold")),
        r.int(p("ingestion.minYear")),
        r.positiveInt(p("ingestion.maxPairExpansionTeamSize"))
      ),
      blocking = BlockingConfig(
        r.str(p("blocking.version")),
        r.positiveInt(p("blocking.maxBlockSize")),
        r.positiveInt(p("blocking.coauthorContextMaxTeamSize"))
      ),
      secretRefs = r.strMap(p("secretRefs"), optional = true),
      dynamoTables = opt("dynamoTables", required(ConfigSection.DYNAMO_TABLES)) { path =>
        DynamoTablesConfig(
          runLedger = r.tableName(s"$path.runLedger"),
          artifactRegistry = r.tableName(s"$path.artifactRegistry"),
          evidence = r.tableName(s"$path.evidence"),
          entityLinkCache = r.tableName(s"$path.entityLinkCache"),
          querySessions = r.tableName(s"$path.querySessions"),
          researcherMetrics = r.tableName(s"$path.researcherMetrics")
        )
      }
    )
    cfg.dynamoTables.foreach { t =>
      val names = t.productIterator.map(_.toString).toVector.filter(_.nonEmpty)
      if names.distinct.size != names.size then
        r.error(p("dynamoTables"), ConfigErrorCode.INVALID_VALUE, "two stores share a table name")
    }
    if c.hasPath(p("blocking.version")) && cfg.blocking.version != Blocking.Version then
      r.error(
        p("blocking.version"),
        ConfigErrorCode.INVALID_VALUE,
        s"'${cfg.blocking.version}' is not ${Blocking.Version}, the blocking version of this code"
      )
    val er = cfg.entityResolution
    if !(er.rejectThreshold <= er.llmBandMin && er.llmBandMin <= er.llmBandMax &&
        er.llmBandMax <= er.acceptThreshold)
    then
      r.error(
        p("entityResolution"),
        ConfigErrorCode.INVALID_VALUE,
        "required: rejectThreshold <= llmBandMin <= llmBandMax <= acceptThreshold"
      )
    if c.hasPath(Root) then
      c.getConfig(Root).entrySet().asScala.map(_.getKey).toVector.sorted.foreach { key =>
        if !r.knownPaths.contains(p(key)) && namesSecretValue(key) then
          r.error(
            p(key),
            ConfigErrorCode.SECRET_VALUE_KEY,
            "secret values are not configuration; use scholarchain.secretRefs or a *SecretRef key"
          )
      }
    r.result(cfg)

  private val RoleArn = "arn:aws[a-z-]*:iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/-]{1,512}".r
  private val TableName = "[A-Za-z0-9_.-]{3,255}".r

  /** Accumulates typed reads; a failed read records an error and yields a placeholder. */
  private final class Reader(c: Config):
    private val errors = Vector.newBuilder[ConfigError]
    private val read = scala.collection.mutable.Set.empty[String]

    /** Exact scalar schema paths read so far (reviewed, non-secret keys). Map-valued paths are
      * recorded too, but their entries are not exact matches, so map entries are still scanned.
      */
    def knownPaths: Set[String] = read.toSet

    def error(path: String, code: ConfigErrorCode, detail: String): Unit =
      errors += ConfigError(path, code, detail)

    def result[A](a: A): Either[Vector[ConfigError], A] =
      val all = errors.result()
      if all.isEmpty then Right(a) else Left(all)

    private def attempt[A](path: String, placeholder: A)(f: => A): A =
      read += path
      try f
      catch
        case _: ConfigException.Missing =>
          error(path, ConfigErrorCode.MISSING, "required and not set by any layer"); placeholder
        case e: ConfigException.WrongType =>
          error(path, ConfigErrorCode.WRONG_TYPE, e.getMessage); placeholder
        case e: ConfigException =>
          error(path, ConfigErrorCode.INVALID_VALUE, e.getMessage); placeholder

    def str(path: String): String =
      val s = attempt(path, "")(c.getString(path))
      if s.isBlank && c.hasPath(path) then error(path, ConfigErrorCode.INVALID_VALUE, "blank")
      s

    def int(path: String): Int = attempt(path, 0)(c.getInt(path))

    def positiveInt(path: String): Int =
      val n = attempt(path, 1)(c.getInt(path))
      if n < 1 then error(path, ConfigErrorCode.INVALID_VALUE, s"$n must be >= 1")
      n

    def nonNegativeInt(path: String): Int =
      val n = attempt(path, 0)(c.getInt(path))
      if n < 0 then error(path, ConfigErrorCode.INVALID_VALUE, s"$n must be >= 0")
      n

    // Phase 7 readers. A value that fails its rule is INVALID_VALUE; the detail never repeats a
    // value that could identify an account (role ARN) beyond what the key path already says.

    def bool(path: String): Boolean = attempt(path, false)(c.getBoolean(path))

    private def checked(path: String, rule: String => Boolean, detail: String): String =
      val s = str(path)
      if c.hasPath(path) && !s.isBlank && !rule(s) then
        error(path, ConfigErrorCode.INVALID_VALUE, detail)
      s

    /** A case-sensitive configuration token, parsed by `parse`. None when absent or invalid. */
    def token[A](path: String, parse: String => Option[A], expected: String): Option[A] =
      val s = str(path)
      if !c.hasPath(path) || s.isBlank then None
      else
        val v = parse(s)
        if v.isEmpty then error(path, ConfigErrorCode.INVALID_VALUE, s"must be one of $expected")
        v

    /** A vector dimension, 1..[[MaxVectorDimension]]. */
    def dimension(path: String): Int =
      val n = positiveInt(path)
      if n > MaxVectorDimension then
        error(path, ConfigErrorCode.INVALID_VALUE, s"$n exceeds $MaxVectorDimension")
      n

    def roleArn(path: String): String = checked(path, RoleArn.matches, "not an IAM role ARN")

    def tableName(path: String): String =
      checked(path, TableName.matches, "not a DynamoDB table name ([A-Za-z0-9_.-]{3,255})")

    def bucket(path: String): String =
      checked(path, s => ObjectKey.checkBucket(s).isRight, "not an S3 bucket name")

    /** A key prefix: empty, or ending with `/` (ObjectKey grammar). Unlike [[str]], an empty value
      * is valid (the bucket root).
      */
    def keyPrefix(path: String): String =
      val s = attempt(path, "")(c.getString(path))
      if c.hasPath(path) && ObjectKey.checkPrefix(s).isLeft then
        error(path, ConfigErrorCode.INVALID_VALUE, "not a key prefix (empty or ending with '/')")
      s

    /** `s3://<bucket>/<prefix>/`. */
    def s3Prefix(path: String): String =
      def ok(s: String): Boolean =
        s.startsWith("s3://") && {
          val rest = s.substring(5)
          val slash = rest.indexOf('/')
          slash > 0 && ObjectKey.checkBucket(rest.substring(0, slash)).isRight &&
          ObjectKey.checkPrefix(rest.substring(slash + 1)).isRight
        }
      checked(path, ok, "not s3://<bucket>/<prefix>/")

    def unit(path: String): Double =
      val d = attempt(path, 0.0)(c.getDouble(path))
      if d.isNaN || d < 0.0 || d > 1.0 then
        error(path, ConfigErrorCode.INVALID_VALUE, s"$d must be within [0, 1]")
      d

    def strMap(path: String, optional: Boolean = false): Map[String, String] =
      if optional && !c.hasPath(path) then Map.empty
      else
        attempt(path, Map.empty[String, String]) {
          val sub = c.getConfig(path)
          sub.entrySet().asScala.map(e => e.getKey -> sub.getString(e.getKey)).toMap
        }

    def windows(path: String): Vector[TimeWindow] =
      val ws = attempt(path, Vector.empty[TimeWindow]) {
        c.getConfigList(path)
          .asScala
          .toVector
          .map(w => TimeWindow(w.getInt("startYear"), w.getInt("endYear")))
      }
      if c.hasPath(path) && ws.isEmpty then error(path, ConfigErrorCode.INVALID_VALUE, "no windows")
      ws.zipWithIndex.foreach { (w, i) =>
        TimeWindow
          .validate(w, s"$path[$i]")
          .foreach(f => error(s"$path[$i]", ConfigErrorCode.INVALID_VALUE, f.detail))
      }
      ws
