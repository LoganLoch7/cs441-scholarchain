package scholarchain.core.p6

import scholarchain.core.P6Fixtures
import scholarchain.core.P6Fixtures.*
import scholarchain.core.enums.{GraphCompleteness, TemporalLimitation}
import scholarchain.core.model.{CappedWork, GraphCoverage, WindowDefinition}
import scholarchain.core.time.{TimeWindow, WindowInclusionRule, WindowKey, WindowSpec}

/** D6 window contract: inclusion rule, window key, labels, comparability, partitions, population.
  */
class AnalyticsWindowSuite extends munit.FunSuite:
  private val rule = WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1
  private def keyOf(s: Int, e: Int): WindowKey = WindowKey.of(rule, TimeWindow(s, e)).toOption.get

  test("valid-year-inclusive-v1 includes valid years in [start, end] and never an unknown year"):
    val w = TimeWindow(2015, 2020)
    assert(rule.includes(w, Some(2015)) && rule.includes(w, Some(2020)))
    assert(!rule.includes(w, Some(2014)) && !rule.includes(w, Some(2021)))
    assert(!rule.includes(w, None))
    assert(!allYears.includes(None))

  test("window key formula, parse and accessors"):
    val k = keyOf(2015, 2026)
    assertEquals(k.value, "window:valid-year-inclusive-v1:2015-2026")
    assertEquals(k.window, TimeWindow(2015, 2026))
    assertEquals(k.rule, rule)
    assert(WindowKey.parse("window:valid-year-inclusive-v1:2020-2015").isLeft)
    assert(WindowKey.parse("window:other-rule-v9:2015-2020").isLeft)
    assert(WindowKey.parse("window:valid-year-inclusive-v1:02015-2020").isLeft)
    assert(WindowKey.parse("window:valid-year-inclusive-v1:2015,2020").isLeft)
    assert(WindowKey.of(rule, TimeWindow(2020, 2015)).isLeft)

  test("the widest window is 'all known years'; 'all time' is rejected in any case"):
    assertEquals(allYears.label, "all known years")
    assert(allYears.isAllKnownYears)
    assert(WindowSpec.of(rule, TimeWindow(2015, 2026), "All Time").isLeft)
    assert(WindowSpec.of(rule, TimeWindow(2015, 2026), "data of all time").isLeft)
    assert(WindowSpec.of(rule, TimeWindow(2015, 2026), " ").isLeft)

  test("a spec whose key does not match its years or rule is rejected"):
    val bad = allYears.copy(endYear = 2025)
    assert(WindowSpec.validate(bad, "w").exists(_.field == "w.windowKey"))

  test("comparability: same rule, same width, disjoint"):
    assertEquals(WindowKey.comparability(early.windowKey, late.windowKey), Vector.empty)
    assert(WindowKey.comparable(early.windowKey, late.windowKey))
    assertEquals(
      WindowKey.comparability(keyOf(2015, 2020), keyOf(2021, 2022)),
      Vector(TemporalLimitation.DIFFERENT_WIDTH)
    )
    assertEquals(
      WindowKey.comparability(keyOf(2015, 2020), keyOf(2018, 2023)),
      Vector(TemporalLimitation.OVERLAPPING_WINDOWS)
    )
    assertEquals(
      WindowKey.comparability(early.windowKey, early.windowKey),
      Vector(TemporalLimitation.SAME_WINDOW)
    )

  test("additivity only over a gap-free, non-overlapping partition with the same rule"):
    assert(WindowKey.isPartition(Vector(late.windowKey, early.windowKey), allYears.windowKey))
    assert(!WindowKey.isPartition(Vector(early.windowKey), allYears.windowKey))
    assert(!WindowKey.isPartition(Vector(keyOf(2015, 2021), late.windowKey), allYears.windowKey))
    assert(!WindowKey.isPartition(Vector(keyOf(2015, 2019), late.windowKey), allYears.windowKey))
    assert(!WindowKey.isPartition(Vector.empty, allYears.windowKey))

  test("window population: in + unknown year + outside = canonical works"):
    assertEquals(WindowDefinition.validate(windowDefinition), Vector.empty)
    val wrong = windowDefinition.copy(excludedUnknownYear = 1)
    assert(WindowDefinition.validate(wrong).exists(_.field == "canonicalWorks"))

  test("'all known years' leaves no known-year work outside"):
    val outside = windowDefinition.copy(worksInWindow = 7, worksOutsideWindow = 1)
    assert(WindowDefinition.validate(outside).exists(_.field == "worksOutsideWindow"))
    val narrow = windowDefinition.copy(window = early, worksInWindow = 7, worksOutsideWindow = 1)
    assertEquals(WindowDefinition.validate(narrow), Vector.empty)

  test("coverage: COMPLETE iff no capped work; capped works always exclude pairs"):
    assertEquals(GraphCoverage.validate(coverage), Vector.empty)
    val claimsComplete = coverage.copy(graphCompleteness = GraphCompleteness.COMPLETE)
    assert(GraphCoverage.validate(claimsComplete).exists(_.field == "graphCompleteness"))
    val complete = coverage.copy(
      graphCompleteness = GraphCompleteness.COMPLETE,
      worksCapped = 0,
      resolvedWorkPairsCapped = 0
    )
    assertEquals(GraphCoverage.validate(complete), Vector.empty)
    val noPairs = coverage.copy(resolvedWorkPairsCapped = 0)
    assert(GraphCoverage.validate(noPairs).exists(_.field == "resolvedWorkPairsCapped"))
    assertEquals(GraphCoverage.completenessFor(0), GraphCompleteness.COMPLETE)
    assertEquals(GraphCoverage.completenessFor(3), GraphCompleteness.INCOMPLETE_EXPANSION_CAP)

  test("a capped work exceeds the cap, lies in the window and excludes C(n, 2) pairs"):
    assertEquals(CappedWork.validate(cappedWork), Vector.empty)
    assert(CappedWork.validate(cappedWork.copy(distinctResolvedResearchers = 4)).nonEmpty)
    assert(CappedWork.validate(cappedWork.copy(excludedResolvedPairs = 9)).nonEmpty)
    val outside = cappedWork.copy(windowKey = P6Fixtures.early.windowKey)
    assert(CappedWork.validate(outside).exists(_.field == "year"))
