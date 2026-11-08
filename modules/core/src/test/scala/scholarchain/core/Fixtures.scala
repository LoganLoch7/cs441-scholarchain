package scholarchain.core

import scala.io.Source

import scholarchain.core.enums.{MatchOutcome, SourceType}
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.core.time.TimeWindow
import scholarchain.core.validation.{Normalize, SourceText, SourceYear}

/** Synthetic fixtures. Every identifier below is invented for tests (README-style example keys);
  * none names a real record. The ORCID iD 0000-0002-1825-0097 is ORCID's published documentation
  * example.
  */
object Fixtures:
  def right[A](e: Either[String, A]): A = e.fold(err => throw AssertionError(err), identity)

  def golden(name: String): String =
    val src = Source.fromResource(s"wire/v1/$name.json")(using scala.io.Codec.UTF8)
    try src.mkString.stripSuffix("\n")
    finally src.close()

  val runId: RunId = right(RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab"))
  val upstreamRunId: RunId = right(RunId.parse("run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"))

  val dblpKey = "conf/example/Example2024"
  val dblpRecord: SourceRecordId = right(SourceRecordId.of(SourceType.DBLP, dblpKey))
  val workId: WorkId = right(WorkId.dblp(dblpKey))

  val dblpProvenance: Provenance = Provenance(
    SourceType.DBLP,
    sourceRecordId = Some(dblpRecord),
    snapshot = Some("fixture-snapshot-1"),
    inputRunIds = Vector.empty,
    step = "hadoop.dblp-extract",
    stepVersion = "0.1.0",
    runId = runId
  )

  val derivedProvenance: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(upstreamRunId),
    supportRef = Some("support:coauthor-fixture"),
    step = "spark.coauthor-graph",
    stepVersion = "0.1.0",
    policyVersion = Some("er-v1"),
    runId = runId
  )

  def mentionId(position: Int): AuthorMentionId = right(AuthorMentionId.of(workId, position))

  def mention(position: Int, name: String): AuthorMention =
    AuthorMention(
      mentionId(position),
      workId,
      position,
      name,
      Normalize.name(name),
      Vector.empty,
      dblpProvenance
    )

  val title = "Graph-Based Collaboration: A Study"

  val work: WorkRecord = WorkRecord(
    workId = workId,
    source = SourceType.DBLP,
    sourceRecordId = dblpRecord,
    title = title,
    normalizedTitle = Normalize.title(title),
    year = Some(SourceYear("2024", Some(2024))),
    doi = Some(SourceText("10.1234/EXAMPLE", Some("10.1234/example"))),
    authors = Vector(mention(1, "Ada Example"), mention(2, "Bö Sample")),
    externalIds = Vector.empty,
    findings = Vector.empty,
    provenance = dblpProvenance
  )

  val orcidResearcher: ResearcherId = right(ResearcherId.fromValidatedOrcid("0000-0002-1825-0097"))
  val scResearcher: ResearcherId = ResearcherId.scholarChain("er-v1", mentionId(1))
  val window: TimeWindow = TimeWindow(2015, 2026)

  val pair: CanonicalPair = CanonicalPair.of(scResearcher, orcidResearcher).get

  val edge: CoauthorEdge = CoauthorEdge(
    edgeId = CoauthorEdgeId.of(pair, window, "er-v1"),
    researcherA = pair.a,
    researcherB = pair.b,
    window = window,
    jointPublicationCount = 3,
    firstCollaborationYear = 2016,
    lastCollaborationYear = 2024,
    representativeWorkIds = Vector(workId),
    policyVersion = "er-v1",
    provenance = derivedProvenance
  )

  val candidate: CoauthorPairCandidate = CoauthorPairCandidate(
    workId,
    Some(2024),
    mentionId(1),
    1,
    mentionId(2),
    2,
    dblpProvenance
  )

  val mentionRef: StableRef = right(StableRef.parse(mentionId(1).value))
  val orcidRef: StableRef = right(StableRef.parse(orcidResearcher.value))

  val matchDecision: MatchDecision = MatchDecision(
    decisionId = MatchDecisionId.of(mentionRef, orcidRef, "er-v1", runId),
    sourceId = mentionRef,
    targetId = orcidRef,
    features = Map("nameSimilarity" -> 0.97, "coauthorOverlap" -> 0.5),
    rulesFired = Vector("exact-orcid"),
    decision = MatchOutcome.ACCEPTED,
    confidence = 0.95,
    reasonCodes = Vector("ORCID_MATCH"),
    policyVersion = "er-v1",
    decidedAt = "2026-11-07T12:00:00Z",
    runId = runId,
    provenance = derivedProvenance.copy(step = "er.match", supportRef = None)
  )

  val manifest: RunManifest = RunManifest(
    runId = runId,
    parentRunIds = Vector.empty,
    step = "hadoop.dblp-extract",
    stepVersion = "0.1.0",
    codeRevision = "0123456789abcdef0123456789abcdef01234567",
    configVersion = 1,
    configHash = "sha256:e55e74942644bbaa62a416dfbb15e22e466667011e0bea0be15207b4decb65e5",
    inputs = Vector(
      DatasetInput(
        SourceType.DBLP,
        "fixture-snapshot-1",
        "sha256:e55e74942644bbaa62a416dfbb15e22e466667011e0bea0be15207b4decb65e5",
        "s3://example-raw/dblp/fixture.xml.gz"
      )
    ),
    parameters = Map("subset" -> "fixture"),
    outputSchemaVersions = Vector("work-v1", "author-mention-v1"),
    createdAt = "2026-11-07T12:00:00Z"
  )
