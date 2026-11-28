package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.*
import scholarchain.core.json.Wire
import scholarchain.core.model.{CollaborationReference, ExternalIdentifier, Institution}
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.Normalize
import scholarchain.spark.io.{InputFrames, InputSchemas, Inputs}
import scholarchain.spark.schema.SparkSchemas

/** A SYNTHETIC fixture described as plain data and turned into decoded input frames. */
final case class FixtureWork(n: Int, year: Option[Int], authors: Int, title: String = "")

final case class FixtureResearcher(
    id: String,
    mentions: Vector[String],
    status: String = "ACCEPTED",
    confidence: Double = 0.99
)

final case class Fixture(
    works: Vector[FixtureWork],
    duplicateLines: Vector[Int],
    researchers: Vector[FixtureResearcher],
    decisions: Vector[(String, String, String)] = Vector.empty,
    candidates: Vector[(String, String, String)] = Vector.empty,
    persons: Vector[(String, Vector[(String, String)])] = Vector.empty,
    institutions: Vector[(Int, Option[String])] = Vector.empty,
    topics: Vector[(String, String, String)] = Vector.empty
):
  /** Mention -> researcher, for the core oracle (ambiguous mentions are unresolved). */
  def owner(m: String): Option[String] =
    researchers.filter(_.mentions.contains(m)).map(_.id).distinct match
      case Vector(one) => Some(one)
      case _           => None

  def oracleWorks: Vector[CollaborationReference.Work] = works.map { w =>
    CollaborationReference.Work(
      WorkId.parse(Ids.work(w.n)).toOption.get,
      w.year,
      (1 to w.authors).toVector.map { p =>
        val m = Ids.mention(w.n, p)
        CollaborationReference.Mention(
          AuthorMentionId.parse(m).toOption.get,
          owner(m).map(r => ResearcherId.parse(r).toOption.get)
        )
      }
    )
  }

  /** Every mention pair of every line (as a Hadoop expansion would emit them). */
  def allCandidates: Vector[(String, String, String)] =
    (works ++ duplicateLines.flatMap(n => works.find(_.n == n))).flatMap { w =>
      for
        a <- 1 to w.authors
        b <- (a + 1) to w.authors
      yield (Ids.work(w.n), Ids.mention(w.n, a), Ids.mention(w.n, b))
    }

  def frames: InputFrames =
    val spark = TestSpark.spark
    def line(w: FixtureWork) = s"${w.n}|${w.year}|${w.authors}|${w.title}"
    val workRows = (works ++ duplicateLines.flatMap(n => works.find(_.n == n))).map { w =>
      val id = Ids.work(w.n)
      Row(
        id,
        line(w),
        if w.title.isEmpty then s"Synthetic work ${w.n}" else w.title,
        w.year.map(Int.box).orNull,
        ReferenceEntityIds.dblpVenue(WorkId.parse(id).toOption.get).map(_.value).orNull,
        "synthetic-snapshot",
        (1 to w.authors).map { p =>
          val name = s"Author ${w.n} ${p}"
          Row(Ids.mention(w.n, p), p, name, Normalize.name(name))
        }
      )
    }
    val researcherRows = researchers.map { r =>
      Row(
        r.id,
        s"${r.id}|${r.mentions.mkString(",")}|${r.status}",
        s"Researcher ${r.id.takeRight(4)}",
        r.status,
        r.confidence,
        r.mentions,
        if r.id.startsWith("orcid:") then Vector(r.id.stripPrefix("orcid:")) else Vector(),
        "er-resolution-v1.synthetic"
      )
    }
    val decisionRows = decisions.zipWithIndex.map { case ((src, tgt, outcome), i) =>
      val id = MatchDecisionId.of(
        StableRef.parse(src).toOption.get,
        StableRef.parse(tgt).toOption.get,
        s"p$i",
        scholarchain.core.id.RunId.parse(Ids.Inputs(1)).toOption.get
      )
      Row(id.value, src, tgt, outcome)
    }
    val personRows = persons.map { (orcid, emps) =>
      Row(
        orcid,
        s"orcid-record:$orcid",
        s"orcid:$orcid",
        "orcid-synthetic",
        emps.map((scheme, value) => Row("Org", scheme, value, value))
      )
    }
    val institutionRows = institutions.map((n, ror) =>
      Row(s"openalex:I$n", ror.orNull, Fixture.institutionLine(n, ror))
    )
    val topicRows =
      topics.map((w, t, name) => Row(w, t, name, s"openalex:W$t", "openalex-synthetic"))
    def df(rows: Seq[Row], schema: org.apache.spark.sql.types.StructType): DataFrame =
      SparkSchemas.rowsToFrame(spark, rows, schema)
    InputFrames(
      workLines = df(workRows, InputSchemas.Work),
      venueTexts = df(works.map(w => Row(Ids.work(w.n), "TEST")), InputSchemas.VenueText),
      researchers = df(researcherRows, InputSchemas.Researcher),
      decisions = df(decisionRows, InputSchemas.Decision),
      candidates = df(candidates.map((w, a, b) => Row(w, a, b)), InputSchemas.Candidate),
      persons = df(personRows, InputSchemas.Person),
      institutions = df(institutionRows, InputSchemas.Institution),
      topicAssignments =
        if topics.isEmpty then Inputs.emptyTopics(spark)
        else df(topicRows, InputSchemas.TopicAssignment)
    )

