package scholarchain.core

import scholarchain.core.Fixtures.*
import scholarchain.core.blocking.*
import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{FindingCode, SourceText, SourceYear, ValidationFinding}

/** Synthetic Phase 4 fixtures. Every identifier is invented for tests, except the ORCID iD
  * 0000-0002-1825-0097 (ORCID's documentation example) and the Ringgold ID 4617 (observed in the
  * committed ORCID sample). The ROR ID 0abcdef23 is synthetic, with a valid check value.
  */
object P4Fixtures:
  def ref(s: String): StableRef = right(StableRef.parse(s))

  val openAlexWork: SourceRecordId = right(SourceRecordId.parse("openalex:W1000000001"))

  val openAlexProvenance: Provenance = Provenance(
    SourceType.OPENALEX,
    sourceRecordId = Some(openAlexWork),
    snapshot = Some("fixture-snapshot-1"),
    inputRunIds = Vector.empty,
    step = "hadoop.openalex-normalize",
    stepVersion = "0.1.0",
    runId = runId
  )

  val blockingProvenance: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(upstreamRunId),
    step = "hadoop.candidate-blocking",
    stepVersion = "0.1.0",
    runId = runId
  )

  def oa(scheme: IdentifierScheme, raw: String, normalized: Option[String]): ExternalIdentifier =
    ExternalIdentifier(scheme, raw, normalized, openAlexProvenance)

  val orcid = "0000-0002-1825-0097"

  val author1: SourceAuthor = SourceAuthor(
    position = 1,
    name = "Ada Example",
    normalizedName = "ada example",
    sourceAuthorIds = Vector(
      oa(IdentifierScheme.OPENALEX, "https://openalex.org/A1000000002", Some("A1000000002")),
      oa(IdentifierScheme.ORCID, s"https://orcid.org/$orcid", Some(orcid))
    ),
    affiliations = Vector(
      oa(IdentifierScheme.OPENALEX, "https://openalex.org/I1000000003", Some("I1000000003")),
      oa(IdentifierScheme.ROR, "https://ror.org/0abcdef23", Some("0abcdef23"))
    ),
    rawAffiliations = Vector("Example University, Example City"),
    rawName = Some("A. Example")
  )

  val author2: SourceAuthor = SourceAuthor(
    position = 2,
    name = "Bo Sample",
    normalizedName = "bo sample",
    sourceAuthorIds = Vector(oa(IdentifierScheme.OPENALEX, "https://openalex.org/X12", None)),
    affiliations = Vector.empty,
    rawAffiliations = Vector.empty
  )

  val sourceWork: SourceWork = SourceWork(
    sourceRecordId = openAlexWork,
    source = SourceType.OPENALEX,
    title = "Graph-Based Collaboration: A Study",
    normalizedTitle = "graph based collaboration a study",
    year = Some(SourceYear("2024", Some(2024))),
    doi = Some(SourceText("https://doi.org/10.1234/EXAMPLE", Some("10.1234/example"))),
    externalIds = Vector(
      oa(IdentifierScheme.OPENALEX, "https://openalex.org/W1000000001", Some("W1000000001"))
    ),
    venueText = Some("Example Conference"),
    authors = Vector(author1, author2),
    findings = Vector(
      ValidationFinding(
        FindingCode.OPENALEX_ID_MALFORMED,
        "authors[1].sourceAuthorIds[0]",
        "'https://openalex.org/X12' (expected A)"
      )
    ),
    provenance = openAlexProvenance
  )

  val orcidProvenance: Provenance = S2Fixtures.orcidProvenance

  def orcidId(scheme: IdentifierScheme, raw: String, normalized: String): ExternalIdentifier =
    ExternalIdentifier(scheme, raw, Some(normalized), orcidProvenance)

  val person: SourcePerson = SourcePerson(
    sourceRecordId = right(SourceRecordId.parse("orcid:0000-0002-1825-0097")),
    orcid = SourceText("0000-0002-1825-0097", Some("0000-0002-1825-0097")),
    givenNames = Some("Ada"),
    familyName = Some("Example"),
    workDois = Vector(
      SourceText("10.1234/EXAMPLE", Some("10.1234/example")),
      SourceText("11589/246923")
    ),
    employments = Vector(
      SourceEmployment(
        Some("Example University"),
        Some("ROR"),
        Some("https://ror.org/0abcdef23"),
        Some(orcidId(IdentifierScheme.ROR, "https://ror.org/0abcdef23", "0abcdef23"))
      ),
      SourceEmployment(
        Some("Example Institute"),
        Some("RINGGOLD"),
        Some("4617"),
        Some(orcidId(IdentifierScheme.RINGGOLD, "4617", "4617"))
      ),
      SourceEmployment(Some("Example Startup"))
    ),
    findings =
      Vector(ValidationFinding(FindingCode.DOI_MALFORMED, "workDois[1]", "'11589/246923'")),
    provenance = orcidProvenance
  )

  val dblpMetadata: DblpWorkMetadata = DblpWorkMetadata(
    workId = workId,
    sourceRecordId = dblpRecord,
    recordType = DblpRecordType.INPROCEEDINGS,
    booktitle = Some("EXAMPLE"),
    ee = Vector("https://doi.org/10.1234/EXAMPLE"),
    urls = Vector("db/conf/example/example2024.html#Example2024"),
    crossref = Some("conf/example/2024"),
    provenance = dblpProvenance
  )

  val doiGroup: ExactIdentifierGroup = ExactIdentifierGroup(
    scheme = IdentifierScheme.DOI,
    normalizedValue = "10.1234/example",
    members = Vector(ref("dblp:conf/example/Example2024"), ref("openalex:W1000000001")),
    memberCount = 2,
    truncated = false,
    sources = Vector(SourceType.DBLP, SourceType.OPENALEX),
    status = ExactGroupStatus.CROSS_SOURCE,
    provenance = blockingProvenance
  )

  val mentionRef: StableRef = ref("mention:dblp:conf/example/Example2024#1")
  val sourceAuthorRef: StableRef = ref("source-author:openalex:W1000000001#1")

  /** Written out field by field (independent of the builders, which tests compare against it). */
  val mentionSignature: ResearcherSignature = ResearcherSignature(
    ref = mentionRef,
    refKind = RefKind.DBLP_MENTION,
    sourceRecordId = dblpRecord,
    displayNames = Vector("Ada Example"),
    workRef = Some(ref("dblp:conf/example/Example2024")),
    workDoi = Some("10.1234/example"),
    position = Some(1),
    orcids = Vector.empty,
    dblpPids = Vector.empty,
    coauthorDisplayNames = Vector(work.authors(1).name),
    teamSize = Some(2),
    affiliations = Vector.empty,
    claimedWorkDois = Vector.empty
  )

  val authorSignature: ResearcherSignature = ResearcherSignature(
    ref = sourceAuthorRef,
    refKind = RefKind.SOURCE_AUTHOR,
    sourceRecordId = openAlexWork,
    displayNames = Vector("Ada Example", "A. Example"),
    workRef = Some(ref("openalex:W1000000001")),
    workDoi = Some("10.1234/example"),
    position = Some(1),
    orcids = Vector("0000-0002-1825-0097"),
    dblpPids = Vector.empty,
    coauthorDisplayNames = Vector("Bo Sample"),
    teamSize = Some(2),
    affiliations = Vector("Example University, Example City"),
    claimedWorkDois = Vector.empty
  )

  // Hand-computed with an independent SHA-256 implementation over the canonical JSON.
  val mentionDigest = "ce86dd138ccce7c7307949e849711df6e1669ac999f668bb47942ba015d7103b"
  val authorDigest = "6ba8ba375d5e8dc3aff7c37dfc0a28307a031308e80128b6f6abbcba98e09e27"

  val signature: CandidateSignature = CandidateSignature(
    ref = sourceAuthorRef,
    entityKind = CandidateEntityKind.RESEARCHER,
    researcher = Some(authorSignature),
    signatureDigest = authorDigest,
    blockingVersion = "blocking-v1",
    runId = runId,
    provenance = blockingProvenance
  )

  val rdpKey = "rdp:1|10.1234/example"
  val rnKey = "rn:example|a"
  val rdpBlockId: BlockId = right(
    BlockId.parse("block:v1:a6c3d4262cee6693294e679bab49a10ec0e11c0e4f9f8a33d0750cd5113b9e2f")
  )
  val rnBlockId: BlockId = right(
    BlockId.parse("block:v1:1d611af9742db320fd7936eea95cf9ec51ed1f82fd8d7793e3447fb141ea3b2a")
  )
  val pairId: CandidatePairId =
    right(
      CandidatePairId.parse(
        "cand:v1:ab557fa421c50ba82090efe572f4a15be7860b6e17da4c00d049a07e5181ea13"
      )
    )

  /** The features-v1 values of the fixture pair, derived by hand (see FeatureSuite). */
  val pairFeatures: Map[String, Double] = Map(
    "coauthor.jaccard" -> 1.0,
    "coauthor.shared" -> 1.0,
    "name.familyEqual" -> 1.0,
    "name.firstGivenFull" -> 1.0,
    "name.initialsCompatible" -> 1.0,
    "name.jw" -> 1.0,
    "name.tokenJaccard" -> 1.0,
    "position.absDiff" -> 0.0,
    "work.doiEqual" -> 1.0
  )

  val candidate: MatchCandidate = MatchCandidate(
    pairId = pairId,
    entityKind = CandidateEntityKind.RESEARCHER,
    refA = mentionRef,
    refB = sourceAuthorRef,
    refKindA = RefKind.DBLP_MENTION,
    refKindB = RefKind.SOURCE_AUTHOR,
    sourceRecordIdA = dblpRecord,
    sourceRecordIdB = openAlexWork,
    blockKeys = Vector(rdpKey, rnKey),
    blockIds = Vector(rdpBlockId, rnBlockId),
    features = pairFeatures,
    blockingVersion = "blocking-v1",
    featureVersion = "features-v1",
    normalizeVersion = "normalize-v1",
    signatureDigestA = mentionDigest,
    signatureDigestB = authorDigest,
    inputDigest = "36d95a0a3cb53446e75843d7794acb39f49af74961c37eab58c842b0c261b02e",
    datasetSnapshot = "fixture-snapshot-1",
    runId = runId,
    provenance = blockingProvenance
  )

  /** Computed independently of core (Python hashlib): lowercase hex SHA-256 of the UTF-8 strings
    * "candidate-block-members", "blocking-v1", rnBlockId, mentionRef and sourceAuthorRef joined by
    * single NUL bytes. Cross-check with printf (NUL written as backslash-zero) piped to sha256sum.
    */
  val blockMembersDigest = "2dc86e495c6bf4bb280c3f83255850aef7d8d74688de5704791da76a500a0c0e"

  val block: CandidateBlock = CandidateBlock(
    blockId = rnBlockId,
    blockingVersion = "blocking-v1",
    entityKind = CandidateEntityKind.RESEARCHER,
    kind = "rn",
    level = 1,
    renderedKey = rnKey,
    status = BlockStatus.EMITTED,
    memberCount = 2,
    membersDigest = blockMembersDigest,
    eligiblePairCount = 1,
    emittedPairCount = 1,
    coveredPairCount = 0,
    maxBlockSize = 7,
    runId = runId,
    provenance = blockingProvenance
  )

  def member(ordinal: Long, r: StableRef): CandidateBlockMember =
    CandidateBlockMember(rnBlockId, ordinal, r, "blocking-v1", runId, blockingProvenance)

  val blockMembers: Vector[CandidateBlockMember] =
    Vector(member(1, mentionRef), member(2, sourceAuthorRef))

  val exclusion: BlockingExclusion = BlockingExclusion(
    ref = ref("source-author:crossref:10.1234/example#3"),
    reasonCode = DegenerateReason.NAME_STOPLISTED,
    blockingVersion = "blocking-v1",
    runId = runId,
    provenance = blockingProvenance
  )
