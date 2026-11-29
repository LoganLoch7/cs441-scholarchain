package scholarchain.storage.load

import java.io.{ByteArrayInputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.enums.DataScope
import scholarchain.core.id.{CodePointOrder, Hashing, RunId}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.storage.aws.Ticker

/** Where a load-exchange artifact is read from: the manifest, the listed data files and a listing
  * of everything that is present (so that an unlisted file is noticed). Read-only; an
  * implementation never writes, moves or deletes.
  */
trait ExchangeSource:
  /** A stable description for provenance (`file://...`); never read back. */
  def uri: String

  /** The bytes of `load-exchange-manifest.json`; Left above `maxBytes` or when unreadable. */
  def manifestBytes(maxBytes: Int): Either[String, Array[Byte]]

  /** The stored bytes of one file, as a stream the caller closes. */
  def open(relativePath: String): Either[String, InputStream]

  /** Relative paths (`/`-separated) of every file present other than the manifest; Left when there
    * are more than `maxEntries` or when an entry is not a regular file or a directory.
    */
  def list(maxEntries: Int): Either[String, Vector[String]]

/** An exchange directory of the local filesystem. Symbolic links are refused, never followed. */
final class LocalExchangeSource(dir: Path) extends ExchangeSource:
  private val root = dir.toAbsolutePath.normalize()

  def uri: String = root.toUri.toString

  private def resolve(relativePath: String): Either[String, Path] =
    val segments = relativePath.split("/", -1).toVector
    if relativePath.isEmpty || segments.exists(s => s.isEmpty || s == "." || s == "..") then
      Left("not a relative path of the artifact")
    else
      val p = segments.foldLeft(root)(_.resolve(_))
      // every component below the root must be a real directory / file, never a link
      val parts = Iterator.iterate(p)(_.getParent).takeWhile(x => x != null && x != root).toVector
      if !p.startsWith(root) then Left("outside the artifact directory")
      else if parts.exists(Files.isSymbolicLink) then Left("a symbolic link")
      else Right(p)

  def manifestBytes(maxBytes: Int): Either[String, Array[Byte]] =
    resolve(LoadExchangeManifest.FileName).flatMap { p =>
      try
        if !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) then Left("no manifest file")
        else if Files.size(p) > maxBytes.toLong then Left(s"manifest larger than $maxBytes bytes")
        else Right(Files.readAllBytes(p))
      catch case NonFatal(e) => Left(s"manifest unreadable (${e.getClass.getSimpleName})")
    }

  def open(relativePath: String): Either[String, InputStream] =
    resolve(relativePath).flatMap { p =>
      try
        if !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) then Left("not a regular file")
        else Right(Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS))
      catch case NonFatal(e) => Left(s"unreadable (${e.getClass.getSimpleName})")
    }

  def list(maxEntries: Int): Either[String, Vector[String]] =
    try
      val stream = Files.walk(root)
      try
        val all = stream.iterator().asScala.take(maxEntries + 2).toVector.filter(_ != root)
        if all.size > maxEntries then Left(s"more than $maxEntries entries")
        else if all.exists(Files.isSymbolicLink) then Left("the artifact holds a symbolic link")
        else if all.exists(p =>
            !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) &&
              !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
          )
        then Left("the artifact holds an entry that is neither a file nor a directory")
        else
          Right(
            all
              .filter(Files.isRegularFile(_, LinkOption.NOFOLLOW_LINKS))
              .map(p => root.relativize(p).iterator().asScala.map(_.toString).mkString("/"))
              .filter(_ != LoadExchangeManifest.FileName)
              .sorted(using CodePointOrder.ordering)
          )
      finally stream.close()
    catch case NonFatal(e) => Left(s"the artifact cannot be listed (${e.getClass.getSimpleName})")

/** One table of the exchange with its row type (the core record of its row schema version). */
final class TableRef[T](val name: String)(using val codec: RecordCodec[T]):
  def rowSchemaVersion: String = codec.schemaVersion.value
  override def toString: String = s"TableRef($name)"

/** The tables of the `storage-v1` selection the loader reads as typed rows. `mention_resolution` is
  * the source of the `MentionResolution` vertices and RESOLVES_TO edges; `mention_decision_link` is
  * read ONLY to check `matchDecisionCount` against its JOINED rows (no graph element is built from
  * it: DERIVED_FROM is an explicit gap, see [[GraphValidator]]).
  */
