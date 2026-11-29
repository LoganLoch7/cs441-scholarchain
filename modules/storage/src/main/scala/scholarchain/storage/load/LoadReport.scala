package scholarchain.storage.load

import scholarchain.core.enums.DataScope
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}
import scholarchain.storage.neptune.{
  BulkLoadCheck,
  BulkLoadJournalView,
  BulkLoadLabelTotal,
  BulkLoadPhase,
  MentionResolutionCounts,
  NeptuneBulkLoadManifest
}

/** One text object of the `semantic-context/` area, as listed in the text index
  * (`semantic-text-index-v1`, one line per distinct chunk): where the text of a chunk is and the
  * hash and size of its bytes. The text itself is only in the object.
  */
final case class SemanticTextRef(
    chunkId: String,
    documentType: String,
    textS3Uri: String,
    textHash: String,
    sizeBytes: Long
)

object SemanticTextRef:
  val Schema: SchemaVersion = SchemaVersion
    .parse("semantic-text-index-v1")
    .fold(e => throw IllegalStateException(e), identity)
  given rw: ScholarJson.ReadWriter[SemanticTextRef] = ScholarJson.macroRW
  given codec: RecordCodec[SemanticTextRef] =
    RecordCodec(Schema, rw, _ => Vector.empty, provenanceRequired = false)

/** The graph part of a load report, read from the bulk-load manifest that satisfies the graph step
  * (this run's, or the earlier run's when the step was skipped).
  */
final case class GraphSummary(
    bulkLoadId: String,
    graphRunId: RunId,
    preparedByLoadRunId: RunId,
    manifestS3Uri: String,
    loadStatus: String,
    reloadIdempotency: String,
    readSideStatus: String,
    totals: Vector[BulkLoadLabelTotal],
    checks: Vector[BulkLoadCheck],
    worksWithVenueId: Long,
    worksWithoutVenueId: Long,
    worksWithVenueIdButNoVenueRow: Long,
    files: Int,
    bytes: Long,
    mentionResolution: Option[MentionResolutionCounts] = None,
    edgeLabelsNotBuilt: Vector[String] = Vector.empty
)

object GraphSummary:
  given ScholarJson.ReadWriter[GraphSummary] = ScholarJson.macroRW

  def of(m: NeptuneBulkLoadManifest, uri: String): GraphSummary =
    GraphSummary(
      m.bulkLoadId,
      m.graphRunId,
      m.loadRunId,
      uri,
      m.loadStatus,
      m.reloadIdempotency,
      m.readSideStatus,
      m.totals,
      m.checks,
      m.worksWithVenueId,
      m.worksWithoutVenueId,
      m.worksWithVenueIdButNoVenueRow,
      m.files.size,
      m.totalBytes,
      m.mentionResolution,
      m.edgeLabelsNotBuilt
    )

/** One record of the submission journal as a report lists it (no clock value: a stored report is
  * rewritten byte-identically after an interruption).
  */
final case class BulkLoadTransitionSummary(
    seq: Int,
    state: String,
    attempt: Int,
    recordedByLoadRunId: RunId,
    loadId: Option[String] = None,
    loaderStatus: Option[String] = None,
    errorCodes: Vector[String] = Vector.empty,
    s3Uri: String
)

object BulkLoadTransitionSummary:
  given ScholarJson.ReadWriter[BulkLoadTransitionSummary] = ScholarJson.macroRW

/** The bulk-load SUBMISSION of a LIVE load, read from the submission journal at report time: the
  * state beyond `PREPARED_NOT_SUBMITTED`. `state` is the journal's last state, or `NOT_SUBMITTED`
  * when the journal is empty (the step refused before any request). Only `LOADED` says that the
  * loader reported `LOAD_COMPLETED` for these files on `cluster`. Absent in a dry run.
  */
