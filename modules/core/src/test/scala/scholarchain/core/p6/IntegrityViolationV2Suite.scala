package scholarchain.core.p6

import scholarchain.core.P6Fixtures.{key, reconciliation, ref, sparkProvenance, workId2}
import scholarchain.core.ScaleFixtures.{golden, violationV2}
import scholarchain.core.enums.{IntegrityCause, IntegrityViolationCode}
import scholarchain.core.json.Wire
import scholarchain.core.model.{IntegrityViolationV2, PairReconciliation}
import scholarchain.core.validation.FindingCode

/** graph-integrity-violation-v2 (SPEC-P6-SCALE-V2 section 3). */
class IntegrityViolationV2Suite extends munit.FunSuite:
  import IntegrityCause.*

  private def row(
      cause: IntegrityCause,
      subject: Option[String] = None,
      scope: Option[String] = None,
      window: Boolean = false,
      count: Long = 1,
      detail: String = "d"
  ) = IntegrityViolationV2(
    cause.code,
    cause,
    Option.when(window)(key),
    scope,
    subject.map(ref),
    count,
    detail,
    sparkProvenance
  )

  /** A valid row for every cause, built from its presence rules. */
  private def valid(c: IntegrityCause) = row(
    c,
    subject = Option.when(c.subject.accepts(true))(workId2.value),
    scope = Option.when(c.scope.accepts(true))("authored_edge.workId"),
    window = c.window.accepts(true)
  )

  private def ok(v: IntegrityViolationV2) = IntegrityViolationV2.validate(v).isEmpty

  test("registry: every code has a cause; tokens unique and well formed"):
    IntegrityViolationCode.values.foreach(code =>
      assert(IntegrityCause.values.exists(_.code == code), s"$code has no cause")
    )
    val tokens = IntegrityCause.values.map(_.token)
    assertEquals(tokens.distinct.length, tokens.length)
    tokens.foreach { t =>
      assert(IntegrityCause.TokenPattern.matches(t) && t.length <= 64, t)
      assertEquals(IntegrityCause.fromToken(t).map(_.token), Some(t))
    }
    assertEquals(IntegrityCause.values.length, 21)

  test("every cause has a valid row and rejects each presence violation"):
    IntegrityCause.values.foreach { c =>
      val v = valid(c)
      assert(ok(v), s"${c.token}: ${IntegrityViolationV2.validate(v)}")
      assert(Wire.encode(v).flatMap(Wire.decode[IntegrityViolationV2]) == Right(v), c.token)
      val noWindow = v.copy(windowKey = if v.windowKey.isEmpty then Some(key) else None)
      assert(!ok(noWindow), s"${c.token} window")
      val flipScope = v.copy(scope = if v.scope.isEmpty then Some("t") else None)
      assert(!ok(flipScope), s"${c.token} scope")
      val flipSubject =
        v.copy(subjectId = if v.subjectId.isEmpty then Some(ref(workId2.value)) else None)
      assert(!ok(flipSubject), s"${c.token} subject")
    }

  test("code/cause mismatch, scope grammar, count and detail bounds are rejected"):
    val v = valid(INVARIANTS_DANGLING_REFERENCE)
    assert(!ok(v.copy(code = IntegrityViolationCode.UNCONVERGED_OUTPUT)))
    assert(!ok(v.copy(scope = Some("Authored_edge.workId"))))
    assert(!ok(v.copy(scope = Some("authored_edge.work_id"))))
    assert(!ok(v.copy(scope = Some("a.b.c"))))
    assert(ok(v.copy(scope = Some("authored_edge"))))
    assert(!ok(v.copy(count = 0)))
    assert(!ok(v.copy(detail = "x" * 257)))
    assert(ok(v.copy(detail = "x" * 256)))

  test("an unknown cause token is UNKNOWN_ENUM_VALUE; the golden carries the token"):
    val obj = ujson.read(golden("graph-integrity-violation-v2")).obj
    assertEquals(obj("cause").str, "invariants.dangling-reference")
    obj("cause") = ujson.Str("invariants.something-new")
    assertEquals(
      Wire.decode[IntegrityViolationV2](ujson.write(obj)).left.map(_.map(_.code)),
      Left(Vector(FindingCode.UNKNOWN_ENUM_VALUE))
    )
    obj("cause") = ujson.Str("INVARIANTS_DANGLING_REFERENCE")
    assert(Wire.decode[IntegrityViolationV2](ujson.write(obj)).isLeft, "case names are not tokens")

  test("identical complete keys merge: counts summed, smallest detail; order irrelevant"):
    val a = violationV2.copy(count = 2, detail = "zeta")
    val b = violationV2.copy(count = 3, detail = "alpha")
    val c = violationV2.copy(count = 5, detail = "mid")
    val orders = Vector(a, b, c).permutations.toVector
    val results = orders.map(o => IntegrityViolationV2.aggregate(o))
    results.foreach(r =>
      assertEquals(r, Right(Vector(violationV2.copy(count = 10, detail = "alpha"))))
    )
    assertEquals(IntegrityViolationV2.merge(a, b), IntegrityViolationV2.merge(b, a))

  test("merge fails closed on different keys, different provenance and overflow"):
    val other = violationV2.copy(scope = Some("authored_edge.fromId"))
    assert(IntegrityViolationV2.merge(violationV2, other).isLeft)
    val prov = violationV2.copy(provenance = sparkProvenance.copy(stepVersion = "0.2.0"))
    assert(IntegrityViolationV2.merge(violationV2, prov).isLeft)
    assert(IntegrityViolationV2.aggregate(Vector(violationV2, prov)).isLeft)
    val big = violationV2.copy(count = Long.MaxValue)
    assert(IntegrityViolationV2.merge(big, violationV2).isLeft)

  test("one work with an onlyIn triple and an unexplained repeat yields two distinct keys"):
    val w = Some(workId2.value)
    val only = row(RECONCILIATION_ONLY_IN_CANDIDATES, subject = w, count = 1)
    val repeat = row(RECONCILIATION_UNEXPLAINED_REPEAT, subject = w, count = 2)
    assertEquals(only.code, repeat.code)
    assertNotEquals(IntegrityViolationV2.key(only), IntegrityViolationV2.key(repeat))
    assertEquals(IntegrityViolationV2.aggregate(Vector(only, repeat)).map(_.size), Right(2))

  test("missing-reference producers with the same subject coexist with distinct keys"):
    val s = Some(workId2.value)
    val rows = Vector(
      row(INVARIANTS_DANGLING_REFERENCE, s, Some("authored_edge.workId")),
      row(INVARIANTS_DANGLING_REFERENCE, s, Some("coauthor_edge_support.workId")),
      row(RECONCILIATION_DANGLING_CANDIDATE, s),
      row(CANONICAL_MALFORMED_DECISION_REFERENCE, s, Some("match_decision.sourceId")),
      row(CANONICAL_MALFORMED_DECISION_REFERENCE, s, Some("match_decision.targetId"))
    )
    rows.foreach(v => assert(ok(v), IntegrityViolationV2.validate(v).toString))
    assertEquals(rows.map(IntegrityViolationV2.key).distinct.size, 5)
    assertEquals(IntegrityViolationV2.aggregate(rows).map(_.size), Right(5))

  test("unconverged causes of one window stay distinct"):
    val rows = Vector(COMPONENTS_UNCONVERGED, KCORE_UNCONVERGED, PATHS_STATISTICS_TRUNCATED)
      .map(c => row(c, window = true))
    assertEquals(IntegrityViolationV2.aggregate(rows).map(_.size), Right(3))

  test("reconciliation totals must equal the pair-reconciliation-v1 counts"):
    val r: PairReconciliation = reconciliation.copy(
      onlyInCandidates = 2,
      onlyInCanonical = 1,
      unexplainedRepeatedCandidates = 3,
      danglingCandidates = 4
    )
    val totals = Map(
      RECONCILIATION_ONLY_IN_CANDIDATES -> 2L,
      RECONCILIATION_ONLY_IN_CANONICAL -> 1L,
      RECONCILIATION_UNEXPLAINED_REPEAT -> 3L,
      RECONCILIATION_DANGLING_CANDIDATE -> 4L
    )
    assertEquals(IntegrityViolationV2.reconciliationConsistency(r, totals), Vector.empty)
    Vector(
      RECONCILIATION_ONLY_IN_CANDIDATES -> "onlyInCandidates",
      RECONCILIATION_ONLY_IN_CANONICAL -> "onlyInCanonical",
      RECONCILIATION_UNEXPLAINED_REPEAT -> "unexplainedRepeatedCandidates",
      RECONCILIATION_DANGLING_CANDIDATE -> "danglingCandidates"
    ).foreach { (c, field) =>
      val found = IntegrityViolationV2.reconciliationConsistency(r, totals.updated(c, 99L))
      assertEquals(found.map(_.field), Vector(field))
      val missing = IntegrityViolationV2.reconciliationConsistency(r, totals - c)
      assertEquals(missing.map(_.field), Vector(field))
    }
    val clean = reconciliation.copy(
      onlyInCandidates = 0,
      onlyInCanonical = 0,
      unexplainedRepeatedCandidates = 0,
      danglingCandidates = 0
    )
    assertEquals(IntegrityViolationV2.reconciliationConsistency(clean, Map.empty), Vector.empty)
