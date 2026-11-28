package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.spark.sql.{DataFrame, Row}

import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{IdentifierRules, Normalize}
import scholarchain.spark.io.{Decoders, InputKind, InputSchemas, UpstreamFrames}
import scholarchain.spark.schema.SparkSchemas

/** U1: a SYNTHETIC entity-resolution projection (core work-link-v1 and source-ref-membership-v1)
  * and Phase 4 source works (source-work-v1) over fixture F1, every line a real core wire line.
  * Expected values are derived by hand below and in UpstreamLinksSuite.
  *
  * Decision links (F1 decisions plus four new ones, viewed from RESOLVED mentions):
  *   - (m(1,1), source-author:openalex:W1#1, ACCEPTED): membership -> R1 = m(1,1)'s researcher:
  *     JOINED (ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE without the projection);
  *   - (m(4,1) [R1], source-author:crossref:<doi>#1 [membership R2], ACCEPTED): a DIFFERENT
  *     researcher -> NOT_JOINED_DIFFERENT_RESEARCHER (membership is never changed);
  *   - (m(5,1) [R2], orcid-record:0000-0002-1825-0097 [membership R2], ACCEPTED): JOINED;
  *   - (m(8,1) [R1], source-author:openalex:W8#1 [no membership], ACCEPTED): unresolved ->
  *     ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE;
  *   - (m(8,2) [R2], source-author:openalex:W8#2 [membership R2], CONFLICT): CONFLICTING (a
  *     CONFLICT decision is never JOINED, even with a same-researcher counterpart).
  *
  * Authorships (source works):
  *   - openalex:W1, linked to W01, cluster ACCEPTED:
  *     - #1 OpenAlex I1 (institution-v1 I1 carries ROR 03bqmcz70) -> institution:ror:03bqmcz70
  *       (matched by OpenAlex ID through the ROR), membership R1;
  *     - #2 ROR 01rtyzb94 -> institution:ror:01rtyzb94 (matched by ROR), no membership (researcher
  *       unresolved), no institution node;
  *     - #3 OpenAlex I2 (institution-v1 I2 has no ROR) -> institution:openalex:I2, membership R3 (a
  *       CONFLICT researcher, status kept), no institution node;
  *     - #4 raw string "Institution 1" only, EQUAL to the name of institution-v1 I1 ->
  *       UNMATCHED_RAW_STRING_ONLY (never name-matched);
  *     - #5 nothing -> NO_AFFILIATION_DATA;
  *     - #6 OpenAlex I1 and ROR 03bqmcz70 plus a raw string -> ONE target institution:ror:03bqmcz70
  *       (distinct), the raw string not emitted;
  *   - crossref:<doi>, linked to W02 with cluster CONFLICT -> SOURCE_WORK_LINK_NOT_ACCEPTED;
  *   - openalex:W8, no work link -> SOURCE_WORK_NOT_LINKED (2 authorships).
  */
