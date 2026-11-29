package scholarchain.storage.testkit

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import scholarchain.core.aws.{HttpOutcome, HttpRequest}

/** In-process DynamoDB emulator of the low-level JSON API, no socket.
  *
  * DOCUMENTED behaviour it enforces (fact sheet of 2026-11-28, section 3):
  *   - `X-Amz-Target: DynamoDB_20120810.<Op>` and `Content-Type: application/x-amz-json-1.0`;
  *   - PutItem with a `ConditionExpression`; a failed condition is HTTP 400
  *     `ConditionalCheckFailedException`;
  *   - an item above 400 KB INCLUDING attribute names is refused; partition key at most 2048 bytes,
  *     sort key at most 1024 bytes;
  *   - numbers must be finite decimals of at most 38 significant digits; empty sets do not exist
  *     here because no set type is accepted at all;
  *   - Query returns at most 1 MB per page and continues with `LastEvaluatedKey`; `ConsistentRead`
  *     on a global secondary index is refused;
  *   - TTL: an expired item is NOT removed (deletion is late), so it is still returned.
  * ASSUMPTIONS (not on the fact sheet): the exact error type names other than
  * `ConditionalCheckFailedException`, `ResourceNotFoundException` for an unknown table, the item
  * size formula (attribute name bytes + value bytes), a sparse GSI holding only items that have the
  * index key attribute, and that GSI reads lag until [[syncIndexes]] when [[gsiLag]] is on.
  *
  * Only the expressions the adapter is designed to send are understood; any other expression is a
  * 400 `ValidationException`, so an adapter change that sends something else fails here.
  */
