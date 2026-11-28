package scholarchain.spark.schema

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.{Column as SparkColumn, DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.{col, lit, transform, when}
import org.apache.spark.sql.functions.struct as structColumn
import org.apache.spark.sql.types.*

import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{ExternalIdentifier, Institution, Topic, Venue}
import scholarchain.core.schema.{ColumnSchema, ColumnType, LogicalType, SchemaVersion}
import scholarchain.core.schema.Column as LogicalColumn

/** Spark StructTypes built only from core [[ColumnSchema]] descriptors (never hand-written), plus
  * the Row <-> wire-JSON bridge used to validate every output row with the core codecs.
  *
  * Mapping (core `LogicalType` doc): STRING -> StringType, INT -> IntegerType, LONG -> LongType,
  * DOUBLE -> DoubleType, BOOLEAN -> BooleanType, ARRAY -> ArrayType, MAP -> MapType(String, v),
  * STRUCT -> StructType. Spark nullability is RELAXED (every field, element and map value
  * nullable): Spark refuses casts from a nullable to a non-nullable type, and the logical
  * nullability is enforced instead by decoding every row with the core codec (an absent required
  * field is a REJECT). The manifest publishes the logical (core) nullability.
  */
object SparkSchemas:
  def dataType(t: LogicalType): DataType = t match
    case LogicalType.STRING     => StringType
    case LogicalType.INT        => IntegerType
    case LogicalType.LONG       => LongType
    case LogicalType.DOUBLE     => DoubleType
    case LogicalType.BOOLEAN    => BooleanType
    case LogicalType.ARRAY(e)   => ArrayType(dataType(e), containsNull = true)
    case LogicalType.MAP(v)     => MapType(StringType, dataType(v), valueContainsNull = true)
    case LogicalType.STRUCT(cs) => structOf(cs)

  def structOf(cs: Vector[LogicalColumn]): StructType =
    StructType(cs.map(c => StructField(c.name, dataType(c.logicalType), nullable = true)).toArray)

  def struct(s: ColumnSchema): StructType = structOf(s.columns)

  /** Selects exactly the target columns, in order, converted to the target types. Nested structs
    * (also inside arrays) are rebuilt BY FIELD NAME, never by position (a Spark struct cast is
    * positional, so a struct built in another field order would silently swap values). A missing
    * column or nested field is an error (fail fast), never a silent null.
    *
    * A column whose type already equals the target type is selected as is, WITHOUT an alias
    * (identical values): the optimizer removes a redundant root alias (`x AS x`), so the optimized
    * output would carry other attribute IDs than the logical output, and a reliable checkpoint of
    * the frame ([[scholarchain.spark.jobs.Common.cut]]) then records an output ordering over an
    * attribute outside its output (Spark 4.1 `LogicalRDD.fromDataset`, adaptive execution off,
    * sort-merge join); reusing the persisted checkpoint fails in `InMemoryRelation.withOutput`
    * ("key not found"; c4 M4 repo-wide check, CutOrderingSuite).
    */
  def conform(df: DataFrame, schema: StructType): DataFrame =
    df.select(schema.fields.toSeq.map { f =>
      val from = df.schema.fields
        .find(_.name == f.name)
        .getOrElse(throw IllegalArgumentException(s"missing column ${f.name}"))
      if from.dataType == f.dataType then col(f.name)
      else align(col(f.name), from.dataType, f.dataType, f.name).as(f.name)
    }*)

  /** `c` (of type `from`) as type `to`, structs matched by field name. */
  def align(c: SparkColumn, from: DataType, to: DataType, path: String): SparkColumn =
    (from, to) match
      case (s: StructType, t: StructType) =>
        val fields = t.fields.toSeq.map { f =>
          val sf = s.fields
            .find(_.name == f.name)
            .getOrElse(throw IllegalArgumentException(s"missing nested field $path.${f.name}"))
          align(c.getField(f.name), sf.dataType, f.dataType, s"$path.${f.name}").as(f.name)
        }
        when(c.isNull, lit(null).cast(t)).otherwise(structColumn(fields*))
      case (ArrayType(se: StructType, _), ArrayType(te: StructType, _)) =>
        transform(c, (x: SparkColumn) => align(x, se, te, s"$path[]"))
      case _ => c.cast(to)

  def rowsToFrame(spark: SparkSession, rows: Seq[Row], schema: StructType): DataFrame =
    spark.createDataFrame(rows.asJava, schema)

  /** A DataFrame of core records (driver-side, small record sets only). */
  def recordsToFrame[T](spark: SparkSession, records: Seq[T], schema: ColumnSchema)(using
      RecordCodec[T]
  ): DataFrame =
    rowsToFrame(spark, records.map(r => RowJson.recordRow(r, schema)), struct(schema))

/** Column descriptors of the existing core enrichment records that Phase 6 exports (venue-v1,
  * institution-v1, topic-v1). Derived here with the core derivation (core has no descriptor for
  * them yet; see the ROUTE-TO domain-engineer item in JOBS.md). The edges are graph-edge-v2, whose
  * descriptor core provides (`GraphEdgeV2.columns`).
  */
object EnrichmentSchemas:
  private given ColumnType[ExternalIdentifier] = ColumnType.struct[ExternalIdentifier]

  val venue: ColumnSchema = ColumnSchema.derive[Venue](SchemaVersion.Venue)
  val institution: ColumnSchema = ColumnSchema.derive[Institution](SchemaVersion.Institution)
  val topic: ColumnSchema = ColumnSchema.derive[Topic](SchemaVersion.Topic)

/** Row <-> JSON bridge driven by a column descriptor. A null column is an absent key (an `Option`
  * None on the wire); everything else maps one to one to the core wire encoding.
  */
object RowJson:
  def toJson(row: Row, cols: Vector[LogicalColumn]): ujson.Obj =
    val obj = ujson.Obj()
    val named = row.schema != null
    cols.zipWithIndex.foreach { (c, i) =>
      val idx = if named then row.fieldIndex(c.name) else i
      if !row.isNullAt(idx) then obj(c.name) = value(row.get(idx), c.logicalType)
    }
    obj

  private def value(v: Any, t: LogicalType): ujson.Value = t match
    case LogicalType.STRING   => ujson.Str(v.asInstanceOf[String])
    case LogicalType.INT      => ujson.Num(v.asInstanceOf[Int].toDouble)
    case LogicalType.LONG     => ujson.Num(v.asInstanceOf[Long].toDouble)
    case LogicalType.DOUBLE   => ujson.Num(v.asInstanceOf[Double])
    case LogicalType.BOOLEAN  => ujson.Bool(v.asInstanceOf[Boolean])
    case LogicalType.ARRAY(e) =>
      ujson.Arr.from(v.asInstanceOf[scala.collection.Seq[Any]].map(x => value(x, e)))
    case LogicalType.MAP(vt) =>
      ujson.Obj.from(
        v.asInstanceOf[scala.collection.Map[String, Any]].toSeq.sortBy(_._1).map { (k, x) =>
          k -> value(x, vt)
        }
      )
    case LogicalType.STRUCT(cs) => toJson(v.asInstanceOf[Row], cs)

  def toRow(json: ujson.Value, cols: Vector[LogicalColumn]): Row =
    val fields = json.obj
    Row.fromSeq(cols.map { c =>
      fields.get(c.name) match
        case None | Some(ujson.Null) => null
        case Some(v)                 => fromValue(v, c.logicalType)
    })

  private def fromValue(v: ujson.Value, t: LogicalType): Any = t match
    case LogicalType.STRING => v.str
    case LogicalType.INT    => v.num.toInt
    case LogicalType.LONG   =>
      v match
        case ujson.Str(s) => s.toLong
        case other        => other.num.toLong
    case LogicalType.DOUBLE     => v.num
    case LogicalType.BOOLEAN    => v.bool
    case LogicalType.ARRAY(e)   => v.arr.toVector.map(x => fromValue(x, e))
    case LogicalType.MAP(vt)    => v.obj.iterator.map((k, x) => k -> fromValue(x, vt)).toMap
    case LogicalType.STRUCT(cs) => toRow(v, cs)

  /** A core record as a Row of `schema` (through its canonical wire JSON). */
  def recordRow[T](record: T, schema: ColumnSchema)(using RecordCodec[T]): Row =
    toRow(Wire.toJson(record), schema.columns)
