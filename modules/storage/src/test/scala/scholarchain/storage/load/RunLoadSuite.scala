package scholarchain.storage.load

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.model.LoadExchangeManifest
import scholarchain.storage.testkit.{FakeTicker, LoadFixture, Samples, SteppingClock, TestKit}

/** The command line of the loader, over a fixture exchange written to a temporary directory. */
class RunLoadSuite extends munit.FunSuite:
  private val Revision = "0123456789abcdef0123456789abcdef01234567"

  private val temp = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scholarchain-run-load"),
    teardown = dir =>
      val all = Files.walk(dir)
      try all.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
      finally all.close()
  )

  /** Writes the fixture exchange and its source manifest below `dir`. */
  private def artifact(dir: Path): (Path, Path) =
    val exchange = dir.resolve("exchange")
    LoadFixture.exchange.files.foreach { (path, bytes) =>
      val p = path.split('/').foldLeft(exchange)(_.resolve(_))
      Files.createDirectories(p.getParent)
      Files.write(p, bytes)
    }
    Files.write(exchange.resolve(LoadExchangeManifest.FileName), LoadFixture.exchange.manifestBytes)
    val source = dir.resolve("export-manifest.json")
    Files.write(source, LoadFixture.exchange.sourceManifestBytes)
    (exchange, source)

  private def cli(args: Vector[String]): (Int, String) =
    val bytes = ByteArrayOutputStream()
    val out = PrintStream(bytes, true, UTF_8)
    val code =
      RunLoad.run(args, out, SteppingClock(TestKit.T0), FakeTicker(), () => Samples.loadRun)
    (code, bytes.toString(UTF_8))

  private def arguments(
      dir: Path,
      sha: String = LoadFixture.exchange.manifestSha256
  ): Vector[String] =
    val (exchange, source) = artifact(dir)
    Vector(
      "--exchange-dir",
      exchange.toString,
      "--source-export-manifest",
      source.toString,
      "--expect-exchange-manifest-sha256",
      sha,
      "--out",
      dir.resolve("out").toString,
      "--code-revision",
      Revision
    )

  temp.test(
    "a dry run writes the local mirror, the local state and a report that says what it is"
  ) { dir =>
    val (code, output) = cli(arguments(dir) ++ Vector("--dry-run", "--synthetic-vectors"))
    assertEquals(code, RunLoad.Ok, output)
    val lines = output.linesIterator.toVector
    assertEquals(
      lines.head,
      "*** DRY RUN: local fakes and files only; NOTHING is loaded into AWS ***"
    )
    assert(lines.contains("*** SCRATCH CANDIDATE (scratchCandidate = true): not accepted data ***"))
    assert(lines.contains("*** data scope: SYNTHETIC_FIXTURE ***"))
    assert(lines.last == "DRY RUN COMPLETED")
    val out = dir.resolve("out")
    val mirror = out.resolve("s3").resolve(RunLoad.DryRunBucket)
    val run = Samples.loadRun.value
    assert(
      Files.isRegularFile(
        mirror.resolve(s"graph/runs/$run/neptune/neptune-bulk-load-manifest.json")
      )
    )
    assert(
      Files.isRegularFile(
        mirror.resolve(s"graph/runs/$run/neptune/csv/edge-COAUTHORED_WITH-00001.csv")
      )
    )
    assert(Files.isRegularFile(mirror.resolve(s"reports/runs/$run/load-report.json")))
    assert(Files.isRegularFile(mirror.resolve(s"reports/runs/$run/run-manifest.json")))
    assert(Files.isDirectory(mirror.resolve(s"curated/runs/$run/load-exchange")))
    assert(!Files.exists(mirror.resolve("raw")) && !Files.exists(mirror.resolve("logs")))
    val summary = new String(
      Files.readAllBytes(out.resolve("local-state").resolve("dry-run-summary.txt")),
      UTF_8
    )
    assert(
      summary.startsWith(
        "*** DRY RUN: local fakes and files only; NOTHING was loaded into AWS ***\n"
      )
    )
    assert(summary.contains("SYNTHETIC-TEST-ONLY"))
    assert(summary.contains("items researcherMetrics 20"))
    val ledger = Files.readAllLines(out.resolve("local-state").resolve("run-ledger.jsonl"))
    assertEquals(ledger.size, 16)
    assert(Files.size(out.resolve("local-state").resolve("artifact-registry.jsonl")) > 0)
    // the read-only inputs are untouched
    assertEquals(
      Files.readAllBytes(dir.resolve("exchange").resolve(LoadExchangeManifest.FileName)).toVector,
      LoadFixture.exchange.manifestBytes.toVector
    )
  }

  temp.test("without --synthetic-vectors no vector is written: NOT_EMBEDDED_PHASE_8") { dir =>
    val (code, output) =
      cli(arguments(dir) ++ Vector("--dry-run", "--paper-abstract-from-work-summary", "false"))
    assertEquals(code, RunLoad.Ok, output)
    assert(
      output.contains(
        "VECTORS (NOT_EMBEDDED_PHASE_8; model NOT_EMBEDDED_PHASE_8:0; paperAbstractFromWorkSummary false)"
      )
    )
    assert(output.contains("vectors: none (no vector source; NOT_EMBEDDED_PHASE_8)"))
    assert(!output.contains("storage.load.vectors "))
  }

  temp.test(
    "--dry-run is required: without it the load is refused (exit 3) and nothing is created"
  ) { dir =>
    val (code, output) = cli(arguments(dir))
    assertEquals(code, RunLoad.Refused)
    assert(output.contains("DRY_RUN_REQUIRED"), output)
    assert(!Files.exists(dir.resolve("out")))
  }

  temp.test(
    "a wrong expected hash or a tampered file is a verification failure (exit 4), nothing written"
  ) { dir =>
    val (code, output) = cli(arguments(dir, sha = "0" * 64) :+ "--dry-run")
    assertEquals(code, RunLoad.VerificationFailed, output)
    assert(
      output.contains("EXCHANGE_MANIFEST_SHA_MISMATCH") && output.contains("nothing was written")
    )
    assert(!Files.exists(dir.resolve("out")))
    // the right hash, but one data file altered after the fixture was written
    val args = arguments(dir) :+ "--dry-run"
    val file = dir.resolve("exchange").resolve("venue").resolve("part-00000.jsonl")
    Files.write(
      file,
      new String(Files.readAllBytes(file), UTF_8)
        .replace("Sample Venue", "Simple Venue")
        .getBytes(UTF_8)
    )
    val (second, text) = cli(args)
    assertEquals(second, RunLoad.VerificationFailed, text)
    assert(!Files.exists(dir.resolve("out")))
  }

  temp.test("bounds refuse (exit 3) and never truncate; a non-empty output directory is refused") {
    dir =>
      val (code, output) = cli(arguments(dir) ++ Vector("--dry-run", "--max-rows-per-table", "3"))
      assertEquals(code, RunLoad.Refused, output)
      assert(output.contains("BOUNDS_EXCEEDED"))
      assert(!Files.exists(dir.resolve("out")))
      Files.createDirectories(dir.resolve("out").resolve("s3"))
      Files.write(dir.resolve("out").resolve("s3").resolve("stale"), Array[Byte](1))
      val (second, text) = cli(arguments(dir) :+ "--dry-run")
      assertEquals(second, RunLoad.Refused, text)
      assert(text.contains("OUTPUT_DIRECTORY"))
  }

  test("usage errors are exit 2: unknown, repeated, valueless and missing arguments, bad values") {
    def usage(args: String*) =
      val (code, output) = cli(args.toVector)
      assertEquals(code, RunLoad.Usage, output)
      assert(output.startsWith("usage error:"), output)
    usage()
    usage("--dry-run")
    usage("--frobnicate")
    usage("--dry-run", "--dry-run")
    usage("--out")
    val base = Vector(
      "--exchange-dir",
      "x",
      "--source-export-manifest",
      "y",
      "--expect-exchange-manifest-sha256",
      "0" * 64,
      "--out",
      "z",
      "--code-revision",
      Revision,
      "--dry-run"
    )
    usage((base ++ Vector("--max-rows-per-table", "0"))*)
    usage((base ++ Vector("--paper-abstract-from-work-summary", "maybe"))*)
    usage((base ++ Vector("--load-run-id", "run-1"))*)
    usage((base ++ Vector("--out", "again"))*)
  }

  test("an unreadable source manifest or exchange directory is refused or fails verification") {
    val base = Vector(
      "--exchange-dir",
      "/nonexistent/exchange",
      "--source-export-manifest",
      "/nonexistent/export-manifest.json",
      "--expect-exchange-manifest-sha256",
      "0" * 64,
      "--out",
      "/nonexistent/out",
      "--code-revision",
      Revision,
      "--dry-run"
    )
    val (code, output) = cli(base)
    assertEquals(code, RunLoad.Refused, output)
    assert(output.contains("SOURCE_MANIFEST_UNREADABLE"))
  }
