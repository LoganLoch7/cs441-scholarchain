package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.{CandidateFeatures, CandidateSignature, NameFold}

/** Module-local name-order handling `er-name-order-v1` (p0r6, ER-7 ruling E; SPEC.md section 25.6).
  * It applies ONLY to candidate pairs that are already supplied (MatchCandidates, verified
  * identifier-group pairs); it does not change blocking-v1 or features-v1 and does not generate
  * candidates, so candidate-generation coverage is unchanged (name-order swaps that blocking-v1
  * does not block stay candidate-generation misses, gap G11).
  *
  * features-v1 parses every display name as `given... family` (the last token is the family name).
  * Two forms defeat it:
  *   - the comma form `Family, Given` (for example `Zhang, Wei`): features-v1 drops the comma and
  *     reads `wei` as the family name. A display name with exactly one comma is read as
  *     `Given Family` instead (the reordering core `NameFold.displayOf` applies to source display
  *     names);
  *   - a swapped order without a comma (`Zhang Wei` vs `Wei Zhang`): when no pair of display names
  *     has equal folded tokens in the same order but some pair has the same multiset of at least
  *     two folded tokens in another order, the two names are aligned (the second is read in the
  *     first's order).
  *
  * When either applies, the features-v1 NAME features (`name.jw`, `name.tokenJaccard`,
  * `name.familyEqual`, `name.initialsCompatible`, `name.firstGivenFull`) are recomputed with core
  * `CandidateFeatures.researcher` on the reoriented names and used, as the EFFECTIVE name features,
  * by the exact-ID name guard, the deterministic rule and er-score-v1. The decision's `features`
  * stay the features-v1 values unchanged; the reorientation and every effective value that differs
  * are recorded in `rulesFired` (`name-order:...`, `er-name:<key>=<value>`). Name evidence alone
  * never accepts a researcher (common-name cap, SPEC.md section 24.4).
  */
object NameOrder:
  val Version = "er-name-order-v1"

  val NameKeys: Vector[String] = Vector(
    "name.jw",
    "name.tokenJaccard",
    "name.familyEqual",
    "name.initialsCompatible",
    "name.firstGivenFull"
  )

  private val Generational: Set[String] = Set("jr", "sr", "ii", "iii", "iv")

  /** `Family, Given` -> `Given Family` for a display name with exactly one comma and two non-empty
    * parts. A generational suffix after the comma (`John Smith, Jr.`) is left unchanged.
    */
  def commaReordered(display: String): String =
    if display.count(_ == ',') == 1 then
      val i = display.indexOf(',')
      val before = display.substring(0, i).trim
      val after = display.substring(i + 1).trim
      val suffix = Generational(NameFold.fold(after))
      if before.isEmpty || after.isEmpty || suffix then display else s"$after $before"
    else display

  private def tokensOf(display: String): Option[Vector[String]] =
    NameFold.parseName(display).toOption.map(_.tokens)

  /** The result: effective features (features-v1 with the name keys replaced when reoriented) and
    * the rules to record. Unchanged features and no rules when no reorientation applies.
    */
  final case class Effective(features: Map[String, Double], rules: Vector[String])

  def effective(
      a: CandidateSignature,
      b: CandidateSignature,
      coauthorContextMaxTeamSize: Int,
      f: Map[String, Double]
  ): Effective =
    (a.researcher, b.researcher) match
      case (Some(ra), Some(rb)) =>
        val na = ra.displayNames.map(commaReordered)
        val nb = rb.displayNames.map(commaReordered)
        val comma = na != ra.displayNames || nb != rb.displayNames
        val pairs = for
          x <- na
          y <- nb
          tx <- tokensOf(x)
          ty <- tokensOf(y)
        yield (x, tx, ty)
        val sameOrder = pairs.exists((_, tx, ty) => tx == ty)
        val swap =
          if sameOrder then None
          else
            pairs.collectFirst {
              case (x, tx, ty) if tx.size >= 2 && tx != ty && tx.sorted == ty.sorted => x
            }
        val reoriented: Option[(Vector[String], Vector[String], Vector[String])] =
          swap match
            case Some(x) =>
              Some(
                (
                  Vector(x),
                  Vector(x),
                  Vector(s"name-order:$Version:swapped-order") ++
                    Option.when(comma)(s"name-order:$Version:comma-form").toVector
                )
              )
            case None if comma => Some((na, nb, Vector(s"name-order:$Version:comma-form")))
            case None          => None
        reoriented match
          case None                    => Effective(f, Vector.empty)
          case Some((xa, xb, applied)) =>
            val g = CandidateFeatures.researcher(
              ra.copy(displayNames = xa),
              rb.copy(displayNames = xb),
              coauthorContextMaxTeamSize
            )
            val names = NameKeys.flatMap(k => g.get(k).map(k -> _)).toMap
            val eff = f.filterNot((k, _) => NameKeys.contains(k)) ++ names
            val changed = NameKeys.filter(k => eff.get(k) != f.get(k)).map { k =>
              s"er-name:$k=${eff.get(k).map(Resolver.fmt6).getOrElse("absent")}"
            }
            Effective(eff, applied ++ changed)
      case _ => Effective(f, Vector.empty)
