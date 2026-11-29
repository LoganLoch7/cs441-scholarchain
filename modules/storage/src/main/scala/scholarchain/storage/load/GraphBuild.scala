package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import scholarchain.core.enums.{DataScope, MentionResolutionStatus}
import scholarchain.core.id.{CodePointOrder, RunId}
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.*
import scholarchain.core.port.GraphRunInfo
import scholarchain.core.time.WindowKey
import scholarchain.storage.neptune.{
  EdgeDef,
  EdgeRow,
  GremlinCsv,
  NeptuneGraphModel as M,
  PropValue,
  VertexDef,
  VertexRow
}

enum CheckSeverity:
  /** A violation fails the graph stage: no CSV file is written. */
  case FAIL

  /** A violation is counted and reported; the affected element is NOT derived. */
  case WARN

object CheckSeverity:
  given ScholarJson.ReadWriter[CheckSeverity] =
    ScholarJson.enumReadWriter("CheckSeverity", CheckSeverity.values)

/** The result of one named graph check: how many elements it examined, how many violate `rule`, and
  * up to three sanitised IDs of violating elements.
  */
final case class GraphCheck(
    name: String,
    severity: CheckSeverity,
    rule: String,
    examined: Long,
    violations: Long,
    examples: Vector[String]
):
  def passed: Boolean = violations == 0 || severity == CheckSeverity.WARN

object GraphCheck:
  given ScholarJson.ReadWriter[GraphCheck] = ScholarJson.macroRW

/** The identity of the graph a load builds (the `GraphRun` vertex). */
final case class GraphParams(
    graphRunId: RunId,
    sourceExportRunId: RunId,
    scratchCandidate: Boolean,
    dataScope: DataScope
)

/** The outcome of validating the graph tables of one exchange. */
final case class GraphValidation(
    info: GraphRunInfo,
    checks: Vector[GraphCheck],
    vertexCounts: Map[String, Long],
    edgeCounts: Map[String, Long],
    worksWithVenueId: Long,
    worksWithoutVenueId: Long,
    worksWithVenueIdButNoVenueRow: Long,
    venueIds: Set[String],
    mentionResolutionsResolved: Long = 0,
    mentionResolutionsUnresolved: Long = 0,
    mentionDecisionLinkRows: Long = 0,
    mentionDecisionLinkRowsJoined: Long = 0
):
  def failed: Vector[GraphCheck] = checks.filterNot(_.passed)
  def passed: Boolean = failed.isEmpty
  def check(name: String): Option[GraphCheck] = checks.find(_.name == name)

