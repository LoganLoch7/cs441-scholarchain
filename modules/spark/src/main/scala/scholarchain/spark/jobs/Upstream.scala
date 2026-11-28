package scholarchain.spark.jobs

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{DataFrame, Encoders, Row}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{IntegerType, StringType, StructField, StructType}

import scholarchain.core.enums.{
  AffiliationOutcome,
  MatchOutcome,
  RawAffiliationExclusion,
  SourceType
}
import scholarchain.core.id.RunId
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.{AuthorshipAffiliation, SourceAuthor, SourceRefMembership, WorkLink}
import scholarchain.core.provenance.Provenance
import scholarchain.spark.{AnalysisContext, IdUdfs, Steps, Versions}
import scholarchain.spark.io.{InputFrames, UpstreamFrames}
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.{RowJson, SparkSchemas}

/** Consumers of the entity-resolution projection (`--er-link-run`; core SPEC-P6-UPSTREAM-LINKS),
  * reading core contracts only (work-link-v1, source-ref-membership-v1) plus the Phase 4
  * source-work-v1 authorships. The decision-link part lives in [[Canonical]] (core
  * `CounterpartLookup.of` with the membership rows); this object holds the input checks and
  * authorship-affiliation-v1.
  *
  * authorship-affiliation-v1 ([[affiliations]]):
  *   - every authorship (source work, position) of every source-work-v1 record is considered once
  *     and gets exactly one core [[AffiliationOutcome]]: SOURCE_WORK_NOT_LINKED (no work-link-v1
  *     row names the source work), SOURCE_WORK_LINK_NOT_ACCEPTED (the link's cluster status is not
  *     ACCEPTED; never promoted), else the outcome of core `AuthorshipAffiliation.targetsFor`
  *     (MATCHED_BY_IDENTIFIER, UNMATCHED_RAW_STRING_ONLY, NO_AFFILIATION_DATA,
  *     ONLY_INVALID_RAW_STRINGS); one counter per `AffiliationOutcome.values`, zeros included;
  *   - rows are built ONLY through a link whose cluster status is ACCEPTED, with core
  *     `AuthorshipAffiliation.build`: one row per identifier target (`institution:ror:<ROR>`, or
  *     `institution:openalex:<I>` when the source's institution-v1 record for that OpenAlex ID
  *     carries no ROR), or, when the authorship has no identifier target, one row per raw string
  *     that passes the core `rawAffiliation` rule, with its original 1-based source index and the
  *     string exactly as given (NEVER name-matched to an institution, even when it equals an
  *     institution's name);
  *   - candidate raw strings that fail the rule (blank, longer than 2048 UTF-16 units, or with a
  *     control character such as CR, LF or U+0096) are excluded by core `targetsFor`
  *     (`Targets.excludedRawAffiliations`): no row, the other strings, the work and the researcher
  *     are unaffected, and an authorship left with no valid string (but a non-blank one) gets
  *     ONLY_INVALID_RAW_STRINGS. They are counted from the authorship's OUTCOME row:
  *     `authorshipAffiliationRawStringsExcluded` (strings), one
  *     `authorshipAffiliationRawStringsExcluded<Reason>` per core `RawAffiliationExclusion`
  *     (strings having that reason, zeros included; a string with several reasons counts for each)
  *     and `authorshipAffiliationAuthorshipsWithExcludedRawStrings` (authorships with at least
  *     one). Raw strings of an authorship with identifier targets are not candidates and never
  *     counted. Every other build or validation failure of a selected target is still an ERROR row
  *     that aborts the run (fail closed);
  *   - `rorOfOpenAlex(I)` is the normalized ROR of the institution-v1 record(s) `openalex:I`; when
  *     those records carry two or more different RORs, no ROR is used (the target stays
  *     `institution:openalex:<I>`) and the OpenAlex ID is counted;
  *   - researcher fields come ONLY from the authorship's source-ref-membership-v1 row (actual
  *     cluster membership); without one they are absent and the row is counted in
  *     `authorshipAffiliationResearcherUnresolvedRows`; no name or position matching;
  *   - no institution node is created for any target (institution-v1 nodes stay the ROR-keyed
  *     records of [[Enrichment]]); a MATCHED target without a node is counted
  *     (`authorshipAffiliationTargetsWithoutInstitutionNode`), and `institution:openalex:` targets
  *     never have one (the authorship carries no name, and nodes are not invented);
  *   - AFFILIATED_WITH (ORCID employment, [[Enrichment]]) is untouched and separate.
  *
  * Shuffles: explode of authorships, the OpenAlex-ID/ROR join and regroup, the link and membership
  * joins, one aggregate for the counters. Driver: counters only.
  */
