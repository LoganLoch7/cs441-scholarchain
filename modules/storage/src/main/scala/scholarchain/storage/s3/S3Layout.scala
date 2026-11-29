package scholarchain.storage.s3

import scholarchain.core.config.{S3LayoutConfig, S3LocationConfig, StorageConfig}
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.model.ArtifactRecord
import scholarchain.core.port.{
  ArtifactRegistry,
  ObjectKey,
  ObjectStore,
  PortError,
  PutMode,
  S3Prefixes,
  WriteOutcome
}

/** The six data areas of the ScholarChain S3 layout. `conventionalPrefix` is the NAME of the area
  * (core `S3Prefixes`); the bucket and the actual prefix of each area come from
  * `scholarchain.storage.layout` and nowhere else.
  */
enum S3Area(val conventionalPrefix: String):
  case RAW extends S3Area(S3Prefixes.Raw)
  case CURATED extends S3Area(S3Prefixes.Curated)
  case GRAPH extends S3Area(S3Prefixes.Graph)
  case SEMANTIC_CONTEXT extends S3Area(S3Prefixes.SemanticContext)
  case REPORTS extends S3Area(S3Prefixes.Reports)
  case LOGS extends S3Area(S3Prefixes.Logs)

/** Versioned object keys of the six areas.
  *
  * KEY LAYOUT (the one definition; S2 and the Terraform bucket policies follow it):
  * {{{
  *   s3://<area bucket>/<area prefix>runs/<runId>/<relative path>
  * }}}
  *   - `<area bucket>` and `<area prefix>` (empty, or ending with `/`) are the configured location
  *     of the area;
  *   - `runs/<runId>/` scopes every object to the run that WROTE it (a `run-<uuid4>`), so objects
  *     of two runs never share a key and a rerun never overwrites an earlier run: a "version" of an
  *     artifact is its run. `run_id=<id>` is not used because `=` is outside the core `ObjectKey`
  *     grammar;
  *   - `<relative path>` is chosen by the writer and must follow the `ObjectKey` grammar.
  *
  * Objects are written create-only ([[RunArtifacts]]); the content hash travels with the object
  * (`x-amz-meta-sha256`) and, together with the SOURCE RUN reference, in the artifact registry.
  */
final class S3Layout private (locations: Map[S3Area, S3LocationConfig]):
  def location(area: S3Area): S3LocationConfig = locations(area)

  /** `<area prefix>runs/<runId>/`. */
  def runPrefix(area: S3Area, runId: RunId): String =
    s"${locations(area).prefix}${S3Layout.RunsSegment}/${runId.value}/"

  /** The key of `relative` under the run prefix of `area`. */
  def runKey(area: S3Area, runId: RunId, relative: String): Either[String, ObjectKey] =
    ObjectKey.of(locations(area).bucket, runPrefix(area, runId) + relative)

  /** The area and run of a key of this layout, None for any other key. */
  def ownerOf(key: ObjectKey): Option[(S3Area, RunId)] =
    S3Area.values.iterator
      .flatMap { area =>
        val loc = locations(area)
        val head = s"${loc.prefix}${S3Layout.RunsSegment}/"
        if key.bucket != loc.bucket || !key.key.startsWith(head) then None
        else RunId.parse(key.key.substring(head.length).takeWhile(_ != '/')).toOption.map(area -> _)
      }
      .nextOption()

object S3Layout:
  val RunsSegment = "runs"

  def of(layout: S3LayoutConfig): Either[String, S3Layout] =
    val locations = Map(
      S3Area.RAW -> layout.raw,
      S3Area.CURATED -> layout.curated,
      S3Area.GRAPH -> layout.graph,
      S3Area.SEMANTIC_CONTEXT -> layout.semanticContext,
      S3Area.REPORTS -> layout.reports,
      S3Area.LOGS -> layout.logs
    )
    val problems = S3Area.values.toVector.flatMap { area =>
      val loc = locations(area)
      val checked =
        ObjectKey.checkBucket(loc.bucket).flatMap(_ => ObjectKey.checkPrefix(loc.prefix))
      checked.left.toOption.map(e => s"storage.layout.$area: $e")
    }
    // two areas may share a bucket only under different, non-nested prefixes
    val overlaps =
      for
        a <- S3Area.values.toVector
        b <- S3Area.values.toVector
        if a.ordinal < b.ordinal && locations(a).bucket == locations(b).bucket
        if locations(a).prefix.startsWith(locations(b).prefix) ||
          locations(b).prefix.startsWith(locations(a).prefix)
      yield s"storage.layout: $a and $b overlap"
    if problems.nonEmpty || overlaps.nonEmpty then Left((problems ++ overlaps).mkString("; "))
    else Right(new S3Layout(locations))

  def fromConfig(storage: StorageConfig): Either[String, S3Layout] =
    storage.layout.toRight("scholarchain.storage.layout is not configured").flatMap(of)

/** One stored and registered run artifact. */
final case class StoredArtifact(
    record: ArtifactRecord,
    key: ObjectKey,
    objectOutcome: WriteOutcome,
    registryOutcome: WriteOutcome
)

/** Writes run-scoped artifacts: the object create-only under [[S3Layout.runKey]], then its
  * [[ArtifactRecord]] (location, SHA-256, size, schema version, kind and the SOURCE RUN it was
  * derived from) in the artifact registry. Both steps are idempotent, so the call may be repeated
  * after any failure; an object or record with DIFFERENT content under the same key is
  * `ConditionFailed` and nothing is overwritten.
  */
final class RunArtifacts(store: ObjectStore, registry: ArtifactRegistry, layout: S3Layout):
  def put(
      area: S3Area,
      runId: RunId,
      relative: String,
      bytes: Array[Byte],
      contentType: String,
      artifactSchemaVersion: String,
      kind: String,
      sourceRunId: Option[RunId]
  ): Either[PortError, StoredArtifact] =
    for
      key <- layout
        .runKey(area, runId, relative)
        .left
        .map(e => PortError.Rejected("INVALID_OBJECT_KEY", e))
      record = ArtifactRecord(
        runId,
        key.s3Uri,
        Hashing.sha256Hex(bytes),
        bytes.length.toLong,
        artifactSchemaVersion,
        sourceRunId,
        kind
      )
      // the record is checked BEFORE the object is written, so no unregistered object is left
      findings = ArtifactRecord.validate(record)
      _ <- Either.cond(findings.isEmpty, (), PortError.rejected(findings))
      objectOutcome <- store.put(key, bytes, contentType, PutMode.CreateOnly).flatMap(noConflict)
      registryOutcome <- registry.register(record).flatMap(noConflict)
    yield StoredArtifact(record, key, objectOutcome, registryOutcome)

  private def noConflict(o: WriteOutcome): Either[PortError, WriteOutcome] = o match
    case WriteOutcome.ConflictDifferentContent(_) =>
      Left(PortError.ConditionFailed("different content exists under the run-scoped key"))
    case other => Right(other)
