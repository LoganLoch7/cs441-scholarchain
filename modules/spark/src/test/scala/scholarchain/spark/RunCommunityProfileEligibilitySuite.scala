package scholarchain.spark

import java.nio.file.{Files, Path as JPath, Paths}

import org.apache.spark.sql.functions.{col, count, lit, sum, when}

/** Read-only validation of an EXISTING run output (repair-01): every COMMUNITY_PROFILE row is a
  * community of the run's community table that is eligible by the documented rule (status CONVERGED
  * and size >= 2, `Summaries.communityProfiles`), every eligible community has exactly one profile,
  * and the gap between communities and profiles is explained per window by the ineligible rows.
  *
  * Skipped unless the system property `scholarchain.validation.runOut` names a run output directory
  * (the directory holding `run_id=<id>/`). Only aggregates reach the driver.
  */
class RunCommunityProfileEligibilitySuite extends SparkSuite:
  private val prop = sys.props.get("scholarchain.validation.runOut")

  private def isRunRoot(p: JPath): Boolean = p.getFileName.toString.startsWith("run_id=")

  private def flag(c: org.apache.spark.sql.Column) = sum(when(c, 1L).otherwise(0L))

  test("an existing run: COMMUNITY_PROFILE rows are exactly the CONVERGED size >= 2 communities") {
    assume(prop.isDefined, "scholarchain.validation.runOut not set")
    val listing = Files.list(Paths.get(prop.get))
    val runRoots =
      try listing.toArray.toVector.map(_.asInstanceOf[JPath]).filter(isRunRoot)
      finally listing.close()
    assertEquals(runRoots.size, 1, runRoots.toString)
    val root = runRoots.head
    val spark = TestSpark.spark
    val community = spark.read.parquet(root.resolve("community").toString)
    val summaries = spark.read.parquet(root.resolve("semantic_summary").toString)
    val profiles = summaries.where(col("documentType") === "COMMUNITY_PROFILE")
    val isEligible = col("status") === "CONVERGED" && col("size") >= 2L
    val eligible = community.where(isEligible)
    val profileCounts = profiles.groupBy("windowKey").agg(count(lit(1)).as("profiles"))

    val perWindow = community
      .groupBy("windowKey")
      .agg(
        count(lit(1)).as("communities"),
        flag(col("status") === "CONVERGED").as("converged"),
        flag(col("size") < 2L).as("sizeBelow2"),
        flag(col("size") === 1L).as("size1"),
        flag(isEligible).as("eligible")
      )
      .join(profileCounts, Seq("windowKey"), "left")
      .orderBy("windowKey")
      .collect()
      .toVector
    perWindow.foreach(r => println(s"[eligibility] $r"))

    val sizes = community.where(col("size") < 4L).groupBy("size").agg(count(lit(1)).as("n"))
    sizes.orderBy("size").collect().foreach(r => println(s"[eligibility] size<4 histogram $r"))

    val profiledIds = profiles.select(col("subjectId").as("communityId"))
    val eligibleIds = eligible.select("communityId")
    val nCommunities = community.count()
    val nProfiles = profiles.count()
    val nEligible = eligible.count()
    val nDistinctProfiled = profiledIds.distinct().count()
    val profiledNotEligible = profiledIds.join(eligibleIds, Seq("communityId"), "left_anti").count()
    val eligibleNotProfiled = eligibleIds.join(profiledIds, Seq("communityId"), "left_anti").count()
    val ineligibleSize2 = community.where(!isEligible && col("size") >= 2L).count()
    println(
      s"[eligibility] communities=$nCommunities eligible=$nEligible profiles=$nProfiles " +
        s"distinctProfiled=$nDistinctProfiled gap=${nCommunities - nProfiles} " +
        s"profiledNotEligible=$profiledNotEligible eligibleNotProfiled=$eligibleNotProfiled " +
        s"ineligibleWithSizeAtLeast2=$ineligibleSize2"
    )
    assertEquals(profiledNotEligible, 0L)
    assertEquals(eligibleNotProfiled, 0L)
    assertEquals(nDistinctProfiled, nProfiles)
    assertEquals(nProfiles, nEligible)
  }
