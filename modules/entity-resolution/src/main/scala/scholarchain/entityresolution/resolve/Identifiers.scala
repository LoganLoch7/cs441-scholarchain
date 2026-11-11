package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.{CandidateEntityKind, CandidateSignature, RefKind}
import scholarchain.core.id.{CodePointOrder, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.core.validation.Normalize

/** Identifier schemes of the ER rules (SPEC.md section 3). Module-local: core has no Semantic
  * Scholar or repository-URL scheme (gap G7).
  *
  *   - `exact`: equal values on both sides give an EXACT_ID match;
  *   - `conflicts`: (authoritative) both sides have values and the sets are disjoint gives an
  *     AUTHORITATIVE_ID_CONFLICT;
  *   - neither: supporting evidence only (recorded, never decisive).
  */
enum ErScheme(
    val kind: CandidateEntityKind,
    val exact: Boolean,
    val conflicts: Boolean,
    val refKinds: Set[RefKind]
):
  case DOI
      extends ErScheme(
        CandidateEntityKind.WORK,
        true,
        true,
        Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)
      )
  case ARXIV
      extends ErScheme(
        CandidateEntityKind.WORK,
        true,
        true,
        Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)
      )
  case OPENALEX_WORK
      extends ErScheme(
        CandidateEntityKind.WORK,
        true,
        true,
        Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)
      )
  case SEMANTIC_SCHOLAR_PAPER
      extends ErScheme(
        CandidateEntityKind.WORK,
        true,
        true,
        Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)
      )
  case SEMANTIC_SCHOLAR_CORPUS
      extends ErScheme(
        CandidateEntityKind.WORK,
        true,
        true,
        Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)
      )

  /** A persistent handle (`hdl.handle.net/<prefix>/<suffix>`): exact, but one work may have many
    * handles, so never a conflict.
    */
  case HANDLE
      extends ErScheme(
        CandidateEntityKind.WORK,
        true,
        false,
        Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)
      )

  /** Any other repository URL: supporting evidence only. */
  case REPOSITORY_URL
      extends ErScheme(
        CandidateEntityKind.WORK,
        false,
        false,
        Set(RefKind.DBLP_WORK, RefKind.SOURCE_WORK)
      )
  case ORCID
      extends ErScheme(
        CandidateEntityKind.RESEARCHER,
        true,
        true,
        Set(RefKind.DBLP_MENTION, RefKind.SOURCE_AUTHOR, RefKind.SOURCE_PERSON)
      )
  case DBLP_PID
      extends ErScheme(CandidateEntityKind.RESEARCHER, true, true, Set(RefKind.DBLP_MENTION))

  /** Algorithmic author clusters: supporting evidence only. */
  case OPENALEX_AUTHOR
      extends ErScheme(CandidateEntityKind.RESEARCHER, false, false, Set(RefKind.SOURCE_AUTHOR))
  case SEMANTIC_SCHOLAR_AUTHOR
      extends ErScheme(CandidateEntityKind.RESEARCHER, false, false, Set(RefKind.SOURCE_AUTHOR))

  /** Reason code fragment: `ORCID_MATCH`, `DOI_CONFLICT`, ... */
  def code: String = this.toString

object ErScheme:
  given ScholarJson.ReadWriter[ErScheme] = ScholarJson.enumReadWriter("ErScheme", ErScheme.values)

/** Schemes of module-local typed identifier inputs that core signatures cannot carry (gap G7). */
enum ExtraScheme:
  case SEMANTIC_SCHOLAR_PAPER, SEMANTIC_SCHOLAR_CORPUS, SEMANTIC_SCHOLAR_AUTHOR, REPOSITORY_URL

object ExtraScheme:
  given ScholarJson.ReadWriter[ExtraScheme] =
    ScholarJson.enumReadWriter("ExtraScheme", ExtraScheme.values)

/** One module-local identifier assertion about a ref (raw value as given by its source). No
  * committed dataset carries any, so real runs have none: these rules are inactive there. They
  * reach the normal resolver through `RunResolution --extra-identifiers` ([[ExtraIdentifiersFile]],
  * SPEC.md section 24.6). `sourceRecordId`: the record of `source` that asserted the value
  * (provenance; required in the input file).
  */
final case class ExtraIdentifier(
    ref: StableRef,
    scheme: ExtraScheme,
    raw: String,
    source: String,
    sourceRecordId: Option[String] = None
)

