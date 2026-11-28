package scholarchain.core.id

import scala.collection.mutable

/** Bucketed multiset digest (BMD), SPEC-P6-SCALE-V2 section 0. One construction, used by
  * logical-content-v2, file-set-sha256-v1 and graph-edge-evidence-set-v1, each with its own
  * [[BucketedMultisetDigest.Profile]].
  *
  *   1. every element is reduced to its element hash `h` (64 lowercase hex); identical hashes are
  *      aggregated to `h -> m` (multiplicity >= 1);
  *   2. `bucket(h)` = the first three hex digits of `h` read as an unsigned number (the top 12 bits
  *      of the digest), 0..4095;
  *   3. a non-empty bucket `b` with distinct hashes `h_1 < ... < h_k` (ascending hex = unsigned
  *      byte order) has `d_b = digest(bucketDomain, dec(B), dec(b), h_1, dec(m_1), ..., h_k,
  *      dec(m_k), dec(k), dec(M_b))` with `M_b` the sum of its multiplicities; an empty bucket has
  *      no digest;
  *   4. the final digest is `digest(tableDomain, dec(B), dec(b_1), d_{b_1}, ..., dec(b_j), d_{b_j},
  *      dec(D), dec(N))` over the non-empty buckets in ascending order, with `D` the number of
  *      distinct hashes and `N` the number of elements. The empty multiset gives
  *      `digest(tableDomain, dec(B), "0", "0")`.
  *
  * Every field is NUL-free and the field count fixes the structure, so two different multisets
  * collide only through a SHA-256 collision. Every failure (unsorted, repeated or wrong-bucket
  * hash, multiplicity < 1, a bucket reported twice, overflow) is a `Left`, never a silent result.
  * The builders take element hashes directly (test seam): tests never need a real collision.
  */
object BucketedMultisetDigest:
  /** The bucket count of every profile defined in SPEC-P6-SCALE-V2 (part of each version). */
  val StandardBucketCount = 4096

  /** A digest profile: its domain strings and bucket count. The bucket function reads the first
    * three hex digits, so only `bucketCount == 4096` is supported.
    */
  final case class Profile(
      elementDomain: String,
      bucketDomain: String,
      tableDomain: String,
      bucketCount: Int
  ):
    require(bucketCount == StandardBucketCount, "only B = 4096 is defined")

  /** Result of one bucket: its index, digest (64 hex), distinct hashes and elements. */
  final case class BucketResult(bucket: Int, digest: String, distinct: Long, elements: Long)

  /** Final digest (64 hex, without any prefix) with its distinct and element totals. */
  final case class Result(hex: String, distinct: Long, elements: Long)

  def isHash(h: String): Boolean = Hashing.isHex64(h)

  /** The bucket of an element hash: the first three hex digits as an unsigned number. */
  def bucketOf(h: String): Either[String, Int] =
    if !isHash(h) then Left(s"'$h' is not 64 lowercase hex")
    else Right(Integer.parseInt(h.substring(0, 3), 16))

  /** Streams one bucket: hashes strictly ascending, each with its full multiplicity. */
  final class BucketBuilder(profile: Profile, val bucket: Int):
    require(bucket >= 0 && bucket < profile.bucketCount, s"bucket $bucket out of range")
    private val md = Hashing.IncrementalDigest(profile.bucketDomain)
    md.add(profile.bucketCount.toString)
    md.add(bucket.toString)
    private var previous: String = null
    private var distinct = 0L
    private var elements = 0L
    private var failed: Option[String] = None
    private var done = false

    def add(h: String, m: Long): Either[String, Unit] =
      val error =
        if done then Some("the bucket is already finished")
        else if failed.nonEmpty then failed
        else if !isHash(h) then Some(s"'$h' is not 64 lowercase hex")
        else if bucketOf(h) != Right(bucket) then Some(s"hash $h is not in bucket $bucket")
        else if m < 1 then Some(s"multiplicity $m must be >= 1")
        else if previous != null && previous.compareTo(h) >= 0 then
          Some("hashes must be strictly ascending (aggregate identical hashes first)")
        else if elements > Long.MaxValue - m then Some("element count overflows a Long")
        else None
      error match
        case Some(e) =>
          failed = Some(e)
          Left(e)
        case None =>
          md.add(h)
          md.add(m.toString)
          previous = h
          distinct += 1
          elements += m
          Right(())

    def result(): Either[String, BucketResult] =
      if done then Left("the bucket is already finished")
      else if failed.nonEmpty then Left(failed.get)
      else if distinct == 0 then Left(s"bucket $bucket is empty; an empty bucket has no digest")
      else
        done = true
        md.add(distinct.toString)
        md.add(elements.toString)
        Right(BucketResult(bucket, md.hex(), distinct, elements))

  /** Combines bucket results (any arrival order) into the final digest. */
  def combine(profile: Profile, results: Iterable[BucketResult]): Either[String, Result] =
    val sorted = results.toVector.sortBy(_.bucket)
    val problem = sorted.iterator
      .map { r =>
        if r.bucket < 0 || r.bucket >= profile.bucketCount then Some(s"bucket ${r.bucket} invalid")
        else if !isHash(r.digest) then Some(s"bucket ${r.bucket}: malformed digest")
        else if r.distinct < 1 then Some(s"bucket ${r.bucket}: distinct must be >= 1")
        else if r.elements < r.distinct then Some(s"bucket ${r.bucket}: elements < distinct")
        else None
      }
      .collectFirst { case Some(e) => e }
      .orElse(
        sorted
          .sliding(2)
          .collectFirst {
            case Vector(a, b) if a.bucket == b.bucket => s"bucket ${a.bucket} reported twice"
          }
      )
    problem match
      case Some(e) => Left(e)
      case None    =>
        var d = 0L
        var n = 0L
        var overflow = false
        sorted.foreach { r =>
          if d > Long.MaxValue - r.distinct || n > Long.MaxValue - r.elements then overflow = true
          else
            d += r.distinct
            n += r.elements
        }
        if overflow then Left("totals overflow a Long")
        else
          val md = Hashing.IncrementalDigest(profile.tableDomain)
          md.add(profile.bucketCount.toString)
          sorted.foreach { r =>
            md.add(r.bucket.toString)
            md.add(r.digest)
          }
          md.add(d.toString)
          md.add(n.toString)
          Right(Result(md.hex(), d, n))

  /** In-memory reference (steps 1-4) over element hashes, duplicates allowed. */
  def ofHashes(profile: Profile, hashes: Iterable[String]): Either[String, Result] =
    val counts = mutable.HashMap.empty[String, Long]
    val bad = hashes.iterator.find(h => !isHash(h))
    bad match
      case Some(h) => Left(s"'$h' is not 64 lowercase hex")
      case None    =>
        hashes.foreach(h => counts(h) = counts.getOrElse(h, 0L) + 1L)
        ofCounts(profile, counts.toVector)

  /** In-memory reference over already aggregated (hash, multiplicity) pairs (hashes distinct). */
  def ofCounts(profile: Profile, counts: Iterable[(String, Long)]): Either[String, Result] =
    val pairs = counts.toVector
    if pairs.map(_._1).distinct.size != pairs.size then Left("a hash occurs twice")
    else
      val grouped = pairs.groupBy((h, _) => bucketOf(h))
      grouped.keys.collectFirst { case Left(e) => e } match
        case Some(e) => Left(e)
        case None    =>
          val results = grouped.toVector.collect { case (Right(b), ps) => b -> ps }.map { (b, ps) =>
            val builder = BucketBuilder(profile, b)
            ps.sortBy(_._1)
              .foldLeft[Either[String, Unit]](Right(())) { case (acc, (h, m)) =>
                acc.flatMap(_ => builder.add(h, m))
              }
              .flatMap(_ => builder.result())
          }
          results.collectFirst { case Left(e) => e } match
            case Some(e) => Left(e)
            case None    => combine(profile, results.collect { case Right(r) => r })

