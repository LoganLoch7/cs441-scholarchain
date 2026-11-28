package scholarchain.core.enums

import scholarchain.core.json.ScholarJson

// Phase 6 repair-01 (job 11): enums of consumer-handoff-manifest-v1. Wire value = case name.
// Adding a value is additive; renaming or removing one is BREAKING. There is deliberately no
// READY, LOADABLE, IMPORTABLE or VALIDATED-FOR-* value anywhere: a handoff manifest describes an
// export; it never claims that a service can load it.

/** What a consumer handoff manifest asserts about itself. DESCRIBED (the only value) means: the
  * descriptor is self-consistent and consistent with the export manifest whose bytes it is bound to
  * (`ConsumerHandoffManifest.crossCheck`), nothing more. It is not a load-readiness claim.
  */
enum HandoffStatus:
  case DESCRIBED

object HandoffStatus:
  given ScholarJson.ReadWriter[HandoffStatus] =
    ScholarJson.enumReadWriter("HandoffStatus", HandoffStatus.values)

/** Whether the described tables were loaded into the consumer. NOT_LOADED is the only value:
  * loading is Phase 7 work and is recorded by Phase 7 artifacts, never by this manifest.
  */
enum LoadStatus:
  case NOT_LOADED

object LoadStatus:
  given ScholarJson.ReadWriter[LoadStatus] =
    ScholarJson.enumReadWriter("LoadStatus", LoadStatus.values)

/** How a foreign-key column of an exported table maps to a target:
  *   - TABLE: one exported table (`targetTable`), DERIVED from the key metadata (the raw target
  *     label names that table, or exactly one exported table declares it as its PRIMARY_ID label);
  *   - EXTERNAL: a record outside the export (for example an entity-resolution input), declared;
  *   - POLYMORPHIC: one of several exported tables, chosen per row by a discriminator column when
  *     one is declared (`cases`), declared;
  *   - AMBIGUOUS: the raw label is the PRIMARY_ID label of two or more exported tables and is not a
  *     table name, so no single target can be derived (`candidateTables`).
  */
enum ForeignKeyResolution:
  case TABLE, EXTERNAL, POLYMORPHIC, AMBIGUOUS

object ForeignKeyResolution:
  given ScholarJson.ReadWriter[ForeignKeyResolution] =
    ScholarJson.enumReadWriter("ForeignKeyResolution", ForeignKeyResolution.values)

/** Where a designation comes from:
  *   - DERIVED_FROM_KEY_COLUMNS: computed from the export manifest's key columns;
  *   - DECLARED_BY_TABLE_SPEC: a factual statement of the producing table specification;
  *   - OPEN_PHASE7 / OPEN_PHASE8: deliberately left open for the named phase (no value given).
  */
enum DesignationBasis:
  case DERIVED_FROM_KEY_COLUMNS, DECLARED_BY_TABLE_SPEC, OPEN_PHASE7, OPEN_PHASE8

object DesignationBasis:
  given ScholarJson.ReadWriter[DesignationBasis] =
    ScholarJson.enumReadWriter("DesignationBasis", DesignationBasis.values)

/** Graph element a table describes for the NEPTUNE consumer. */
enum NeptuneElement:
  case VERTEX, EDGE

object NeptuneElement:
  given ScholarJson.ReadWriter[NeptuneElement] =
    ScholarJson.enumReadWriter("NeptuneElement", NeptuneElement.values)

/** Whether an edge table's from -> to direction carries meaning. */
enum EdgeDirection:
  case DIRECTED, UNDIRECTED

object EdgeDirection:
  given ScholarJson.ReadWriter[EdgeDirection] =
    ScholarJson.enumReadWriter("EdgeDirection", EdgeDirection.values)

/** Whether the uniqueness of a DynamoDB candidate identity was checked: NOT_ASSERTED (not checked;
  * no claim), or CHECKED_IN_RUN (checked by a distributed check of the producing run, which must be
  * referenced).
  */
enum IdentityUniqueness:
  case NOT_ASSERTED, CHECKED_IN_RUN

object IdentityUniqueness:
  given ScholarJson.ReadWriter[IdentityUniqueness] =
    ScholarJson.enumReadWriter("IdentityUniqueness", IdentityUniqueness.values)

/** Why a conversion requirement remains:
  *   - DECLARED_DEVIATION: the export deliberately deviates from consumer guidance (stated in the
  *     export conventions);
  *   - SERVICE_FORMAT_UNVERIFIED: a service format or limit that has NOT been verified against the
  *     service (an UNVERIFIED service fact);
  *   - OPEN_DESIGN_DECISION: a design decision left to the named phase.
  */
enum RequirementBasis:
  case DECLARED_DEVIATION, SERVICE_FORMAT_UNVERIFIED, OPEN_DESIGN_DECISION

object RequirementBasis:
  given ScholarJson.ReadWriter[RequirementBasis] =
    ScholarJson.enumReadWriter("RequirementBasis", RequirementBasis.values)

/** What a remaining requirement asks for:
  *   - CONVERT_FORMAT: convert the Parquet table into a consumer format;
  *   - FLATTEN_OR_DROP_COLUMNS: flatten or drop the listed (non-scalar or deviating) columns;
  *   - DROP_PATH_ONLY_COLUMNS: drop the listed path-only partition columns;
  *   - DESIGN_DECISION: decide a mapping (labels, keys, indexes, folding, ...);
  *   - OPERATIONAL: an operational condition (credentials, idempotency, staleness, ...).
  */
enum RequirementAction:
  case CONVERT_FORMAT, FLATTEN_OR_DROP_COLUMNS, DROP_PATH_ONLY_COLUMNS, DESIGN_DECISION, OPERATIONAL

object RequirementAction:
  given ScholarJson.ReadWriter[RequirementAction] =
    ScholarJson.enumReadWriter("RequirementAction", RequirementAction.values)
