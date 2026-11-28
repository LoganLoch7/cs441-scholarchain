package scholarchain.spark.io

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{DataFrame, Encoders, Row, SparkSession}
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.*

import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.id.{OpenAlexId, OpenAlexKind, ReferenceEntityIds}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*

/** The decoded inputs of one run, as DataFrames with the internal schemas of [[InputSchemas]].
  * Every input line was decoded with its core codec (`Wire.decode`: schema version, provenance,
  * typed read, nulls, REJECT validation) in `mapPartitions`; nothing ER- or Hadoop-private is read.
  *
  *   - `workLines`: one row per work-v1 LINE (duplicates kept; the canonical stage deduplicates);
  *   - `venueTexts`: DBLP venue text per work (dblp-work-metadata-v1), distinct;
  *   - `researchers`: one row per canonical-researcher-v1 LINE;
  *   - `decisions`: match-decision-v1 (all outcomes) of the ER researcher run;
  *   - `candidates`: coauthor-pair-candidate-v1 lines (duplicates kept);
  *   - `persons`: source-person-v1 (ORCID) with their employments;
  *   - `institutions`: institution-v1 lines with their normalized ROR, if any;
  *   - `topicAssignments`: (workId, OpenAlex topic) assignments. No Phase 4/5 dataset has topics,
  *     so a real run passes an empty frame; tests pass SYNTHETIC fixtures;
  *   - `upstream`: the optional entity-resolution projection (`--er-link-run`, core work-link-v1
  *     and source-ref-membership-v1) plus the Phase 4 source-work-v1 authorships; None (the
  *     default) when the run has no `--er-link-run`, in which case nothing of it is listed, read or
  *     used.
  */
final case class InputFrames(
    workLines: DataFrame,
    venueTexts: DataFrame,
    researchers: DataFrame,
    decisions: DataFrame,
    candidates: DataFrame,
    persons: DataFrame,
    institutions: DataFrame,
    topicAssignments: DataFrame,
    upstream: Option[UpstreamFrames] = None
)

/** The decoded upstream inputs of a run with `--er-link-run` (SPEC-P6-UPSTREAM-LINKS):
  *   - `workLinks`: work-link-v1 rows (columns of [[InputSchemas.WorkLink]]);
  *   - `memberships`: source-ref-membership-v1 rows ([[InputSchemas.Membership]]);
  *   - `sourceWorks`: Phase 4 source-work-v1 records (OpenAlex / Crossref), one row per record with
  *     its authorships ([[InputSchemas.SourceWork]]).
  */
final case class UpstreamFrames(
    workLinks: DataFrame,
    memberships: DataFrame,
    sourceWorks: DataFrame
)

