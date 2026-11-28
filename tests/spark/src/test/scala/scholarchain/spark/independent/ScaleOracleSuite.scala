package scholarchain.spark.independent

/** The independent oracle ([[ScaleOracle]]) against the PINNED golden vectors of SPEC-P6-SCALE-V2
  * (1.6, 4.2, 5.1, 5.3; computed there by an independent Python reference), and its two
  * label-propagation formulations against each other. Pure: no Spark session, no core or Spark
  * implementation under test is called.
  */
class ScaleOracleSuite extends munit.FunSuite:
  import ScaleOracle.*

  private val a = """{"k":"a"}"""
  private val b = """{"k":"b"}"""
  private val x = """{"k":"c5986"}"""

  test("V1 line hashes and buckets equal the pinned vectors (1.6)") {
    val ha = "37f671c3caedaf20c6237ef71194897a67a4662bbd0de623257f36f967c27add"
    val hb = "11cc16059f4c2c194ce45bf6d65c3085b075a75332f8b1ff1db7f76e82d6a95d"
    val hx = "37fbc9ac6d1e08dd72dfaae7000c5de344288a69999ac680feb1ffad9125274e"
    assertEquals(Vector(lineHash(a), lineHash(b), lineHash(x)), Vector(ha, hb, hx))
    assertEquals(Vector(bucketOf(ha), bucketOf(hb), bucketOf(hx)), Vector(895, 284, 895))
    // the bit form of step 2 gives the same bucket
    val d = java.util.HexFormat.of().parseHex(ha)
    assertEquals(((d(0) & 0xff) << 4) | ((d(1) & 0xff) >>> 4), 895)
    // bucket 895 of [a, a]: digest(bucket domain, B, b, h, m, k, M)
    assertEquals(
      digest("logical-content-v2-bucket", "4096", "895", ha, "2", "1", "2"),
      "9db0d1940a4673d9ea3daea5ad8c75cd79b7cd58d970c5d65f9a4672a43e5cb9"
    )
  }

  test("V1 logical-content-v2 table digests equal the pinned vectors; v1 differs (1.6)") {
    val pinned = Vector(
      Vector() -> "11b1d06659025123565d7d04012ca1ae6fe25a663c153c637baafda14b836b98",
      Vector(a) -> "4726e103b257b515b404b2e225f44e13659ec1e948316035f677db48230198c7",
      Vector(a, b) -> "acbda5c20e1da531f897205ff328c47e955a655e36ddebbc74167bf43b0a022a",
      Vector(b, a) -> "acbda5c20e1da531f897205ff328c47e955a655e36ddebbc74167bf43b0a022a",
      Vector(a, a) -> "c34200c3e469d3e228c1737753f2519f5b381e0d2061e31cd47ccdf78b840495",
      Vector(a, a, a) -> "2c4cc78be3c613a7fedc1dbb147beeed3a4be73707ba035a104c55c6512ce9a1",
      Vector(a, a, b) -> "31fd9eaa16b58feeaeee051840d402667942af4908f8065eca7a9bea391d020b",
      Vector(a, x) -> "e2a4c76e614de70b55294cb46ff5462b107c60a8bdb1cc53dc9202b1d84809df"
    )
    pinned.foreach((lines, want) => assertEquals(logicalContentV2(lines), "sha256:" + want, lines))
    val v1 = Vector(
      Vector() -> "65542b91e26608d8849fddeff2b39090a8769e39eccfe6b7d01bd9c624448844",
      Vector(a) -> "a8eb92d6d840c1123a068ca5481459e995d3d133d35c1fe1452409c275d9231d",
      Vector(a, b) -> "6b1da6b43783b8bba465b09d59fc69ceba89852f2b4966b7428ac162abac31e3",
      Vector(a, a) -> "08a7df68a4e645a08919a3eb28b5937ee70f541797ed0ab26b5e3c74d7936b39",
      Vector(a, x) -> "c50506093ab2f45239d4d8d41ef43ece98021be76ec29500b493aadcba1c6a40"
    )
    v1.foreach { (lines, want) =>
      assertEquals(logicalContentV1(lines), "sha256:" + want, lines)
      assertNotEquals(logicalContentV1(lines), logicalContentV2(lines))
    }
    // the empty table is exactly digest("logical-content-v2", "4096", "0", "0")
    assertEquals(logicalContentV2(Vector()), "sha256:" + digest(LogicalContentV2, "4096", "0", "0"))
  }

  test("V1 order independence, duplicate sensitivity, aggregation of identical lines") {
    val lines = Vector(a, b, x, a, """{"k":"d"}""", b)
    val base = logicalContentV2(lines)
    lines.permutations.take(120).foreach(p => assertEquals(logicalContentV2(p), base))
    assertNotEquals(logicalContentV2(lines :+ a), base)
    assertNotEquals(logicalContentV2(lines.tail), base)
    val counts = lines.map(lineHash).groupMapReduce(identity)(_ => 1L)(_ + _)
    assertEquals(logicalContentV2FromHashCounts(counts), base)
    // 10^5 copies of one line are one (h, m) pair; [h1:2] differs from [h1:1, h2:1] in one bucket
    val many = logicalContentV2FromHashCounts(Map(lineHash(a) -> 100000L))
    assertEquals(many, logicalContentV2(Vector.fill(100000)(a)))
    val h1 = "abc" + "0" * 61
    val h2 = "abc" + "1" * 61
    assertNotEquals(
      bucketedCounts(LogicalContentV2, Map(h1 -> 2L)),
      bucketedCounts(LogicalContentV2, Map(h1 -> 1L, h2 -> 1L))
    )
  }

  test("V1 run-independent line: runId removed; an embedded run ID is rejected") {
    val run = "run-00000000-0000-4000-8000-000000000001"
    val line = s"""{"schemaVersion":"t-v1","x":1,"provenance":{"step":"s","runId":"$run"}}"""
    assertEquals(
      runIndependentLine(line),
      Right("""{"schemaVersion":"t-v1","x":1,"provenance":{"step":"s"}}""")
    )
    val embedded = s"""{"x":"00000000-0000-4000-8000-000000000001","provenance":{"runId":"$run"}}"""
    assert(runIndependentLine(embedded).isLeft)
    assert(runIndependentLine("""{"x":1}""").isLeft)
    assert(runIndependentLine("""{"provenance":{"runId":1}}""").isLeft)
  }

  test("V4 file-set-sha256-v1 equals the pinned vectors; order free; tamper and duplicates") {
    val e1 = FileEntry(
      "t/part-00000.zstd.parquet",
      0L,
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    )
    val e2 = FileEntry(
      "t/part-00001.zstd.parquet",
      3L,
      "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    )
    val prefix = "file-set-sha256-v1:"
    assertEquals(
      fileSet(Vector()),
      prefix + "49f271f67745d02b2ba766e0f5dfaa1275765177e4d80c4d49f26f4bfa630fcc"
    )
    assertEquals(
      fileSet(Vector(e1)),
      prefix + "d16f04f73e1d08f990bb7b59e154a61b2a14f46f32231eba8baaaf8b3897906c"
    )
    val both = prefix + "45950bf6117985f5459e700c08e24623b370ea6dcd5675abe4488812599f0984"
    assertEquals(fileSet(Vector(e1, e2)), both)
    assertEquals(fileSet(Vector(e2, e1)), both)
    // the empty-file SHA-256 and "abc" are what the vectors claim
    assertEquals(sha256Hex(Array.emptyByteArray), e1.sha256)
    assertEquals(sha256Hex("abc".getBytes("UTF-8")), e2.sha256)
    assertNotEquals(fileSet(Vector(e1, e2.copy(size = 4L))), both)
    assertNotEquals(fileSet(Vector(e1, e2.copy(path = "t/part-00002.zstd.parquet"))), both)
    assertNotEquals(fileSet(Vector(e1, e2.copy(sha256 = "c" + e2.sha256.tail))), both)
    intercept[IllegalArgumentException](fileSet(Vector(e1, e1)))
  }

  test("V5 graph-edge-v2 IDs and evidence-set digests equal the pinned vectors") {
    assertEquals(
      edgeIdV2(
        "AFFILIATED_WITH",
        "orcid:0000-0002-1825-0097",
        "institution:ror:05dxps055",
        "enrichment-v1",
        None
      ),
      "edge:v2:3a36a73cd3021ea86eb3030add093f8c024d5de49e16faf8c71174829a6c449a"
    )
    assertEquals(
      edgeIdV2(
        "COAUTHORED_WITH",
        "orcid:0000-0002-1825-0097",
        "orcid:0000-0003-1415-9269",
        "p-v1",
        Some("window:valid-year-inclusive-v1:2015-2026")
      ),
      "edge:v2:2e03837d02baf80c39e9d35bbb8c2b5def5b015121399cb4d25f2856ae283cbe"
    )
    assertEquals(
      evidenceSet(Vector("orcid-person:p1")),
      "sha256:bce5fba838d20514166e73d6703d869e1b9a3bab263e66de14712a10b9b564a3"
    )
    assertEquals(
      evidenceSet(Vector("orcid-person:p2", "orcid-person:p1")),
      "sha256:9d5fe6feb41d2c91652ec8a4b4db7c75192f95407762a90f9e75a22cdef4e106"
    )
    // a directed edge reversed is another identity; the window and policy enter the ID
    val base = edgeIdV2("AFFILIATED_WITH", "x:1", "y:2", "p-v1", None)
    assertNotEquals(base, edgeIdV2("AFFILIATED_WITH", "y:2", "x:1", "p-v1", None))
    assertNotEquals(base, edgeIdV2("AFFILIATED_WITH", "x:1", "y:2", "p-v2", None))
    val windowed = Some("window:valid-year-inclusive-v1:2020-2020")
    assertNotEquals(base, edgeIdV2("AFFILIATED_WITH", "x:1", "y:2", "p-v1", windowed))
    assertEquals(representatives(Vector("c", "a", "b", "a"), 2), Vector("a", "b"))
  }

  // ---------------------------------------------------------------- LPA

  private def graph(n: Int, edges: Seq[(Int, Int, Long)]): Oracle.OGraph =
    def id(i: Int) = Fixtures.scId(i)
    Oracle.OGraph.of((1 to n).map(id), edges.map((u, v, w) => (id(u), id(v), w)))

  private val k2 = graph(2, Vector((1, 2, 1L)))
  private val triangle = graph(3, Vector((1, 2, 1L), (1, 3, 1L), (2, 3, 1L)))
  private val star = graph(6, (2 to 6).map(l => (1, l, 1L)))

  test("L2 period-2 oscillation: L=1 never detects a cycle (CAP), L=2 detects it at 2") {
    (1 to 6).foreach { cap =>
      val l1 = lpaExact(k2, 0.0, cap, 1)
      assertEquals((l1.status, l1.iterations), ("CAP_REACHED", cap))
      assert(l1.mismatches.forall(_.size == 1))
    }
    val l2 = lpaExact(k2, 0.0, 10, 2)
    assertEquals((l2.status, l2.iterations), ("CYCLE_DETECTED", 2))
    assertEquals(l2.mismatches, Vector(Vector(2L), Vector(2L, 0L)))
  }

  test("L2 precedence: CONVERGED and CYCLE_DETECTED at the cap are reported as such") {
    // triangle, self weight 0: (b,a,a) -> (a,a,a) -> fixed point at update 3
    val t = lpaExact(triangle, 0.0, 3, 2)
    assertEquals((t.status, t.iterations), ("CONVERGED", 3))
    assertEquals(t.mismatches.last.head, 0L)
    // the 5-leaf star, self weight 0: A3 == A1 -> cycle at update 3 == cap
    val s = lpaExact(star, 0.0, 3, 2)
    assertEquals((s.status, s.iterations), ("CYCLE_DETECTED", 3))
    assertEquals(lpaExact(star, 0.0, 3, 1).status, "CAP_REACHED")
    assertEquals(lpaExact(triangle, 0.0, 2, 2).status, "CAP_REACHED")
  }

  test("L2 the exact formulation equals the history formulation on seeded random graphs") {
    val rnd = java.util.Random(20261113L)
    (1 to 120).foreach { round =>
      val n = 2 + rnd.nextInt(14)
      val es = for
        u <- 1 to n
        v <- (u + 1) to n
        if rnd.nextInt(100) < 30
      yield (u, v, 1L + rnd.nextInt(3))
      val g = graph(n, es)
      val sw = Vector(0.0, 0.5, 1.0, 2.0)(rnd.nextInt(4))
      val cap = 1 + rnd.nextInt(8)
      val lookback = 1 + rnd.nextInt(4)
      val exact = lpaExact(g, sw, cap, lookback)
      val hist = Oracle.labelPropagation(g, sw, cap, lookback)
      assertEquals(
        (exact.status, exact.iterations, exact.labels),
        (hist.status, hist.iterations, hist.labels),
        s"round $round n=$n sw=$sw cap=$cap L=$lookback"
      )
      if lookback == 1 then assertNotEquals(exact.status, "CYCLE_DETECTED")
    }
  }

  test("K bucket peeling equals the reference peeling; a 300-leaf hub star has coreness 1") {
    val rnd = java.util.Random(7L)
    (1 to 40).foreach { _ =>
      val n = 1 + rnd.nextInt(25)
      val es = for
        u <- 1 to n
        v <- (u + 1) to n
        if rnd.nextInt(100) < 25
      yield (u, v, 1L)
      val g = graph(n, es)
      assertEquals(coreness(g), Oracle.coreness(g))
    }
    val hub = graph(301, (2 to 301).map(l => (1, l, 1L)))
    assertEquals(coreness(hub).values.toSet, Set(1))
  }

  // ---------------------------------------------------------------- integrity v2

  private def v(cause: String, scope: Option[String], subject: Option[String], n: Long, d: String) =
    Violation(Causes(cause).code, cause, None, scope, subject, n, d)

  test("I3 registry: 21 causes, grammar, every code covered; presence rules checked") {
    assertEquals(Causes.size, 21)
    val grammar = "[a-z][a-z0-9]*(-[a-z0-9]+)*(\\.[a-z][a-z0-9]*(-[a-z0-9]+)*)+".r
    Causes.keys.foreach(c => assert(grammar.matches(c) && c.length <= 64, c))
    assertEquals(
      Causes.values.map(_.code).toSet,
      Set(
        "UNEXPLAINED_PAIR_DIFFERENCE",
        "DANGLING_ENDPOINT",
        "CONFLICTING_DUPLICATE_WORK_LINE",
        "MENTION_IN_MULTIPLE_RESEARCHERS",
        "MALFORMED_REFERENCE",
        "METRIC_INVARIANT_VIOLATED",
        "UNCONVERGED_OUTPUT",
        "COMMUNITY_UNCONVERGED",
        "EXPANSION_CAP_INCOMPLETE",
        "WINDOW_POPULATION_MISMATCH"
      )
    )
    val ok = v("canonical.dangling-member", None, Some("r"), 1L, "d")
    assertEquals(registryProblems(ok), Vector.empty)
    assertEquals(registryProblems(ok.copy(scope = Some("t.c"))).size, 1)
    assertEquals(registryProblems(ok.copy(code = "MALFORMED_REFERENCE")).size, 1)
  }

  test("I3 oracle aggregation: identical complete keys merge (sum, smallest detail) only") {
    // tested at the ORACLE level: the pipeline aggregates inside Spark (see ScaleV2Suite note)
    val w = Some("dblp:conf/x/W1")
    val rows = Vector(
      v("reconciliation.only-in-candidates", None, w, 2L, "b"),
      v("reconciliation.only-in-candidates", None, w, 3L, "a"),
      v("reconciliation.unexplained-repeat", None, w, 1L, "r"),
      v("invariants.dangling-reference", Some("t_a.x"), Some("s"), 1L, "x"),
      v("invariants.dangling-reference", Some("t_b.y"), Some("s"), 4L, "y"),
      v("canonical.dangling-member", None, Some("s"), 1L, "m")
    )
    val merged = aggregate(rows)
    assertEquals(merged.size, 5)
    assertEquals(
      merged.find(_.cause == "reconciliation.only-in-candidates").map(m => (m.count, m.detail)),
      Some((5L, "a"))
    )
    // commutative and associative over every order
    rows.permutations.foreach(p => assertEquals(aggregate(p), merged))
    assertEquals(
      byCause(merged),
      Vector(
        ("DANGLING_ENDPOINT", "canonical.dangling-member", 1L, 1L),
        ("DANGLING_ENDPOINT", "invariants.dangling-reference", 2L, 5L),
        ("UNEXPLAINED_PAIR_DIFFERENCE", "reconciliation.only-in-candidates", 1L, 5L),
        ("UNEXPLAINED_PAIR_DIFFERENCE", "reconciliation.unexplained-repeat", 1L, 1L)
      )
    )
    intercept[ArithmeticException](
      aggregate(
        Vector(
          v("canonical.dangling-member", None, Some("s"), Long.MaxValue, "m"),
          v("canonical.dangling-member", None, Some("s"), 1L, "m")
        )
      )
    )
  }
