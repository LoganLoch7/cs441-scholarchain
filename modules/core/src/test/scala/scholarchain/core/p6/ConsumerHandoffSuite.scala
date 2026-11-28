package scholarchain.core.p6

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.RepairFixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.model.ConsumerHandoffManifest.{DerivedTarget, TableDeclaration}
import scholarchain.core.validation.ValidationFinding

/** Job 11 (repair-01): consumer-handoff-manifest-v1 built over a synthetic export and over the real
  * J2 export manifest; one rejection per validation rule; overlap; zero-file tables; determinism.
  */
class ConsumerHandoffSuite extends munit.FunSuite:
  import ConsumerTarget.*

  private type Findings = Vector[ValidationFinding]
  private type Manifest = ConsumerHandoffManifest

  private def all(m: Manifest): Findings =
    ConsumerHandoffManifest.validate(m) ++
      ConsumerHandoffManifest.crossCheck(m, syntheticExport, syntheticExportSha256)

  private def allJ2(m: Manifest): Findings =
    ConsumerHandoffManifest.validate(m) ++
      ConsumerHandoffManifest.crossCheck(m, j2Export, J2ManifestSha256)

  private def flags(found: Findings, field: String)(using munit.Location) =
    assert(found.exists(_.field.startsWith(field)), s"expected a finding on $field, got $found")

  private def clean(found: Findings)(using munit.Location) = assertEquals(found, Vector.empty)

  private def index(m: Manifest, name: String): Int = m.tables.indexWhere(_.tableName == name)

  private def withTable(m: Manifest, name: String)(f: HandoffTable => HandoffTable): Manifest =
    m.copy(tables = m.tables.map(t => if t.tableName == name then f(t) else t))

  private type KeyChange = HandoffForeignKey => HandoffForeignKey

  private def withKey(m: Manifest, name: String, column: String, f: KeyChange): Manifest =
    withTable(m, name)(t =>
      t.copy(foreignKeys = t.foreignKeys.map(k => if k.column == column then f(k) else k))
    )

  private def encode(m: Manifest): String =
    Wire.encode(m).fold(f => fail(f.mkString("\n")), identity)

  private val consumers = Vector(NEPTUNE, DYNAMODB, S3_VECTORS, S3_ANALYTICS)

  private lazy val j2: Map[ConsumerTarget, Manifest] =
    consumers.map(c => c -> build(j2Export, J2ManifestSha256, c)).toMap

  private lazy val synthetic: Map[ConsumerTarget, Manifest] =
    consumers.map(c => c -> build(syntheticExport, syntheticExportSha256, c)).toMap

  private val neptune = syntheticNeptune
  private val coauthored = "coauthored_with"

  // ---------------------------------------------------------------- vocabulary

  test("status vocabulary: one value each; no ready/loadable/importable/validated-for value"):
    assertEquals(HandoffStatus.values.toVector, Vector(HandoffStatus.DESCRIBED))
    assertEquals(LoadStatus.values.toVector, Vector(LoadStatus.NOT_LOADED))
    val names = Vector[Array[? <: scala.reflect.Enum]](
      HandoffStatus.values,
      LoadStatus.values,
      ForeignKeyResolution.values,
      DesignationBasis.values,
      NeptuneElement.values,
      EdgeDirection.values,
      IdentityUniqueness.values,
      RequirementBasis.values,
      RequirementAction.values,
      ConsumerFormatStatus.values,
      ConsumerVerificationStatus.values
    ).flatMap(_.toVector.map(_.toString))
    val forbidden = Vector("READY", "LOADABLE", "IMPORTABLE", "VALIDATED")
    assert(names.forall(n => !forbidden.exists(n.contains)), names)
    assertEquals(ConsumerTarget.values.toVector.size, 5, "ConsumerTarget unchanged")

  // ---------------------------------------------------------------- synthetic export

  test("synthetic: every consumer builds cleanly; memberships overlap; zero-file table accepted"):
    synthetic.values.foreach(m => clean(all(m)))
    val members = synthetic.view.mapValues(_.tables.map(_.tableName)).toMap
    assertEquals(members(NEPTUNE), Vector("researcher_node", coauthored))
    assertEquals(members(DYNAMODB), Vector("k_core"))
    assertEquals(members(S3_VECTORS), Vector("semantic_summary"))
    assertEquals(members(S3_ANALYTICS), syntheticExport.tables.map(_.tableName))
    // overlap: the NEPTUNE members are described for S3_ANALYTICS too, and both are valid
    assert(members(NEPTUNE).forall(members(S3_ANALYTICS).contains))
    val kCore = synthetic(DYNAMODB).tables.head
    assertEquals((kCore.fileCount, kCore.rowCount, kCore.partitions), (0L, 0L, Vector.empty))
    assert(kCore.emptyReason.nonEmpty)

  test("synthetic: no table is tagged OPENSEARCH, so no OPENSEARCH descriptor can be built"):
    val openSearch = ConsumerHandoffManifest.assemble(
      syntheticExport,
      syntheticExportSha256,
      "export-manifest.json",
      OPENSEARCH,
      "zstd",
      Vector.empty,
      Map.empty,
      Vector.empty,
      handoffProvenance(syntheticExport.runId)
    )
    assert(openSearch.left.exists(_.exists(_.field == "tables")), openSearch)

  test("synthetic NEPTUNE: verbatim export facts, derived keys, references, designations"):
    val e = syntheticExport.tables.find(_.tableName == coauthored).get
    val t = neptune.tables(index(neptune, coauthored))
    assertEquals(t.partitions, e.partitions)
    assertEquals(t.columns, e.columns)
    assertEquals(t.keyColumns, e.keyColumns)
    assertEquals((t.tableRoot, t.compression), (s"$coauthored/", "zstd"))
    val pathOnly = Vector(PathOnlyColumn("windowPartition", Some("windowKey")))
    assertEquals(t.partitionLayout.pathOnlyColumns, pathOnly)
    val keys = t.foreignKeys.map(f => (f.column, f.resolution, f.targetTable))
    val table = ForeignKeyResolution.TABLE
    assertEquals(
      keys,
      Vector(
        ("windowKey", table, Some("window_definition")),
        ("researcherA", table, Some("researcher_node")),
        ("researcherB", table, Some("researcher_node"))
      )
    )
    assertEquals(t.referencedTables, Vector("researcher_node", "window_definition"))
    assertEquals(t.neptune.flatMap(_.direction), Some(EdgeDirection.UNDIRECTED))
    val r = neptune.tables(index(neptune, "researcher_node"))
    assertEquals(r.referencedByTables, Vector(coauthored, "k_core", "mention_decision_link"))
    val outside = Vector("k_core", "mention_decision_link", "window_definition")
    assertEquals(neptune.referencedTables, outside)
    assertEquals(neptune.sourceExport.runRoot, s"run_id=${syntheticExport.runId.value}/")
    assertEquals(neptune.status.loadStatus, LoadStatus.NOT_LOADED)
    assert(neptune.provenance.inputRunIds.contains(syntheticExport.runId))

  test("assemble fails closed on missing, superfluous or unknown declarations"):
    def run(d: Map[String, TableDeclaration]) =
      ConsumerHandoffManifest.assemble(
        syntheticExport,
        syntheticExportSha256,
        "export-manifest.json",
        S3_ANALYTICS,
        "zstd",
        Vector(0),
        d,
        consumerRequirements(S3_ANALYTICS),
        handoffProvenance(syntheticExport.runId)
      )
    def fails(d: Map[String, TableDeclaration], field: String)(using munit.Location) =
      assert(run(d).left.exists(_.exists(_.field == field)), field)
    val ok = declarationsFor(syntheticExport, S3_ANALYTICS)
    assert(run(ok).isRight)
    val undeclared = ok.updated("semantic_summary", TableDeclaration())
    fails(undeclared, "declarations.semantic_summary.subjectId")
    val external = ok("mention_decision_link").foreignKeys("matchDecisionId")
    val superfluous = TableDeclaration(foreignKeys = Map("researcherA" -> external))
    fails(ok.updated(coauthored, superfluous), s"declarations.$coauthored.researcherA")
    fails(ok.updated("no_such_table", TableDeclaration()), "declarations")

  test("determinism: identical export bytes give identical descriptor bytes"):
    val again = build(syntheticExport, syntheticExportSha256, NEPTUNE)
    assertEquals(encode(again), encode(neptune))
    assertEquals(encode(build(j2Export, J2ManifestSha256, NEPTUNE)), encode(j2(NEPTUNE)))

  // ---------------------------------------------------------------- the real J2 export

  test("J2: the copied export manifest is byte-identical to the archive and decodes cleanly"):
    assertEquals(Hashing.sha256Hex(j2Bytes), J2ManifestSha256)
    assertEquals(ExportManifestV2.validate(j2Export), Vector.empty)
    assertEquals(j2Export.tables.size, 35)
    assertEquals(j2Export.checksumEntryCount, 33L)

  test("J2: all four descriptors validate and cross-check; memberships overlap"):
    j2.values.foreach(m => clean(allJ2(m)))
    assertEquals(j2(NEPTUNE).tables.size, 10)
    assertEquals(j2(DYNAMODB).tables.size, 5)
    assertEquals(j2(S3_VECTORS).tables.map(_.tableName), Vector("semantic_summary"))
    assertEquals(j2(S3_ANALYTICS).tables.size, 35)
    val analytics = j2(S3_ANALYTICS).tables.map(_.tableName).toSet
    for c <- Vector(NEPTUNE, DYNAMODB, S3_VECTORS) do
      assert(j2(c).tables.map(_.tableName).forall(analytics), c)
    j2.values.foreach { m =>
      assertEquals(m.status.handoffStatus, HandoffStatus.DESCRIBED)
      assertEquals(m.status.loadStatus, LoadStatus.NOT_LOADED)
      assertEquals(m.status.consumerFormatStatus, ConsumerFormatStatus.NOT_CONVERTED)
      assertEquals(m.status.verificationStatus, ConsumerVerificationStatus.UNVERIFIED)
      assertEquals(m.sourceExport.exportManifestSha256, J2ManifestSha256)
      assert(m.sourceExport.scratchCandidate)
    }

  test("J2: authored_edge.fromId POLYMORPHIC via resolution; endpoints of every edge resolve"):
    val n = j2(NEPTUNE)
    val authored = n.tables(index(n, "authored_edge"))
    val from = authored.foreignKeys.find(_.column == "fromId").get
    assertEquals(from.resolution, ForeignKeyResolution.POLYMORPHIC)
    assertEquals(from.rawTargetLabel, "Researcher|AuthorMention")
    assertEquals(from.discriminatorColumn, Some("resolution"))
    val cases = Vector(
      PolymorphicCase("RESOLVED", "researcher_node"),
      PolymorphicCase("UNRESOLVED", "author_mention_node")
    )
    assertEquals(from.cases, cases)
    val coauthor = n.tables(index(n, coauthored))
    val endpoints = coauthor.foreignKeys.filter(_.column.startsWith("researcher"))
    assertEquals(endpoints.map(_.targetTable), Vector.fill(2)(Some("researcher_node")))
    val edges = n.tables.filter(_.neptune.exists(_.element == NeptuneElement.EDGE))
    val edgeNames = Vector("authored_edge", coauthored, "affiliated_with", "has_topic")
    assertEquals(edges.map(_.tableName), edgeNames)
    val referenced = Vector(
      "coauthor_edge_support",
      "affiliated_with_evidence",
      "has_topic_evidence",
      "mention_resolution",
      "window_definition"
    )
    referenced.foreach(r => assert(n.referencedTables.contains(r), r))

  test("J2: AuthorMention AMBIGUOUS where not table-named; subjectId POLYMORPHIC; ER EXTERNAL"):
    val authorMention = ConsumerHandoffManifest.deriveTarget(j2Export, "AuthorMention")
    val candidates = Vector("author_mention_node", "mention_resolution")
    assertEquals(authorMention, DerivedTarget.Ambiguous(candidates))
    // no J2 foreign key carries the bare label (the union label is declared POLYMORPHIC instead)
    val bare = j2Export.tables.flatMap(_.keyColumns).filter(_.targetLabel == "AuthorMention")
    assert(bare.forall(_.role == KeyRole.PRIMARY_ID), bare)
    val named = ConsumerHandoffManifest.deriveTarget(j2Export, "mention_resolution")
    assertEquals(named, DerivedTarget.Table("mention_resolution"))
    val v = j2(S3_VECTORS).tables.head
    val subject = v.foreignKeys.find(_.column == "subjectId").get
    assertEquals(subject.resolution, ForeignKeyResolution.POLYMORPHIC)
    assertEquals(subject.discriminatorColumn, Some("documentType"))
    assertEquals(v.s3Vectors.map(_.vectorKeyColumn), Some("chunkId"))
    val a = j2(S3_ANALYTICS)
    def isExternal(k: HandoffForeignKey) = k.resolution == ForeignKeyResolution.EXTERNAL
    val external =
      a.tables.flatMap(t => t.foreignKeys.filter(isExternal).map(k => t.tableName -> k.column))
    val expected = Set(
      "mention_decision_link" -> "matchDecisionId",
      "affiliated_with_evidence" -> "evidenceId",
      "has_topic_evidence" -> "evidenceId",
      "authorship_affiliation" -> "workLinkId",
      "authorship_affiliation" -> "membershipId"
    )
    assertEquals(external.toSet, expected)
    val violation = a.tables(index(a, "integrity_violation")).foreignKeys.map(_.resolution)
    assertEquals(violation, Vector(ForeignKeyResolution.POLYMORPHIC))

  test("J2: zero-file tables are described with fileCount 0 and no partitions"):
    val a = j2(S3_ANALYTICS)
    for name <- Vector("capped_work", "cross_community_edge") do
      val t = a.tables(index(a, name))
      assertEquals((t.fileCount, t.rowCount, t.partitions.size), (0L, 0L, 0), name)
      assert(t.emptyReason.nonEmpty)

  test("J2: descriptor encodings round-trip, use no forbidden status words and are frozen"):
    val digests = j2.map((c, m) => c -> Hashing.sha256Hex(encode(m).getBytes(UTF_8)))
    for m <- j2.values do
      val line = encode(m)
      assertEquals(Wire.decode[ConsumerHandoffManifest](line), Right(m))
      for w <- Vector("READY", "LOADABLE", "IMPORTABLE", "VALIDATED-FOR") do
        assert(!line.contains(w), s"${m.consumer}: $w")
    assertEquals(digests, J2DescriptorDigests)

  /** SHA-256 of each canonical descriptor line built over the J2 export (frozen 2026-11-24 after
    * the semantic assertions above passed; a change here is a contract change).
    */
  private val J2DescriptorDigests: Map[ConsumerTarget, String] = Map(
    NEPTUNE -> "3a7664a89b3d48d52c0c75ba0bda3e2ec966f9be20f1f5eadfd816847297466e",
    DYNAMODB -> "8efd85902619ec8e97e5c7c109096b35316d838b16bf7b59319a2c6aa5f073f1",
    S3_VECTORS -> "8161cb416870569e71e7732b5c77f5f00a262d52479c593c01cd99a828be2898",
    S3_ANALYTICS -> "c4a7cd88ded6a7f641cde6f75e4f9dee8ce5c958f79d5415663c8e65fb123ddc"
  )

  // ---------------------------------------------------------------- rejections: source export

  test("rejects: export binding (sha, invalid export, header fields, conventions)"):
    val m = neptune
    val s = m.sourceExport
    def source(f: HandoffSourceExport => HandoffSourceExport) = all(m.copy(sourceExport = f(s)))
    val badSha = ConsumerHandoffManifest.crossCheck(m, syntheticExport, "0" * 64)
    flags(badSha, "sourceExport.exportManifestSha256")
    val invalid = syntheticExport.copy(layout = " ")
    flags(ConsumerHandoffManifest.crossCheck(m, invalid, syntheticExportSha256), "sourceExport")
    flags(source(_.copy(dataScope = DataScope.REAL_SAMPLE)), "sourceExport.dataScope")
    flags(source(_.copy(scratchCandidate = false)), "sourceExport.scratchCandidate")
    flags(source(_.copy(windows = Vector.empty)), "sourceExport.windows")
    flags(source(_.copy(checksumFiles = Vector.empty)), "sourceExport.checksumFiles")
    flags(source(_.copy(checksumEntryCount = 6)), "sourceExport.checksumEntryCount")
    flags(source(_.copy(runRoot = "run_id=x/")), "sourceExport.runRoot")
    val v1 = "export-manifest-v1"
    flags(source(_.copy(exportManifestSchemaVersion = v1)), "sourceExport.exportManifestSchema")
    val absolute = "/abs/export-manifest.json"
    flags(source(_.copy(exportManifestPath = absolute)), "sourceExport.exportManifestPath")
    flags(source(_.copy(exportManifestSha256 = "ABC")), "sourceExport.exportManifestSha256")
    val wrongHash = m.conventionsRef.map(_.copy(textHash = "sha256:" + "0" * 64))
    flags(all(m.copy(conventionsRef = wrongHash)), "conventionsRef")
    flags(all(m.copy(conventionsRef = m.conventionsRef ++ m.conventionsRef)), "conventionsRef")
    val outOfRange = Vector(HandoffConventionRef(9, m.conventionsRef.head.textHash))
    flags(all(m.copy(conventionsRef = outOfRange)), "conventionsRef")

  test("rejects: membership (missing, reordered, extra, duplicate, empty)"):
    val m = synthetic(S3_ANALYTICS)
    flags(all(m.copy(tables = m.tables.tail)), "tables")
    flags(all(m.copy(tables = m.tables.reverse)), "tables")
    flags(all(neptune.copy(tables = neptune.tables :+ m.tables.head)), "tables")
    flags(all(m.copy(tables = Vector.empty)), "tables")
    flags(all(m.copy(tables = m.tables :+ m.tables.head)), "tables")

  test("rejects: per-table export facts differ from the export"):
    val i = index(neptune, coauthored)
    def check(f: HandoffTable => HandoffTable, field: String)(using munit.Location) =
      flags(all(withTable(neptune, coauthored)(f)), s"tables[$i].$field")
    def layout(f: HandoffPartitionLayout => HandoffPartitionLayout) =
      (t: HandoffTable) => t.copy(partitionLayout = f(t.partitionLayout))
    def twoRows(t: HandoffTable) =
      t.copy(rowCount = 2, partitions = t.partitions.map(_.copy(rowCount = 2)))
    val unknownSource = Vector(PathOnlyColumn("windowPartition", Some("nope")))
    val verified = ConsumerVerificationStatus.VERIFIED
    val entry = neptune.tables(i).intendedConsumer
    val verifiedEntry = entry.copy(verificationStatus = verified, verificationRef = Some("ref"))
    val zeroDigest = "sha256:" + "0" * 64
    check(twoRows, "rowCount")
    check(_.copy(fileSetDigest = neptune.tables.head.fileSetDigest), "fileSetDigest")
    check(_.copy(logicalContentDigest = zeroDigest), "logicalContentDigest")
    check(t => t.copy(columns = t.columns.reverse), "columns")
    check(t => t.copy(keyColumns = t.keyColumns.reverse), "keyColumns")
    check(_.copy(schemaVersion = "coauthored-with-edge-v2"), "schemaVersion")
    check(_.copy(compression = "gzip"), "compression")
    check(_.copy(tableRoot = "elsewhere/"), "tableRoot")
    check(layout(_.copy(pathValueEncoding = None)), "partitionLayout")
    check(layout(_.copy(pathOnlyColumns = unknownSource)), "partitionLayout")
    check(layout(_.copy(pathOnlyColumns = Vector.empty)), "partitionLayout.pathOnlyColumns")
    check(_.copy(emptyReason = Some("not empty")), "emptyReason")
    check(_.copy(intendedConsumer = entry.copy(consumer = DYNAMODB)), "intendedConsumer")
    check(_.copy(intendedConsumer = verifiedEntry), "intendedConsumer")

  // ---------------------------------------------------------------- rejections: keys, references

  test("rejects: foreign-key resolutions that disagree with the derivation or are malformed"):
    val i = index(neptune, coauthored)
    val f = s"tables[$i]"
    def key(g: KeyChange) = all(withKey(neptune, coauthored, "researcherA", g))
    val window = Some("window_definition")
    val declared = DesignationBasis.DECLARED_BY_TABLE_SPEC
    def asExternal(k: HandoffForeignKey) =
      k.copy(resolution = ForeignKeyResolution.EXTERNAL, targetTable = None, basis = declared)
    flags(key(_.copy(targetTable = window)), s"$f.foreignKeys[1]")
    flags(key(_.copy(targetTable = window)), s"$f.neptune.fromColumn")
    flags(key(asExternal), s"$f.foreignKeys[1]")
    flags(key(asExternal), s"$f.neptune.fromColumn")
    flags(key(_.copy(basis = declared)), s"$f.foreignKeys[1].basis")
    flags(key(_.copy(targetTable = None)), s"$f.foreignKeys[1].targetTable")
    flags(key(_.copy(candidateTables = Vector("a", "b"))), s"$f.foreignKeys[1].candidateTables")
    val dropped = withTable(neptune, coauthored)(t => t.copy(foreignKeys = t.foreignKeys.tail))
    flags(all(dropped), s"$f.foreignKeys")
    val wrongReverse = withTable(neptune, coauthored)(_.copy(referencedByTables = Vector("k_core")))
    flags(all(wrongReverse), s"$f.referencedByTables")
    flags(all(neptune.copy(referencedTables = Vector("window_definition"))), "referencedTables")

  test("rejects: AMBIGUOUS, POLYMORPHIC and case targets"):
    val a = j2(S3_ANALYTICS)
    val f = s"tables[${index(a, "authored_edge")}].foreignKeys[0]"
    def from(g: KeyChange) = allJ2(withKey(a, "authored_edge", "fromId", g))
    def ambiguous(k: HandoffForeignKey) = k.copy(
      resolution = ForeignKeyResolution.AMBIGUOUS,
      candidateTables = Vector("author_mention_node", "mention_resolution"),
      discriminatorColumn = None,
      cases = Vector.empty,
      basis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS
    )
    flags(from(k => k.copy(cases = k.cases :+ PolymorphicCase("X", "no_such_table"))), f)
    flags(from(_.copy(cases = Vector.empty)), s"$f.cases")
    flags(from(_.copy(discriminatorColumn = Some("nope"))), s"$f.discriminatorColumn")
    flags(from(_.copy(discriminatorColumn = Some("identityStatus"))), s"$f.discriminatorColumn")
    flags(from(k => k.copy(cases = k.cases ++ k.cases)), s"$f.cases")
    flags(from(ambiguous), f)

  test("rejects: NEPTUNE edge endpoints that do not resolve to VERTEX members"):
    val n = j2(NEPTUNE)
    val f = s"tables[${index(n, "authored_edge")}].neptune.fromColumn"
    def from(g: KeyChange) = allJ2(withKey(n, "authored_edge", "fromId", g))
    def toMentions(c: PolymorphicCase) = c.copy(targetTable = "mention_resolution")
    def asEdge(d: NeptuneDesignation) = d.copy(
      element = NeptuneElement.EDGE,
      fromColumn = Some("researcherId"),
      toColumn = Some("displayName"),
      direction = Some(EdgeDirection.DIRECTED)
    )
    flags(from(_.copy(discriminatorColumn = None, cases = Vector.empty)), f)
    flags(from(k => k.copy(cases = k.cases.map(toMentions))), f)
    val noVertex = withTable(n, "researcher_node")(t => t.copy(neptune = t.neptune.map(asEdge)))
    flags(allJ2(noVertex), s"tables[${index(n, coauthored)}].neptune.fromColumn")

  // ---------------------------------------------------------------- rejections: designations

  test("rejects: NEPTUNE designations"):
    val f = s"tables[${index(neptune, coauthored)}].neptune"
    def nep(g: NeptuneDesignation => NeptuneDesignation) =
      all(withTable(neptune, coauthored)(t => t.copy(neptune = t.neptune.map(g))))
    val dyn = DynamoDbDesignation(
      Vector("edgeId"),
      IdentityUniqueness.NOT_ASSERTED,
      None,
      DesignationBasis.DERIVED_FROM_KEY_COLUMNS,
      DesignationBasis.OPEN_PHASE7
    )
    flags(nep(_.copy(idColumn = "nope")), s"$f.idColumn")
    flags(nep(_.copy(idColumn = "supportRef")), s"$f.idColumn")
    flags(nep(_.copy(sourceLabel = "Edge")), s"$f.sourceLabel")
    flags(nep(_.copy(idBasis = DesignationBasis.DECLARED_BY_TABLE_SPEC)), s"$f.idBasis")
    flags(nep(_.copy(elementBasis = DesignationBasis.OPEN_PHASE7)), s"$f.elementBasis")
    val mapping = DesignationBasis.DECLARED_BY_TABLE_SPEC
    flags(nep(_.copy(labelAndPropertyMapping = mapping)), s"$f.labelAndPropertyMapping")
    flags(nep(_.copy(direction = None)), f)
    flags(nep(_.copy(toColumn = Some("researcherA"))), f)
    flags(nep(_.copy(fromColumn = Some("supportRef"))), s"$f.fromColumn")
    flags(nep(_.copy(element = NeptuneElement.VERTEX)), f)
    flags(all(withTable(neptune, coauthored)(_.copy(neptune = None))), f)
    val wrongConsumer = withTable(neptune, coauthored)(_.copy(dynamoDb = Some(dyn)))
    flags(all(wrongConsumer), s"tables[${index(neptune, coauthored)}].dynamoDb")

  test("rejects: DYNAMODB designations (identity columns only; no key schema)"):
    val d = j2(DYNAMODB)
    val name = d.tables.head.tableName
    val f = "tables[0].dynamoDb"
    def dyn(g: DynamoDbDesignation => DynamoDbDesignation) =
      allJ2(withTable(d, name)(t => t.copy(dynamoDb = t.dynamoDb.map(g))))
    val checked = IdentityUniqueness.CHECKED_IN_RUN
    flags(dyn(_.copy(candidateIdentityColumns = Vector.empty)), s"$f.candidateIdentityColumns")
    val notKey = Vector("researcherId", "graphCompleteness")
    flags(dyn(_.copy(candidateIdentityColumns = notKey)), s"$f.candidateIdentityColumns")
    val notString = Vector("researcherId", "publicationCount")
    flags(dyn(_.copy(candidateIdentityColumns = notString)), s"$f.candidateIdentityColumns")
    flags(dyn(_.copy(uniqueness = checked)), s"$f.uniquenessCheckRef")
    clean(dyn(_.copy(uniqueness = checked, uniquenessCheckRef = Some("stage-count:x"))))
    flags(dyn(_.copy(keySchema = DesignationBasis.DECLARED_BY_TABLE_SPEC)), s"$f.keySchema")
    flags(dyn(_.copy(identityBasis = DesignationBasis.OPEN_PHASE7)), s"$f.identityBasis")

  test("rejects: S3_VECTORS designations and the Phase 8 requirement"):
    val v = j2(S3_VECTORS)
    val f = "tables[0].s3Vectors"
    def vec(g: S3VectorsDesignation => S3VectorsDesignation) =
      allJ2(withTable(v, "semantic_summary")(t => t.copy(s3Vectors = t.s3Vectors.map(g))))
    val meta = s"$f.candidateMetadataColumns"
    flags(vec(_.copy(vectorKeyColumn = "textHash")), f)
    flags(vec(_.copy(textColumn = "missing")), s"$f.textColumn")
    flags(vec(_.copy(subjectColumn = "documentType")), s"$f.subjectColumn")
    flags(vec(_.copy(candidateMetadataColumns = Vector("provenance.nope"))), meta)
    flags(vec(_.copy(candidateMetadataColumns = Vector("dataScope", "dataScope"))), meta)
    flags(vec(_.copy(embedding = DesignationBasis.OPEN_PHASE7)), s"$f.embedding")
    flags(vec(_.copy(contentBasis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS)), s"$f.contentBasis")
    val noPhase8 = v.copy(remainingRequirements = v.remainingRequirements.filter(_.phase != 8))
    flags(allJ2(noPhase8), "remainingRequirements")
    val columns = v.tables.head.columns
    val runId = ConsumerHandoffManifest.resolveColumnPath(columns, "provenance.runId")
    assertEquals(runId, Some((false, "STRING")))
    val snapshot = ConsumerHandoffManifest.resolveColumnPath(columns, "provenance.snapshot")
    assertEquals(snapshot, Some((true, "STRING")))

  // ---------------------------------------------------------------- rejections: requirements

  test("rejects: missing or malformed remaining requirements"):
    val f = s"tables[${index(neptune, coauthored)}].remainingRequirements"
    type Requirements = Vector[HandoffRequirement]
    def reqs(g: Requirements => Requirements) =
      val table = (t: HandoffTable) => t.copy(remainingRequirements = g(t.remainingRequirements))
      all(withTable(neptune, coauthored)(table))
    def change(id: String)(g: HandoffRequirement => HandoffRequirement) =
      reqs(_.map(r => if r.id == id then g(r) else r))
    flags(reqs(_.filterNot(_.id == "DEV1")), f)
    flags(reqs(_.filterNot(_.id == "N5")), f)
    flags(reqs(_.filterNot(_.id == "PATH1")), f)
    flags(change("DEV1")(_.copy(basis = RequirementBasis.OPEN_DESIGN_DECISION)), f)
    flags(change("PATH1")(_.copy(columns = Vector("windowKey"))), f)
    flags(reqs(_.map(_.copy(text = "the table is READY"))), f)
    flags(reqs(_.map(_.copy(phase = 6))), f)
    flags(reqs(_.map(_.copy(id = "n-1"))), f)
    flags(reqs(r => r ++ r), f)
    flags(reqs(_.map(_.copy(columns = Vector("nope")))), f)
    val action = RequirementAction.FLATTEN_OR_DROP_COLUMNS
    def columnAction(r: HandoffRequirement) = r.copy(action = action, columns = Vector("x"))
    val withColumns = neptune.remainingRequirements.map(columnAction)
    flags(all(neptune.copy(remainingRequirements = withColumns)), "remainingRequirements")
    val bare = neptune.copy(
      remainingRequirements = Vector.empty,
      tables = neptune.tables.map(_.copy(remainingRequirements = Vector.empty))
    )
    flags(all(bare), "remainingRequirements")
    flags(all(bare), "tables[0].remainingRequirements")
    // S3_ANALYTICS needs no requirement
    clean(all(synthetic(S3_ANALYTICS).copy(remainingRequirements = Vector.empty)))

  // ---------------------------------------------------------------- rejections: status, provenance

  test("rejects: status values and provenance"):
    val st = neptune.status
    def status(s: HandoffStatusBlock) = all(neptune.copy(status = s))
    val converted = st.copy(consumerFormatStatus = ConsumerFormatStatus.CONVERTED)
    val verified = ConsumerVerificationStatus.VERIFIED
    flags(status(converted), "status.consumerFormatStatus")
    flags(status(st.copy(verificationRef = Some("ref"))), "status.verificationRef")
    val verifiedScratch = st.copy(verificationStatus = verified, verificationRef = Some("ref"))
    flags(status(verifiedScratch), "status.verificationStatus")
    val p = neptune.provenance
    flags(all(neptune.copy(provenance = p.copy(inputRunIds = Vector(handoffRunId)))), "provenance")
    flags(all(neptune.copy(provenance = p.copy(runId = syntheticExport.runId))), "provenance")

  // ---------------------------------------------------------------- repair-01 review findings

  private def says(found: Findings, field: String, text: String)(using munit.Location) =
    assert(found.exists(f => f.field == field && f.detail.contains(text)), s"$field: $found")

  /** The most favourable case the earlier rules accepted: every member SERVICE_NATIVE_LOAD, the
    * export not a scratch candidate.
    */
  private val nativeNonScratch: Manifest = neptune.copy(
    sourceExport = neptune.sourceExport.copy(scratchCandidate = false),
    tables = neptune.tables.map(_.copy(outputKind = OutputKind.SERVICE_NATIVE_LOAD))
  )

  test("v1 refuses CONVERTED outright, even when every member is SERVICE_NATIVE_LOAD"):
    clean(ConsumerHandoffManifest.validate(nativeNonScratch))
    val converted = ConsumerFormatStatus.CONVERTED
    val st = nativeNonScratch.status.copy(consumerFormatStatus = converted)
    val found = ConsumerHandoffManifest.validate(nativeNonScratch.copy(status = st))
    says(found, "status.consumerFormatStatus", "always NOT_CONVERTED")
    def convert(t: HandoffTable) =
      t.copy(intendedConsumer = t.intendedConsumer.copy(consumerFormatStatus = converted))
    val convertedMember = nativeNonScratch.copy(tables = nativeNonScratch.tables.map(convert))
    val memberFound = ConsumerHandoffManifest.validate(convertedMember)
    says(memberFound, "tables[0].intendedConsumer", "NOT_CONVERTED")

  test("v1 refuses VERIFIED outright, even non-scratch, referenced and with VERIFIED members"):
    val verified = ConsumerVerificationStatus.VERIFIED
    val ref = Some("verification:phase7-run")
    def verify(t: HandoffTable) =
      val ic = t.intendedConsumer.copy(verificationStatus = verified, verificationRef = ref)
      t.copy(intendedConsumer = ic)
    val members = nativeNonScratch.tables.map(verify)
    val st = nativeNonScratch.status.copy(verificationStatus = verified, verificationRef = ref)
    val both = nativeNonScratch.copy(status = st, tables = members)
    val found = ConsumerHandoffManifest.validate(both)
    says(found, "status.verificationStatus", "always UNVERIFIED")
    says(found, "status.verificationRef", "no verification reference")
    members.indices.foreach { i =>
      says(found, s"tables[$i].intendedConsumer", "UNVERIFIED")
      says(found, s"tables[$i].intendedConsumer", "no verificationRef")
    }
    // status alone, members untouched
    val statusOnly = ConsumerHandoffManifest.validate(nativeNonScratch.copy(status = st))
    says(statusOnly, "status.verificationStatus", "always UNVERIFIED")
    // a reference alone (UNVERIFIED) is refused too
    val refOnly = nativeNonScratch.status.copy(verificationRef = ref)
    val refFound = ConsumerHandoffManifest.validate(nativeNonScratch.copy(status = refOnly))
    says(refFound, "status.verificationRef", "no verification reference")
    // and the codec refuses such a descriptor on decode
    val line = encode(nativeNonScratch).replace("\"UNVERIFIED\"", "\"VERIFIED\"")
    assert(Wire.decode[ConsumerHandoffManifest](line).isLeft)

  test("forbidden status words: case-insensitive, compounds included, plain words unaffected"):
    val forbidden = Vector(
      "READY",
      "Ready",
      "ready",
      "the table is ready.",
      "LOAD-READY",
      "load-ready",
      "load_ready",
      "LoadReady",
      "load ready",
      "ready-to-load",
      "READY_FOR_NEPTUNE",
      "Loadable",
      "IMPORTABLE",
      "VALIDATED-FOR-NEPTUNE",
      "validated_for dynamodb",
      "Validated for S3"
    )
    forbidden.foreach(w => assert(ConsumerHandoffManifest.forbiddenStatusWord(w).nonEmpty, w))
    val allowed = Vector(
      "already exported",
      "no load readiness is claimed",
      "downloadable later",
      "unvalidated",
      "Phase 7 must flatten or drop these columns"
    )
    allowed.foreach(w => assertEquals(ConsumerHandoffManifest.forbiddenStatusWord(w), None, w))

  test("forbidden status words are refused in every free-text field"):
    def v(m: Manifest) = ConsumerHandoffManifest.validate(m)
    val word = "load-readiness"
    val i = index(neptune, coauthored)
    // table requirement text, any case
    for text <- Vector("Ready for Phase 7", "LOAD-READY", "loadable once flattened") do
      val m = withTable(neptune, coauthored)(t =>
        t.copy(remainingRequirements = t.remainingRequirements.map(_.copy(text = text)))
      )
      says(v(m), s"tables[$i].remainingRequirements[0].text", word)
    // consumer-wide requirement text
    val wide = neptune.remainingRequirements.map(_.copy(text = "Importable after Phase 7"))
    says(v(neptune.copy(remainingRequirements = wide)), "remainingRequirements[0].text", word)
    // emptyReason (copied from the export)
    val d = synthetic(DYNAMODB)
    val readyEmpty = withTable(d, "k_core")(_.copy(emptyReason = Some("empty but Ready")))
    says(v(readyEmpty), "tables[0].emptyReason", word)
    // a column type hint (copied from the export)
    val hinted = withTable(neptune, coauthored)(t =>
      t.copy(columns = t.columns.map(c => c.copy(typeHint = Some("validated-for-neptune"))))
    )
    val firstColumn = neptune.tables(i).columns.head.name
    says(v(hinted), s"tables[$i].columns.$firstColumn.typeHint", word)
    // a designation's free-text reference
    val j = j2(DYNAMODB)
    val readyRef = Some("stage-count:READY")
    def check(d: DynamoDbDesignation) =
      d.copy(uniqueness = IdentityUniqueness.CHECKED_IN_RUN, uniquenessCheckRef = readyRef)
    val name = j.tables.head.tableName
    val checked = withTable(j, name)(t => t.copy(dynamoDb = t.dynamoDb.map(check)))
    says(v(checked), "tables[0].dynamoDb.uniquenessCheckRef", word)
