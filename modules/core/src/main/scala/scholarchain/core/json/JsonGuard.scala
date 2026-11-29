package scholarchain.core.json

/** Guard for JSON text from an UNTRUSTED source (an exchange data line, a manifest, a credential
  * endpoint, a service error body) before it reaches a recursive JSON parser: a few kilobytes of
  * `[[[[...` would otherwise recurse once per bracket and can overflow the stack
  * (`StackOverflowError` is not caught by `NonFatal`).
  *
  * The bounds below are OWNER-CHOSEN values of this contract (generous for the flat or shallow
  * documents ScholarChain exchanges); they are not limits of any service or library.
  */
object JsonGuard:
  /** Deepest nesting accepted in an untrusted service reply (those replies are flat objects). */
  val MaxDepth = 32

  /** Deepest nesting accepted in a contract document: a load-exchange data line or a manifest. The
    * deepest accepted record nests a handful of levels (row -> array -> struct -> provenance ->
    * array).
    */
  val MaxDocumentDepth = 64

  /** Whether the nesting of `{` / `[` outside string literals never exceeds `max`. One linear,
    * non-recursive pass; it does not validate the JSON (the parser does that afterwards).
    */
  def depthWithin(text: String, max: Int): Boolean =
    var depth = 0
    var inString = false
    var escaped = false
    var ok = true
    var i = 0
    while ok && i < text.length do
      val c = text.charAt(i)
      if inString then
        if escaped then escaped = false
        else if c == '\\' then escaped = true
        else if c == '"' then inString = false
      else if c == '"' then inString = true
      else if c == '{' || c == '[' then
        depth += 1
        if depth > max then ok = false
      else if c == '}' || c == ']' then depth -= 1
      i += 1
    ok
