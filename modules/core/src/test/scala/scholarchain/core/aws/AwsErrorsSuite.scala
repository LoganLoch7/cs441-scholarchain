package scholarchain.core.aws

import scholarchain.core.aws.SigV4Suite.bytes

/** AWS error-type parsing: only a well-formed TYPE is ever returned, never a message. */
class AwsErrorsSuite extends munit.FunSuite:

  test("JSON body: __type without its namespace; code / Code as fallbacks"):
    val ddb = """{"__type":"com.amazonaws.dynamodb.v20120810#ConditionalCheckFailedException",
                 |"message":"SENTINEL echoed request content"}""".stripMargin
    assertEquals(AwsErrors.errorType(bytes(ddb)), Some("ConditionalCheckFailedException"))
    assertEquals(
      AwsErrors.errorType(bytes("""{"__type":"ThrottlingException"}""")),
      Some("ThrottlingException")
    )
    assertEquals(
      AwsErrors.errorType(bytes("""{"code":"BadRequestException"}""")),
      Some("BadRequestException")
    )
    assertEquals(AwsErrors.errorType(bytes("""{"Code":"AccessDenied"}""")), Some("AccessDenied"))
    assertEquals(
      AwsErrors.errorType(bytes("""{"__type":"ValidationException","code":"Other"}""")),
      Some("ValidationException")
    )

  test("a type that is not a well-formed name is dropped, so no message text can pass as a type"):
    val bad = Vector(
      """{"__type":"SENTINEL secret text with spaces"}""",
      """{"__type":"a#"}""",
      """{"__type":""}""",
      """{"__type":7}""",
      """{"__type":"Type\r\nX-Evil: 1"}""",
      s"""{"__type":"${"A" * 129}"}""",
      """{"message":"only a message"}""",
      """["__type","X"]""",
      "not json",
      ""
    )
    bad.foreach(b => assertEquals(AwsErrors.errorType(bytes(b)), None, b))
    assert(AwsErrors.isTypeName("NoSuchKey") && AwsErrors.isTypeName("a.b_c9"))
    assert(
      !AwsErrors.isTypeName("a b") && !AwsErrors.isTypeName("") && !AwsErrors.isTypeName(
        String.valueOf(233.toChar)
      )
    )

  test("a deeply nested error body is not parsed (no stack overflow)"):
    val deep = ("[" * 30000) + ("]" * 30000)
    assert(deep.length <= AwsErrors.MaxInspectedBytes)
    assertEquals(AwsErrors.errorType(bytes(deep)), None)
    val nested =
      """{"__type":"ThrottlingException","x":""" + ("{\"a\":" * 5000) + "1" + ("}" * 5000) + "}"
    assertEquals(AwsErrors.errorType(bytes(nested)), None)
    // ordinary shallow nesting is still read
    assertEquals(
      AwsErrors.errorType(bytes("""{"__type":"ThrottlingException","detail":{"a":[1,{"b":2}]}}""")),
      Some("ThrottlingException")
    )

  test("an oversized error body is not parsed"):
    val huge =
      """{"__type":"ThrottlingException","pad":"""" + "x" * AwsErrors.MaxInspectedBytes + "\"}"
    assertEquals(AwsErrors.errorType(bytes(huge)), None)

  test("x-amzn-errortype header: the type before ':'; the body wins when it has a type"):
    assertEquals(
      AwsErrors.headerErrorType("ThrottlingException:http://internal.amazon.com/coral/"),
      Some("ThrottlingException")
    )
    assertEquals(
      AwsErrors.headerErrorType("com.amazonaws#AccessDeniedException"),
      Some("AccessDeniedException")
    )
    assertEquals(AwsErrors.headerErrorType("bad type"), None)
    assertEquals(AwsErrors.headerErrorType(":x"), None)
    def response(body: String, header: Option[String]) = new HttpOutcome.Response(
      400,
      header.map(h => "x-amzn-errortype" -> Vector(h)).toMap,
      bytes(body)
    )
    assertEquals(
      AwsErrors.jsonErrorType(response("{}", Some("ResourceNotFoundException:http://x"))),
      Some("ResourceNotFoundException")
    )
    assertEquals(
      AwsErrors.jsonErrorType(response("""{"__type":"ValidationException"}""", Some("Other"))),
      Some("ValidationException")
    )
    assertEquals(AwsErrors.jsonErrorType(response("<html>", None)), None)

  test("S3 XML body: the Code element only; no XML parser, no entity expansion"):
    val xml = """<?xml version="1.0" encoding="UTF-8"?>
                |<Error><Code>NoSuchKey</Code><Message>SENTINEL key echoed</Message>
                |<Key>SENTINEL</Key><RequestId>1</RequestId></Error>""".stripMargin
    assertEquals(AwsErrors.xmlErrorCode(bytes(xml)), Some("NoSuchKey"))
    assertEquals(
      AwsErrors.xmlErrorCode(bytes("<Error><Code> SlowDown </Code></Error>")),
      Some("SlowDown")
    )
    val entity = """<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/hostname">]>
                   |<Error><Code>&e;</Code></Error>""".stripMargin
    assertEquals(AwsErrors.xmlErrorCode(bytes(entity)), None)
    assertEquals(AwsErrors.xmlErrorCode(bytes("<Error><Code>two words</Code></Error>")), None)
    assertEquals(AwsErrors.xmlErrorCode(bytes("{}")), None)
