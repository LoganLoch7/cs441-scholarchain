package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.spark.sql.functions.col

import scholarchain.core.enums.CommunityStatus
import scholarchain.core.id.{CommunityId, ResearcherId}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{ExportManifestV2, LabelPropagation, LabelPropagationAlgorithm}
import scholarchain.core.model.{LabelPropagationParameters, SparkRunParameters}
import scholarchain.core.provenance.RunManifest
import scholarchain.spark.output.{Export, Tables}

/** `--community-algorithm` end to end through the real entry point (the AqeOffEndToEndSuite
  * pattern, same E2E fixture and arguments):
  *   - no flag == explicit `label-propagation-v1`: equal logical rows of every table, equal stage
  *     counters, equal run-manifest parameters without `spark.community.algorithm`, conventions
  *     == Export.Conventions whose element 4 is the pinned pre-v2 literal;
  *   - `label-propagation-v2`: the manifest key, conventions of the same length with only element
  *     4 replaced, v2 CommunityIds disjoint from the v1 ones, unchanged membership and bridge row
  *     counts, every table outside the SPEC-P6-LPA-V2 community set unchanged, communities equal
  *     to the core v2 oracle run on the exported graph, and AQE on == AQE off;
  *   - an unknown value is a usage error (exit 2).
  */