object InputSchemas:
  private def s(name: String) = StructField(name, StringType)
  private def i(name: String) = StructField(name, IntegerType)
  private def d(name: String) = StructField(name, DoubleType)
  private def arr(name: String, e: DataType) = StructField(name, ArrayType(e, containsNull = true))

  val Author: StructType = StructType(
    Seq(s("mentionId"), i("position"), s("name"), s("normalizedName"))
  )
  val Employment: StructType = StructType(
    Seq(s("organizationName"), s("scheme"), s("normalizedId"), s("rawId"))
  )

  val Work: StructType = StructType(
    Seq(
      s("workId"),
      s("line"),
      s("title"),
      i("year"),
      s("venueId"),
      s("snapshot"),
      arr("authors", Author)
    )
  )
  val VenueText: StructType = StructType(Seq(s("workId"), s("venueText")))
  val Researcher: StructType = StructType(
    Seq(
      s("researcherId"),
      s("line"),
      s("displayName"),
      s("identityStatus"),
      d("identityConfidence"),
      arr("memberMentionIds", StringType),
      arr("orcids", StringType),
      s("policyVersion")
    )
  )
  val Decision: StructType =
    StructType(Seq(s("decisionId"), s("sourceId"), s("targetId"), s("decision")))
  val Candidate: StructType = StructType(Seq(s("workId"), s("mentionA"), s("mentionB")))
  val Person: StructType = StructType(
    Seq(
      s("orcid"),
      s("personRef"),
      s("sourceRecordId"),
      s("snapshot"),
      arr("employments", Employment)
    )
  )
  val Institution: StructType =
    StructType(Seq(s("sourceInstitutionId"), s("ror"), s("line")))
  val TopicAssignment: StructType = StructType(
    Seq(s("workId"), s("topicId"), s("topicName"), s("sourceRecordId"), s("snapshot"))
  )

  /** work-link-v1 (`line` = the verified wire line, rebuilt into the core record executor-side;
    * `provenanceRunId` = the row's `provenance.runId`, checked against the containing export run).
    */
  val WorkLink: StructType = StructType(
    Seq(
      s("linkId"),
      s("workId"),
      s("linkedRef"),
      s("linkedSource"),
      s("matchDecisionId"),
      s("clusterIdentityStatus"),
      s("erRunId"),
      s("provenanceRunId"),
      s("line")
    )
  )

  /** source-ref-membership-v1 (`line` and `provenanceRunId` as for [[WorkLink]]). */
  val Membership: StructType = StructType(
    Seq(
      s("membershipId"),
      s("researcherId"),
      s("ref"),
      s("researcherIdentityStatus"),
      d("researcherIdentityConfidence"),
      s("erRunId"),
      s("provenanceRunId"),
      s("line")
    )
  )

  /** One authorship of a source work: its position, the core SourceAuthor JSON and the normalized
    * short OpenAlex institution IDs (`I...`) among its affiliation identifiers.
    */
  val SourceAuthorship: StructType = StructType(
    Seq(i("position"), s("authorJson"), arr("openAlexInstitutions", StringType))
  )

  /** source-work-v1 (OpenAlex / Crossref) with its authorships. */
  val SourceWork: StructType = StructType(
    Seq(s("sourceWorkId"), s("source"), arr("authors", SourceAuthorship))
  )

  /** Schema of the decoder output of one kind: the kind's fields plus `error`. */
  def decoded(kind: String): StructType =
    StructType(of(kind).fields :+ StructField("error", StringType))

  def of(kind: String): StructType = kind match
    case InputKind.Work        => Work
    case InputKind.Metadata    => VenueText
    case InputKind.Researcher  => Researcher
    case InputKind.Decision    => Decision
    case InputKind.Candidate   => Candidate
    case InputKind.Person      => Person
    case InputKind.Institution => Institution
    case InputKind.WorkLink    => WorkLink
    case InputKind.Membership  => Membership
    case InputKind.SourceWork  => SourceWork
    case other                 => throw IllegalArgumentException(s"unknown input kind $other")

object InputKind:
  val Work = "work"
  val Metadata = "dblp-work-metadata"
  val Researcher = "canonical-researcher"
  val Decision = "match-decision"
  val Candidate = "coauthor-pair-candidate"
  val Person = "source-person"
  val Institution = "institution"
  val all: Vector[String] =
    Vector(Work, Metadata, Researcher, Decision, Candidate, Person, Institution)

  /** Read only with `--er-link-run`: the ER projection datasets and the Phase 4 source works. */
  val WorkLink = "work-link"
  val Membership = "source-ref-membership"
  val SourceWork = "source-work"
  val upstream: Vector[String] = Vector(WorkLink, Membership, SourceWork)

/** The DBLP extraction route of a Phase 4 ingest run: the Hadoop job directory
  * `<ingestRun>/jobs/<job>` that holds the run's DBLP datasets (work-v1 and dblp-work-metadata-v1,
  * the same datasets with the same schemas on either route). Within the spark module this enum is
  * the only definition of the route job names; the scaladoc and comments of
  * `RunCollaborationAnalysis` merely quote them. They are not defined only here at repository
  * level: the names are the job directories written by the hadoop module
  * (`scholarchain.hadoop.pipeline.PipelineJob` in `modules/hadoop/.../pipeline/OutputLayout.scala`)
  * and are defined again by the entity-resolution resolver
  * (`modules/entity-resolution/.../io/DblpRoute.scala`). Because spark depends on `core` only, no
  * code is shared: these strings must be kept equal to the hadoop `OutputLayout` job names and to
  * the entity-resolution `DblpRoute`. The two resolvers also decide differently: the
  * entity-resolution one sees a route through an export-index entry of the job or a `jobs/<job>`
  * entry checked with `NOFOLLOW_LINKS`, and requires every route dataset to have an export-index
  * entry at `jobs/<job>/<dataset>`; this one ([[DblpRoute.resolve]], called by
  * `RunCollaborationAnalysis.resolveDblpRoute`) uses Hadoop `FileSystem.exists` on the route job
  * path and `FileStatus.isDirectory` on each route dataset directory, and reads no export index.
  */