object Fixture:
  def institutionLine(n: Int, ror: Option[String]): String =
    val prov = Provenance(
      sourceType = SourceType.OPENALEX,
      sourceRecordId = SourceRecordId.parse(s"openalex:I$n").toOption,
      snapshot = Some("openalex-synthetic"),
      inputRunIds = Vector.empty,
      step = "hadoop.source-normalize",
      stepVersion = "synthetic",
      runId = scholarchain.core.id.RunId.parse(Ids.Inputs(0)).toOption.get
    )
    val ids = Vector(
      ExternalIdentifier(IdentifierScheme.OPENALEX, s"https://openalex.org/I$n", Some(s"I$n"), prov)
    ) ++
      ror.map(r => ExternalIdentifier(IdentifierScheme.ROR, s"https://ror.org/$r", Some(r), prov))
    val name = s"Institution $n"
    val i = Institution(
      StableRef.parse(s"openalex:I$n").toOption.get,
      name,
      Normalize.name(name),
      Some("US"),
      ids,
      prov
    )
    Wire.encode(i).fold(e => throw IllegalStateException(e.toString), identity)

/** F1: the hand-checkable main fixture (expected values in CollaborationSuite). */
object F1:
  val R: Vector[String] = (0 to 7).toVector.map(Ids.r) // R(1)..R(7); R(0) unused
  def m(w: Int, p: Int): String = Ids.mention(w, p)

  val Ror = "03bqmcz70"
  val OtherRor = "01rtyzb94"

  val fixture: Fixture =
    val base = Fixture(
      works = Vector(
        FixtureWork(1, Some(2020), 4),
        FixtureWork(2, Some(2021), 3),
        FixtureWork(3, None, 2),
        FixtureWork(4, Some(2021), 5),
        FixtureWork(5, Some(2020), 4),
        FixtureWork(6, Some(2020), 1),
        FixtureWork(8, Some(2020), 2)
      ),
      duplicateLines = Vector(1),
      researchers = Vector(
        FixtureResearcher(R(1), Vector(m(1, 1), m(2, 1), m(3, 1), m(4, 1), m(8, 1))),
        FixtureResearcher(R(2), Vector(m(1, 2), m(1, 3), m(3, 2), m(4, 2), m(5, 1), m(8, 2))),
        FixtureResearcher(R(3), Vector(m(2, 2), m(4, 3)), "CONFLICT", 0.6),
        FixtureResearcher(R(4), Vector(m(2, 3))),
        FixtureResearcher(R(5), Vector(m(4, 4))),
        FixtureResearcher(R(6), Vector(m(4, 5))),
        FixtureResearcher(R(7), Vector(m(5, 4), m(6, 1)))
      ),
      decisions = Vector(
        // a source author is not resolvable in core: ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE
        (m(1, 1), "source-author:openalex:W1#1", "ACCEPTED"),
        (m(2, 2), "source-author:openalex:W2#2", "CONFLICT"), // CONFLICTING
        (m(2, 3), "source-author:openalex:W2#3", "REJECTED"), // not linked
        (m(1, 4), "source-author:openalex:W1#4", "ACCEPTED"), // unresolved mention: not viewed
        (m(1, 2), m(1, 3), "ACCEPTED"), // both R2: JOINED for each mention
        (m(2, 3), R(4), "ACCEPTED"), // an issued ResearcherId resolves to itself: JOINED
        (m(1, 1), m(1, 2), "ACCEPTED"), // R1 vs R2: never linked, counted twice
        // a well-formed ResearcherId that is NOT issued in this ER run: the prefix never decides
        (m(2, 1), Ids.r(98), "ACCEPTED")
      ),
      persons = Vector(
        R(4).stripPrefix("orcid:") -> Vector(("ROR", Ror), ("RINGGOLD", "1234"), ("ROR", OtherRor)),
        "0000-0002-1825-0097" -> Vector(("ROR", Ror))
      ),
      institutions = Vector(1 -> Some(Ror), 2 -> None)
    )
    base.copy(candidates = base.allCandidates)

