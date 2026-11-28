package scholarchain.core.id

import scholarchain.core.json.ScholarJson
import scholarchain.core.time.WindowKey

// Phase 6 stable IDs. Every formula is a pure function of values that are themselves independent
// of partitioning, task order and run (window key, algorithm version, parameter digest, the
// code-point-smallest member, endpoints); none uses a run ID, a counter or a generated row number.

/** AUTHORED edge: `authored:v1:<digest("authored-edge", fromId, workId, policyVersion)>`. `fromId`
  * is the ResearcherId for a RESOLVED mention and the AuthorMentionId otherwise, so there is one
  * AUTHORED edge per (author node, work).
  */
opaque type AuthoredEdgeId = String

object AuthoredEdgeId:
  private val Prefix = "authored:v1:"

  def parse(s: String): Either[String, AuthoredEdgeId] =
    IdGrammar.hashed("AuthoredEdgeId", Prefix, s)

  def of(fromId: StableRef, workId: WorkId, policyVersion: String): AuthoredEdgeId =
    Prefix + Hashing.digest("authored-edge", fromId.value, workId.value, policyVersion)

  extension (id: AuthoredEdgeId) def value: String = id

  given ScholarJson.ReadWriter[AuthoredEdgeId] =
    ScholarJson.validatedString[AuthoredEdgeId]("AuthoredEdgeId", r => r, parse)

/** Connected component label:
  * `component:v1:<digest("component", windowKey, algorithmVersion, minimumMember)>`, where
  * `minimumMember` is the code-point-smallest ResearcherId carrying the label. It names an exact
  * component only when its summary status is CONVERGED.
  */
opaque type ComponentId = String

object ComponentId:
  private val Prefix = "component:v1:"

  def parse(s: String): Either[String, ComponentId] = IdGrammar.hashed("ComponentId", Prefix, s)

  def of(windowKey: WindowKey, algorithmVersion: String, minimumMember: ResearcherId): ComponentId =
    Prefix + Hashing.digest("component", windowKey.value, algorithmVersion, minimumMember.value)

  extension (id: ComponentId) def value: String = id

  given ScholarJson.ReadWriter[ComponentId] =
    ScholarJson.validatedString[ComponentId]("ComponentId", r => r, parse)

/** Community label: `community:v1:<digest("community", windowKey, algorithmVersion,
  * parametersDigest, minimumMember)>`, `minimumMember` the code-point-smallest member.
  */
opaque type CommunityId = String

object CommunityId:
  private val Prefix = "community:v1:"

  def parse(s: String): Either[String, CommunityId] = IdGrammar.hashed("CommunityId", Prefix, s)

  def of(
      windowKey: WindowKey,
      algorithmVersion: String,
      parametersDigest: String,
      minimumMember: ResearcherId
  ): CommunityId =
    Prefix + Hashing.digest(
      "community",
      windowKey.value,
      algorithmVersion,
      parametersDigest,
      minimumMember.value
    )

  extension (id: CommunityId) def value: String = id

  given ScholarJson.ReadWriter[CommunityId] =
    ScholarJson.validatedString[CommunityId]("CommunityId", r => r, parse)

/** Bounded path query: `path:v1:<digest("path", windowKey, source, target, maxDepth,
  * algorithmVersion)>`. Source and target keep their query order (a path query is directed even
  * though COAUTHORED_WITH is not).
  */
opaque type PathId = String

object PathId:
  private val Prefix = "path:v1:"

  def parse(s: String): Either[String, PathId] = IdGrammar.hashed("PathId", Prefix, s)

  def of(
      windowKey: WindowKey,
      source: ResearcherId,
      target: ResearcherId,
      maxDepth: Int,
      algorithmVersion: String
  ): PathId =
    Prefix + Hashing.digest(
      "path",
      windowKey.value,
      source.value,
      target.value,
      maxDepth.toString,
      algorithmVersion
    )

  extension (id: PathId) def value: String = id

  given ScholarJson.ReadWriter[PathId] =
    ScholarJson.validatedString[PathId]("PathId", r => r, parse)

/** Stable IDs of reference entities (venue, institution, topic), derived only from source
  * identifiers, never from names:
  *
  *   - venue: `venue:dblp:<stream>`, the DBLP stream of a `conf/<x>/...` or `journals/<x>/...` work
  *     key (`conf/<x>` or `journals/<x>`); other key families (books, theses, series, ...) have no
  *     venue ID in v1;
  *   - institution: `institution:ror:<normalized ROR>` (`Normalize.ror`) or
  *     `institution:ringgold:<normalized Ringgold>` (`Normalize.ringgold`);
  *   - topic: `topic:openalex:<OpenAlex topic ID T<digits>>`.
  */
object ReferenceEntityIds:
  private val DblpStream = """(conf|journals)/([^/]+)/.+""".r
  private val Ror = """0[0-9a-hjkmnp-tv-z]{6}[0-9]{2}""".r
  private val Ringgold = """[1-9][0-9]{0,9}""".r
  private val OpenAlexTopic = """T[1-9][0-9]*""".r

  def dblpVenue(workId: WorkId): Option[StableRef] =
    workId.value.stripPrefix("dblp:") match
      case DblpStream(family, stream) => StableRef.parse(s"venue:dblp:$family/$stream").toOption
      case _                          => None

  def rorInstitution(normalizedRor: String): Either[String, StableRef] =
    if Ror.matches(normalizedRor) then StableRef.parse(s"institution:ror:$normalizedRor")
    else Left(s"'$normalizedRor' is not a normalized ROR ID")

  def ringgoldInstitution(normalizedRinggold: String): Either[String, StableRef] =
    if Ringgold.matches(normalizedRinggold) then
      StableRef.parse(s"institution:ringgold:$normalizedRinggold")
    else Left(s"'$normalizedRinggold' is not a normalized Ringgold ID")

  def openAlexTopic(topicId: String): Either[String, StableRef] =
    if OpenAlexTopic.matches(topicId) then StableRef.parse(s"topic:openalex:$topicId")
    else Left(s"'$topicId' is not an OpenAlex topic ID T<digits>")
