package scholarchain.core.schema

import scala.compiletime.{constValueTuple, summonAll}
import scala.deriving.Mirror

import scholarchain.core.id.*
import scholarchain.core.provenance.Provenance
import scholarchain.core.time.{WindowKey, WindowSpec}

/** Spark-free logical column types (Phase 6). Mapping for a Spark StructType (done in the Spark
  * module, never here): STRING -> StringType, INT -> IntegerType, LONG -> LongType, DOUBLE ->
  * DoubleType, BOOLEAN -> BooleanType, ARRAY(e) -> ArrayType(e, containsNull = false), MAP(v) ->
  * MapType(StringType, v, valueContainsNull = false), STRUCT(cs) -> StructType(cs). Stable IDs and
  * enums are STRING (enum value = case name). Collection elements and map values are never null on
  * the wire, so only a column itself can be nullable (an `Option` field).
  */
enum LogicalType:
  case STRING, INT, LONG, DOUBLE, BOOLEAN
  case ARRAY(element: LogicalType)
  case MAP(value: LogicalType)
  case STRUCT(columns: Vector[Column])

  /** Compact rendering, for example `ARRAY<STRING>` or `STRUCT<a:INT,b?:STRING>` (`?` = nullable).
    */
  def render: String = this match
    case ARRAY(e)   => s"ARRAY<${e.render}>"
    case MAP(v)     => s"MAP<STRING,${v.render}>"
    case STRUCT(cs) => cs.map(_.render).mkString("STRUCT<", ",", ">")
    case simple     => simple.toString

/** One ordered column: name, logical type and nullability. */
final case class Column(name: String, logicalType: LogicalType, nullable: Boolean):
  def render: String = s"$name${if nullable then "?" else ""}:${logicalType.render}"

/** Ordered column descriptor of one record version: the record's fields in declaration order, which
  * is also its wire order after `schemaVersion`. `schemaVersion` itself is not a column; a table
  * that stores it adds it explicitly. Derived at compile time from the case class with
  * [[ColumnSchema.derive]], so it cannot drift from the record; `ColumnSchemaSuite` also pins every
  * rendering to a frozen golden file.
  */
final case class ColumnSchema(schemaVersion: SchemaVersion, columns: Vector[Column]):
  def names: Vector[String] = columns.map(_.name)

  /** One line per column, `name[?]:TYPE`. */
  def render: String = columns.map(_.render).mkString("\n")

object ColumnSchema:
  inline def derive[T](version: SchemaVersion)(using m: Mirror.ProductOf[T]): ColumnSchema =
    ColumnSchema(version, columnsOf[T])

  inline def columnsOf[T](using m: Mirror.ProductOf[T]): Vector[Column] =
    val labels = constValueTuple[m.MirroredElemLabels].productIterator.map(_.toString).toList
    val types = summonAll[Tuple.Map[m.MirroredElemTypes, ColumnType]].productIterator
      .map(_.asInstanceOf[ColumnType[?]])
      .toList
    labels.zip(types).map((n, t) => Column(n, t.logicalType, t.nullable)).toVector

/** Type class mapping a field type to its logical column type. */
trait ColumnType[T]:
  def logicalType: LogicalType
  def nullable: Boolean

object ColumnType:
  def of[T](t: LogicalType, isNullable: Boolean = false): ColumnType[T] = new ColumnType[T]:
    def logicalType: LogicalType = t
    def nullable: Boolean = isNullable

  given ColumnType[String] = of(LogicalType.STRING)
  given ColumnType[Int] = of(LogicalType.INT)
  given ColumnType[Long] = of(LogicalType.LONG)
  given ColumnType[Double] = of(LogicalType.DOUBLE)
  given ColumnType[Boolean] = of(LogicalType.BOOLEAN)
  given option[T](using c: ColumnType[T]): ColumnType[Option[T]] = of(c.logicalType, true)
  given vector[T](using c: ColumnType[T]): ColumnType[Vector[T]] =
    of(LogicalType.ARRAY(c.logicalType))
  given map[V](using c: ColumnType[V]): ColumnType[Map[String, V]] =
    of(LogicalType.MAP(c.logicalType))
  given enumType[E <: scala.reflect.Enum]: ColumnType[E] = of(LogicalType.STRING)

  // stable identifiers (opaque string types)
  given ColumnType[StableRef] = of(LogicalType.STRING)
  given ColumnType[SourceRecordId] = of(LogicalType.STRING)
  given ColumnType[WorkId] = of(LogicalType.STRING)
  given ColumnType[AuthorMentionId] = of(LogicalType.STRING)
  given ColumnType[ResearcherId] = of(LogicalType.STRING)
  given ColumnType[CoauthorEdgeId] = of(LogicalType.STRING)
  given ColumnType[MatchDecisionId] = of(LogicalType.STRING)
  given ColumnType[ChunkId] = of(LogicalType.STRING)
  given ColumnType[RunId] = of(LogicalType.STRING)
  given ColumnType[AuthoredEdgeId] = of(LogicalType.STRING)
  given ColumnType[ComponentId] = of(LogicalType.STRING)
  given ColumnType[CommunityId] = of(LogicalType.STRING)
  given ColumnType[PathId] = of(LogicalType.STRING)
  given ColumnType[WindowKey] = of(LogicalType.STRING)
  given ColumnType[GraphEdgeIdV2] = of(LogicalType.STRING)
  given ColumnType[WorkLinkId] = of(LogicalType.STRING)
  given ColumnType[SourceRefMembershipId] = of(LogicalType.STRING)
  given ColumnType[AuthorshipAffiliationId] = of(LogicalType.STRING)

  /** A nested record as a STRUCT column. Nested record types need an explicit given built with this
    * method (shared ones are below; record-local ones live in the record's companion).
    */
  inline def struct[T](using m: Mirror.ProductOf[T]): ColumnType[T] =
    of(LogicalType.STRUCT(ColumnSchema.columnsOf[T]))

  given ColumnType[Provenance] = struct[Provenance]
  given ColumnType[WindowSpec] = struct[WindowSpec]
