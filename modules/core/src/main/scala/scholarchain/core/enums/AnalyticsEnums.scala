package scholarchain.core.enums

import scholarchain.core.json.ScholarJson

// Phase 6 analytics enums (human rulings D1-D9, 2026-11-11). Wire value = case name, as for every
// other core enum. Adding a value is additive; renaming or removing one is BREAKING.

/** Whether an author mention maps to an issued ResearcherId.
  *
  * RESOLVED means "member of exactly one canonical researcher", whatever that researcher's
  * `identityStatus` is (ACCEPTED, UNRESOLVED or CONFLICT; D2: no merge, no promotion). It is NOT a
  * claim that the person is verified; the identity uncertainty travels in `identityStatus` and
  * `identityConfidence`. UNRESOLVED mentions are observed authorship only, never a verified person
  * (D1).
  */
enum MentionResolutionStatus:
  case RESOLVED, UNRESOLVED

object MentionResolutionStatus:
  given ScholarJson.ReadWriter[MentionResolutionStatus] =
    ScholarJson.enumReadWriter("MentionResolutionStatus", MentionResolutionStatus.values)

/** Why a mention is UNRESOLVED. AMBIGUOUS_MEMBERSHIP (the mention is listed by two or more
  * canonical researchers) is also an integrity violation that the producing stage must report.
  */
enum UnresolvedReason:
  case NOT_IN_ANY_CANONICAL_RESEARCHER, AMBIGUOUS_MEMBERSHIP

object UnresolvedReason:
  given ScholarJson.ReadWriter[UnresolvedReason] =
    ScholarJson.enumReadWriter("UnresolvedReason", UnresolvedReason.values)

/** D7: a window's graph is COMPLETE when no work of the window was excluded from pair expansion;
  * otherwise every graph output of that window is INCOMPLETE_EXPANSION_CAP.
  */
enum GraphCompleteness:
  case COMPLETE, INCOMPLETE_EXPANSION_CAP

object GraphCompleteness:
  given ScholarJson.ReadWriter[GraphCompleteness] =
    ScholarJson.enumReadWriter("GraphCompleteness", GraphCompleteness.values)

/** Status of an iterative computation with an iteration cap (components, k-core). Only CONVERGED
  * values are exact; UNCONVERGED values are never published as exact.
  */
enum ConvergenceStatus:
  case CONVERGED, UNCONVERGED

object ConvergenceStatus:
  given ScholarJson.ReadWriter[ConvergenceStatus] =
    ScholarJson.enumReadWriter("ConvergenceStatus", ConvergenceStatus.values)

/** Termination of community label propagation ([[scholarchain.core.model.LabelPropagation]]).
  *
  * CONVERGED means only that the assignment reached a stable fixed point of the update rule of the
  * row's algorithmVersion (one update, or one label-propagation-v2 round, changed no label); for
  * label-propagation-v2 that is also a fixed point of the label-propagation-v1 update rule
  * evaluated in exact arithmetic (core SPEC-P6-LPA-V2). Label propagation is a heuristic:
  * convergence is NOT proof of an optimal, exact or unique partition, and no community is claimed
  * to equal a component or a clique.
  *
  * CYCLE_DETECTED and CAP_REACHED are nonconvergence. The Phase 6 acceptance gate requires
  * convergence: each unconverged window yields one `COMMUNITY_UNCONVERGED` integrity violation and
  * fails the gate. Labels of such a run may be retained as diagnostics carrying their status, but
  * they are NOT accepted community results and must never be presented as communities
  * ([[scholarchain.core.model.LabelPropagation.isAcceptedResult]]).
  *
  * label-propagation-v2 has no CYCLE_DETECTED outcome: a repeated v2 assignment is an invariant
  * failure that fails the run before export, and `Community.validate` rejects a v2 row with status
  * CYCLE_DETECTED. A v2 window ends CONVERGED or CAP_REACHED.
  */
