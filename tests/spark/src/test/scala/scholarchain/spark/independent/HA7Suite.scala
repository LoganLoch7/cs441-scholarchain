package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{col, concat, lit, map}
import org.apache.spark.sql.types.{StringType, StructField, StructType}

import scholarchain.core.enums.EdgeClass
import scholarchain.spark.{AnalysisContext, RunCollaborationAnalysis}
import scholarchain.spark.jobs.{Enrichment, SmallestK}
import scholarchain.spark.output.Tables

/** HA7 (c4) independent tests.
  *
  * (1) Bounded smallest-K representatives. graph-edge-v2 rows from `Enrichment.edgesV2` on crafted
  * triples are compared with this suite's oracle ([[ScaleOracle.representatives]]: distinct IDs in
  * code-point order, the first K), [[ScaleOracle.evidenceSet]] and the full count. The settings:
  *   - K = 1, 8, 32;
  *   - spark.sql.shuffle.partitions = 1, 7, 16 (adaptive execution off, so the counts are real;
  *     both settings are restored afterwards);
  *   - input: a SKEWED edge with 3000 evidence IDs in ONE input partition (plus 100 repeated
  *     records) next to small edges in three other partitions, duplicate evidence records inside
  *     and across partitions, and an edge whose IDs need CODE-POINT order (U+FF21 before U+1F600,
  *     the reverse of UTF-16 order).
  * The side table (one row per distinct (edge, evidence ID)) is compared too. An edge with EMPTY
  * evidence cannot be expressed by the pipeline: an affiliation edge exists only for a person
  * record whose (always present) person reference is the evidence ID. Accordingly the edge set must
  * equal the oracle's (no edge without evidence). The documented `SmallestK` contract (distinct,
  * nulls ignored, a key with only null values has no row, a null key is one key, any spread count)
  * is checked against the oracle directly.
  *
  * (2) Checksum side-file names (SPEC 4.4.1). [[ExportEvidence]] reads exactly
  * `checksumFiles[*].path`, re-hashes size, sha256 and entry count per listed file, and requires
  * the listing to equal the non-hidden files under `_checksums/`. Names are checked by its own
  * grammar implementation. Tests:
  *   - the grammar on accepted and rejected names;
  *   - the listing rule on crafted listings;
  *   - a new run lists the writer's produced `.txt` names, and no renamed `.jsonl` copy exists;
  *   - a historical-shape copy of that run (side files renamed to recorded i09-i11 style `.jsonl`
  *     names, manifest paths updated) still verifies unchanged, while a leftover unlisted copy and
  *     a missing listed file are reported.
  * All copies live in this suite's temporary directory.
  */
