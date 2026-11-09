package scholarchain.hadoop.pairs

import scholarchain.core.enums.SourceType
import scholarchain.core.id.{AuthorMentionId, RunId, SourceRecordId, WorkId}
import scholarchain.core.json.Wire
import scholarchain.core.model.PublicationTeam
import scholarchain.core.provenance.Provenance

class PairExpansionSuite extends munit.FunSuite:

  private val workId = WorkId.dblp("conf/synth/Beta23").toOption.get
  private val runId = RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").toOption.get
  private val prov = Provenance(
    sourceType = SourceType.DBLP,
    sourceRecordId = SourceRecordId.of(SourceType.DBLP, "conf/synth/Beta23").toOption,
    snapshot = Some("synthetic-basic"),
    inputRunIds = Vector.empty,
    step = "hadoop.publication-team",
    stepVersion = "0.1.0:normalize-v1",
    runId = runId
  )

  private def team(n: Int): PublicationTeam =
    val members = (1 to n).map(i => AuthorMentionId.of(workId, i).toOption.get).toVector
    PublicationTeam(workId, Some(2023), members, n, prov)

  test("hand-checked position pairs for teams of 0, 1, 2, 3 and 4"):
    assertEquals(PairExpansion.positionPairs(0).toVector, Vector.empty)
    assertEquals(PairExpansion.positionPairs(1).toVector, Vector.empty)
    assertEquals(PairExpansion.positionPairs(2).toVector, Vector((1, 2)))
    assertEquals(PairExpansion.positionPairs(3).toVector, Vector((1, 2), (1, 3), (2, 3)))
    assertEquals(
      PairExpansion.positionPairs(4).toVector,
      Vector((1, 2), (1, 3), (1, 4), (2, 3), (2, 4), (3, 4))
    )

  test("hand-checked pair counts for larger teams: 5 -> 10, 9 -> 36, 50 -> 1225"):
    assertEquals(PairExpansion.positionPairs(5).size, 10)
    assertEquals(PairExpansion.positionPairs(9).size, 36)
    assertEquals(PairExpansion.positionPairs(50).size, 1225)

  test("pair candidates of a team of 3: mention IDs, positions, year and provenance"):
    val ps = PairExpansion.pairs(team(3), "hadoop.coauthor-pair-expansion").toVector
    assertEquals(
      ps.map(p => (p.mentionA.value, p.positionA, p.mentionB.value, p.positionB)),
      Vector(
        ("mention:dblp:conf/synth/Beta23#1", 1, "mention:dblp:conf/synth/Beta23#2", 2),
        ("mention:dblp:conf/synth/Beta23#1", 1, "mention:dblp:conf/synth/Beta23#3", 3),
        ("mention:dblp:conf/synth/Beta23#2", 2, "mention:dblp:conf/synth/Beta23#3", 3)
      )
    )
    ps.foreach { p =>
      assertEquals(p.year, Some(2023))
      assertEquals(p.provenance.step, "hadoop.coauthor-pair-expansion")
      assertEquals(p.provenance.sourceRecordId, prov.sourceRecordId)
      assert(Wire.encode(p).isRight, "every pair passes the core contract")
    }

  test("positions order pairs even where mention-ID code-point order differs (#2 vs #10)"):
    val ps = PairExpansion.pairs(team(10), "hadoop.coauthor-pair-expansion").toVector
    val p = ps.find(x => x.positionA == 2 && x.positionB == 10).get
    assertEquals(p.mentionA.value, "mention:dblp:conf/synth/Beta23#2")
    assertEquals(p.mentionB.value, "mention:dblp:conf/synth/Beta23#10")

  test("plan: expansion up to the limit, oversize (no partial output) above it"):
    assertEquals(PairExpansion.plan(500, 500), PairExpansion.Plan.Expand(124750L))
    assertEquals(PairExpansion.plan(501, 500), PairExpansion.Plan.Oversize(501, 125250L))
    assertEquals(PairExpansion.plan(1, 500), PairExpansion.Plan.Expand(0L))

  test("expansion is lazy (a huge team is never materialised)"):
    assertEquals(PairExpansion.positionPairs(100000).take(2).toVector, Vector((1, 2), (1, 3)))