/** Module-local identifier normalization (SPEC.md section 3). */
object IdRules:
  private val ArxivVersion = """v[0-9]+$""".r
  private val ArxivDoiPrefix = "10.48550/arxiv."
  private val S2Paper = """[0-9a-f]{40}""".r
  private val Digits = """[1-9][0-9]{0,18}""".r

  /** arXiv base: the normalized ID without its `vN` version (gap G8). */
  def arxivBase(normalized: String): String = ArxivVersion.replaceFirstIn(normalized, "")

  /** An old-style arXiv ID whose subject class was lower-cased by DOI normalization
    * (`math.gt/0309136`).
    */
  private val ArxivOldLowered = """([a-z-]+)\.([a-z]{2})(/[0-9]{7}(v[0-9]+)?)""".r

  /** A DataCite arXiv DOI `10.48550/arxiv.<id>`: its arXiv base, when `<id>` is a valid arXiv ID.
    * DOI normalization lower-cases the whole DOI, so the upper-case subject class of an old-style
    * ID (`math.GT/0309136`) is restored before validation.
    */
  def arxivOfDoi(doi: String): Option[String] =
    if doi.startsWith(ArxivDoiPrefix) then
      val id = doi.substring(ArxivDoiPrefix.length)
      val restored = id match
        case ArxivOldLowered(archive, sc, rest, _) => s"$archive.${sc.toUpperCase}$rest"
        case other                                 => other
      Normalize.arxiv(restored)._1.value.map(arxivBase)
    else None

  /** A repository URL, classified (SPEC.md section 3, repository URL rule). */
  enum Url:
    case Doi(doi: String)
    case Arxiv(base: String)
    case Handle(handle: String)
    case Other(url: String)

  def classifyUrl(raw: String): Option[Url] =
    val t = raw.trim
    val schemeEnd = t.indexOf("://")
    if schemeEnd <= 0 then None
    else
      val scheme = t.substring(0, schemeEnd).toLowerCase
      if scheme != "http" && scheme != "https" then None
      else
        val rest0 = t.substring(schemeEnd + 3)
        val noFrag = rest0.takeWhile(_ != '#')
        val noQuery = noFrag.takeWhile(_ != '?')
        val rest = if noQuery.endsWith("/") then noQuery.dropRight(1) else noQuery
        val slash = rest.indexOf('/')
        val host = (if slash < 0 then rest else rest.substring(0, slash)).toLowerCase
        val path = if slash < 0 then "" else rest.substring(slash + 1)
        if host.isEmpty then None
        else
          val canonical = s"https://$host${if path.isEmpty then "" else "/" + path}"
          host match
            case "doi.org" | "dx.doi.org" =>
              Normalize.doi(path)._1.value.map(Url.Doi(_)).orElse(Some(Url.Other(canonical)))
            case "arxiv.org" | "www.arxiv.org" =>
              val id =
                if path.startsWith("abs/") then Some(path.substring(4))
                else if path.startsWith("pdf/") then Some(path.substring(4).stripSuffix(".pdf"))
                else None
              id.flatMap(i => Normalize.arxiv(i)._1.value)
                .map(n => Url.Arxiv(arxivBase(n)))
                .orElse(Some(Url.Other(canonical)))
            case "hdl.handle.net" if path.count(_ == '/') >= 1 && !path.startsWith("/") =>
              Some(Url.Handle(path))
            case _ => Some(Url.Other(canonical))

  def s2Paper(raw: String): Option[String] =
    val t = raw.trim.toLowerCase
    Option.when(S2Paper.matches(t))(t)

  def digits(raw: String): Option[String] =
    val t = raw.trim
    Option.when(Digits.matches(t))(t)

/** The identifier values of one side, per scheme (sorted, distinct), plus what was dropped. */
final case class SideIds(
    values: Map[ErScheme, Vector[String]],
    ignored: Vector[String],
    /** `<SCHEME>:<value>@<source>[/<sourceRecordId>]` of every value that came from a module-local
      * extra identifier (its asserting source), sorted.
      */
    extraSources: Vector[String] = Vector.empty
):
  def get(s: ErScheme): Vector[String] = values.getOrElse(s, Vector.empty)

  /** Every value, rendered `<scheme>:<value>`, for the LLM's invented-identifier check. */
  def all: Vector[String] =
    values.toVector.sortBy(_._1.ordinal).flatMap((s, vs) => vs.map(v => s"$s:$v"))