enum CommunityStatus:
  case CONVERGED, CYCLE_DETECTED, CAP_REACHED

object CommunityStatus:
  given ScholarJson.ReadWriter[CommunityStatus] =
    ScholarJson.enumReadWriter("CommunityStatus", CommunityStatus.values)

/** Where a community assignment came from. INJECTED_FIXTURE assignments exist only to test bridge
  * measures independently of the community algorithm (D7) and are never real results.
  */
enum CommunityAssignmentSource:
  case LABEL_PROPAGATION, INJECTED_FIXTURE

object CommunityAssignmentSource:
  given ScholarJson.ReadWriter[CommunityAssignmentSource] =
    ScholarJson.enumReadWriter("CommunityAssignmentSource", CommunityAssignmentSource.values)

/** Outcome of a bounded shortest-path search between two researchers. */
enum PathStatus:
  case FOUND, NOT_WITHIN_BOUND, DIFFERENT_COMPONENT

object PathStatus:
  given ScholarJson.ReadWriter[PathStatus] =
    ScholarJson.enumReadWriter("PathStatus", PathStatus.values)

/** How path statistics were computed: BFS from a seeded sample of sources, or from every source of
  * the scope (the only method that may publish an exact diameter).
  */
enum PathStatisticsMethod:
  case SAMPLED_SOURCES, EXACT_ALL_SOURCES

object PathStatisticsMethod:
  given ScholarJson.ReadWriter[PathStatisticsMethod] =
    ScholarJson.enumReadWriter("PathStatisticsMethod", PathStatisticsMethod.values)

/** The participation coefficient is undefined for a node of degree 0 (never NaN on the wire). */
enum ParticipationStatus:
  case DEFINED, UNDEFINED_ZERO_DEGREE

object ParticipationStatus:
  given ScholarJson.ReadWriter[ParticipationStatus] =
    ScholarJson.enumReadWriter("ParticipationStatus", ParticipationStatus.values)

/** Weighting of k_is and k_i in the participation coefficient. */
enum ParticipationWeighting:
  case UNWEIGHTED_EDGE_COUNT, WEIGHTED_JOINT_PUBLICATIONS

object ParticipationWeighting:
  given ScholarJson.ReadWriter[ParticipationWeighting] =
    ScholarJson.enumReadWriter("ParticipationWeighting", ParticipationWeighting.values)

/** Classification of one Hadoop coauthor-pair candidate during reconciliation (D7). Precedence is
  * fixed by [[scholarchain.core.model.PairReconciliation.classify]].
  */
enum PairCandidateClass:
  case DUPLICATE_WORK_LINE, UNRESOLVED_ENDPOINT, SAME_RESEARCHER, CAPPED_WORK, ELIGIBLE

object PairCandidateClass:
  given ScholarJson.ReadWriter[PairCandidateClass] =
    ScholarJson.enumReadWriter("PairCandidateClass", PairCandidateClass.values)

enum ReconciliationStatus:
  case RECONCILED, UNEXPLAINED_DIFFERENCE

object ReconciliationStatus:
  given ScholarJson.ReadWriter[ReconciliationStatus] =
    ScholarJson.enumReadWriter("ReconciliationStatus", ReconciliationStatus.values)

