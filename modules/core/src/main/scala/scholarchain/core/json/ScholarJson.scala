package scholarchain.core.json

import scholarchain.core.id.CodePointOrder
import scholarchain.core.validation.{ContractViolation, FindingCode, ValidationFinding}

/** The single project-wide uPickle API (README:414, README:1015). Every ScholarChain module
  * serializes shared contracts through this object, so the JSON behaviour is configured in one
  * place. The three settings below are stated explicitly instead of relying on library defaults;
  * `UpickleBehaviourSuite` pins the resulting wire behaviour of the ledger-pinned uPickle version.
  *
  *   - `serializeDefaults = false`: a field equal to its declared default is omitted. Contract
  *     types declare defaults ONLY for `Option` fields (`= None`), so `None` is omitted and an
  *     absent optional key reads back as `None` (additive optional fields stay backward
  *     compatible). Required fields have no default, so an absent required key fails.
  *   - `optionsAsNulls = true`: a present `Some(x)` is written as `x`, not as `[x]`.
  *   - `allowUnknownKeys = true`: readers ignore keys they do not know (forward compatibility
  *     within one schema major version). RISK: a misspelled optional key (for example `doii`) is
  *     silently ignored and its value is lost, and a field written by a newer minor revision is
  *     dropped by an older reader. Schema versions are major-only (`work-v1`), so a reader cannot
  *     tell a newer optional key from a typo; rejecting unknown keys for the same version would
  *     need a minor-version field and is not done in v1. Required keys are unaffected: a misspelled
  *     required key fails the read.
  *
  * Maps are written with keys in code-point order ([[sortedMapReadWriter]]), so the bytes of a
  * record never depend on map insertion order.
  */
object ScholarJson extends upickle.AttributeTagged:
  override def serializeDefaults: Boolean = false
  override def optionsAsNulls: Boolean = true
  override def allowUnknownKeys: Boolean = true

  /** Enum codec using the case name as the wire string; unknown names raise `UNKNOWN_ENUM_VALUE`.
    */
  def enumReadWriter[E](kind: String, values: Array[E]): ReadWriter[E] =
    val byName: Map[String, E] = values.iterator.map(v => v.toString -> v).toMap
    readwriter[String].bimap[E](
      _.toString,
      s =>
        byName.getOrElse(
          s,
          throw ContractViolation(
            ValidationFinding.of(FindingCode.UNKNOWN_ENUM_VALUE, kind, s"unknown $kind value '$s'")
          )
        )
    )

  /** String codec for a validated identifier type; malformed values raise `MALFORMED_STABLE_ID`.
    */
  def validatedString[A](
      kind: String,
      render: A => String,
      parse: String => Either[String, A]
  ): ReadWriter[A] =
    readwriter[String].bimap[A](
      render,
      s =>
        parse(s) match
          case Right(a)  => a
          case Left(err) =>
            throw ContractViolation(
              ValidationFinding.of(FindingCode.MALFORMED_STABLE_ID, kind, err)
            )
    )

  /** `Map[String, V]` as a JSON object whose keys are written in code-point order. Contract types
    * declare it as a given in their companion so that their maps are canonical.
    */
  def sortedMapReadWriter[V](using rw: ReadWriter[V]): ReadWriter[Map[String, V]] =
    readwriter[ujson.Value].bimap[Map[String, V]](
      m =>
        ujson.Obj.from(
          m.toVector.sortBy(_._1)(using CodePointOrder.ordering).map((k, v) => k -> writeJs(v))
        ),
      {
        case o: ujson.Obj => o.value.iterator.map((k, v) => k -> read[V](v)).toMap
        case ujson.Null   =>
          throw ContractViolation(
            ValidationFinding.of(
              FindingCode.NULL_VALUE,
              "map",
              "null where a JSON object is required"
            )
          )
        case other =>
          throw ContractViolation(
            ValidationFinding.of(
              FindingCode.UNPARSEABLE_RECORD,
              "map",
              s"expected an object: $other"
            )
          )
      }
    )
