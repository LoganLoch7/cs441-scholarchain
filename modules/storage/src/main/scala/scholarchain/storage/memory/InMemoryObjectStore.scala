package scholarchain.storage.memory

import scala.collection.mutable

import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.core.port.{
  ObjectKey,
  ObjectPage,
  ObjectRef,
  ObjectStore,
  PortError,
  PutMode,
  WriteOutcome
}
import scholarchain.storage.s3.S3ObjectStore

/** In-memory [[ObjectStore]] (dry runs and tests). It shares the S3 adapter's request checks
  * (`checkContentType`, `checkList`), its create-only decision (`decideCreate`) and its bounded-get
  * error, so both answer every contract case alike. Every object knows its SHA-256, as an object
  * written by the S3 adapter does. Listing is in key code-point order (S3 lists in UTF-8 binary
  * order, which is the same order). Thread-safe.
  */
final class InMemoryObjectStore extends ObjectStore:
  private val objects = mutable.Map.empty[ObjectKey, Array[Byte]]

  def put(
      key: ObjectKey,
      bytes: Array[Byte],
      contentType: String,
      mode: PutMode
  ): Either[PortError, WriteOutcome] =
    S3ObjectStore.checkContentType(contentType).map { _ =>
      val sha = Hashing.sha256Hex(bytes)
      synchronized {
        (mode, objects.get(key)) match
          case (PutMode.CreateOnly, Some(existing)) =>
            S3ObjectStore.decideCreate(Hashing.sha256Hex(existing), sha)
          case _ =>
            objects(key) = bytes.clone()
            WriteOutcome.Created
      }
    }

  def get(key: ObjectKey, maxBytes: Long): Either[PortError, Option[Array[Byte]]] =
    if maxBytes < 0 then Left(PortError.Rejected("LIMIT_OUT_OF_RANGE", "maxBytes is negative"))
    else
      synchronized(objects.get(key)) match
        case Some(b) if b.length.toLong > maxBytes => Left(S3ObjectStore.tooLarge(maxBytes))
        case other                                 => Right(other.map(_.clone()))

  def head(key: ObjectKey): Either[PortError, Option[ObjectRef]] =
    Right(synchronized(objects.get(key)).map { b =>
      ObjectRef(key, b.length.toLong, Some(Hashing.sha256Hex(b)))
    })

  def list(
      bucket: String,
      prefix: String,
      limit: Int,
      continuation: Option[String]
  ): Either[PortError, ObjectPage] =
    S3ObjectStore.checkList(bucket, prefix, limit, continuation).map { _ =>
      val all = synchronized {
        objects.toVector.collect {
          case (k, b) if k.bucket == bucket && k.key.startsWith(prefix) => (k, b.length.toLong)
        }
      }.sortBy(_._1.key)(using CodePointOrder.ordering)
      // the token is the last key of the previous page
      val rest =
        continuation.fold(all)(t => all.filter((k, _) => CodePointOrder.compare(k.key, t) > 0))
      val page = rest.take(limit)
      ObjectPage(
        page.map((k, size) => ObjectRef(k, size, None)),
        if rest.size > limit then page.lastOption.map(_._1.key) else None
      )
    }

  def size: Int = synchronized(objects.size)