/** Stable codes of graph integrity violations. Every one of them fails the producing run's gate. */
enum IntegrityViolationCode:
  case UNEXPLAINED_PAIR_DIFFERENCE, DANGLING_ENDPOINT, MENTION_IN_MULTIPLE_RESEARCHERS,
    CONFLICTING_DUPLICATE_WORK_LINE, WINDOW_POPULATION_MISMATCH, METRIC_INVARIANT_VIOLATED,
    UNCONVERGED_OUTPUT, EXPANSION_CAP_INCOMPLETE

  /** A referenced identifier fails its form or parse check (for example a match decision whose
    * `sourceId`/`targetId` fails `MentionDecisionLink.counterpartFormError`). Distinct from
    * DANGLING_ENDPOINT, which is a WELL-FORMED reference to a record that does not exist. The
    * violation's `subjectId` is the record CARRYING the malformed reference (for example the
    * `matchDecisionId`), never the malformed value itself; `count` is the number of malformed
    * references found on that subject; the detail names the field (bounded, at most 256
    * characters).
    */
  case MALFORMED_REFERENCE

  /** Community label propagation of a window ended CYCLE_DETECTED or CAP_REACHED (no stable fixed
    * point). One row per unconverged window: `windowKey = Some(window)`, `subjectId = None`,
    * `count = 1`, detail exactly [[scholarchain.core.model.LabelPropagation.nonconvergenceDetail]].
    * Fails the Phase 6 acceptance gate; the window's community labels are diagnostics only.
    *
    * label-propagation-v2 (core SPEC-P6-LPA-V2): only CAP_REACHED; a repeated v2 assignment is an
    * invariant failure that fails the run before export, never a CYCLE_DETECTED row.
    *
    * A dedicated code rather than UNCONVERGED_OUTPUT: gate reasons are listed per code, and
    * UNCONVERGED_OUTPUT already covers components, k-core and path statistics, whose status is a
    * plain CONVERGED/UNCONVERGED; community nonconvergence has two distinct causes and was not a
    * gate failure before human authorization HA2, so it is kept separately traceable.
    */
  case COMMUNITY_UNCONVERGED

object IntegrityViolationCode:
  given ScholarJson.ReadWriter[IntegrityViolationCode] =
    ScholarJson.enumReadWriter("IntegrityViolationCode", IntegrityViolationCode.values)

/** D4: the real pinned sample and synthetic fixtures are labelled distinctly. */
enum DataScope:
  case REAL_SAMPLE, SYNTHETIC_FIXTURE

object DataScope:
  given ScholarJson.ReadWriter[DataScope] =
    ScholarJson.enumReadWriter("DataScope", DataScope.values)

/** Why two windows (or two values) cannot be compared. */
enum TemporalLimitation:
  case DIFFERENT_INCLUSION_RULE, DIFFERENT_WIDTH, OVERLAPPING_WINDOWS, SAME_WINDOW,
    INCOMPLETE_GRAPH, UNCONVERGED_INPUT, DIFFERENT_METRIC_VERSION

object TemporalLimitation:
  given ScholarJson.ReadWriter[TemporalLimitation] =
    ScholarJson.enumReadWriter("TemporalLimitation", TemporalLimitation.values)

/** Document types of semantic summaries; `token` enters the ChunkId formula. */
enum SummaryDocumentType(val token: String):
  case RESEARCHER_PROFILE extends SummaryDocumentType("researcher-profile")
  case WORK_SUMMARY extends SummaryDocumentType("work-summary")
  case COMPONENT_PROFILE extends SummaryDocumentType("component-profile")
  case COMMUNITY_PROFILE extends SummaryDocumentType("community-profile")
  case PATH_EXPLANATION extends SummaryDocumentType("path-explanation")
  case TEMPORAL_COMPARISON extends SummaryDocumentType("temporal-comparison")

object SummaryDocumentType:
  given ScholarJson.ReadWriter[SummaryDocumentType] =
    ScholarJson.enumReadWriter("SummaryDocumentType", SummaryDocumentType.values)

/** D9: what an exported table is. ANALYTICAL_PARQUET is Phase 6 output for Spark/Athena-style
  * analysis; SERVICE_NATIVE_LOAD is a service's own load format (Phase 7 conversion work).
  */
enum OutputKind:
  case ANALYTICAL_PARQUET, SERVICE_NATIVE_LOAD

object OutputKind:
  given ScholarJson.ReadWriter[OutputKind] =
    ScholarJson.enumReadWriter("OutputKind", OutputKind.values)