object ExchangeTables:
  val Windows: TableRef[WindowDefinition] = TableRef("window_definition")
  val MentionResolutions: TableRef[MentionResolution] = TableRef("mention_resolution")
  val MentionDecisionLinks: TableRef[MentionDecisionLink] = TableRef("mention_decision_link")
  val Researchers: TableRef[ResearcherNode] = TableRef("researcher_node")
  val Works: TableRef[WorkNode] = TableRef("work_node")
  val AuthorMentions: TableRef[AuthorMentionNode] = TableRef("author_mention_node")
  val Venues: TableRef[Venue] = TableRef("venue")
  val Institutions: TableRef[Institution] = TableRef("institution")
  val Topics: TableRef[Topic] = TableRef("topic")
  val Authored: TableRef[AuthoredEdge] = TableRef("authored_edge")
  val Coauthored: TableRef[CoauthoredWithEdge] = TableRef("coauthored_with")
  val CoauthorSupport: TableRef[CoauthorEdgeSupport] = TableRef("coauthor_edge_support")
  val AffiliatedWith: TableRef[GraphEdgeV2] = TableRef("affiliated_with")
  val AffiliatedWithEvidence: TableRef[GraphEdgeEvidence] = TableRef("affiliated_with_evidence")
  val HasTopic: TableRef[GraphEdgeV2] = TableRef("has_topic")
  val HasTopicEvidence: TableRef[GraphEdgeEvidence] = TableRef("has_topic_evidence")
  val Metrics: TableRef[CollaborationMetrics] = TableRef("researcher_collaboration_metrics")
  val Components: TableRef[ComponentMembership] = TableRef("component_membership")
  val CommunityMembers: TableRef[CommunityMembership] = TableRef("community_membership")
  val Bridges: TableRef[BridgeMeasure] = TableRef("bridge_measure")
  val KCores: TableRef[KCore] = TableRef("k_core")
  val Communities: TableRef[Community] = TableRef("community")
  val Paths: TableRef[PathEvidence] = TableRef("path_evidence")
  val Summaries: TableRef[SemanticSummary] = TableRef("semantic_summary")
  val Affiliations: TableRef[AuthorshipAffiliation] = TableRef("authorship_affiliation")

  val Graph: Vector[TableRef[?]] = Vector(
    Windows,
    Researchers,
    Works,
    AuthorMentions,
    Venues,
    Institutions,
    Topics,
    Authored,
    Coauthored,
    CoauthorSupport,
    AffiliatedWith,
    AffiliatedWithEvidence,
    HasTopic,
    HasTopicEvidence,
    MentionResolutions,
    MentionDecisionLinks
  )
  val MetricCache: Vector[TableRef[?]] =
    Vector(Metrics, Components, CommunityMembers, Bridges, KCores)
  val Semantic: Vector[TableRef[?]] =
    Vector(
      Summaries,
      Windows,
      CommunityMembers,
      Communities,
      Paths,
      Affiliations,
      Works,
      Institutions
    )

  /** Every table a full load decodes. */
  val Required: Vector[TableRef[?]] = (Graph ++ MetricCache ++ Semantic).distinctBy(_.name)

/** A re-readable source of typed rows. The production implementation is [[VerifiedExchange]] (rows
  * of a verified artifact only); tests of the pure graph rules use an in-memory one.
  */
trait TableRows:
  /** Hands every row of `table` to `f` with its canonical wire line, in file order; the first
    * `Left` of `f` stops the read and is returned. Right = the number of rows read.
    */
  def rows[T](table: TableRef[T])(
      f: (String, T) => Either[LoadFailure, Unit]
  ): Either[LoadFailure, Long]

/** What verification observed for one table. */
final case class TableStats(
    tableName: String,
    rowSchemaVersion: String,
    rows: Long,
    files: Int,
    storedBytes: Long,
    maxLineBytes: Int,
    logicalContentDigest: String
)

/** PROOF that an exchange artifact passed every mandatory verification step of the core contract
  * (`LoadExchange.scala`, steps 0 to 3). It can only be obtained from [[ExchangeReader.verify]], so
  * a loader that requires it cannot run on unverified rows.
  *
  * READING AFTER VERIFICATION. [[rows]] and [[fileBytes]] read a file again. They first take the
  * whole stored file into memory and compare its size and SHA-256 with the manifest entry that
  * verification accepted; only then is a single row handed out. A file that changed after
  * verification therefore yields NO row (`FILE_CHANGED_AFTER_VERIFICATION`), and the rows handed
  * out are exactly the verified ones (barring a SHA-256 collision). Memory: one stored file at a
  * time, at most `bounds.maxFileBytes`.
  */
