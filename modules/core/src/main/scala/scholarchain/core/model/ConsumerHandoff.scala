package scholarchain.core.model

import scholarchain.core.enums.{ConsumerFormatStatus, ConsumerTarget, ConsumerVerificationStatus}
import scholarchain.core.enums.{DataScope, DesignationBasis, EdgeDirection, ForeignKeyResolution}
import scholarchain.core.enums.{HandoffStatus, IdentityUniqueness, KeyRole, LoadStatus}
import scholarchain.core.enums.{NeptuneElement, OutputKind, RequirementAction, RequirementBasis}
import scholarchain.core.id.{FileSetSha256, Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.ValidationFinding

// Phase 6 repair-01, job 11: consumer-handoff-manifest-v1 (the course's job-11 "load manifest").
// One descriptor per consumer, derived from an ACTUAL export: it binds to the export-manifest-v2
// bytes (SHA-256), copies every member table's export facts verbatim (paths, format, partitions,
// file-set digests, row counts, logical digests, columns, key columns), classifies every foreign
// key, records consumer designations with their basis, and lists the explicit remaining
// conversion requirements. It is NOT a service load manifest (for example a Neptune bulk-load
// manifest is a Phase 7 artifact), it converts nothing, loads nothing and claims no load
// readiness: handoffStatus is always DESCRIBED and loadStatus always NOT_LOADED. Consumer
// memberships come from the export's intendedConsumers tags and may overlap (S3_ANALYTICS lists
// every table).

/** The export a handoff manifest describes, bound by bytes.
  *
  *   - `exportManifestPath`: path of the export-manifest JSON relative to the export output root
  *     (the directory that holds `runRoot`), [[FileSetSha256.pathError]] rules;
  *   - `exportManifestSha256`: 64 lowercase hex of exactly the manifest bytes READ BACK from
  *     storage;
  *   - `exportManifestSchemaVersion`: `export-manifest-v2` (the only version described);
  *   - `runRoot`: `run_id=<runId>/`; FileChecksum paths and every `tableRoot` are relative to it;
  *   - `checksumFiles`, `checksumEntryCount`, `windows`, `runId`, `scratchCandidate`, `dataScope`:
  *     verbatim from the export manifest.
  */
final case class HandoffSourceExport(
    runId: RunId,
    scratchCandidate: Boolean,
    dataScope: DataScope,
    exportManifestPath: String,
    exportManifestSha256: String,
    exportManifestSchemaVersion: String,
    runRoot: String,
    checksumFiles: Vector[ChecksumFileRef],
    checksumEntryCount: Long,
    windows: Vector[ExportWindow]
)

object HandoffSourceExport:
  given ScholarJson.ReadWriter[HandoffSourceExport] = ScholarJson.macroRW

/** A reference to one export convention: its index in the export manifest's `conventions` and
  * `Hashing.textHash` of its exact text.
  */
final case class HandoffConventionRef(index: Int, textHash: String)

object HandoffConventionRef:
  given ScholarJson.ReadWriter[HandoffConventionRef] = ScholarJson.macroRW

/** The status block. In consumer-handoff-manifest-v1 exactly one combination is allowed:
  * handoffStatus DESCRIBED, loadStatus NOT_LOADED, consumerFormatStatus NOT_CONVERTED,
  * verificationStatus UNVERIFIED and no `verificationRef`. A v1 descriptor describes an
  * unconverted, unverified export: CONVERTED and VERIFIED are refused outright (also on every
  * member's `intendedConsumer`), whatever the output kinds, scratch flag or references. A later
  * manifest version (Phase 7) would be needed to describe converted or verified data.
  */
final case class HandoffStatusBlock(
    handoffStatus: HandoffStatus,
    loadStatus: LoadStatus,
    consumerFormatStatus: ConsumerFormatStatus,
    verificationStatus: ConsumerVerificationStatus,
    verificationRef: Option[String] = None
)

object HandoffStatusBlock:
  given ScholarJson.ReadWriter[HandoffStatusBlock] = ScholarJson.macroRW

/** A path-only partition column (its value lives only in the directory path, never inside the
  * files) and the in-file column it duplicates, when there is one (declared by the table spec; for
  * example windowPartition duplicates windowKey). Consumers use the in-file column.
  */
final case class PathOnlyColumn(column: String, inFileColumn: Option[String] = None)

object PathOnlyColumn:
  given ScholarJson.ReadWriter[PathOnlyColumn] = ScholarJson.macroRW

/** Partition layout of one table: the export's `partitionKeys`, its path-only columns (all
  * partition keys when `partitionKeysPathOnly`, else none) and `pathValueEncoding`, present iff
  * there are partition keys: [[HandoffPartitionLayout.SparkPathEscaped]] means directory names
  * carry the Spark/Hive path-escaped value (for example ':' as %3A) while the partition values in
  * this manifest are unescaped.
  */
final case class HandoffPartitionLayout(
    partitionKeys: Vector[String],
    pathOnlyColumns: Vector[PathOnlyColumn],
    pathValueEncoding: Option[String] = None
)

object HandoffPartitionLayout:
  given ScholarJson.ReadWriter[HandoffPartitionLayout] = ScholarJson.macroRW
  val SparkPathEscaped = "spark-path-escaped-v1"

/** One case of a polymorphic foreign key: rows whose discriminator equals `discriminatorValue`
  * reference `targetTable`.
  */
final case class PolymorphicCase(discriminatorValue: String, targetTable: String)

object PolymorphicCase:
  given ScholarJson.ReadWriter[PolymorphicCase] = ScholarJson.macroRW

/** Resolution of one FOREIGN_KEY key column (`column` and `rawTargetLabel` verbatim from the export
  * key column), see [[ForeignKeyResolution]]:
  *
  *   - TABLE: `targetTable` present; basis DERIVED_FROM_KEY_COLUMNS;
  *   - AMBIGUOUS: `candidateTables` (>= 2, sorted) are the tables declaring the label as their
  *     PRIMARY_ID label; basis DERIVED_FROM_KEY_COLUMNS;
  *   - EXTERNAL: basis DECLARED_BY_TABLE_SPEC;
  *   - POLYMORPHIC: basis DECLARED_BY_TABLE_SPEC; `discriminatorColumn` optional; `cases` non-empty
  *     iff a discriminator is declared.
  *
  * The derivable classes are exactly what [[ConsumerHandoffManifest.deriveTarget]] computes; a
  * declared class is allowed only where nothing can be derived.
  */
final case class HandoffForeignKey(
    column: String,
    rawTargetLabel: String,
    resolution: ForeignKeyResolution,
    targetTable: Option[String] = None,
    discriminatorColumn: Option[String] = None,
    cases: Vector[PolymorphicCase],
    candidateTables: Vector[String],
    basis: DesignationBasis
)

object HandoffForeignKey:
  given ScholarJson.ReadWriter[HandoffForeignKey] = ScholarJson.macroRW

/** NEPTUNE designation of one member table. `idColumn` is the table's sole PRIMARY_ID (basis
  * DERIVED_FROM_KEY_COLUMNS) and `sourceLabel` its raw export target label, verbatim; the element
  * kind, the endpoints and the direction are declared by the table spec (DECLARED_BY_TABLE_SPEC).
  * An EDGE has `fromColumn`, `toColumn` and `direction`; a VERTEX has none. The service label and
  * property mapping is deliberately open (`labelAndPropertyMapping` = OPEN_PHASE7).
  */
final case class NeptuneDesignation(
    element: NeptuneElement,
    idColumn: String,
    sourceLabel: String,
    fromColumn: Option[String] = None,
    toColumn: Option[String] = None,
    direction: Option[EdgeDirection] = None,
    idBasis: DesignationBasis,
    elementBasis: DesignationBasis,
    labelAndPropertyMapping: DesignationBasis
)

object NeptuneDesignation:
  given ScholarJson.ReadWriter[NeptuneDesignation] = ScholarJson.macroRW

/** DYNAMODB designation of one member table: candidate identity columns only (key columns of the
  * export, DERIVED_FROM_KEY_COLUMNS) with their uniqueness status. There is deliberately NO
  * partition key, sort key or table name: the key schema is OPEN_PHASE7.
  */
final case class DynamoDbDesignation(
    candidateIdentityColumns: Vector[String],
    uniqueness: IdentityUniqueness,
    uniquenessCheckRef: Option[String] = None,
    identityBasis: DesignationBasis,
    keySchema: DesignationBasis
)

object DynamoDbDesignation:
  given ScholarJson.ReadWriter[DynamoDbDesignation] = ScholarJson.macroRW

/** S3_VECTORS designation of one member table: the vector key is the sole PRIMARY_ID
  * (DERIVED_FROM_KEY_COLUMNS); text, text hash and subject columns are declared by the table spec;
  * `candidateMetadataColumns` are columns or dotted STRUCT paths (for example `provenance.runId`)
  * that MAY become vector metadata. No embedding exists: `embedding` = OPEN_PHASE8.
  */
final case class S3VectorsDesignation(
    vectorKeyColumn: String,
    textColumn: String,
    textHashColumn: String,
    subjectColumn: String,
    candidateMetadataColumns: Vector[String],
    vectorKeyBasis: DesignationBasis,
    contentBasis: DesignationBasis,
    embedding: DesignationBasis
)

object S3VectorsDesignation:
  given ScholarJson.ReadWriter[S3VectorsDesignation] = ScholarJson.macroRW

/** One explicit remaining requirement before a consumer can use the data. `phase` is 7 or 8;
  * `columns` is non-empty iff the action is FLATTEN_OR_DROP_COLUMNS or DROP_PATH_ONLY_COLUMNS
  * (table level only). A SERVICE_FORMAT_UNVERIFIED requirement states an UNVERIFIED service fact.
  */
final case class HandoffRequirement(
    id: String,
    text: String,
    phase: Int,
    basis: RequirementBasis,
    action: RequirementAction,
    columns: Vector[String]
)

object HandoffRequirement:
  given ScholarJson.ReadWriter[HandoffRequirement] = ScholarJson.macroRW

/** One member table. Every field from `schemaVersion` to `keyColumns` except `compression`,
  * `tableRoot` and the path-only `inFileColumn`s equals the export manifest's table (file binding
  * by reference: the table's files are exactly the checksum side-file rows with this `tableName`,
  * committed to by `fileSetDigest`; zero-file empty tables are allowed). `tableRoot` =
  * `<tableName>/` under the run root. `compression` is the codec named in the export layout.
  * `intendedConsumer` is the export's entry for this manifest's consumer, verbatim.
  * `referencedTables`: exported tables this table's foreign keys reference (TABLE targets and
  * polymorphic case targets); `referencedByTables`: exported tables with a foreign key DERIVED to
  * reference this table. Both sorted, self excluded.
  */
final case class HandoffTable(
    tableName: String,
    schemaVersion: String,
    outputKind: OutputKind,
    format: String,
    compression: String,
    tableRoot: String,
    partitionLayout: HandoffPartitionLayout,
    partitions: Vector[ExportPartitionV2],
    fileCount: Long,
    fileSetDigest: String,
    rowCount: Long,
    logicalContentDigestVersion: String,
    logicalContentDigest: String,
    emptyReason: Option[String] = None,
    columns: Vector[ExportColumn],
    keyColumns: Vector[ExportKeyColumn],
    foreignKeys: Vector[HandoffForeignKey],
    intendedConsumer: IntendedConsumer,
    neptune: Option[NeptuneDesignation] = None,
    dynamoDb: Option[DynamoDbDesignation] = None,
    s3Vectors: Option[S3VectorsDesignation] = None,
    referencedTables: Vector[String],
    referencedByTables: Vector[String],
    remainingRequirements: Vector[HandoffRequirement]
)

object HandoffTable:
  given ScholarJson.ReadWriter[HandoffTable] = ScholarJson.macroRW

/** consumer-handoff-manifest-v1: the job-11 handoff descriptor of ONE consumer over ONE export.
  *
  *   - `tables`: exactly the export tables whose intendedConsumers contain `consumer`, in export
  *     order (memberships of different consumers overlap);
  *   - `referencedTables`: exported tables that members reference or are referenced by but that are
  *     not members (sorted);
  *   - `remainingRequirements`: consumer-wide requirements (no columns); table requirements live on
  *     the tables;
  *   - `provenance`: the describing step's own run (never a second run ID inside the export run);
  *     `inputRunIds` contains the export run ID.
  *
  * [[validate]] checks everything that holds without the export (the codec runs it); [[crossCheck]]
  * checks the binding to an export manifest and its read-back SHA-256. A producer writes a
  * descriptor only when both are clean, and reads it back.
  */
final case class ConsumerHandoffManifest(
    consumer: ConsumerTarget,
    sourceExport: HandoffSourceExport,
    conventionsRef: Vector[HandoffConventionRef],
    status: HandoffStatusBlock,
    tables: Vector[HandoffTable],
    referencedTables: Vector[String],
    remainingRequirements: Vector[HandoffRequirement],
    provenance: Provenance
)

object ConsumerHandoffManifest:
  given rw: ScholarJson.ReadWriter[ConsumerHandoffManifest] = ScholarJson.macroRW

  /** The only export-manifest version a handoff manifest describes. */
  val ExportManifestVersion: String = SchemaVersion.ExportManifestV2.value

  /** Columns the export conventions declare as deviations from consumer guidance (bounded arrays
    * and the fixed-key properties map) that Phase 7 MUST flatten or drop for NEPTUNE and DYNAMODB.
    */
  val DeclaredDeviationColumns: Vector[String] =
    Vector("representativeWorkIds", "representativeEvidenceIds", "properties")

  /** Status words a handoff manifest never uses in any free-text field, case-insensitive: `ready`
    * as a word in any spelling or compound (`Ready`, `LOAD-READY`, `load_ready`, `loadready`,
    * `ready-to-load`, `READY_FOR_NEPTUNE`), `loadable`, `importable` and `validated-for*` /
    * `validated_for*` / `validated for*`. Letters and digits are word characters; `-`, `_`, spaces
    * and punctuation are boundaries, so words that merely contain the letters (`already`,
    * `readiness`, `downloadable`) are not matched.
    */
  private val ForbiddenStatusWords =
    ("(?i)(?<![a-z0-9])(?:(?:load[-_ ]?)?(?:ready|loadable|importable)(?![a-z0-9])" +
      "|validated[-_ ]?for)").r

  /** The first forbidden status word in `s`, if any (see [[ForbiddenStatusWords]]). */
  def forbiddenStatusWord(s: String): Option[String] = ForbiddenStatusWords.findFirstIn(s)
  private val RequirementId = "[A-Z][A-Z0-9]{0,15}(-[A-Z0-9]{1,16}){0,4}".r
  private val TableName = "[a-z][a-z0-9_]{0,63}".r
  private val Compression = "[a-z][a-z0-9]{0,31}".r
  private val TextHash = "sha256:[0-9a-f]{64}".r
  private val MaxText = 2000

  def runRootOf(runId: RunId): String = s"run_id=${runId.value}/"
  def tableRootOf(tableName: String): String = s"$tableName/"

  // ---------------------------------------------------------------- column type helpers

  /** Whether a rendered logical type is scalar (not ARRAY, MAP or STRUCT). */
  def isScalar(logicalType: String): Boolean =
    !logicalType.startsWith("ARRAY<") && !logicalType.startsWith("MAP<") &&
      !logicalType.startsWith("STRUCT<")

  /** Fields (name, nullable, rendered type) of a rendered `STRUCT<...>` type, or None. */
  def structFields(logicalType: String): Option[Vector[(String, Boolean, String)]] =
    if !logicalType.startsWith("STRUCT<") || !logicalType.endsWith(">") then None
    else
      val body = logicalType.substring(7, logicalType.length - 1)
      val parts = Vector.newBuilder[String]
      var depth = 0
      var start = 0
      body.indices.foreach { i =>
        body(i) match
          case '<'               => depth += 1
          case '>'               => depth -= 1
          case ',' if depth == 0 =>
            parts += body.substring(start, i)
            start = i + 1
          case _ => ()
      }
      parts += body.substring(start)
      val fields = parts.result().map { p =>
        val colon = p.indexOf(':')
        if colon <= 0 then None
        else
          val rawName = p.substring(0, colon)
          val nullable = rawName.endsWith("?")
          Some((rawName.stripSuffix("?"), nullable, p.substring(colon + 1)))
      }
      Option.when(depth == 0 && fields.forall(_.nonEmpty))(fields.flatten)

  /** Resolves a column name or a dotted STRUCT path to (nullable, rendered type); a path is
    * nullable when any step is.
    */
  def resolveColumnPath(
      columns: Vector[ExportColumn],
      path: String
  ): Option[(Boolean, String)] =
    val steps = path.split('.').toVector
    columns.find(_.name == steps.head).flatMap { c =>
      steps.tail.foldLeft(Option((c.nullable, c.logicalType))) { (acc, step) =>
        acc.flatMap { (nullable, t) =>
          structFields(t).flatMap(_.find(_._1 == step)).map((_, n, ft) => (nullable || n, ft))
        }
      }
    }

  // ---------------------------------------------------------------- derivation (builders)

  /** What the key metadata alone says about a raw target label within an export. */
  enum DerivedTarget:
    case Table(name: String)
    case Ambiguous(candidates: Vector[String])
    case Undetermined

  /** Derivation rule: a label that names an exported table resolves to it; otherwise a label that
    * exactly one exported table declares as its PRIMARY_ID label resolves to that table; two or
    * more such tables make it AMBIGUOUS; anything else (graph unions, `any`, free text, records
    * outside the export) is Undetermined and must be DECLARED (EXTERNAL or POLYMORPHIC).
    */
  def deriveTarget(source: ExportManifestV2, label: String): DerivedTarget =
    if source.tables.exists(_.tableName == label) then DerivedTarget.Table(label)
    else
      val owners = source.tables
        .filter(_.keyColumns.exists(k => k.role == KeyRole.PRIMARY_ID && k.targetLabel == label))
        .map(_.tableName)
        .sorted
      if owners.size == 1 then DerivedTarget.Table(owners.head)
      else if owners.size >= 2 then DerivedTarget.Ambiguous(owners)
      else DerivedTarget.Undetermined

  /** The derived resolution of one foreign key, or None when it must be declared. */
  def derivedForeignKey(source: ExportManifestV2, key: ExportKeyColumn): Option[HandoffForeignKey] =
    deriveTarget(source, key.targetLabel) match
      case DerivedTarget.Table(t) =>
        Some(
          HandoffForeignKey(
            key.column,
            key.targetLabel,
            ForeignKeyResolution.TABLE,
            targetTable = Some(t),
            cases = Vector.empty,
            candidateTables = Vector.empty,
            basis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS
          )
        )
      case DerivedTarget.Ambiguous(cs) =>
        Some(
          HandoffForeignKey(
            key.column,
            key.targetLabel,
            ForeignKeyResolution.AMBIGUOUS,
            cases = Vector.empty,
            candidateTables = cs,
            basis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS
          )
        )
      case DerivedTarget.Undetermined => None

  /** Exported tables referenced by these foreign keys (TABLE targets and case targets), sorted,
    * without `self`.
    */
  def referencedBy(self: String, foreignKeys: Vector[HandoffForeignKey]): Vector[String] =
    val caseTargets = foreignKeys.flatMap(_.cases.map(_.targetTable))
    (foreignKeys.flatMap(_.targetTable) ++ caseTargets).filter(_ != self).distinct.sorted

  /** Exported tables (other than `tableName`) with a foreign key DERIVED to reference it, sorted.
    */
  def referencingTables(source: ExportManifestV2, tableName: String): Vector[String] =
    val target = DerivedTarget.Table(tableName)
    def derivesHere(k: ExportKeyColumn): Boolean =
      k.role == KeyRole.FOREIGN_KEY && deriveTarget(source, k.targetLabel) == target
    val referencing = source.tables.filter(_.keyColumns.exists(derivesHere))
    referencing.map(_.tableName).filter(_ != tableName).sorted

  /** Tables of the export tagged with `consumer`, in export order. */
  def memberTables(source: ExportManifestV2, consumer: ConsumerTarget): Vector[ExportTableV2] =
    source.tables.filter(_.intendedConsumers.exists(_.consumer == consumer))

  /** The table-spec declarations a producer supplies for one member table; everything else is
    * copied or derived from the export.
    *
    *   - `foreignKeys`: resolutions of the foreign keys that cannot be derived (EXTERNAL or
    *     POLYMORPHIC), by column; a declaration for a derivable key is a failure;
    *   - `inFileColumns`: path-only column -> the in-file column it duplicates;
    *   - the designation of this manifest's consumer (the others must be None);
    *   - `remainingRequirements` of the table.
    */
  final case class TableDeclaration(
      foreignKeys: Map[String, HandoffForeignKey] = Map.empty,
      inFileColumns: Map[String, String] = Map.empty,
      neptune: Option[NeptuneDesignation] = None,
      dynamoDb: Option[DynamoDbDesignation] = None,
      s3Vectors: Option[S3VectorsDesignation] = None,
      remainingRequirements: Vector[HandoffRequirement] = Vector.empty
  )

  /** Pure builder: copies the member tables of `consumer` from the export, derives key resolutions
    * and references, applies the declarations, then runs [[validate]] and [[crossCheck]]. Fails
    * closed (Left) on any finding, on a missing declaration for an undetermined foreign key, or on
    * a declaration for an unknown table.
    */
  def assemble(
      source: ExportManifestV2,
      exportManifestSha256: String,
      exportManifestPath: String,
      consumer: ConsumerTarget,
      compression: String,
      conventionIndices: Vector[Int],
      declarations: Map[String, TableDeclaration],
      remainingRequirements: Vector[HandoffRequirement],
      provenance: Provenance
  ): Either[Vector[ValidationFinding], ConsumerHandoffManifest] =
    val members = memberTables(source, consumer)
    val errors = Vector.newBuilder[ValidationFinding]
    declarations.keySet.diff(members.map(_.tableName).toSet).toVector.sorted.foreach { t =>
      errors += Checks.invariant("declarations", s"'$t' is not a $consumer member")
    }
    val tables = members.map { t =>
      val d = declarations.getOrElse(t.tableName, TableDeclaration())
      val fks = t.keyColumns.filter(_.role == KeyRole.FOREIGN_KEY).flatMap { k =>
        (derivedForeignKey(source, k), d.foreignKeys.get(k.column)) match
          case (Some(derived), None)    => Some(derived)
          case (Some(derived), Some(_)) =>
            errors += Checks.invariant(
              s"declarations.${t.tableName}.${k.column}",
              "a derivable foreign key cannot be declared"
            )
            Some(derived)
          case (None, Some(declared)) => Some(declared)
          case (None, None)           =>
            errors += Checks.invariant(
              s"declarations.${t.tableName}.${k.column}",
              s"label '${k.targetLabel}' cannot be derived; declare EXTERNAL or POLYMORPHIC"
            )
            None
      }
      val pathOnly =
        if t.partitionKeysPathOnly then
          t.partitionKeys.map(c => PathOnlyColumn(c, d.inFileColumns.get(c)))
        else Vector.empty
      HandoffTable(
        tableName = t.tableName,
        schemaVersion = t.schemaVersion,
        outputKind = t.outputKind,
        format = t.format,
        compression = compression,
        tableRoot = tableRootOf(t.tableName),
        partitionLayout = HandoffPartitionLayout(
          t.partitionKeys,
          pathOnly,
          Option.when(t.partitionKeys.nonEmpty)(HandoffPartitionLayout.SparkPathEscaped)
        ),
        partitions = t.partitions,
        fileCount = t.fileCount,
        fileSetDigest = t.fileSetDigest,
        rowCount = t.rowCount,
        logicalContentDigestVersion = t.logicalContentDigestVersion,
        logicalContentDigest = t.logicalContentDigest,
        emptyReason = t.emptyReason,
        columns = t.columns,
        keyColumns = t.keyColumns,
        foreignKeys = fks,
        intendedConsumer = t.intendedConsumers.find(_.consumer == consumer).get,
        neptune = d.neptune,
        dynamoDb = d.dynamoDb,
        s3Vectors = d.s3Vectors,
        referencedTables = referencedBy(t.tableName, fks),
        referencedByTables = referencingTables(source, t.tableName),
        remainingRequirements = d.remainingRequirements
      )
    }
    val memberNames = tables.map(_.tableName).toSet
    val outside = tables
      .flatMap(t => t.referencedTables ++ t.referencedByTables)
      .filterNot(memberNames)
      .distinct
      .sorted
    val conventions = conventionIndices.map { i =>
      HandoffConventionRef(i, source.conventions.lift(i).map(Hashing.textHash).getOrElse(""))
    }
    val m = ConsumerHandoffManifest(
      consumer = consumer,
      sourceExport = HandoffSourceExport(
        source.runId,
        source.scratchCandidate,
        source.dataScope,
        exportManifestPath,
        exportManifestSha256,
        ExportManifestVersion,
        runRootOf(source.runId),
        source.checksumFiles,
        source.checksumEntryCount,
        source.windows
      ),
      conventionsRef = conventions,
      status = HandoffStatusBlock(
        HandoffStatus.DESCRIBED,
        LoadStatus.NOT_LOADED,
        ConsumerFormatStatus.NOT_CONVERTED,
        ConsumerVerificationStatus.UNVERIFIED
      ),
      tables = tables,
      referencedTables = outside,
      remainingRequirements = remainingRequirements,
      provenance = provenance
    )
    val found = errors.result() ++ validate(m) ++ crossCheck(m, source, exportManifestSha256)
    if found.nonEmpty then Left(found) else Right(m)

  // ---------------------------------------------------------------- standalone validation

  /** The forbidden-status-word check applied to every free-text field of a descriptor. */
  private def statusWordErrors(field: String, s: String): Vector[ValidationFinding] =
    forbiddenStatusWord(s).toVector.map { w =>
      Checks.invariant(
        field,
        s"must not use a load-readiness word ('$w'; READY/LOADABLE/IMPORTABLE/VALIDATED-FOR)"
      )
    }

  private def textErrors(field: String, s: String): Vector[ValidationFinding] =
    if s.isBlank || s.length > MaxText || s.exists(_.isControl) then
      Vector(Checks.invariant(field, s"must be 1..$MaxText printable characters"))
    else statusWordErrors(field, s)

  private def requirementErrors(
      r: HandoffRequirement,
      field: String,
      tableLevel: Boolean
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if !RequirementId.matches(r.id) then b += Checks.invariant(s"$field.id", s"'${r.id}' malformed")
    b ++= textErrors(s"$field.text", r.text)
    if r.phase != 7 && r.phase != 8 then b += Checks.invariant(s"$field.phase", "must be 7 or 8")
    val columnAction = r.action == RequirementAction.FLATTEN_OR_DROP_COLUMNS ||
      r.action == RequirementAction.DROP_PATH_ONLY_COLUMNS
    if columnAction && !tableLevel then
      b += Checks.invariant(s"$field.action", "column actions are table requirements")
    if columnAction != r.columns.nonEmpty then
      b += Checks.invariant(s"$field.columns", "non-empty iff a column action")
    if r.columns.distinct.size != r.columns.size then
      b += Checks.invariant(s"$field.columns", "duplicate column")
    b.result()

  private def stringColumn(
      t: HandoffTable,
      column: String,
      field: String,
      nonNullable: Boolean
  ): Vector[ValidationFinding] =
    t.columns.find(_.name == column) match
      case None    => Vector(Checks.invariant(field, s"unknown column '$column'"))
      case Some(c) =>
        Vector(
          Option.when(c.logicalType != "STRING")(
            Checks.invariant(field, s"'$column' must be STRING")
          ),
          Option.when(nonNullable && c.nullable)(
            Checks.invariant(field, s"'$column' must be non-nullable")
          )
        ).flatten

  private def solePrimaryId(t: HandoffTable): Option[ExportKeyColumn] =
    t.keyColumns.filter(_.role == KeyRole.PRIMARY_ID) match
      case Vector(one) => Some(one)
      case _           => None

  private def foreignKeyErrors(
      t: HandoffTable,
      fk: HandoffForeignKey,
      field: String
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(f: String, d: String) = b += Checks.invariant(s"$field.$f", d)
    val derived = DesignationBasis.DERIVED_FROM_KEY_COLUMNS
    val declared = DesignationBasis.DECLARED_BY_TABLE_SPEC
    fk.resolution match
      case ForeignKeyResolution.TABLE =>
        if !fk.targetTable.exists(TableName.matches) then bad("targetTable", "required")
        if fk.basis != derived then bad("basis", "a TABLE resolution is derived")
      case ForeignKeyResolution.AMBIGUOUS =>
        if fk.candidateTables.size < 2 || fk.candidateTables != fk.candidateTables.distinct.sorted
        then bad("candidateTables", "at least two, sorted and distinct")
        if fk.basis != derived then bad("basis", "an AMBIGUOUS resolution is derived")
      case ForeignKeyResolution.EXTERNAL =>
        if fk.basis != declared then bad("basis", "an EXTERNAL resolution is declared")
      case ForeignKeyResolution.POLYMORPHIC =>
        if fk.basis != declared then bad("basis", "a POLYMORPHIC resolution is declared")
        if fk.discriminatorColumn.nonEmpty != fk.cases.nonEmpty then
          bad("cases", "non-empty iff a discriminator column is declared")
    if fk.resolution != ForeignKeyResolution.TABLE && fk.targetTable.nonEmpty then
      bad("targetTable", "only for TABLE")
    if fk.resolution != ForeignKeyResolution.AMBIGUOUS && fk.candidateTables.nonEmpty then
      bad("candidateTables", "only for AMBIGUOUS")
    if fk.resolution != ForeignKeyResolution.POLYMORPHIC &&
      (fk.discriminatorColumn.nonEmpty || fk.cases.nonEmpty)
    then bad("discriminatorColumn", "only for POLYMORPHIC")
    fk.discriminatorColumn.foreach { d =>
      if d == fk.column then bad("discriminatorColumn", "must differ from the key column")
      b ++= stringColumn(t, d, s"$field.discriminatorColumn", nonNullable = true)
    }
    val values = fk.cases.map(_.discriminatorValue)
    if values.distinct.size != values.size then bad("cases", "duplicate discriminator value")
    fk.cases.foreach { c =>
      if c.discriminatorValue.isBlank then bad("cases", "blank discriminator value")
      if !TableName.matches(c.targetTable) then bad("cases", s"'${c.targetTable}' not a table")
    }
    b.result()

  private def tableErrors(
      m: ConsumerHandoffManifest,
      t: HandoffTable,
      field: String
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(f: String, d: String) = b += Checks.invariant(s"$field.$f", d)
    val names = t.columns.map(_.name)
    if !TableName.matches(t.tableName) then bad("tableName", "not a lowercase table name")
    if SchemaVersion.parse(t.schemaVersion).isLeft then bad("schemaVersion", "malformed")
    if t.format.isBlank then bad("format", "blank")
    if !Compression.matches(t.compression) then bad("compression", "not a codec token")
    if t.tableRoot != tableRootOf(t.tableName) then bad("tableRoot", "must be <tableName>/")
    if names.isEmpty || names.distinct.size != names.size then
      bad("columns", "non-empty and distinct")
    // partition layout
    val layout = t.partitionLayout
    if !layout.partitionKeys.forall(names.contains) then
      bad("partitionLayout.partitionKeys", "unknown column")
    val pathOnly = layout.pathOnlyColumns.map(_.column)
    if pathOnly.distinct.size != pathOnly.size || !pathOnly.forall(layout.partitionKeys.contains)
    then bad("partitionLayout.pathOnlyColumns", "distinct partition keys")
    layout.pathOnlyColumns.foreach { p =>
      p.inFileColumn.foreach { c =>
        val source = t.columns.find(_.name == p.column)
        t.columns.find(_.name == c) match
          case None      => bad("partitionLayout.pathOnlyColumns", s"unknown column '$c'")
          case Some(col) =>
            if pathOnly.contains(c) then
              bad("partitionLayout.pathOnlyColumns", s"'$c' is itself path-only")
            if !source.forall(_.logicalType == col.logicalType) then
              bad("partitionLayout.pathOnlyColumns", s"'$c' has another type")
      }
    }
    val encodingOk = layout.pathValueEncoding match
      case None    => layout.partitionKeys.isEmpty
      case Some(e) => layout.partitionKeys.nonEmpty && e == HandoffPartitionLayout.SparkPathEscaped
    if !encodingOk then bad("partitionLayout.pathValueEncoding", "present iff partition keys")
    // partitions, counts and digests
    t.partitions.zipWithIndex.foreach { (p, i) =>
      if p.values.map(_.key) != layout.partitionKeys then
        bad(s"partitions[$i].values", "must follow partitionKeys")
      if p.rowCount < 0 || p.fileCount < 0 then bad(s"partitions[$i]", "negative count")
      if !FileSetSha256.isValue(p.fileSetDigest) then bad(s"partitions[$i].fileSetDigest", "bad")
    }
    if t.partitions.map(p => BigInt(p.rowCount)).sum != BigInt(t.rowCount) then
      bad("rowCount", "must equal the sum of its partitions")
    if t.partitions.map(p => BigInt(p.fileCount)).sum != BigInt(t.fileCount) then
      bad("fileCount", "must equal the sum of its partitions")
    if !FileSetSha256.isValue(t.fileSetDigest) then bad("fileSetDigest", "malformed")
    if !TextHash.matches(t.logicalContentDigest) then bad("logicalContentDigest", "malformed")
    if (t.rowCount == 0) != t.emptyReason.nonEmpty then
      bad("emptyReason", "present iff the table is empty")
    // free text copied from the export carries no load-readiness wording either
    t.emptyReason.foreach(r => b ++= statusWordErrors(s"$field.emptyReason", r))
    t.columns.foreach { c =>
      c.typeHint.foreach(h => b ++= statusWordErrors(s"$field.columns.${c.name}.typeHint", h))
    }
    // keys
    t.keyColumns.foreach { k =>
      t.columns.find(_.name == k.column) match
        case None    => bad("keyColumns", s"unknown column '${k.column}'")
        case Some(c) =>
          if c.logicalType != "STRING" then bad("keyColumns", s"'${k.column}' must be STRING")
          if k.role == KeyRole.PRIMARY_ID && c.nullable then
            bad("keyColumns", s"PRIMARY_ID '${k.column}' must be non-nullable")
    }
    val fkKeys = t.keyColumns.filter(_.role == KeyRole.FOREIGN_KEY)
    if t.foreignKeys.map(f => (f.column, f.rawTargetLabel)) !=
        fkKeys.map(k => (k.column, k.targetLabel))
    then bad("foreignKeys", "exactly one resolution per FOREIGN_KEY key column, in order")
    t.foreignKeys.zipWithIndex.foreach((fk, i) =>
      b ++= foreignKeyErrors(t, fk, s"$field.foreignKeys[$i]")
    )
    // consumer entry
    val ic = t.intendedConsumer
    if ic.consumer != m.consumer then bad("intendedConsumer", "must be this manifest's consumer")
    // v1 describes unconverted, unverified members only (no exception for native or non-scratch)
    if ic.consumerFormatStatus != ConsumerFormatStatus.NOT_CONVERTED then
      bad("intendedConsumer", "consumer-handoff-manifest-v1 members are NOT_CONVERTED")
    if ic.verificationStatus != ConsumerVerificationStatus.UNVERIFIED then
      bad("intendedConsumer", "consumer-handoff-manifest-v1 members are UNVERIFIED")
    if ic.verificationRef.nonEmpty then
      bad("intendedConsumer", "consumer-handoff-manifest-v1 members carry no verificationRef")
    // references
    if t.referencedTables != referencedBy(t.tableName, t.foreignKeys) then
      bad("referencedTables", "must be the sorted TABLE and case targets of its foreign keys")
    val referencing = t.referencedByTables
    if referencing != referencing.distinct.sorted || referencing.contains(t.tableName) then
      bad("referencedByTables", "sorted and distinct, without the table itself")
    if !referencing.forall(TableName.matches) then bad("referencedByTables", "not table names")
    // requirements
    val ids = t.remainingRequirements.map(_.id)
    if ids.distinct.size != ids.size then bad("remainingRequirements", "duplicate id")
    t.remainingRequirements.zipWithIndex.foreach { (r, i) =>
      val f = s"$field.remainingRequirements[$i]"
      b ++= requirementErrors(r, f, tableLevel = true)
      r.columns.filterNot(names.contains).foreach(c => b += Checks.invariant(f, s"unknown '$c'"))
      if r.action == RequirementAction.DROP_PATH_ONLY_COLUMNS then
        r.columns.filterNot(pathOnly.contains).foreach { c =>
          b += Checks.invariant(f, s"'$c' is not a path-only column")
        }
    }
    b ++= consumerTableRules(m, t, field)
    b.result()

  private def covered(t: HandoffTable, action: RequirementAction, column: String): Boolean =
    t.remainingRequirements.exists(r => r.action == action && r.columns.contains(column))

  /** Designation and requirement rules that depend on the consumer. */
  private def consumerTableRules(
      m: ConsumerHandoffManifest,
      t: HandoffTable,
      field: String
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(f: String, d: String) = b += Checks.invariant(s"$field.$f", d)
    val c = m.consumer
    if t.neptune.nonEmpty != (c == ConsumerTarget.NEPTUNE) then
      bad("neptune", "present iff the consumer is NEPTUNE")
    if t.dynamoDb.nonEmpty != (c == ConsumerTarget.DYNAMODB) then
      bad("dynamoDb", "present iff the consumer is DYNAMODB")
    if t.s3Vectors.nonEmpty != (c == ConsumerTarget.S3_VECTORS) then
      bad("s3Vectors", "present iff the consumer is S3_VECTORS")
    val primary = solePrimaryId(t)
    val fks = t.foreignKeys.map(f => f.column -> f).toMap
    t.neptune.foreach { n =>
      val f = s"$field.neptune"
      if !primary.exists(_.column == n.idColumn) then
        b += Checks.invariant(s"$f.idColumn", "must be the table's sole PRIMARY_ID")
      if !primary.exists(_.targetLabel == n.sourceLabel) then
        b += Checks.invariant(s"$f.sourceLabel", "must be the PRIMARY_ID's raw target label")
      b ++= stringColumn(t, n.idColumn, s"$f.idColumn", nonNullable = true)
      if n.idBasis != DesignationBasis.DERIVED_FROM_KEY_COLUMNS then
        b += Checks.invariant(s"$f.idBasis", "the id column is derived from the key columns")
      if n.elementBasis != DesignationBasis.DECLARED_BY_TABLE_SPEC then
        b += Checks.invariant(s"$f.elementBasis", "element and endpoints are declared")
      if n.labelAndPropertyMapping != DesignationBasis.OPEN_PHASE7 then
        b += Checks.invariant(s"$f.labelAndPropertyMapping", "open until Phase 7")
      n.element match
        case NeptuneElement.VERTEX =>
          if n.fromColumn.nonEmpty || n.toColumn.nonEmpty || n.direction.nonEmpty then
            b += Checks.invariant(f, "a VERTEX has no endpoints or direction")
        case NeptuneElement.EDGE =>
          (n.fromColumn, n.toColumn, n.direction) match
            case (Some(from), Some(to), Some(_)) =>
              if from == to then b += Checks.invariant(f, "from and to must differ")
              Vector("fromColumn" -> from, "toColumn" -> to).foreach { (ef, col) =>
                b ++= stringColumn(t, col, s"$f.$ef", nonNullable = true)
                if !fks.contains(col) then
                  b += Checks.invariant(s"$f.$ef", s"'$col' must be a FOREIGN_KEY column")
              }
            case _ => b += Checks.invariant(f, "an EDGE has fromColumn, toColumn and direction")
      // N4/N5: every non-scalar column must be flattened or dropped for NEPTUNE
      t.columns.filterNot(col => isScalar(col.logicalType)).foreach { col =>
        if !covered(t, RequirementAction.FLATTEN_OR_DROP_COLUMNS, col.name) then
          bad("remainingRequirements", s"no FLATTEN_OR_DROP_COLUMNS for '${col.name}'")
      }
    }
    t.dynamoDb.foreach { d =>
      val f = s"$field.dynamoDb"
      val cols = d.candidateIdentityColumns
      if cols.isEmpty || cols.distinct.size != cols.size then
        b += Checks.invariant(s"$f.candidateIdentityColumns", "non-empty and distinct")
      cols.foreach { col =>
        b ++= stringColumn(t, col, s"$f.candidateIdentityColumns", nonNullable = true)
        if !t.keyColumns.exists(_.column == col) then
          b += Checks.invariant(s"$f.candidateIdentityColumns", s"'$col' is not a key column")
      }
      val checked = d.uniqueness == IdentityUniqueness.CHECKED_IN_RUN
      if checked != d.uniquenessCheckRef.exists(!_.isBlank) then
        b += Checks.invariant(s"$f.uniquenessCheckRef", "present iff CHECKED_IN_RUN")
      d.uniquenessCheckRef.foreach(r => b ++= statusWordErrors(s"$f.uniquenessCheckRef", r))
      if d.identityBasis != DesignationBasis.DERIVED_FROM_KEY_COLUMNS then
        b += Checks.invariant(s"$f.identityBasis", "candidate identities come from key columns")
      if d.keySchema != DesignationBasis.OPEN_PHASE7 then
        b += Checks.invariant(s"$f.keySchema", "no partition/sort key before Phase 7")
    }
    t.s3Vectors.foreach { v =>
      val f = s"$field.s3Vectors"
      if !primary.exists(_.column == v.vectorKeyColumn) then
        b += Checks.invariant(s"$f.vectorKeyColumn", "must be the table's sole PRIMARY_ID")
      Vector(
        "vectorKeyColumn" -> v.vectorKeyColumn,
        "textColumn" -> v.textColumn,
        "textHashColumn" -> v.textHashColumn,
        "subjectColumn" -> v.subjectColumn
      ).foreach((ef, col) => b ++= stringColumn(t, col, s"$f.$ef", nonNullable = true))
      if Vector(v.vectorKeyColumn, v.textColumn, v.textHashColumn).distinct.size != 3 then
        b += Checks.invariant(f, "vector key, text and text hash are different columns")
      if !fks.contains(v.subjectColumn) then
        b += Checks.invariant(s"$f.subjectColumn", "must be a FOREIGN_KEY column")
      val meta = v.candidateMetadataColumns
      if meta.distinct.size != meta.size then
        b += Checks.invariant(s"$f.candidateMetadataColumns", "duplicate")
      meta.filter(p => resolveColumnPath(t.columns, p).isEmpty).foreach { p =>
        b += Checks.invariant(s"$f.candidateMetadataColumns", s"unknown column or path '$p'")
      }
      if v.vectorKeyBasis != DesignationBasis.DERIVED_FROM_KEY_COLUMNS then
        b += Checks.invariant(s"$f.vectorKeyBasis", "the vector key comes from the key columns")
      if v.contentBasis != DesignationBasis.DECLARED_BY_TABLE_SPEC then
        b += Checks.invariant(s"$f.contentBasis", "text columns are declared")
      if v.embedding != DesignationBasis.OPEN_PHASE8 then
        b += Checks.invariant(s"$f.embedding", "embeddings are Phase 8")
    }
    // N4 / D-deviation: declared-deviation columns for NEPTUNE and DYNAMODB
    if c == ConsumerTarget.NEPTUNE || c == ConsumerTarget.DYNAMODB then
      DeclaredDeviationColumns.filter(col => t.columns.exists(_.name == col)).foreach { col =>
        val deviation = RequirementBasis.DECLARED_DEVIATION
        val declared = t.remainingRequirements.filter(_.basis == deviation)
        val ok = declared.exists(r =>
          r.action == RequirementAction.FLATTEN_OR_DROP_COLUMNS && r.columns.contains(col)
        )
        if !ok then bad("remainingRequirements", s"no DECLARED_DEVIATION flatten/drop for '$col'")
      }
    // path-only columns are dropped by every service consumer
    if c != ConsumerTarget.S3_ANALYTICS then
      t.partitionLayout.pathOnlyColumns.map(_.column).foreach { col =>
        if !covered(t, RequirementAction.DROP_PATH_ONLY_COLUMNS, col) then
          bad("remainingRequirements", s"no DROP_PATH_ONLY_COLUMNS for '$col'")
      }
    b.result()

  /** Endpoint rule (NEPTUNE): every edge endpoint resolves to a VERTEX member, or is POLYMORPHIC
    * with a declared discriminator whose every case targets a VERTEX member.
    */
  private def endpointErrors(m: ConsumerHandoffManifest): Vector[ValidationFinding] =
    val vertexTables = m.tables.filter(_.neptune.exists(_.element == NeptuneElement.VERTEX))
    val vertices = vertexTables.map(_.tableName).toSet
    def endpoint(f: String, col: String, fk: HandoffForeignKey): Vector[ValidationFinding] =
      fk.resolution match
        case ForeignKeyResolution.TABLE =>
          if fk.targetTable.exists(vertices) then Vector.empty
          else Vector(Checks.invariant(f, s"'$col' must reference a VERTEX member"))
        case ForeignKeyResolution.POLYMORPHIC =>
          if fk.discriminatorColumn.isEmpty || fk.cases.isEmpty then
            Vector(Checks.invariant(f, s"polymorphic '$col' needs a discriminator"))
          else
            val outside = fk.cases.filterNot(c => vertices(c.targetTable))
            outside.map(c => Checks.invariant(f, s"case '${c.discriminatorValue}' is no VERTEX"))
        case other => Vector(Checks.invariant(f, s"an endpoint cannot be $other"))
    val b = Vector.newBuilder[ValidationFinding]
    m.tables.zipWithIndex.foreach { (t, i) =>
      val fks = t.foreignKeys.map(f => f.column -> f).toMap
      t.neptune.filter(_.element == NeptuneElement.EDGE).foreach { n =>
        val from = n.fromColumn.toVector.map("fromColumn" -> _)
        val endpoints = from ++ n.toColumn.toVector.map("toColumn" -> _)
        endpoints.foreach { (ef, col) =>
          // a column without a resolution is reported by the table rules
          fks.get(col).foreach(fk => b ++= endpoint(s"tables[$i].neptune.$ef", col, fk))
        }
      }
    }
    b.result()

  def validate(m: ConsumerHandoffManifest): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val s = m.sourceExport
    // source export
    if !Hashing.isHex64(s.exportManifestSha256) then
      b += Checks.invariant("sourceExport.exportManifestSha256", "not 64 lowercase hex")
    FileSetSha256
      .pathError(s.exportManifestPath)
      .foreach(e => b += Checks.invariant("sourceExport.exportManifestPath", e))
    if s.exportManifestSchemaVersion != ExportManifestVersion then
      b += Checks.invariant("sourceExport.exportManifestSchemaVersion", ExportManifestVersion)
    if s.runRoot != runRootOf(s.runId) then
      b += Checks.invariant("sourceExport.runRoot", "must be run_id=<runId>/")
    if s.checksumFiles.map(_.path).distinct.size != s.checksumFiles.size then
      b += Checks.invariant("sourceExport.checksumFiles", "duplicate path")
    s.checksumFiles.foreach { c =>
      ExportManifestV2.checksumFileNameError(c.path).foreach { e =>
        b += Checks.invariant("sourceExport.checksumFiles", e)
      }
      if !Hashing.isHex64(c.sha256) || c.sizeBytes < 0 || c.entryCount < 0 then
        b += Checks.invariant("sourceExport.checksumFiles", s"'${c.path}' malformed")
    }
    if BigInt(s.checksumEntryCount) != s.checksumFiles.map(c => BigInt(c.entryCount)).sum then
      b += Checks.invariant("sourceExport.checksumEntryCount", "must equal the listed entries")
    if BigInt(s.checksumEntryCount) != m.tables.map(t => BigInt(t.fileCount)).sum &&
      m.consumer == ConsumerTarget.S3_ANALYTICS
    then b += Checks.invariant("sourceExport.checksumEntryCount", "must equal all table files")
    if s.windows.map(_.window.windowKey).distinct.size != s.windows.size then
      b += Checks.invariant("sourceExport.windows", "duplicate window")
    // conventions
    val indices = m.conventionsRef.map(_.index)
    if indices != indices.distinct.sorted || indices.exists(_ < 0) then
      b += Checks.invariant("conventionsRef", "indices must be >= 0, distinct and increasing")
    m.conventionsRef.foreach { c =>
      if !TextHash.matches(c.textHash) then
        b += Checks.invariant("conventionsRef", s"index ${c.index}: textHash malformed")
    }
    // status
    // status: v1 allows exactly DESCRIBED / NOT_LOADED / NOT_CONVERTED / UNVERIFIED, no reference
    // (CONVERTED and VERIFIED are refused outright, whatever the output kinds or scratch flag)
    val st = m.status
    if st.handoffStatus != HandoffStatus.DESCRIBED then
      b += Checks.invariant("status.handoffStatus", "always DESCRIBED")
    if st.loadStatus != LoadStatus.NOT_LOADED then
      b += Checks.invariant("status.loadStatus", "always NOT_LOADED")
    if st.consumerFormatStatus != ConsumerFormatStatus.NOT_CONVERTED then
      b += Checks.invariant(
        "status.consumerFormatStatus",
        "consumer-handoff-manifest-v1 is always NOT_CONVERTED"
      )
    if st.verificationStatus != ConsumerVerificationStatus.UNVERIFIED then
      b += Checks.invariant(
        "status.verificationStatus",
        "consumer-handoff-manifest-v1 is always UNVERIFIED"
      )
    if st.verificationRef.nonEmpty then
      b += Checks.invariant(
        "status.verificationRef",
        "consumer-handoff-manifest-v1 carries no verification reference"
      )
    // tables
    if m.tables.isEmpty then b += Checks.invariant("tables", "a manifest describes at least one")
    val names = m.tables.map(_.tableName)
    if names.distinct.size != names.size then b += Checks.invariant("tables", "duplicate table")
    m.tables.zipWithIndex.foreach((t, i) => b ++= tableErrors(m, t, s"tables[$i]"))
    b ++= endpointErrors(m)
    // descriptor-level references
    val expectedOutside = m.tables
      .flatMap(t => t.referencedTables ++ t.referencedByTables)
      .filterNot(names.toSet)
      .distinct
      .sorted
    if m.referencedTables != expectedOutside then
      b += Checks.invariant(
        "referencedTables",
        "must be the sorted non-member tables referenced by or referencing members"
      )
    // requirements
    val ids = m.remainingRequirements.map(_.id)
    if ids.distinct.size != ids.size then
      b += Checks.invariant("remainingRequirements", "duplicate id")
    m.remainingRequirements.zipWithIndex.foreach { (r, i) =>
      b ++= requirementErrors(r, s"remainingRequirements[$i]", tableLevel = false)
    }
    val all = m.remainingRequirements ++ m.tables.flatMap(_.remainingRequirements)
    if m.consumer != ConsumerTarget.S3_ANALYTICS && all.isEmpty then
      b += Checks.invariant("remainingRequirements", "a service consumer has requirements left")
    if m.consumer == ConsumerTarget.S3_VECTORS && !all.exists(_.phase == 8) then
      b += Checks.invariant("remainingRequirements", "S3_VECTORS needs the Phase 8 embedding step")
    // provenance
    if !m.provenance.inputRunIds.contains(s.runId) then
      b += Checks.invariant("provenance.inputRunIds", "must contain the export run ID")
    b ++= Checks.provenance(m.provenance)
    b.result()

  given codec: RecordCodec[ConsumerHandoffManifest] =
    RecordCodec(SchemaVersion.ConsumerHandoffManifest, rw, validate)

  // ---------------------------------------------------------------- binding to an export

  /** Checks the binding of `m` to `source`, whose bytes read back hash to `exportManifestSha256`:
    * the export validates with zero findings; the SHA-256 and every sourceExport field match;
    * convention references hash to the export's texts; membership equals the export tables tagged
    * with the consumer, in export order; every member's export fields are equal; the compression
    * codec appears in the export layout; every foreign-key resolution agrees with [[deriveTarget]]
    * (declared classes only where nothing derives) and every TABLE or case target exists;
    * `referencedByTables` equals [[referencingTables]].
    */
  def crossCheck(
      m: ConsumerHandoffManifest,
      source: ExportManifestV2,
      exportManifestSha256: String
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(f: String, d: String) = b += Checks.invariant(f, d)
    if ExportManifestV2.validate(source).nonEmpty then
      bad("sourceExport", "the export manifest has validation findings")
    val s = m.sourceExport
    if s.exportManifestSha256 != exportManifestSha256 then
      bad("sourceExport.exportManifestSha256", "!= SHA-256 of the export manifest bytes")
    if s.runId != source.runId then bad("sourceExport.runId", "!= export runId")
    if s.scratchCandidate != source.scratchCandidate then
      bad("sourceExport.scratchCandidate", "!= export")
    if s.dataScope != source.dataScope then bad("sourceExport.dataScope", "!= export")
    if s.checksumFiles != source.checksumFiles then bad("sourceExport.checksumFiles", "!= export")
    if s.checksumEntryCount != source.checksumEntryCount then
      bad("sourceExport.checksumEntryCount", "!= export")
    if s.windows != source.windows then bad("sourceExport.windows", "!= export")
    m.conventionsRef.foreach { c =>
      if !source.conventions.lift(c.index).map(Hashing.textHash).contains(c.textHash) then
        bad("conventionsRef", s"index ${c.index} does not hash to an export convention")
    }
    val expected = memberTables(source, m.consumer)
    if m.tables.map(_.tableName) != expected.map(_.tableName) then
      bad("tables", s"must be exactly the tables tagged ${m.consumer}, in export order")
    val byName = source.tables.map(t => t.tableName -> t).toMap
    m.tables.zipWithIndex.foreach { (t, i) =>
      val f = s"tables[$i]"
      byName.get(t.tableName).foreach { e =>
        def eq(name: String, a: Any, x: Any): Unit = if a != x then bad(s"$f.$name", "!= export")
        eq("schemaVersion", t.schemaVersion, e.schemaVersion)
        eq("outputKind", t.outputKind, e.outputKind)
        eq("format", t.format, e.format)
        eq("partitionLayout.partitionKeys", t.partitionLayout.partitionKeys, e.partitionKeys)
        eq(
          "partitionLayout.pathOnlyColumns",
          t.partitionLayout.pathOnlyColumns.map(_.column),
          if e.partitionKeysPathOnly then e.partitionKeys else Vector.empty
        )
        eq("partitions", t.partitions, e.partitions)
        eq("fileCount", t.fileCount, e.fileCount)
        eq("fileSetDigest", t.fileSetDigest, e.fileSetDigest)
        eq("rowCount", t.rowCount, e.rowCount)
        eq(
          "logicalContentDigestVersion",
          t.logicalContentDigestVersion,
          e.logicalContentDigestVersion
        )
        eq("logicalContentDigest", t.logicalContentDigest, e.logicalContentDigest)
        eq("emptyReason", t.emptyReason, e.emptyReason)
        eq("columns", t.columns, e.columns)
        eq("keyColumns", t.keyColumns, e.keyColumns)
        val entry = e.intendedConsumers.find(_.consumer == m.consumer)
        eq("intendedConsumer", Some(t.intendedConsumer), entry)
        if t.format == "parquet" && !source.layout.contains(s".${t.compression}.parquet") then
          bad(s"$f.compression", "not the codec named in the export layout")
        t.foreignKeys.zipWithIndex.foreach { (fk, j) =>
          val ff = s"$f.foreignKeys[$j]"
          deriveTarget(source, fk.rawTargetLabel) match
            case DerivedTarget.Table(target) =>
              if fk.resolution != ForeignKeyResolution.TABLE || !fk.targetTable.contains(target)
              then bad(ff, s"label '${fk.rawTargetLabel}' derives TABLE '$target'")
            case DerivedTarget.Ambiguous(cs) =>
              if fk.resolution != ForeignKeyResolution.AMBIGUOUS || fk.candidateTables != cs then
                bad(ff, s"label '${fk.rawTargetLabel}' derives AMBIGUOUS ${cs.mkString(",")}")
            case DerivedTarget.Undetermined =>
              if fk.resolution != ForeignKeyResolution.EXTERNAL &&
                fk.resolution != ForeignKeyResolution.POLYMORPHIC
              then bad(ff, s"label '${fk.rawTargetLabel}' derives nothing; declare it")
          fk.cases.filterNot(c => byName.contains(c.targetTable)).foreach { c =>
            bad(ff, s"case target '${c.targetTable}' is not an exported table")
          }
        }
        if t.referencedByTables != referencingTables(source, t.tableName) then
          bad(s"$f.referencedByTables", "!= exported tables with a derived reference to it")
      }
    }
    b.result()