object U1:
  val ErLinkRun = "run-66666666-6666-4666-8666-666666666666"
  val ResearcherPolicy = "er-resolution-v1.synthetic.researcher"
  val WorkPolicy = "er-resolution-v1.synthetic.work"
  val Doi = "10.1145/3580305.3599432"
  val PersonOrcid = "0000-0002-1825-0097"

  private def r[A](e: Either[String, A]): A = e.fold(m => throw IllegalStateException(m), identity)
  private def run(s: String) = r(RunId.parse(s))
  private def ref(s: String) = r(StableRef.parse(s))
  private def src(s: String) = r(SourceRecordId.parse(s))
  def m(w: Int, p: Int): String = F1.m(w, p)

  val W1: SourceRecordId = r(SourceRecordId.of(SourceType.OPENALEX, "W1"))
  val W8: SourceRecordId = r(SourceRecordId.of(SourceType.OPENALEX, "W8"))
  val Cr: SourceRecordId = r(SourceRecordId.of(SourceType.CROSSREF, Doi))
  def author(w: SourceRecordId, p: Int): String = r(SourceRefs.author(w, p)).value
  val PersonRef: String = r(SourceRefs.person(PersonOrcid)).value

  /** F1 plus the four decisions of the class doc. */
  val fixture: Fixture = F1.fixture.copy(decisions =
    F1.fixture.decisions ++ Vector(
      (m(4, 1), author(Cr, 1), "ACCEPTED"),
      (m(5, 1), PersonRef, "ACCEPTED"),
      (m(8, 1), author(W8, 1), "ACCEPTED"),
      (m(8, 2), author(W8, 2), "CONFLICT")
    )
  )

  private def researcherOf(id: String) = F1.fixture.researchers.find(_.id == id).get

  private def projection(support: String, policy: String, erRun: String) = Provenance(
    sourceType = SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(run(erRun)),
    supportRef = Some(support),
    step = "entity-resolution.upstream-projection",
    stepVersion = "synthetic",
    policyVersion = Some(policy),
    runId = run(ErLinkRun)
  )

  /** A membership of `refValue` in researcher `researcher` (status copied from F1). */
  def membership(
      researcher: String,
      refValue: String,
      erRun: String = E2EInputs.ErResearcher
  ): SourceRefMembership =
    val fr = researcherOf(researcher)
    val rid = r(ResearcherId.parse(researcher))
    val sref = ref(refValue)
    val joinedBy = MatchDecisionId.of(ref(fr.mentions.head), sref, ResearcherPolicy, run(erRun))
    val (kind, record, position) = SourceRefs.classify(sref) match
      case Some(RefTarget.SourceAuthor(w, p)) => (SourceRefKind.SOURCE_AUTHOR, w, Some(p))
      case Some(RefTarget.Person(o))          =>
        (SourceRefKind.SOURCE_PERSON, src(s"orcid:$o"), None)
      case other => throw IllegalArgumentException(s"$refValue: $other")
    SourceRefMembership(
      membershipId = SourceRefMembershipId.of(rid, sref, ResearcherPolicy),
      researcherId = rid,
      ref = sref,
      refKind = kind,
      sourceRecordId = record,
      position = position,
      joinedBy = joinedBy,
      researcherIdentityStatus = MatchOutcome.valueOf(fr.status),
      researcherIdentityConfidence = fr.confidence,
      policyVersion = ResearcherPolicy,
      erRunId = run(erRun),
      provenance = projection(joinedBy.value, ResearcherPolicy, erRun)
    )

  val memberships: Vector[SourceRefMembership] = Vector(
    membership(F1.R(1), author(W1, 1)),
    membership(F1.R(3), author(W1, 3)),
    membership(F1.R(2), author(Cr, 1)),
    membership(F1.R(2), PersonRef),
    membership(F1.R(2), author(W8, 2))
  )

  def workLink(
      work: Int,
      linked: SourceRecordId,
      cluster: MatchOutcome,
      erRun: String = E2EInputs.ErWork
  ): WorkLink =
    val wid = r(WorkId.parse(Ids.work(work)))
    val decision = MatchDecisionId.of(ref(wid.value), ref(linked.value), WorkPolicy, run(erRun))
    WorkLink(
      linkId = WorkLinkId.of(wid, linked, WorkPolicy),
      workId = wid,
      linkedRef = linked,
      linkedSource = if linked.namespace == "openalex" then SourceType.OPENALEX
      else SourceType.CROSSREF,
      matchDecisionId = decision,
      decision = MatchOutcome.ACCEPTED,
      decisionConfidence = 0.99,
      matchPath = "EXACT_ID",
      identifierScheme = Some(IdentifierScheme.DOI),
      clusterIdentityStatus = cluster,
      clusterIdentityConfidence = 0.99,
      policyVersion = WorkPolicy,
      erRunId = run(erRun),
      provenance = projection(decision.value, WorkPolicy, erRun)
    )

  val workLinks: Vector[WorkLink] =
    Vector(workLink(1, W1, MatchOutcome.ACCEPTED), workLink(2, Cr, MatchOutcome.CONFLICT))

  /** Another export run of the SAME ER parents (review round 7, finding 1): rows produced by it are
    * identical to this export's rows except for `provenance.runId`.
    */
  val OtherErLinkRun = "run-66666666-6666-4666-8666-666666666667"

  /** `l` as produced by the export run `exportRun` (same ER run, decision and identity). */
  def producedBy(l: WorkLink, exportRun: String): WorkLink =
    l.copy(provenance = l.provenance.copy(runId = run(exportRun)))

  /** `m` as produced by the export run `exportRun` (same ER run, decision and identity). */
  def producedBy(m: SourceRefMembership, exportRun: String): SourceRefMembership =
    m.copy(provenance = m.provenance.copy(runId = run(exportRun)))

  private def sourceProv(w: SourceRecordId) = Provenance(
    sourceType = if w.namespace == "openalex" then SourceType.OPENALEX else SourceType.CROSSREF,
    sourceRecordId = Some(w),
    snapshot = Some("source-synthetic"),
    inputRunIds = Vector.empty,
    step = "hadoop.source-normalize",
    stepVersion = "synthetic",
    runId = run(E2EInputs.Ingest)
  )

  private def ident(scheme: IdentifierScheme, raw: String, w: SourceRecordId, kind: OpenAlexKind) =
    val (text, findings) = IdentifierRules.normalize(scheme, raw, "x", Some(kind)).get
    require(findings.isEmpty && text.value.nonEmpty, s"$scheme $raw")
    ExternalIdentifier(scheme, raw, text.value, sourceProv(w))

  def oa(w: SourceRecordId, i: Int): ExternalIdentifier =
    ident(IdentifierScheme.OPENALEX, s"https://openalex.org/I$i", w, OpenAlexKind.INSTITUTION)
  def ror(w: SourceRecordId, v: String): ExternalIdentifier =
    ident(IdentifierScheme.ROR, s"https://ror.org/$v", w, OpenAlexKind.INSTITUTION)

  private def sourceAuthor(
      p: Int,
      name: String,
      affiliations: Vector[ExternalIdentifier] = Vector.empty,
      raw: Vector[String] = Vector.empty
  ) = SourceAuthor(p, name, Normalize.name(name), Vector.empty, affiliations, raw)

  def sourceWork(w: SourceRecordId, authors: Vector[SourceAuthor]): SourceWork =
    val title = s"Source work ${w.value}"
    val openalex = w.namespace == "openalex"
    SourceWork(
      sourceRecordId = w,
      source = if openalex then SourceType.OPENALEX else SourceType.CROSSREF,
      title = title,
      normalizedTitle = Normalize.title(title),
      doi = Option.when(!openalex)(Normalize.doi(Doi)._1),
      externalIds =
        if openalex then
          Vector(
            ident(
              IdentifierScheme.OPENALEX,
              s"https://openalex.org/${w.value.stripPrefix("openalex:")}",
              w,
              OpenAlexKind.WORK
            )
          )
        else Vector.empty,
      authors = authors,
      findings = Vector.empty,
      provenance = sourceProv(w)
    )

  val sourceWorks: Vector[SourceWork] = Vector(
    sourceWork(
      W1,
      Vector(
        sourceAuthor(1, "Ann One", Vector(oa(W1, 1))),
        sourceAuthor(2, "Bob Two", Vector(ror(W1, F1.OtherRor))),
        sourceAuthor(3, "Cy Three", Vector(oa(W1, 2))),
        sourceAuthor(4, "Di Four", raw = Vector("Institution 1")),
        sourceAuthor(5, "Ed Five"),
        sourceAuthor(6, "Fay Six", Vector(oa(W1, 1), ror(W1, F1.Ror)), Vector("Somewhere"))
      )
    ),
    sourceWork(Cr, Vector(sourceAuthor(1, "Gus One", raw = Vector("Somewhere else")))),
    sourceWork(
      W8,
      Vector(sourceAuthor(1, "Hal One", raw = Vector("Elsewhere")), sourceAuthor(2, "Ivy Two"))
    )
  )

  def lines[T](xs: Seq[T])(using RecordCodec[T]): Vector[String] =
    xs.toVector.map(x =>
      Wire.encode(x).fold(e => throw IllegalStateException(e.toString), identity)
    )

  /** Decoded rows of `kind` through the production decoder (core codec). */
  private def frame(kind: String, ls: Vector[String]): DataFrame =
    val width = InputSchemas.of(kind).fields.length
    val rows = ls.map { l =>
      val row = Decoders.decode(kind, l, width)
      require(row.isNullAt(width), s"$kind line rejected: ${row.get(width)}")
      Row.fromSeq(row.toSeq.take(width))
    }
    SparkSchemas.rowsToFrame(TestSpark.spark, rows, InputSchemas.of(kind))

  def frames(
      links: Vector[WorkLink] = workLinks,
      members: Vector[SourceRefMembership] = memberships,
      works: Vector[SourceWork] = sourceWorks
  ): UpstreamFrames =
    UpstreamFrames(
      frame(InputKind.WorkLink, lines(links)),
      frame(InputKind.Membership, lines(members)),
      frame(InputKind.SourceWork, lines(works))
    )

  private def dataset(dir: Path, ls: Vector[String]): Unit =
    Files.createDirectories(dir)
    Files.writeString(dir.resolve("part-00000.jsonl"), ls.mkString("", "\n", "\n"), UTF_8)
    Files.writeString(dir.resolve("_SUCCESS"), "", UTF_8)

  /** Writes the ER projection run under `root/er-link` (manifest parents = the given ER runs) and
    * the source-work dataset into the ingest run of `inputs`; returns the projection directory.
    */
  def writeE2E(
      root: Path,
      inputs: Map[String, Path],
      parents: Seq[String] = Seq(E2EInputs.ErResearcher, E2EInputs.ErWork),
      members: Vector[SourceRefMembership] = memberships,
      links: Vector[WorkLink] = workLinks,
      works: Vector[SourceWork] = sourceWorks
  ): Path =
    val link = root.resolve("er-link")
    dataset(link.resolve("work-link"), lines(links))
    dataset(link.resolve("source-ref-membership"), lines(members))
    dataset(inputs("ingest").resolve("jobs/source-normalize/source-work"), lines(works))
    val man = E2EInputs
      .manifest(ErLinkRun, parents, "entity-resolution.upstream-projection", Map())
      .copy(outputSchemaVersions = UpstreamSchemas.ErProjectionOutputSchemaVersions.map(_.value))
    Files.createDirectories(link.resolve("_manifest"))
    Files.writeString(
      link.resolve("_manifest/run-manifest.json"),
      lines(Seq(man)).head + "\n",
      UTF_8
    )
    link

