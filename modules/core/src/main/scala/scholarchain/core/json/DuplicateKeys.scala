package scholarchain.core.json

import scala.collection.mutable

import upickle.core.{ArrVisitor, ObjVisitor, Visitor}

/** Raw-JSON scan of a wire line: duplicate keys and the paths of every JSON `null`.
  *
  * Parsing into `ujson.Obj` silently keeps one of the duplicated values (the last), and a typed
  * read straight from text keeps the first, so the Wire path rejects any duplicate instead. JSON
  * `null` is recorded here because uPickle reads `null` into a primitive field as
  * `null.asInstanceOf[T]`, which unboxes to 0 / 0.0 / false and is invisible after decoding. This
  * is a ujson visitor over the library's own parser, not a second JSON parser.
  *
  * Paths: `$` is the line, `$.key` an object member, `$.key[i]` an array element.
  */
private[json] object DuplicateKeys:
  final case class Result(duplicate: Option[String], nulls: Vector[String])

  private final class Found(val path: String) extends RuntimeException(path, null, false, false)

  /** Scans a line. Malformed JSON propagates the parser's error. */
  def scan(line: String): Result =
    val nulls = Vector.newBuilder[String]
    try
      ujson.Readable.fromString(line).transform(Scan("$", nulls))
      Result(None, nulls.result())
    catch case f: Found => Result(Some(f.path), nulls.result())

  /** The path of the first duplicated key, or `None`. */
  def find(line: String): Option[String] = scan(line).duplicate

  private def nonString(): Nothing = throw IllegalStateException("object keys must be strings")

  private object KeyVisitor extends ujson.JsVisitor[Any, String]:
    def visitArray(length: Int, index: Int): ArrVisitor[Any, String] = nonString()
    def visitJsonableObject(length: Int, index: Int): ObjVisitor[Any, String] = nonString()
    def visitNull(index: Int): String = nonString()
    def visitFalse(index: Int): String = nonString()
    def visitTrue(index: Int): String = nonString()
    def visitFloat64StringParts(s: CharSequence, decIndex: Int, expIndex: Int, index: Int): String =
      nonString()
    def visitString(s: CharSequence, index: Int): String = s.toString

  private final class Scan(path: String, nulls: mutable.Builder[String, Vector[String]])
      extends ujson.JsVisitor[Any, Unit]:
    def visitArray(length: Int, index: Int): ArrVisitor[Any, Unit] = new ArrVisitor[Any, Unit]:
      private var i = 0
      def subVisitor: Visitor[?, ?] =
        val v = Scan(s"$path[$i]", nulls)
        i += 1
        v
      def visitValue(v: Any, index: Int): Unit = ()
      def visitEnd(index: Int): Unit = ()

    def visitJsonableObject(length: Int, index: Int): ObjVisitor[Any, Unit] =
      new ObjVisitor[Any, Unit]:
        private val seen = mutable.HashSet.empty[String]
        private var current = ""
        def visitKey(index: Int): Visitor[?, ?] = KeyVisitor
        def visitKeyValue(v: Any): Unit =
          current = v.toString
          if !seen.add(current) then throw Found(s"$path.$current")
        def subVisitor: Visitor[?, ?] = Scan(s"$path.$current", nulls)
        def visitValue(v: Any, index: Int): Unit = ()
        def visitEnd(index: Int): Unit = ()

    def visitNull(index: Int): Unit = nulls += path
    def visitFalse(index: Int): Unit = ()
    def visitTrue(index: Int): Unit = ()
    def visitFloat64StringParts(s: CharSequence, decIndex: Int, expIndex: Int, index: Int): Unit =
      ()
    def visitString(s: CharSequence, index: Int): Unit = ()
