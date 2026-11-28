package scholarchain.spark.independent

import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path as HPath
import org.apache.parquet.example.data.Group
import org.apache.parquet.example.data.simple.convert.GroupRecordConverter
import org.apache.parquet.hadoop.ParquetFileReader
import org.apache.parquet.hadoop.util.HadoopInputFile
import org.apache.parquet.io.ColumnIOFactory
import org.apache.parquet.schema.{PrimitiveType, Type}

import scholarchain.spark.output.Tables

// test-engineer's own driver-side reader of exported Parquet tables for
// IntegrationSampleVerificationSuite. It reads the files directly with parquet-hadoop's
// example Group API (no SparkSession, so the shared test session's spark.driver.maxResultSize of
// 1m never limits the tens of thousands of rows of the integration sample). Only the requested
// top-level columns are kept per row (each record is decoded whole, then reduced). Values:
// STRING -> String, INT32 / INT64 -> Long, DOUBLE / FLOAT -> Double, BOOLEAN -> Boolean, a list
// of strings -> Vector[String], a null -> null. Nothing here derives an expected answer.
object IntegrationParquet:
  type Row = Map[String, Any]

  // One table: the column names found in its files, its rows (requested columns only), the number
  // of Parquet files, and problems (column sets that differ between files, windowKey values that
  // differ from the file's windowPartition directory).
  final case class Table(
      name: String,
      fileColumns: Set[String],
      rows: Vector[Row],
      files: Int,
      problems: Vector[String]
  ):
    lazy val byWindow: Map[String, Vector[Row]] =
      rows.groupBy(r => IR.str(r, Tables.WindowColumn))
    def rowsIn(windowKey: String): Vector[Row] = byWindow.getOrElse(windowKey, Vector.empty)

  private lazy val conf: Configuration = new Configuration()

  // Every Parquet data file below a table directory (none when the directory does not exist: an
  // empty windowed table has no file); `_*` and `.*` files are skipped, as Spark does.
  def dataFiles(dir: Path): Vector[Path] =
    if !Files.isDirectory(dir) then Vector.empty
    else
      val walk = Files.walk(dir)
      try
        walk
          .iterator()
          .asScala
          .filter(p => Files.isRegularFile(p))
          .filter { p =>
            val n = p.getFileName.toString
            n.endsWith(".parquet") && !n.startsWith("_") && !n.startsWith(".")
          }
          .toVector
          .sortBy(_.toString)
      finally walk.close()

  // Spark's partition directory escaping (%XX, upper-case hex) reversed.
  def unescape(s: String): String =
    val b = new StringBuilder
    var i = 0
    while i < s.length do
      if s.charAt(i) == '%' && i + 2 < s.length then
        b.append(Integer.parseInt(s.substring(i + 1, i + 3), 16).toChar)
        i += 3
      else
        b.append(s.charAt(i))
        i += 1
    b.toString

  // The windowPartition value of a file's directory, if it has one.
  def partitionOf(file: Path): Option[String] =
    val dir = file.getParent.getFileName.toString
    val prefix = Tables.PartitionColumn + "="
    Option.when(dir.startsWith(prefix))(unescape(dir.stripPrefix(prefix)))

  // Reads the requested columns of every file of `<runDir>/<name>`.
  def readTable(runDir: Path, name: String, wanted: Set[String]): Table =
    val files = dataFiles(runDir.resolve(name))
    val rows = Vector.newBuilder[Row]
    val problems = Vector.newBuilder[String]
    var columns = Set.empty[String]
    files.zipWithIndex.foreach { (file, i) =>
      val (cols, fileRows) = readFile(file, wanted)
      if i == 0 then columns = cols
      else if cols != columns then problems += s"$file has columns ${cols.toVector.sorted}"
      val partition = partitionOf(file)
      if partition.nonEmpty && wanted.contains(Tables.WindowColumn) then
        val inside = fileRows.map(r => IR.optStr(r, Tables.WindowColumn)).distinct
        if inside.exists(_ != partition) then
          problems += s"$file: windowKey values $inside differ from the partition $partition"
      rows ++= fileRows
    }
    Table(name, columns, rows.result(), files.size, problems.result())

  // (all column names of the file, rows of the requested columns).
  def readFile(file: Path, wanted: Set[String]): (Set[String], Vector[Row]) =
    val reader = ParquetFileReader.open(HadoopInputFile.fromPath(new HPath(file.toUri), conf))
    try
      val schema = reader.getFileMetaData.getSchema
      val fields = schema.getFields.asScala.toVector
      val all = fields.map(_.getName).toSet
      val missing = wanted.diff(all)
      if missing.nonEmpty then
        throw IllegalStateException(
          s"$file lacks the columns ${missing.toVector.sorted}; it has ${all.toVector.sorted}"
        )
      // (field index in the file schema, field) of the requested columns only
      val kept = fields.zipWithIndex.filter(x => wanted.contains(x._1.getName)).map(_.swap)
      val out = Vector.newBuilder[Row]
      var pages = reader.readNextRowGroup()
      while pages != null do
        val io = new ColumnIOFactory().getColumnIO(schema)
        val records = io.getRecordReader(pages, new GroupRecordConverter(schema))
        var i = 0L
        while i < pages.getRowCount do
          out += toRow(records.read(), kept)
          i += 1
        pages = reader.readNextRowGroup()
      (all, out.result())
    finally reader.close()

  private def toRow(g: Group, fields: Vector[(Int, Type)]): Row =
    val m = mutable.HashMap[String, Any]()
    fields.foreach { (i, t) =>
      m(t.getName) = value(g, i, t)
    }
    m.toMap

  private def value(g: Group, i: Int, t: Type): Any =
    if g.getFieldRepetitionCount(i) == 0 then null
    else if t.isPrimitive then primitive(g, i, t.asPrimitiveType)
    else stringList(g.getGroup(i, 0), t)

  private def primitive(g: Group, i: Int, t: PrimitiveType): Any =
    val kind = t.getPrimitiveTypeName
    if kind == PrimitiveType.PrimitiveTypeName.BINARY then g.getString(i, 0)
    else if kind == PrimitiveType.PrimitiveTypeName.INT32 then g.getInteger(i, 0).toLong
    else if kind == PrimitiveType.PrimitiveTypeName.INT64 then g.getLong(i, 0)
    else if kind == PrimitiveType.PrimitiveTypeName.DOUBLE then g.getDouble(i, 0)
    else if kind == PrimitiveType.PrimitiveTypeName.FLOAT then g.getFloat(i, 0).toDouble
    else if kind == PrimitiveType.PrimitiveTypeName.BOOLEAN then g.getBoolean(i, 0)
    else throw IllegalStateException(s"column ${t.getName} has unsupported type $kind")

  // A Spark ARRAY<STRING> column: group (LIST) { repeated group list { element } } (or the legacy
  // two-level form with a repeated primitive).
  private def stringList(g: Group, t: Type): Vector[String] =
    val lt = t.asGroupType
    if lt.getFieldCount != 1 || !lt.getType(0).isRepetition(Type.Repetition.REPEATED) then
      throw IllegalStateException(s"column ${t.getName} is a struct, not a list")
    val repeated = lt.getType(0)
    (0 until g.getFieldRepetitionCount(0)).toVector.map { j =>
      if repeated.isPrimitive then g.getString(0, j)
      else
        val element = g.getGroup(0, j)
        if element.getFieldRepetitionCount(0) == 0 then
          throw IllegalStateException(s"null element in list column ${t.getName}")
        element.getString(0, 0)
    }