/** Validation of the property graph a load would write, from the rows of a [[TableRows]] ONLY (in a
  * load: the rows of a verified exchange). Pure: it reads rows and returns counts; it writes
  * nothing. Every row is turned into its model element with the `NeptuneGraphModel` row builders
  * and checked with `NeptuneGraphModel.check`, so what is validated is exactly what [[GraphEmit]]
  * later writes as CSV.
  *
  * NAMED CHECKS (severity FAIL unless stated; a failed check means no CSV is written):
  *   - `model-conformance`: every element passes `NeptuneGraphModel.check`;
  *   - `record-is-source-line`: the `record` property of every element with a source row is the
  *     row's canonical wire line, unchanged (so `graphCompleteness`, `status`, method and every
  *     other qualifier of the row is preserved, handoff N10);
  *   - `vertex-ids-unique`: no `~id` occurs twice across ALL vertex labels (handoff N9);
  *   - `vertex-id-namespaces-disjoint`: no ID namespace (the text before the first `:`) is used by
  *     two vertex labels (N9);
  *   - `edge-ids-unique`: no `~id` occurs twice across ALL edge labels;
  *   - `window-definitions-unique`: one `window_definition` row per window key;
  *   - `author-mention-work-exists`: an AuthorMention's `workId` is a Work;
  *   - `authored-endpoints`: `fromId` is a Researcher (RESOLVED) or an AuthorMention (UNRESOLVED)
  *     and `workId` is a Work;
  *   - `coauthor-endpoints`: `researcherA` and `researcherB` are Researcher vertices;
  *   - `coauthor-canonical-pair`: `researcherA < researcherB` in code-point order;
  *   - `coauthor-window-defined`: `windowKey` is a `window_definition` row;
  *   - `coauthor-support-ref`: `supportRef` is `coauthor-edge-support:<edgeId>`;
  *   - `coauthor-support-count`: `jointPublicationCount` equals the number of
  *     `coauthor_edge_support` rows of the edge (core `CoauthoredWithEdge`: the count is the
  *     distinct uncapped works of the window with both researchers, and the support rows are the
  *     rows of that table with the edge's ID; capped works have no edge and no support row);
  *   - `coauthor-support-years`: `firstCollaborationYear` / `lastCollaborationYear` are the minimum
  *     / maximum `year` of those support rows;
  *   - `coauthor-representative-works`: `representativeWorkIds` are the code-point-smallest min(K,
  *     count) work IDs of those support rows;
  *   - `support-edge-exists`: a support row's `edgeId` is an exported COAUTHORED_WITH edge of the
  *     same window;
  *   - `support-work-exists`: a support row's `workId` is a Work (the endpoint of SUPPORTED_BY);
  *   - `relation-endpoints`: AFFILIATED_WITH is Researcher -> Institution and HAS_TOPIC is Work ->
  *     Topic, both endpoints existing; a present `windowKey` is defined;
  *   - `relation-evidence`: the evidence rows of an edge satisfy core
  *     `GraphEdgeV2.checkAgainstEvidence` (count, representatives, set digest);
  *   - `evidence-edge-exists`: an evidence row belongs to an exported edge (same type and window);
  *   - `graph-policy-single`: the AUTHORED and COAUTHORED_WITH rows carry exactly one
  *     `policyVersion` (it becomes `GraphRunInfo.policyVersion`);
  *   - `graph-run-valid`: the one GraphRun pointer row the validator builds is a valid
  *     `GraphRunInfo` (its `graphRunId` differs from the export run, its windows are distinct, its
  *     policy version is a label). The validator always builds exactly one, so this check is about
  *     its validity, not its number;
  *   - `empty-string-required-properties`: a REQUIRED string property (IDs, lookup and ordering
  *     keys, `record`) is not empty. The CSV cannot carry an empty string (the loader creates no
  *     property for an empty field), so such an element would be loaded WITHOUT a property the read
  *     templates rely on;
  *   - `published-in-venue-exists` (WARN): a work whose `venueId` has no `venue` row gets NO
  *     PUBLISHED_IN edge; it is counted here. No Venue vertex is invented;
  *   - `empty-string-properties` (WARN): OPTIONAL string properties that are empty; the loader
  *     creates no property for them, which is what an absent optional value means anyway.
  *
  * RESOLVES_TO (built from `mention_resolution` rows only; see `NeptuneGraphModel`):
  *   - `resolves-to-endpoints`: a RESOLVED row's `researcherId` is a Researcher vertex and its
  *     `workId` is a Work vertex;
  *   - `resolves-to-identity`: its `identityStatus` and `identityConfidence` are those of that
  *     `researcher_node` row, unchanged (core `MentionResolution`: copied, never promoted);
  *   - `resolves-to-authored`: per (researcher, work), the number of RESOLVED rows equals
  *     `mentionCount` of the RESOLVED AUTHORED edge of that pair, in both directions (a pair with
  *     rows has the edge, an edge has its rows; core `AuthoredEdge`);
  *   - `resolves-to-decision-count`: `matchDecisionCount` equals the number of JOINED
  *     `mention_decision_link` rows of the mention (core `MentionDecisionLink.joinedCount`);
  *   - `resolution-unresolved-mention-exists`: an UNRESOLVED row's mention is an AuthorMention
  *     vertex (it gets no `MentionResolution` vertex and no RESOLVES_TO edge);
  *   - `decision-link-mention-resolved`: a `mention_decision_link` row names a RESOLVED mention and
  *     the researcher that mention resolves to.
  *
  * DERIVED_FROM IS NOT BUILT: AN EXPLICIT, RECORDED GAP. `mention_decision_link` is the only
  * exported table that names match decisions, and it holds LINK rows (`matchDecisionId`, the
  * decision outcome, the link role, the counterpart reference), not `match-decision-v1` records:
  * the decisions themselves (endpoints, scores, features, policy) are an INPUT of the Spark stage
  * and are not exported. No MatchDecision vertex is fabricated from the links. The link rows are
  * read here only for the two checks above and are archived unchanged; the validation counts them
  * (`mentionDecisionLinkRows`, `...Joined`) and the bulk-load manifest and load report state the
  * gap. Reifying each LINK row as a vertex with a DERIVED_FROM edge from its `MentionResolution`
  * vertex would be evidence-backed, but it is a different model decision (one vertex and one edge
  * per link row: about ten times the mention rows in the J5 export) and is left to a human ruling.
  */
