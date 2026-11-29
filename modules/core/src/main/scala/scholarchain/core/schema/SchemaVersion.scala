package scholarchain.core.schema

/** A wire schema version, `<record>-v<major>` (style of README:2514, `evidence-v1`).
  *
  * THE version-compatibility and unknown-field policy (single place; human ruling: no minor-version
  * redesign in v1):
  *   - Every top-level record line carries a top-level `schemaVersion` key.
  *   - A reader accepts EXACTLY the one version it declares (for example `work-v1`). A missing,
  *     non-string, other-major, other-record or differently cased version is rejected with
  *     `UNSUPPORTED_SCHEMA_VERSION`.
  *   - Within one major version only `Option` fields with a `None` default may be added. Old
  *     readers ignore them; new readers read their absence as `None`.
  *   - Unknown keys are IGNORED and their values are LOST (ScholarJson `allowUnknownKeys = true`):
  *     re-encoding a decoded record drops them. Because versions are major-only, a reader cannot
  *     tell a newer optional field from a misspelled one, so a misspelled OPTIONAL key silently
  *     loses data. A misspelled REQUIRED key fails the read. Producers must therefore encode
  *     through the shared codecs, never by hand.
  *   - Removing or renaming a field, changing a type or meaning, or changing a stable-ID formula
  *     needs a new major version and is BREAKING for every consumer module.
  *   - Golden wire files are frozen per version.
  */
opaque type SchemaVersion = String