/** F3 (repair-01, job 9): two windows with hand-checkable structure change. Every mention resolves
  * (one researcher per mention); run with windows 2020 and 2021 and maxPairExpansionTeamSize >= 4.
  *
  *   - 2020: A = W31 {r1, r2, r3}, B = W32 {r4, r5, r6}, C = W33 {r3, r4}, D = W34 {r7}. Edges:
  *     triangles r1-r2-r3 and r4-r5-r6, bridge r3-r4; r7 isolated. Components {r1..r6} (6), {r7}.
  *   - 2021: E = W35 {r1, r2, r3}, F = W36 {r4, r5, r6, r8}. Components {r1, r2, r3} (3) and the K4
  *     {r4, r5, r6, r8} (4).
  *   - N (present in both) = {r1..r6}; r7 left, r8 entered.
  */
object F3:
  val R: Vector[String] = (0 to 8).toVector.map(Ids.r) // R(1)..R(8); R(0) unused
  private def m(w: Int, p: Int): String = Ids.mention(w, p)

  val fixture: Fixture =
    val base = Fixture(
      works = Vector(
        FixtureWork(31, Some(2020), 3),
        FixtureWork(32, Some(2020), 3),
        FixtureWork(33, Some(2020), 2),
        FixtureWork(34, Some(2020), 1),
        FixtureWork(35, Some(2021), 3),
        FixtureWork(36, Some(2021), 4)
      ),
      duplicateLines = Vector.empty,
      researchers = Vector(
        FixtureResearcher(R(1), Vector(m(31, 1), m(35, 1))),
        FixtureResearcher(R(2), Vector(m(31, 2), m(35, 2))),
        FixtureResearcher(R(3), Vector(m(31, 3), m(33, 1), m(35, 3))),
        FixtureResearcher(R(4), Vector(m(32, 1), m(33, 2), m(36, 1))),
        FixtureResearcher(R(5), Vector(m(32, 2), m(36, 2))),
        FixtureResearcher(R(6), Vector(m(32, 3), m(36, 3))),
        FixtureResearcher(R(7), Vector(m(34, 1))),
        FixtureResearcher(R(8), Vector(m(36, 4)))
      )
    )
    base.copy(candidates = base.allCandidates)

  val windows: Vector[scholarchain.core.time.WindowSpec] = Vector(Params.Y2020, Params.Y2021)

  def ctx(
      componentCap: Int = 10,
      pairs: Vector[(String, String)] = Vector.empty,
      pathMaxDepth: Int = 3,
      windows: Vector[scholarchain.core.time.WindowSpec] = windows
  ): AnalysisContext =
    Params.ctx(
      Params.params(
        windows = windows,
        cap = 4,
        componentCap = componentCap,
        pathMaxDepth = pathMaxDepth
      ),
      pairs = pairs
    )
