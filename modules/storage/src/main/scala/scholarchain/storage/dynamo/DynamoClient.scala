package scholarchain.storage.dynamo

import java.net.URI

import scholarchain.core.aws.HttpRequest
import scholarchain.core.port.PortError
import scholarchain.storage.aws.{AwsHttp, JsonBodies, ProviderErrors, Retry}

/** A condition or key-condition expression with its name and value placeholders. Attribute names
  * and values ALWAYS travel as placeholders, never inside the expression text.
  */
final case class Expr(
    expression: String,
    names: Map[String, String] = Map.empty,
    values: Map[String, Attr] = Map.empty
)

/** One page of a Query. */
final case class QueryPage(items: Vector[Item], lastKey: Option[ujson.Obj])

/** The DynamoDB low-level JSON API (FACT-SHEET section 3: `X-Amz-Target: DynamoDB_20120810.<Op>`,
  * `Content-Type: application/x-amz-json-1.0`) for exactly the operations the state stores need:
  * PutItem (optionally with a `ConditionExpression`), GetItem (`ConsistentRead`), Query (base
  * table, or a GSI without `ConsistentRead`).
  *
  * BatchWriteItem is deliberately NOT used: it carries no conditions, so it cannot make a load
  * idempotent (FACT-SHEET section 3); every write is one conditional PutItem.
  *
  * A failed condition (HTTP 400 `ConditionalCheckFailedException`) is `Right(ConditionFailed)` and
  * is never retried; throttling, 5xx and timeouts are retried by `retry` (safe: see [[Retry]]).
  * UNVERIFIED: the SigV4 service name `dynamodb` and the regional host form (not on the fact
  * sheet).
  */
final class DynamoClient(http: AwsHttp, endpoint: URI, retry: Retry):
  import DynamoClient.*

  private val dep = "dynamodb"

  private def call(op: String, body: ujson.Obj): Either[PortError, ujson.Obj] =
    val req = HttpRequest(
      "POST",
      endpoint,
      Vector("content-type" -> ContentType, "x-amz-target" -> s"$TargetPrefix.$op"),
      JsonBodies.bytes(body)
    )
    retry.timed()(cap =>
      http.send(req, cap).flatMap { r =>
        if r.status == 200 then JsonBodies.parseObjectOrEmpty(dep, r.body)
        else Left(ProviderErrors.jsonError(dep, r))
      }
    )

  private def withExpr(body: ujson.Obj, field: String, e: Expr): Unit =
    body(field) = e.expression
    if e.names.nonEmpty then
      body("ExpressionAttributeNames") =
        ujson.Obj.from(e.names.toVector.sortBy(_._1).map((k, v) => k -> ujson.Str(v)))
    if e.values.nonEmpty then
      body("ExpressionAttributeValues") =
        ujson.Obj.from(e.values.toVector.sortBy(_._1).map((k, v) => k -> attrJson(v)))

  def putItem(table: String, item: Item, condition: Option[Expr]): Either[PortError, PutResult] =
    val body = ujson.Obj("TableName" -> table, "Item" -> itemJson(item))
    condition.foreach(withExpr(body, "ConditionExpression", _))
    call("PutItem", body) match
      case Right(_)                           => Right(PutResult.Applied)
      case Left(_: PortError.ConditionFailed) => Right(PutResult.ConditionFailed)
      case Left(e)                            => Left(e)

  def getItem(table: String, pk: String, sk: String): Either[PortError, Option[Item]] =
    val body = ujson.Obj(
      "TableName" -> table,
      "Key" -> ujson.Obj(
        DynamoLayout.Pk -> attrJson(Attr.S(pk)),
        DynamoLayout.Sk -> attrJson(Attr.S(sk))
      ),
      "ConsistentRead" -> true
    )
    call("GetItem", body).flatMap { o =>
      o.value.get("Item") match
        case None    => Right(None)
        case Some(i) => readItem(i).map(Some(_)).left.map(malformed)
    }

  def query(
      table: String,
      index: Option[String],
      keyCondition: Expr,
      limit: Int,
      startKey: Option[ujson.Obj]
  ): Either[PortError, QueryPage] =
    val body = ujson.Obj("TableName" -> table, "Limit" -> limit)
    index match
      case Some(i) => body("IndexName") = i
      // a GSI has no strongly consistent read (FACT-SHEET section 3)
      case None => body("ConsistentRead") = true
    withExpr(body, "KeyConditionExpression", keyCondition)
    startKey.foreach(k => body("ExclusiveStartKey") = k)
    call("Query", body).flatMap { o =>
      val items = JsonBodies.array(o, "Items") match
        case None =>
          if o.value.contains("Items") then Left("Items is not an array") else Right(Vector.empty)
        case Some(xs) =>
          xs.foldLeft[Either[String, Vector[Item]]](Right(Vector.empty)) { (acc, x) =>
            acc.flatMap(v => readItem(x).map(v :+ _))
          }
      val last = o.value.get("LastEvaluatedKey") match
        case None               => Right(None)
        case Some(k: ujson.Obj) => Right(Some(k))
        case Some(_)            => Left("LastEvaluatedKey is not an object")
      (for i <- items; l <- last yield QueryPage(i, l)).left.map(malformed)
    }

  private def malformed(detail: String): PortError = PortError.Malformed(s"$dep reply: $detail")