object Upstream:
  final case class Result(table: DataFrame, counters: Vector[(String, Long)])

  private val OpenAlexPrefix = SourceType.OPENALEX.namespace + ":"

  /** StageCount: authorships considered with at least one excluded candidate raw string. */
  val AuthorshipsWithExcludedRawStringsCounter =
    "authorshipAffiliationAuthorshipsWithExcludedRawStrings"

  /** Defect keys (counted, `<key>: <n>`) of rows whose `provenance.runId` is not the runId of the
    * containing `--er-link-run` export manifest.
    */
  val ForeignWorkLinkRowsDefect =
    "work-link rows whose provenance.runId is not the --er-link-run run"
  val ForeignMembershipRowsDefect =
    "source-ref-membership rows whose provenance.runId is not the --er-link-run run"

  /** Consistency of the upstream inputs with the run's other inputs (fail closed: every message is
    * an input defect). The driver receives one count per check.
    *   - every work-link row names the ER WORK run (`erRunId`), every membership row the ER
    *     RESEARCHER run;
    *   - every work-link and membership row was produced by the export run that contains it: its
    *     `provenance.runId` is `erLinkRun`, the runId of the `--er-link-run` manifest (a part file
    *     swapped in from another export run with the same ER parents is a defect, not data of this
    *     export);
    *   - linkId unique, each linked source work in at most one link (core `WorkLink.checkTable`),
    *     each membership ref in at most one row (core `CounterpartLookup.membershipIndex`);
    *   - every linked work is a work of the Phase 4 run; every membership researcher is a canonical
    *     researcher of the ER researcher run with the same identity status and confidence;
    *   - each source work is one record (identical duplicate lines collapse; differing lines for
    *     one source work are a defect).
    */
  def inputDefects(
      in: InputFrames,
      erResearcherRun: String,
      erWorkRun: String,
      erLinkRun: String
  ): Vector[String] =
    in.upstream.fold(Vector.empty[String]) { u =>
      def n(df: DataFrame) = df.count()
      def dupes(df: DataFrame, key: String) =
        n(df.groupBy(key).agg(count(lit(1)).as("c")).where(col("c") > 1))
      val workIds = in.workLines.select("workId").distinct()
      val researchers = in.researchers
        .select(
          col("researcherId"),
          col("identityStatus").as("rs"),
          col("identityConfidence").as("rc")
        )
        .distinct()
      val checks = Vector(
        "work-link rows whose erRunId is not the ER work run" ->
          n(u.workLinks.where(col("erRunId") =!= erWorkRun)),
        "source-ref-membership rows whose erRunId is not the ER researcher run" ->
          n(u.memberships.where(col("erRunId") =!= erResearcherRun)),
        ForeignWorkLinkRowsDefect ->
          n(u.workLinks.where(col("provenanceRunId") =!= erLinkRun)),
        ForeignMembershipRowsDefect ->
          n(u.memberships.where(col("provenanceRunId") =!= erLinkRun)),
        "duplicate work-link linkIds" -> dupes(u.workLinks, "linkId"),
        "source works linked by more than one work-link row" -> dupes(u.workLinks, "linkedRef"),
        "source refs with more than one source-ref-membership row" -> dupes(u.memberships, "ref"),
        "work-link rows whose workId is not a work of the Phase 4 run" ->
          n(u.workLinks.join(workIds, Seq("workId"), "left_anti")),
        "source-ref-membership rows whose researcher is not a canonical researcher" ->
          n(u.memberships.join(researchers, Seq("researcherId"), "left_anti")),
        "source-ref-membership rows whose identity status or confidence differ from the " +
          "canonical researcher" ->
          n(
            u.memberships
              .join(researchers, Seq("researcherId"))
              .where(
                col("researcherIdentityStatus") =!= col("rs") ||
                  col("researcherIdentityConfidence") =!= col("rc")
              )
          ),
        "source works with differing source-work-v1 lines" -> dupes(
          u.sourceWorks.distinct(),
          "sourceWorkId"
        )
      )
      checks.collect { case (what, c) if c > 0 => s"$what: $c" }
    }

  /** authorship-affiliation-v1 rows and their counters (see the object doc). `institutions` is the
    * run's institution table (institution-v1 nodes), used only to count targets without a node.
    */
  def affiliations(
      ctx: AnalysisContext,
      in: InputFrames,
      u: UpstreamFrames,
      institutions: DataFrame
  ): Result =
    val authors = u.sourceWorks
      .distinct()
      .select(col("sourceWorkId"), explode(col("authors")).as("a"))
      .select(
        col("sourceWorkId"),
        col("a.position").as("position"),
        col("a.authorJson").as("authorJson"),
        col("a.openAlexInstitutions").as("oaIds")
      )
      .transform(Common.keep)
    // the ROR of each OpenAlex institution record (only when its records agree on one ROR)
    val rorStats = in.institutions
      .where(col("sourceInstitutionId").startsWith(OpenAlexPrefix))
      .select(
        expr(s"substring(sourceInstitutionId, ${OpenAlexPrefix.length + 1})").as("oaId"),
        col("ror")
      )
      .groupBy("oaId")
      .agg(count_distinct(col("ror")).as("rors"), min(col("ror")).as("ror"))
      .transform(Common.keep)
    val rorOf = rorStats.where(col("rors") === 1).select("oaId", "ror")
    val authorRors = authors
      .select(col("sourceWorkId"), col("position"), explode(col("oaIds")).as("oaId"))
      .join(rorOf, Seq("oaId"))
      .groupBy("sourceWorkId", "position")
      .agg(sort_array(collect_list(struct(col("oaId"), col("ror")))).as("rorPairs"))
    val links = u.workLinks.select(
      col("linkedRef").as("sourceWorkId"),
      col("line").as("linkLine")
    )
    val members = u.memberships.select(
      col("ref").as("sourceAuthorRef"),
      col("line").as("membershipLine")
    )
    val joined = authors
      .join(authorRors, Seq("sourceWorkId", "position"), "left")
      .join(links, Seq("sourceWorkId"), "left")
      .withColumn("sourceAuthorRef", IdUdfs.sourceAuthorRef(col("sourceWorkId"), col("position")))
      .join(members, Seq("sourceAuthorRef"), "left")
      .select("position", "authorJson", "rorPairs", "linkLine", "membershipLine")
    val built = joined
      .mapPartitions(
        AffiliationFn(ctx.runId, ctx.inputRunIds.mkString(",")),
        Encoders.row(AffiliationFn.schema)
      )
      .transform(Common.keep)
    val errors = built.where(col("kind") === AffiliationFn.Error)
    val sample = errors.select("detail").limit(3).collect().map(_.getString(0))
    if sample.nonEmpty then
      throw IllegalStateException(
        s"authorship-affiliation-v1 could not be built from verified inputs: ${sample.mkString(" | ")}"
      )
    val table = SparkSchemas.conform(
      built.where(col("kind") === AffiliationFn.RowKind),
      Tables.AuthorshipAffiliationT.struct
    )
    // table invariant (core AuthorshipAffiliation.checkTable): affiliationId unique
    val duplicateIds = table
      .groupBy("affiliationId")
      .agg(count(lit(1)).as("c"))
      .where(col("c") > 1)
      .count()
    if duplicateIds > 0 then
      throw IllegalStateException(s"authorship-affiliation-v1: $duplicateIds duplicate IDs")

    val outcomes = AffiliationOutcome.values.toVector
    val isOutcome = col("kind") === AffiliationFn.OutcomeKind
    val isRow = col("kind") === AffiliationFn.RowKind
    val aggregates = Vector(
      count(when(isRow, 1)),
      count(when(isRow && col("researcherId").isNull, 1)),
      coalesce(sum(when(isOutcome, col("skipped"))), lit(0L)),
      count(when(isOutcome, 1))
    ) ++ outcomes.map(o => count(when(isOutcome && col("outcome") === o.toString, 1)))
    // excluded candidate raw strings (OUTCOME rows only): total, authorships with at least one,
    // then one total per RawAffiliationExclusion (enum order)
    val reasons = RawAffiliationExclusion.values.toVector
    def outcomeSum(column: String) = coalesce(sum(when(isOutcome, col(column))), lit(0L))
    val exclusionAggregates = Vector(
      outcomeSum(AffiliationFn.ExcludedColumn),
      count(when(isOutcome && col(AffiliationFn.ExcludedColumn) > 0, 1))
    ) ++ reasons.map(r => outcomeSum(AffiliationFn.reasonColumn(r)))
    val all = aggregates ++ exclusionAggregates
    val c = built.agg(all.head, all.tail*).first()
    val x0 = aggregates.length
    val exclusionCounters =
      Vector(
        RawAffiliationExclusion.ExcludedStringsCounter -> c.getLong(x0),
        AuthorshipsWithExcludedRawStringsCounter -> c.getLong(x0 + 1)
      ) ++ reasons.zipWithIndex.map((r, i) => r.counter -> c.getLong(x0 + 2 + i))
    val withoutNode = table
      .where(col("institutionId").isNotNull)
      .join(
        institutions.select(col("institutionId")),
        Seq("institutionId"),
        "left_anti"
      )
      .count()
    val linkStats = u.workLinks
      .agg(
        count(lit(1)),
        count(when(col("clusterIdentityStatus") === MatchOutcome.ACCEPTED.toString, 1))
      )
      .first()
    val counters = outcomes.zipWithIndex.map((o, i) => o.counter -> c.getLong(i + 4)) ++ Vector(
      AffiliationOutcome.ResearcherUnresolvedRowsCounter -> c.getLong(1),
      "authorshipAffiliationRows" -> c.getLong(0),
      "authorshipAffiliationAuthorships" -> c.getLong(3),
      "authorshipAffiliationSkippedIdentifiers" -> c.getLong(2),
      "authorshipAffiliationTargetsWithoutInstitutionNode" -> withoutNode,
      "authorshipAffiliationOpenAlexIdsWithConflictingRor" ->
        rorStats.where(col("rors") > 1).count()
    ) ++ exclusionCounters ++ Vector(
      "upstreamWorkLinks" -> linkStats.getLong(0),
      "upstreamWorkLinksClusterAccepted" -> linkStats.getLong(1),
      "upstreamSourceRefMemberships" -> u.memberships.count(),
      "upstreamSourceWorks" -> u.sourceWorks.select("sourceWorkId").distinct().count()
    )
    if counters.map(_._1).distinct.length != counters.length then
      throw IllegalStateException(
        s"authorship-affiliation-v1: duplicate counter names ${counters.map(_._1)}"
      )
    Result(table, counters)