enum DblpRoute(val job: String):
  /** The DBLP SPARQL route (`jobs/dblp-sparql-extract`). */
  case Sparql extends DblpRoute("dblp-sparql-extract")

  /** The DBLP native-XML route (`jobs/dblp-xml-extract`). */
  case Xml extends DblpRoute("dblp-xml-extract")

object DblpRoute:
  /** The input kinds read from the route's job directory (all of them from the chosen route). */
  val datasets: Vector[String] = Vector(InputKind.Work, InputKind.Metadata)

  /** `<ingestRun>/jobs/<job>`. */
  def jobDir(ingestRun: String, route: DblpRoute): String = s"$ingestRun/jobs/${route.job}"

  /** The route's directory of input kind `kind` (one of [[datasets]]). */
  def datasetDir(ingestRun: String, route: DblpRoute, kind: String): String =
    require(datasets.contains(kind), s"$kind is not a DBLP route dataset")
    s"${jobDir(ingestRun, route)}/$kind"

  /** Decides the route of `ingestRun` (fail-closed; the Left is an input defect):
    *   - exactly one of the route job paths must exist (`exists`; a file counts as present), else
    *     Left (both present: no silent preference; neither present: no supported route);
    *   - every dataset of [[datasets]] must be a directory under the chosen route (`isDirectory`),
    *     else Left (an incomplete chosen route; nothing is taken from the other route).
    */
  def resolve(
      ingestRun: String,
      exists: String => Boolean,
      isDirectory: String => Boolean
  ): Either[String, DblpRoute] =
    val supported = values.toVector.map(r => s"jobs/${r.job}").mkString(" or ")
    values.toVector.filter(r => exists(jobDir(ingestRun, r))) match
      case Vector(route) =>
        val missing = datasets.filterNot(k => isDirectory(datasetDir(ingestRun, route, k)))
        if missing.isEmpty then Right(route)
        else
          Left(
            s"ingest run $ingestRun: incomplete DBLP extraction route jobs/${route.job}: " +
              s"missing dataset directory ${missing.mkString(", ")}"
          )
      case Vector() =>
        Left(s"ingest run $ingestRun has no supported DBLP extraction route ($supported)")
      case several =>
        Left(
          s"ingest run $ingestRun has more than one DBLP extraction route " +
            s"(${several.map(r => s"jobs/${r.job}").mkString(", ")}); exactly one is required"
        )

/** Where each input dataset lives inside the run directories (Phase 4 hadoop export layout, the ER
  * run layout and, optionally, the ER projection layout `<erLinkRun>/work-link`,
  * `<erLinkRun>/source-ref-membership`; all read as data only). The DBLP datasets live under the
  * ingest run's [[DblpRoute]], which must be resolved ([[withDblpRoute]], decided by
  * [[DblpRoute.resolve]]) before [[dataset]] is asked for them.
  */
