package scholarchain.core.json

import scholarchain.core.{Fixtures, P4Fixtures, S2Fixtures}
import scholarchain.core.id.CodePointOrder
import scholarchain.core.model.*
import scholarchain.core.validation.FindingCode

/** Sweeps over every record codec and its frozen fixture (re-review R1 sweep and sorted-map guard).
  */
class CodecRegistrySuite extends munit.FunSuite:
  import CodecRegistrySuite.*

  test("null at every non-Option position of every record is rejected (NULL_VALUE)"):
    for e <- Registry do
      val golden = Fixtures.golden(e.name)
      val optional = optionPaths(e.value, "$")
      for path <- jsonPaths(ujson.read(golden), "$") if path != "$.schemaVersion" do
        val root = ujson.read(golden)
        setAt(root, path, ujson.Null)
        val codes = e.decode(ujson.write(root)).left.map(_.map(_.code))
        if path == "$.provenance" && e.name != "run-manifest-v1" then
          assertEquals(codes, Left(Vector(FindingCode.MISSING_PROVENANCE)), s"${e.name} $path")
        else if optional(path) then
          assert(
            !codes.left.exists(_.contains(FindingCode.NULL_VALUE)),
            s"${e.name} $path is Option"
          )
        else
          assert(codes.left.exists(_.contains(FindingCode.NULL_VALUE)), s"${e.name} $path: $codes")

  test("every Map field is written with keys in code-point order (guard for new map fields)"):
    var mapFields = 0
    for e <- Registry; path <- mapPaths(e.value, "$") do
      mapFields += 1
      val root = ujson.read(Fixtures.golden(e.name))
      val obj = getAt(root, path).obj
      val sample = obj.values.head
      obj("zz-guard") = sample
      obj("aa-guard") = sample
      val out = e.decode(ujson.write(root)).flatMap(e.encode)
      val keys = out.map(line => getAt(ujson.read(line), path).obj.keys.toVector)
      keys match
        case Right(ks) =>
          assertEquals(ks, ks.sorted(using CodePointOrder.ordering), s"${e.name} $path")
          assert(ks.contains("aa-guard") && ks.contains("zz-guard"))
        case Left(f) => fail(s"${e.name} $path did not round-trip: $f")
    assert(mapFields >= 6, s"expected the six known map fields, saw $mapFields")