object SchemaVersion:
  private val Pattern = "[a-z][a-z0-9-]*-v[1-9][0-9]*".r

  def parse(s: String): Either[String, SchemaVersion] =
    if Pattern.matches(s) then Right(s) else Left(s"malformed schema version '$s'")

  private def v1(record: String): SchemaVersion = s"$record-v1"
  private def v2(record: String): SchemaVersion = s"$record-v2"

  extension (v: SchemaVersion) def value: String = v

  val Work: SchemaVersion = v1("work")
  val AuthorMention: SchemaVersion = v1("author-mention")
  val PublicationTeam: SchemaVersion = v1("publication-team")
  val Authorship: SchemaVersion = v1("authorship")
  val CoauthorPairCandidate: SchemaVersion = v1("coauthor-pair-candidate")
  val CoauthorEdge: SchemaVersion = v1("coauthor-edge")
  val MatchDecision: SchemaVersion = v1("match-decision")
  val RunManifest: SchemaVersion = v1("run-manifest")
  val CanonicalResearcher: SchemaVersion = v1("canonical-researcher")
  val IdentityLink: SchemaVersion = v1("identity-link")
  val ResearcherMetrics: SchemaVersion = v1("researcher-metrics")
  val Venue: SchemaVersion = v1("venue")
  val Institution: SchemaVersion = v1("institution")
  val Topic: SchemaVersion = v1("topic")
  val GraphNode: SchemaVersion = v1("graph-node")
  val GraphEdge: SchemaVersion = v1("graph-edge")
  val EvidenceItem: SchemaVersion = v1("evidence")
  val EvidenceBundle: SchemaVersion = v1("evidence-bundle")
  val QueryPlan: SchemaVersion = v1("query-plan")
  val AnswerClaim: SchemaVersion = v1("answer-claim")
  val AnswerResponse: SchemaVersion = v1("answer-response")
  // Phase 4
  val SourceWork: SchemaVersion = v1("source-work")
  val SourcePerson: SchemaVersion = v1("source-person")
  val DblpWorkMetadata: SchemaVersion = v1("dblp-work-metadata")
  val ExactIdentifierGroup: SchemaVersion = v1("exact-identifier-group")
  val MatchCandidate: SchemaVersion = v1("match-candidate")
  val CandidateSignature: SchemaVersion = v1("candidate-signature")
  val CandidateBlock: SchemaVersion = v1("candidate-block")
  val CandidateBlockMember: SchemaVersion = v1("candidate-block-member")
  val BlockingExclusion: SchemaVersion = v1("blocking-exclusion")
  // Phase 6 (Spark analytics; all additive; no Phase 4/5 record changes meaning)
  val WindowDefinition: SchemaVersion = v1("window-definition")
  val MentionResolution: SchemaVersion = v1("mention-resolution")
  val MentionDecisionLink: SchemaVersion = v1("mention-decision-link")
  val ResearcherNode: SchemaVersion = v1("researcher-node")
  val WorkNode: SchemaVersion = v1("work-node")
  val AuthorMentionNode: SchemaVersion = v1("author-mention-node")
  val AuthoredEdge: SchemaVersion = v1("authored-edge")
  val CollaborationMetrics: SchemaVersion = v1("researcher-collaboration-metrics")
  val MaximumTeamWork: SchemaVersion = v1("maximum-team-work")
  val CoauthoredWithEdge: SchemaVersion = v1("coauthored-with-edge")
  val CoauthorEdgeSupport: SchemaVersion = v1("coauthor-edge-support")
  val CappedWork: SchemaVersion = v1("capped-work")
  val GraphCoverage: SchemaVersion = v1("graph-coverage")
  val PairReconciliation: SchemaVersion = v1("pair-reconciliation")
  val IntegrityViolation: SchemaVersion = v1("graph-integrity-violation")
  val StageCount: SchemaVersion = v1("stage-count")
  val ComponentMembership: SchemaVersion = v1("component-membership")
  val ComponentSummary: SchemaVersion = v1("component-summary")
  val CommunityMembership: SchemaVersion = v1("community-membership")
  val Community: SchemaVersion = v1("community")
  val CrossCommunityEdge: SchemaVersion = v1("cross-community-edge")
  val BridgeMeasure: SchemaVersion = v1("bridge-measure")
  val KCore: SchemaVersion = v1("k-core")
  val PathEvidence: SchemaVersion = v1("path-evidence")
  val PathStatistics: SchemaVersion = v1("path-statistics")
  val TemporalDelta: SchemaVersion = v1("temporal-delta")
  val SemanticSummary: SchemaVersion = v1("semantic-summary")
  val ExportManifest: SchemaVersion = v1("export-manifest")
  // SPEC-P6-SCALE-V2 (Phase 6): new versions; every v1 above stays frozen
  val IntegrityViolationV2: SchemaVersion = v2("graph-integrity-violation")
  val ExportManifestV2: SchemaVersion = v2("export-manifest")
  val FileChecksum: SchemaVersion = v1("file-checksum")
  val GraphEdgeV2: SchemaVersion = v2("graph-edge")
  val GraphEdgeEvidence: SchemaVersion = v1("graph-edge-evidence")
  // SPEC-P6-UPSTREAM-LINKS (Phase 6, HA8): additive upstream contracts
  val WorkLink: SchemaVersion = v1("work-link")
  val SourceRefMembership: SchemaVersion = v1("source-ref-membership")
  val AuthorshipAffiliation: SchemaVersion = v1("authorship-affiliation")
  // Phase 6 repair-01 (jobs 4, 9 and 11): additive contracts; every version above stays frozen
  val ComponentWindowSummary: SchemaVersion = v1("component-window-summary")
  val ResearcherStructureChange: SchemaVersion = v1("researcher-structure-change")
  val WindowPartitionComparison: SchemaVersion = v1("window-partition-comparison")
  val ConsumerHandoffManifest: SchemaVersion = v1("consumer-handoff-manifest")
  // Phase 7 (storage adapters and loading): additive contracts; every version above stays frozen
  /** Manifest of the JSON Lines exchange artifact a Spark converter writes for storage. */
  val LoadExchangeManifest: SchemaVersion = v1("load-exchange-manifest")
  val RunLedgerEntry: SchemaVersion = v1("run-ledger-entry")
  val ArtifactRecord: SchemaVersion = v1("artifact-record")
  val EntityLinkEntry: SchemaVersion = v1("entity-link-entry")
  val QuerySession: SchemaVersion = v1("query-session")