final case class InputPaths(
    ingestRun: String,
    deriveRun: String,
    erResearcherRun: String,
    erWorkRun: String,
    erLinkRun: Option[String] = None,
    dblpRoute: Option[DblpRoute] = None
):
  def withDblpRoute(route: DblpRoute): InputPaths = copy(dblpRoute = Some(route))

  private def route: DblpRoute =
    dblpRoute.getOrElse(throw IllegalStateException("the DBLP extraction route is not resolved"))

  /** The input kinds of this run: [[InputKind.all]], plus [[InputKind.upstream]] with an ER link
    * run.
    */
  def kinds: Vector[String] =
    InputKind.all ++ erLinkRun.fold(Vector.empty[String])(_ => InputKind.upstream)

  private def linkRun: String =
    erLinkRun.getOrElse(throw IllegalArgumentException("no --er-link-run"))

  def dataset(kind: String): String = kind match
    case InputKind.Work        => DblpRoute.datasetDir(ingestRun, route, InputKind.Work)
    case InputKind.Metadata    => DblpRoute.datasetDir(ingestRun, route, InputKind.Metadata)
    case InputKind.Candidate   => s"$ingestRun/jobs/coauthor-pair-expansion/coauthor-pair-candidate"
    case InputKind.Person      => s"$ingestRun/jobs/source-normalize/source-person"
    case InputKind.Institution => s"$ingestRun/jobs/source-normalize/institution"
    case InputKind.Researcher  => s"$erResearcherRun/canonical-researcher"
    case InputKind.Decision    => s"$erResearcherRun/match-decision"
    case InputKind.WorkLink    => s"$linkRun/work-link"
    case InputKind.Membership  => s"$linkRun/source-ref-membership"
    case InputKind.SourceWork  => s"$ingestRun/jobs/source-normalize/source-work"
    case other                 => throw IllegalArgumentException(s"unknown input kind $other")

  /** The parent run manifests: ingest, derive, ER researcher, ER work and (when given) the ER link
    * run, in this order.
    */
  def manifests: Vector[String] =
    (Vector(ingestRun, deriveRun, erResearcherRun, erWorkRun) ++ erLinkRun.toVector)
      .map(r => s"$r/_manifest/run-manifest.json")

/** Decode counts of one input kind. */
final case class DecodeStats(kind: String, lines: Long, rejected: Long, samples: Vector[String])

object Inputs:
  /** Decodes every dataset (text lines; Spark skips `_*` and `.*` files such as `_SUCCESS` and
    * `.crc`). The frames are cached; [[stats]] counts rejects (driver receives counts and at most 3
    * sample reasons per kind).
    */
  def load(spark: SparkSession, paths: InputPaths): (InputFrames, Vector[DecodeStats]) =
    val decoded = paths.kinds.map { k =>
      k -> spark.read
        .text(paths.dataset(k))
        .mapPartitions(DecodeFn(k), Encoders.row(InputSchemas.decoded(k)))
        .transform(scholarchain.spark.jobs.Common.keep)
    }.toMap
    val stats = paths.kinds.map { k =>
      val df = decoded(k)
      val lines = df.count()
      val rejectedDf = df.where(col("error").isNotNull)
      val rejected = rejectedDf.count()
      val samples =
        if rejected == 0 then Vector.empty
        else rejectedDf.select("error").limit(3).collect().toVector.map(_.getString(0))
      DecodeStats(k, lines, rejected, samples)
    }
    def ok(k: String): DataFrame =
      decoded(k).where(col("error").isNull).drop("error")
    val frames = InputFrames(
      workLines = ok(InputKind.Work),
      venueTexts = ok(InputKind.Metadata).where(col("venueText").isNotNull).distinct(),
      researchers = ok(InputKind.Researcher),
      decisions = ok(InputKind.Decision),
      candidates = ok(InputKind.Candidate),
      persons = ok(InputKind.Person),
      institutions = ok(InputKind.Institution),
      topicAssignments = emptyTopics(spark),
      upstream = paths.erLinkRun.map(_ =>
        UpstreamFrames(
          workLinks = ok(InputKind.WorkLink),
          memberships = ok(InputKind.Membership),
          sourceWorks = ok(InputKind.SourceWork)
        )
      )
    )
    (frames, stats)

  def emptyTopics(spark: SparkSession): DataFrame =
    spark.createDataFrame(java.util.List.of[Row](), InputSchemas.TopicAssignment)

/** Executor-side decoder of one input kind (captures only the kind name). */
final class DecodeFn(kind: String) extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val width = InputSchemas.of(kind).fields.length
    it.asScala.map { r =>
      val line = r.getString(0)
      try Decoders.decode(kind, line, width)
      catch
        case NonFatal(e) => Decoders.error(width, s"${e.getClass.getSimpleName}: ${e.getMessage}")
    }.asJava

