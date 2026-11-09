package scholarchain.core.blocking

import scholarchain.core.json.ScholarJson

/** Entity kind of a candidate pair or block (blocking-v1). */
enum CandidateEntityKind:
  case RESEARCHER, WORK

object CandidateEntityKind:
  given ScholarJson.ReadWriter[CandidateEntityKind] =
    ScholarJson.enumReadWriter("CandidateEntityKind", CandidateEntityKind.values)

/** Kind of the reference a signature describes (blocking-v1). */
enum RefKind(val entityKind: CandidateEntityKind):
  /** A DBLP [[scholarchain.core.model.AuthorMention]]. */
  case DBLP_MENTION extends RefKind(CandidateEntityKind.RESEARCHER)

  /** One OpenAlex or Crossref author position (`source-author:` ref). */
  case SOURCE_AUTHOR extends RefKind(CandidateEntityKind.RESEARCHER)

  /** An ORCID person record (`orcid-record:` ref). */
  case SOURCE_PERSON extends RefKind(CandidateEntityKind.RESEARCHER)

  /** A DBLP [[scholarchain.core.model.WorkRecord]]. */
  case DBLP_WORK extends RefKind(CandidateEntityKind.WORK)

  /** An OpenAlex or Crossref [[scholarchain.core.model.SourceWork]]. */
  case SOURCE_WORK extends RefKind(CandidateEntityKind.WORK)

object RefKind:
  given ScholarJson.ReadWriter[RefKind] = ScholarJson.enumReadWriter("RefKind", RefKind.values)

/** Why an entity has no name or title blocking keys (blocking-v1). */
enum DegenerateReason:
  case NAME_EMPTY, NAME_STOPLISTED, FAMILY_TOO_SHORT, TITLE_GENERIC, TITLE_TOO_FEW_TOKENS

object DegenerateReason:
  given ScholarJson.ReadWriter[DegenerateReason] =
    ScholarJson.enumReadWriter("DegenerateReason", DegenerateReason.values)

/** Status of a candidate block (blocking-v1). */
enum BlockStatus:
  /** Within `maxBlockSize`: its eligible pairs were enumerated. */
  case EMITTED

  /** Above `maxBlockSize`: no pairs; members re-keyed one level down. */
  case OVERSIZE_FALLBACK

  /** Above `maxBlockSize` with no lower level: no pairs, members written in full. */
  case OVERSIZE_UNRESOLVED

  /** An identifier key (`id-*`): a group, never pairs; members in full. */
  case IDENTIFIER_GROUP

object BlockStatus:
  given ScholarJson.ReadWriter[BlockStatus] =
    ScholarJson.enumReadWriter("BlockStatus", BlockStatus.values)