final class VerifiedExchange private[load] (
    val verified: LoadExchangeManifest.VerifiedSource,
    val manifestBytes: Array[Byte],
    val manifestSha256: String,
    val sourceManifestBytes: Array[Byte],
    val stats: Vector[TableStats],
    val source: ExchangeSource,
    val bounds: LoadBounds
) extends TableRows:
  def manifest: LoadExchangeManifest = verified.manifest
  def converterRunId: RunId = manifest.runId
  def sourceExportRunId: RunId = manifest.sourceExportRunId
  def sourceExportManifestSha256: String = verified.sourceManifestSha256
  def scratchCandidate: Boolean = manifest.scratchCandidate
  def dataScope: DataScope = manifest.dataScope
  def tables: Vector[LoadExchangeTable] = manifest.tables
  def totalRows: Long = stats.map(_.rows).sum
  def totalStoredBytes: Long = stats.map(_.storedBytes).sum
  def totalFiles: Int = stats.map(_.files).sum

  /** The verified logical-content digest (`sha256:<hex>`) of a table. */
  def digestOf(tableName: String): Option[String] =
    manifest.table(tableName).map(_.logicalContentDigest)

  /** Left unless every table is present with the row schema version of its row type. */
  def require(needed: Vector[TableRef[?]]): Either[LoadFailure, Unit] =
    val problems = needed.flatMap { t =>
      manifest.table(t.name) match
        case None                                                => Some(s"${t.name} is missing")
        case Some(x) if x.rowSchemaVersion != t.rowSchemaVersion =>
          Some(s"${t.name} is not ${t.rowSchemaVersion}")
        case Some(_) => None
    }
    if problems.isEmpty then Right(())
    else Left(LoadFailure.refused("REQUIRED_TABLE_MISSING", problems.mkString("; ")))

  /** The stored bytes of one LISTED file, re-checked against its manifest entry. */
  def fileBytes(ref: LoadFileRef): Either[LoadFailure, Array[Byte]] =
    def changed(why: String) =
      LoadFailure.verification(
        "FILE_CHANGED_AFTER_VERIFICATION",
        s"${LoadText.shown(ref.path)}: $why"
      )
    if ref.sizeBytes > bounds.maxFileBytes then Left(LoadFailure.bounds(s"file ${ref.path}"))
    else
      source.open(ref.path).left.map(changed).flatMap { in =>
        try
          // one byte more than recorded, so that a grown file is noticed without reading it all
          val bytes = in.readNBytes((ref.sizeBytes + 1).toInt)
          if bytes.length.toLong != ref.sizeBytes then Left(changed("size differs"))
          else if Hashing.sha256Hex(bytes) != ref.sha256Hex then Left(changed("SHA-256 differs"))
          else Right(bytes)
        catch case NonFatal(e) => Left(changed(s"unreadable (${e.getClass.getSimpleName})"))
        finally in.close()
      }

  def rows[T](table: TableRef[T])(
      f: (String, T) => Either[LoadFailure, Unit]
  ): Either[LoadFailure, Long] =
    require(Vector(table)).flatMap { _ =>
      val t = manifest.table(table.name).get
      t.files.foldLeft[Either[LoadFailure, Long]](Right(0L)) { (acc, ref) =>
        acc.flatMap { done =>
          fileBytes(ref).flatMap { bytes =>
            var failure: Option[LoadFailure] = None
            val read = LoadExchangeFiles.read(
              ByteArrayInputStream(bytes),
              ref.compression,
              ExchangeReader.limits(bounds)
            ) { line =>
              val outcome = Wire
                .decode[T](line)(using table.codec)
                .left
                .map(fs => LoadFailure.verification("ROW_NOT_DECODABLE", LoadText.findings(fs)))
                .flatMap(row => f(line, row))
              outcome.left.map { e =>
                failure = Some(e)
                e.code
              }
            }
            (failure, read) match
              case (Some(e), _)      => Left(e)
              case (None, Left(why)) =>
                Left(LoadFailure.verification("FILE_NOT_READABLE", s"${ref.path}: $why"))
              case (None, Right(observed)) => Right(done + observed.lines)
          }
        }
      }
    }

  override def toString: String =
    s"VerifiedExchange(${converterRunId.value} <- ${sourceExportRunId.value}, " +
      s"${tables.size} tables, $totalRows rows)"

