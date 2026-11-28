package scholarchain.core.p6

import scholarchain.core.Fixtures
import scholarchain.core.P6Fixtures.{allYears, decisionLink, early, late, lpaParameters, ref}
import scholarchain.core.enums.{DataScope, DecisionLinkRole}
import scholarchain.core.model.{MentionDecisionLink, SparkRunParameters}

/** SPEC-P6-SCALE-V2 section 6 and the Q1 ruling: field-level decision-link counter predicate and
  * the optional Spark run parameters.
  */
class ScaleSmallItemsSuite extends munit.FunSuite:
  private val counterparts = Vector(
    "mention:dblp:conf/example/Example2024#2" -> true,
    "mention:dblp:conf/example/Example2024#0" -> false,
    "mention:not-a-work#2" -> false,
    Fixtures.scResearcher.value -> false,
    Fixtures.orcidResearcher.value -> false,
    "openalex-author:A123" -> false
  )

  test("field-level predicate: truth table over every role and counterpart form"):
    for role <- DecisionLinkRole.values; (c, wellFormedMention) <- counterparts do
      val expected =
        role == DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE && wellFormedMention
      assertEquals(
        MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(role, c),
        expected,
        s"$role $c"
      )

  test("the record predicate agrees with the field-level predicate"):
    for role <- DecisionLinkRole.values; (c, _) <- counterparts do
      val link = decisionLink.copy(linkRole = role, counterpartId = ref(c))
      assertEquals(
        MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(link),
        MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(role, c),
        s"$role $c"
      )

  private val params = SparkRunParameters(
    windows = Vector(allYears, early, late),
    maxPairExpansionTeamSize = 50,
    representativeWorkLimit = 5,
    maximumTeamRepresentativeLimit = 5,
    componentIterationCap = 50,
    kcoreIterationCap = 50,
    community = lpaParameters,
    pathMaxDepth = 6,
    pathSampleSize = 64,
    pathSampleSeed = 20261111L,
    effectiveDiameterPercentile = 0.9,
    dataScope = DataScope.REAL_SAMPLE,
    scratchCandidate = true
  )

  test("optional keys are absent by default, so legacy (i08-shaped) parameters round-trip"):
    val m = SparkRunParameters.toParameters(params)
    assert(!m.contains(SparkRunParameters.Keys.RowsPerFile))
    assert(!m.contains(SparkRunParameters.Keys.EdgeEvidenceRepresentativeLimit))
    assertEquals(SparkRunParameters.fromParameters(m), Right(params))

  test("optional keys round-trip when present and are validated"):
    val withKeys =
      params.copy(rowsPerFile = Some(500000L), edgeEvidenceRepresentativeLimit = Some(8))
    val m = SparkRunParameters.toParameters(withKeys)
    assertEquals(m(SparkRunParameters.Keys.RowsPerFile), "500000")
    assertEquals(m(SparkRunParameters.Keys.EdgeEvidenceRepresentativeLimit), "8")
    assertEquals(SparkRunParameters.fromParameters(m), Right(withKeys))
    assertEquals(SparkRunParameters.validate(withKeys), Vector.empty)
    val f = (p: SparkRunParameters) => SparkRunParameters.validate(p).map(_.field).toSet
    assert(f(params.copy(rowsPerFile = Some(0L)))("rowsPerFile"))
    assert(
      f(params.copy(edgeEvidenceRepresentativeLimit = Some(0)))("edgeEvidenceRepresentativeLimit")
    )
    assert(
      f(params.copy(edgeEvidenceRepresentativeLimit = Some(33)))("edgeEvidenceRepresentativeLimit")
    )
    assertEquals(f(params.copy(edgeEvidenceRepresentativeLimit = Some(32))), Set.empty[String])

  test("a present but malformed optional key is a finding"):
    val m = SparkRunParameters.toParameters(params)
    val bad = SparkRunParameters.fromParameters(m.updated(SparkRunParameters.Keys.RowsPerFile, "x"))
    assertEquals(bad.left.map(_.map(_.field).toSet), Left(Set("parameters.spark.rowsPerFile")))
    val bad2 = SparkRunParameters.fromParameters(
      m.updated(SparkRunParameters.Keys.EdgeEvidenceRepresentativeLimit, "8.5")
    )
    assertEquals(
      bad2.left.map(_.map(_.field).toSet),
      Left(Set("parameters.spark.edgeEvidenceRepresentativeLimit"))
    )
