package scholarchain.storage.neptune

import scholarchain.core.enums.{EdgeClass, MentionResolutionStatus}
import scholarchain.core.id.{
  AuthorMentionId,
  CoauthorEdgeId,
  GraphEdgeIdV2,
  Hashing,
  RunId,
  StableRef,
  WorkId
}
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.model.{
  AuthorMentionNode,
  AuthoredEdge,
  CoauthorEdgeSupport,
  CoauthoredWithEdge,
  GraphEdgeEvidence,
  GraphEdgeV2,
  Institution,
  MentionResolution,
  ResearcherNode,
  Topic,
  Venue,
  WorkNode
}
import scholarchain.core.port.GraphRunInfo
import scholarchain.core.validation.Normalize

/** A Gremlin-CSV column type of the Neptune bulk loader (FACT-SHEET section 1: `name:Type`, types
  * Bool, Int, Long, Double, String, ...; type names are case-insensitive).
  */
enum PropType(val csvType: String):
  case STRING extends PropType("String")
  case INT extends PropType("Int")
  case LONG extends PropType("Long")
  case DOUBLE extends PropType("Double")
  case BOOL extends PropType("Bool")

/** One property: its name, CSV type, whether every element has it, and where its value comes from.
  * EVERY property is a single scalar (vertex properties are declared `(single)`; an edge property
  * cannot be anything else, FACT-SHEET section 1).
  */
final case class PropDef(name: String, tpe: PropType, required: Boolean, source: String)

final case class VertexDef(
    label: String,
    idRule: String,
    sourceRows: String,
    props: Vector[PropDef]
):
  /** The bulk-loader CSV header of this vertex file: `~id`, `~label`, then the typed columns. */
  def csvHeader: Vector[String] =
    Vector("~id", "~label") ++ props.map(p => s"${p.name}:${p.tpe.csvType}(single)")

final case class EdgeDef(
    label: String,
    idRule: String,
    fromLabels: Vector[String],
    toLabels: Vector[String],
    sourceRows: String,
    props: Vector[PropDef]
):
  /** The bulk-loader CSV header of this edge file. */
  def csvHeader: Vector[String] =
    Vector("~id", "~from", "~to", "~label") ++ props.map(p => s"${p.name}:${p.tpe.csvType}")

/** A property value of one element. */
enum PropValue:
  case Str(value: String)
  case Whole(value: Long)
  case Real(value: Double)
  case Flag(value: Boolean)

final case class VertexRow(id: String, label: String, props: Map[String, PropValue])
final case class EdgeRow(
    id: String,
    label: String,
    from: String,
    to: String,
    props: Map[String, PropValue]
)

