package scholarchain.core.p6

import java.util.{Base64, HexFormat}

import scholarchain.core.ScaleFixtures.*
import scholarchain.core.enums.{ChecksumComputation, ConsumerVerificationStatus}
import scholarchain.core.enums.{NativeChecksumAlgorithm, NativeChecksumSource, NativeChecksumType}
import scholarchain.core.id.FileSetSha256
import scholarchain.core.id.FileSetSha256.Entry
import scholarchain.core.json.Wire
import scholarchain.core.model.{ExportManifestV2, FileChecksum, NativeChecksum}
import scholarchain.core.provenance.{DatasetInputChecksum, RunManifest}
import scholarchain.core.validation.FindingCode

/** export-manifest-v2, file-checksum-v1, file-set-sha256-v1 and the native cross-check
  * (SPEC-P6-SCALE-V2 section 4). Vectors from the independent Python reference (Appendix A).
  */
class ExportManifestV2Suite extends munit.FunSuite:
  private val e1 = Entry("t/part-00000.zstd.parquet", 0, emptySha)
  private val e2 = Entry("t/part-00001.zstd.parquet", 3, abcSha)

  private def fs(es: Entry*): String = FileSetSha256.of(es.toVector).fold(e => fail(e), identity)

  test("file-set-sha256-v1 golden vectors"):
    assertEquals(
      fs(),
      "file-set-sha256-v1:49f271f67745d02b2ba766e0f5dfaa1275765177e4d80c4d49f26f4bfa630fcc"
    )
    assertEquals(
      fs(e1),
      "file-set-sha256-v1:d16f04f73e1d08f990bb7b59e154a61b2a14f46f32231eba8baaaf8b3897906c"
    )
    assertEquals(
      fs(e1, e2),
      "file-set-sha256-v1:45950bf6117985f5459e700c08e24623b370ea6dcd5675abe4488812599f0984"
    )
    assertEquals(fs(e2, e1), fs(e1, e2), "order independent")

  test("file-set digest is tamper sensitive and rejects duplicate paths and bad entries"):
    val base = fs(e1, e2)
    assertNotEquals(fs(e1, e2.copy(sha256 = "ca" + abcSha.drop(2))), base)
    assertNotEquals(fs(e1, e2.copy(sizeBytes = 4)), base)
    assertNotEquals(fs(e1, e2.copy(path = "t/part-00002.zstd.parquet")), base)
    assert(FileSetSha256.of(Vector(e1, e1.copy(sha256 = abcSha))).isLeft, "duplicate path")
    Vector("/abs", "a/../b", "a//b", "a/./b", "", "a\u0000b", "a\ud800b", "a/").foreach { p =>
      assert(FileSetSha256.of(Vector(e1.copy(path = p))).isLeft, p)
    }
    assert(FileSetSha256.of(Vector(e1.copy(sizeBytes = -1))).isLeft)
    assert(FileSetSha256.of(Vector(e1.copy(sha256 = emptySha.toUpperCase))).isLeft)

  test("the checksum side dataset may be split arbitrarily: the set digest is unchanged"):
    val entries = (0 until 50).map(i => Entry(f"t/part-$i%05d.parquet", i.toLong, abcSha)).toVector
    val whole = FileSetSha256.of(entries)
    val (x, y) = entries.partition(_.sizeBytes % 3 == 0)
    assertEquals(FileSetSha256.of(y ++ x), whole)

  private def fileOk(f: FileChecksum) = FileChecksum.validate(f).isEmpty

  test("file sha256 grammar rejects every ETag form"):
    Vector(
      "d41d8cd98f00b204e9800998ecf8427e",
      "\"" + abcSha + "\"",
      "d41d8cd98f00b204e9800998ecf8427e-3",
      abcSha + "-3",
      abcSha.toUpperCase,
      abcSha.drop(1),
      abcSha + "0",
      Base64.getEncoder.encodeToString(HexFormat.of().parseHex(abcSha))
    ).foreach(s => assert(!fileOk(fileChecksum.copy(sha256 = s)), s))
    assert(fileOk(fileChecksum))

  test("file path, size, driver bound and self-reference rules"):
    assert(!fileOk(fileChecksum.copy(path = "/coauthored_with_edge/x.parquet")))
    assert(!fileOk(fileChecksum.copy(path = "a/../b")))
    assert(!fileOk(fileChecksum.copy(path = "_checksums/part-00000.jsonl")))
    assert(!fileOk(fileChecksum.copy(sizeBytes = -1)))
    assert(!fileOk(fileChecksum.copy(rowCount = -1)))
    assert(!fileOk(fileChecksum.copy(tableName = "Bad-Name")))
    val driver = fileChecksum.copy(computedBy = ChecksumComputation.DRIVER_BOUNDED)
    assert(fileOk(driver.copy(sizeBytes = 16777216)))
    assert(!fileOk(driver.copy(sizeBytes = 16777217)))
    assert(fileOk(fileChecksum.copy(sizeBytes = 16777217)))

  private def native(alg: NativeChecksumAlgorithm, bytes: Array[Byte]) = NativeChecksum(
    alg,
    NativeChecksumType.FULL_OBJECT,
    Base64.getEncoder.encodeToString(bytes),
    None,
    NativeChecksumSource.S3_HEAD_OBJECT,
    None
  )

  test("native cross-check: decoded length per algorithm, partCount iff COMPOSITE"):
    Vector(
      NativeChecksumAlgorithm.CRC64NVME -> 8,
      NativeChecksumAlgorithm.CRC32 -> 4,
      NativeChecksumAlgorithm.CRC32C -> 4,
      NativeChecksumAlgorithm.SHA1 -> 20
    ).foreach { (alg, n) =>
      assert(
        fileOk(fileChecksum.copy(nativeCrossCheck = Some(native(alg, Array.fill(n)(1.toByte)))))
      )
      assert(
        !fileOk(
          fileChecksum.copy(nativeCrossCheck = Some(native(alg, Array.fill(n + 1)(1.toByte))))
        )
      )
    }
    val composite = native(NativeChecksumAlgorithm.CRC32C, Array.fill(4)(1.toByte))
      .copy(checksumType = NativeChecksumType.COMPOSITE)
    assert(!fileOk(fileChecksum.copy(nativeCrossCheck = Some(composite))))
    assert(fileOk(fileChecksum.copy(nativeCrossCheck = Some(composite.copy(partCount = Some(3))))))
    assert(!fileOk(fileChecksum.copy(nativeCrossCheck = Some(composite.copy(partCount = Some(0))))))
    assert(
      !fileOk(fileChecksum.copy(nativeCrossCheck = Some(crcCrossCheck.copy(partCount = Some(1)))))
    )
    assert(
      !fileOk(fileChecksum.copy(nativeCrossCheck = Some(crcCrossCheck.copy(valueBase64 = "!!"))))
    )
    assert(
      !fileOk(fileChecksum.copy(nativeCrossCheck = Some(crcCrossCheck.copy(valueBase64 = ""))))
    )

  test(
    "a SHA256 FULL_OBJECT cross-check must equal the read-back SHA-256; COMPOSITE is not compared"
  ):
    val same = native(NativeChecksumAlgorithm.SHA256, HexFormat.of().parseHex(abcSha))
    assert(fileOk(fileChecksum.copy(nativeCrossCheck = Some(same))))
    val other = native(NativeChecksumAlgorithm.SHA256, HexFormat.of().parseHex(emptySha))
    assert(!fileOk(fileChecksum.copy(nativeCrossCheck = Some(other))))
    val composite = other.copy(checksumType = NativeChecksumType.COMPOSITE, partCount = Some(2))
    assert(fileOk(fileChecksum.copy(nativeCrossCheck = Some(composite))))

  test("MD5 and ETag are not native checksum algorithms (UNKNOWN_ENUM_VALUE)"):
    Vector("MD5", "ETAG").foreach { alg =>
      val obj = ujson.read(golden("file-checksum-v1")).obj
      obj("nativeCrossCheck").obj("algorithm") = ujson.Str(alg)
      assertEquals(
        Wire.decode[FileChecksum](ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.UNKNOWN_ENUM_VALUE)),
        alg
      )
    }

  test("the fixture manifest is valid and its digests are consistent with the checksum row"):
    assertEquals(ExportManifestV2.validate(manifestV2), Vector.empty)
    assertEquals(fileSet1, fs(FileChecksum.entry(fileChecksum)))

  private def manifestFields(m: ExportManifestV2): Set[String] =
    ExportManifestV2.validate(m).map(_.field).toSet

  test("manifest count-sum rules"):
    val t = exportTableV2
    assert(
      manifestFields(manifestV2.copy(tables = Vector(t.copy(fileCount = 2), topicTableV2)))(
        "tables[0].fileCount"
      )
    )
    assert(
      manifestFields(manifestV2.copy(tables = Vector(t.copy(rowCount = 8), topicTableV2)))(
        "tables[0].rowCount"
      )
    )
    assert(manifestFields(manifestV2.copy(checksumEntryCount = 2))("checksumEntryCount"))
    val moreEntries = manifestV2.copy(checksumFiles = Vector(checksumFile.copy(entryCount = 2)))
    assert(manifestFields(moreEntries)("checksumEntryCount"))
    val badPartition =
      t.copy(partitions = t.partitions.map(_.copy(fileSetDigest = "sha256:" + "a" * 64)))
    assert(
      manifestFields(manifestV2.copy(tables = Vector(badPartition, topicTableV2)))(
        "tables[0].partitions[0].fileSetDigest"
      )
    )

  test("checksum files: prefix, distinct paths, bound, hex and driver bound"):
    def bad(c: scholarchain.core.model.ChecksumFileRef) =
      manifestFields(manifestV2.copy(checksumFiles = Vector(c)))
        .exists(_.startsWith("checksumFiles"))
    assert(bad(checksumFile.copy(path = "coauthored_with_edge/part-00000.jsonl")))
    assert(bad(checksumFile.copy(path = "_checksums/")))
    assert(bad(checksumFile.copy(sha256 = "c" * 32)))
    assert(bad(checksumFile.copy(sizeBytes = 16777217)))
    assert(!bad(checksumFile))
    val twice = manifestV2.copy(
      checksumFiles = Vector(checksumFile, checksumFile.copy(entryCount = 0)),
      checksumEntryCount = 1
    )
    assert(manifestFields(twice)("checksumFiles"))
    val many = manifestV2.copy(
      checksumFiles =
        (0 to 4096).map(i => checksumFile.copy(path = s"_checksums/p$i", entryCount = 0)).toVector
    )
    assert(manifestFields(many)("checksumFiles"))

  // HA7 (SPEC 4.4.1): checksumFiles publishes the actual produced names verbatim; no extension.
  private def goldenWithSidePaths(paths: Vector[String]): String =
    val obj = ujson.read(golden("export-manifest-v2")).obj
    val ref = obj("checksumFiles").arr.head.obj
    obj("checksumFiles") = ujson.Arr.from(paths.zipWithIndex.map { (p, i) =>
      val r = ujson.Obj.from(ref.toSeq)
      r("path") = ujson.Str(p)
      r("entryCount") = ujson.Num(if i == 0 then 1 else 0)
      r
    })
    ujson.write(obj)

  private def decodedSidePaths(line: String): Either[Vector[String], Vector[String]] =
    Wire
      .decode[ExportManifestV2](line)
      .left
      .map(_.map(f => s"${f.field}: ${f.code}"))
      .map(_.checksumFiles.map(_.path))

  private val i11Name = "_checksums/part-00000-afb3f416-3340-4cb1-8f53-5684ee1d32ab-c000.jsonl"
  private val producedTxt = "_checksums/part-00000-afb3f416-3340-4cb1-8f53-5684ee1d32ab-c000.txt"
  private val producedTxt1 = "_checksums/part-00001-afb3f416-3340-4cb1-8f53-5684ee1d32ab-c000.txt"

  test("historical v2 manifests with _checksums/part-*.jsonl names still decode and validate"):
    val historical = golden("export-manifest-v2")
    assert(historical.contains("\"_checksums/part-00000.jsonl\""), "golden keeps the .jsonl form")
    assertEquals(decodedSidePaths(historical), Right(Vector("_checksums/part-00000.jsonl")))
    assertEquals(decodedSidePaths(goldenWithSidePaths(Vector(i11Name))), Right(Vector(i11Name)))

  test("a manifest listing the writer's produced part-*.txt names validates, names verbatim"):
    val line = goldenWithSidePaths(Vector(producedTxt, producedTxt1))
    assertEquals(decodedSidePaths(line), Right(Vector(producedTxt, producedTxt1)))
    val m = Wire.decode[ExportManifestV2](line).fold(e => fail(e.toString), identity)
    val again = Wire.encode(m).fold(e => fail(e.toString), identity)
    val paths = ujson.read(again)("checksumFiles").arr.map(_("path").str).toVector
    assertEquals(paths, Vector(producedTxt, producedTxt1))
    Vector("_checksums/part-0", "_checksums/a", "_checksums/0.bin", "_checksums/x_y.z-1")
      .foreach(p => assertEquals(ExportManifestV2.checksumFileNameError(p), None, p))

  test("unsafe checksum file names are rejected by the validator and the codec"):
    Vector(
      "/_checksums/part-0.txt",
      "_checksums/../part-0.txt",
      "_checksums/./part-0.txt",
      "_checksums//part-0.txt",
      "../_checksums/part-0.txt",
      "_checksums/sub/part-0.txt",
      "_checksums/",
      "_checksums",
      "_CHECKSUMS/part-0.txt",
      "checksums/part-0.txt",
      "coauthored_with/part-0.txt",
      "_checksums/_SUCCESS",
      "_checksums/.part-0.txt.crc",
      "_checksums/-part",
      "_checksums/part 0.txt",
      "_checksums/part\\0.txt",
      "_checksums/part:0.txt",
      "_checksums/part\u00010.txt",
      "_checksums/pärt.txt",
      "_checksums/" + "a" * 256
    ).foreach { p =>
      assert(ExportManifestV2.checksumFileNameError(p).nonEmpty, p)
      val one = manifestV2.copy(checksumFiles = Vector(checksumFile.copy(path = p)))
      assert(manifestFields(one)("checksumFiles[0].path"), p)
      assert(decodedSidePaths(goldenWithSidePaths(Vector(p))).isLeft, p)
    }
    assertEquals(ExportManifestV2.checksumFileNameError("_checksums/" + "a" * 255), None)

  test("duplicate checksum file names are rejected, whatever the extension"):
    Vector(Vector(producedTxt, producedTxt), Vector(i11Name, i11Name)).foreach { ps =>
      val refs = ps.zipWithIndex.map((p, i) => checksumFile.copy(path = p, entryCount = 1L - i))
      assert(manifestFields(manifestV2.copy(checksumFiles = refs))("checksumFiles"), ps.toString)
      assert(decodedSidePaths(goldenWithSidePaths(ps)).isLeft, ps.toString)
    }
    val distinct = Vector(
      checksumFile.copy(path = i11Name),
      checksumFile.copy(path = producedTxt, entryCount = 0)
    )
    assertEquals(ExportManifestV2.validate(manifestV2.copy(checksumFiles = distinct)), Vector.empty)

  test("checkChecksumFile verifies each listed file's recorded size, sha256 and entry count"):
    val ref = checksumFile.copy(path = producedTxt)
    val ok = ExportManifestV2.ObservedChecksumFile(ref.sizeBytes, ref.sha256, ref.entryCount)
    assertEquals(ExportManifestV2.checkChecksumFile(ref, ok), Vector.empty)
    def fields(o: ExportManifestV2.ObservedChecksumFile) =
      ExportManifestV2.checkChecksumFile(ref, o).map(_.field)
    val f = s"checksumFiles[$producedTxt]"
    assertEquals(fields(ok.copy(sizeBytes = 513)), Vector(s"$f.sizeBytes"))
    assertEquals(fields(ok.copy(sha256 = "d" * 64)), Vector(s"$f.sha256"))
    assertEquals(fields(ok.copy(entryCount = 2)), Vector(s"$f.entryCount"))

  test("checkChecksumListing: listed set equals the visible files; hidden metadata ignored"):
    val m = manifestV2.copy(checksumFiles = Vector(checksumFile.copy(path = producedTxt)))
    val meta = Vector(
      "_checksums/_SUCCESS",
      "_checksums/._SUCCESS.crc",
      "_checksums/.part-00000-afb3f416-3340-4cb1-8f53-5684ee1d32ab-c000.txt.crc",
      "coauthored_with/part-0.parquet"
    )
    assertEquals(ExportManifestV2.checkChecksumListing(m, producedTxt +: meta), Vector.empty)
    assertEquals(
      ExportManifestV2.checkChecksumListing(m, Vector(i11Name)).map(_.detail),
      Vector(s"listed file '$producedTxt' is not present", s"present file '$i11Name' is not listed")
    )
    val present = Vector(producedTxt, "_checksums/part-00001.txt", "_checksums/sub/x")
    assertEquals(
      ExportManifestV2.checkChecksumListing(m, present).map(_.detail),
      Vector(
        "present file '_checksums/part-00001.txt' is not listed",
        "present file '_checksums/sub/x' is not listed"
      )
    )

  test("the logical digest version is explicit and must be logical-content-v2"):
    Vector("logical-content-v1", "logical-content-v3", "").foreach { v =>
      val t = exportTableV2.copy(logicalContentDigestVersion = v)
      assert(
        manifestFields(manifestV2.copy(tables = Vector(t, topicTableV2)))(
          "tables[0].logicalContentDigestVersion"
        ),
        v
      )
    }

  test("v1 table rules still apply (consumers of a scratch candidate stay UNVERIFIED)"):
    val verified = exportTableV2.intendedConsumers.map(
      _.copy(verificationStatus = ConsumerVerificationStatus.VERIFIED, verificationRef = Some("r"))
    )
    val t = exportTableV2.copy(intendedConsumers = verified)
    assert(ExportManifestV2.validate(manifestV2.copy(tables = Vector(t, topicTableV2))).nonEmpty)
    assert(
      ExportManifestV2
        .validate(
          manifestV2
            .copy(tables = Vector(exportTableV2.copy(emptyReason = Some("x")), topicTableV2))
        )
        .nonEmpty
    )

  test("checkPartition reports each mismatch separately"):
    val p = exportTableV2.partitions.head
    val observed = ExportManifestV2.Observed(1, 7, fileSet1)
    assertEquals(ExportManifestV2.checkPartition(p, observed), Vector.empty)
    assertEquals(
      ExportManifestV2.checkPartition(p, observed.copy(fileCount = 2)).map(_.field),
      Vector("fileCount")
    )
    assertEquals(
      ExportManifestV2.checkPartition(p, observed.copy(rowSum = 6)).map(_.field),
      Vector("rowCount")
    )
    assertEquals(
      ExportManifestV2.checkPartition(p, observed.copy(fileSetDigest = fileSet0)).map(_.field),
      Vector("fileSetDigest")
    )

  test("DatasetInput label: file-set-sha256-v1 values pass the RunManifest checksum grammar"):
    val v = DatasetInputChecksum.fileSet(Vector(e1, e2))
    assertEquals(v, Right(fs(e1, e2)))
    assert(v.exists(_.startsWith("file-set-sha256-v1:")))
    val m = scholarchain.core.Fixtures.right(
      Wire
        .decode[RunManifest](scholarchain.core.Fixtures.golden("run-manifest-v1"))
        .left
        .map(_.toString)
    )
    val relabelled = m.copy(inputs = m.inputs.map(_.copy(checksum = v.toOption.get)))
    assertEquals(RunManifest.validate(relabelled), Vector.empty)
    assert(DatasetInputChecksum.fileSet(Vector(e1, e1)).isLeft)