/** U2 (c13, HA35): U1 with source works whose raw affiliation strings fail the core
  * `rawAffiliation` rule (blank, CR/LF, U+0096, longer than 2048 UTF-16 units). Same source work
  * IDs, positions, links and memberships as U1; only raw strings (and the identifier of W1 #3)
  * differ. Expected values derived by hand:
  *   - openalex:W1 (linked, cluster ACCEPTED):
  *     - #1 (membership R1), no identifier, raw strings [1] "Valid A", [2] "" (BLANK), [3]
  *       "Line\r\nBreak" (CONTROL_CHARACTER), [4] "Dash\u0096X" (CONTROL_CHARACTER), [5] 2048 x 'a'
  *       (valid, the maximum), [6] 2049 x 'b' (TOO_LONG), [7] "\r\n" (BLANK and CONTROL_CHARACTER),
  *       [8] "Valid B" -> UNMATCHED_RAW_STRING_ONLY, rows for indices 1, 5, 8 (text exact), 5
  *       strings excluded;
  *     - #2 (no membership) ROR 01rtyzb94 plus invalid raw strings "Bad\nString" and "" ->
  *       MATCHED_BY_IDENTIFIER, one row, nothing excluded (raw strings are not candidates);
  *     - #3 (membership R3, CONFLICT) raw strings "Only\u0096Bad" (CONTROL_CHARACTER), 2049 x 'x'
  *       (TOO_LONG), " " (BLANK) -> ONLY_INVALID_RAW_STRINGS, no row, 3 strings excluded;
  *     - #4 "Institution 1" -> UNMATCHED_RAW_STRING_ONLY (as U1), one row;
  *     - #5 raw strings "" and a two-space string -> NO_AFFILIATION_DATA, no row, 2 strings
  *       excluded (BLANK);
  *     - #6 as U1 -> MATCHED_BY_IDENTIFIER, one row;
  *   - crossref:<doi> (link cluster CONFLICT): raw "Bad\rString" -> SOURCE_WORK_LINK_NOT_ACCEPTED,
  *     not a candidate, never counted;
  *   - openalex:W8 (no link): raw "Bad\u0096" and "" -> SOURCE_WORK_NOT_LINKED (2), never counted.
  *
  * Totals: outcomes MATCHED 2, UNMATCHED 2, NO_DATA 1, NOT_LINKED 2, NOT_ACCEPTED 1, ONLY_INVALID 1
  * (sum 9 = authorships); rows 6 (3 + 1 + 1 + 1), researcher-unresolved rows 3 (#2, #4, #6);
  * excluded strings 10 (5 + 3 + 2) in 3 authorships; reasons BLANK 5 (#1 [2], [7]; #3 [3]; #5 [1],
  * [2]), TOO_LONG 2 (#1 [6], #3 [2]), CONTROL_CHARACTER 4 (#1 [3], [4], [7]; #3 [1]), UNCLASSIFIED
  * 0; targets without an institution node 1 (#2's ROR; #6's ROR has a node).
  */
