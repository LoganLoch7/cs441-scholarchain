package scholarchain.core.port

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.json.ScholarJson
import scholarchain.core.validation.ValidationFinding

/** An S3 object address. Built only through [[ObjectKey.of]] / [[ObjectKey.parseS3Uri]]:
  *   - bucket: 3..63 characters of `[a-z0-9.-]`, starting and ending with a letter or digit, no
  *     `..`;
  *   - key: 1..1024 UTF-8 bytes of `[A-Za-z0-9/._-]` (no `=`, no space, no `%`), no leading `/`, no
  *     empty segment (so no trailing `/` either) and no `.` or `..` segment.
  *
  * The key grammar is deliberately narrower than what S3 accepts, so that a key never needs
  * escaping in a URI, a SigV4 canonical path or a log line. A Spark partition directory such as
  * `run_id=<id>` or `windowPartition=window%3A...` is therefore NOT an ObjectKey: storage reads the
  * load-exchange artifact (whose paths follow this grammar), never the Parquet export layout.
  */
final case class ObjectKey private (bucket: String, key: String):
  def s3Uri: String = s"s3://$bucket/$key"

object ObjectKey:
  val MaxKeyBytes = 1024
  private val Bucket = "[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]".r
  private val KeyChars = "[A-Za-z0-9/._-]+".r

  def checkBucket(bucket: String): Either[String, String] =
    if Bucket.matches(bucket) && !bucket.contains("..") then Right(bucket)
    else Left("bucket is not a valid S3 bucket name")

  def checkKey(key: String): Either[String, String] =
    val segments = key.split("/", -1).toVector
    if key.isEmpty || key.getBytes(UTF_8).length > MaxKeyBytes then
      Left(s"object key must be 1..$MaxKeyBytes bytes")
    else if !KeyChars.matches(key) then Left("object key may only use [A-Za-z0-9/._-]")
    else if key.startsWith("/") then Left("object key must not start with '/'")
    else if segments.exists(s => s.isEmpty || s == "." || s == "..") then
      Left("object key has an empty, '.' or '..' segment")
    else Right(key)

  /** A key prefix: empty, or a valid key followed by exactly one `/` (for example `graph/`). */
  def checkPrefix(prefix: String): Either[String, String] =
    if prefix.isEmpty then Right(prefix)
    else if !prefix.endsWith("/") then Left("a key prefix must be empty or end with '/'")
    else checkKey(prefix.dropRight(1)).map(_ => prefix)

  def of(bucket: String, key: String): Either[String, ObjectKey] =
    for
      b <- checkBucket(bucket)
      k <- checkKey(key)
    yield new ObjectKey(b, k)

  /** `s3://<bucket>/<key>` to an ObjectKey. */
  def parseS3Uri(uri: String): Either[String, ObjectKey] =
    if !uri.startsWith("s3://") then Left("not an s3:// URI")
    else
      val rest = uri.substring(5)
      val slash = rest.indexOf('/')
      if slash < 0 then Left("the s3:// URI has no object key")
      else of(rest.substring(0, slash), rest.substring(slash + 1))

  /** Reads validate through [[parseS3Uri]]; a malformed key is `MALFORMED_STABLE_ID`. */
  given ScholarJson.ReadWriter[ObjectKey] =
    ScholarJson.validatedString[ObjectKey]("ObjectKey", _.s3Uri, parseS3Uri)

/** The conventional top-level key prefixes of the ScholarChain data layout. These are NAMES of the
  * six areas, not configuration defaults: the bucket and prefix of each area come from
  * `scholarchain.storage.layout` (`S3LayoutConfig`).
  */
object S3Prefixes:
  val Raw = "raw/"
  val Curated = "curated/"
  val Graph = "graph/"
  val SemanticContext = "semantic-context/"
  val Reports = "reports/"
  val Logs = "logs/"
  val All: Vector[String] = Vector(Raw, Curated, Graph, SemanticContext, Reports, Logs)

/** Metadata of one stored object. `sha256Hex` is known when the object was written with a
  * ScholarChain checksum (head of a ScholarChain-written object); a listing may not know it. An S3
  * ETag is never a content digest and is never reported here.
  */
final case class ObjectRef(key: ObjectKey, sizeBytes: Long, sha256Hex: Option[String] = None)

object ObjectRef:
  given ScholarJson.ReadWriter[ObjectRef] = ScholarJson.macroRW

  def validate(r: ObjectRef): Vector[ValidationFinding] =
    PortChecks.nonNegative("sizeBytes", r.sizeBytes) ++
      r.sha256Hex.toVector.flatMap(PortChecks.hex64("sha256Hex", _))

enum PutMode:
  /** Fails over existing content: identical content is `AlreadyPresentSameContent`, different
    * content `ConflictDifferentContent` (never overwritten).
    */
  case CreateOnly

  /** Replaces existing content (mutable pointers only, for example a "latest" marker). */
  case Overwrite

/** One page of a listing; `next` continues it. */
final case class ObjectPage(refs: Vector[ObjectRef], next: Option[String])

/** S3-style object storage. */
trait ObjectStore:
  def put(
      key: ObjectKey,
      bytes: Array[Byte],
      contentType: String,
      mode: PutMode
  ): Either[PortError, WriteOutcome]

  /** The object's bytes, `None` when absent, `Rejected("TOO_LARGE", ...)` above `maxBytes`. */
  def get(key: ObjectKey, maxBytes: Long): Either[PortError, Option[Array[Byte]]]

  def head(key: ObjectKey): Either[PortError, Option[ObjectRef]]

  /** At most `limit` (1..1000) refs under `prefix` of `bucket`, in key order. */
  def list(
      bucket: String,
      prefix: String,
      limit: Int,
      continuation: Option[String]
  ): Either[PortError, ObjectPage]