/** Reads and VERIFIES a load-exchange artifact (Phase 7 core contract `load-exchange-manifest-v1`).
  * Everything fails closed, and nothing is written anywhere: verification only reads.
  *
  * Order (each step is mandatory; the first failure ends the read):
  *   - the caller's EXPECTED SHA-256 of the exchange manifest must equal the SHA-256 of the bytes
  *     read (the caller names the artifact it means to load; a manifest is never trusted because it
  *     is where it was looked for);
  *   - step 0: `LoadExchangeManifest.verifyAgainstSource(manifestBytes, sourceExportManifestBytes)`
  *     binds tables, row schema versions, columns, row counts, digests, `scratchCandidate` and
  *     `dataScope` to the SOURCE export manifest (bytes the caller read from the export itself);
  *   - the bounds of [[LoadBounds]] against what the manifest declares, before a file is opened;
  *   - the listing: every listed file is present, and nothing else is present except the two
  *     documented converter side files ([[ExchangeReader.SideFiles]]), which are never read;
  *   - step 1 per file: `LoadExchangeFiles.read` (bounded sizes, strict lines) and
  *     `LoadExchangeManifest.checkFile` (size, SHA-256, line count);
  *   - step 2 per line: `LoadExchangeRows.checkLine(rowSchemaVersion, line, sourceExportRunId)`;
  *   - step 3 per table: `TableDigest` and `LoadExchangeManifest.checkTableContent`.
  *
  * Memory: verification streams; it holds one line and, per table, one 64-character hash per
  * distinct line (`TableDigest`).
  */