// Typed accessors of IntegrationParquet rows.
object IR:
  import IntegrationParquet.Row

  def get(r: Row, f: String): Any =
    if r.contains(f) then r(f)
    else throw IllegalStateException(s"column $f was not read (read: ${r.keys.toVector.sorted})")

  def optStr(r: Row, f: String): Option[String] =
    get(r, f) match
      case null      => None
      case s: String => Some(s)
      case other     => throw IllegalStateException(s"$f is not a string: $other")

  def str(r: Row, f: String): String =
    optStr(r, f).getOrElse(throw IllegalStateException(s"$f is null in $r"))

  def optLng(r: Row, f: String): Option[Long] =
    get(r, f) match
      case null    => None
      case l: Long => Some(l)
      case other   => throw IllegalStateException(s"$f is not an integer: $other")

  def lng(r: Row, f: String): Long =
    optLng(r, f).getOrElse(throw IllegalStateException(s"$f is null in $r"))

  def optDbl(r: Row, f: String): Option[Double] =
    get(r, f) match
      case null      => None
      case d: Double => Some(d)
      case l: Long   => Some(l.toDouble)
      case other     => throw IllegalStateException(s"$f is not a number: $other")

  def dbl(r: Row, f: String): Double =
    optDbl(r, f).getOrElse(throw IllegalStateException(s"$f is null in $r"))

  def strs(r: Row, f: String): Vector[String] =
    get(r, f) match
      case null         => Vector.empty
      case v: Vector[?] => v.map(_.toString)
      case other        => throw IllegalStateException(s"$f is not a list: $other")