object GraphValidator:
  private final class Tally(val name: String, val severity: CheckSeverity, val rule: String):
    var examined = 0L
    var violations = 0L
    private val examples = mutable.ArrayBuffer.empty[String]
    def bad(example: String): Unit =
      violations += 1
      if examples.size < 3 then examples += LoadText.shown(example)
    def check(ok: Boolean, example: => String): Unit =
      examined += 1
      if !ok then bad(example)
    def result: GraphCheck =
      GraphCheck(name, severity, rule, examined, violations, examples.toVector)

  private final class CoauthorFact(
      val window: String,
      val count: Long,
      val first: Int,
      val last: Int,
      val representatives: Vector[String],
      val limit: Int
  )

  private final class SupportFact(limit: Int):
    var rows = 0L
    var min = Int.MaxValue
    var max = Int.MinValue
    var smallest = Vector.empty[String]
    def add(workId: String, year: Int): Unit =
      rows += 1
      if year < min then min = year
      if year > max then max = year
      smallest = (smallest :+ workId).sorted(using CodePointOrder.ordering).take(limit)

  def validate(rows: TableRows, params: GraphParams): Either[LoadFailure, GraphValidation] =
    import CheckSeverity.{FAIL, WARN}
    val tallies = mutable.ArrayBuffer.empty[Tally]
    def tally(name: String, rule: String, severity: CheckSeverity = FAIL): Tally =
      val t = Tally(name, severity, rule)
      tallies += t
      t

    val conformance = tally("model-conformance", "every element passes NeptuneGraphModel.check")
    val recordLine =
      tally("record-is-source-line", "the record property is the row's canonical wire line")
    val vertexUnique = tally("vertex-ids-unique", "a vertex ~id occurs once across all labels")
    val namespaces =
      tally("vertex-id-namespaces-disjoint", "an ID namespace belongs to one vertex label")
    val edgeUnique = tally("edge-ids-unique", "an edge ~id occurs once across all labels")
    val windowsUnique = tally("window-definitions-unique", "one row per window key")
    val mentionWork = tally("author-mention-work-exists", "AuthorMention.workId is a Work")
    val authoredEnds =
      tally("authored-endpoints", "fromId is a Researcher or AuthorMention; workId is a Work")
    val coauthorEnds = tally("coauthor-endpoints", "researcherA and researcherB are Researchers")
    val canonical = tally("coauthor-canonical-pair", "researcherA < researcherB (code points)")
    val windowDefined = tally("coauthor-window-defined", "windowKey is a window_definition row")
    val supportRef = tally("coauthor-support-ref", "supportRef = coauthor-edge-support:<edgeId>")
    val supportCount =
      tally("coauthor-support-count", "jointPublicationCount = support rows of the edge")
    val supportYears =
      tally("coauthor-support-years", "first/last collaboration year = min/max support year")
    val representatives = tally(
      "coauthor-representative-works",
      "representativeWorkIds = smallest min(K, count) support work IDs"
    )
    val supportEdge =
      tally("support-edge-exists", "a support row belongs to an exported edge of its window")
    val supportWork = tally("support-work-exists", "a support row's workId is a Work")
    val relationEnds =
      tally("relation-endpoints", "AFFILIATED_WITH / HAS_TOPIC endpoints exist with their labels")
    val relationEvidence =
      tally("relation-evidence", "evidence rows match evidenceCount, representatives and digest")
    val evidenceEdge = tally("evidence-edge-exists", "an evidence row belongs to an exported edge")
    val resolvesEnds = tally(
      "resolves-to-endpoints",
      "a RESOLVED resolution's researcherId is a Researcher and its workId is a Work"
    )
    val resolvesIdentity = tally(
      "resolves-to-identity",
      "identityStatus and identityConfidence are the researcher_node row's, unchanged"
    )
    val resolvesAuthored = tally(
      "resolves-to-authored",
      "RESOLVED rows per (researcher, work) = mentionCount of that pair's RESOLVED AUTHORED edge"
    )
    val resolvesDecisions = tally(
      "resolves-to-decision-count",
      "matchDecisionCount = the JOINED mention_decision_link rows of the mention"
    )
    val unresolvedHasMention = tally(
      "resolution-unresolved-mention-exists",
      "an UNRESOLVED resolution's mention is an AuthorMention vertex"
    )
    val linkMention = tally(
      "decision-link-mention-resolved",
      "a mention_decision_link row names a RESOLVED mention and its researcher"
    )
    val policy =
      tally("graph-policy-single", "AUTHORED and COAUTHORED_WITH share one policyVersion")
    val graphRun = tally("graph-run-valid", "the GraphRun pointer row is a valid GraphRunInfo")
    val emptyRequired = tally(
      "empty-string-required-properties",
      "a required string property is not empty (the CSV cannot carry an empty string)"
    )
    val venueExists = tally(
      "published-in-venue-exists",
      "a work's venueId has a venue row (else no PUBLISHED_IN edge is derived)",
      WARN
    )
    val emptyStrings =
      tally("empty-string-properties", "optional string properties are not empty", WARN)
    val requiredProps: Map[String, Set[String]] =
      (M.Vertices.map(d => d.label -> d.props) ++ M.Edges.map(d => d.label -> d.props))
        .map((label, props) => label -> props.filter(_.required).map(_.name).toSet)
        .toMap

    val vertexLabel = mutable.HashMap.empty[String, String]
    val edgeIds = mutable.HashSet.empty[String]
    val vertexCounts = mutable.LinkedHashMap.empty[String, Long]
    val edgeCounts = mutable.LinkedHashMap.empty[String, Long]
    M.Vertices.foreach(d => vertexCounts(d.label) = 0L)
    M.Edges.foreach(d => edgeCounts(d.label) = 0L)

    def strings(label: String, id: String, props: Map[String, PropValue]): Unit =
      val required = requiredProps.getOrElse(label, Set.empty)
      props.foreach {
        case (k, PropValue.Str(s)) =>
          if required(k) then emptyRequired.check(s.nonEmpty, s"$label.$k $id")
          else emptyStrings.check(s.nonEmpty, s"$label.$k $id")
        case _ => ()
      }

    def vertex(built: Either[String, VertexRow], line: Option[String], id: String): Unit =
      built match
        case Left(_)  => conformance.check(false, id)
        case Right(v) =>
          conformance.check(M.check(v).isRight, v.id)
          line.foreach(l =>
            recordLine.check(v.props.get(M.Record).contains(PropValue.Str(l)), v.id)
          )
          strings(v.label, v.id, v.props)
          vertexUnique.check(!vertexLabel.contains(v.id), v.id)
          vertexLabel.getOrElseUpdate(v.id, v.label)
          vertexCounts(v.label) = vertexCounts(v.label) + 1

    def edge(built: Either[String, EdgeRow], line: Option[String], id: String): Unit =
      built match
        case Left(_)  => conformance.check(false, id)
        case Right(e) =>
          conformance.check(M.check(e).isRight, e.id)
          line.foreach(l =>
            recordLine.check(e.props.get(M.Record).contains(PropValue.Str(l)), e.id)
          )
          strings(e.label, e.id, e.props)
          edgeUnique.check(edgeIds.add(e.id), e.id)
          edgeCounts(e.label) = edgeCounts(e.label) + 1

    def is(id: String, labels: Vector[String]): Boolean =
      vertexLabel.get(id).exists(labels.contains)

    val windows = mutable.LinkedHashSet.empty[String]
    val venueIds = mutable.HashSet.empty[String]
    val policies = mutable.HashSet.empty[String]
    val coauthor = mutable.HashMap.empty[String, CoauthorFact]
    val support = mutable.HashMap.empty[String, SupportFact]
    val relations = mutable.HashMap.empty[String, GraphEdgeV2]
    val evidence = mutable.HashMap.empty[String, Vector[scholarchain.core.id.StableRef]]
    var worksWithVenue = 0L
    var worksWithoutVenue = 0L
    var worksVenueMissing = 0L
    // RESOLVES_TO: researcher -> (identityStatus, identityConfidence); RESOLVED AUTHORED pairs ->
    // mentionCount; RESOLVED rows per pair; RESOLVED mention -> (researcher, matchDecisionCount)
    val researcherIdentity = mutable.HashMap.empty[String, (String, Double)]
    val authoredResolved = mutable.HashMap.empty[(String, String), Int]
    val resolvedPerPair = mutable.HashMap.empty[(String, String), Int]
    val resolvedMention = mutable.HashMap.empty[String, (String, Long)]
    val joinedLinks = mutable.HashMap.empty[String, Long]
    var resolutionsResolved = 0L
    var resolutionsUnresolved = 0L
    var linkRows = 0L
    var linkRowsJoined = 0L
    val ok: Either[LoadFailure, Unit] = Right(())

    val read =
      for
        _ <- rows.rows(ExchangeTables.Windows) { (_, w) =>
          windowsUnique.check(windows.add(w.window.windowKey.value), w.window.windowKey.value)
          ok
        }
        _ <- rows.rows(ExchangeTables.Venues) { (l, v) =>
          vertex(M.venue(v), Some(l), v.venueId.value)
          venueIds += v.venueId.value
          ok
        }
        _ <- rows.rows(ExchangeTables.Institutions) { (l, i) =>
          vertex(M.institution(i), Some(l), i.institutionId.value)
          ok
        }
        _ <- rows.rows(ExchangeTables.Topics) { (l, t) =>
          vertex(M.topic(t), Some(l), t.topicId.value)
          ok
        }
        _ <- rows.rows(ExchangeTables.Researchers) { (l, r) =>
          vertex(M.researcher(r), Some(l), r.researcherId.value)
          researcherIdentity(r.researcherId.value) =
            (r.identityStatus.toString, r.identityConfidence)
          ok
        }
        _ <- rows.rows(ExchangeTables.Works) { (l, w) =>
          vertex(M.work(w), Some(l), w.workId.value)
          w.venueId match
            case None    => worksWithoutVenue += 1
            case Some(v) =>
              worksWithVenue += 1
              val present = venueIds.contains(v.value)
              venueExists.check(present, w.workId.value)
              if present then M.publishedIn(w).foreach(e => edge(Right(e), None, e.id))
              else worksVenueMissing += 1
          ok
        }
        _ <- rows.rows(ExchangeTables.AuthorMentions) { (l, m) =>
          vertex(M.authorMention(m), Some(l), m.mentionId.value)
          mentionWork.check(is(m.workId.value, Vector(M.Work.label)), m.mentionId.value)
          ok
        }
        _ <- rows.rows(ExchangeTables.Authored) { (l, e) =>
          edge(M.authored(e), Some(l), e.edgeId.value)
          val fromLabel =
            if e.resolution == MentionResolutionStatus.RESOLVED then M.Researcher.label
            else M.AuthorMention.label
          authoredEnds.check(
            is(e.fromId.value, Vector(fromLabel)) && is(e.workId.value, M.Authored.toLabels),
            e.edgeId.value
          )
          if e.resolution == MentionResolutionStatus.RESOLVED then
            authoredResolved((e.fromId.value, e.workId.value)) = e.mentionCount
          policies += e.policyVersion
          ok
        }
        _ <- rows.rows(ExchangeTables.MentionResolutions) { (l, r) =>
          val id = M.mentionResolutionVertexId(r.mentionId)
          if r.status == MentionResolutionStatus.RESOLVED then
            resolutionsResolved += 1
            M.mentionResolution(r) match
              case Left(_)       => conformance.check(false, id)
              case Right((v, e)) =>
                vertex(Right(v), Some(l), id)
                edge(Right(e), None, e.id)
            val researcher = r.researcherId.fold("")(_.value)
            resolvesEnds.check(
              is(researcher, M.ResolvesTo.toLabels) && is(r.workId.value, Vector(M.Work.label)),
              id
            )
            resolvesIdentity.check(
              researcherIdentity.get(researcher).exists { (status, confidence) =>
                r.identityStatus.exists(_.toString == status) &&
                r.identityConfidence.contains(confidence)
              },
              id
            )
            val pair = (researcher, r.workId.value)
            resolvedPerPair(pair) = resolvedPerPair.getOrElse(pair, 0) + 1
            resolvedMention(r.mentionId.value) = (researcher, r.matchDecisionCount)
          else
            resolutionsUnresolved += 1
            unresolvedHasMention.check(is(r.mentionId.value, Vector(M.AuthorMention.label)), id)
          ok
        }
        _ <- rows.rows(ExchangeTables.MentionDecisionLinks) { (_, link) =>
          linkRows += 1
          val mention = link.mentionId.value
          linkMention.check(
            resolvedMention.get(mention).exists(_._1 == link.researcherId.value),
            s"mention-decision-link:$mention"
          )
          if link.linkRole == scholarchain.core.enums.DecisionLinkRole.JOINED then
            linkRowsJoined += 1
            joinedLinks(mention) = joinedLinks.getOrElse(mention, 0L) + 1
          ok
        }
        _ <- rows.rows(ExchangeTables.Coauthored) { (l, e) =>
          edge(M.coauthoredWith(e), Some(l), e.edgeId.value)
          val id = e.edgeId.value
          coauthorEnds.check(
            is(e.researcherA.value, M.CoauthoredWith.fromLabels) &&
              is(e.researcherB.value, M.CoauthoredWith.toLabels),
            id
          )
          canonical.check(CodePointOrder.compare(e.researcherA.value, e.researcherB.value) < 0, id)
          windowDefined.check(windows.contains(e.windowKey.value), id)
          supportRef.check(e.supportRef == CoauthoredWithEdge.supportRefFor(e.edgeId), id)
          policies += e.policyVersion
          coauthor(id) = CoauthorFact(
            e.windowKey.value,
            e.jointPublicationCount,
            e.firstCollaborationYear,
            e.lastCollaborationYear,
            e.representativeWorkIds.map(_.value),
            e.representativeWorkLimit
          )
          ok
        }
        _ <- rows.rows(ExchangeTables.CoauthorSupport) { (l, s) =>
          val id = M.supportVertexId(s.edgeId, s.workId)
          M.coauthorSupport(s) match
            case Left(_)       => conformance.check(false, id)
            case Right((v, e)) =>
              vertex(Right(v), Some(l), id)
              edge(Right(e), None, e.id)
          val fact = coauthor.get(s.edgeId.value)
          supportEdge.check(fact.exists(_.window == s.windowKey.value), id)
          supportWork.check(is(s.workId.value, M.SupportedBy.toLabels), id)
          fact.foreach { f =>
            support
              .getOrElseUpdate(s.edgeId.value, SupportFact(f.limit))
              .add(s.workId.value, s.year)
          }
          ok
        }
        _ <- relationTable(rows, ExchangeTables.AffiliatedWith, M.AffiliatedWith) { (l, e) =>
          edge(M.relationEdge(e), Some(l), e.edgeId.value)
          relationEnds.check(
            is(e.fromId.value, M.AffiliatedWith.fromLabels) &&
              is(e.toId.value, M.AffiliatedWith.toLabels) &&
              e.windowKey.forall(k => windows.contains(k.value)),
            e.edgeId.value
          )
          relations(e.edgeId.value) = e
        }
        _ <- relationTable(rows, ExchangeTables.HasTopic, M.HasTopic) { (l, e) =>
          edge(M.relationEdge(e), Some(l), e.edgeId.value)
          relationEnds.check(
            is(e.fromId.value, M.HasTopic.fromLabels) && is(e.toId.value, M.HasTopic.toLabels) &&
              e.windowKey.forall(k => windows.contains(k.value)),
            e.edgeId.value
          )
          relations(e.edgeId.value) = e
        }
        _ <- Vector(ExchangeTables.AffiliatedWithEvidence, ExchangeTables.HasTopicEvidence)
          .foldLeft[Either[LoadFailure, Long]](Right(0L)) { (acc, table) =>
            acc.flatMap { _ =>
              rows.rows(table) { (l, v) =>
                val id = M.evidenceVertexId(v.edgeId, v.evidenceId)
                vertex(M.edgeEvidence(v), Some(l), id)
                evidenceEdge.check(
                  relations.get(v.edgeId.value).exists(GraphEdgeEvidence.matchesEdge(v, _)),
                  id
                )
                evidence(v.edgeId.value) =
                  evidence.getOrElse(v.edgeId.value, Vector.empty) :+ v.evidenceId
                ok
              }
            }
          }
      yield ()

    read.map { _ =>
      coauthor.foreach { (id, f) =>
        val s = support.get(id)
        supportCount.check(s.exists(_.rows == f.count), id)
        supportYears.check(s.exists(x => x.min == f.first && x.max == f.last), id)
        representatives.check(s.exists(_.smallest == f.representatives), id)
      }
      relations.foreach { (id, e) =>
        relationEvidence.check(
          GraphEdgeV2.checkAgainstEvidence(e, evidence.getOrElse(id, Vector.empty)).isEmpty,
          id
        )
      }
      resolvedMention.foreach { case (mention, (_, count)) =>
        resolvesDecisions.check(
          joinedLinks.getOrElse(mention, 0L) == count,
          s"mention-resolution:$mention"
        )
      }
      (authoredResolved.keySet ++ resolvedPerPair.keySet).foreach { pair =>
        resolvesAuthored.check(
          authoredResolved.get(pair).exists(n => resolvedPerPair.get(pair).contains(n)),
          s"${pair._1}|${pair._2}"
        )
      }
      vertexLabel.toVector
        .map((id, label) => id.takeWhile(_ != ':') -> label)
        .groupMap(_._1)(_._2)
        .foreach((ns, labels) => namespaces.check(labels.distinct.size == 1, ns))
      policy.check(policies.size == 1, policies.toVector.sorted.mkString("|"))
      val info = GraphRunInfo(
        params.graphRunId,
        params.sourceExportRunId,
        windows.toVector
          .flatMap(WindowKey.parse(_).toOption)
          .sortBy(k => (k.window.startYear, k.window.endYear)),
        policies.toVector.sorted.headOption.getOrElse("unknown"),
        params.dataScope,
        params.scratchCandidate
      )
      val run = M.graphRun(info)
      graphRun.check(GraphRunInfo.validate(info).isEmpty, run.id)
      vertex(Right(run), None, run.id)
      GraphValidation(
        info,
        tallies.toVector.map(_.result),
        vertexCounts.toMap,
        edgeCounts.toMap,
        worksWithVenue,
        worksWithoutVenue,
        worksVenueMissing,
        venueIds.toSet,
        resolutionsResolved,
        resolutionsUnresolved,
        linkRows,
        linkRowsJoined
      )
    }

  private def relationTable(rows: TableRows, table: TableRef[GraphEdgeV2], d: EdgeDef)(
      f: (String, GraphEdgeV2) => Unit
  ): Either[LoadFailure, Long] =
    rows.rows(table) { (l, e) =>
      if e.edgeType.toString != d.label then
        Left(
          LoadFailure.verification(
            "WRONG_EDGE_TYPE",
            s"table ${table.name} holds a ${e.edgeType} row"
          )
        )
      else
        f(l, e)
        Right(())
    }

