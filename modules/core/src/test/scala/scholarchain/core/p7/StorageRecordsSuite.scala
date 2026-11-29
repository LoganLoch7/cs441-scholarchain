package scholarchain.core.p7

import java.util.UUID

import scholarchain.core.{P6Fixtures, S2Fixtures}
import scholarchain.core.P7Fixtures.*
import scholarchain.core.enums.RunStepStatus
import scholarchain.core.id.SessionId
import scholarchain.core.json.Wire
import scholarchain.core.model.*

/** Validation rules of the Phase 7 operational records: keys, version / condition semantics and
  * expiry fields.
  */
class StorageRecordsSuite extends munit.FunSuite:

  private def rejected[T](v: T)(using scholarchain.core.json.RecordCodec[T]): Boolean =
    Wire.encode(v).isLeft

  // ---------- run ledger ----------

  test("RunLedgerEntry: the fixture is valid; each rule rejects"):
    assertEquals(RunLedgerEntry.validate(ledgerEntry), Vector.empty)
    val bad = Vector(
      ledgerEntry.copy(step = "Not A Step"),
      ledgerEntry.copy(attempt = 0),
      ledgerEntry.copy(loadKey = ""),
      ledgerEntry.copy(loadKey = "has space"),
      ledgerEntry.copy(loadKey = "k" * 513),
      ledgerEntry.copy(contentHash = "d" * 64),
      ledgerEntry.copy(contentHash = "sha256:XYZ"),
      ledgerEntry.copy(counts = Map("rowsLoaded" -> -1L)),
      ledgerEntry.copy(counts = Map("not a label" -> 1L)),
      ledgerEntry.copy(retries = -1),
      ledgerEntry.copy(failures = Vector.fill(RunLedgerEntry.MaxFailures + 1)("x")),
      ledgerEntry.copy(failures = Vector("")),
      ledgerEntry.copy(failures = Vector("line\nbreak")),
      ledgerEntry.copy(failures = Vector("x" * (RunLedgerEntry.MaxFailureLength + 1))),
      ledgerEntry.copy(status = RunStepStatus.FAILED, failures = Vector.empty),
      ledgerEntry.copy(version = 0),
      ledgerEntry.copy(runId = converterRunId), // provenance.runId must be the load run
      ledgerEntry.copy(provenance = loadProvenance.copy(inputRunIds = Vector.empty))
    )
    bad.foreach(e => assert(rejected(e), e.toString))
    assert(
      !rejected(ledgerEntry.copy(status = RunStepStatus.FAILED, failures = Vector("THROTTLED")))
    )
    assert(!rejected(ledgerEntry.copy(loadKey = "s3://b/k=v:1")))

  test("RunLedgerEntry.checkFinish: key, hash, version + 1 and the status transition rules"):
    val started = ledgerEntry.copy(status = RunStepStatus.STARTED, version = 1)
    val done = ledgerEntry.copy(version = 2)
    assertEquals(RunLedgerEntry.checkFinish(started, done), Vector.empty)
    assertEquals(RunLedgerEntry.checkFinish(started, done.copy(attempt = 2)), Vector.empty)
    assert(RunLedgerEntry.checkFinish(started, done.copy(version = 3)).nonEmpty)
    assert(RunLedgerEntry.checkFinish(started, done.copy(version = 1)).nonEmpty)
    assert(RunLedgerEntry.checkFinish(started, done.copy(loadKey = "other")).nonEmpty)
    assert(RunLedgerEntry.checkFinish(started, done.copy(step = "storage.load.other")).nonEmpty)
    assert(
      RunLedgerEntry.checkFinish(started, done.copy(contentHash = "sha256:" + "0" * 64)).nonEmpty
    )
    assert(RunLedgerEntry.checkFinish(started, done.copy(attempt = 3)).nonEmpty)
    // final entries are never replaced
    for status <- Vector(RunStepStatus.SUCCEEDED, RunStepStatus.SKIPPED_UNCHANGED) do
      val fin = started.copy(status = status)
      assert(RunLedgerEntry.checkFinish(fin, done).nonEmpty, status.toString)
    // a FAILED entry is replaced only by the next attempt
    val failed = started.copy(status = RunStepStatus.FAILED, failures = Vector("TIMEOUT"))
    assert(RunLedgerEntry.checkFinish(failed, done).nonEmpty)
    val retry = done.copy(attempt = 2, status = RunStepStatus.STARTED)
    assertEquals(RunLedgerEntry.checkFinish(failed, retry), Vector.empty)
    assertEquals(RunStepStatus.values.toVector.filterNot(_.terminal), Vector(RunStepStatus.STARTED))

  // ---------- artifact registry ----------

  test("ArtifactRecord: the fixture is valid; each rule rejects"):
    assertEquals(ArtifactRecord.validate(artifact), Vector.empty)
    val bad = Vector(
      artifact.copy(s3Uri = "https://fixture-graph/x"),
      artifact.copy(s3Uri = "s3://fixture-graph/run_id=x/part"),
      artifact.copy(sha256Hex = "9b2cf535f27731c974343645a3985328"), // an ETag is not a SHA-256
      artifact.copy(sha256Hex = "E" * 64),
      artifact.copy(sizeBytes = -1),
      artifact.copy(schemaVersion = "load-exchange-manifest"),
      artifact.copy(sourceRunId = Some(converterRunId)),
      artifact.copy(kind = "not a label")
    )
    bad.foreach(a => assert(rejected(a), a.toString))
    assert(!rejected(artifact.copy(sourceRunId = None)))

  // ---------- entity link cache ----------

  test("EntityLinkEntry: the fixture is valid; an empty candidate list is a valid cached miss"):
    assertEquals(EntityLinkEntry.validate(entityLink), Vector.empty)
    assert(!rejected(entityLink.copy(candidates = Vector.empty)))
    val c = entityLink.candidates.head
    val bad = Vector(
      entityLink.copy(nameKey = ""),
      entityLink.copy(nameKey = "   "),
      entityLink.copy(nameKey = "a\tb"),
      entityLink.copy(nameKey = "n" * (EntityLinkEntry.MaxNameKeyLength + 1)),
      entityLink.copy(candidates = Vector(c, c)),
      entityLink.copy(candidates = Vector(c.copy(displayName = ""))),
      entityLink.copy(candidates = Vector(c.copy(identityConfidence = 1.5))),
      entityLink.copy(candidates = Vector(c.copy(identityConfidence = Double.NaN))),
      entityLink.copy(templateId = "MATCH (n) RETURN n"),
      entityLink.copy(resolvedAtEpochSeconds = -1),
      entityLink.copy(expiresAtEpochSeconds = entityLink.resolvedAtEpochSeconds),
      entityLink.copy(expiresAtEpochSeconds = entityLink.resolvedAtEpochSeconds - 1)
    )
    bad.foreach(e => assert(rejected(e), e.toString))
    val many = Vector.tabulate(EntityLinkEntry.MaxCandidates + 1) { i =>
      c.copy(researcherId =
        scholarchain.core.id.ResearcherId
          .scholarChain("er-v1", scholarchain.core.Fixtures.mentionId(i + 1))
      )
    }
    assert(rejected(entityLink.copy(candidates = many)))
    assert(!rejected(entityLink.copy(candidates = many.take(EntityLinkEntry.MaxCandidates))))

  test("EntityLinkEntry expiry: live strictly before expiresAt; the key is (graphRunId, nameKey)"):
    assert(entityLink.liveAt(T0) && entityLink.liveAt(T0 + 3599))
    assert(!entityLink.liveAt(T0 + 3600) && !entityLink.liveAt(T0 + 99999))
    assertEquals((entityLink.graphRunId, entityLink.nameKey), (loadRunId, "ada example"))
    assertEquals(EntityLinkEntry.nameKeyError("ada example"), None)

  // ---------- query sessions ----------

  test("SessionId: ses-<lowercase UUIDv4> only; errors do not echo the input"):
    assert(SessionId.parse(sessionId.value).isRight)
    assert(SessionId.parse(SessionId.fresh().value).isRight)
    val v1 = UUID.fromString("2b3c4d5e-6f70-1a1b-8c2d-3e4f5a6b7c8d")
    assert(SessionId.fromUuid(v1).isLeft, "a version 1 UUID is refused")
    for bad <- Vector(
        "",
        "ses-",
        "run-2b3c4d5e-6f70-4a1b-8c2d-3e4f5a6b7c8d",
        "SES-X",
        "ses-SENTINEL"
      )
    do
      val r = SessionId.parse(bad)
      assert(r.isLeft, bad)
      assert(!r.toString.contains("SENTINEL"))

  test("QuerySession: the fixture is valid; each rule rejects"):
    assertEquals(QuerySession.validate(session), Vector.empty)
    val turn = session.turns.head
    val bad = Vector(
      session.copy(version = 0),
      session.copy(turns = Vector(turn, turn)),
      session.copy(turns = session.turns.reverse),
      session.copy(turns = Vector(turn.copy(atEpochSeconds = T0 - 1))),
      session.copy(turns = Vector(turn.copy(atEpochSeconds = T0 + 31))),
      session.copy(createdAtEpochSeconds = -1),
      session.copy(updatedAtEpochSeconds = T0 - 1),
      session.copy(expiresAtEpochSeconds = session.updatedAtEpochSeconds)
    )
    bad.foreach(s => assert(rejected(s), s.toString))
    val full = Vector.tabulate(QuerySession.MaxTurns + 1)(i =>
      SessionTurn(S2Fixtures.ref(s"qry:fixture-$i"), None, T0)
    )
    assert(rejected(session.copy(turns = full)))
    assert(!rejected(session.copy(turns = full.take(QuerySession.MaxTurns))))
    assert(!rejected(session.copy(version = 1, turns = Vector.empty, updatedAtEpochSeconds = T0)))
    assert(session.liveAt(T0 + 1829) && !session.liveAt(T0 + 1830))

  test("QuerySession.checkUpdate: version + 1, append-only turns, pinned run, time not going back"):
    val next = session.copy(
      version = 3,
      turns = session.turns :+ SessionTurn(S2Fixtures.ref("qry:fixture-3"), None, T0 + 60),
      updatedAtEpochSeconds = T0 + 60,
      expiresAtEpochSeconds = T0 + 1860
    )
    assertEquals(QuerySession.validate(next), Vector.empty)
    assertEquals(QuerySession.checkUpdate(session, next), Vector.empty)
    val refused = Vector(
      next.copy(version = 2), // stale writer
      next.copy(version = 4),
      next.copy(turns = next.turns.drop(1)), // history rewritten
      next.copy(turns = session.turns.reverse),
      next.copy(graphRunId = converterRunId),
      next.copy(createdAtEpochSeconds = T0 + 1),
      next.copy(updatedAtEpochSeconds = T0 + 29),
      next.copy(sessionId = SessionId.fresh())
    )
    refused.foreach(n => assert(QuerySession.checkUpdate(session, n).nonEmpty, n.toString))

  // ---------- review 03 (A6): lookups validate their key parts ----------

  test("ledger lookups reject key parts that could alias another key or exceed the bounds"):
    import scholarchain.core.port.RunLedger
    val hash = ledgerEntry.contentHash
    assertEquals(RunLedgerEntry.checkKeyParts("storage.load.neptune", "researcher_node"), Right(()))
    assertEquals(RunLedger.checkLookup(ledgerEntry.step, ledgerEntry.loadKey), Right(()))
    assertEquals(
      RunLedger.checkContentLookup(ledgerEntry.step, ledgerEntry.loadKey, hash),
      Right(())
    )
    // without the check these two lookups derive the SAME sort key as a real entry
    assertEquals(
      RunLedgerEntry.sortKey("storage.load", "a|b"),
      RunLedgerEntry.sortKey("storage.load|a", "b")
    )
    val bad = Vector(
      ("storage.load", "a|b"), // the separator in the load key
      ("storage.load|a", "b"), // the separator in the step
      ("storage.load", ""),
      ("storage.load", "k" * (RunLedgerEntry.MaxLoadKeyLength + 1)),
      ("s" * (RunLedgerEntry.MaxStepLength + 1), "k"),
      ("Not A Step", "k"),
      ("", "k"),
      ("storage.load", "has space"),
      ("storage.load", "line\nbreak")
    )
    for (step, loadKey) <- bad do
      val r = RunLedger.checkLookup(step, loadKey)
      assertEquals(r.left.toOption.map(_.errorCode), Some("REJECTED"), s"$step / $loadKey")
      r.left.foreach {
        case scholarchain.core.port.PortError.Rejected(code, detail) =>
          assertEquals(code, "INVALID_KEY")
          assert(!detail.contains("\n") && !detail.contains("a|b"), detail)
        case other => fail(other.toString)
      }
      assert(RunLedger.checkContentLookup(step, loadKey, hash).isLeft)
      assert(RunLedgerEntry.checkKeyParts(step, loadKey).isLeft)
    for badHash <- Vector("", "d" * 64, "sha256:XYZ", hash + "|x", "sha256:" + "d" * 63) do
      assert(RunLedger.checkContentLookup(ledgerEntry.step, ledgerEntry.loadKey, badHash).isLeft)
      assert(
        RunLedgerEntry.checkContentKeyParts(ledgerEntry.step, ledgerEntry.loadKey, badHash).isLeft
      )
    // the bounds themselves are accepted
    assertEquals(
      RunLedger
        .checkLookup("s" * RunLedgerEntry.MaxStepLength, "k" * RunLedgerEntry.MaxLoadKeyLength),
      Right(())
    )

  test("every valid ledger entry has valid key parts (validate and checkKeyParts agree)"):
    assertEquals(RunLedgerEntry.checkKeyParts(ledgerEntry.step, ledgerEntry.loadKey), Right(()))
    for bad <- Vector(ledgerEntry.copy(loadKey = "a|b"), ledgerEntry.copy(step = "x" * 200)) do
      assert(rejected(bad))
      assert(RunLedgerEntry.checkKeyParts(bad.step, bad.loadKey).isLeft)

  // ---------- review 01 additions ----------

  test("ledger key parts are bounded so every derived key fits the store's key limits"):
    val longestStep = "s" * RunLedgerEntry.MaxStepLength
    val longestKey = "k" * RunLedgerEntry.MaxLoadKeyLength
    assert(!rejected(ledgerEntry.copy(step = longestStep, loadKey = longestKey)))
    assert(rejected(ledgerEntry.copy(step = longestStep + "s")))
    assert(rejected(ledgerEntry.copy(loadKey = longestKey + "k")))
    val sort = RunLedgerEntry.sortKey(longestStep, longestKey)
    val content = RunLedgerEntry.contentKey(longestStep, longestKey, ledgerEntry.contentHash)
    assertEquals(sort.getBytes("UTF-8").length, 641)
    assertEquals(content.getBytes("UTF-8").length, 713)
    assert(content.getBytes("UTF-8").length <= 1024, "exceeds the 1024-byte sort key limit")
    // the separator is in neither grammar, so the derived keys are unambiguous
    assertEquals(RunLedgerEntry.sortKey("storage.load", "a/b"), "storage.load|a/b")
    assert(rejected(ledgerEntry.copy(loadKey = "a|b")))
    assert(rejected(ledgerEntry.copy(step = "storage|load")))
    assertNotEquals(RunLedgerEntry.sortKey("a.b", "c"), RunLedgerEntry.sortKey("a", "b.c"))

  test("the artifact registry key is derived from the URI: fixed size for any URI length"):
    val longest = "s3://" + "b" * 63 + "/" + "k" * 1024
    assertEquals(longest.length, 1093)
    assert(!rejected(artifact.copy(s3Uri = longest)), "the longest valid URI is a valid record")
    val key = ArtifactRecord.uriKey(longest)
    assertEquals(key.length, 77)
    assert(key.matches("s3uri-sha256:[0-9a-f]{64}"), key)
    assert(key.getBytes("UTF-8").length <= 1024)
    assertEquals(ArtifactRecord.uriKey(longest), key, "deterministic")
    assertNotEquals(ArtifactRecord.uriKey(artifact.s3Uri), key)
    // pinned value: SHA-256 of the UTF-8 bytes of the URI
    assertEquals(
      ArtifactRecord.uriKey("s3://fixture-graph/x"),
      "s3uri-sha256:" + scholarchain.core.id.Hashing
        .sha256Hex("s3://fixture-graph/x".getBytes("UTF-8"))
    )

  test("checkFinish: STARTED -> STARTED with the same attempt is refused"):
    val started = ledgerEntry.copy(status = RunStepStatus.STARTED, version = 1)
    val again = started.copy(version = 2, counts = Map("rowsLoaded" -> 5L))
    assert(RunLedgerEntry.checkFinish(started, again).exists(_.field == "status"))
    // the next attempt may be STARTED; the same attempt must end
    assertEquals(RunLedgerEntry.checkFinish(started, again.copy(attempt = 2)), Vector.empty)
    for status <- Vector(RunStepStatus.SUCCEEDED, RunStepStatus.SKIPPED_UNCHANGED) do
      assertEquals(RunLedgerEntry.checkFinish(started, again.copy(status = status)), Vector.empty)
    val failed = again.copy(status = RunStepStatus.FAILED, failures = Vector("TIMEOUT"))
    assertEquals(RunLedgerEntry.checkFinish(started, failed), Vector.empty)

  test("a retried finish whose result is already stored returns the stored entry"):
    import scholarchain.core.port.{RunLedger, VersionedWrite}
    val started = ledgerEntry.copy(status = RunStepStatus.STARTED, version = 1)
    val done = ledgerEntry.copy(version = 2)
    assertEquals(RunLedger.decideFinish(Some(started), done, 1), VersionedWrite.Apply)
    // the write was applied, the acknowledgement lost, the caller retries the SAME request
    assertEquals(RunLedger.decideFinish(Some(done), done, 1), VersionedWrite.AlreadyApplied(done))
    def code(w: VersionedWrite[RunLedgerEntry]) = w match
      case VersionedWrite.Refuse(e) => Some(e.errorCode)
      case _                        => None
    // a DIFFERENT result for an entry that is already final is not a retry
    val other = done.copy(counts = Map("rowsLoaded" -> 99L))
    assertEquals(code(RunLedger.decideFinish(Some(done), other, 1)), Some("CONDITION_FAILED"))
    assertEquals(
      code(RunLedger.decideFinish(Some(done), other.copy(version = 3), 2)),
      Some("REJECTED")
    )
    assertEquals(code(RunLedger.decideFinish(None, done, 1)), Some("NOT_FOUND"))
    assertEquals(code(RunLedger.decideFinish(Some(started), done, 7)), Some("CONDITION_FAILED"))

  test("a retried session update whose result is already stored returns the stored session"):
    import scholarchain.core.port.{QuerySessionStore, VersionedWrite}
    val next = session.copy(
      version = 3,
      turns = session.turns :+ SessionTurn(S2Fixtures.ref("qry:fixture-3"), None, T0 + 60),
      updatedAtEpochSeconds = T0 + 60,
      expiresAtEpochSeconds = T0 + 1860
    )
    val now = T0 + 61
    assertEquals(QuerySessionStore.decideUpdate(Some(session), next, 2, now), VersionedWrite.Apply)
    assertEquals(
      QuerySessionStore.decideUpdate(Some(next), next, 2, now),
      VersionedWrite.AlreadyApplied(next)
    )
    def code(w: VersionedWrite[QuerySession]) = w match
      case VersionedWrite.Refuse(e) => Some(e.errorCode)
      case _                        => None
    val concurrent = next.copy(turns = session.turns)
    assertEquals(
      code(QuerySessionStore.decideUpdate(Some(concurrent), next, 2, now)),
      Some("CONDITION_FAILED")
    )
    assertEquals(
      code(QuerySessionStore.decideUpdate(Some(session), next.copy(version = 4), 2, now)),
      Some("REJECTED")
    )
    assertEquals(code(QuerySessionStore.decideUpdate(None, next, 2, now)), Some("NOT_FOUND"))
    // an expired stored session counts as absent
    val expired = session.expiresAtEpochSeconds
    assertEquals(
      code(QuerySessionStore.decideUpdate(Some(session), next, 2, expired)),
      Some("NOT_FOUND")
    )

  test("a session turn holds references only: no question or answer text"):
    val keys = ujson.read(golden("query-session-v1"))("turns")(0).obj.keys.toSet
    assertEquals(keys, Set("queryId", "bundleId", "atEpochSeconds"))
    assertEquals(session.turns.head.bundleId, Some(S2Fixtures.bundle.bundleId))
    assertEquals(P6Fixtures.researcherA, entityLink.candidates.head.researcherId)
