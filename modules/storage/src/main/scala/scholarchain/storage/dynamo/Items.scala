package scholarchain.storage.dynamo

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.port.PortError

/** A DynamoDB attribute value: the subset the state stores write. Design rules (FACT-SHEET section
  * 3): numbers are whole `Long`s rendered in decimal (always finite; no NaN / Infinity can be
  * built), there is no set type (an empty set is not a valid value), and a null is an ABSENT
  * attribute (there is no NULL case).
  */
enum Attr:
  case S(value: String)
  case N(value: String)
  case BOOL(value: Boolean)

object Attr:
  def n(v: Long): Attr = Attr.N(v.toString)

  /** The whole number of an `N` attribute. */
  def longOf(a: Attr): Option[Long] = a match
    case Attr.N(s) => s.toLongOption
    case _         => None

/** One item: the two key attributes and every other attribute. */
final case class Item(pk: String, sk: String, attrs: Map[String, Attr]):
  def string(name: String): Option[String] = attrs.get(name).collect { case Attr.S(s) => s }
  def long(name: String): Option[Long] = attrs.get(name).flatMap(Attr.longOf)

/** The condition of one put. Every state store states its idempotency rule with one of these, and
  * both the DynamoDB item store and the in-memory item store evaluate exactly these.
  */
enum PutCondition:
  /** Last writer wins (the entity-link cache only: disposable data). */
  case Unconditional

  /** Create-only: `attribute_not_exists(pk)`. */
  case NotExists

  /** Create-only where an expired item counts as absent: `attribute_not_exists(pk) OR
    * expiresAtEpochSeconds <= :now`.
    */
  case NotExistsOrExpired(nowEpochSeconds: Long)

  /** Versioned replace: `version = :expected`. */
  case VersionIs(expected: Long)

  /** Versioned replace of a live item: `version = :expected AND expiresAtEpochSeconds > :now`. */
  case VersionIsAndLive(expected: Long, nowEpochSeconds: Long)

object PutCondition:
  /** Whether the condition holds against the stored item (the reference semantics). */
  def holds(c: PutCondition, existing: Option[Item]): Boolean =
    def version = existing.flatMap(_.long(DynamoLayout.Version))
    def expires = existing.flatMap(_.long(DynamoLayout.ExpiresAt))
    c match
      case Unconditional            => true
      case NotExists                => existing.isEmpty
      case NotExistsOrExpired(now)  => existing.isEmpty || expires.exists(_ <= now)
      case VersionIs(expected)      => version.contains(expected)
      case VersionIsAndLive(e, now) => version.contains(e) && expires.exists(_ > now)

enum PutResult:
  case Applied
  case ConditionFailed

/** The conditional item store the six state stores are written against ONCE. `DynamoItemStore` is
  * the live implementation and `InMemoryItemStore` the fake, so a state store behaves the same over
  * both: key layout, conditions, size refusal and decisions are the same code.
  */
trait ItemStore:
  /** Strongly consistent read of one item. */
  def get(table: String, pk: String, sk: String): Either[PortError, Option[Item]]

  /** One conditional put. A failed condition is `Right(ConditionFailed)`, not an error. */
  def put(table: String, item: Item, condition: PutCondition): Either[PortError, PutResult]

  /** Every item of one partition (optionally those whose sort key starts with `skPrefix`), in sort
    * key order, strongly consistent; `Rejected("RESULT_TOO_LARGE")` when there are more than
    * `maxItems`.
    */
  def query(
      table: String,
      pk: String,
      skPrefix: Option[String],
      maxItems: Int
  ): Either[PortError, Vector[Item]]

  /** At most `maxItems` items whose index key attribute equals `value`, read through a global
    * secondary index. EVENTUALLY consistent (a GSI has no consistent read, FACT-SHEET section 3).
    */
  def queryIndex(
      table: String,
      index: DynamoLayout.Gsi,
      value: String,
      maxItems: Int
  ): Either[PortError, Vector[Item]]

/** Client-side limits checked BEFORE an item is sent (FACT-SHEET section 3: item <= 400 KB
  * including attribute names; partition key <= 2048 bytes; sort key <= 1024 bytes).
  */
object ItemLimits:
  val MaxPartitionKeyBytes = 2048
  val MaxSortKeyBytes = 1024

  /** The documented item limit, read as 400 * 1000 bytes (the smaller reading of "400 KB"). */
  val ServiceItemBytes = 400000

  /** Safety margin under the service limit. [[sizeBytes]] is an estimate (the exact service
    * accounting of numbers and of per-attribute overhead is not on the fact sheet), so items above
    * `ServiceItemBytes - Margin` are refused locally.
    */
  val MarginBytes = 20000
  val MaxItemBytes: Int = ServiceItemBytes - MarginBytes

  private def utf8(s: String): Int = s.getBytes(UTF_8).length

  /** Estimated item size: for every attribute (the two keys included) the UTF-8 bytes of its NAME
    * plus its value (string: UTF-8 bytes; number: its decimal digits, an over-estimate; boolean:
    * one byte).
    */
  def sizeBytes(item: Item): Int =
    val keys = utf8(DynamoLayout.Pk) + utf8(item.pk) + utf8(DynamoLayout.Sk) + utf8(item.sk)
    keys + item.attrs.iterator.map { (name, value) =>
      utf8(name) + (value match
        case Attr.S(s)    => utf8(s)
        case Attr.N(s)    => s.length
        case Attr.BOOL(_) => 1)
    }.sum

  def checkKey(pk: String, sk: String): Either[PortError, Unit] =
    val p = utf8(pk)
    val s = utf8(sk)
    if p < 1 || p > MaxPartitionKeyBytes then
      Left(
        PortError
          .Rejected("KEY_OUT_OF_RANGE", s"partition key must be 1..$MaxPartitionKeyBytes bytes")
      )
    else if s < 1 || s > MaxSortKeyBytes then
      Left(PortError.Rejected("KEY_OUT_OF_RANGE", s"sort key must be 1..$MaxSortKeyBytes bytes"))
    else Right(())

  /** `Rejected` unless the keys are within bounds, no attribute shadows a key or has an empty name,
    * every number is a whole decimal and the estimated size is at most [[MaxItemBytes]].
    */
  def check(item: Item): Either[PortError, Item] =
    checkKey(item.pk, item.sk).flatMap { _ =>
      val size = sizeBytes(item)
      if item.attrs.keys.exists(n => n.isEmpty || n == DynamoLayout.Pk || n == DynamoLayout.Sk) then
        Left(PortError.Rejected("INVALID_ITEM", "an attribute has an empty or reserved name"))
      else if item.attrs.values.exists {
          case Attr.N(s) => s.toLongOption.isEmpty
          case _         => false
        }
      then Left(PortError.Rejected("INVALID_ITEM", "a number attribute is not a whole number"))
      else if size > MaxItemBytes then
        Left(
          PortError.Rejected("ITEM_TOO_LARGE", s"item of about $size bytes exceeds $MaxItemBytes")
        )
      else Right(item)
    }