/** Intended downstream consumers of an exported table. */
enum ConsumerTarget:
  case NEPTUNE, DYNAMODB, S3_VECTORS, S3_ANALYTICS, OPENSEARCH

object ConsumerTarget:
  given ScholarJson.ReadWriter[ConsumerTarget] =
    ScholarJson.enumReadWriter("ConsumerTarget", ConsumerTarget.values)

/** Whether the table has been converted into the consumer's own format. */
enum ConsumerFormatStatus:
  case NOT_CONVERTED, CONVERTED

object ConsumerFormatStatus:
  given ScholarJson.ReadWriter[ConsumerFormatStatus] =
    ScholarJson.enumReadWriter("ConsumerFormatStatus", ConsumerFormatStatus.values)

/** Whether the consumer's requirements were verified against the table (VERIFIED needs a
  * verification reference). There is deliberately no "ready" value.
  */
enum ConsumerVerificationStatus:
  case UNVERIFIED, VERIFIED

object ConsumerVerificationStatus:
  given ScholarJson.ReadWriter[ConsumerVerificationStatus] =
    ScholarJson.enumReadWriter("ConsumerVerificationStatus", ConsumerVerificationStatus.values)

/** Role of an identifier column in an exported table. */
enum KeyRole:
  case PRIMARY_ID, FOREIGN_KEY

object KeyRole:
  given ScholarJson.ReadWriter[KeyRole] = ScholarJson.enumReadWriter("KeyRole", KeyRole.values)

/** Role of a match decision linked to a resolved mention (mention-decision-link-v1):
  *
  *   - JOINED: ACCEPTED decision whose both endpoints are established, from the shared contracts,
  *     as belonging to the mention's researcher;
  *   - ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE: ACCEPTED evidence naming the mention whose
  *     counterpart's researcher membership cannot be established from the shared contracts. It is
  *     NOT a verified join;
  *   - CONFLICTING: CONFLICT decision naming the mention (identity uncertainty, never a join).
  */
enum DecisionLinkRole:
  case JOINED, ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE, CONFLICTING

object DecisionLinkRole:
  given ScholarJson.ReadWriter[DecisionLinkRole] =
    ScholarJson.enumReadWriter("DecisionLinkRole", DecisionLinkRole.values)

// ---- SPEC-P6-SCALE-V2 (Phase 6) ----

/** Whether a field of a graph-integrity-violation-v2 row must be present or absent for a cause. */
enum FieldPresence:
  case REQUIRED, ABSENT

  def accepts(present: Boolean): Boolean = (this == REQUIRED) == present

/** Registered cause of a graph-integrity-violation-v2 row (SPEC-P6-SCALE-V2 section 3.3). The wire
  * value is `token` (`<producer>.<check>`, lowercase kebab segments, at most 64 characters), not
  * the case name; an unknown token is `UNKNOWN_ENUM_VALUE` (fail closed). Each cause fixes its code
  * and whether `windowKey`, `scope` and `subjectId` are present. Adding a cause is additive;
  * readers built before it reject rows that carry it.
  */