object Decoders:
  def error(width: Int, msg: String): Row = Row.fromSeq(Seq.fill[Any](width)(null) :+ msg.take(512))

  private def read[T](line: String)(using RecordCodec[T]): Either[String, T] =
    Wire.decode[T](line).left.map(_.map(f => s"${f.code}@${f.field}: ${f.detail}").mkString("; "))

  private def ok(values: Any*): Row = Row.fromSeq(values :+ null)

  def decode(kind: String, line: String, width: Int): Row =
    val res: Either[String, Row] = kind match
      case InputKind.Work =>
        read[WorkRecord](line).map { w =>
          ok(
            w.workId.value,
            line,
            w.title,
            w.validYear.map(Int.box).orNull,
            ReferenceEntityIds.dblpVenue(w.workId).map(_.value).orNull,
            w.provenance.snapshot.orNull,
            w.authors.map(a => Row(a.mentionId.value, a.position, a.name, a.normalizedName))
          )
        }
      case InputKind.Metadata =>
        read[DblpWorkMetadata](line).map(m => ok(m.workId.value, m.venueText.orNull))
      case InputKind.Researcher =>
        read[CanonicalResearcher](line).map { r =>
          ok(
            r.researcherId.value,
            line,
            r.displayName,
            r.identityStatus.toString,
            r.identityConfidence,
            r.memberMentionIds.map(_.value),
            r.externalIds
              .filter(_.scheme == IdentifierScheme.ORCID)
              .flatMap(_.normalized)
              .distinct
              .sorted,
            r.policyVersion
          )
        }
      case InputKind.Decision =>
        read[MatchDecision](line).map { d =>
          ok(d.decisionId.value, d.sourceId.value, d.targetId.value, d.decision.toString)
        }
      case InputKind.Candidate =>
        read[CoauthorPairCandidate](line).map { c =>
          ok(c.workId.value, c.mentionA.value, c.mentionB.value)
        }
      case InputKind.Person =>
        read[SourcePerson](line).map { p =>
          ok(
            p.orcid.value.orNull,
            p.ref.map(_.value).orNull,
            p.sourceRecordId.value,
            p.provenance.snapshot.orNull,
            p.employments.map { e =>
              Row(
                e.organizationName.orNull,
                e.organizationId.map(_.scheme.toString).orNull,
                e.organizationId.flatMap(_.normalized).orNull,
                e.organizationIdRaw.orNull
              )
            }
          )
        }
      case InputKind.Institution =>
        read[Institution](line).map { i =>
          val ror =
            i.externalIds.find(_.scheme == IdentifierScheme.ROR).flatMap(_.normalized).orNull
          ok(i.institutionId.value, ror, line)
        }
      case InputKind.WorkLink =>
        read[WorkLink](line).map { l =>
          ok(
            l.linkId.value,
            l.workId.value,
            l.linkedRef.value,
            l.linkedSource.toString,
            l.matchDecisionId.value,
            l.clusterIdentityStatus.toString,
            l.erRunId.value,
            l.provenance.runId.value,
            line
          )
        }
      case InputKind.Membership =>
        read[SourceRefMembership](line).map { m =>
          ok(
            m.membershipId.value,
            m.researcherId.value,
            m.ref.value,
            m.researcherIdentityStatus.toString,
            m.researcherIdentityConfidence,
            m.erRunId.value,
            m.provenance.runId.value,
            line
          )
        }
      case InputKind.SourceWork =>
        read[SourceWork](line).map { w =>
          ok(
            w.sourceRecordId.value,
            w.source.toString,
            w.authors.map { a =>
              Row(
                a.position,
                scholarchain.core.json.ScholarJson.write(a),
                a.affiliations
                  .filter(_.scheme == IdentifierScheme.OPENALEX)
                  .flatMap(_.normalized)
                  .filter(s => OpenAlexId.kindOf(s).contains(OpenAlexKind.INSTITUTION))
                  .distinct
                  .sorted
              )
            }
          )
        }
      case other => Left(s"unknown input kind $other")
    res.fold(e => error(width, e), identity)