object U2:
  val Long2048: String = "a" * 2048
  val Long2049: String = "b" * 2049
  val MixedRaw: Vector[String] = Vector(
    "Valid A",
    "",
    "Line\r\nBreak",
    "Dash\u0096X",
    Long2048,
    Long2049,
    "\r\n",
    "Valid B"
  )

  private def author(
      p: Int,
      name: String,
      affiliations: Vector[ExternalIdentifier] = Vector.empty,
      raw: Vector[String] = Vector.empty
  ) = SourceAuthor(p, name, Normalize.name(name), Vector.empty, affiliations, raw)

  val sourceWorks: Vector[SourceWork] = Vector(
    U1.sourceWork(
      U1.W1,
      Vector(
        author(1, "Ann One", raw = MixedRaw),
        author(2, "Bob Two", Vector(U1.ror(U1.W1, F1.OtherRor)), Vector("Bad\nString", "")),
        author(3, "Cy Three", raw = Vector("Only\u0096Bad", "x" * 2049, " ")),
        author(4, "Di Four", raw = Vector("Institution 1")),
        author(5, "Ed Five", raw = Vector("", "  ")),
        author(
          6,
          "Fay Six",
          Vector(U1.oa(U1.W1, 1), U1.ror(U1.W1, F1.Ror)),
          Vector("Somewhere")
        )
      )
    ),
    U1.sourceWork(U1.Cr, Vector(author(1, "Gus One", raw = Vector("Bad\rString")))),
    U1.sourceWork(
      U1.W8,
      Vector(author(1, "Hal One", raw = Vector("Bad\u0096", "")), author(2, "Ivy Two"))
    )
  )
