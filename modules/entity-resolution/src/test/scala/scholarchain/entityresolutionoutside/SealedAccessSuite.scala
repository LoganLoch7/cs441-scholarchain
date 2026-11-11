package scholarchain.entityresolutionoutside

/** ER-6 (m-4, m-3): code OUTSIDE `scholarchain.entityresolution` (as the independent tests are)
  * cannot reach the full held-out label set, the package-private validator, or mint a
  * VerifiedFreeze.
  */
class SealedAccessSuite extends munit.FunSuite:
  test("the full held-out label reader and the validator are not visible outside the module") {
    assert(
      compileErrors(
        "scholarchain.entityresolution.review.Labels.readHeldOutLabels(null, null, null)"
      ).nonEmpty,
      "readHeldOutLabels is visible outside scholarchain.entityresolution"
    )
    assert(
      compileErrors(
        "scholarchain.entityresolution.review.Labels.validate(null, " +
          "scholarchain.entityresolution.review.ReviewSplit.HELD_OUT, Array.empty[Byte])"
      ).nonEmpty
    )
    assert(
      compileErrors(
        "new scholarchain.entityresolution.eval.Evaluation.VerifiedFreeze(null, \"\", \"\", null, null)"
      ).nonEmpty
    )
    // control: the completeness reader is public
    assert(
      compileErrors(
        "val f: (scholarchain.entityresolution.review.LoadedQueue, java.nio.file.Path, " +
          "scholarchain.entityresolution.eval.Evaluation.VerifiedFreeze) => Any = " +
          "scholarchain.entityresolution.review.Labels.readHeldOut(_, _, _)"
      ).isEmpty
    )
  }