// Collects every mismatch of one test (never stops at the first): a count per category and at most
// SampleLimit samples per category, reported together at the end of the test.
final class Mismatches:
  private val counts = mutable.LinkedHashMap[String, Long]()
  private val samples = mutable.LinkedHashMap[String, Vector[String]]()

  def add(category: String, sample: => String): Unit =
    val n = counts.getOrElse(category, 0L)
    counts(category) = n + 1
    if n < Mismatches.SampleLimit then
      samples(category) = samples.getOrElse(category, Vector.empty) :+ sample

  def same[A](category: String, where: => String, expected: A, got: A): Unit =
    if expected != got then add(category, s"$where: expected $expected, got $got")

  // A map from rows, recording duplicate keys (the first occurrence is kept).
  def keyed[K, V](category: String, where: String, entries: Iterable[(K, V)]): Map[K, V] =
    val m = mutable.LinkedHashMap[K, V]()
    entries.foreach { (k, v) =>
      if m.contains(k) then add(s"$category: duplicate key", s"$where $k")
      else m(k) = v
    }
    m.toMap

  def maps[K, V](category: String, where: String, want: Map[K, V], got: Map[K, V]): Unit =
    want.toVector.sortBy(_._1.toString).foreach { (k, v) =>
      val g = got.get(k)
      if g.isEmpty then add(s"$category: missing", s"$where $k: expected $v")
      else if !g.contains(v) then
        add(s"$category: differs", s"$where $k: expected $v, got ${g.get}")
    }
    got.toVector.sortBy(_._1.toString).foreach { (k, v) =>
      if !want.contains(k) then add(s"$category: unexpected", s"$where $k: got $v")
    }

  def sets[A](category: String, where: String, want: Set[A], got: Set[A]): Unit =
    want.diff(got).toVector.map(_.toString).sorted.foreach { a =>
      add(s"$category: missing", s"$where $a")
    }
    got.diff(want).toVector.map(_.toString).sorted.foreach { a =>
      add(s"$category: unexpected", s"$where $a")
    }

  // Partitions (sets of member sets); a sample names a part by its minimum member and size.
  def partitions(
      category: String,
      where: String,
      want: Set[Set[String]],
      got: Set[Set[String]]
  ): Unit =
    def show(s: Set[String]): String = s"{min ${s.min}, size ${s.size}}"
    want.diff(got).toVector.map(show).sorted.foreach { p =>
      add(s"$category: expected part not produced", s"$where $p")
    }
    got.diff(want).toVector.map(show).sorted.foreach { p =>
      add(s"$category: produced part not expected", s"$where $p")
    }

  def isEmpty: Boolean = counts.isEmpty
  def total: Long = counts.values.sum

  def summary: String =
    counts.toVector.map { (c, n) =>
      s"\n  $c: $n" + samples.getOrElse(c, Vector.empty).map("\n      " + _).mkString
    }.mkString

object Mismatches:
  val SampleLimit: Int = 10
