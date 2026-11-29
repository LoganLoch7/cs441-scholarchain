package scholarchain.storage.memory

import scala.collection.mutable

import scholarchain.core.aws.Clock
import scholarchain.core.config.DynamoTablesConfig
import scholarchain.core.id.CodePointOrder
import scholarchain.core.port.PortError
import scholarchain.storage.aws.Ticker
import scholarchain.storage.dynamo.{
  Attr,
  DynamoLayout,
  Item,
  ItemLimits,
  ItemStore,
  PutCondition,
  PutResult,
  StateStores
}

/** In-memory [[ItemStore]]: the fake behind the six state stores (dry runs and tests). It applies
  * the SAME client-side refusals as the DynamoDB item store ([[ItemLimits]]) and the reference
  * semantics of every [[PutCondition]]. Like DynamoDB it never deletes an expired item by itself:
  * readers filter with the core `liveAt`. Index reads are immediately consistent here (the live
  * index is eventually consistent). Thread-safe.
  */
final class InMemoryItemStore extends ItemStore:
  private val tables = mutable.Map.empty[String, mutable.Map[(String, String), Item]]

  private def table(name: String): mutable.Map[(String, String), Item] =
    tables.getOrElseUpdate(name, mutable.Map.empty)

  private def ordered(items: Iterable[Item]): Vector[Item] =
    items.toVector.sortWith { (a, b) =>
      val byPk = CodePointOrder.compare(a.pk, b.pk)
      if byPk != 0 then byPk < 0 else CodePointOrder.compare(a.sk, b.sk) < 0
    }

  def get(tableName: String, pk: String, sk: String): Either[PortError, Option[Item]] =
    ItemLimits.checkKey(pk, sk).map(_ => synchronized(table(tableName).get((pk, sk))))

  def put(tableName: String, item: Item, condition: PutCondition): Either[PortError, PutResult] =
    ItemLimits.check(item).map { checked =>
      synchronized {
        val t = table(tableName)
        if PutCondition.holds(condition, t.get((checked.pk, checked.sk))) then
          t((checked.pk, checked.sk)) = checked
          PutResult.Applied
        else PutResult.ConditionFailed
      }
    }

  def query(
      tableName: String,
      pk: String,
      skPrefix: Option[String],
      maxItems: Int
  ): Either[PortError, Vector[Item]] =
    ItemLimits.checkKey(pk, skPrefix.getOrElse("-")).flatMap { _ =>
      val found = synchronized {
        ordered(table(tableName).values.filter(i => i.pk == pk && skPrefix.forall(i.sk.startsWith)))
      }
      if found.size > maxItems then
        Left(PortError.Rejected("RESULT_TOO_LARGE", s"more than $maxItems items in the partition"))
      else Right(found)
    }

  def queryIndex(
      tableName: String,
      index: DynamoLayout.Gsi,
      value: String,
      maxItems: Int
  ): Either[PortError, Vector[Item]] =
    ItemLimits.checkKey(value, "-").map { _ =>
      synchronized {
        ordered(
          table(tableName).values.filter(_.attrs.get(index.keyAttribute).contains(Attr.S(value)))
        )
          .take(maxItems)
      }
    }

  /** Number of stored items of a table (tests and dry-run reports). */
  def count(tableName: String): Int = synchronized(table(tableName).size)

  /** Replaces a stored item without any check (tests of malformed stored data only). */
  def corrupt(tableName: String, item: Item): Unit =
    synchronized(table(tableName)((item.pk, item.sk)) = item)

object InMemoryState:
  /** Table names of an in-memory deployment (any six distinct names would do). */
  val Tables: DynamoTablesConfig = DynamoTablesConfig(
    "memory-run-ledger",
    "memory-artifact-registry",
    "memory-evidence",
    "memory-entity-link-cache",
    "memory-query-sessions",
    "memory-researcher-metrics"
  )

  /** The six state stores over a fresh in-memory item store. */
  def stores(clock: Clock, ticker: Ticker): StateStores =
    StateStores.over(InMemoryItemStore(), Tables, clock, ticker)