enum IntegrityCause(
    val token: String,
    val code: IntegrityViolationCode,
    val window: FieldPresence,
    val scope: FieldPresence,
    val subject: FieldPresence
):
  case RECONCILIATION_ONLY_IN_CANDIDATES
      extends IntegrityCause(
        "reconciliation.only-in-candidates",
        IntegrityViolationCode.UNEXPLAINED_PAIR_DIFFERENCE,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED
      )
  case RECONCILIATION_ONLY_IN_CANONICAL
      extends IntegrityCause(
        "reconciliation.only-in-canonical",
        IntegrityViolationCode.UNEXPLAINED_PAIR_DIFFERENCE,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED
      )
  case RECONCILIATION_UNEXPLAINED_REPEAT
      extends IntegrityCause(
        "reconciliation.unexplained-repeat",
        IntegrityViolationCode.UNEXPLAINED_PAIR_DIFFERENCE,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED
      )
  case RECONCILIATION_DANGLING_CANDIDATE
      extends IntegrityCause(
        "reconciliation.dangling-candidate",
        IntegrityViolationCode.DANGLING_ENDPOINT,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED
      )
  case CANONICAL_DANGLING_MEMBER
      extends IntegrityCause(
        "canonical.dangling-member",
        IntegrityViolationCode.DANGLING_ENDPOINT,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED
      )
  case CANONICAL_CONFLICTING_DUPLICATE_WORK_LINE
      extends IntegrityCause(
        "canonical.conflicting-duplicate-work-line",
        IntegrityViolationCode.CONFLICTING_DUPLICATE_WORK_LINE,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED
      )
  case CANONICAL_MENTION_IN_MULTIPLE_RESEARCHERS
      extends IntegrityCause(
        "canonical.mention-in-multiple-researchers",
        IntegrityViolationCode.MENTION_IN_MULTIPLE_RESEARCHERS,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED
      )
  case CANONICAL_MALFORMED_DECISION_REFERENCE
      extends IntegrityCause(
        "canonical.malformed-decision-reference",
        IntegrityViolationCode.MALFORMED_REFERENCE,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED,
        FieldPresence.REQUIRED
      )
  case INVARIANTS_DANGLING_REFERENCE
      extends IntegrityCause(
        "invariants.dangling-reference",
        IntegrityViolationCode.DANGLING_ENDPOINT,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED,
        FieldPresence.REQUIRED
      )
  case INVARIANTS_EDGE_EVIDENCE_COUNT
      extends IntegrityCause(
        "invariants.edge-evidence-count",
        IntegrityViolationCode.METRIC_INVARIANT_VIOLATED,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED,
        FieldPresence.REQUIRED
      )
  case INVARIANTS_EDGE_EVIDENCE_REPRESENTATIVES
      extends IntegrityCause(
        "invariants.edge-evidence-representatives",
        IntegrityViolationCode.METRIC_INVARIANT_VIOLATED,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED,
        FieldPresence.REQUIRED
      )
  case INVARIANTS_EDGE_EVIDENCE_DIGEST
      extends IntegrityCause(
        "invariants.edge-evidence-digest",
        IntegrityViolationCode.METRIC_INVARIANT_VIOLATED,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED,
        FieldPresence.REQUIRED
      )
  case INVARIANTS_EDGE_EVIDENCE_SCOPE
      extends IntegrityCause(
        "invariants.edge-evidence-scope",
        IntegrityViolationCode.METRIC_INVARIANT_VIOLATED,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED,
        FieldPresence.REQUIRED
      )
  case COMPONENTS_UNCONVERGED
      extends IntegrityCause(
        "components.unconverged",
        IntegrityViolationCode.UNCONVERGED_OUTPUT,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT
      )
  case KCORE_UNCONVERGED
      extends IntegrityCause(
        "kcore.unconverged",
        IntegrityViolationCode.UNCONVERGED_OUTPUT,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT
      )
  case PATHS_STATISTICS_TRUNCATED
      extends IntegrityCause(
        "paths.statistics-truncated",
        IntegrityViolationCode.UNCONVERGED_OUTPUT,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT
      )
  case COMMUNITIES_UNCONVERGED
      extends IntegrityCause(
        "communities.unconverged",
        IntegrityViolationCode.COMMUNITY_UNCONVERGED,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT
      )
  case COLLABORATION_EXPANSION_CAP
      extends IntegrityCause(
        "collaboration.expansion-cap",
        IntegrityViolationCode.EXPANSION_CAP_INCOMPLETE,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT
      )
  case TEMPORAL_PARTITION_WORK_COUNT
      extends IntegrityCause(
        "temporal.partition-work-count",
        IntegrityViolationCode.WINDOW_POPULATION_MISMATCH,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT
      )
  case TEMPORAL_PUBLICATION_COUNT_ADDITIVITY
      extends IntegrityCause(
        "temporal.publication-count-additivity",
        IntegrityViolationCode.WINDOW_POPULATION_MISMATCH,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT,
        FieldPresence.ABSENT
      )
  case EXPORT_ROWS_REJECTED
      extends IntegrityCause(
        "export.rows-rejected",
        IntegrityViolationCode.METRIC_INVARIANT_VIOLATED,
        FieldPresence.ABSENT,
        FieldPresence.REQUIRED,
        FieldPresence.ABSENT
      )