class HA7Suite extends IndependentSparkSuite:
  private val ShuffleKey = "spark.sql.shuffle.partitions"
  private val AdaptiveKey = "spark.sql.adaptive.enabled"
  private val PartitionCounts = Vector(1, 7, 16)
  private val Ks = Vector(1, 8, 32)

  private def withShuffle[A](n: Int)(body: => A): A =
    val settings = Vector(ShuffleKey -> n.toString, AdaptiveKey -> "false")
    val previous = settings.map((k, _) => k -> spark.conf.getOption(k))
    try
      settings.foreach((k, v) => spark.conf.set(k, v))
      body
    finally previous.foreach((k, v) => v.fold(spark.conf.unset(k))(x => spark.conf.set(k, x)))

  /** Runs `body` and unpersists exactly the RDDs it persisted (direct job calls). */
  private def released[A](body: => A): A =
    val sc = spark.sparkContext
    val before = sc.getPersistentRDDs.keySet.toSet
    try body
    finally
      sc.getPersistentRDDs.toVector
        .filterNot((id, _) => before.contains(id))
        .foreach((_, rdd) => rdd.unpersist(blocking = true))

  /** Every row of `df`, streamed partition by partition (at most ~500 rows per job). */
  private def stream(df: DataFrame): Vector[Row] =
    val n = df.count()
    val parts = math.max(1L, (n + 499L) / 500L).toInt
    df.repartition(parts).toLocalIterator().asScala.toVector

  private def context(k: Int): AnalysisContext =
    val args = Vector(
      "--ingest-run" -> "unused",
      "--derive-run" -> "unused",
      "--er-researcher-run" -> "unused",
      "--er-work-run" -> "unused",
      "--out" -> "unused",
      "--code-revision" -> "0" * 40,
      "--tree-state" -> "unknown",
      "--windows" -> "all known years=2020-2020",
      "--max-pair-expansion-team-size" -> "4",
      "--representative-work-limit" -> "2",
      "--maximum-team-representative-limit" -> "2",
      "--component-iteration-cap" -> "30",
      "--kcore-iteration-cap" -> "30",
      "--community-self-weight" -> "1.0",
      "--community-iteration-cap" -> "20",
      "--community-cycle-lookback" -> "4",
      "--path-max-depth" -> "4",
      "--path-sample-size" -> "10",
      "--path-sample-seed" -> "1",
      "--effective-diameter-percentile" -> "0.9",
      "--exact-path-max-scope-size" -> "100",
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true",
      "--edge-evidence-representative-limit" -> k.toString
    ).flatMap((key, v) => Vector(key, v))
    RunCollaborationAnalysis.parseArgs(args) match
      case Right(a) =>
        AnalysisContext(
          Fixtures.runId(7001L),
          Vector(Fixtures.runId(7002L)),
          a.params,
          10,
          4,
          a.exactPathMaxScopeSize,
          Vector.empty
        )
      case Left(errs) => fail(errs.mkString("; "))

  // ---------------------------------------------------------------- (1) crafted triples

  private val R1 = Fixtures.scId(1)
  private val R2 = Fixtures.scId(2)
  private val R3 = Fixtures.scId(3)
  private val Inst1 = "institution:ror:03bqmcz70"
  private val Inst2 = "institution:ror:05dxps055"
  private val Policy = "spark-enrichment-v1"
  private val HubSize = 3000

  private def evidence(n: Int): String = s"orcid-record:${Fixtures.orcid(n)}"

  /** IDs whose code-point order (B < U+00E9 < U+FF21 < U+1F600) differs from UTF-16 order. */
  private val UnicodeIds = Vector(
    "orcid-record:x😀",
    "orcid-record:xＡ",
    "orcid-record:xé",
    "orcid-record:xB"
  )

  private type Triple = (String, String, String)

  /** The skewed edge R1 -> Inst1 (3000 IDs in descending order, 100 repeated) plus repeats of the
    * small edges, all in ONE input partition.
    */
  private val hubTriples: Vector[Triple] =
    val hub = (HubSize to 1 by -1).toVector.map(i => (R1, Inst1, evidence(i)))
    hub ++ hub.take(100) ++ Vector((R2, Inst1, evidence(HubSize + 1)), (R3, Inst1, UnicodeIds(0)))

  private val smallTriples: Vector[Triple] =
    (HubSize + 1 to HubSize + 3).toVector.map(i => (R2, Inst1, evidence(i))) ++
      Vector((R2, Inst1, evidence(HubSize + 2)), (R1, Inst2, evidence(HubSize + 4))) ++
      UnicodeIds.map(id => (R3, Inst1, id)) ++ Vector((R3, Inst1, UnicodeIds(1)))

  /** Oracle: edge -> distinct evidence IDs. */
  private val evidenceOf: Map[(String, String), Vector[String]] =
    (hubTriples ++ smallTriples)
      .groupMap(t => (t._1, t._2))(_._3)
      .map((e, ids) => e -> ids.distinct)

  private val TripleSchema = StructType(
    Vector("fromId", "toId", "evidenceId").map(n => StructField(n, StringType))
  )

  private def frame(ts: Seq[Triple]): DataFrame =
    spark.createDataFrame(ts.map((a, b, c) => Row(a, b, c)).asJava, TripleSchema)

  /** The hub triples in ONE input partition, the small ones in three others. */
  private def input: (DataFrame, DataFrame) =
    val hub = frame(hubTriples).coalesce(1)
    (hub, hub.union(frame(smallTriples).repartition(3)))

  private def affiliation(k: Int, triples: DataFrame): (DataFrame, DataFrame) =
    Enrichment.edgesV2(
      context(k),
      triples,
      EdgeClass.AFFILIATED_WITH,
      Policy,
      map(
        lit("assertionBasis"),
        lit("ORCID_EMPLOYMENT_RECORD"),
        lit("temporalScope"),
        lit("NOT_PUBLICATION_TIME"),
        lit("label"),
        lit("ORCID-asserted employment affiliation; not an affiliation at publication time")
      ),
      concat(lit("orcid-employment:"), col("fromId"), lit("|"), col("toId")),
      Tables.AffiliatedWithT,
      Tables.AffiliatedWithEvidenceT
    )

  private def checkEdges(k: Int, edges: Vector[Row], clue: String): Unit =
    assertEquals(edges.size, evidenceOf.size, clue)
    val byTuple = edges.map(x => (R.str(x, "fromId"), R.str(x, "toId")) -> x).toMap
    assertEquals(byTuple.keySet, evidenceOf.keySet, clue)
    evidenceOf.foreach { case ((from, to), ids) =>
      val x = byTuple((from, to))
      val id = ScaleOracle.edgeIdV2("AFFILIATED_WITH", from, to, Policy, None)
      val c = s"$clue, $from -> $to"
      assertEquals(R.str(x, "edgeId"), id, c)
      assertEquals(R.lng(x, "evidenceCount"), ids.size.toLong, c)
      assertEquals(R.lng(x, "representativeLimit"), k.toLong, c)
      assertEquals(R.strs(x, "representativeEvidenceIds"), ScaleOracle.representatives(ids, k), c)
      assertEquals(R.str(x, "evidenceSetDigest"), ScaleOracle.evidenceSet(ids), c)
      assertEquals(R.str(x, "evidenceRef"), "graph-edge-evidence:" + id, c)
      val line = ExportEvidence.canonicalLine("affiliated_with", x)
      assert(line.isRight, s"$c: $line")
    }

  private def checkSide(side: DataFrame, clue: String): Unit =
    val got = stream(side.select("edgeId", "edgeType", "evidenceId")).map { x =>
      (R.str(x, "edgeId"), R.str(x, "edgeType"), R.str(x, "evidenceId"))
    }
    val want = evidenceOf.toVector.flatMap { case ((from, to), ids) =>
      val id = ScaleOracle.edgeIdV2("AFFILIATED_WITH", from, to, Policy, None)
      ids.map(ev => (id, "AFFILIATED_WITH", ev))
    }
    assertEquals(got.size, want.size, clue)
    assertEquals(got.toSet, want.toSet, clue)

  test("HA7 preconditions: skew in one input partition; code-point order differs from UTF-16") {
    val (hub, all) = input
    assertEquals(hub.rdd.getNumPartitions, 1)
    assertEquals(all.rdd.getNumPartitions, 4)
    // local values only: the closure must not capture the suite
    val (r1, inst1) = (R1, Inst1)
    val perPartition = all.rdd
      .mapPartitions { it =>
        Iterator(it.count(r => r.getString(0) == r1 && r.getString(1) == inst1))
      }
      .collect()
      .toVector
    assertEquals(perPartition.max, HubSize + 100)
    assertEquals(perPartition.sum, HubSize + 100)
    assertEquals(evidenceOf((R1, Inst1)).size, HubSize)
    assertEquals(evidenceOf((R2, Inst1)).size, 3)
    assertEquals(evidenceOf((R1, Inst2)).size, 1)
    val uni = evidenceOf((R3, Inst1))
    assertEquals(
      ScaleOracle.representatives(uni, 8),
      Vector(UnicodeIds(3), UnicodeIds(2), UnicodeIds(1), UnicodeIds(0))
    )
    assertNotEquals(uni.sorted, ScaleOracle.representatives(uni, 8))
    assertEquals(
      ScaleOracle.representatives(evidenceOf((R1, Inst1)), 1),
      Vector(evidence(1))
    )
  }

  test("HA7 graph-edge-v2 representatives = oracle for K 1, 8, 32 and 1, 7, 16 partitions") {
    val before = (spark.conf.getOption(ShuffleKey), spark.conf.getOption(AdaptiveKey))
    PartitionCounts.foreach { n =>
      withShuffle(n) {
        released {
          val (_, all) = input
          Ks.foreach { k =>
            val (edges, side) = affiliation(k, all)
            checkEdges(k, edges.collect().toVector, s"partitions $n, K $k")
            if k == 8 then checkSide(side, s"partitions $n")
          }
        }
      }
    }
    assertEquals((spark.conf.getOption(ShuffleKey), spark.conf.getOption(AdaptiveKey)), before)
  }

  test("HA7 SmallestK contract: distinct, nulls ignored, null key, skewed key, any spread count") {
    val hubValues = (2000 to 1 by -1).toVector.map(i => Some(f"v$i%05d"))
    val pairs: Vector[(Option[String], Option[String])] =
      hubValues.map(v => Some("k-hub") -> v) ++ hubValues.take(50).map(v => Some("k-hub") -> v) ++
        Vector(Some("k-hub") -> None) ++
        Vector("s3", "s1", "s2", "s1").map(v => Some("k-small") -> Some(v)) ++
        Vector(Some("k-nulls") -> None, Some("k-nulls") -> None) ++
        Vector(Option.empty[String] -> Some("n2"), Option.empty[String] -> Some("n1")) ++
        UnicodeIds.map(v => Some("k-uni") -> Some(v))
    val schema = StructType(Vector("key", "value").map(n => StructField(n, StringType)))
    val df = spark
      .createDataFrame(pairs.map((k, v) => Row(k.orNull, v.orNull)).asJava, schema)
      .coalesce(1)
    released {
      Vector(Some(1), Some(7), Some(16), None).foreach { p =>
        Ks.foreach { k =>
          val got = SmallestK
            .of(df, "key", "value", k, "out", partitions = p)
            .collect()
            .toVector
            .map(r => Option(r.getString(0)) -> r.getSeq[String](1).toVector)
          assertEquals(got.map(_._1).distinct.size, got.size, s"a key twice (p $p, K $k)")
          val want = pairs
            .groupMap(_._1)(_._2)
            .toVector
            .flatMap { (key, vs) =>
              val d = vs.flatten.distinct.sorted(using ScaleOracle.CodePointOrdering).take(k)
              Option.when(d.nonEmpty)(key -> d)
            }
            .toMap
          assertEquals(got.toMap, want, s"spread $p, K $k")
          assert(!want.contains(Some("k-nulls")))
        }
      }
    }
  }

  // ---------------------------------------------------------------- (2) checksum side-file names

  test("HA7 checksum name grammar (own SPEC 4.4.1 implementation): accepted, rejected") {
    val uuid = "3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab"
    val accepted = Vector(
      "_checksums/part-00000.jsonl",
      s"_checksums/part-00000-$uuid-c000.jsonl",
      s"_checksums/part-00000-$uuid-c000.txt",
      "_checksums/part-00000",
      "_checksums/" + "a" * 255
    )
    accepted.foreach(n => assertEquals(ExportEvidence.checksumNameError(n), None, n))
    val rejected = Vector(
      "",
      "/_checksums/part-0.txt",
      "_checksums/../part-0.txt",
      "_checksums//part-0.txt",
      "_checksums/./part-0.txt",
      "_checksums/",
      "_checksums/sub/part-0.txt",
      "_Checksums/part-0.txt",
      "checksums/part-0.txt",
      "part-0.txt",
      "_checksums/_SUCCESS",
      "_checksums/.part-0.txt.crc",
      "_checksums/part\\0.txt",
      "_checksums/part 0.txt",
      "_checksums/part:0.txt",
      "_checksums/part\u00010.txt",
      "_checksums/part-é.txt",
      "_checksums/part-\uD800.txt",
      "_checksums/" + "a" * 256
    )
    rejected.foreach(n => assert(ExportEvidence.checksumNameError(n).nonEmpty, s"accepted: '$n'"))
  }

  test("HA7 checksum listing rule: hidden ignored; missing, unlisted and duplicates reported") {
    val txt = "_checksums/part-00000-a-c000.txt"
    val jsonl = "_checksums/part-00000-a-c000.jsonl"
    val hidden = Vector(
      "_checksums/_SUCCESS",
      "_checksums/.part-00000-a-c000.txt.crc",
      "_checksums/_temporary/0/part-9.txt"
    )
    assertEquals(ExportEvidence.listingProblems(Vector(txt), txt +: hidden), Vector.empty)
    assertEquals(
      ExportEvidence.listingProblems(Vector(txt), Vector(txt, jsonl)),
      Vector(s"$jsonl: present under _checksums but unlisted")
    )
    assertEquals(
      ExportEvidence.listingProblems(Vector(txt), Vector("_checksums/sub/x.txt", txt)),
      Vector("_checksums/sub/x.txt: present under _checksums but unlisted")
    )
    // a renamed-only directory: the listed name is missing, the produced one unlisted
    assertEquals(
      ExportEvidence.listingProblems(Vector(jsonl), Vector(txt)),
      Vector(s"$jsonl: listed but missing", s"$txt: present under _checksums but unlisted")
    )
    assertEquals(
      ExportEvidence.listingProblems(Vector(txt, txt), Vector(txt)),
      Vector(s"$txt: listed twice")
    )
  }

  private lazy val fiRun: RunOutput =
    runAnalysis(FI.fixture, FI.params, "ha7-fi", Fixtures.runId(7101L))

  test("HA7 new run: checksumFiles lists the produced .txt names; no renamed .jsonl copy") {
    val run = fiRun
    val listed = ExportEvidence.listedChecksumFiles(run.out)
    assert(listed.nonEmpty, "no checksum file listed")
    listed.foreach { l =>
      assertEquals(ExportEvidence.checksumNameError(l), None, l)
      assert(l.endsWith(".txt"), s"$l is not the text writer's produced name")
    }
    val all = ExportEvidence.checksumDirFiles(ExportEvidence.runRoot(run))
    assertEquals(ExportEvidence.listingProblems(listed, all), Vector.empty)
    assertEquals(all.filter(_.contains(".jsonl")), Vector.empty, "a renamed .jsonl copy exists")
    assertEquals(ExportEvidence.fileProblems(run), Vector.empty)
    assertEquals(
      ExportEvidence.checksumRows(run).size.toLong,
      run.exportManifest("checksumEntryCount").num.toLong
    )
  }

  private def copyTree(src: Path, dst: Path): Unit =
    val walk = Files.walk(src)
    try
      walk.iterator().asScala.toVector.foreach { p =>
        val target = dst.resolve(src.relativize(p).toString)
        if Files.isDirectory(p) then Files.createDirectories(target)
        else Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES)
      }
    finally walk.close()

  test("HA7 historical shape: recorded-style .jsonl names verify unchanged; drift is reported") {
    val run = fiRun
    val copyOut = tmpRoot.resolve("ha7-historical-copy")
    copyTree(run.out, copyOut)
    val hist = RunOutput(spark, copyOut, run.runId, run.exitCode)
    val root = ExportEvidence.runRoot(hist)
    val listed = ExportEvidence.listedChecksumFiles(copyOut)
    val renamed = listed.map(l => l -> (l.stripSuffix(".txt") + ".jsonl")).toMap
    renamed.foreach((a, b) => Files.move(root.resolve(a), root.resolve(b)))
    val manifestFile = copyOut.resolve("export-manifest.json")
    val m = ujson.read(Files.readString(manifestFile, UTF_8))
    m("checksumFiles").arr.foreach(r => r("path") = ujson.Str(renamed(r("path").str)))
    Files.writeString(manifestFile, ujson.write(m) + "\n", UTF_8)
    val historical = ExportEvidence.listedChecksumFiles(copyOut)
    assertEquals(historical, listed.map(renamed))
    historical.foreach(h => assertEquals(ExportEvidence.checksumNameError(h), None, h))
    assertEquals(ExportEvidence.fileProblems(hist), Vector.empty)
    // a leftover copy under the produced (now unlisted) name is reported, nothing else
    val first = listed.head
    Files.copy(root.resolve(renamed(first)), root.resolve(first))
    assertEquals(
      ExportEvidence.fileProblems(hist),
      Vector(s"$first: present under _checksums but unlisted")
    )
    Files.delete(root.resolve(first))
    // a missing listed file is reported (moved to a hidden name, so it is not "unlisted")
    Files.move(root.resolve(renamed(first)), root.resolve("_checksums/_moved-away"))
    val problems = ExportEvidence.fileProblems(hist)
    assert(problems.contains(s"${renamed(first)}: listed but missing"), problems.mkString("; "))
  }