object ExchangeReader:
  /** Files the converter documents next to the tables (modules/spark/LOAD-EXCHANGE.md, "Output").
    * They are allowed to be present and are never read by the loader.
    */
  val SideFiles: Set[String] = Set("_manifest/run-manifest.json", "verification-summary.txt")

  def limits(b: LoadBounds): LoadExchangeFiles.Limits =
    LoadExchangeFiles.Limits(b.maxFileBytes, b.maxDecompressedFileBytes, b.maxLineBytes)

  def verify(
      source: ExchangeSource,
      sourceExportManifestBytes: Array[Byte],
      expectedManifestSha256: String,
      bounds: LoadBounds,
      ticker: Ticker
  ): Either[LoadFailure, VerifiedExchange] =
    val started = ticker.nanos()
    def deadline(where: String): Either[LoadFailure, Unit] =
      val elapsed = Ticker.elapsedMs(started, ticker.nanos())
      if elapsed > bounds.maxDurationMs then
        Left(
          LoadFailure.bounds(s"verification took $elapsed ms > ${bounds.maxDurationMs} ($where)")
        )
      else Right(())
    for
      b <- LoadBounds.check(bounds)
      _ <- Either.cond(
        Hashing.isHex64(expectedManifestSha256),
        (),
        LoadFailure.refused(
          "EXPECTED_SHA_REQUIRED",
          "the expected SHA-256 of the exchange manifest must be 64 lowercase hex characters"
        )
      )
      manifestBytes <- source
        .manifestBytes(LoadExchangeManifest.MaxManifestBytes)
        .left
        .map(e => LoadFailure.verification("MANIFEST_UNREADABLE", e))
      sha = Hashing.sha256Hex(manifestBytes)
      _ <- Either.cond(
        sha == expectedManifestSha256,
        (),
        LoadFailure.verification(
          "EXCHANGE_MANIFEST_SHA_MISMATCH",
          "the exchange manifest read is not the one the caller expects"
        )
      )
      verified <- LoadExchangeManifest
        .verifyAgainstSource(manifestBytes, sourceExportManifestBytes)
        .left
        .map(fs => LoadFailure.verification("SOURCE_BINDING_FAILED", LoadText.findings(fs)))
      m = verified.manifest
      _ <- declaredBounds(m, b)
      _ <- listing(source, m, b)
      stats <- m.tables.foldLeft[Either[LoadFailure, Vector[TableStats]]](Right(Vector.empty)) {
        (acc, t) =>
          for
            done <- acc
            _ <- deadline(t.tableName)
            s <- verifyTable(source, t, verified, b)
          yield done :+ s
      }
    yield new VerifiedExchange(
      verified,
      manifestBytes,
      sha,
      sourceExportManifestBytes.clone(),
      stats,
      source,
      b
    )

  private def declaredBounds(m: LoadExchangeManifest, b: LoadBounds): Either[LoadFailure, Unit] =
    val files = m.tables.flatMap(_.files)
    val totalRows = m.tables.map(t => BigInt(t.rowCount)).sum
    val totalBytes = files.map(f => BigInt(f.sizeBytes)).sum
    val problem =
      if files.size > b.maxFiles then Some(s"${files.size} files > ${b.maxFiles}")
      else if files.exists(_.sizeBytes > b.maxFileBytes) then
        Some(s"a file is larger than ${b.maxFileBytes} bytes")
      else
        m.tables.find(_.rowCount > b.maxRowsPerTable) match
          case Some(t) =>
            Some(s"table ${t.tableName} has ${t.rowCount} rows > ${b.maxRowsPerTable}")
          case None =>
            if totalRows > BigInt(b.maxTotalRows) then Some(s"$totalRows rows > ${b.maxTotalRows}")
            else if totalBytes > BigInt(b.maxTotalBytes) then
              Some(s"$totalBytes bytes > ${b.maxTotalBytes}")
            else None
    problem.map(LoadFailure.bounds).toLeft(())

  private def listing(
      source: ExchangeSource,
      m: LoadExchangeManifest,
      b: LoadBounds
  ): Either[LoadFailure, Unit] =
    source
      .list(b.maxFiles + SideFiles.size)
      .left
      .map(e => LoadFailure.verification("LISTING_FAILED", e))
      .flatMap { present =>
        val listed = m.tables.flatMap(_.files.map(_.path)).toSet
        val missing = (listed -- present).toVector.sorted
        val unlisted = (present.toSet -- listed -- SideFiles).toVector.sorted
        if missing.nonEmpty then
          Left(
            LoadFailure.verification(
              "LISTED_FILE_MISSING",
              s"${missing.size} listed files are absent, first ${LoadText.shown(missing.head)}"
            )
          )
        else if unlisted.nonEmpty then
          Left(
            LoadFailure.verification(
              "UNLISTED_FILE_PRESENT",
              s"${unlisted.size} files are not in the manifest, first ${LoadText.shown(unlisted.head)}"
            )
          )
        else Right(())
      }

  private def verifyTable(
      source: ExchangeSource,
      t: LoadExchangeTable,
      verified: LoadExchangeManifest.VerifiedSource,
      b: LoadBounds
  ): Either[LoadFailure, TableStats] =
    // Steps 1 to 3 go through the checks BOUND to the verified manifest (core `VerifiedSource`):
    // they cannot be run against a table, file, schema version or run that step 0 did not accept.
    val digest = LoadExchangeRows.TableDigest()
    var maxLine = 0
    def fail(code: String, ref: LoadFileRef, why: String) =
      LoadFailure.verification(code, s"${LoadText.shown(ref.path)}: $why")
    val files = t.files.foldLeft[Either[LoadFailure, Unit]](Right(())) { (acc, ref) =>
      acc.flatMap { _ =>
        source.open(ref.path).left.map(e => fail("FILE_UNREADABLE", ref, e)).flatMap { in =>
          try
            LoadExchangeFiles
              .read(in, ref.compression, limits(b)) { line =>
                verified
                  .checkLine(t.tableName, line)
                  .left
                  .map(LoadText.findings(_, 2))
                  .flatMap { _ =>
                    val size = line.getBytes(UTF_8).length
                    if size > maxLine then maxLine = size
                    digest.add(line)
                  }
              }
              .left
              .map(why => fail("FILE_CONTENT_INVALID", ref, why))
              .flatMap { observed =>
                val findings = verified.checkFile(t.tableName, ref.path, observed)
                if findings.isEmpty then Right(())
                else Left(fail("FILE_MISMATCH", ref, LoadText.findings(findings)))
              }
          finally in.close()
        }
      }
    }
    for
      _ <- files
      observed <- digest
        .result()
        .left
        .map(e => LoadFailure.verification("DIGEST_FAILED", s"${t.tableName}: $e"))
      findings = verified.checkTableContent(t.tableName, observed)
      _ <- Either.cond(
        findings.isEmpty,
        (),
        LoadFailure.verification("TABLE_CONTENT_MISMATCH", LoadText.findings(findings))
      )
    yield TableStats(
      t.tableName,
      t.rowSchemaVersion,
      observed.rows,
      t.files.size,
      t.files.map(_.sizeBytes).sum,
      maxLine,
      t.logicalContentDigest
    )