/** THE property-graph shape of the served collaboration graph in Neptune: the single definition the
  * read queries ([[CypherTemplates]]) assume and from which step S2 generates the bulk-loader CSV
  * (Gremlin `csv` format: explicit `~id` on vertices and edges, typed scalar columns).
  *
  * RULES
  *   - ONE SERVED GRAPH PER CLUSTER. Element IDs are the stable, run-independent core IDs, so two
  *     exports cannot live side by side in one cluster; which export is served is recorded by the
  *     single `GraphRun` vertex, whose ID names the graph CONTENT ([[graphContentRunId]]), not a
  *     load attempt: repeating the load of one exchange leaves one `GraphRun` vertex. (Loading
  *     another export into a non-empty cluster, or emptying one, is a decision for a human.)
  *   - `~id` IS THE STABLE CORE ID of the element (see each `idRule`). Vertex ID namespaces are
  *     disjoint across labels (`orcid:` / `sc-researcher:`, `dblp:`..., `mention:`, `venue:`,
  *     `institution:`, `topic:`, `coauthor-edge-support:`, `graph-edge-evidence:`,
  *     `mention-resolution:`, `graph-run:`).
  *   - `record` (String) holds the FULL canonical core wire line of the source row on every element
  *     that has a source row. The adapter returns rows by decoding `record`, so a served row is the
  *     exported row unchanged. Array fields (for example `representativeWorkIds`) live ONLY inside
  *     that JSON string: no array is ever a property (an edge cannot hold one, FACT-SHEET section
  *     1). The other properties are scalar copies used to match, filter and order.
  *   - `sourceExportRunId` (String) on every element: `provenance.runId` of its row.
  *   - COAUTHORED_WITH is undirected in meaning; it is stored once, `researcherA -> researcherB`
  *     (`researcherA < researcherB`), and always matched without direction. One edge per (pair,
  *     window), with the exported `edgeId` as `~id`.
  *   - SUPPORT IS REIFIED. A `coauthor_edge_support` row becomes a `CoauthorSupport` vertex (ID
  *     `<supportRef>|<workId>`, deterministic) with a `SUPPORTED_BY` edge to its `Work` vertex (ID
  *     `supported-by:<edgeId>|<workId>`); the edge's `supportRef` property is the scalar pointer
  *     and `CoauthorSupport.edgeId` the lookup key. A `graph-edge-evidence-v1` row becomes an
  *     `EdgeEvidence` vertex (ID `<evidenceRef>|<evidenceId>`); it has no outgoing edge because an
  *     evidence ID need not name a vertex.
  *   - PUBLISHED_IN is DERIVED from `work_node.venueId`: `Work -> Venue`, ID
  *     `published-in:<workId>` (a work has at most one venue).
  *   - RESOLVES_TO IS BUILT FROM `mention_resolution` ROWS ONLY (human ruling, Phase 7 completion
  *     round). A RESOLVED row becomes a `MentionResolution` vertex (ID
  *     `mention-resolution:<mentionId>`) with a `RESOLVES_TO` edge to its `Researcher` (ID
  *     `resolves-to:<mentionId>`). Vertex and edge carry `mentionId`, `workId`, `researcherId`,
  *     `identityStatus`, `identityConfidence`, `matchDecisionCount`, `policyVersion` and
  *     `sourceExportRunId`; the vertex's `record` is the row with its provenance. An UNRESOLVED row
  *     has NO such vertex and NO edge (its mention is an `AuthorMention` vertex). The Phase 6
  *     export is not changed, and no query template reads these elements yet.
  *   - NOT BUILT: [[Reserved]] (`DERIVED_FROM`), an EXPLICIT GAP. It needs a match-decision vertex,
  *     and no exported table holds `match-decision-v1` records: `mention_decision_link` holds LINK
  *     rows (a decision ID, its outcome, the link role and the counterpart reference per resolved
  *     mention), not the decisions. No MatchDecision vertex is fabricated from them. What the graph
  *     does carry: `matchDecisionCount`, validated against the JOINED link rows, and the row's
  *     `provenance.supportRef` (`mention-decision-link:<mentionId>`), which names those link rows
  *     (archived unchanged under `curated/`). Reifying the link rows themselves is possible but is
  *     a separate human decision (see `load.GraphValidator`).
  *
  * UNVERIFIED against a live cluster: property lookups by `id()` and by scalar property are served
  * by Neptune's built-in indexes; a `record` string of a few kilobytes is within the property size
  * limit (neither limit is on the fact sheet).
  */