/** Executor side of [[Upstream.affiliations]]: one input row per source authorship (position,
  * SourceAuthor JSON, sorted (OpenAlex ID, ROR) pairs or null, the work-link-v1 line or null, the
  * source-ref-membership-v1 line or null). Emits one OUTCOME row (core [[AffiliationOutcome]],
  * skipped identifiers, and the number of excluded candidate raw strings in total and per core
  * `RawAffiliationExclusion`) per authorship, one ROW row per built authorship-affiliation-v1
  * record (core `targetsFor` / `build`, validated by the core codec), or an ERROR row. Captures
  * only the run ID and the input run IDs.
  */
final class AffiliationFn(runId: String, inputRunIds: String)
    extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val run = RunId.parse(runId).fold(e => throw IllegalArgumentException(e), identity)
    val inputs = inputRunIds
      .split(',')
      .toVector
      .filter(_.nonEmpty)
      .map(s => RunId.parse(s).fold(e => throw IllegalArgumentException(e), identity))
    val cols = AuthorshipAffiliation.columns.columns
    val width = cols.length
    val reasons = RawAffiliationExclusion.values.toVector
    val noExclusions = Seq.fill[Any](1 + reasons.length)(Int.box(0))
    def tagged(
        kind: String,
        outcome: String,
        skipped: Int,
        detail: String,
        exclusions: Seq[Any],
        record: Seq[Any]
    ) =
      Row.fromSeq(Seq(kind, outcome, Int.box(skipped), detail) ++ exclusions ++ record)
    val noRecord = Seq.fill[Any](width)(null)
    // excluded candidate raw strings of the authorship: the total, then per reason the number of
    // excluded strings having that reason (a string with several reasons counts for each)
    def exclusionCounts(excluded: Vector[AuthorshipAffiliation.ExcludedRawAffiliation]) =
      Int.box(excluded.length) +: reasons.map(x => Int.box(excluded.count(_.reasons.contains(x))))
    def outcomeRow(
        o: AffiliationOutcome,
        skipped: Int,
        excluded: Vector[AuthorshipAffiliation.ExcludedRawAffiliation] = Vector.empty
    ) =
      tagged(
        AffiliationFn.OutcomeKind,
        o.toString,
        skipped,
        null,
        exclusionCounts(excluded),
        noRecord
      )
    def error(msg: String) =
      tagged(AffiliationFn.Error, null, 0, msg.take(512), noExclusions, noRecord)
    it.asScala.flatMap { r =>
      try
        val position = r.getInt(0)
        val author = ScholarJson.read[SourceAuthor](r.getString(1))
        if r.isNullAt(3) then Iterator(outcomeRow(AffiliationOutcome.SOURCE_WORK_NOT_LINKED, 0))
        else
          Wire.decode[WorkLink](r.getString(3)) match
            case Left(fs) => Iterator(error(s"work-link line: ${fs.map(_.detail).mkString("; ")}"))
            case Right(link) if link.clusterIdentityStatus != MatchOutcome.ACCEPTED =>
              Iterator(outcomeRow(AffiliationOutcome.SOURCE_WORK_LINK_NOT_ACCEPTED, 0))
            case Right(link) =>
              val membership =
                if r.isNullAt(4) then Right(None)
                else Wire.decode[SourceRefMembership](r.getString(4)).map(Some(_))
              membership match
                case Left(fs) =>
                  Iterator(error(s"membership line: ${fs.map(_.detail).mkString("; ")}"))
                case Right(m) =>
                  val rors: Map[String, String] =
                    if r.isNullAt(2) then Map.empty
                    else r.getSeq[Row](2).map(p => p.getString(0) -> p.getString(1)).toMap
                  val targets = AuthorshipAffiliation.targetsFor(author, rors.get)
                  val rows = targets.targets.iterator.map { t =>
                    val ref = scholarchain.core.id.SourceRefs
                      .author(link.linkedRef, position)
                      .fold(identity, _.value)
                    val prov = Provenance(
                      sourceType = SourceType.SCHOLARCHAIN,
                      inputRunIds = inputs,
                      supportRef = Some(s"source-authorship:$ref|${link.linkId.value}"),
                      step = Steps.Enrichment,
                      stepVersion = Versions.StepVersion,
                      policyVersion = Some(Versions.Policy),
                      runId = run
                    )
                    AuthorshipAffiliation
                      .build(link, position, m, t, Versions.EnrichmentPolicy, prov)
                      .flatMap(a =>
                        AuthorshipAffiliation.validate(a).filter(_.rejects) match
                          case Vector() => Right(a)
                          case fs => Left(fs.map(f => s"${f.field}: ${f.detail}").mkString("; "))
                      ) match
                      case Left(e)  => error(s"build: $e")
                      case Right(a) =>
                        tagged(
                          AffiliationFn.RowKind,
                          null,
                          0,
                          null,
                          noExclusions,
                          RowJson.recordRow(a, AuthorshipAffiliation.columns).toSeq
                        )
                  }
                  Iterator(
                    outcomeRow(
                      targets.outcome,
                      targets.skippedIdentifiers,
                      targets.excludedRawAffiliations
                    )
                  ) ++ rows
      catch case NonFatal(e) => Iterator(error(s"${e.getClass.getSimpleName}: ${e.getMessage}"))
    }.asJava

object AffiliationFn:
  val OutcomeKind = "OUTCOME"
  val RowKind = "ROW"
  val Error = "ERROR"

  /** Internal column: number of excluded candidate raw strings of the authorship (OUTCOME rows; 0
    * on ROW and ERROR rows).
    */
  val ExcludedColumn = "excludedRawStrings"

  /** Internal column per reason: number of excluded strings of the authorship having `r`. */
  def reasonColumn(r: RawAffiliationExclusion): String = ExcludedColumn + r.suffix

  /** kind, outcome, skipped, detail, the excluded-string count, one count per
    * [[RawAffiliationExclusion]] (enum order), then the authorship-affiliation-v1 columns.
    */
  val schema: StructType = StructType(
    Seq(
      StructField("kind", StringType),
      StructField("outcome", StringType),
      StructField("skipped", IntegerType),
      StructField("detail", StringType),
      StructField(ExcludedColumn, IntegerType)
    ) ++ RawAffiliationExclusion.values.toSeq.map(r => StructField(reasonColumn(r), IntegerType)) ++
      Tables.AuthorshipAffiliationT.struct.fields
  )
  require(
    schema.fieldNames.distinct.length == schema.fieldNames.length,
    "AffiliationFn.schema: duplicate column names"
  )