final case class BulkLoadSubmissionSummary(
    state: String,
    attempts: Int,
    cluster: String,
    journalPrefixUri: String,
    loadId: Option[String] = None,
    loaderStatus: Option[String] = None,
    totalRecords: Option[Long] = None,
    totalDuplicates: Option[Long] = None,
    parsingErrors: Option[Long] = None,
    insertErrors: Option[Long] = None,
    transitions: Vector[BulkLoadTransitionSummary]
)

object BulkLoadSubmissionSummary:
  val NotSubmitted = "NOT_SUBMITTED"
  given ScholarJson.ReadWriter[BulkLoadSubmissionSummary] = ScholarJson.macroRW

  def of(view: BulkLoadJournalView, cluster: String, prefixUri: String): BulkLoadSubmissionSummary =
    val last = view.last
    BulkLoadSubmissionSummary(
      state = view.state.getOrElse(NotSubmitted),
      attempts = view.attempts,
      cluster = cluster,
      journalPrefixUri = prefixUri,
      loadId = view.loadId,
      loaderStatus = last.flatMap(_.loaderStatus),
      totalRecords = last.flatMap(_.totalRecords),
      totalDuplicates = last.flatMap(_.totalDuplicates),
      parsingErrors = last.flatMap(_.parsingErrors),
      insertErrors = last.flatMap(_.insertErrors),
      transitions = view.transitions.map { (t, uri) =>
        BulkLoadTransitionSummary(
          t.seq,
          t.state,
          t.attempt,
          t.recordedByLoadRunId,
          t.loadId,
          t.loaderStatus,
          t.errorCodes,
          uri
        )
      }
    )

/** The vector part of a load report, read from the vector-input manifest. */
final case class VectorSummary(
    manifestS3Uri: String,
    embeddingStatus: String,
    embeddingModel: String,
    paperAbstractFromWorkSummary: Boolean,
    indexes: Vector[IndexInputSummary],
    notIndexed: Vector[NotIndexedSummary],
    rejectedInputs: Long,
    counters: Map[String, Long],
    sourceFacts: Option[VectorManifestSourceFacts] = None
)

object VectorSummary:
  given ScholarJson.ReadWriter[Map[String, Long]] = ScholarJson.sortedMapReadWriter[Long]
  given ScholarJson.ReadWriter[VectorSummary] = ScholarJson.macroRW

  def of(m: VectorInputManifest, uri: String): VectorSummary =
    VectorSummary(
      uri,
      m.embeddingStatus,
      m.embeddingModel,
      m.paperAbstractFromWorkSummary,
      m.indexes,
      m.notIndexed,
      m.rejectedInputs,
      m.counters,
      m.sourceFacts
    )

/** The report of one load (`load-report-v1`; storage-local).
  *
  *   - `dryRun`, `scratchCandidate`, `dataScope` come first and are carried unchanged: a report of
  *     a scratch candidate says so, and a dry run never reads as a load into a service;
  *   - `targets`: what the stores of this load were (for example in-memory fakes and a local
  *     directory); `outcome`: `COMPLETED` or `COMPLETED_WITH_FAILED_STEPS`;
  *   - `steps`: every ledger step of this invocation, in order, with what this invocation did;
  *   - `graph` and `vectors`: read back from the manifests the steps rely on;
  *   - `bulkLoad`: ONLY in a live load (`dryRun = false`): the submission journal of the prepared
  *     files (`graph.loadStatus` stays `PREPARED_NOT_SUBMITTED`: it describes the files);
  *   - `limitations`: what the load does NOT establish.
  *
  * The stored report holds no clock value and no duration, so that writing it again after an
  * interrupted attempt produces the same bytes (create-only keys).
  */
final case class LoadReport(
    dryRun: Boolean,
    scratchCandidate: Boolean,
    dataScope: DataScope,
    outcome: String,
    targets: String,
    loadRunId: RunId,
    converterRunId: RunId,
    sourceExportRunId: RunId,
    exchangeManifestSha256: String,
    sourceExportManifestSha256: String,
    exchangeTables: Vector[TableStats],
    steps: Vector[StepReport],
    graph: GraphSummary,
    vectors: VectorSummary,
    limitations: Vector[String],
    provenance: Provenance,
    bulkLoad: Option[BulkLoadSubmissionSummary] = None
):
  def failedSteps: Vector[StepReport] = steps.filterNot(_.done)

