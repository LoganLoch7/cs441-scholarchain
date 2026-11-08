package scholarchain.core.json

import scala.util.control.NonFatal

import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{ContractViolation, FindingCode, ValidationFinding}

/** Wire contract of one top-level record type: its schema version, codec and validation. */
trait RecordCodec[T]:
  def schemaVersion: SchemaVersion
  def readWriter: ScholarJson.ReadWriter[T]
  def validate(value: T): Vector[ValidationFinding]
  def requiresProvenance: Boolean

object RecordCodec:
  def apply[T](
      version: SchemaVersion,
      rw: ScholarJson.ReadWriter[T],
      check: T => Vector[ValidationFinding],
      provenanceRequired: Boolean = true
  ): RecordCodec[T] = new RecordCodec[T]:
    def schemaVersion: SchemaVersion = version
    def readWriter: ScholarJson.ReadWriter[T] = rw
    def validate(value: T): Vector[ValidationFinding] = check(value)
    def requiresProvenance: Boolean = provenanceRequired

/** Encodes and decodes one record per line (JSON Lines).
  *
  * Encoding: `schemaVersion` is written first, then the record's fields in declaration order,
  * compact (no insignificant whitespace). A record with any REJECT finding is never encoded.
  *
  * Decoding is total: it never throws, and every failure is a `Left` of REJECT findings. In order:
  * JSON parse (`UNPARSEABLE_RECORD`), duplicate keys anywhere in the line (`DUPLICATE_KEY`),
  * top-level object, `schemaVersion` equal to the reader's version (`UNSUPPORTED_SCHEMA_VERSION`),
  * `provenance` present and not null (`MISSING_PROVENANCE`), typed read (stable-ID and enum
  * violations keep their own codes), JSON `null` in any non-Option position (`NULL_VALUE`), then
  * the record's REJECT validation findings. An exception escaping validation is reported as
  * `INVARIANT_VIOLATED` instead of propagating.
  */