object IntegrityCause:
  val TokenPattern: scala.util.matching.Regex =
    """[a-z][a-z0-9]*(-[a-z0-9]+)*(\.[a-z][a-z0-9]*(-[a-z0-9]+)*)+""".r
  val MaxTokenLength = 64

  def fromToken(token: String): Option[IntegrityCause] = values.find(_.token == token)

  given ScholarJson.ReadWriter[IntegrityCause] =
    ScholarJson
      .readwriter[String]
      .bimap[IntegrityCause](
        _.token,
        s =>
          fromToken(s).getOrElse(
            throw scholarchain.core.validation.ContractViolation(
              scholarchain.core.validation.ValidationFinding.of(
                scholarchain.core.validation.FindingCode.UNKNOWN_ENUM_VALUE,
                "IntegrityCause",
                s"unknown IntegrityCause token '$s'"
              )
            )
          )
      )

/** Algorithm of a file-checksum-v1 value: SHA-256 of exactly the file's bytes (only value). */
enum FileChecksumAlgorithm:
  case SHA256_FILE_BYTES

object FileChecksumAlgorithm:
  given ScholarJson.ReadWriter[FileChecksumAlgorithm] =
    ScholarJson.enumReadWriter("FileChecksumAlgorithm", FileChecksumAlgorithm.values)

/** Who computed a file checksum from bytes read back from storage: an executor streaming the file,
  * or the driver for a bounded control file (<= 16 MiB). A storage-native full-object SHA-256 is
  * deliberately not a value until it is verified on a real deployment.
  */
enum ChecksumComputation:
  case EXECUTOR_STREAM, DRIVER_BOUNDED

object ChecksumComputation:
  given ScholarJson.ReadWriter[ChecksumComputation] =
    ScholarJson.enumReadWriter("ChecksumComputation", ChecksumComputation.values)

/** Storage-native checksum algorithms accepted as labelled cross-checks, with their decoded byte
  * length. MD5 and ETags are deliberately excluded (never file evidence).
  */
enum NativeChecksumAlgorithm(val byteLength: Int):
  case CRC64NVME extends NativeChecksumAlgorithm(8)
  case CRC32 extends NativeChecksumAlgorithm(4)
  case CRC32C extends NativeChecksumAlgorithm(4)
  case SHA1 extends NativeChecksumAlgorithm(20)
  case SHA256 extends NativeChecksumAlgorithm(32)

object NativeChecksumAlgorithm:
  given ScholarJson.ReadWriter[NativeChecksumAlgorithm] =
    ScholarJson.enumReadWriter("NativeChecksumAlgorithm", NativeChecksumAlgorithm.values)

/** S3 checksum type: a checksum of the whole object, or a composite of part checksums. */
enum NativeChecksumType:
  case FULL_OBJECT, COMPOSITE

object NativeChecksumType:
  given ScholarJson.ReadWriter[NativeChecksumType] =
    ScholarJson.enumReadWriter("NativeChecksumType", NativeChecksumType.values)

/** Where a storage-native checksum was read. */
enum NativeChecksumSource:
  case S3_HEAD_OBJECT, S3_GET_OBJECT_ATTRIBUTES

object NativeChecksumSource:
  given ScholarJson.ReadWriter[NativeChecksumSource] =
    ScholarJson.enumReadWriter("NativeChecksumSource", NativeChecksumSource.values)