object CodecRegistrySuite:
  final class Entry[T](val name: String, val value: T)(using codec: RecordCodec[T]):
    def decode(line: String): Either[Vector[scholarchain.core.validation.ValidationFinding], T] =
      Wire.decode[T](line)
    def encode(v: T): Either[Vector[scholarchain.core.validation.ValidationFinding], String] =
      Wire.encode(v)

  val Registry: Vector[Entry[?]] = Vector(
    Entry("work-v1", Fixtures.work),
    Entry("author-mention-v1", Fixtures.mention(1, "Ada Example")),
    Entry("publication-team-v1", PublicationTeam.of(Fixtures.work, Fixtures.dblpProvenance).get),
    Entry("authorship-v1", AuthorshipRecord.forWork(Fixtures.work, Fixtures.dblpProvenance).head),
    Entry("coauthor-pair-candidate-v1", Fixtures.candidate),
    Entry("coauthor-edge-v1", Fixtures.edge),
    Entry("match-decision-v1", Fixtures.matchDecision),
    Entry("run-manifest-v1", Fixtures.manifest),
    Entry("canonical-researcher-v1", S2Fixtures.researcher),
    Entry("identity-link-v1", S2Fixtures.link),
    Entry("researcher-metrics-v1", S2Fixtures.metrics),
    Entry("venue-v1", S2Fixtures.venue),
    Entry("institution-v1", S2Fixtures.institution),
    Entry("topic-v1", S2Fixtures.topic),
    Entry("graph-node-v1", S2Fixtures.node),
    Entry("graph-edge-v1", S2Fixtures.graphEdge),
    Entry("evidence-v1", S2Fixtures.chunkEvidence),
    Entry("evidence-bundle-v1", S2Fixtures.bundle),
    Entry("query-plan-v1", S2Fixtures.plan),
    Entry("answer-claim-v1", S2Fixtures.claim),
    Entry("answer-response-v1", S2Fixtures.answer),
    // Phase 4 (match-candidate-v1 has dotted feature keys; P4WireContractSuite sweeps it)
    Entry("source-work-v1", P4Fixtures.sourceWork),
    Entry("source-person-v1", P4Fixtures.person),
    Entry("dblp-work-metadata-v1", P4Fixtures.dblpMetadata),
    Entry("exact-identifier-group-v1", P4Fixtures.doiGroup),
    Entry("candidate-signature-v1", P4Fixtures.signature),
    Entry("candidate-block-v1", P4Fixtures.block),
    Entry("candidate-block-member-v1", P4Fixtures.blockMembers(0)),
    Entry("blocking-exclusion-v1", P4Fixtures.exclusion)
  )

  /** Paths of Option-typed fields in a decoded value (same path syntax as the Wire scan). */
  def optionPaths(v: Any, path: String): Set[String] = v match
    case None            => Set(path)
    case Some(x)         => optionPaths(x, path) + path
    case m: Map[?, ?]    => m.iterator.flatMap((k, x) => optionPaths(x, s"$path.$k")).toSet
    case it: Iterable[?] =>
      it.iterator.zipWithIndex.flatMap((x, i) => optionPaths(x, s"$path[$i]")).toSet
    case p: Product =>
      p.productIterator
        .zip(p.productElementNames)
        .flatMap((x, n) => optionPaths(x, s"$path.$n"))
        .toSet
    case _ => Set.empty

  /** Paths of Map-typed fields in a decoded value. */
  def mapPaths(v: Any, path: String): Vector[String] = v match
    case Some(x)         => mapPaths(x, path)
    case _: Map[?, ?]    => Vector(path)
    case it: Iterable[?] => it.toVector.zipWithIndex.flatMap((x, i) => mapPaths(x, s"$path[$i]"))
    case p: Product      =>
      p.productIterator
        .zip(p.productElementNames)
        .toVector
        .flatMap((x, n) => mapPaths(x, s"$path.$n"))
    case _ => Vector.empty

  /** Every member and element path of a JSON value. */
  def jsonPaths(v: ujson.Value, path: String): Vector[String] = v match
    case o: ujson.Obj =>
      o.value.toVector.flatMap((k, x) => s"$path.$k" +: jsonPaths(x, s"$path.$k"))
    case a: ujson.Arr =>
      a.value.toVector.zipWithIndex.flatMap((x, i) => s"$path[$i]" +: jsonPaths(x, s"$path[$i]"))
    case _ => Vector.empty

  private val Segment = """([^\[\]]*)((?:\[\d+\])*)""".r
  private val Index = """\[(\d+)\]""".r

  private def steps(path: String): Vector[Either[String, Int]] =
    path.stripPrefix("$.").split('.').toVector.flatMap {
      case Segment(key, idx) =>
        Left(key) +: Index.findAllMatchIn(idx).map(m => Right(m.group(1).toInt)).toVector
      case other => throw IllegalArgumentException(other)
    }

  def getAt(root: ujson.Value, path: String): ujson.Value =
    steps(path).foldLeft(root) {
      case (v, Left(k))  => v(k)
      case (v, Right(i)) => v(i)
    }

  def setAt(root: ujson.Value, path: String, value: ujson.Value): Unit =
    val s = steps(path)
    val parent = s.init.foldLeft(root) {
      case (v, Left(k))  => v(k)
      case (v, Right(i)) => v(i)
    }
    s.last match
      case Left(k)  => parent(k) = value
      case Right(i) => parent(i) = value
