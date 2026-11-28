package scholarchain.core.id

import scholarchain.core.enums.{EdgeClass, EvidenceType, IdentityLinkType}
import scholarchain.core.json.ScholarJson

/** Graph edge (README:1094):
  * `edge:v1:<digest("graph-edge", edgeType, e1, e2, policyVersion, evidenceDigest)>`, where
  * `(e1, e2)` is in code-point order for an undirected edge type and as given otherwise, and
  * `evidenceDigest = digest("evidence-set", sorted distinct supporting IDs...)`.
  */
opaque type GraphEdgeId = String

object GraphEdgeId:
  private val Prefix = "edge:v1:"

  def parse(s: String): Either[String, GraphEdgeId] = IdGrammar.hashed("GraphEdgeId", Prefix, s)

  def evidenceDigest(supportingIds: Iterable[String]): String =
    Hashing.digest(
      "evidence-set",
      supportingIds.toVector.distinct.sorted(using CodePointOrder.ordering)*
    )

  def of(
      edgeType: EdgeClass,
      from: StableRef,
      to: StableRef,
      policyVersion: String,
      supportingIds: Iterable[String]
  ): GraphEdgeId =
    val (e1, e2) =
      if edgeType.undirected && CodePointOrder.compare(from.value, to.value) > 0 then
        (to.value, from.value)
      else (from.value, to.value)
    Prefix + Hashing.digest(
      "graph-edge",
      edgeType.toString,
      e1,
      e2,
      policyVersion,
      evidenceDigest(supportingIds)
    )

  extension (id: GraphEdgeId) def value: String = id

  given ScholarJson.ReadWriter[GraphEdgeId] =
    ScholarJson.validatedString[GraphEdgeId]("GraphEdgeId", r => r, parse)

/** Graph edge, version 2 (SPEC-P6-SCALE-V2 section 5.1): an evidence-independent ID over the
  * explicit identity tuple
  * `edge:v2:<digest("graph-edge-v2", edgeType, e1, e2, policyVersion, windowKey or "-")>`.
  *
  *   - `(e1, e2) = (fromId, toId)` as given; for an undirected type (COAUTHORED_WITH) the record
  *     requires `fromId < toId` in code-point order, so the given order is canonical;
  *   - `"-"` stands for an unwindowed edge (it is never a WindowKey);
  *   - evidence never enters the ID: a growing evidence set keeps the ID. The domain and prefix
  *     differ from v1, so v1 and v2 IDs never coincide.
  */
opaque type GraphEdgeIdV2 = String

object GraphEdgeIdV2:
  private val Prefix = "edge:v2:"

  def parse(s: String): Either[String, GraphEdgeIdV2] =
    IdGrammar.hashed("GraphEdgeIdV2", Prefix, s)

  def of(
      edgeType: EdgeClass,
      from: StableRef,
      to: StableRef,
      policyVersion: String,
      windowKey: Option[scholarchain.core.time.WindowKey]
  ): GraphEdgeIdV2 =
    Prefix + Hashing.digest(
      "graph-edge-v2",
      edgeType.toString,
      from.value,
      to.value,
      policyVersion,
      windowKey.fold("-")(_.value)
    )

  extension (id: GraphEdgeIdV2) def value: String = id

  given ScholarJson.ReadWriter[GraphEdgeIdV2] =
    ScholarJson.validatedString[GraphEdgeIdV2]("GraphEdgeIdV2", r => r, parse)

/** Text chunk or profile document (README:1093):
  * `chunk:v1:<digest("chunk", entityId, sourceVersion, documentType, ordinal or "-", textHash)>`
  * with `textHash = Hashing.textHash(text)`.
  */
opaque type ChunkId = String

object ChunkId:
  private val Prefix = "chunk:v1:"

  def parse(s: String): Either[String, ChunkId] = IdGrammar.hashed("ChunkId", Prefix, s)

  def of(
      entityId: StableRef,
      sourceVersion: String,
      documentType: String,
      ordinal: Option[Int],
      text: String
  ): ChunkId =
    Prefix + Hashing.digest(
      "chunk",
      entityId.value,
      sourceVersion,
      documentType,
      ordinal.fold("-")(_.toString),
      Hashing.textHash(text)
    )

  extension (id: ChunkId) def value: String = id

  given ScholarJson.ReadWriter[ChunkId] =
    ScholarJson.validatedString[ChunkId]("ChunkId", r => r, parse)

/** Evidence item: `ev:v1:<digest("evidence", evidenceType, n, s1..sn, textHash or "-",
  * producingRunId)>` with the subject IDs distinct and in code-point order and `n` their count (so
  * the variable-length list cannot be confused with the following fields). The producing run is
  * included because the same metric from another run is different evidence.
  */
opaque type EvidenceId = String

object EvidenceId:
  private val Prefix = "ev:v1:"

  def parse(s: String): Either[String, EvidenceId] = IdGrammar.hashed("EvidenceId", Prefix, s)

  def of(
      evidenceType: EvidenceType,
      subjectIds: Iterable[StableRef],
      textHash: Option[String],
      producingRunId: RunId
  ): EvidenceId =
    val subjects = subjectIds.toVector.map(_.value).distinct.sorted(using CodePointOrder.ordering)
    val fields =
      Vector(evidenceType.toString, subjects.size.toString) ++ subjects ++
        Vector(textHash.getOrElse("-"), producingRunId.value)
    Prefix + Hashing.digest("evidence", fields*)

  extension (id: EvidenceId) def value: String = id

  given ScholarJson.ReadWriter[EvidenceId] =
    ScholarJson.validatedString[EvidenceId]("EvidenceId", r => r, parse)

/** Identity link: `link:v1:<digest("identity-link", fromId, toId, linkType, policyVersion)>`. */
opaque type IdentityLinkId = String

object IdentityLinkId:
  private val Prefix = "link:v1:"

  def parse(s: String): Either[String, IdentityLinkId] =
    IdGrammar.hashed("IdentityLinkId", Prefix, s)

  def of(
      fromId: ResearcherId,
      toId: StableRef,
      linkType: IdentityLinkType,
      policyVersion: String
  ): IdentityLinkId =
    Prefix + Hashing.digest(
      "identity-link",
      fromId.value,
      toId.value,
      linkType.toString,
      policyVersion
    )

  extension (id: IdentityLinkId) def value: String = id

  given ScholarJson.ReadWriter[IdentityLinkId] =
    ScholarJson.validatedString[IdentityLinkId]("IdentityLinkId", r => r, parse)
