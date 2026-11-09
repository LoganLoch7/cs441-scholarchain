package scholarchain.hadoop.io

import org.apache.hadoop.io.{DataOutputBuffer, Text}

class GroupedKeysSuite extends munit.FunSuite:

  // Golden values computed independently (Python hashlib): first 4 SHA-256 bytes, big-endian,
  // & 0x7fffffff, modulo n.
  test("partition = SHA-256 of the group key, golden values"):
    assertEquals(StableHashPartitioner.partitionOf("dblp:conf/kdd/00010PK23", 2), 1)
    assertEquals(StableHashPartitioner.partitionOf("dblp:conf/kdd/00010PK23", 7), 5)
    assertEquals(StableHashPartitioner.partitionOf("dblp:journals/synth/Alpha24", 2), 1)
    assertEquals(StableHashPartitioner.partitionOf("dblp:journals/synth/Alpha24", 7), 2)
    assertEquals(StableHashPartitioner.partitionOf("conf/kdd/00010PK23", 2), 0)
    assertEquals(StableHashPartitioner.partitionOf("conf/kdd/00010PK23", 7), 6)
    assertEquals(StableHashPartitioner.partitionOf("a", 7), 0)
    assertEquals(StableHashPartitioner.partitionOf("b", 7), 4)

  test("the partitioner uses only the logical group key, never the whole composite key"):
    val group = "dblp:conf/kdd/00010PK23"
    (2 to 9).foreach { n =>
      val expected = StableHashPartitioner.partitionOf(group, n)
      Vector(
        GroupedKey(group, "x"),
        GroupedKey(group, "0", "00000001"),
        GroupedKey(group, "zz", "9")
      )
        .foreach { k =>
          assertEquals(
            new StableHashPartitioner().getPartition(new Text(k), new Text(""), n),
            expected
          )
        }
    }

  private def serialized(s: String): Array[Byte] =
    val out = new DataOutputBuffer()
    new Text(s).write(out)
    java.util.Arrays.copyOf(out.getData, out.getLength)

  private def rawCompare(a: String, b: String): Int =
    val x = serialized(a)
    val y = serialized(b)
    new GroupPrefixComparator().compare(x, 0, x.length, y, 0, y.length)

  test("the grouping comparator compares exactly the group keys the partitioner hashes"):
    assertEquals(rawCompare(GroupedKey("g", "1"), GroupedKey("g", "2")), 0)
    assertEquals(rawCompare(GroupedKey("g", "1"), "g"), 0)
    assert(rawCompare(GroupedKey("ab", "z"), GroupedKey("abc", "a")) < 0)
    assert(rawCompare(GroupedKey("b", "a"), GroupedKey("a", "z")) > 0)
    assertEquals(
      new GroupPrefixComparator().compare(new Text(GroupedKey("g", "1")), new Text("g")),
      0
    )

  test("full-key byte order sorts by group first, then by the parts"):
    val keys = Vector(GroupedKey("abc", "a"), GroupedKey("ab", "z"), GroupedKey("ab", "a"))
    val sorted = keys.sortWith((a, b) => new Text(a).compareTo(new Text(b)) < 0)
    assertEquals(
      sorted,
      Vector(GroupedKey("ab", "a"), GroupedKey("ab", "z"), GroupedKey("abc", "a"))
    )

  test("keys with NUL are refused; padding keeps numeric order"):
    intercept[IllegalArgumentException](GroupedKey("a\u0000b"))
    intercept[IllegalArgumentException](GroupedKey("a", "x\u0000"))
    assertEquals(GroupedKey.padded(42L, 6), "000042")
    intercept[IllegalArgumentException](GroupedKey.padded(1234567L, 6))
    assertEquals(GroupedKey.group(GroupedKey("g", "p", "q")), "g")
    assertEquals(GroupedKey.parts(GroupedKey("g", "p", "q")), Vector("p", "q"))
