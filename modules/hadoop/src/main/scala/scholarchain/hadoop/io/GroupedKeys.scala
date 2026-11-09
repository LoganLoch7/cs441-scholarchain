package scholarchain.hadoop.io

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import org.apache.hadoop.io.{Text, WritableComparable, WritableComparator, WritableUtils}
import org.apache.hadoop.mapreduce.Partitioner

/** Composite shuffle keys for secondary sort: `group NUL part1 NUL part2 ...`.
  *
  * The LOGICAL GROUP KEY is the text before the first NUL (the whole key when there is none). The
  * partitioner ([[StableHashPartitioner]]) and the grouping comparator ([[GroupPrefixComparator]])
  * both use exactly that group key and nothing else; the sort comparator is Hadoop's default Text
  * byte order over the whole key. Because NUL (0x00) is the smallest byte, byte order of composite
  * keys orders first by group, then by the parts. Stable IDs never contain NUL (core IdGrammar
  * forbids control characters); callers reject any group or part that does.
  */
object GroupedKey:
  val Separator: Char = '\u0000'

  def apply(group: String, parts: String*): String =
    require(group.indexOf(Separator) < 0, "group key contains NUL")
    parts.foreach(p => require(p.indexOf(Separator) < 0, "key part contains NUL"))
    (group +: parts).mkString(Separator.toString)

  def group(key: String): String =
    val i = key.indexOf(Separator)
    if i < 0 then key else key.substring(0, i)

  def parts(key: String): Vector[String] = key.split(Separator).toVector.drop(1)

  def hasNul(s: String): Boolean = s.indexOf(Separator) >= 0

  /** Length of the group prefix of `len` UTF-8 bytes starting at `off`. */
  def groupLength(bytes: Array[Byte], off: Int, len: Int): Int =
    var i = 0
    while i < len && bytes(off + i) != 0 do i += 1
    i

  /** Zero-padded decimal, so that byte order equals numeric order for non-negative values. */
  def padded(n: Long, width: Int): String =
    require(n >= 0, "padded numbers must be non-negative")
    val s = n.toString
    require(s.length <= width, s"$n does not fit in $width digits")
    "0" * (width - s.length) + s

/** Partitions by SHA-256 of the logical group key (never the whole composite key): the first four
  * digest bytes as a big-endian int, sign bit cleared, modulo the number of partitions. The result
  * depends only on the group key's UTF-8 bytes and the partition count; it never uses
  * `Object.hashCode`.
  */
class StableHashPartitioner extends Partitioner[Text, Text]:
  override def getPartition(key: Text, value: Text, numPartitions: Int): Int =
    StableHashPartitioner.partitionOfBytes(key.getBytes, key.getLength, numPartitions)

object StableHashPartitioner:
  def partitionOfBytes(bytes: Array[Byte], length: Int, numPartitions: Int): Int =
    require(numPartitions > 0, "numPartitions must be positive")
    val g = GroupedKey.groupLength(bytes, 0, length)
    val md = MessageDigest.getInstance("SHA-256")
    md.update(bytes, 0, g)
    val d = md.digest()
    val h = ((d(0) & 0xff) << 24) | ((d(1) & 0xff) << 16) | ((d(2) & 0xff) << 8) | (d(3) & 0xff)
    (h & Int.MaxValue) % numPartitions

  /** Partition of a key given as a string (its group prefix is used). */
  def partitionOf(key: String, numPartitions: Int): Int =
    val b = key.getBytes(UTF_8)
    partitionOfBytes(b, b.length, numPartitions)

/** Grouping comparator: compares only the logical group keys of two serialized Text keys. */
class GroupPrefixComparator extends WritableComparator(classOf[Text], false):
  override def compare(
      b1: Array[Byte],
      s1: Int,
      l1: Int,
      b2: Array[Byte],
      s2: Int,
      l2: Int
  ): Int =
    val n1 = WritableUtils.decodeVIntSize(b1(s1))
    val n2 = WritableUtils.decodeVIntSize(b2(s2))
    val g1 = GroupedKey.groupLength(b1, s1 + n1, l1 - n1)
    val g2 = GroupedKey.groupLength(b2, s2 + n2, l2 - n2)
    WritableComparator.compareBytes(b1, s1 + n1, g1, b2, s2 + n2, g2)

  override def compare(a: WritableComparable[?], b: WritableComparable[?]): Int =
    (a, b) match
      case (x: Text, y: Text) =>
        val g1 = GroupedKey.groupLength(x.getBytes, 0, x.getLength)
        val g2 = GroupedKey.groupLength(y.getBytes, 0, y.getLength)
        WritableComparator.compareBytes(x.getBytes, 0, g1, y.getBytes, 0, g2)
      case _ => throw new IllegalArgumentException("GroupPrefixComparator compares Text keys only")