object NeptuneGraphModel:
  import PropType.*

  val Record = "record"
  val SourceExportRunId = "sourceExportRunId"

  private def p(name: String, tpe: PropType, source: String): PropDef =
    PropDef(name, tpe, required = true, source)
  private def opt(name: String, tpe: PropType, source: String): PropDef =
    PropDef(name, tpe, required = false, source)

  private val recordProps: Vector[PropDef] = Vector(
    p(SourceExportRunId, STRING, "provenance.runId"),
    p(Record, STRING, "the row's canonical wire line")
  )

  // ---------------------------------------------------------------- vertices

  val Researcher: VertexDef = VertexDef(
    "Researcher",
    "researcherId",
    "researcher_node (researcher-node-v1)",
    Vector(
      p("researcherId", STRING, "researcherId"),
      p("displayName", STRING, "displayName"),
      p("normalizedName", STRING, "core Normalize.name(displayName)"),
      p("identityStatus", STRING, "identityStatus"),
      p("identityConfidence", DOUBLE, "identityConfidence"),
      p("memberMentionCount", LONG, "memberMentionCount"),
      p("policyVersion", STRING, "policyVersion")
    ) ++ recordProps
  )

  val Work: VertexDef = VertexDef(
    "Work",
    "workId",
    "work_node (work-node-v1)",
    Vector(
      p("workId", STRING, "workId"),
      p("title", STRING, "title"),
      opt("year", INT, "year"),
      opt("venueId", STRING, "venueId")
    ) ++ recordProps
  )

  val AuthorMention: VertexDef = VertexDef(
    "AuthorMention",
    "mentionId",
    "author_mention_node (author-mention-node-v1; unresolved mentions only)",
    Vector(
      p("mentionId", STRING, "mentionId"),
      p("workId", STRING, "workId"),
      p("position", INT, "position"),
      p("name", STRING, "name"),
      p("normalizedName", STRING, "normalizedName"),
      p("unresolvedReason", STRING, "unresolvedReason")
    ) ++ recordProps
  )

  private def named(label: String, idField: String, rows: String, extra: Vector[PropDef]) =
    VertexDef(
      label,
      idField,
      rows,
      Vector(
        p(idField, STRING, idField),
        p("name", STRING, "name"),
        p("normalizedName", STRING, "normalizedName")
      ) ++ extra ++ recordProps
    )

  val VenueVertex: VertexDef = named("Venue", "venueId", "venue (venue-v1)", Vector.empty)
  val InstitutionVertex: VertexDef = named(
    "Institution",
    "institutionId",
    "institution (institution-v1)",
    Vector(opt("countryCode", STRING, "countryCode"))
  )
  val TopicVertex: VertexDef = named("Topic", "topicId", "topic (topic-v1)", Vector.empty)

  val CoauthorSupport: VertexDef = VertexDef(
    "CoauthorSupport",
    "coauthor-edge-support:<edgeId>|<workId>",
    "coauthor_edge_support (coauthor-edge-support-v1)",
    Vector(
      p("edgeId", STRING, "edgeId"),
      p("windowKey", STRING, "windowKey"),
      p("workId", STRING, "workId"),
      p("year", INT, "year")
    ) ++ recordProps
  )

  val EdgeEvidence: VertexDef = VertexDef(
    "EdgeEvidence",
    "graph-edge-evidence:<edgeId>|<evidenceId>",
    "graph-edge-evidence-v1 rows of AFFILIATED_WITH / HAS_TOPIC edges",
    Vector(
      p("edgeId", STRING, "edgeId"),
      p("edgeType", STRING, "edgeType"),
      opt("windowKey", STRING, "windowKey"),
      p("evidenceId", STRING, "evidenceId")
    ) ++ recordProps
  )

  val GraphRun: VertexDef = VertexDef(
    "GraphRun",
    "graph-run:<graphRunId>",
    "the served-graph pointer (exactly one vertex); identical for every load of one exchange",
    Vector(
      p("graphRunId", STRING, "graphContentRunId(export run, exchange manifest hash)"),
      p(SourceExportRunId, STRING, "the export run of the loaded rows"),
      p("policyVersion", STRING, "policyVersion"),
      p("dataScope", STRING, "dataScope of the export manifest"),
      p("scratchCandidate", BOOL, "scratchCandidate of the export manifest"),
      p(Record, STRING, "core JSON of GraphRunInfo (holds the window list)")
    )
  )

  /** A RESOLVED `mention_resolution` row, reified (the way a support row is `CoauthorSupport`): the
    * exported fact "this DBLP author mention belongs to this researcher". It is NOT an
    * `AuthorMention` vertex (those exist only for UNRESOLVED mentions and need the mention's name
    * and position, which a resolution row does not carry) and it is NOT a match decision.
    */
  val MentionResolutionVertex: VertexDef = VertexDef(
    "MentionResolution",
    "mention-resolution:<mentionId>",
    "mention_resolution (mention-resolution-v1; RESOLVED rows only)",
    Vector(
      p("mentionId", STRING, "mentionId"),
      p("workId", STRING, "workId"),
      p("researcherId", STRING, "researcherId"),
      p("identityStatus", STRING, "identityStatus"),
      p("identityConfidence", DOUBLE, "identityConfidence"),
      p("matchDecisionCount", LONG, "matchDecisionCount"),
      p("policyVersion", STRING, "policyVersion")
    ) ++ recordProps
  )

  val Vertices: Vector[VertexDef] = Vector(
    Researcher,
    Work,
    AuthorMention,
    VenueVertex,
    InstitutionVertex,
    TopicVertex,
    CoauthorSupport,
    EdgeEvidence,
    MentionResolutionVertex,
    GraphRun
  )

  // ---------------------------------------------------------------- edges

  val Authored: EdgeDef = EdgeDef(
    "AUTHORED",
    "edgeId",
    Vector(Researcher.label, AuthorMention.label),
    Vector(Work.label),
    "authored_edge (authored-edge-v1); ~from = fromId, ~to = workId",
    Vector(
      p("edgeId", STRING, "edgeId"),
      p("resolution", STRING, "resolution"),
      opt("year", INT, "year"),
      p("policyVersion", STRING, "policyVersion")
    ) ++ recordProps
  )

  val CoauthoredWith: EdgeDef = EdgeDef(
    "COAUTHORED_WITH",
    "edgeId",
    Vector(Researcher.label),
    Vector(Researcher.label),
    "coauthored_with_edge (coauthored-with-edge-v1); ~from = researcherA, ~to = researcherB",
    Vector(
      p("edgeId", STRING, "edgeId"),
      p("researcherA", STRING, "researcherA"),
      p("researcherB", STRING, "researcherB"),
      p("windowKey", STRING, "windowKey"),
      p("jointPublicationCount", LONG, "jointPublicationCount"),
      p("firstCollaborationYear", INT, "firstCollaborationYear"),
      p("lastCollaborationYear", INT, "lastCollaborationYear"),
      p("supportRef", STRING, "supportRef"),
      p("graphCompleteness", STRING, "graphCompleteness"),
      p("policyVersion", STRING, "policyVersion")
    ) ++ recordProps
  )

  // Endpoint labels as the accepted Neptune handoff descriptor states them (consumer-handoff
  // neptune.json, keyColumns): affiliated_with.fromId -> Researcher, has_topic.fromId -> Work.
  private def relation(edgeType: EdgeClass, from: VertexDef, to: VertexDef): EdgeDef = EdgeDef(
    edgeType.toString,
    "edgeId",
    Vector(from.label),
    Vector(to.label),
    s"graph-edge-v2 rows with edgeType = $edgeType; ~from = fromId, ~to = toId",
    Vector(
      p("edgeId", STRING, "edgeId"),
      opt("windowKey", STRING, "windowKey"),
      p("policyVersion", STRING, "policyVersion"),
      p("evidenceCount", LONG, "evidenceCount"),
      p("evidenceRef", STRING, "evidenceRef")
    ) ++ recordProps
  )

  val AffiliatedWith: EdgeDef =
    relation(EdgeClass.AFFILIATED_WITH, Researcher, InstitutionVertex)
  val HasTopic: EdgeDef = relation(EdgeClass.HAS_TOPIC, Work, TopicVertex)

  val SupportedBy: EdgeDef = EdgeDef(
    "SUPPORTED_BY",
    "supported-by:<edgeId>|<workId>",
    Vector(CoauthorSupport.label),
    Vector(Work.label),
    "coauthor_edge_support; ~from = the CoauthorSupport vertex, ~to = workId",
    Vector(
      p("edgeId", STRING, "edgeId"),
      p("workId", STRING, "workId"),
      p(SourceExportRunId, STRING, "provenance.runId")
    )
  )

  val PublishedIn: EdgeDef = EdgeDef(
    "PUBLISHED_IN",
    "published-in:<workId>",
    Vector(Work.label),
    Vector(VenueVertex.label),
    "DERIVED from work_node rows with a venueId; ~from = workId, ~to = venueId",
    Vector(
      p("workId", STRING, "workId"),
      p("venueId", STRING, "venueId"),
      p(SourceExportRunId, STRING, "provenance.runId")
    )
  )

  /** RESOLVES_TO: the `MentionResolution` vertex of a RESOLVED mention -> its `Researcher`. Built
    * ONLY from an exported `mention_resolution` row; its scalar properties are copies of that row
    * (the full row, with its provenance, is the `record` of the vertex it starts at).
    */
  val ResolvesTo: EdgeDef = EdgeDef(
    EdgeClass.RESOLVES_TO.toString,
    "resolves-to:<mentionId>",
    Vector(MentionResolutionVertex.label),
    Vector(Researcher.label),
    "mention_resolution (RESOLVED rows); ~from = the MentionResolution vertex, ~to = researcherId",
    Vector(
      p("mentionId", STRING, "mentionId"),
      p("workId", STRING, "workId"),
      p("researcherId", STRING, "researcherId"),
      p("identityStatus", STRING, "identityStatus"),
      p("identityConfidence", DOUBLE, "identityConfidence"),
      p("matchDecisionCount", LONG, "matchDecisionCount"),
      p("policyVersion", STRING, "policyVersion"),
      p(SourceExportRunId, STRING, "provenance.runId")
    )
  )

  val Edges: Vector[EdgeDef] =
    Vector(Authored, CoauthoredWith, AffiliatedWith, HasTopic, SupportedBy, PublishedIn, ResolvesTo)

  /** Edge labels of the core `EdgeClass` that this model does NOT build; nothing defines or reads
    * them. DERIVED_FROM needs a match-decision vertex, and no exported table holds
    * `match-decision-v1` records (see the object comment).
    */
  val Reserved: Vector[String] = Vector(EdgeClass.DERIVED_FROM.toString)

  // ---------------------------------------------------------------- ID rules

  def supportVertexId(edgeId: CoauthorEdgeId, workId: WorkId): String =
    s"${CoauthoredWithEdge.supportRefFor(edgeId)}|${workId.value}"

  def supportedById(edgeId: CoauthorEdgeId, workId: WorkId): String =
    s"supported-by:${edgeId.value}|${workId.value}"

  def evidenceVertexId(edgeId: GraphEdgeIdV2, evidenceId: StableRef): String =
    s"${GraphEdgeV2.evidenceRefFor(edgeId)}|${evidenceId.value}"

  def publishedInId(workId: WorkId): String = s"published-in:${workId.value}"

  /** `mention-resolution:<mentionId>`: deterministic, one per mention, and in an ID namespace of
    * its own (`mention-resolution`, not the `mention` namespace of `AuthorMention` vertices).
    */
  def mentionResolutionVertexId(mentionId: AuthorMentionId): String =
    s"mention-resolution:${mentionId.value}"

  /** `resolves-to:<mentionId>`: a mention resolves to at most one researcher. */
  def resolvesToId(mentionId: AuthorMentionId): String = s"resolves-to:${mentionId.value}"

  def graphRunVertexId(info: GraphRunInfo): String = s"graph-run:${info.graphRunId.value}"

  /** THE `graphRunId` OF A SERVED GRAPH: an identifier of the graph CONTENT, derived from the
    * source export run and the SHA-256 of the load-exchange manifest the graph was built from. It
    * is NOT the ID of a load attempt: two loads of the same exchange, under whatever load run IDs,
    * produce the same `graphRunId`, hence the byte-identical `GraphRun` row with the same `~id`,
    * which the loader's documented "rows with the same `~id` are applied to one vertex" rule
    * tolerates. So an idempotent reload never leaves a second `GraphRun` vertex.
    *
    * The value has the `run-<uuid4>` form the core `RunId` type requires (the first 128 bits of the
    * digest with the version and variant bits set), but it is deterministic, never random. The load
    * run that prepared the files is recorded in the bulk-load manifest (`loadRunId`), the run
    * ledger and the artifact registry, not in the graph.
    *
    * A load of a DIFFERENT export into a cluster that already serves a graph has a different
    * `graphRunId` and would add a second `GraphRun` vertex. So would a RE-CONVERSION OF THE SAME
    * export: a new converter run writes a new exchange manifest, hence a new manifest hash and a
    * new `graphRunId`, even when every graph row is unchanged. With two `GraphRun` vertices every
    * read fails `Malformed` (closed). This module does not support either case; emptying or
    * replacing a served graph is a human decision.
    */
  def graphContentRunId(sourceExportRunId: RunId, exchangeManifestSha256: String): RunId =
    val h = Hashing.digest("graph-run-content", sourceExportRunId.value, exchangeManifestSha256)
    val variant = "89ab".charAt(Character.digit(h.charAt(16), 16) % 4)
    val uuid = s"${h.substring(0, 8)}-${h.substring(8, 12)}-4${h.substring(13, 16)}-" +
      s"$variant${h.substring(17, 20)}-${h.substring(20, 32)}"
    RunId.parse(s"run-$uuid").fold(e => throw IllegalStateException(e), identity)

  /** A fingerprint of everything that determines the property-graph shape: every label, ID rule,
    * endpoint label set and CSV header. A loader step hash includes it, so files prepared under one
    * model are never taken for files of another.
    */
  lazy val fingerprint: String =
    Hashing.digest(
      "neptune-graph-model",
      (Vertices.flatMap(d => Vector("vertex", d.label, d.idRule) ++ d.csvHeader) ++
        Edges.flatMap(d =>
          Vector("edge", d.label, d.idRule) ++ d.fromLabels ++ Vector("->") ++ d.toLabels ++
            d.csvHeader
        ))*
    )

  /** The lookup form of a researcher's display name (`GraphStore.researchersByName`). */
  def normalizedResearcherName(displayName: String): String = Normalize.name(displayName)

  // ---------------------------------------------------------------- rows

  import PropValue.{Flag, Real, Str, Whole}

  private def line[T](row: T)(using RecordCodec[T]): Either[String, String] =
    Wire
      .encode(row)
      .left
      .map(fs => s"row is not encodable (${fs.map(_.code).distinct.mkString(",")})")

  private def some(pairs: (String, Option[PropValue])*): Map[String, PropValue] =
    pairs.collect { case (k, Some(v)) => k -> v }.toMap

  def researcher(n: ResearcherNode): Either[String, VertexRow] =
    line(n).map { l =>
      VertexRow(
        n.researcherId.value,
        Researcher.label,
        Map(
          "researcherId" -> Str(n.researcherId.value),
          "displayName" -> Str(n.displayName),
          "normalizedName" -> Str(normalizedResearcherName(n.displayName)),
          "identityStatus" -> Str(n.identityStatus.toString),
          "identityConfidence" -> Real(n.identityConfidence),
          "memberMentionCount" -> Whole(n.memberMentionCount),
          "policyVersion" -> Str(n.policyVersion),
          SourceExportRunId -> Str(n.provenance.runId.value),
          Record -> Str(l)
        )
      )
    }

  def work(w: WorkNode): Either[String, VertexRow] =
    line(w).map { l =>
      VertexRow(
        w.workId.value,
        Work.label,
        Map(
          "workId" -> Str(w.workId.value),
          "title" -> Str(w.title),
          SourceExportRunId -> Str(w.provenance.runId.value),
          Record -> Str(l)
        ) ++ some(
          "year" -> w.year.map(y => Whole(y.toLong)),
          "venueId" -> w.venueId.map(v => Str(v.value))
        )
      )
    }

  /** The derived PUBLISHED_IN edge of a work, None when it has no venue. */
  def publishedIn(w: WorkNode): Option[EdgeRow] =
    w.venueId.map { v =>
      EdgeRow(
        publishedInId(w.workId),
        PublishedIn.label,
        w.workId.value,
        v.value,
        Map(
          "workId" -> Str(w.workId.value),
          "venueId" -> Str(v.value),
          SourceExportRunId -> Str(w.provenance.runId.value)
        )
      )
    }

  def authorMention(n: AuthorMentionNode): Either[String, VertexRow] =
    line(n).map { l =>
      VertexRow(
        n.mentionId.value,
        AuthorMention.label,
        Map(
          "mentionId" -> Str(n.mentionId.value),
          "workId" -> Str(n.workId.value),
          "position" -> Whole(n.position.toLong),
          "name" -> Str(n.name),
          "normalizedName" -> Str(n.normalizedName),
          "unresolvedReason" -> Str(n.unresolvedReason.toString),
          SourceExportRunId -> Str(n.provenance.runId.value),
          Record -> Str(l)
        )
      )
    }

  private def namedRow(
      d: VertexDef,
      id: StableRef,
      name: String,
      normalizedName: String,
      runId: String,
      l: String,
      extra: Map[String, PropValue]
  ): VertexRow =
    VertexRow(
      id.value,
      d.label,
      Map(
        d.idRule -> Str(id.value),
        "name" -> Str(name),
        "normalizedName" -> Str(normalizedName),
        SourceExportRunId -> Str(runId),
        Record -> Str(l)
      ) ++ extra
    )

  def venue(v: Venue): Either[String, VertexRow] =
    line(v).map(
      namedRow(
        VenueVertex,
        v.venueId,
        v.name,
        v.normalizedName,
        v.provenance.runId.value,
        _,
        Map.empty
      )
    )

  def institution(i: Institution): Either[String, VertexRow] =
    line(i).map(
      namedRow(
        InstitutionVertex,
        i.institutionId,
        i.name,
        i.normalizedName,
        i.provenance.runId.value,
        _,
        some("countryCode" -> i.countryCode.map(Str(_)))
      )
    )

  def topic(t: Topic): Either[String, VertexRow] =
    line(t).map(
      namedRow(
        TopicVertex,
        t.topicId,
        t.name,
        t.normalizedName,
        t.provenance.runId.value,
        _,
        Map.empty
      )
    )

  def authored(e: AuthoredEdge): Either[String, EdgeRow] =
    line(e).map { l =>
      EdgeRow(
        e.edgeId.value,
        Authored.label,
        e.fromId.value,
        e.workId.value,
        Map(
          "edgeId" -> Str(e.edgeId.value),
          "resolution" -> Str(e.resolution.toString),
          "policyVersion" -> Str(e.policyVersion),
          SourceExportRunId -> Str(e.provenance.runId.value),
          Record -> Str(l)
        ) ++ some("year" -> e.year.map(y => Whole(y.toLong)))
      )
    }

  def coauthoredWith(e: CoauthoredWithEdge): Either[String, EdgeRow] =
    line(e).map { l =>
      EdgeRow(
        e.edgeId.value,
        CoauthoredWith.label,
        e.researcherA.value,
        e.researcherB.value,
        Map(
          "edgeId" -> Str(e.edgeId.value),
          "researcherA" -> Str(e.researcherA.value),
          "researcherB" -> Str(e.researcherB.value),
          "windowKey" -> Str(e.windowKey.value),
          "jointPublicationCount" -> Whole(e.jointPublicationCount),
          "firstCollaborationYear" -> Whole(e.firstCollaborationYear.toLong),
          "lastCollaborationYear" -> Whole(e.lastCollaborationYear.toLong),
          "supportRef" -> Str(e.supportRef),
          "graphCompleteness" -> Str(e.graphCompleteness.toString),
          "policyVersion" -> Str(e.policyVersion),
          SourceExportRunId -> Str(e.provenance.runId.value),
          Record -> Str(l)
        )
      )
    }

  /** The `CoauthorSupport` vertex of one support row and its `SUPPORTED_BY` edge to the work. */
  def coauthorSupport(s: CoauthorEdgeSupport): Either[String, (VertexRow, EdgeRow)] =
    line(s).map { l =>
      val vertexId = supportVertexId(s.edgeId, s.workId)
      val run = Str(s.provenance.runId.value)
      val vertex = VertexRow(
        vertexId,
        CoauthorSupport.label,
        Map(
          "edgeId" -> Str(s.edgeId.value),
          "windowKey" -> Str(s.windowKey.value),
          "workId" -> Str(s.workId.value),
          "year" -> Whole(s.year.toLong),
          SourceExportRunId -> run,
          Record -> Str(l)
        )
      )
      val edge = EdgeRow(
        supportedById(s.edgeId, s.workId),
        SupportedBy.label,
        vertexId,
        s.workId.value,
        Map(
          "edgeId" -> Str(s.edgeId.value),
          "workId" -> Str(s.workId.value),
          SourceExportRunId -> run
        )
      )
      (vertex, edge)
    }

  /** The edge of an AFFILIATED_WITH or HAS_TOPIC row; Left for any other edge type. */
  def relationEdge(e: GraphEdgeV2): Either[String, EdgeRow] =
    val definition = e.edgeType match
      case EdgeClass.AFFILIATED_WITH => Right(AffiliatedWith)
      case EdgeClass.HAS_TOPIC       => Right(HasTopic)
      case other                     => Left(s"$other is not a relation edge of the model")
    for
      d <- definition
      l <- line(e)
    yield EdgeRow(
      e.edgeId.value,
      d.label,
      e.fromId.value,
      e.toId.value,
      Map(
        "edgeId" -> Str(e.edgeId.value),
        "policyVersion" -> Str(e.policyVersion),
        "evidenceCount" -> Whole(e.evidenceCount),
        "evidenceRef" -> Str(e.evidenceRef),
        SourceExportRunId -> Str(e.provenance.runId.value),
        Record -> Str(l)
      ) ++ some("windowKey" -> e.windowKey.map(k => Str(k.value)))
    )

  def edgeEvidence(v: GraphEdgeEvidence): Either[String, VertexRow] =
    line(v).map { l =>
      VertexRow(
        evidenceVertexId(v.edgeId, v.evidenceId),
        EdgeEvidence.label,
        Map(
          "edgeId" -> Str(v.edgeId.value),
          "edgeType" -> Str(v.edgeType.toString),
          "evidenceId" -> Str(v.evidenceId.value),
          SourceExportRunId -> Str(v.provenance.runId.value),
          Record -> Str(l)
        ) ++ some("windowKey" -> v.windowKey.map(k => Str(k.value)))
      )
    }

  /** The `MentionResolution` vertex of one RESOLVED row and its `RESOLVES_TO` edge to the
    * researcher. Left for an UNRESOLVED row (it resolves to nobody: its mention is an
    * `AuthorMention` vertex) and for a RESOLVED row without its identity fields (which the core
    * codec refuses anyway). Nothing is invented: every value is a field of the row.
    */
  def mentionResolution(r: MentionResolution): Either[String, (VertexRow, EdgeRow)] =
    (r.status, r.researcherId, r.identityStatus, r.identityConfidence) match
      case (MentionResolutionStatus.RESOLVED, Some(researcher), Some(status), Some(confidence)) =>
        line(r).map { l =>
          val vertexId = mentionResolutionVertexId(r.mentionId)
          val shared: Map[String, PropValue] = Map(
            "mentionId" -> Str(r.mentionId.value),
            "workId" -> Str(r.workId.value),
            "researcherId" -> Str(researcher.value),
            "identityStatus" -> Str(status.toString),
            "identityConfidence" -> Real(confidence),
            "matchDecisionCount" -> Whole(r.matchDecisionCount),
            "policyVersion" -> Str(r.policyVersion),
            SourceExportRunId -> Str(r.provenance.runId.value)
          )
          val vertex =
            VertexRow(vertexId, MentionResolutionVertex.label, shared + (Record -> Str(l)))
          val edge = EdgeRow(
            resolvesToId(r.mentionId),
            ResolvesTo.label,
            vertexId,
            researcher.value,
            shared
          )
          (vertex, edge)
        }
      case (MentionResolutionStatus.RESOLVED, _, _, _) =>
        Left("a RESOLVED mention_resolution row lacks its researcher or identity fields")
      case _ => Left("an UNRESOLVED mention_resolution row has no RESOLVES_TO edge")

  def graphRun(info: GraphRunInfo): VertexRow =
    VertexRow(
      graphRunVertexId(info),
      GraphRun.label,
      Map(
        "graphRunId" -> Str(info.graphRunId.value),
        SourceExportRunId -> Str(info.sourceExportRunId.value),
        "policyVersion" -> Str(info.policyVersion),
        "dataScope" -> Str(info.dataScope.toString),
        "scratchCandidate" -> Flag(info.scratchCandidate),
        Record -> Str(ScholarJson.write(info))
      )
    )

  // ---------------------------------------------------------------- conformance

  private def typed(v: PropValue, t: PropType): Boolean = (v, t) match
    case (_: Str, STRING)  => true
    case (Whole(n), INT)   => n >= Int.MinValue && n <= Int.MaxValue
    case (_: Whole, LONG)  => true
    case (Real(d), DOUBLE) => !d.isNaN && !d.isInfinite
    case (_: Flag, BOOL)   => true
    case _                 => false

  private def conforms(
      what: String,
      props: Map[String, PropValue],
      defs: Vector[PropDef]
  ): Either[String, Unit] =
    val byName = defs.map(d => d.name -> d).toMap
    val missing = defs.filter(d => d.required && !props.contains(d.name)).map(_.name)
    val unknown = props.keys.filterNot(byName.contains).toVector.sorted
    val wrong = props.toVector.collect {
      case (k, v) if byName.get(k).exists(d => !typed(v, d.tpe)) => k
    }.sorted
    if missing.nonEmpty then Left(s"$what lacks ${missing.mkString(", ")}")
    else if unknown.nonEmpty then Left(s"$what has undeclared ${unknown.mkString(", ")}")
    else if wrong.nonEmpty then Left(s"$what has mistyped ${wrong.mkString(", ")}")
    else Right(())

  /** Right iff the row has the label of a model vertex, every required property, no undeclared
    * property and only values of the declared types (finite doubles, Ints in range).
    */
  def check(row: VertexRow): Either[String, Unit] =
    Vertices.find(_.label == row.label) match
      case None    => Left(s"vertex label ${row.label} is not in the model")
      case Some(d) =>
        if row.id.isEmpty then Left("a vertex has an empty ~id")
        else conforms(s"${d.label} vertex", row.props, d.props)

  def check(row: EdgeRow): Either[String, Unit] =
    Edges.find(_.label == row.label) match
      case None    => Left(s"edge label ${row.label} is not in the model")
      case Some(d) =>
        if row.id.isEmpty || row.from.isEmpty || row.to.isEmpty then
          Left("an edge has an empty ~id, ~from or ~to")
        else conforms(s"${d.label} edge", row.props, d.props)