object LoadReport:
  val Schema: SchemaVersion =
    SchemaVersion.parse("load-report-v1").fold(e => throw IllegalStateException(e), identity)
  val Completed = "COMPLETED"
  val CompletedWithFailedSteps = "COMPLETED_WITH_FAILED_STEPS"

  given ScholarJson.ReadWriter[TableStats] = ScholarJson.macroRW
  given rw: ScholarJson.ReadWriter[LoadReport] = ScholarJson.macroRW

  def validate(r: LoadReport): Vector[ValidationFinding] =
    def bad(field: String, detail: String) =
      ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)
    val b = Vector.newBuilder[ValidationFinding]
    if r.outcome != Completed && r.outcome != CompletedWithFailedSteps then
      b += bad("outcome", "unknown outcome")
    if (r.outcome == Completed) != r.failedSteps.isEmpty then
      b += bad("outcome", "COMPLETED iff no step failed")
    if !Hashing.isHex64(r.exchangeManifestSha256) || !Hashing.isHex64(r.sourceExportManifestSha256)
    then b += bad("exchangeManifestSha256", "manifest hashes are 64 lowercase hex")
    if r.dryRun && r.bulkLoad.nonEmpty then
      b += bad("bulkLoad", "a dry run submits nothing and has no submission journal")
    if !r.dryRun && r.bulkLoad.isEmpty then
      b += bad("bulkLoad", "a live load states the submission state of its bulk load")
    if !r.dryRun && r.vectors.embeddingStatus != VectorInputManifest.NotEmbedded then
      b += bad("vectors.embeddingStatus", "a live load never writes synthetic vectors")
    if r.provenance.runId != r.loadRunId then b += bad("provenance.runId", "must be loadRunId")
    b ++= Provenance.validate(r.provenance, "provenance")
    b.result()

  given codec: RecordCodec[LoadReport] = RecordCodec(Schema, rw, validate)

  /** What THIS load does not establish, derived from its actual flags and targets (never a fixed
    * text): `dryRun` and `targets` are the loader's own, `embeddingStatus` the vector stage's, the
    * table row counts those of the verified exchange (None = the table is not in the exchange).
    * `bulkLoadState`: None in a dry run and in a record written BEFORE the submission step of a
    * live load (the vector-input manifest); in the report of a live load the journal's state.
    */
  def limitationsOf(
      dryRun: Boolean,
      targets: String,
      scratchCandidate: Boolean,
      embeddingStatus: String,
      paperAbstractFromWorkSummary: Boolean,
      mentionResolutionRows: Option[Long],
      topicRows: Option[Long],
      mentionDecisionLinkRows: Option[Long] = None,
      bulkLoadState: Option[String] = None
  ): Vector[String] =
    val stores =
      if dryRun then
        s"DRY RUN. The stores of this load were: $targets. This report is no evidence of any " +
          "AWS call, and nothing in it says that data was loaded into an AWS service."
      else
        s"NOT a dry run (dryRun = false). The stores of this load were: $targets. That " +
          "description is the statement of the caller that composed the stores; this report " +
          "read nothing back from them except what its BULK LOAD section says."
    val bulk =
      if dryRun then
        "The Neptune bulk-load files are PREPARED_NOT_SUBMITTED: no loader job was started and " +
          "the CSV was never parsed by a real loader."
      else
        bulkLoadState match
          case None =>
            "LIVE LOAD: the Neptune bulk-load files described here are prepared; submitting " +
              "them is a LATER step of the load (storage.load.neptune-submit). Its state is in " +
              "the load report (BULK LOAD), not in this record."
          case Some(state) =>
            s"LIVE LOAD: the submission journal of the Neptune bulk load ends in state $state. " +
              s"Only ${BulkLoadPhase.Loaded} means that the loader reported LOAD_COMPLETED for " +
              "the prepared files; apart from the GraphRun pointer no loaded element was read " +
              "back."
    val vectors = embeddingStatus match
      case VectorInputManifest.NotEmbedded =>
        "No embedding and no vector exists (NOT_EMBEDDED_PHASE_8): real embedding generation " +
          "is Phase 8. This load wrote texts and vector inputs only; no vector index was " +
          "written."
      case _ =>
        "No real embedding exists: real embedding generation is Phase 8. The vectors of this " +
          "load are SYNTHETIC-TEST-ONLY values derived from text hashes and carry no meaning " +
          "(dry runs and tests only; a live load refuses them)."
    val topics = topicRows match
      case Some(0) | None =>
        "topicIds is never set: the export has no topic rows (missing source)."
      case Some(n) =>
        s"topicIds is never set although the export has $n topic rows: no mapping exists yet."
    val mentions = mentionResolutionRows.fold("the")(n => s"the $n")
    val links = mentionDecisionLinkRows.fold("its")(n => s"its $n")
    Vector(
      stores,
      bulk,
      s"${NeptuneBulkLoadManifest.ReadSideUnverified}: no Cypher engine has evaluated the " +
        "read templates; the first deployment must run the live smoke check before relying " +
        "on them.",
      "Backslash and ';' in String values: the Gremlin CSV documentation says ';' separates " +
        "values only in ARRAY-typed columns (this model declares none) and that other escape " +
        "characters are stored verbatim. That is documentation, NOT an observation: no real " +
        "loader has parsed these files, so the rows counted under LOADER RISK must be the " +
        "first check on a live load.",
      "Reload behaviour of the Neptune bulk loader for an ID that already exists in a cluster " +
        "is NOT DOCUMENTED on the pages read for the Gremlin CSV format (UNVERIFIED): a load " +
        "that succeeded is therefore never submitted again.",
      vectors,
      topics,
      "topic-institution-summary-v1 has NO SOURCE: no topic or institution summary document " +
        "exists in the export. Nothing is invented for it; the index stays empty.",
      (if paperAbstractFromWorkSummary then "paper-abstract-v1 is fed by"
       else "paper-abstract-v1 is NOT fed (flag off); it would be fed by") +
        " GENERATED WORK_SUMMARY texts (documentType work-summary on every input). They are " +
        "NOT abstracts: the export holds no abstract text. The required index name is used " +
        "for them by human ruling, on the condition that this is stated wherever they appear.",
      "Vector metadata sourceDataset is the DATASET IDENTITY: the source export run id. It is " +
        "neither the data scope (REAL_SAMPLE is a scope, not a data set) nor the row's " +
        "sourceVersion. Those are two further filterable metadata fields of their own " +
        "(sourceVersion, dataScope), each copied from the summary row; no data-set name and no " +
        "source-system snapshot exists for a summary row, and none is claimed.",
      s"RESOLVES_TO is built ONLY from $mentions mention_resolution rows: each RESOLVED row is " +
        "one MentionResolution vertex and one RESOLVES_TO edge to its Researcher. DERIVED_FROM " +
        s"is NOT BUILT (explicit gap): the export's mention_decision_link table holds $links " +
        "LINK rows (decision id, outcome, role, counterpart), not match-decision records, and " +
        "no MatchDecision vertex is fabricated from them.",
      "A run that ended COMPLETED_WITH_FAILED_STEPS cannot be completed under the same run " +
        "id (its report is immutable): load again with a NEW run id; steps that succeeded " +
        "are skipped as unchanged.",
      if scratchCandidate then
        "SCRATCH CANDIDATE: nothing here is an accepted or production data set."
      else "scratchCandidate = false (as stated by the source export manifest)."
    )

  /** The first lines of every text report and log of a load. */
  def banner(dryRun: Boolean, scratchCandidate: Boolean, dataScope: DataScope): Vector[String] =
    Vector(
      if dryRun then "*** DRY RUN: local fakes and files only; NOTHING was loaded into AWS ***"
      else "*** LIVE LOAD (dryRun = false): the stores named under 'targets' were written ***",
      if scratchCandidate then
        "*** SCRATCH CANDIDATE (scratchCandidate = true): not accepted data ***"
      else "*** scratchCandidate = false ***",
      s"*** data scope: $dataScope ***"
    )

  /** The human-readable form of a report. */
  def text(r: LoadReport): String =
    val out = Vector.newBuilder[String]
    out ++= banner(r.dryRun, r.scratchCandidate, r.dataScope)
    out += s"load report (${Schema.value}) outcome ${r.outcome}"
    out += s"loadRunId ${r.loadRunId.value}"
    out += s"converterRunId ${r.converterRunId.value}"
    out += s"sourceExportRunId ${r.sourceExportRunId.value}"
    out += s"exchangeManifestSha256 ${r.exchangeManifestSha256}"
    out += s"sourceExportManifestSha256 ${r.sourceExportManifestSha256}"
    out += s"targets ${r.targets}"
    out += ""
    out += "EXCHANGE TABLES (verified): table rows files storedBytes maxLineBytes"
    r.exchangeTables.foreach { t =>
      out += s"  ${t.tableName} ${t.rows} ${t.files} ${t.storedBytes} ${t.maxLineBytes}"
    }
    out += s"  total ${r.exchangeTables.map(_.rows).sum} rows, " +
      s"${r.exchangeTables.map(_.storedBytes).sum} bytes"
    out += ""
    out += "STEPS: step loadKey status disposition attempt producedBy counts"
    r.steps.foreach { s =>
      val counts = s.counts.toVector.sortBy(_._1).map((k, v) => s"$k=$v").mkString(" ")
      out += s"  ${s.step} ${s.loadKey} ${s.status} ${s.disposition} ${s.attempt} " +
        s"${s.producedBy.value} $counts"
      s.failures.foreach(f => out += s"    failure: $f")
    }
    out += ""
    out += s"GRAPH (bulk load ${r.graph.bulkLoadId}; ${r.graph.loadStatus}; " +
      s"reload idempotency ${r.graph.reloadIdempotency})"
    out += s"  ${r.graph.readSideStatus}"
    out += s"  graphRunId (graph content) ${r.graph.graphRunId.value} prepared by load run " +
      s"${r.graph.preparedByLoadRunId.value}"
    out += s"  manifest ${r.graph.manifestS3Uri}"
    out += "  kind label rows files bytes maxRecordBytes"
    r.graph.totals.foreach { t =>
      out += s"  ${t.kind} ${t.label} ${t.rows} ${t.files} ${t.sizeBytes} ${t.maxRecordBytes}"
    }
    out += "  LOADER RISK counters (String values per label): " +
      "label backslash semicolon lineBreak nonAscii emptyString"
    r.graph.totals.foreach { t =>
      out += s"  risk ${t.kind} ${t.label} ${t.valuesWithBackslash} ${t.valuesWithSemicolon} " +
        s"${t.valuesWithLineBreak} ${t.valuesWithNonAscii} ${t.emptyStringValues}"
    }
    out += "  NOTE: documented: ';' separates values only in array-typed columns (none here) and " +
      "other escape characters are stored verbatim. NOT OBSERVED on a real loader: " +
      "checking the rows counted above must be the FIRST check on a live load."
    out += s"  works with venueId ${r.graph.worksWithVenueId}, without " +
      s"${r.graph.worksWithoutVenueId}, with venueId but no venue row " +
      s"${r.graph.worksWithVenueIdButNoVenueRow} (no PUBLISHED_IN derived for those)"
    r.graph.mentionResolution.foreach { m =>
      out += s"  mention_resolution rows: RESOLVED ${m.resolved} (one MentionResolution vertex " +
        s"and one RESOLVES_TO edge each), UNRESOLVED ${m.unresolved} (no element); " +
        s"mention_decision_link rows ${m.decisionLinkRows} (JOINED ${m.decisionLinkRowsJoined}), " +
        "checked, NOT loaded"
    }
    if r.graph.edgeLabelsNotBuilt.nonEmpty then
      out += s"  edge labels NOT BUILT (explicit gap): ${r.graph.edgeLabelsNotBuilt.mkString(", ")}"
    out += "  checks: name severity examined violations"
    r.graph.checks.foreach { c =>
      out += s"  ${c.name} ${c.severity} ${c.examined} ${c.violations}"
    }
    r.bulkLoad.foreach { b =>
      out += ""
      out += s"BULK LOAD (submission journal; state ${b.state}; attempts ${b.attempts})"
      out += s"  cluster ${b.cluster}"
      out += s"  journal ${b.journalPrefixUri}"
      out += s"  loader job ${b.loadId.getOrElse("-")} status ${b.loaderStatus.getOrElse("-")} " +
        s"totalRecords ${b.totalRecords.fold("-")(_.toString)} " +
        s"totalDuplicates ${b.totalDuplicates.fold("-")(_.toString)} " +
        s"parsingErrors ${b.parsingErrors.fold("-")(_.toString)} " +
        s"insertErrors ${b.insertErrors.fold("-")(_.toString)}"
      out += "  transitions: seq state attempt recordedBy loadId loaderStatus errorCodes"
      b.transitions.foreach { t =>
        out += s"  ${t.seq} ${t.state} ${t.attempt} ${t.recordedByLoadRunId.value} " +
          s"${t.loadId.getOrElse("-")} ${t.loaderStatus.getOrElse("-")} " +
          s"${if t.errorCodes.isEmpty then "-" else t.errorCodes.mkString(",")}"
      }
    }
    out += ""
    out += s"VECTORS (${r.vectors.embeddingStatus}; model ${r.vectors.embeddingModel}; " +
      s"paperAbstractFromWorkSummary ${r.vectors.paperAbstractFromWorkSummary})"
    r.vectors.indexes.foreach { i =>
      val present = i.metadataPresent.toVector.sortBy(_._1).map((k, v) => s"$k=$v").mkString(" ")
      out += s"  ${i.indexName} source ${i.source} rows ${i.rows} $present"
    }
    r.vectors.indexes
      .find(i => i.indexName == "paper-abstract-v1" && i.rows > 0)
      .foreach { _ =>
        out += "  NOTE: paper-abstract-v1 holds GENERATED WORK_SUMMARY texts (documentType " +
          "work-summary on every input); they are NOT abstracts (the export has none)."
      }
    out += "  NOTE: topic-institution-summary-v1 has NO SOURCE (0 inputs); topicIds is on 0 inputs."
    r.vectors.sourceFacts.foreach { f =>
      def counts(m: Map[String, Long]) =
        m.toVector.sortBy(_._1).map((k, v) => s"$k=$v").mkString(" ")
      out += s"  dataset identity (metadata sourceDataset) ${f.datasetIdentity}"
      out += s"    basis: ${f.datasetIdentityBasis}"
      out += s"  source versions (metadata sourceVersion) ${counts(f.sourceVersions)}"
      out += s"  data scopes (metadata dataScope) ${counts(f.dataScopes)}"
      f.sourceSnapshots.foreach { x =>
        out += s"  source snapshot in ${x.table} provenance: ${x.sourceType} ${x.snapshot} " +
          s"(${x.rows} rows)"
      }
    }
    r.vectors.notIndexed.foreach { n =>
      out += s"  not indexed: ${n.documentType} ${n.rows} (${n.reason})"
    }
    out += s"  rejected inputs ${r.vectors.rejectedInputs}"
    out += "  counters " +
      r.vectors.counters.toVector.sortBy(_._1).map((k, v) => s"$k=$v").mkString(" ")
    out += ""
    out += "LIMITATIONS"
    r.limitations.foreach(l => out += s"  - $l")
    out.result().mkString("", "\n", "\n")
