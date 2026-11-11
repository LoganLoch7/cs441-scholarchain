package scholarchain.entityresolution.review

import java.nio.file.{Files, Path, Paths, StandardOpenOption}

import scala.jdk.CollectionConverters.*

/** Entry point: `BuildReviewQueue <runDir> <runDir> <outDir>`. Reads one source run and one
  * blocking run, verifies everything (fail closed), and writes the immutable queue: `outDir` must
  * not exist or be empty; files are created new (never overwritten) and made read-only.
  */
object BuildReviewQueue:
  final class QueueBuildFailed(message: String) extends RuntimeException(message)

  def write(outDir: Path, out: QueueOutput): Either[String, Vector[Path]] =
    writeFiles(outDir, out.files)

  /** Create-only writing of relative files below `outDir` (which must not exist or be empty). Every
    * file is created new (never overwritten) and made read-only; a name may not escape `outDir`.
    */
  def writeFiles(outDir: Path, files: Vector[(String, Array[Byte])]): Either[String, Vector[Path]] =
    def isEmptyDir: Boolean =
      val stream = Files.list(outDir)
      try !stream.iterator().asScala.hasNext
      finally stream.close()
    val root = outDir.toAbsolutePath.normalize
    val names = files.map(_._1)
    val escaping = names.filterNot(n => root.resolve(n).normalize.startsWith(root))
    val ready =
      if escaping.nonEmpty then Left(s"output names escape $outDir: ${escaping.mkString(", ")}")
      else if names.distinct.size != names.size then Left("duplicate output names")
      else if !Files.exists(outDir) then
        Files.createDirectories(outDir)
        Right(())
      else if !Files.isDirectory(outDir) then Left(s"$outDir exists and is not a directory")
      else if !isEmptyDir then
        Left(s"$outDir is not empty; outputs are immutable and never rewritten")
      else Right(())
    ready.map { _ =>
      files.map { (name, bytes) =>
        val p = outDir.resolve(name)
        Option(p.getParent).foreach(Files.createDirectories(_))
        Files.write(p, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        p.toFile.setWritable(false, false)
        p
      }
    }

  def run(args: Vector[String]): Either[Vector[String], (QueueOutput, Vector[Path])] =
    if args.size < 3 then Left(Vector("usage: BuildReviewQueue <runDir> <runDir> <outDir>"))
    else
      val runs = args.init.map(Paths.get(_))
      val outDir = Paths.get(args.last)
      for
        inputs <- ReviewInputs.load(runs)
        out <- QueueBuilder.build(inputs)
        paths <- write(outDir, out).left.map(Vector(_))
      yield (out, paths)

  def main(args: Array[String]): Unit =
    run(args.toVector) match
      case Left(errors) =>
        errors.foreach(e => Console.err.println(s"REJECTED: $e"))
        throw QueueBuildFailed(s"review queue not built: ${errors.size} finding(s)")
      case Right((out, paths)) =>
        val m = out.manifest
        println(
          s"queue ${m.queueVersion}: ${m.outputs.map(o => s"${o.name}=${o.records}").mkString(", ")}"
        )
        println(s"verified blocks=${m.verifiedBlocks} members=${m.verifiedMembers}")
        m.strata.foreach(s =>
          println(
            s"stratum ${s.entityKind} ${s.stratum} ${s.split}: available=${s.available} " +
              s"cap=${s.cap.fold("all")(_.toString)} selected=${s.selected}"
          )
        )
        m.universe.foreach(u =>
          println(
            s"universe ${u.entityKind} ${u.generatedBy}: eligible=${u.eligible} " +
              s"crossSplitExcluded=${u.crossSplitExcluded}"
          )
        )
        m.cells.foreach(c =>
          println(s"cell ${c.entityKind} ${c.stratum} ${c.split} ${c.generatedBy}: ${c.pairs}")
        )
        m.units.foreach(u =>
          println(s"unit ${u.unitId} ${u.split} refs=${u.refs} nodes=${u.nodes}")
        )
        m.notes.foreach(n => println(s"note: $n"))
        m.outputs.foreach(o => println(s"output ${o.name} sha256=${o.sha256}"))
        paths.foreach(p => println(s"wrote $p"))