object Wire:
  val SchemaVersionKey = "schemaVersion"
  val ProvenanceKey = "provenance"

  def toJson[T](value: T)(using codec: RecordCodec[T]): ujson.Obj =
    val body = ScholarJson.writeJs(value)(using codec.readWriter)
    ujson.Obj.from((SchemaVersionKey -> ujson.Str(codec.schemaVersion.value)) +: body.obj.toSeq)

  def encode[T](value: T)(using codec: RecordCodec[T]): Either[Vector[ValidationFinding], String] =
    for
      _ <- noNulls(value)
      _ <- safeValidate(value, codec)
      line <-
        try Right(ujson.write(toJson(value)))
        catch case NonFatal(e) => one(FindingCode.INVARIANT_VIOLATED, "$", String.valueOf(e))
    yield line

  def decode[T](line: String)(using codec: RecordCodec[T]): Either[Vector[ValidationFinding], T] =
    for
      json <- parse(line)
      rawNulls <- rawScan(line)
      obj <- asObject(json)
      _ <- checkSchema(obj, codec.schemaVersion)
      _ <- checkProvenance(obj, codec.requiresProvenance)
      value <- readTyped(obj, codec)
      _ <- noRawNulls(rawNulls, value)
      _ <- noNulls(value)
      _ <- safeValidate(value, codec)
    yield value

  private def safeValidate[T](value: T, codec: RecordCodec[T]) =
    try noRejects(codec.validate(value))
    catch
      case NonFatal(e) =>
        one(FindingCode.INVARIANT_VIOLATED, "$", s"validation failed: ${String.valueOf(e)}")

  /** Rejects duplicate keys; returns the paths of every JSON `null` in the line. */
  private def rawScan(line: String): Either[Vector[ValidationFinding], Vector[String]] =
    try
      DuplicateKeys.scan(line) match
        case DuplicateKeys.Result(Some(path), _) =>
          one(FindingCode.DUPLICATE_KEY, path, s"duplicate key at $path")
        case DuplicateKeys.Result(None, nulls) => Right(nulls)
    catch case NonFatal(e) => one(FindingCode.UNPARSEABLE_RECORD, "$", String.valueOf(e.getMessage))

  /** Null rule (re-review R1): a JSON `null` is accepted only where the decoded record has an
    * `Option` field that read it as `None`. Everywhere else, including primitive fields (where
    * uPickle would silently read 0 / 0.0 / false) and unknown keys, it is `NULL_VALUE`. The writer
    * never emits `null`. `provenance: null` is reported earlier as `MISSING_PROVENANCE`.
    */
  private def noRawNulls(
      rawNulls: Vector[String],
      value: Any
  ): Either[Vector[ValidationFinding], Unit] =
    if rawNulls.isEmpty then Right(())
    else
      val allowed = optionNonePaths(value, "$")
      val bad = rawNulls.filterNot(allowed)
      if bad.isEmpty then Right(())
      else
        Left(
          bad.map(p =>
            ValidationFinding.of(FindingCode.NULL_VALUE, p, "null is not a valid value here")
          )
        )

  private def optionNonePaths(v: Any, path: String): Set[String] = v match
    case None         => Set(path)
    case Some(x)      => optionNonePaths(x, path)
    case m: Map[?, ?] =>
      m.iterator.flatMap((k, x) => optionNonePaths(x, s"$path.$k")).toSet
    case it: Iterable[?] =>
      it.iterator.zipWithIndex.flatMap((x, i) => optionNonePaths(x, s"$path[$i]")).toSet
    case p: Product =>
      p.productIterator
        .zip(p.productElementNames)
        .flatMap((x, n) => optionNonePaths(x, s"$path.$n"))
        .toSet
    case _ => Set.empty

  /** Paths of JSON nulls that reached non-Option positions of the decoded value. uPickle's
    * `bimap`-based and `String` readers turn JSON `null` into a Scala `null`; this walk finds every
    * such null in case-class fields, collection elements and map keys or values. `Option` fields
    * are unaffected: `null` there reads as `None`.
    */
  private def nullPaths(v: Any, path: String): Vector[String] = v match
    case null         => Vector(path)
    case None         => Vector.empty
    case Some(x)      => nullPaths(x, path)
    case m: Map[?, ?] =>
      m.toVector.flatMap((k, x) => nullPaths(k, s"$path.<key>") ++ nullPaths(x, s"$path.$k"))
    case it: Iterable[?] =>
      it.toVector.zipWithIndex.flatMap((x, i) => nullPaths(x, s"$path[$i]"))
    case p: Product =>
      p.productIterator
        .zip(p.productElementNames)
        .toVector
        .flatMap((x, n) => nullPaths(x, s"$path.$n"))
    case _ => Vector.empty

  private def noNulls(value: Any): Either[Vector[ValidationFinding], Unit] =
    val paths = nullPaths(value, "$")
    if paths.isEmpty then Right(())
    else
      Left(
        paths.map(p =>
          ValidationFinding.of(FindingCode.NULL_VALUE, p, "null is not a valid value here")
        )
      )

  private def one(code: FindingCode, field: String, detail: String) =
    Left(Vector(ValidationFinding.of(code, field, detail)))

  private def parse(line: String): Either[Vector[ValidationFinding], ujson.Value] =
    try Right(ujson.read(line))
    catch case NonFatal(e) => one(FindingCode.UNPARSEABLE_RECORD, "$", String.valueOf(e.getMessage))

  private def asObject(v: ujson.Value): Either[Vector[ValidationFinding], ujson.Obj] = v match
    case o: ujson.Obj => Right(o)
    case _ => one(FindingCode.UNPARSEABLE_RECORD, "$", "top-level value is not an object")

  private def checkSchema(
      obj: ujson.Obj,
      expected: SchemaVersion
  ): Either[Vector[ValidationFinding], Unit] =
    obj.value.get(SchemaVersionKey) match
      case Some(ujson.Str(s)) if s == expected.value => Right(())
      case Some(ujson.Str(s))                        =>
        one(
          FindingCode.UNSUPPORTED_SCHEMA_VERSION,
          SchemaVersionKey,
          s"'$s' is not supported; this reader accepts ${expected.value}"
        )
      case Some(_) =>
        one(
          FindingCode.UNSUPPORTED_SCHEMA_VERSION,
          SchemaVersionKey,
          "schemaVersion is not a string"
        )
      case None =>
        one(FindingCode.UNSUPPORTED_SCHEMA_VERSION, SchemaVersionKey, "schemaVersion is missing")

  private def checkProvenance(
      obj: ujson.Obj,
      required: Boolean
  ): Either[Vector[ValidationFinding], Unit] =
    if !required then Right(())
    else
      obj.value.get(ProvenanceKey) match
        case None | Some(ujson.Null) =>
          one(FindingCode.MISSING_PROVENANCE, ProvenanceKey, "record has no provenance")
        case Some(_) => Right(())

  private def readTyped[T](
      obj: ujson.Obj,
      codec: RecordCodec[T]
  ): Either[Vector[ValidationFinding], T] =
    try Right(ScholarJson.read[T](obj)(using codec.readWriter))
    catch
      case NonFatal(e) =>
        violationIn(e) match
          case Some(f) => Left(Vector(f))
          case None    => one(FindingCode.UNPARSEABLE_RECORD, "$", String.valueOf(e.getMessage))

  private def violationIn(t: Throwable): Option[ValidationFinding] =
    Iterator
      .iterate(t)(_.getCause)
      .takeWhile(_ != null)
      .take(32)
      .collectFirst { case v: ContractViolation => v.finding }

  private def noRejects(
      findings: Vector[ValidationFinding]
  ): Either[Vector[ValidationFinding], Unit] =
    val rejects = findings.filter(_.rejects)
    if rejects.isEmpty then Right(()) else Left(rejects)