object SideIds:
  private def sorted(xs: Iterable[String]) =
    xs.toVector.distinct.sorted(using CodePointOrder.ordering)

  /** Identifiers of a signature (normalized by core) and its module-local extras. A scheme that is
    * not compatible with the side's ref kind is ignored and recorded (`incompatible:<scheme>`); an
    * invalid extra value is ignored and recorded (`invalid:<scheme>`). Missing stays missing.
    */
  def of(sig: CandidateSignature, extras: Vector[ExtraIdentifier]): SideIds =
    val b = scala.collection.mutable.Map.empty[ErScheme, Vector[String]]
    val ignored = Vector.newBuilder[String]
    val sources = Vector.newBuilder[String]
    def add(s: ErScheme, v: String): Unit = b.update(s, b.getOrElse(s, Vector.empty) :+ v)
    val refKind = sig.researcher.map(_.refKind).orElse(sig.work.map(_.refKind))
    sig.researcher.foreach { r =>
      r.orcids.foreach(add(ErScheme.ORCID, _))
      r.dblpPids.foreach(add(ErScheme.DBLP_PID, _))
    }
    sig.work.foreach { w =>
      w.dois.foreach { d =>
        IdRules.arxivOfDoi(d) match
          case Some(base) => add(ErScheme.ARXIV, base)
          case None       => add(ErScheme.DOI, d)
      }
      w.arxivIds.foreach(a => add(ErScheme.ARXIV, IdRules.arxivBase(a)))
      w.openalexIds.foreach(add(ErScheme.OPENALEX_WORK, _))
    }
    extras.filter(_.ref == sig.ref).foreach { e =>
      val parsed: Option[(ErScheme, String)] = e.scheme match
        case ExtraScheme.SEMANTIC_SCHOLAR_PAPER =>
          IdRules.s2Paper(e.raw).map(ErScheme.SEMANTIC_SCHOLAR_PAPER -> _)
        case ExtraScheme.SEMANTIC_SCHOLAR_CORPUS =>
          IdRules.digits(e.raw).map(ErScheme.SEMANTIC_SCHOLAR_CORPUS -> _)
        case ExtraScheme.SEMANTIC_SCHOLAR_AUTHOR =>
          IdRules.digits(e.raw).map(ErScheme.SEMANTIC_SCHOLAR_AUTHOR -> _)
        case ExtraScheme.REPOSITORY_URL =>
          IdRules.classifyUrl(e.raw).map {
            case IdRules.Url.Doi(d)    => ErScheme.DOI -> d
            case IdRules.Url.Arxiv(a)  => ErScheme.ARXIV -> a
            case IdRules.Url.Handle(h) => ErScheme.HANDLE -> h
            case IdRules.Url.Other(u)  => ErScheme.REPOSITORY_URL -> u
          }
      parsed match
        case None => ignored += s"invalid:${e.scheme}"
        case Some((s, _)) if !refKind.exists(s.refKinds.contains) =>
          ignored += s"incompatible:$s"
        case Some((s, v)) =>
          add(s, v)
          sources += s"$s:$v@${e.source}${e.sourceRecordId.fold("")("/" + _)}"
    }
    SideIds(
      b.view.mapValues(sorted).toMap.filter(_._2.nonEmpty),
      ignored.result().distinct.sorted,
      sorted(sources.result())
    )

/** The identifier comparison of a pair. `matches` / `conflicts` hold the deciding schemes;
  * `sharedValues` the equal values of exact schemes; `support` the supporting-only observations.
  */
final case class IdComparison(
    matches: Vector[ErScheme],
    conflicts: Vector[ErScheme],
    sharedValues: Vector[(ErScheme, String)],
    support: Vector[String],
    ignored: Vector[String]
)

object IdComparison:
  /** Compares two sides of one entity kind. Schemes of the other kind are never compared. */
  def of(kind: CandidateEntityKind, a: SideIds, b: SideIds): IdComparison =
    val m = Vector.newBuilder[ErScheme]
    val c = Vector.newBuilder[ErScheme]
    val shared = Vector.newBuilder[(ErScheme, String)]
    val support = Vector.newBuilder[String]
    ErScheme.values.toVector.filter(_.kind == kind).foreach { s =>
      val x = a.get(s)
      val y = b.get(s)
      if x.nonEmpty && y.nonEmpty then
        val common = x.filter(y.contains)
        if s.exact && common.nonEmpty then
          m += s
          common.foreach(v => shared += s -> v)
        else if s.conflicts && common.isEmpty then c += s
        else if !s.exact && !s.conflicts then
          support += s"support.$s.${if common.nonEmpty then "equal" else "differ"}"
        else if !s.conflicts && common.isEmpty then support += s"support.$s.differ"
    }
    IdComparison(
      m.result(),
      c.result(),
      shared.result(),
      support.result(),
      (a.ignored.map("a." + _) ++ b.ignored.map("b." + _)).distinct
    )
