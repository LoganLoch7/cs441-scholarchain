package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import scala.util.Try

import scholarchain.core.id.{CodePointOrder, Hashing}

/** Comparison of the logical output of two executions (determinism checks).
  *
  * ONLY these run-specific fields are normalised; everything else, including every external and
  * source lineage ID, is compared byte for byte:
  *   1. `provenance.runId` (in every `provenance` object at any depth): must equal the execution's
  *      own run ID and is replaced by `<run>`; any other value is an error;
  *   2. `runId` at the top level of hadoop-local formats (reject, skip, oversize): same rule;
  *   3. `provenance.inputRunIds`: each element is mapped through the documented correspondence map
  *      `upstream` (run ID of this execution's upstream run -> a shared token, e.g.
  *      `<upstream-1>`); an element missing from the map is an error, so upstream lineage is never
  *      erased.
  * The manifest (`createdAt`, `runId`) and the report are not datasets and are not compared here.
  */
object LogicalOutput:
  val RunToken = "<run>"

  final case class Normalization(currentRunId: String, upstream: Map[String, String])

  def normalizeLine(line: String, n: Normalization): Either[String, String] =
    Try(ujson.read(line)).toEither.left
      .map(e => s"not JSON: ${e.getMessage}")
      .flatMap(v => normalizeValue(v, n, topLevel = true).map(ujson.write(_)))

  private def runId(v: ujson.Value, n: Normalization, where: String): Either[String, ujson.Value] =
    v.strOpt match
      case Some(s) if s == n.currentRunId => Right(ujson.Str(RunToken))
      case other => Left(s"$where is ${other.getOrElse(v.toString)}, not the execution's run ID")

  private def normalizeValue(
      v: ujson.Value,
      n: Normalization,
      topLevel: Boolean
  ): Either[String, ujson.Value] =
    v match
      case o: ujson.Obj =>
        val out = ujson.Obj()
        o.value
          .foldLeft[Either[String, Unit]](Right(())) { case (acc, (k, x)) =>
            acc.flatMap { _ =>
              val nv =
                if k == "provenance" then normalizeProvenance(x, n)
                else if topLevel && k == "runId" then runId(x, n, "runId")
                else normalizeValue(x, n, topLevel = false)
              nv.map(y => out(k) = y)
            }
          }
          .map(_ => out)
      case a: ujson.Arr =>
        a.value
          .foldLeft[Either[String, Vector[ujson.Value]]](Right(Vector.empty)) { (acc, x) =>
            acc.flatMap(xs => normalizeValue(x, n, topLevel = false).map(xs :+ _))
          }
          .map(xs => ujson.Arr.from(xs))
      case other => Right(other)

  private def normalizeProvenance(v: ujson.Value, n: Normalization): Either[String, ujson.Value] =
    v match
      case o: ujson.Obj =>
        val out = ujson.Obj()
        o.value
          .foldLeft[Either[String, Unit]](Right(())) { case (acc, (k, x)) =>
            acc.flatMap { _ =>
              val nv: Either[String, ujson.Value] = k match
                case "runId"       => runId(x, n, "provenance.runId")
                case "inputRunIds" =>
                  x.arrOpt match
                    case None      => Left("provenance.inputRunIds is not an array")
                    case Some(ids) =>
                      ids
                        .foldLeft[Either[String, Vector[ujson.Value]]](Right(Vector.empty)) {
                          (acc2, id) =>
                            acc2.flatMap { xs =>
                              id.strOpt.flatMap(n.upstream.get) match
                                case Some(token) => Right(xs :+ ujson.Str(token))
                                case None        =>
                                  Left(s"input run ID $id has no entry in the correspondence map")
                            }
                        }
                        .map(xs => ujson.Arr.from(xs))
                case _ => normalizeValue(x, n, topLevel = false)
              nv.map(y => out(k) = y)
            }
          }
          .map(_ => out)
      case _ => Left("provenance is not an object")

  /** Per part file (sorted by name), the normalised lines in file order. */
  def fileView(dir: Path, n: Normalization): Either[String, Vector[(String, Vector[String])]] =
    LocalPipeline
      .partFiles(dir)
      .foldLeft[Either[String, Vector[(String, Vector[String])]]](Right(Vector.empty)) { (acc, f) =>
        acc.flatMap { xs =>
          val ls = LocalPipeline.lines(f)
          ls.foldLeft[Either[String, Vector[String]]](Right(Vector.empty)) { (a, l) =>
            a.flatMap(v => normalizeLine(l, n).map(v :+ _))
          }.map(v => xs :+ (f.getFileName.toString -> v))
        }
      }

  /** All normalised lines of a dataset as a sorted multiset (independent of partitioning). */
  def multiset(dir: Path, n: Normalization): Either[String, Vector[String]] =
    fileView(dir, n).map(_.flatMap(_._2).sorted(using CodePointOrder.ordering))

  /** SHA-256 of the newline-joined lines. */
  def digest(lines: Vector[String]): String =
    Hashing.sha256Hex(lines.mkString("\n").getBytes(UTF_8))
