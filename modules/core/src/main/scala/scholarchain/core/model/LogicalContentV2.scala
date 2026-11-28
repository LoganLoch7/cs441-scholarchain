package scholarchain.core.model

import scholarchain.core.id.{BucketedMultisetDigest, Hashing}

/** Run-independent logical-content digest, version `logical-content-v2` (SPEC-P6-SCALE-V2 section
  * 1). It replaces the single-task sorted v1 digest for new runs; [[LogicalContentDigest]] (v1)
  * stays frozen for i01-i08.
  *
  *   - Element: the v1 run-independent line `L` of a row
  *     ([[LogicalContentDigest.runIndependentLine]] of its canonical Wire line; only
  *     `provenance.runId` is removed). The encoding is unchanged; v2 changes only the aggregation.
  *   - Line hash `digest("logical-content-v2-line", L)`; a line holding a raw character below
  *     U+0020 (impossible for Wire output) or an unpaired surrogate is rejected.
  *   - Aggregation: the bucketed multiset digest (B = 4096) with the domains
  *     `logical-content-v2-bucket` and `logical-content-v2`; value `sha256:<64 hex>`.
  *
  * Equal digests imply equal multisets of run-independent lines (barring a SHA-256 collision),
  * independent of order, partitioning and file layout, and sensitive to duplicates. The digest does
  * NOT prove correctness, completeness or membership of any row, nor anything about file bytes, and
  * is never compared with a digest of another version ([[LogicalContentDigests.compare]]).
  */
object LogicalContentDigestV2:
  val Version = "logical-content-v2"
  val Profile: BucketedMultisetDigest.Profile = BucketedMultisetDigest.Profile(
    "logical-content-v2-line",
    "logical-content-v2-bucket",
    "logical-content-v2",
    BucketedMultisetDigest.StandardBucketCount
  )

  /** Line hash (64 hex) of one run-independent line. */
  def lineHash(runIndependentLine: String): Either[String, String] =
    if runIndependentLine.exists(_ < ' ') then
      Left("the line contains a raw control character (not a canonical Wire line)")
    else if !Hashing.wellFormed(runIndependentLine) then
      Left("the line contains an unpaired surrogate")
    else Right(Hashing.digest(Profile.elementDomain, runIndependentLine))

  def bucketOf(lineHash: String): Either[String, Int] = BucketedMultisetDigest.bucketOf(lineHash)

  def bucketBuilder(bucket: Int): BucketedMultisetDigest.BucketBuilder =
    BucketedMultisetDigest.BucketBuilder(Profile, bucket)

  /** Combines bucket results into `sha256:<hex>` plus totals. */
  def combine(
      results: Iterable[BucketedMultisetDigest.BucketResult]
  ): Either[String, BucketedMultisetDigest.Result] =
    BucketedMultisetDigest.combine(Profile, results)

  /** Reference value over run-independent lines (any order; duplicates count). */
  def of(runIndependentLines: Iterable[String]): Either[String, String] =
    val hashes = runIndependentLines.toVector.map(lineHash)
    hashes.collectFirst { case Left(e) => e } match
      case Some(e) => Left(e)
      case None    =>
        BucketedMultisetDigest
          .ofHashes(Profile, hashes.collect { case Right(h) => h })
          .map(r => "sha256:" + r.hex)

/** Version-aware comparison of logical-content digests: digests are compared only within one
  * version. v1 and v2 outputs are compared by logical rows, never by expecting digests to match.
  */
object LogicalContentDigests:
  val Supported: Vector[String] =
    Vector(LogicalContentDigest.Version, LogicalContentDigestV2.Version)

  /** Left when the versions differ or one is unknown; otherwise digest equality. */
  def compare(
      versionA: String,
      digestA: String,
      versionB: String,
      digestB: String
  ): Either[String, Boolean] =
    if !Supported.contains(versionA) then Left(s"unknown logical-content version '$versionA'")
    else if !Supported.contains(versionB) then Left(s"unknown logical-content version '$versionB'")
    else if versionA != versionB then
      Left(s"$versionA and $versionB digests are never compared; compare logical rows instead")
    else Right(digestA == digestB)