/** One CSV file set of the bulk load: a vertex label or an edge label. */
final case class EmitGroup(kind: String, label: String, header: Vector[String])

/** The CSV lines of a validated graph, label by label (pass 2 of the graph stage). The rows are
  * built by the same `NeptuneGraphModel` builders [[GraphValidator]] checked; a PUBLISHED_IN edge
  * is emitted only for a work whose venue row exists (`GraphValidation.venueIds`).
  */
object GraphEmit:
  val VertexKind = "vertex"
  val EdgeKind = "edge"

  val Groups: Vector[EmitGroup] =
    M.Vertices.map(d => EmitGroup(VertexKind, d.label, d.csvHeader)) ++
      M.Edges.map(d => EmitGroup(EdgeKind, d.label, d.csvHeader))

  private def vertexDef(label: String): VertexDef = M.Vertices.find(_.label == label).get
  private def edgeDef(label: String): EdgeDef = M.Edges.find(_.label == label).get

  /** The `(~id, CSV line bytes)` of every element of `group`, in input order, with the value
    * statistics of the group. Left when a row does not build (it passed validation, so this means
    * the source changed: fail closed).
    */
  def lines(
      group: EmitGroup,
      rows: TableRows,
      validation: GraphValidation
  ): Either[LoadFailure, (Vector[(String, Array[Byte])], GremlinCsv.Stats)] =
    val out = Vector.newBuilder[(String, Array[Byte])]
    var stats = GremlinCsv.Stats()
    def broken(why: String): LoadFailure =
      LoadFailure.step("GRAPH_ROW_NOT_BUILDABLE", s"${group.label}: ${LoadText.bounded(why, 160)}")
    def v(built: Either[String, VertexRow]): Either[LoadFailure, Unit] =
      built.flatMap(r => M.check(r).map(_ => r)).left.map(broken).map { r =>
        out += r.id -> GremlinCsv.vertexLine(vertexDef(group.label), r).getBytes(UTF_8)
        stats = stats.plus(r.props)
      }
    def e(built: Either[String, EdgeRow]): Either[LoadFailure, Unit] =
      built.flatMap(r => M.check(r).map(_ => r)).left.map(broken).map { r =>
        out += r.id -> GremlinCsv.edgeLine(edgeDef(group.label), r).getBytes(UTF_8)
        stats = stats.plus(r.props)
      }
    val T = ExchangeTables
    val done: Either[LoadFailure, Any] = (group.kind, group.label) match
      case (VertexKind, "GraphRun")      => v(Right(M.graphRun(validation.info)))
      case (VertexKind, "Researcher")    => rows.rows(T.Researchers)((_, r) => v(M.researcher(r)))
      case (VertexKind, "Work")          => rows.rows(T.Works)((_, r) => v(M.work(r)))
      case (VertexKind, "AuthorMention") =>
        rows.rows(T.AuthorMentions)((_, r) => v(M.authorMention(r)))
      case (VertexKind, "Venue")       => rows.rows(T.Venues)((_, r) => v(M.venue(r)))
      case (VertexKind, "Institution") => rows.rows(T.Institutions)((_, r) => v(M.institution(r)))
      case (VertexKind, "Topic")       => rows.rows(T.Topics)((_, r) => v(M.topic(r)))
      case (VertexKind, "CoauthorSupport") =>
        rows.rows(T.CoauthorSupport)((_, r) => v(M.coauthorSupport(r).map(_._1)))
      case (VertexKind, "EdgeEvidence") =>
        rows
          .rows(T.AffiliatedWithEvidence)((_, r) => v(M.edgeEvidence(r)))
          .flatMap(_ => rows.rows(T.HasTopicEvidence)((_, r) => v(M.edgeEvidence(r))))
      case (EdgeKind, "AUTHORED")        => rows.rows(T.Authored)((_, r) => e(M.authored(r)))
      case (EdgeKind, "COAUTHORED_WITH") =>
        rows.rows(T.Coauthored)((_, r) => e(M.coauthoredWith(r)))
      case (EdgeKind, "AFFILIATED_WITH") =>
        rows.rows(T.AffiliatedWith)((_, r) => e(M.relationEdge(r)))
      case (EdgeKind, "HAS_TOPIC")    => rows.rows(T.HasTopic)((_, r) => e(M.relationEdge(r)))
      case (EdgeKind, "SUPPORTED_BY") =>
        rows.rows(T.CoauthorSupport)((_, r) => e(M.coauthorSupport(r).map(_._2)))
      case (VertexKind, "MentionResolution") =>
        rows.rows(T.MentionResolutions) { (_, r) =>
          if r.status == MentionResolutionStatus.RESOLVED then v(M.mentionResolution(r).map(_._1))
          else Right(())
        }
      case (EdgeKind, "RESOLVES_TO") =>
        rows.rows(T.MentionResolutions) { (_, r) =>
          if r.status == MentionResolutionStatus.RESOLVED then e(M.mentionResolution(r).map(_._2))
          else Right(())
        }
      case (EdgeKind, "PUBLISHED_IN") =>
        rows.rows(T.Works) { (_, w) =>
          M.publishedIn(w).filter(x => validation.venueIds.contains(x.to)) match
            case Some(edge) => e(Right(edge))
            case None       => Right(())
        }
      case _ => Left(broken("no source is defined for this label"))
    done.map(_ => (out.result(), stats))
