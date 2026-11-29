package scholarchain.storage.dynamo

import scholarchain.core.id.{ResearcherId, RunId, SessionId, StableRef}
import scholarchain.core.config.DynamoTablesConfig
import scholarchain.core.enums.ResearcherMetricKind
import scholarchain.core.model.{ArtifactRecord, RunLedgerEntry}
import scholarchain.core.time.WindowKey

/** THE key and attribute layout of the six DynamoDB tables (the only place it is defined; the
  * stores, the in-memory fake, the emulator fixtures and the Terraform request all follow it).
  *
  * Every table has the SAME key schema: partition key `pk` (String) and sort key `sk` (String).
  * Every item keeps the full canonical core wire line of its record in `record` (String) with its
  * `schemaVersion`; the other attributes are projections used by conditions, the index or the TTL.
  * A null is an absent attribute; numbers are whole; there are no sets (FACT-SHEET section 3).
  *
  * {{{
  * table (config key)  | pk                              | sk                               | other attributes                              | GSI                 | TTL attribute          | idempotency condition
  * --------------------+---------------------------------+----------------------------------+-----------------------------------------------+---------------------+------------------------+--------------------------------------
  * runLedger           | <runId>                         | RunLedgerEntry.sortKey           | record, schemaVersion, version (N), status,   | bySucceededContent  | none                   | begin: attribute_not_exists(pk)
  *                     |                                 |   = <step>|<loadKey>             | contentHash, succeededContentKey (S, ONLY     |  (pk attribute      |                        | finish: version = :expected
  *                     |                                 |                                  | when status = SUCCEEDED)                      |  succeededContentKey|                        |
  *                     |                                 |                                  |                                               |  , projection ALL)  |                        |
  * artifactRegistry    | <runId>                         | ArtifactRecord.uriKey(s3Uri)     | record, schemaVersion, s3Uri                  | none                | none                   | attribute_not_exists(pk)
  * evidence            | <bundleId>                      | "bundle"                         | record, schemaVersion                         | none                | none                   | attribute_not_exists(pk)
  * entityLinkCache     | <graphRunId>                    | <nameKey>                        | record, schemaVersion, expiresAtEpochSeconds  | none                | expiresAtEpochSeconds  | none (last writer wins; disposable)
  * querySessions       | <sessionId>                     | "session"                        | record, schemaVersion, version (N),           | none                | expiresAtEpochSeconds  | create: attribute_not_exists(pk) OR
  *                     |                                 |                                  | expiresAtEpochSeconds (N)                     |                     |                        |   expiresAtEpochSeconds <= :now
  *                     |                                 |                                  |                                               |                     |                        | update: version = :expected AND
  *                     |                                 |                                  |                                               |                     |                        |   expiresAtEpochSeconds > :now
  * researcherMetrics   | <sourceExportRunId>|<researcherId>| <windowKey>|<kind>             | record, schemaVersion, kind, researcherId,    | none                | none                   | attribute_not_exists(pk); a different
  *                     |                                 |                                  | windowKey, sourceExportRunId, communityStatus |                     |                        |   stored row is ConditionFailed
  *                     |                                 |                                  | (community and bridge rows only)              |                     |                        |
  * }}}
  *
  * ACCESS PATTERNS (each served by a key, never by a scan):
  *   - runLedger: `get(runId, step, loadKey)` = GetItem(pk, sk); `succeededWithContent(step,
  *     loadKey, contentHash)` = Query of the sparse GSI `bySucceededContent` on
  *     `succeededContentKey = RunLedgerEntry.contentKey(...)`. The GSI IS NEEDED: the lookup spans
  *     all runs, and the base table is partitioned by run. Only SUCCEEDED entries carry the
  *     attribute, so the index holds exactly the entries the lookup may return. A GSI read is
  *     eventually consistent: a success written moments ago may not be visible yet, which can cost
  *     a redundant load but can never cause a wrong skip.
  *   - artifactRegistry: `register` = conditional PutItem; `byRun(runId)` = Query(pk). The sort key
  *     is the fixed-size `uriKey` (77 bytes) because an `s3://` URI can exceed the 1024-byte sort
  *     key limit; the URI itself is the attribute `s3Uri` (and part of `record`).
  *   - evidence: `getBundle(bundleId)` = GetItem. No expiry: evidence must stay citable.
  *   - entityLinkCache: `get(graphRunId, nameKey)` = GetItem. `nameKey` is at most 256 UTF-16
  *     units, so at most 768 UTF-8 bytes (under the 1024-byte sort key limit).
  *   - querySessions: `get(sessionId)` = GetItem.
  *   - researcherMetrics: `get(run, researcher, window)` = ONE Query `pk = <run>|<researcher> AND
  *     begins_with(sk, "<windowKey>|")` returning the at most five kinds; `getMany` = that Query
  *     once per researcher (at most 100). WHY THIS SPLIT: both access patterns always name the
  *     export run and the researcher, so `(run, researcher)` is the partition and the item
  *     collection of a partition is small (windows x 5 kinds); partitions are numerous and evenly
  *     sized, where a partition per run would hold a whole export (one hot, unbounded partition)
  *     and a partition per researcher would mix export runs. `(window, kind)` as the sort key makes
  *     "one window" a key prefix and "all windows of a researcher" the whole partition. The
  *     separator `|` occurs in none of the four parts (their core grammars exclude it).
  *
  * TTL is enabled ONLY on entityLinkCache and querySessions (attribute `expiresAtEpochSeconds`, a
  * Number of epoch seconds). DynamoDB deletes expired items late ("within a few days"), so readers
  * filter with the core `liveAt` instead of trusting the store.
  */