object DynamoClient:
  val ContentType = "application/x-amz-json-1.0"
  val TargetPrefix = "DynamoDB_20120810"

  /** Largest `Limit` of one Query page this client asks for (a page is also cut at 1 MB by the
    * service, FACT-SHEET section 3; the client follows `LastEvaluatedKey`).
    */
  val MaxPageItems = 500

  /** UNVERIFIED host form (not on the fact sheet). */
  def endpointFor(region: String): URI = URI(s"https://dynamodb.$region.amazonaws.com/")

  def attrJson(a: Attr): ujson.Value = a match
    case Attr.S(v)    => ujson.Obj("S" -> v)
    case Attr.N(v)    => ujson.Obj("N" -> v)
    case Attr.BOOL(v) => ujson.Obj("BOOL" -> v)

  def readAttr(v: ujson.Value): Either[String, Attr] = v match
    case o: ujson.Obj if o.value.size == 1 =>
      o.value.head match
        case ("S", ujson.Str(s))     => Right(Attr.S(s))
        case ("N", ujson.Str(s))     => Right(Attr.N(s))
        case ("BOOL", ujson.Bool(b)) => Right(Attr.BOOL(b))
        case _                       => Left("unsupported attribute type")
    case _ => Left("attribute value is not a single-key object")

  def itemJson(item: Item): ujson.Obj =
    val all =
      item.attrs + (DynamoLayout.Pk -> Attr.S(item.pk)) + (DynamoLayout.Sk -> Attr.S(item.sk))
    ujson.Obj.from(all.toVector.sortBy(_._1).map((k, v) => k -> attrJson(v)))

  /** An item reply: both key attributes must be strings; an attribute of an unknown type is an
    * error (never silently dropped).
    */
  def readItem(v: ujson.Value): Either[String, Item] = v match
    case o: ujson.Obj =>
      val attrs = o.value.foldLeft[Either[String, Map[String, Attr]]](Right(Map.empty)) {
        case (acc, (k, x)) => acc.flatMap(m => readAttr(x).map(a => m + (k -> a)))
      }
      attrs.flatMap { m =>
        (m.get(DynamoLayout.Pk), m.get(DynamoLayout.Sk)) match
          case (Some(Attr.S(pk)), Some(Attr.S(sk))) =>
            Right(Item(pk, sk, m - DynamoLayout.Pk - DynamoLayout.Sk))
          case _ => Left("item without string pk and sk")
      }
    case _ => Left("item is not an object")

  /** The wire form of a [[PutCondition]] (None = unconditional). */
  def conditionExpr(c: PutCondition): Option[Expr] = c match
    case PutCondition.Unconditional => None
    case PutCondition.NotExists     =>
      Some(Expr("attribute_not_exists(#pk)", Map("#pk" -> DynamoLayout.Pk)))
    case PutCondition.NotExistsOrExpired(now) =>
      Some(
        Expr(
          "attribute_not_exists(#pk) OR #exp <= :now",
          Map("#pk" -> DynamoLayout.Pk, "#exp" -> DynamoLayout.ExpiresAt),
          Map(":now" -> Attr.n(now))
        )
      )
    case PutCondition.VersionIs(expected) =>
      Some(
        Expr(
          "#version = :expected",
          Map("#version" -> DynamoLayout.Version),
          Map(":expected" -> Attr.n(expected))
        )
      )
    case PutCondition.VersionIsAndLive(expected, now) =>
      Some(
        Expr(
          "#version = :expected AND #exp > :now",
          Map("#version" -> DynamoLayout.Version, "#exp" -> DynamoLayout.ExpiresAt),
          Map(":expected" -> Attr.n(expected), ":now" -> Attr.n(now))
        )
      )

