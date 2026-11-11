package scholarchain.entityresolutiontests

import java.nio.file.{Files, Path}

import scholarchain.core.blocking.RefKind
import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.entityresolution.review.{BuildReviewQueue, LoadedQueue, QueueBuilder}
import scholarchain.entityresolution.review.{QueueOutput, ReviewInputs, ReviewPair, ReviewSplit}
import scholarchain.entityresolution.review.SideContext
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 9: the evaluation review queue is byte-identical under any input order, and no ref,
// underlying work, ORCID or DOI leaks across the calibration / held-out split, on synthetic inputs
// built to tempt leakage (one shared name on every work, a cross-work ORCID, an ORCID person who
// claims a DOI, blocking candidates across works).
class ReviewQueueDeterminismSuite extends munit.FunSuite:
  private val ada = "Ada Example"

  private def coauthor(i: Int): Author = i match
    case 1 | 2 => "Bo Linked" -> Vector(orc -> orcidA)
    case 4     => "Cy Personal" -> Vector(orc -> orcidB)
    case _     => s"Co Author$i" -> noIds

  private def title(i: Int) = s"Review Queue Paper Number $i"

  private def work(i: Int) =
    dblpWork(s"conf/et/Rq$i", title(i), Some(s"10.5555/rq$i"), Vector(ada -> noIds, coauthor(i)))

  private val data = Data(
    (1 to 8).toVector.map(work),
    sourceWorks = Vector(
      oaWork("W8800000005", title(5), Some("10.5555/rq5"), Vector(ada -> noIds)),
      crossrefWork("10.5555/rq6", title(6), Vector("Ada" -> "Example"))
    ),
    persons = Vector(person(orcidB, "Cy", "Personal", Vector("10.5555/rq3"))),
    candidatePairs = Vector(
      mention("conf/et/Rq7") -> mention("conf/et/Rq8"),
      mention("conf/et/Rq1") -> mention("conf/et/Rq5"),
      mention("conf/et/Rq2") -> mention("conf/et/Rq3")
    )
  )

  private def digests(o: QueueOutput): Vector[(String, String)] =
    o.files.map((n, b) => n -> Hashing.sha256Hex(b))

  private def permuted(in: ReviewInputs): ReviewInputs =
    val byBlock = in.members.groupBy(_.value.blockId)
    in.copy(
      works = in.works.reverse,
      metadata = in.metadata.reverse,
      sourceWorks = in.sourceWorks.reverse,
      persons = in.persons.reverse,
      signatures = in.signatures.reverse,
      blocks = in.blocks.reverse,
      members = in.blocks.reverse.flatMap(b => byBlock.getOrElse(b.value.blockId, Vector.empty)),
      groups = in.groups.reverse,
      candidates = in.candidates.reverse
    )

  private lazy val runDirs: (Path, Path) =
    writeRuns(Files.createTempDirectory("et-queue-runs"), data)

  private lazy val built: QueueOutput =
    right(QueueBuilder.build(right(ReviewInputs.load(Vector(runDirs._1, runDirs._2)))))

  private lazy val pairs: Vector[ReviewPair] =
    val dir = Files.createTempDirectory("et-queue").resolve("q")
    right(BuildReviewQueue.write(dir, built))
    right(LoadedQueue.load(dir)).pairs

  test("the in-memory builder is byte-identical under every input reordering") {
    val in = inputs(data)
    val expected = digests(right(QueueBuilder.build(in)))
    assertEquals(digests(right(QueueBuilder.build(permuted(in)))), expected)
    assertEquals(digests(right(QueueBuilder.build(in))), expected, "a second build differs")
  }

  test("the run directories may be given in either order") {
    val (s, b) = runDirs
    val reversed = right(QueueBuilder.build(right(ReviewInputs.load(Vector(b, s)))))
    assertEquals(digests(reversed), digests(built))
  }

  test("precondition: both splits are populated and cross-split pairs were excluded") {
    assert(pairs.exists(_.split == ReviewSplit.CALIBRATION), pairs.map(_.split))
    assert(pairs.exists(_.split == ReviewSplit.HELD_OUT), pairs.map(_.split))
    val excluded = built.manifest.universe.map(_.crossSplitExcluded).sum
    assert(excluded > 0, s"no cross-split pair tempted the builder: ${built.manifest.universe}")
  }

  private def leaks(values: ReviewPair => Vector[String]): Map[String, Set[ReviewSplit]] =
    pairs
      .flatMap(p => values(p).map(_ -> p.split))
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.toSet)
      .toMap
      .filter(_._2.size > 1)

  private def valid(xs: Iterable[String]): Vector[String] =
    xs.filterNot(_.endsWith("[invalid]")).toVector

  private val workKinds: Set[RefKind] = Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)

  private def workOf(s: SideContext): Vector[String] =
    val own = Option.when(workKinds(s.refKind))(s.ref)
    (own.toVector ++ s.workRecordId.toVector).distinct

  test("no ref appears in both splits") {
    assertEquals(leaks(p => Vector(p.refA, p.refB)), Map.empty)
  }

  test("no underlying work appears in both splits") {
    assertEquals(leaks(p => workOf(p.sideA) ++ workOf(p.sideB)), Map.empty)
  }

  test("no ORCID iD and no DOI appears in both splits") {
    assertEquals(leaks(p => valid(p.sideA.orcids ++ p.sideB.orcids)), Map.empty)
    def dois(s: SideContext) = valid(s.doi.toVector ++ s.claimedWorkDois)
    assertEquals(leaks(p => dois(p.sideA) ++ dois(p.sideB)), Map.empty)
  }

  test("every queue pair lies inside one split and is in canonical order") {
    pairs.foreach(p => assert(CodePointOrder.compare(p.refA, p.refB) < 0, p.reviewPairId))
    assertEquals(pairs.map(_.reviewPairId), pairs.map(_.reviewPairId).sorted)
    assertEquals(pairs.map(_.reviewPairId).distinct.size, pairs.size)
  }
