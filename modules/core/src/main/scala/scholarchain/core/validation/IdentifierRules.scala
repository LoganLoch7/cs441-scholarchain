package scholarchain.core.validation

import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.id.OpenAlexKind

/** The core normalization rule of each identifier scheme that has one (Phase 4). Raw source values
  * are always kept next to the normalized value; a value failing its rule is annotated with the
  * scheme's finding code. Schemes without a core rule (CROSSREF_MEMBER, ISSN, ISBN) are kept as
  * given and are never normalized by core.
  */
object IdentifierRules:
  /** Applies the scheme's rule; `None` when core has no rule for the scheme. For OPENALEX, `kind`
    * restricts the accepted entity kind.
    */
  def normalize(
      scheme: IdentifierScheme,
      raw: String,
      field: String,
      kind: Option[OpenAlexKind] = None
  ): Option[(SourceText, Vector[ValidationFinding])] = scheme match
    case IdentifierScheme.DOI      => Some(Normalize.doi(raw, field))
    case IdentifierScheme.ORCID    => Some(Normalize.orcid(raw, field))
    case IdentifierScheme.ARXIV    => Some(Normalize.arxiv(raw, field))
    case IdentifierScheme.OPENALEX => Some(Normalize.openAlex(raw, kind, field))
    case IdentifierScheme.ROR      => Some(Normalize.ror(raw, field))
    case IdentifierScheme.RINGGOLD => Some(Normalize.ringgold(raw, field))
    case IdentifierScheme.DBLP_PID => Some(Normalize.dblpPid(raw, field))
    case _                         => None

  /** Whether `value` is already in the normalized form of the scheme's rule (fixed point). */
  def isNormalized(
      scheme: IdentifierScheme,
      value: String,
      kind: Option[OpenAlexKind] = None
  ): Boolean =
    normalize(scheme, value, "value", kind).exists(_._1.value.contains(value))

  /** Consistency of a kept identifier inside a record: `normalized` must equal the rule applied to
    * `raw`, and a value the rule rejects must be annotated at `field` (in `findings`) with the
    * rule's finding code. Returns INVARIANT_VIOLATED findings.
    */
  def check(
      scheme: IdentifierScheme,
      raw: String,
      normalized: Option[String],
      field: String,
      findings: Vector[ValidationFinding],
      kind: Option[OpenAlexKind] = None
  ): Vector[ValidationFinding] =
    def invariant(detail: String) =
      ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)
    normalize(scheme, raw, field, kind) match
      case None             => Vector.empty
      case Some((text, fs)) =>
        if normalized != text.value then
          Vector(invariant(s"normalized value is not the core $scheme rule applied to raw"))
        else if text.value.isEmpty &&
          !findings.exists(f => f.field == field && fs.exists(_.code == f.code))
        then Vector(invariant(s"an invalid $scheme value must be annotated"))
        else Vector.empty