final class DynamoEmulator extends Emulator:
  val service = "dynamodb"
  val endpoint: URI = URI("https://dynamodb.emulator.test/")

  private final class Table(val gsi: Option[(String, String)]):
    val items: mutable.Map[(String, String), ujson.Obj] = mutable.Map.empty
    var indexSnapshot: Vector[ujson.Obj] = Vector.empty

  private val tables = mutable.Map.empty[String, Table]

  /** Replies served AFTER a successful PutItem has been stored (a lost acknowledgement). */
  val commitThenFail: mutable.Queue[HttpOutcome] = mutable.Queue.empty

  /** Runs once, just before the next PutItem is evaluated (a concurrent writer that gets in between
    * an adapter's read and its conditional write).
    */
  var beforeNextPut: Option[() => Unit] = None

  /** When on, index reads see the items as of the last [[syncIndexes]] (eventual consistency). */
  var gsiLag = false

  /** Query pages are cut at this many items even when `Limit` asks for more. */
  var pageCap = 1000

  def createTable(name: String, gsi: Option[(String, String)] = None): Unit =
    synchronized(tables.getOrElseUpdate(name, Table(gsi)))

  def syncIndexes(): Unit = synchronized(
    tables.values.foreach(t => t.indexSnapshot = t.items.values.toVector)
  )

  def itemCount(table: String): Int = synchronized(tables.get(table).fold(0)(_.items.size))

  def rawItem(table: String, pk: String, sk: String): Option[ujson.Obj] =
    synchronized(tables(table).items.get((pk, sk)))

  /** Stores an item without any check (tests of malformed stored data). */
  def putRaw(table: String, item: ujson.Obj): Unit =
    synchronized(tables(table).items((str(item, "pk").get, str(item, "sk").get)) = item)

  private def err(status: Int, t: String): HttpOutcome =
    // the message deliberately echoes a marker: an adapter must never copy it into an error
    TestKit.json(
      status,
      ujson.Obj(
        "__type" -> s"com.amazonaws.dynamodb.v20120810#$t",
        "message" -> s"emulator-message ${TestKit.SentinelToken}"
      )
    )

  protected def unsigned: HttpOutcome = err(400, "MissingAuthenticationTokenException")

  private def str(o: ujson.Value, name: String): Option[String] =
    o.obj.get(name).flatMap(_.obj.get("S")).collect { case ujson.Str(v) => v }

  private def num(o: ujson.Value, name: String): Option[BigDecimal] =
    o.obj.get(name).flatMap(_.obj.get("N")).collect { case ujson.Str(v) => BigDecimal(v) }

  private def itemBytes(item: ujson.Obj): Int =
    item.value.map { (k, v) =>
      k.getBytes(UTF_8).length + (v.obj.head match
        case (_, ujson.Str(s)) => s.getBytes(UTF_8).length
        case _                 => 1)
    }.sum

  private def validItem(item: ujson.Obj): Boolean =
    item.value.values.forall { v =>
      v.objOpt.exists(_.size == 1) && (v.obj.head match
        case ("S", ujson.Str(_)) => true
        case ("N", ujson.Str(n)) =>
          scala.util.Try(BigDecimal(n)).toOption.exists(_.precision <= 38)
        case ("BOOL", ujson.Bool(_)) => true
        case _                       => false)
    } && str(item, "pk").exists(k => k.nonEmpty && k.getBytes(UTF_8).length <= 2048) &&
      str(item, "sk").exists(k => k.nonEmpty && k.getBytes(UTF_8).length <= 1024)

  protected def handle(req: HttpRequest): HttpOutcome =
    if !req.header("content-type").contains("application/x-amz-json-1.0") then
      err(400, "SerializationException")
    else
      val body = TestKit.bodyJson(req)
      val op = req.header("x-amz-target").filter(_.startsWith("DynamoDB_20120810.")).map(_.drop(18))
      tables.get(body("TableName").str) match
        case None        => err(400, "ResourceNotFoundException")
        case Some(table) =>
          op match
            case Some("PutItem") => putItem(table, body)
            case Some("GetItem") =>
              if !body.obj.get("ConsistentRead").exists(_.bool) then err(400, "ValidationException")
              else
                val key = body("Key")
                val got =
                  table.items.get((str(key, "pk").getOrElse(""), str(key, "sk").getOrElse("")))
                TestKit.json(200, got.fold(ujson.Obj())(i => ujson.Obj("Item" -> i)))
            case Some("Query") => query(table, body)
            case _             => err(400, "UnknownOperationException")

  private def names(body: ujson.Value): Map[String, String] =
    body.obj
      .get("ExpressionAttributeNames")
      .map(_.obj.map((k, v) => k -> v.str).toMap)
      .getOrElse(Map.empty)

  private def putItem(table: Table, body: ujson.Value): HttpOutcome =
    val hook = beforeNextPut
    beforeNextPut = None
    hook.foreach(_())
    val item = ujson.Obj.from(body("Item").obj)
    if !validItem(item) || itemBytes(item) > 400000 then err(400, "ValidationException")
    else
      val key = (str(item, "pk").get, str(item, "sk").get)
      val existing = table.items.get(key)
      val n = names(body)
      val values = body.obj.get("ExpressionAttributeValues")
      def value(name: String): Option[BigDecimal] = values.flatMap(v => num(v, name))
      val expiresName = "expiresAtEpochSeconds"
      val holds: Option[Boolean] = body.obj.get("ConditionExpression").map(_.str) match
        case None                                                         => Some(true)
        case Some("attribute_not_exists(#pk)") if n == Map("#pk" -> "pk") => Some(existing.isEmpty)
        case Some("attribute_not_exists(#pk) OR #exp <= :now")
            if n == Map("#pk" -> "pk", "#exp" -> expiresName) && value(":now").isDefined =>
          Some(existing.forall(e => num(e, expiresName).exists(_ <= value(":now").get)))
        case Some("#version = :expected")
            if n == Map("#version" -> "version") && value(":expected").isDefined =>
          Some(existing.exists(e => num(e, "version") == value(":expected")))
        case Some("#version = :expected AND #exp > :now")
            if n == Map("#version" -> "version", "#exp" -> expiresName) &&
              value(":expected").isDefined && value(":now").isDefined =>
          Some(existing.exists { e =>
            num(e, "version") == value(":expected") && num(e, expiresName).exists(
              _ > value(":now").get
            )
          })
        case Some(_) => None
      holds match
        case None        => err(400, "ValidationException")
        case Some(false) => err(400, "ConditionalCheckFailedException")
        case Some(true)  =>
          table.items(key) = item
          if commitThenFail.nonEmpty then commitThenFail.dequeue()
          else TestKit.json(200, ujson.Obj())

  private def query(table: Table, body: ujson.Value): HttpOutcome =
    val n = names(body)
    val values = body("ExpressionAttributeValues")
    val index = body.obj.get("IndexName").map(_.str)
    val consistent = body.obj.get("ConsistentRead").exists(_.bool)
    val source: Option[Vector[ujson.Obj]] = (index, body("KeyConditionExpression").str) match
      case (None, "#pk = :pk") if n == Map("#pk" -> "pk") && consistent =>
        Some(table.items.values.toVector.filter(i => str(i, "pk") == str(values, ":pk")))
      case (None, "#pk = :pk AND begins_with(#sk, :sk)")
          if n == Map("#pk" -> "pk", "#sk" -> "sk") && consistent =>
        Some(table.items.values.toVector.filter { i =>
          str(i, "pk") == str(values, ":pk") && str(i, "sk").exists(
            _.startsWith(str(values, ":sk").get)
          )
        })
      case (Some(name), "#gk = :gk")
          if !consistent && table.gsi.exists((g, attr) => g == name && n == Map("#gk" -> attr)) =>
        val attr = table.gsi.get._2
        val visible = if gsiLag then table.indexSnapshot else table.items.values.toVector
        // sparse index: only items that HAVE the index key attribute are in it
        Some(visible.filter(i => str(i, attr).isDefined && str(i, attr) == str(values, ":gk")))
      case _ => None
    source match
      case None        => err(400, "ValidationException")
      case Some(found) =>
        def keyOf(i: ujson.Value): (String, String) = (str(i, "pk").get, str(i, "sk").get)
        val start = body.obj.get("ExclusiveStartKey").map(keyOf)
        val ordered = found
          .sortBy(keyOf)
          .filter(i => start.forall(s => Ordering[(String, String)].gt(keyOf(i), s)))
        val limit =
          math.min(pageCap, body.obj.get("Limit").map(_.num.toInt).getOrElse(Int.MaxValue))
        // a page ends at `Limit` items or before the item that would pass 1 MB
        var bytes = 0
        val page = ordered.take(limit).takeWhile { i =>
          bytes += itemBytes(i)
          bytes <= 1024 * 1024
        }
        val reply = ujson.Obj("Items" -> ujson.Arr.from(page), "Count" -> page.size)
        if page.size < ordered.size && page.nonEmpty then
          val last = page.last
          val key = ujson.Obj("pk" -> last("pk"), "sk" -> last("sk"))
          table.gsi.filter(_ => index.isDefined).foreach((_, attr) => key(attr) = last(attr))
          reply("LastEvaluatedKey") = key
        TestKit.json(200, reply)