object DynamoLayout:
  val Pk = "pk"
  val Sk = "sk"
  val Record = "record"
  val SchemaVersion = "schemaVersion"
  val Version = "version"
  val Status = "status"
  val ContentHash = "contentHash"
  val SucceededContentKey = "succeededContentKey"
  val S3Uri = "s3Uri"
  val ExpiresAt = "expiresAtEpochSeconds"
  val Kind = "kind"
  val ResearcherIdAttr = "researcherId"
  val WindowKeyAttr = "windowKey"
  val SourceExportRunId = "sourceExportRunId"
  val CommunityStatus = "communityStatus"

  val Separator = "|"
  val BundleSk = "bundle"
  val SessionSk = "session"

  /** A global secondary index: its name and its (String) partition key attribute. */
  final case class Gsi(name: String, keyAttribute: String)

  val BySucceededContent: Gsi = Gsi("bySucceededContent", SucceededContentKey)

  /** One row of the layout table above, as data (tests and the infrastructure request use it). */
  final case class TableSpec(
      configKey: String,
      pkRule: String,
      skRule: String,
      gsi: Option[Gsi],
      ttlAttribute: Option[String],
      idempotency: String
  )

  val Tables: Vector[TableSpec] = Vector(
    TableSpec(
      "runLedger",
      "<runId>",
      "<step>|<loadKey>",
      Some(BySucceededContent),
      None,
      "begin: attribute_not_exists(pk); finish: version = :expected"
    ),
    TableSpec(
      "artifactRegistry",
      "<runId>",
      "s3uri-sha256:<hex>",
      None,
      None,
      "attribute_not_exists(pk)"
    ),
    TableSpec("evidence", "<bundleId>", BundleSk, None, None, "attribute_not_exists(pk)"),
    TableSpec(
      "entityLinkCache",
      "<graphRunId>",
      "<nameKey>",
      None,
      Some(ExpiresAt),
      "none (last writer wins)"
    ),
    TableSpec(
      "querySessions",
      "<sessionId>",
      SessionSk,
      None,
      Some(ExpiresAt),
      "create: attribute_not_exists(pk) OR expiresAtEpochSeconds <= :now; " +
        "update: version = :expected AND expiresAtEpochSeconds > :now"
    ),
    TableSpec(
      "researcherMetrics",
      "<sourceExportRunId>|<researcherId>",
      "<windowKey>|<kind>",
      None,
      None,
      "attribute_not_exists(pk)"
    )
  )

  /** The configured table name of a layout row. */
  def tableName(tables: DynamoTablesConfig, configKey: String): Option[String] = configKey match
    case "runLedger"         => Some(tables.runLedger)
    case "artifactRegistry"  => Some(tables.artifactRegistry)
    case "evidence"          => Some(tables.evidence)
    case "entityLinkCache"   => Some(tables.entityLinkCache)
    case "querySessions"     => Some(tables.querySessions)
    case "researcherMetrics" => Some(tables.researcherMetrics)
    case _                   => None

  // ---- key functions (the stores use these and nothing else) ----

  def ledgerKey(runId: RunId, step: String, loadKey: String): (String, String) =
    (runId.value, RunLedgerEntry.sortKey(step, loadKey))

  def artifactKey(runId: RunId, s3Uri: String): (String, String) =
    (runId.value, ArtifactRecord.uriKey(s3Uri))

  def bundleKey(bundleId: StableRef): (String, String) = (bundleId.value, BundleSk)

  def entityLinkKey(graphRunId: RunId, nameKey: String): (String, String) =
    (graphRunId.value, nameKey)

  def sessionKey(sessionId: SessionId): (String, String) = (sessionId.value, SessionSk)

  def metricPk(sourceExportRunId: RunId, researcherId: ResearcherId): String =
    s"${sourceExportRunId.value}$Separator${researcherId.value}"

  /** The sort-key prefix of one window: `<windowKey>|`. */
  def metricWindowPrefix(windowKey: WindowKey): String = s"${windowKey.value}$Separator"

  def metricSk(windowKey: WindowKey, kind: ResearcherMetricKind): String =
    metricWindowPrefix(windowKey) + kind.toString
