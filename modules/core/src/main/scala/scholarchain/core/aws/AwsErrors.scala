package scholarchain.core.aws

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.control.NonFatal

/** FORWARDING ALIAS, kept only so that existing imports of `scholarchain.core.aws.JsonGuard` keep
  * compiling. The guard lives in [[scholarchain.core.json.JsonGuard]] (it is used by model, aws and
  * storage, so it is not an AWS concern); new code imports it from there.
  */
val JsonGuard: scholarchain.core.json.JsonGuard.type = scholarchain.core.json.JsonGuard

/** Shared parsing of AWS error replies. ONLY the error TYPE (a short identifier such as
  * `ThrottlingException` or `NoSuchKey`) is ever returned. The error message is never returned or
  * kept, because a service may echo request content in it. A value is returned only when it is a
  * well-formed type name ([[AwsErrors.isTypeName]]); anything else is None. No XML parser is used
  * (no entity expansion, no external entities): the XML form is matched with a bounded pattern.
  *
  * UNVERIFIED (no network in this change; stated from the AWS protocols as known): JSON-protocol
  * services report the type in the body field `__type` (optionally `namespace#Type`) and/or the
  * `x-amzn-errortype` header (optionally `Type:http://...`); REST-JSON services may use `code` or
  * `Code`; S3 reports `<Error><Code>Type</Code>...` in an XML body. A reply in another shape yields
  * None, and the caller falls back to the HTTP status.
  */
object AwsErrors:
  val MaxTypeLength = 128

  /** Bytes of an error body that are inspected; the rest is ignored. */
  val MaxInspectedBytes = 64 * 1024

  private val XmlCode = "<Code>\\s*([A-Za-z0-9._]{1,128})\\s*</Code>".r

  /** A type name: 1..[[MaxTypeLength]] ASCII letters, digits, `.` or `_`. */
  def isTypeName(s: String): Boolean =
    s.nonEmpty && s.length <= MaxTypeLength &&
      s.forall(c => (c < 128 && c.isLetterOrDigit) || c == '.' || c == '_')

  private def bounded(body: Array[Byte]): String =
    new String(body, 0, math.min(body.length, MaxInspectedBytes), UTF_8)

  /** `__type` (or `code` / `Code`) of an AWS JSON error body, without its namespace prefix (`a#B`
    * -> `B`).
    */
  def errorType(body: Array[Byte]): Option[String] =
    if body.length > MaxInspectedBytes then None
    else
      val text = bounded(body)
      // the reply is untrusted: refuse deep nesting before the recursive parser sees it
      if !JsonGuard.depthWithin(text, JsonGuard.MaxDepth) then None
      else
        try
          ujson.read(text) match
            case o: ujson.Obj =>
              Vector("__type", "code", "Code").iterator
                .flatMap(o.value.get)
                .collectFirst { case ujson.Str(s) => s.substring(s.lastIndexOf('#') + 1) }
                .filter(isTypeName)
            case _ => None
        catch
          case NonFatal(_)           => None
          case _: StackOverflowError => None

  /** The type of an `x-amzn-errortype` header value (`Type` or `Type:http://...`). */
  def headerErrorType(value: String): Option[String] =
    Some(value.takeWhile(_ != ':').trim)
      .map(s => s.substring(s.lastIndexOf('#') + 1))
      .filter(isTypeName)

  /** `<Code>` of an S3-style XML error body. */
  def xmlErrorCode(body: Array[Byte]): Option[String] =
    XmlCode.findFirstMatchIn(bounded(body)).map(_.group(1)).filter(isTypeName)

  /** The error type of a JSON-protocol reply: the body's type, else the `x-amzn-errortype` header.
    */
  def jsonErrorType(r: HttpOutcome.Response): Option[String] =
    errorType(r.body).orElse(r.header("x-amzn-errortype").flatMap(headerErrorType))
