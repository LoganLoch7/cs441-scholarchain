package scholarchain.hadoop.dblp

import java.util.Locale

import scala.util.Try

/** Mapping of the committed dblp SPARQL results JSON (datasets/schemas/dblp.md section 2) onto
  * [[DblpRawRecord]]. The variable lists are checked exactly, so schema drift fails loudly.
  */
object DblpSparql:
  val WorkVars: Vector[String] =
    Vector("publ", "title", "doi", "year", "type", "stream", "publishedIn", "numberOfCreators")
  val AuthorshipVars: Vector[String] =
    Vector("publ", "ordinal", "signatureName", "creator", "orcid")

  val RecordIriPrefix = "https://dblp.org/rec/"

  /** `head.vars` of a SPARQL results document. */
  def vars(doc: ujson.Value): Option[Vector[String]] =
    Try(doc("head")("vars").arr.map(_.str).toVector).toOption

  /** `results.bindings` of a SPARQL results document. */
  def bindings(doc: ujson.Value): Option[Vector[ujson.Value]] =
    Try(doc("results")("bindings").arr.toVector).toOption

  /** The `value` of variable `name` in one binding, if bound to a string. */
  def value(binding: ujson.Value, name: String): Option[String] =
    for
      obj <- binding.objOpt
      v <- obj.get(name)
      vo <- v.objOpt
      s <- vo.get("value")
      str <- s.strOpt
    yield str

  /** The dblp key of a record IRI `https://dblp.org/rec/<key>`. */
  def keyOf(binding: ujson.Value): Option[String] =
    value(binding, "publ")
      .filter(_.startsWith(RecordIriPrefix))
      .map(_.drop(RecordIriPrefix.length))
      .filter(_.nonEmpty)

  /** `bibtex#Inproceedings` -> `inproceedings`. */
  def recordTypeOf(binding: ujson.Value): String =
    value(binding, "type")
      .map(t => t.substring(t.lastIndexOf('#') + 1).toLowerCase(Locale.ROOT))
      .filter(_.nonEmpty)
      .getOrElse("unknown")

  def ordinalOf(binding: ujson.Value): Option[Int] =
    value(binding, "ordinal").flatMap(_.toIntOption).filter(_ >= 1)

  def numberOfCreators(binding: ujson.Value): Option[Int] =
    value(binding, "numberOfCreators").flatMap(_.toIntOption)

  /** Builds the raw record of one work binding and its authorship bindings, already in ordinal
    * order (the caller checks ordinal continuity). A missing signature name is a `Left`.
    */
  def toRaw(work: ujson.Value, authorships: Vector[ujson.Value]): Either[String, DblpRawRecord] =
    val authors = authorships.map { b =>
      value(b, "signatureName").map(n => DblpAuthorRaw(n, value(b, "orcid"), value(b, "creator")))
    }
    if authors.exists(_.isEmpty) then Left("authorship binding without signatureName")
    else
      Right(
        DblpRawRecord(
          recordType = recordTypeOf(work),
          key = keyOf(work),
          title = value(work, "title"),
          titleCount = value(work, "title").size,
          year = value(work, "year"),
          authors = authors.flatten,
          // dblp:publishedIn is the venue of the record; the record type decides the XML field
          booktitle = value(work, "publishedIn").filter(_ => recordTypeOf(work) != "article"),
          journal = value(work, "publishedIn").filter(_ => recordTypeOf(work) == "article"),
          ee = value(work, "doi").toVector,
          streams = value(work, "stream").toVector
        )
      )