/** file-set-sha256-v1 (SPEC-P6-SCALE-V2 section 4.2): a composite digest of a set of files, each
  * given by its path (relative, '/'-separated), size and SHA-256 of exactly its bytes. Element hash
  * `digest("file-set-sha256-v1-entry", path, dec(sizeBytes), sha256)`; paths must be distinct.
  * Value `file-set-sha256-v1:<64 hex>`. It commits to exactly the hashed set; it does not prove
  * completeness or correctness of the files.
  */
object FileSetSha256:
  val Version = "file-set-sha256-v1"
  val Prefix: String = Version + ":"
  val Profile: BucketedMultisetDigest.Profile = BucketedMultisetDigest.Profile(
    "file-set-sha256-v1-entry",
    "file-set-sha256-v1-bucket",
    "file-set-sha256-v1",
    BucketedMultisetDigest.StandardBucketCount
  )
  val MaxPathLength = 1024

  final case class Entry(path: String, sizeBytes: Long, sha256: String)

  /** Path rule: relative, '/'-separated, no empty / "." / ".." segment, no control character,
    * well-formed UTF-16, at most [[MaxPathLength]] characters. None = valid.
    */
  def pathError(path: String): Option[String] =
    if path.isEmpty || path.length > MaxPathLength then
      Some(s"path length must be 1..$MaxPathLength")
    else if path.startsWith("/") then Some(s"'$path' is absolute")
    else if path.exists(_.isControl) then Some("path contains a control character")
    else if !Hashing.wellFormed(path) then Some("path contains an unpaired surrogate")
    else if path.split("/", -1).exists(s => s.isEmpty || s == "." || s == "..") then
      Some(s"'$path' has an empty, '.' or '..' segment")
    else None

  def entryError(e: Entry): Option[String] =
    pathError(e.path)
      .orElse(Option.when(e.sizeBytes < 0)("negative sizeBytes"))
      .orElse(Option.when(!Hashing.isHex64(e.sha256))("sha256 is not 64 lowercase hex"))

  def entryHash(e: Entry): Either[String, String] =
    entryError(e) match
      case Some(err) => Left(err)
      case None      =>
        Right(Hashing.digest(Profile.elementDomain, e.path, e.sizeBytes.toString, e.sha256))

  /** Reference value over a set of entries (distinct paths, any order). */
  def of(entries: Iterable[Entry]): Either[String, String] =
    val es = entries.toVector
    if es.map(_.path).distinct.size != es.size then Left("a path occurs twice in the file set")
    else
      val hashes = es.map(entryHash)
      hashes.collectFirst { case Left(e) => e } match
        case Some(e) => Left(e)
        case None    =>
          BucketedMultisetDigest
            .ofHashes(Profile, hashes.collect { case Right(h) => h })
            .map(r => Prefix + r.hex)

  def isValue(s: String): Boolean =
    s.startsWith(Prefix) && Hashing.isHex64(s.substring(Prefix.length))
