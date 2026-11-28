package scholarchain.core.p6

import scala.io.Source

import scholarchain.core.{Fixtures, P6Fixtures}
import scholarchain.core.enums.{ConsumerFormatStatus, ConsumerVerificationStatus, OutputKind}
import scholarchain.core.model.{AnalyticsSchemas, ExportManifest}
import scholarchain.core.schema.{Column, ColumnSchema, LogicalType}

/** Column descriptors (requirement 10): every descriptor matches its record's fields, order,
  * nullability and wire value types, and is pinned to a frozen rendering under schema/v1.
  */
class ColumnSchemaSuite extends munit.FunSuite:
  private val schemas: Map[String, ColumnSchema] =
    (AnalyticsSchemas.all :+ ExportManifest.columns).map(s => s.schemaVersion.value -> s).toMap

  private def frozen(name: String): String =
    val src = Source.fromResource(s"schema/v1/$name.txt")(using scala.io.Codec.UTF8)
    try src.mkString.stripSuffix("\n")
    finally src.close()

  /** Whether a JSON wire value has the shape of a logical type. */
  private def conforms(t: LogicalType, v: ujson.Value): Boolean = (t, v) match
    case (LogicalType.STRING, _: ujson.Str)     => true
    case (LogicalType.BOOLEAN, _: ujson.Bool)   => true
    case (LogicalType.INT, ujson.Num(n))        => n.isWhole && n.abs <= Int.MaxValue
    case (LogicalType.LONG, ujson.Num(n))       => n.isWhole
    case (LogicalType.DOUBLE, _: ujson.Num)     => true
    case (LogicalType.ARRAY(e), a: ujson.Arr)   => a.value.forall(conforms(e, _))
    case (LogicalType.MAP(e), o: ujson.Obj)     => o.value.values.forall(conforms(e, _))
    case (LogicalType.STRUCT(cs), o: ujson.Obj) => structConforms(cs, o)
    case _                                      => false

  private def structConforms(cs: Vector[Column], o: ujson.Obj): Boolean =
    val names = cs.map(_.name)
    o.value.keys.forall(names.contains) &&
    cs.forall(c => o.value.get(c.name).fold(c.nullable)(v => conforms(c.logicalType, v)))

  private def allColumns(cs: Vector[Column]): Vector[Column] = cs.flatMap { c =>
    c +: (c.logicalType match
      case LogicalType.STRUCT(inner)                 => allColumns(inner)
      case LogicalType.ARRAY(LogicalType.STRUCT(in)) => allColumns(in)
      case _                                         => Vector.empty)
  }

  test("there is one descriptor per Phase 6 record version, in a fixed order"):
    assertEquals(AnalyticsSchemas.all.size, 27)
    assertEquals(schemas.keySet, P6Fixtures.entries.map(_.name).toSet)

  P6Fixtures.entries.foreach { e =>
    test(s"${e.name}: descriptor = record fields in declaration (wire) order"):
      val schema = schemas(e.name)
      val fields = e.value.asInstanceOf[Product].productElementNames.toVector
      assertEquals(schema.names, fields)
      val keys = ujson.read(Fixtures.golden(e.name)).obj.keys.toVector.filter(_ != "schemaVersion")
      assertEquals(schema.names.filter(keys.contains), keys, "wire key order")

    test(s"${e.name}: every golden value conforms to its logical type; absent iff nullable"):
      val schema = schemas(e.name)
      val obj = ujson.read(Fixtures.golden(e.name)).asInstanceOf[ujson.Obj]
      obj.value.remove("schemaVersion")
      assert(structConforms(schema.columns, obj), schema.render)

    test(s"${e.name}: nullable iff removing the key still decodes the column as absent"):
      val schema = schemas(e.name)
      val golden = ujson.read(Fixtures.golden(e.name)).asInstanceOf[ujson.Obj]
      for c <- schema.columns if golden.value.contains(c.name) && c.name != "provenance" do
        val obj = ujson.read(Fixtures.golden(e.name)).asInstanceOf[ujson.Obj]
        obj.value.remove(c.name)
        val decoded = e.decode(ujson.write(obj))
        val parseFailure = decoded.left.exists(
          _.exists(f => f.code == scholarchain.core.validation.FindingCode.UNPARSEABLE_RECORD)
        )
        assertEquals(!parseFailure, c.nullable, s"${c.name}: $decoded")

    test(s"${e.name}: rendering is frozen in schema/v1"):
      assertEquals(schemas(e.name).render, frozen(e.name))
  }

  test("column names are camelCase without ':', '~' or '.' at every nesting level"):
    val pattern = "[a-z][A-Za-z0-9]*".r
    for s <- schemas.values; c <- allColumns(s.columns) do
      assert(pattern.matches(c.name), s"${s.schemaVersion.value}: ${c.name}")

  test("no column name and no consumer enum value claims readiness (D9)"):
    for s <- schemas.values; c <- allColumns(s.columns) do
      assert(!c.name.toLowerCase.contains("ready"), c.name)
    val values = OutputKind.values.map(_.toString) ++ ConsumerFormatStatus.values.map(_.toString) ++
      ConsumerVerificationStatus.values.map(_.toString)
    values.foreach(v => assert(!v.toLowerCase.contains("ready"), v))

  test("edges carry scalar columns only, except the bounded representative list (K)"):
    val edgeTables = Vector(
      "authored-edge-v1",
      "coauthored-with-edge-v1",
      "cross-community-edge-v1",
      "coauthor-edge-support-v1"
    )
    for name <- edgeTables; c <- schemas(name).columns if c.name != "provenance" do
      c.logicalType match
        case LogicalType.ARRAY(_) =>
          assertEquals((name, c.name), ("coauthored-with-edge-v1", "representativeWorkIds"))
        case LogicalType.STRUCT(_) | LogicalType.MAP(_) => fail(s"$name.${c.name} is nested")
        case _                                          => ()

  test("ratios are DOUBLE, counts LONG and years INT"):
    val m = schemas("researcher-collaboration-metrics-v1").columns.map(c => c.name -> c).toMap
    assertEquals(m("averageCoauthorsObserved").logicalType, LogicalType.DOUBLE)
    assertEquals(m("publicationCount").logicalType, LogicalType.LONG)
    val e = schemas("coauthored-with-edge-v1").columns.map(c => c.name -> c).toMap
    assertEquals(e("firstCollaborationYear").logicalType, LogicalType.INT)
    assertEquals(e("jointPublicationCount").logicalType, LogicalType.LONG)
    val b = schemas("bridge-measure-v1").columns.map(c => c.name -> c).toMap
    assertEquals(
      b("participationCoefficient"),
      Column("participationCoefficient", LogicalType.DOUBLE, true)
    )