class CommunitiesV2EndToEndSuite extends SparkSuite:
  private def spark = TestSpark.spark
  private val AdaptiveKey = "spark.sql.adaptive.enabled"
  private val BroadcastKey = RunCollaborationAnalysis.AutoBroadcastKey
  private val RunIdArg = "run-66666666-6666-4666-8666-666666666666"
  private val AlgorithmKey = SparkRunParameters.Keys.CommunityAlgorithm
  private val V2 = LabelPropagationAlgorithm.V2.version

  private def withSettings[A](settings: (String, String)*)(body: => A): A =
    val previous = settings.map((k, _) => k -> spark.conf.getOption(k))
    try
      settings.foreach((k, v) => spark.conf.set(k, v))
      body
    finally previous.foreach((k, v) => v.fold(spark.conf.unset(k))(x => spark.conf.set(k, x)))

  private def args(inputs: Map[String, Path], out: Path, extra: Vector[String]): Vector[String] =
    val pairs = TestSpark.newDir("lpa2-pairs-").resolve("pairs.txt")
    Files.writeString(pairs, s"# synthetic\n${F1.R(4)} ${F1.R(7)}\n", UTF_8)
    Vector(
      "--ingest-run" -> inputs("ingest").toString,
      "--derive-run" -> inputs("derive").toString,
      "--er-researcher-run" -> inputs("erResearcher").toString,
      "--er-work-run" -> inputs("erWork").toString,
      "--out" -> out.toString,
      "--code-revision" -> "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60",
      "--tree-state" -> "dirty",
      "--windows" -> "all known years=2020-2021;2020=2020-2020;2021=2021-2021",
      "--max-pair-expansion-team-size" -> "10",
      "--representative-work-limit" -> "1",
      "--maximum-team-representative-limit" -> "2",
      "--component-iteration-cap" -> "10",
      "--kcore-iteration-cap" -> "10",
      "--community-self-weight" -> "1.0",
      "--community-iteration-cap" -> "10",
      "--community-cycle-lookback" -> "2",
      "--path-max-depth" -> "3",
      "--path-sample-size" -> "2",
      "--path-sample-seed" -> "7",
      "--effective-diameter-percentile" -> "0.9",
      "--exact-path-max-scope-size" -> "8",
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true",
      "--path-pairs" -> pairs.toString,
      "--checkpoint-dir" -> TestSpark.newDir("lpa2-ckpt-").toString,
      "--master" -> "local[2]",
      "--run-id" -> RunIdArg,
      "--created-at" -> "2026-11-19T00:00:00Z"
    ).flatMap((k, v) => Vector(k, v)) ++ extra

  private def run(
      inputs: Map[String, Path],
      adaptive: Boolean,
      extra: Vector[String] = Vector()
  ): (Int, Path) =
    val out = TestSpark.newDir("lpa2-out-").resolve("run")
    withSettings(AdaptiveKey -> adaptive.toString, BroadcastKey -> "-1") {
      (RunCollaborationAnalysis.run(args(inputs, out, extra)), out)
    }

  private def read[T](p: Path)(using RecordCodec[T]): T =
    Wire.decode[T](Files.readString(p, UTF_8).trim).fold(e => fail(e.toString), identity)

  private def manifest(out: Path) = read[ExportManifestV2](out.resolve("export-manifest.json"))
  private def runManifest(out: Path) = read[RunManifest](out.resolve("_manifest/run-manifest.json"))

  private def logical(out: Path): Map[String, (Long, String, String)] =
    manifest(out).tables
      .map(t => t.tableName -> (t.rowCount, t.logicalContentDigestVersion, t.logicalContentDigest))
      .toMap

  /** A written table, read with its known schema (Tables): a windowed table with zero rows has no
    * Parquet data file (partitionBy writes none), so schema inference would fail. The rows read
    * must equal the export manifest's rowCount, so an empty table is asserted empty, not skipped.
    */
  private def table(out: Path, name: String) =
    val df = spark.read
      .schema(Tables.byName(name).struct)
      .parquet(out.resolve(s"run_id=$RunIdArg/$name").toString)
    assertEquals(df.count(), logical(out)(name)._1, name)
    df

  /** Every stage counter as (stage, counter, windowKey, value), sorted. */
  private def stageCounts(out: Path): Vector[(String, String, String, Long)] =
    table(out, "stage_count")
      .select("stage", "counter", "windowKey", "value")
      .collect()
      .toVector
      .map { r =>
        val window = Option(r.getString(2)).getOrElse("")
        (r.getString(0), r.getString(1), window, r.getLong(3))
      }
      .sorted

  private def distinctValues(out: Path, name: String, column: String): Set[String] =
    table(out, name).select(column).distinct().collect().map(_.getString(0)).toSet

  /** The pre-v2 community element of Export.Conventions, pinned (copied from the pre-v2 source). */
  private val OldCommunityConvention =
    "community, community_membership, cross_community_edge and bridge_measure rows of a window " +
      "whose community status is CYCLE_DETECTED or CAP_REACHED are DIAGNOSTICS of an unconverged " +
      "label propagation, never accepted communities; only CONVERGED rows are accepted results; " +
      "each such window has exactly one communities.unconverged (COMMUNITY_UNCONVERGED) " +
      "violation and the run's gate failed; CONVERGED means a stable fixed point of " +
      "label-propagation-v1, not an optimal or unique partition"

  /** Tables a v2 run may change (SPEC-P6-LPA-V2 section 7, plan Part 7.2 N3). Since repair-01 also
    * the community-dependent outputs: semantic_summary (community-profile-v1 rows name the
    * community, its algorithm and members), researcher_structure_change (community peers, bridge
    * values) and window_partition_comparison (community pair overlap).
    */
  private val CommunityTables = Set(
    "community",
    "community_membership",
    "cross_community_edge",
    "bridge_measure",
    "integrity_violation",
    "stage_count",
    "semantic_summary",
    "researcher_structure_change",
    "window_partition_comparison"
  )

  private lazy val inputs: Map[String, Path] =
    val root = TestSpark.newDir("lpa2-inputs-")
    val written = E2EInputs.write(root)
    U1.writeE2E(root, written)
    written

  test("--community-algorithm parsing: absent and v1 -> None, v2 -> Some(V2), other -> error") {
    val dirs = Map.empty[String, Path].withDefaultValue(Path.of("/x"))
    val base = args(dirs, Path.of("/out"), Vector())
    def community(extra: String*) =
      RunCollaborationAnalysis.parseArgs(base ++ extra).map(_.params.community.algorithm)
    assertEquals(community(), Right(None))
    assertEquals(community("--community-algorithm", "label-propagation-v1"), Right(None))
    assertEquals(
      community("--community-algorithm", "label-propagation-v2"),
      Right(Some(LabelPropagationAlgorithm.V2))
    )
    Seq("label-propagation-v3", "V2", "", "LABEL-PROPAGATION-V2").foreach { v =>
      val errs = community("--community-algorithm", v).swap.getOrElse(fail(s"accepted '$v'"))
      assert(errs.exists(_.startsWith("--community-algorithm must be")), errs)
    }
    assert(RunCollaborationAnalysis.Optional.contains("--community-algorithm"))
    assert(!RunCollaborationAnalysis.Required.contains("--community-algorithm"))
  }

  test("an unknown --community-algorithm value exits 2 before anything is written") {
    val out = TestSpark.newDir("lpa2-bad-").resolve("run")
    val code = RunCollaborationAnalysis.run(
      args(inputs, out, Vector("--community-algorithm", "label-propagation-v3"))
    )
    assertEquals(code, 2)
    assert(!Files.exists(out.resolve("_manifest")), "nothing written")
  }

  test(
    "no flag == explicit label-propagation-v1: logical rows, counters, parameters (no algorithm " +
      "key) and conventions (Export.Conventions, pinned element 4) are equal"
  ) {
    val (c0, none) = run(inputs, adaptive = true)
    val explicit = Vector("--community-algorithm", "label-propagation-v1")
    val (c1, v1) = run(inputs, adaptive = true, explicit)
    assertEquals((c0, c1), (0, 0))
    assertEquals(logical(v1), logical(none))
    assertEquals(stageCounts(v1), stageCounts(none))
    val (m0, m1) = (runManifest(none), runManifest(v1))
    assertEquals(m1.parameters, m0.parameters)
    assertEquals(m1.configHash, m0.configHash)
    assert(!m0.parameters.contains(AlgorithmKey), m0.parameters.keySet)
    assertEquals(manifest(none).conventions, Export.Conventions)
    assertEquals(manifest(v1).conventions, Export.Conventions)
    assertEquals(Export.Conventions(4), OldCommunityConvention)
    assertEquals(
      distinctValues(none, "community", "algorithmVersion"),
      Set(LabelPropagation.AlgorithmVersion)
    )
  }

  test(
    "label-propagation-v2 end to end: manifest key, element 4 replaced, new IDs, unchanged " +
      "other tables and row counts, communities equal the core v2 oracle, AQE on == off"
  ) {
    val (c1, v1) = run(inputs, adaptive = true)
    val flag = Vector("--community-algorithm", V2)
    val (cOn, on) = run(inputs, adaptive = true, flag)
    val (cOff, off) = run(inputs, adaptive = false, flag)
    assertEquals(c1, 0)
    // AQE on == off: the same exit code and the same logical content of every table
    assertEquals(cOff, cOn)
    assertEquals(logical(off), logical(on))
    // run manifest: the algorithm key, valid, otherwise the v1 parameters
    val (m1, m2) = (runManifest(v1), runManifest(on))
    assertEquals(m2.parameters.get(AlgorithmKey), Some(V2))
    assertEquals(SparkRunParameters.validateManifest(m2).filter(_.rejects), Vector.empty)
    assertEquals(m2.parameters - AlgorithmKey, m1.parameters)
    // conventions: same length, element 4 replaced in place, every other element unchanged
    val conv = manifest(on).conventions
    assertEquals(conv.size, Export.Conventions.size)
    assertEquals(conv(4), Export.CommunityV2Convention)
    assertEquals(conv.patch(4, Nil, 1), Export.Conventions.patch(4, Nil, 1))
    assert(!conv.exists(_.contains(OldCommunityConvention)))
    // every table outside the community set is unchanged; membership and bridge row counts too
    val (l1, l2) = (logical(v1), logical(on))
    assertEquals(l2.keySet, l1.keySet)
    l1.keySet.diff(CommunityTables).foreach(t => assertEquals(l2(t), l1(t), t))
    Seq("community_membership", "bridge_measure").foreach(t => assertEquals(l2(t)._1, l1(t)._1, t))
    // repair-01: only the community profiles of semantic_summary depend on the algorithm; every
    // other summary (chunkId = content hash of subject, type and text) is the same in both runs
    def nonCommunitySummaries(out: Path) = table(out, "semantic_summary")
      .where(col("documentType") =!= "COMMUNITY_PROFILE")
      .select("chunkId")
      .collect()
      .map(_.getString(0))
      .toSet
    assertEquals(nonCommunitySummaries(on), nonCommunitySummaries(v1))
    assert(nonCommunitySummaries(v1).nonEmpty)
    // v2 rows carry the v2 version; v2 CommunityIds are disjoint from the v1 ones
    def ids(out: Path) = distinctValues(out, "community", "communityId")
    assertEquals(distinctValues(on, "community", "algorithmVersion"), Set(V2))
    assert(ids(on).nonEmpty)
    assertEquals(ids(on).intersect(ids(v1)), Set.empty[String])
    // references: membership, bridge and cross-community communities exist in community (window)
    val known = table(on, "community")
      .select("windowKey", "communityId")
      .collect()
      .map(r => (r.getString(0), r.getString(1)))
      .toSet
    val refs = Seq(
      "community_membership" -> Seq("communityId"),
      "bridge_measure" -> Seq("communityId"),
      "cross_community_edge" -> Seq("communityA", "communityB")
    ).flatMap((t, cs) =>
      cs.flatMap(c =>
        table(on, t).select("windowKey", c).collect().map(r => (r.getString(0), r.getString(1)))
      )
    )
    assertEquals(refs.filterNot(known), Seq.empty)
    // the core v2 oracle on the exported graph (nodes = membership, edges = coauthored_with)
    val p = LabelPropagationParameters(1.0, 10, 2, Some(LabelPropagationAlgorithm.V2))
    val members = table(on, "community_membership")
      .select("windowKey", "researcherId", "communityId")
      .collect()
      .toVector
      .map(r => (r.getString(0), r.getString(1), r.getString(2)))
    val edges = table(on, "coauthored_with")
      .select("windowKey", "researcherA", "researcherB", "jointPublicationCount")
      .collect()
      .toVector
      .map(r => (r.getString(0), r.getString(1), r.getString(2), r.getLong(3)))
    val statuses = table(on, "community")
      .select("windowKey", "status", "iterations")
      .distinct()
      .collect()
      .map(r => r.getString(0) -> (r.getString(1), r.getInt(2)))
      .toMap
    val windows = members.map(_._1).distinct
    assert(windows.nonEmpty)
    windows.foreach { w =>
      val nodes = members.filter(_._1 == w).map(_._2)
      val es = edges.filter(_._1 == w).map((_, a, b, n) => (a, b, n.toDouble))
      val res = LabelPropagation.run(nodes, es, p)
      // each oracle community, as the CommunityId of its code-point-smallest member
      val minimum = res.labels.toVector.groupMap(_._2)(_._1).view.mapValues(_.min).toMap
      val key = Collaboration2.key(w)
      val expected = res.labels.map((n, l) =>
        n -> CommunityId.of(key, V2, p.digest, ResearcherId.parse(minimum(l)).toOption.get).value
      )
      assertEquals(members.filter(_._1 == w).map(m => m._2 -> m._3).toMap, expected, w)
      assertEquals(statuses(w), (res.status.toString, res.iterations), w)
    }
    // the gate follows the oracle: exit 0 iff every window converged, else exit 4
    val allConverged = statuses.values.forall(_._1 == CommunityStatus.CONVERGED.toString)
    assertEquals(cOn, if allConverged then 0 else 4)
    val summary = ujson.read(Files.readString(on.resolve("run-summary.json")))
    assertEquals(summary("gatePassed").bool, allConverged)
    // the v2 integrity rows are exactly the COMMUNITY_UNCONVERGED rows of unconverged windows
    val unconverged = table(on, "integrity_violation")
      .where(col("code") === "COMMUNITY_UNCONVERGED")
      .select("windowKey", "detail")
      .collect()
      .map(r => r.getString(0) -> r.getString(1))
      .toMap
    assertEquals(
      unconverged,
      statuses.collect {
        case (w, (s, it)) if s != CommunityStatus.CONVERGED.toString =>
          w -> LabelPropagation
            .nonconvergenceDetail(CommunityStatus.valueOf(s), it, p)
            .getOrElse(fail(w))
      }
    )
  }