/** [[ItemStore]] over DynamoDB. Every item is checked against [[ItemLimits]] before it is sent. */
final class DynamoItemStore(client: DynamoClient) extends ItemStore:
  def get(table: String, pk: String, sk: String): Either[PortError, Option[Item]] =
    ItemLimits.checkKey(pk, sk).flatMap(_ => client.getItem(table, pk, sk))

  def put(table: String, item: Item, condition: PutCondition): Either[PortError, PutResult] =
    ItemLimits
      .check(item)
      .flatMap(checked => client.putItem(table, checked, DynamoClient.conditionExpr(condition)))

  def query(
      table: String,
      pk: String,
      skPrefix: Option[String],
      maxItems: Int
  ): Either[PortError, Vector[Item]] =
    val expr = skPrefix match
      case None =>
        Expr("#pk = :pk", Map("#pk" -> DynamoLayout.Pk), Map(":pk" -> Attr.S(pk)))
      case Some(prefix) =>
        Expr(
          "#pk = :pk AND begins_with(#sk, :sk)",
          Map("#pk" -> DynamoLayout.Pk, "#sk" -> DynamoLayout.Sk),
          Map(":pk" -> Attr.S(pk), ":sk" -> Attr.S(prefix))
        )
    ItemLimits.checkKey(pk, skPrefix.getOrElse("-")).flatMap { _ =>
      pages(table, None, expr, maxItems + 1).flatMap { items =>
        if items.size > maxItems then
          Left(
            PortError.Rejected("RESULT_TOO_LARGE", s"more than $maxItems items in the partition")
          )
        else Right(items)
      }
    }

  def queryIndex(
      table: String,
      index: DynamoLayout.Gsi,
      value: String,
      maxItems: Int
  ): Either[PortError, Vector[Item]] =
    val expr = Expr("#gk = :gk", Map("#gk" -> index.keyAttribute), Map(":gk" -> Attr.S(value)))
    ItemLimits
      .checkKey(value, "-")
      .flatMap(_ => pages(table, Some(index.name), expr, maxItems))

  /** Follows `LastEvaluatedKey` until `wanted` items are read or the result ends. */
  private def pages(
      table: String,
      index: Option[String],
      expr: Expr,
      wanted: Int
  ): Either[PortError, Vector[Item]] =
    var acc = Vector.empty[Item]
    var start: Option[ujson.Obj] = None
    var done = false
    var failure: Option[PortError] = None
    var rounds = 0
    while !done && failure.isEmpty do
      rounds += 1
      val limit = math.min(DynamoClient.MaxPageItems, wanted - acc.size)
      client.query(table, index, expr, limit, start) match
        case Left(e)     => failure = Some(e)
        case Right(page) =>
          acc = acc ++ page.items
          start = page.lastKey
          done = page.lastKey.isEmpty || acc.size >= wanted
          // a page may be empty with a continuation key; the loop is still bounded
          if !done && rounds >= DynamoItemStore.MaxQueryRounds then
            failure = Some(
              PortError.Unavailable("dynamodb", "query did not complete in bounded pages")
            )
    failure.toLeft(acc.take(wanted))

object DynamoItemStore:
  val MaxQueryRounds = 1000
