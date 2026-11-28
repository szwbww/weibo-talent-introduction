package com.weibo.talentintroduction.discovery.repository

import com.weibo.talentintroduction.discovery.domain.*
import com.weibo.talentintroduction.discovery.service.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.data.jdbc.DataJdbcTest
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.MySQLContainer
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Always runs when selected: unavailable Docker is a failure, never a silent skip. */
@DataJdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = ["spring.flyway.placeholder-replacement=false", "spring.flyway.target=178"])
@Import(DiscoveryVerificationRepository::class)
class DiscoveryVerificationRepositoryIT {
    companion object {
        private class Mysql : MySQLContainer<Mysql>("mysql:8.0.36")
        private val mysql = Mysql().withDatabaseName("verification_ledger").withUsername("test").withPassword("test")
        private val NOW = Instant.parse("2026-10-18T10:00:00.123Z")
        /** Child JVM has a deliberately small heap; only the disposable fixture database is reachable. */
        @JvmStatic fun main(args: Array<String>) {
            val ds = org.springframework.jdbc.datasource.DriverManagerDataSource(args[0], "test", "test")
            val childJdbc = JdbcTemplate(ds)
            val childRepository = DiscoveryVerificationRepository(childJdbc)
            val tx = TransactionTemplate(org.springframework.jdbc.datasource.DataSourceTransactionManager(ds))
            val hash = childRepository.recheckScopeHash(5901)
            tx.executeWithoutResult {
                val run = childRepository.findRun(5901)!!
                check(childRepository.compareAndSetRecheckControl(5901, run.revision,
                    childRepository.recheck(run).control.copy(phase=RecheckPhase.READY, scopeHash=hash), NOW))
            }
            val ready = childRepository.findRun(5901)!!
            tx.executeWithoutResult { childRepository.startRecheck(5901, hash, ready.revision, NOW) }
            check(childRepository.recheck(childRepository.findRun(5901)!!).control.phase == RecheckPhase.RUNNING)
            check(childJdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_item WHERE owner_execution_id=5901 AND state='QUEUED'", Long::class.java)==8594L)
            check(childJdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_step", Long::class.java)==8594L*8)
            println("BOUNDED_HEAP_OK rows=8594 hash=$hash maxHeap="+Runtime.getRuntime().maxMemory())
        }
        @JvmStatic @BeforeAll fun start() {
            check(DockerClientFactory.instance().isDockerAvailable) { "Isolated Docker MySQL is required" }
            mysql.start()
        }
        @JvmStatic @AfterAll fun stop() { if (mysql.isRunning) mysql.stop() }
        @JvmStatic @DynamicPropertySource fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", mysql::getJdbcUrl)
            registry.add("spring.datasource.username", mysql::getUsername)
            registry.add("spring.datasource.password", mysql::getPassword)
        }
    }
    @Autowired private lateinit var repository: DiscoveryVerificationRepository
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var manager: PlatformTransactionManager
    @Autowired private lateinit var tasks: com.weibo.talentintroduction.task.repository.TaskExecutionRepository

    @BeforeEach fun clean() {
        // These tables exist only in this test's disposable container.
        jdbc.update("DELETE FROM discovery_registration_conflict")
        jdbc.update("DELETE FROM discovery_verification_step")
        jdbc.update("DELETE FROM discovery_verification_attempt")
        jdbc.update("DELETE FROM discovery_verification_item")
        jdbc.update("DELETE FROM discovery_verification_run")
        jdbc.update("DELETE FROM expert_discovery_admission")
        jdbc.update("DELETE FROM task_execution")
    }
    private fun run(id: Long = 1001, mode: VerificationMode = VerificationMode.ENFORCE) =
        repository.createRun(id, mode, true, "{}", NOW)
    private fun reservation(doc: String = "doc-1", owner: Long = 1001, mode: VerificationMode = VerificationMode.ENFORCE) =
        VerificationReservation(owner, doc, "a".repeat(64), mode.policyVersion, "OPENALEX", "source-$doc", "{\"name\":\"Synthetic\",\"email\":\"fixture@example.invalid\"}", "b".repeat(64))
    private fun active(doc: String = "doc-1"): VerificationItem {
        val item = repository.reserveItem(reservation(doc), NOW)
        return repository.activateItem(item.id, 1, NOW)
    }
    private fun claim(now: Instant = NOW) = repository.claimDue(now, 120)!!
    private fun result() = VerificationResult(VerificationState.COMPLETED, VerificationOutcome.PENDING,
        VerificationQualification.UNKNOWN, VerificationRoute.NONE, "{\"schemaVersion\":1}", "[\"IDENTITY_UNRESOLVED\"]")
    private fun <T> parallel(count: Int, action: (Int) -> T): List<T> {
        val pool = Executors.newFixedThreadPool(count)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until count).map { index -> pool.submit(Callable { start.await(); action(index) }) }
            start.countDown()
            return futures.map { it.get(90, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
    }

    /** A-1 runtime fixture: repeat/replay uses the same immutable identity and first owner. */
    private fun seedLedgerFixture(): VerificationItem {
        run(); run(1002)
        val ids = parallel(20) { repository.reserveItem(reservation(), NOW).id }
        assertEquals(1, ids.toSet().size)
        val original = repository.activateItem(ids.first(), 1, NOW)
        val replay = repository.reserveItem(reservation(owner = 1002).copy(sourceItemKey = "new-source"), NOW)
        assertEquals(original.id, replay.id); assertEquals(1001L, replay.ownerExecutionId)
        assertEquals("source-doc-1", replay.sourceItemKey); assertEquals(1, replay.batchNumber)
        return replay
    }

    @Test fun `concurrent conflict receipts deduplicate per frozen author and paper and leave the reservation intact`() {
        run()
        val original = repository.reserveItem(reservation(), NOW)
        val evidence = """{"differingFields":["institution"]}"""
        parallel(8) { repository.recordRegistrationConflict(original.id, 1001L, "RESERVED_FACTS_CONFLICT", evidence, NOW) }
        val other = repository.reserveItem(reservation("doc-2").copy(sourceItemKey = original.sourceItemKey), NOW)
        repository.recordRegistrationConflict(other.id, 1001L, "RESERVED_FACTS_CONFLICT", evidence, NOW)
        run(1002L)
        repository.recordRegistrationConflict(original.id, 1002L, "RESERVED_FACTS_CONFLICT", evidence, NOW)
        val laterEvidence = """{"differingFields":["employment"]}"""
        repeat(2) { repository.recordRegistrationConflict(original.id, 1001L, "RESERVED_FACTS_CONFLICT", laterEvidence, NOW.plusSeconds(1)) }
        assertEquals(4L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_registration_conflict", Long::class.java))
        assertEquals(setOf("institution", "employment"), jdbc.queryForList("""SELECT JSON_UNQUOTE(JSON_EXTRACT(evidence_json,'$.differingFields[0]'))
            FROM discovery_registration_conflict WHERE observed_execution_id=1001 AND item_id=?""", String::class.java, original.id).toSet())
        assertEquals(original, repository.findItem(original.id))
    }

    @Test fun `twenty reserves and cross run replay keep first ownership`() {
        val item = seedLedgerFixture()
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_item", Long::class.java))
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_run", Long::class.java))
        repository.activateItem(item.id, 99, NOW)
        assertEquals(1, repository.findItem(item.id)!!.batchNumber)
        val lease = claim()
        assertTrue(repository.saveEvidenceAndOutcome(item.id, lease.leaseToken!!, lease.generation, result(), NOW))
        assertEquals(VerificationState.COMPLETED, repository.reserveItem(reservation(owner = 1002), NOW).state)
        assertEquals(0L, repository.findRun(1002)!!.revision)
    }

    @Test fun `mode and identity keys are independent and malformed parameters fail`() {
        run(); run(1002, VerificationMode.AUDIT)
        val original = repository.reserveItem(reservation(), NOW)
        val audit = repository.reserveItem(reservation(owner = 1002, mode = VerificationMode.AUDIT), NOW)
        val changed = repository.reserveItem(reservation().copy(identityHash = "c".repeat(64)), NOW)
        assertEquals(3, setOf(original.id, audit.id, changed.id).size)
        assertEquals(VerificationContext.MANAGED_ENFORCE, repository.findManagedContexts(listOf("doc-1"))["doc-1"])
        assertEquals(VerificationContext.UNMANAGED, repository.findManagedContexts(listOf("old"))["old"])
        assertThrows(IllegalArgumentException::class.java) { repository.findManagedContexts((0..500).map { "doc-$it" }) }
        assertThrows(IllegalArgumentException::class.java) { repository.createRun(0, VerificationMode.AUDIT, false, "{}", NOW) }
        assertThrows(IllegalArgumentException::class.java) { repository.createRun(1001, VerificationMode.AUDIT, true, "{}", NOW) }
        jdbc.update("UPDATE discovery_verification_item SET state='BAD' WHERE id=?", original.id)
        assertThrows(Exception::class.java) { repository.findItem(original.id) }
    }

    @Test fun `expired lease reclaimed after repository recreation rejects all stale writes`() {
        run(); active()
        val first = claim()
        // Reconstructing a stateless reader demonstrates recovery uses SQL, not process memory.
        assertEquals(first, DiscoveryVerificationRepository(jdbc).findItem(first.id))
        val later = NOW.plusSeconds(121)
        val second = claim(later)
        assertNotEquals(first.leaseToken, second.leaseToken)
        assertEquals(first.generation + 1, second.generation)
        val revision = repository.findRun(1001)!!.revision
        assertFalse(repository.renewLease(first.id, first.leaseToken!!, first.generation, later, 120))
        assertFalse(repository.reschedule(first.id, first.leaseToken!!, first.generation, later, 0, "{}", "[]", later))
        assertFalse(repository.saveEvidenceAndOutcome(first.id, first.leaseToken!!, first.generation, result(), later))
        assertFalse(repository.saveEvidenceAndOutcome(second.id, second.leaseToken!!, second.generation - 1, result(), later))
        assertEquals(revision, repository.findRun(1001)!!.revision)
        assertTrue(repository.saveEvidenceAndOutcome(second.id, second.leaseToken!!, second.generation, result(), later))
        assertEquals(revision + 1, repository.findRun(1001)!!.revision)
        assertFalse(repository.saveEvidenceAndOutcome(second.id, second.leaseToken!!, second.generation, result(), later))
    }

    @Test fun `item and revision roll back together on transactional failure`() {
        run(); active(); val lease = claim()
        val revision = repository.findRun(1001)!!.revision
        assertThrows(IllegalStateException::class.java) {
            TransactionTemplate(manager).executeWithoutResult {
                assertTrue(repository.saveEvidenceAndOutcome(lease.id, lease.leaseToken!!, lease.generation, result(), NOW))
                error("injected commit transaction failure")
            }
        }
        assertEquals(VerificationState.RUNNING, repository.findItem(lease.id)!!.state)
        assertEquals(revision, repository.findRun(1001)!!.revision)
    }

    @Test fun `parallel Apollo reservations ignore legacy day cap and retain transaction rollback`() {
        val leases = (0 until 20).map { index -> run(1001L + index); activeForOwner(index) }
        val reservations = parallel(20) { index ->
            val lease = leases[index]
            repository.reserveAttemptWithBudget(lease.id, lease.leaseToken!!, lease.generation,
                VerificationAttemptRequest("request-$index", VerificationProvider.APOLLO, VerificationQueryKind.BROAD, 1, 1, "{}"), 100, 3, 12, NOW)
        }
        assertEquals(20, reservations.count { it.attemptId != null })
        assertEquals(20L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_attempt", Long::class.java))
        assertEquals(20L, jdbc.queryForObject("SELECT SUM(request_count) FROM discovery_verification_item", Long::class.java))
        assertNull(jdbc.queryForObject("SELECT IS_USED_LOCK('discovery_verification_apollo_budget')", Long::class.java))
        val lease = leases.first()
        val before = repository.findRun(lease.ownerExecutionId)!!.revision
        assertThrows(IllegalStateException::class.java) {
            TransactionTemplate(manager).executeWithoutResult {
                val reserved = repository.reserveAttemptWithBudget(lease.id, lease.leaseToken!!, lease.generation,
                    VerificationAttemptRequest("rollback", VerificationProvider.APOLLO, VerificationQueryKind.BROAD, 1, 2, "{}"), 100, 100, 12, NOW)
                assertNotNull(reserved.attemptId)
                error("rollback budget")
            }
        }
        assertEquals(before, repository.findRun(lease.ownerExecutionId)!!.revision)
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_attempt WHERE request_key='rollback'", Long::class.java))
        assertNull(jdbc.queryForObject("SELECT IS_USED_LOCK('discovery_verification_apollo_budget')", Long::class.java))
    }
    private fun activeForOwner(index: Int): VerificationItem {
        val owner = 1001L + index
        val item = repository.reserveItem(reservation("doc-$index", owner), NOW)
        repository.activateItem(item.id, 1, NOW)
        return claim()
    }

    @Test fun `attempt completion retry limits UTC rollover and projection are independent`() {
        run(); active(); var lease = claim()
        fun request(key: String) = repository.reserveAttemptWithBudget(lease.id, lease.leaseToken!!, lease.generation,
            VerificationAttemptRequest(key, VerificationProvider.APOLLO, VerificationQueryKind.BROAD, 1, 1, "{}"), 1, 1, 2, NOW)
        val attempt = request("first").attemptId!!
        assertEquals(VerificationBudgetReason.DUPLICATE_REQUEST, request("first").deferred)
        assertNotNull(request("second").attemptId)
        assertTrue(repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, attempt, 429, "RATE_LIMIT", "{}", "d".repeat(64), NOW))
        assertFalse(repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, attempt, 200, "OK", "{}", null, NOW))
        assertTrue(repository.reschedule(lease.id, lease.leaseToken!!, lease.generation, NOW.plusSeconds(60), 0, "{\"progress\":{\"stage\":\"APOLLO_SEARCH\"}}", "[]", NOW))
        assertNull(repository.claimDue(NOW.plusSeconds(59), 120))
        lease = claim(NOW.plusSeconds(60))
        assertEquals(0, lease.transientAttempts)
        assertTrue(repository.renewLease(lease.id, lease.leaseToken!!, lease.generation, NOW.plusSeconds(60), 120))
        val clear = VerificationResult(VerificationState.COMPLETED, VerificationOutcome.DIRECT_CLEAR, VerificationQualification.MET,
            VerificationRoute.DIRECT, "{}", "[]", admissionRevision = 7, projectionState = VerificationProjection.PENDING)
        assertTrue(repository.saveEvidenceAndOutcome(lease.id, lease.leaseToken!!, lease.generation, clear, NOW.plusSeconds(60)))
        assertFalse(repository.markProjection(lease.id, 8, VerificationProjection.PROJECTED, null, NOW))
        assertTrue(repository.markProjection(lease.id, 7, VerificationProjection.ERROR, "ES_UNAVAILABLE", NOW))
        assertTrue(repository.markProjection(lease.id, 7, VerificationProjection.PROJECTED, null, NOW))
        assertFalse(repository.markProjection(lease.id, 7, VerificationProjection.ERROR, "late", NOW))
        assertEquals(VerificationOutcome.DIRECT_CLEAR, repository.findItem(lease.id)!!.outcome)
    }

    @Test fun `Apollo ignores all legacy quotas while ORCID retains its evidence budget`() {
        run(); active()
        val lease = claim()
        fun reserve(key: String, provider: VerificationProvider) =
            repository.reserveAttemptWithBudget(lease.id, lease.leaseToken!!, lease.generation,
                VerificationAttemptRequest(key, provider, VerificationQueryKind.BROAD, 1, 1, "{}"),
                1, 1, 1, NOW)
        repeat(15) { assertNotNull(reserve("apollo-$it", VerificationProvider.APOLLO).attemptId) }
        assertEquals(15, repository.findItem(lease.id)!!.requestCount)
        assertEquals(VerificationBudgetReason.DUPLICATE_REQUEST, reserve("apollo-0", VerificationProvider.APOLLO).deferred)
        assertEquals(VerificationBudgetReason.ITEM_LIMIT, reserve("orcid", VerificationProvider.ORCID).deferred)
    }

    @Test fun `reserved errors stay outside activated denominator and input close is idempotent`() {
        run(); val item = repository.reserveItem(reservation(), NOW)
        assertEquals(0, item.batchNumber); assertNull(item.activatedAt); assertNull(item.outcome)
        assertEquals(VerificationQualification.NOT_EVALUATED, item.qualification)
        assertEquals(listOf(item), repository.listReserved(10))
        assertFalse(repository.failReserved(item.id, "[]", NOW))
        assertTrue(repository.closeInput(1001, NOW)); assertFalse(repository.closeInput(1001, NOW))
        assertTrue(repository.failReserved(item.id, "[\"RAW_WRITE_FAILED\"]", NOW))
        val failed = repository.findItem(item.id)!!
        assertEquals(VerificationState.ERROR, failed.state); assertNull(failed.activatedAt); assertNull(failed.outcome)
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_item WHERE activated_at IS NOT NULL", Long::class.java))
        assertEquals("158", jdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE version='158' AND success=1", String::class.java))
    }

    @Test fun `missing RAW reservation reopens without resetting activated outcomes or moving ownership`() {
        run()
        val item = repository.reserveItem(reservation(), NOW)
        val other = repository.reserveItem(reservation("other"), NOW)
        repository.closeInput(item.ownerExecutionId, NOW)
        assertTrue(repository.failReserved(item.id, "[\"REGISTRATION_RAW_MISSING\"]", NOW))
        val resumed = repository.reopenMissingRawReservation(item.id, item.factFingerprint, NOW.plusSeconds(1))
        assertEquals(VerificationState.RESERVED, resumed.state)
        assertNull(resumed.completedAt)
        assertNull(resumed.reasonsJson)
        assertEquals(item.ownerExecutionId, resumed.ownerExecutionId)
        assertEquals(item.snapshotJson, resumed.snapshotJson)
        assertEquals(item.sourceItemKey, resumed.sourceItemKey)
        val active = repository.activateItem(item.id, 1, NOW.plusSeconds(2))
        assertEquals(VerificationState.QUEUED, active.state)
        assertEquals(active, repository.reopenMissingRawReservation(item.id, item.factFingerprint, NOW.plusSeconds(3)))
        assertTrue(repository.failReserved(other.id, "[\"REGISTRATION_IDENTITY_CHANGED\"]", NOW))
        assertEquals(VerificationState.ERROR, repository.reopenMissingRawReservation(other.id, other.factFingerprint, NOW).state)
    }

    private fun replayPending(doc: String): DiscoveryVerificationRepository.ReplayExpected {
        val original = active(doc)
        val lease = claim()
        assertTrue(repository.saveEvidenceAndOutcome(original.id, lease.leaseToken!!, lease.generation,
            result().copy(evidenceJson = """{"evidence":[],"search":{"complete":true},"progress":{"stage":"DONE","page":4},"orcidCompleted":[]}"""), NOW))
        val item = repository.findItem(original.id)!!
        return DiscoveryVerificationRepository.ReplayExpected(item, repository.replayAdmission(doc),
            DiscoveryVerificationRepository.replayEvidence(item.evidenceJson))
    }
    private fun settle() {
        repository.closeInput(1001, NOW)
        jdbc.update("""INSERT INTO task_execution (id,task_type,trigger_type,status,started_at,finished_at)
            VALUES (1001,'EXPERT_DISCOVERY','MANUAL','SUCCESS',?,?)
            ON DUPLICATE KEY UPDATE finished_at=VALUES(finished_at)""", NOW.verificationUtc(), NOW.verificationUtc())
    }
    private fun replay(items: List<DiscoveryVerificationRepository.ReplayExpected>) =
        repository.requeuePendingForEvidenceReplay(1001, items, NOW.plusSeconds(1))

    @Test fun `replay hundred item batch queues once without self blocking and preserves billing and identity`() {
        run()
        val expected = (1..100).map { replayPending("replay-$it") }; settle()
        val beforeRevision = repository.findRun(1001)!!.revision
        assertThrows(IllegalArgumentException::class.java) { replay(expected + expected.first()) }
        val receipts = replay(expected)
        assertEquals(100, receipts.count { it.status == "QUEUED" })
        expected.forEach { e ->
            val next = repository.findItem(e.item.id)!!
            assertEquals(e.item.copy(state = VerificationState.QUEUED, outcome = null,
                qualification = VerificationQualification.NOT_EVALUATED, route = VerificationRoute.NONE,
                completedAt = null, evidenceJson = e.evidenceJson, reasonsJson = "[]",
                generation = e.item.generation + 1, updatedAt = NOW.plusSeconds(1)), next)
        }
        assertTrue(repository.findRun(1001)!!.revision > beforeRevision)
        assertEquals(setOf("STALE_OR_ALREADY_APPLIED"), replay(expected).map { it.status }.toSet())
        val queued = repository.findItem(expected.first().item.id)!!
        val claimed = repository.claimDue(NOW.plusSeconds(1), 120)!!
        assertEquals(queued.generation + 1, claimed.generation)
        assertFalse(repository.saveEvidenceAndOutcome(claimed.id, "old-token", queued.generation - 1, result(), NOW.plusSeconds(1)))
    }

    @Test fun `replay rejects unsettled run changed admissions wrong hashes and wrong owners`() {
        run(); val first = replayPending("cas-1"); val second = replayPending("cas-2")
        assertEquals(setOf("RUN_NOT_SETTLED"), replay(listOf(first, second)).map { it.status }.toSet())
        val queued = active("in-flight"); settle()
        assertEquals("RUN_NOT_SETTLED", replay(listOf(first)).single().status)
        val lease = claim()
        repository.saveEvidenceAndOutcome(queued.id, lease.leaseToken!!, lease.generation, result(), NOW)
        assertEquals("STALE_OR_ALREADY_APPLIED", replay(listOf(first.copy(snapshotSha256 = "0".repeat(64)))).single().status)
        jdbc.update("""INSERT INTO expert_discovery_admission (expert_doc_id,identity_hash,decision,revision,updated_at)
            VALUES (?,?, 'HOLD',1,?)""", first.item.expertDocId, first.item.identityHash, NOW.verificationUtc())
        assertEquals("STALE_OR_ALREADY_APPLIED", replay(listOf(first)).single().status)
        val held = first.copy(admission = repository.replayAdmission(first.item.expertDocId))
        assertEquals("PROTECTED_ADMISSION", replay(listOf(held)).single().status)
        assertThrows(IllegalArgumentException::class.java) { replay(listOf(first.copy(item = first.item.copy(ownerExecutionId = 1002)))) }
        assertEquals("QUEUED", replay(listOf(second)).single().status)
    }

    @Test fun `replay validates entire batch before writes and transaction failures roll back`() {
        run(); val first = replayPending("atomic-1"); val second = replayPending("atomic-2"); settle()
        val revision = repository.findRun(1001)!!.revision
        assertThrows(IllegalArgumentException::class.java) { replay(listOf(first, second.copy(evidenceJson = """{"progress":{"stage":"DECIDE"}}"""))) }
        assertEquals(first.item, repository.findItem(first.item.id))
        assertThrows(IllegalStateException::class.java) {
            TransactionTemplate(manager).executeWithoutResult { replay(listOf(first, second)); error("injected") }
        }
        assertEquals(revision, repository.findRun(1001)!!.revision)
        val results = parallel(2) { replay(listOf(first, second)) }
        assertEquals(2, results.flatten().count { it.status == "QUEUED" })
        assertEquals(2, results.flatten().count { it.status == "STALE_OR_ALREADY_APPLIED" })
    }

    @Test fun `known protection reasons and revision changes remain skipped`() {
        run()
        val protected = replayPending("protected")
        jdbc.update("UPDATE discovery_verification_item SET reasons_json='[\"FACT_CHANGED\"]' WHERE id=?", protected.item.id)
        val changed = repository.findItem(protected.item.id)!!
        val current = protected.copy(item = changed, reasonsSha256 = DiscoveryVerificationRepository.replayHash(changed.reasonsJson))
        settle()
        assertEquals("PROTECTED_REASON", replay(listOf(current)).single().status)
        assertEquals(current.item, repository.findItem(current.item.id))
    }
    private fun detail(lease: VerificationItem, key: String, at: Instant = NOW,
        repo: DiscoveryVerificationRepository = repository) =
        repo.reserveAttemptWithBudget(lease.id, lease.leaseToken!!, lease.generation,
            VerificationAttemptRequest(key, VerificationProvider.APOLLO, VerificationQueryKind.DETAIL, 1, 1,
                """{"personId":"person-1","matchingVersion":2}"""), 1, 1, 1, at)

    @Test fun `persistent DETAIL fault permits only one probe across workers and crashed windows`() {
        val leases = (0..2).map { run(1001L + it); activeForOwner(it) }
        val failed = detail(leases[0], "fault").attemptId!!
        val old = detail(leases[1], "old-in-flight").attemptId!!
        val faultAt = NOW.plusSeconds(1)
        assertTrue(repository.completeAttempt(leases[0].id, leases[0].leaseToken!!, leases[0].generation,
            failed, 422, "APOLLO_CREDITS_EXHAUSTED", "{}", null, faultAt))
        assertTrue(repository.completeAttempt(leases[1].id, leases[1].leaseToken!!, leases[1].generation,
            old, 200, "OK", "{}", null, NOW.plusSeconds(2)))
        val before = repository.findItem(leases[2].id)!!
        val blocked = detail(leases[2], "blocked", NOW.plusSeconds(3))
        assertEquals(VerificationBudgetReason.CREDITS_WAIT, blocked.deferred)
        assertEquals(faultAt.plusSeconds(1800), blocked.retryAt)
        assertEquals(before, repository.findItem(leases[2].id))
        assertEquals(2, leases.sumOf { repository.findAttempts(it.id).size })
        val restarted = DiscoveryVerificationRepository(jdbc)
        val restartResult = TransactionTemplate(manager).execute { detail(leases[2], "restart", NOW.plusSeconds(4), restarted) }!!
        assertEquals(blocked, restartResult)
        val probeAt = faultAt.plusSeconds(1800)
        leases.forEach { assertTrue(repository.renewLease(it.id, it.leaseToken!!, it.generation, NOW.plusSeconds(5), 8000)) }
        val permits = parallel(2) { detail(leases[it], "probe-$it", probeAt) }
        assertEquals(1, permits.count { it.attemptId != null })
        assertEquals(1, permits.count { it.deferred == VerificationBudgetReason.CREDITS_WAIT })
        assertEquals(probeAt.plusSeconds(1800), permits.single { it.deferred != null }.retryAt)
        // An unfinished (crashed) probe consumes the entire window, including after reconstruction.
        assertEquals(VerificationBudgetReason.CREDITS_WAIT, TransactionTemplate(manager).execute {
            detail(leases[2], "crashed-window", probeAt.plusSeconds(1799), restarted)
        }!!.deferred)
        val nextAt = probeAt.plusSeconds(1800)
        val next = detail(leases[2], "next-window", nextAt).attemptId!!
        assertTrue(repository.completeAttempt(leases[2].id, leases[2].leaseToken!!, leases[2].generation,
            next, 200, "OK", "{}", null, nextAt))
        assertNotNull(detail(leases[2], "reopened", nextAt.plusSeconds(1)).attemptId)
        assertEquals(5, leases.sumOf { repository.findAttempts(it.id).size })
    }

    @Test fun `only explicit completed DETAIL credit faults pause and search ORCID remain independent`() {
        run(); active(); val lease = claim()
        val unknown = detail(lease, "unknown").attemptId!!
        repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, unknown,
            422, "APOLLO_HTTP_422_UNCLASSIFIED", "{}", null, NOW)
        val fault = detail(lease, "explicit").attemptId!!
        repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, fault,
            422, "APOLLO_CREDITS_EXHAUSTED", "{}", null, NOW)
        assertEquals(VerificationBudgetReason.CREDITS_WAIT, detail(lease, "no-detail").deferred)
        listOf(VerificationProvider.APOLLO to VerificationQueryKind.BROAD, VerificationProvider.ORCID to VerificationQueryKind.ORCID).forEach { (provider, kind) ->
            assertNotNull(repository.reserveAttemptWithBudget(lease.id, lease.leaseToken!!, lease.generation,
                VerificationAttemptRequest("continue-$provider", provider, kind, 1, 1, "{}"), 1, 1, 100, NOW).attemptId)
        }
        val later = NOW.plusSeconds(1800)
        repository.renewLease(lease.id, lease.leaseToken!!, lease.generation, NOW, 4000)
        val probe = detail(lease, "not-ok", later).attemptId!!
        repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, probe, 200, "RESPONSE_INVALID", "{}", null, later)
        assertEquals(VerificationBudgetReason.CREDITS_WAIT, detail(lease, "still-blocked", later.plusSeconds(1)).deferred)
    }

    private fun recoveryError(doc: String, code: String = "REQUEST_INVALID"): DiscoveryVerificationRepository.ReplayExpected {
        val snapshot = ruleSnapshot().copy(identityHash = "a".repeat(64), factFingerprint = "b".repeat(64))
        val mapper = DiscoveryVerificationReplayTool.mapper
        val item = repository.reserveItem(reservation(doc).copy(snapshotJson = mapper.writeValueAsString(snapshot)), NOW)
        repository.activateItem(item.id, 1, NOW)
        val lease = claim()
        val attempt = detail(lease, "error-$doc").attemptId!!
        repository.completeAttempt(item.id, lease.leaseToken!!, lease.generation, attempt, 422, code, "{}", null, NOW)
        val candidate = ApolloCandidate("person-1", "Ada", null, "L**", null, null, null)
        val evidence = mapper.writeValueAsString(VerificationWorkerEvidence(
            search = ApolloSearchEvidence(candidates = listOf(candidate), complete = true, matchingVersion = 2, queryNames = setOf("Ada Lee")),
            progress = VerificationProgress(stage = "APOLLO_SEARCH", queryIndex = 1, complete = true, candidateIds = listOf("person-1")),
            queries = listOf(ApolloSearchQuery("Ada Lee")), ruleVersion = 1))
        repository.saveFailure(item.id, lease.leaseToken!!, lease.generation,
            VerificationResult(VerificationState.ERROR, null, VerificationQualification.NOT_EVALUATED, VerificationRoute.NONE,
                evidence, """["$code"]"""), 0, NOW)
        return repository.findItem(item.id)!!.let { DiscoveryVerificationRepository.ReplayExpected(it, null, it.evidenceJson!!) }
    }
    private fun recover(items: List<DiscoveryVerificationRepository.ReplayExpected>) =
        repository.requeueErrorsForCreditRecovery(1001, items, NOW.plusSeconds(1))

    @Test fun `error recovery CAS preserves original cursors billing attempts and run ownership`() {
        run(); val first = recoveryError("error-1"); val second = recoveryError("error-2", "APOLLO_HTTP_422_UNCLASSIFIED")
        val oldAttempts = listOf(first, second).associate { it.item.id to repository.findAttempts(it.item.id) }
        assertEquals(setOf("RUN_NOT_SETTLED"), recover(listOf(first, second)).map { it.status }.toSet())
        settle()
        assertEquals("INELIGIBLE", replay(listOf(first.copy(evidenceJson = DiscoveryVerificationRepository.replayEvidence(first.evidenceJson)))).single().status)
        assertThrows(IllegalArgumentException::class.java) { recover(List(101) { first }) }
        assertEquals("STALE_OR_ALREADY_APPLIED", recover(listOf(first.copy(evidenceSha256 = "0".repeat(64)))).single().status)
        val receipts = parallel(2) { recover(listOf(first, second)) }.flatten()
        assertEquals(2, receipts.count { it.status == "QUEUED" })
        assertEquals(2, receipts.count { it.status == "STALE_OR_ALREADY_APPLIED" })
        listOf(first, second).forEach { expected ->
            val next = repository.findItem(expected.item.id)!!
            assertEquals(expected.item.copy(state = VerificationState.QUEUED, completedAt = null, reasonsJson = "[]",
                generation = expected.item.generation + 1, updatedAt = NOW.plusSeconds(1)), next)
            assertEquals(oldAttempts[next.id], repository.findAttempts(next.id))
        }
        val lease = claim(NOW.plusSeconds(1))
        assertNotNull(detail(lease, "new-http", NOW.plusSeconds(1)).attemptId)
        assertEquals(first.item.requestCount + 1, repository.findItem(lease.id)!!.requestCount)
    }

    @Test fun `error recovery rejects manual admissions reasons damaged cursors and stale manifests without writes`() {
        run()
        val initial = (1..9).map { recoveryError("reject-$it") }
        jdbc.update("""INSERT INTO expert_discovery_admission (expert_doc_id,identity_hash,decision,revision,updated_at)
            VALUES (?,?, 'HOLD',1,?)""", initial[0].item.expertDocId, initial[0].item.identityHash, NOW.verificationUtc())
        jdbc.update("UPDATE discovery_verification_item SET reasons_json='[\"FACT_CHANGED\"]' WHERE id=?", initial[1].item.id)
        jdbc.update("UPDATE discovery_verification_item SET evidence_json='broken' WHERE id=?", initial[2].item.id)
        listOf(3 to "DECIDE", 4 to "LOCAL_EVIDENCE", 5 to "PROJECT").forEach { (index, stage) ->
            jdbc.update("UPDATE discovery_verification_item SET evidence_json=JSON_SET(evidence_json,'$.progress.stage',?) WHERE id=?", stage, initial[index].item.id)
        }
        jdbc.update("UPDATE discovery_verification_item SET evidence_json=JSON_REMOVE(evidence_json,'$.queries') WHERE id=?", initial[6].item.id)
        jdbc.update("UPDATE discovery_verification_item SET evidence_json=JSON_SET(evidence_json,'$.search.detailsCompleted',JSON_ARRAY('person-1')) WHERE id=?", initial[7].item.id)
        jdbc.update("UPDATE discovery_verification_attempt SET result_code='CONFIG_AUTH' WHERE item_id=?", initial[8].item.id)
        settle()
        val current = initial.map { old -> repository.findItem(old.item.id)!!.let {
            DiscoveryVerificationRepository.ReplayExpected(it, repository.replayAdmission(it.expertDocId), it.evidenceJson!!)
        } }
        val beforeRevision = repository.findRun(1001)!!.revision
        assertEquals("STALE_OR_ALREADY_APPLIED", recover(listOf(initial[0])).single().status)
        val receipts = recover(current)
        assertEquals(listOf("PROTECTED_ADMISSION", "PROTECTED_REASON") + List(7) { "INELIGIBLE" }, receipts.map { it.status })
        assertEquals(beforeRevision, repository.findRun(1001)!!.revision)
        current.forEach { assertEquals(it.item, repository.findItem(it.item.id)) }
    }

    @Test fun `successful detail lookup is owner scoped batched parsed and read only`() {
        run(); run(1002)
        val first = active("lookup-first")
        val other = repository.reserveItem(reservation("lookup-other", owner = 1002), NOW)
        val mapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        fun attempt(key: String, personId: String, item: Long = first.id, status: Int = 200, code: String = "OK",
            response: String = mapper.writeValueAsString(ApolloCandidate(personId, "Ada", "Lee", null, "Ada Lee", "Professor", null)),
            completed: Boolean = true, provider: String = "APOLLO", kind: String = "DETAIL", hash: String? = "e".repeat(64)) {
            jdbc.update("""INSERT INTO discovery_verification_attempt
                (item_id,request_key,provider,query_kind,page_number,attempt_number,requested_at,completed_at,http_status,
                 result_code,request_json,response_json,response_sha256) VALUES (?,?,?,?,1,1,?,?,?,?,?,?,?)""",
                item, key, provider, kind, NOW.verificationUtc(), if (completed) NOW.verificationUtc() else null,
                status, code, mapper.writeValueAsString(mapOf("personId" to personId, "matchingVersion" to 2)), response, hash)
        }
        attempt("ok", "shared")
        attempt("duplicate-success", "shared")
        attempt("other-run", "outside", item = other.id)
        attempt("id-conflict", "mismatch", response = mapper.writeValueAsString(ApolloCandidate("different", null, null, null, null, null, null)))
        attempt("malformed", "malformed", response = "{broken")
        attempt("provider-error", "failed", status = 422, code = "REQUEST_INVALID")
        attempt("unacknowledged", "inflight", completed = false)
        attempt("not-detail", "search", kind = "BROAD")
        attempt("not-apollo", "orcid", provider = "ORCID")
        attempt("not-ok", "not-ok", code = "RESPONSE_INVALID")
        attempt("no-hash", "no-hash", hash = null)
        attempt("last-batch", "last")
        val before = repository.findAttempts(first.id)
        val runBefore = repository.findRun(1001)
        val itemBefore = repository.findItem(first.id)
        val ids = listOf("shared", "outside", "mismatch", "malformed", "failed", "inflight", "search", "orcid", "not-ok", "no-hash") +
            (1..500).map { "absent-$it" } + "last"
        val found = repository.findSuccessfulDetails(1001, ids)
        assertEquals(setOf("shared", "last"), found.keys)
        assertEquals(before.first { it.requestKey == "ok" }, found["shared"])
        assertEquals("e".repeat(64), found["shared"]!!.responseSha256)
        assertEquals(setOf("outside"), repository.findSuccessfulDetails(1002, listOf("shared", "outside")).keys)
        assertTrue(repository.findSuccessfulDetails(1001, emptyList()).isEmpty())
        assertEquals(before, repository.findAttempts(first.id))
        assertEquals(runBefore, repository.findRun(1001)); assertEquals(itemBefore, repository.findItem(first.id))
    }
    private fun recheckRun(id: Long, mode: VerificationMode = VerificationMode.ENFORCE): VerificationRun {
        jdbc.update("""INSERT INTO task_execution (id,task_type,trigger_type,status,started_at)
            VALUES (?,'DISCOVERY_RECHECK_PREPARE','MANUAL','RUNNING',?)""", id, NOW.verificationUtc())
        return repository.createRecheckRun(id, mode, false, "{}",
            RecheckSpec("fixture", "request-$id", """{"docIds":["doc-1"]}""",
                RecheckEvidenceMode.REUSE, NOW, "fixture-code", "fixture-parser"), NOW)
    }

    private fun phase(id: Long, phase: RecheckPhase): Boolean {
        val run = repository.findRun(id)!!
        val hash = repository.recheck(run).control.scopeHash ?: if (phase == RecheckPhase.READY) repository.recheckScopeHash(id) else null
        return repository.compareAndSetRecheckControl(id, run.revision, RecheckControl(phase, hash), NOW)
    }

    private fun freeze(id: Long) {
        assertTrue(phase(id, RecheckPhase.READY))
        assertTrue(phase(id, RecheckPhase.RUNNING))
    }

    @Test fun `V158 migration preserves every old field and adds only ordinary defaults`() {
        Mysql().withDatabaseName("old_verification").withUsername("test").withPassword("test").use { old ->
            old.start()
            fun flyway(target: String) = org.flywaydb.core.Flyway.configure()
                .dataSource(old.jdbcUrl, old.username, old.password).placeholderReplacement(false).target(target).load()
            flyway("158").migrate()
            val oldJdbc = JdbcTemplate(org.springframework.jdbc.datasource.DriverManagerDataSource(old.jdbcUrl, old.username, old.password))
            oldJdbc.update("""INSERT INTO discovery_verification_run
                (execution_id,mode,policy_version,apollo_requested,settings_json,created_at,updated_at)
                VALUES (42,'ENFORCE',?,1,'{\"frozen\":true}',?,?)""",
                VerificationMode.ENFORCE.policyVersion, NOW.verificationUtc(), NOW.verificationUtc())
            oldJdbc.update("""INSERT INTO discovery_verification_item
                (id,owner_execution_id,expert_doc_id,identity_hash,policy_version,source_name,source_item_key,batch_number,
                snapshot_json,fact_fingerprint,evidence_json,reasons_json,request_count,created_at,updated_at)
                VALUES (123,42,'legacy',?,?,'ORCID','old-source',0,'{\"old\":true}',?,
                '{\"original\":\"evidence\"}','[\"OLD\"]',17,?,?)""",
                "a".repeat(64), VerificationMode.ENFORCE.policyVersion, "b".repeat(64), NOW.verificationUtc(), NOW.verificationUtc())
            oldJdbc.update("""INSERT INTO discovery_verification_attempt
                (item_id,request_key,provider,query_kind,page_number,attempt_number,requested_at,result_code,request_json,response_json,response_sha256)
                VALUES (123,'old-http','APOLLO','BROAD',1,1,?,'OK','{}','{\"raw\":\"original\"}',?)""",
                NOW.verificationUtc(), "c".repeat(64))
            val beforeRun = oldJdbc.queryForMap("SELECT * FROM discovery_verification_run")
            val beforeItem = oldJdbc.queryForMap("SELECT * FROM discovery_verification_item")
            val beforeAttempt = oldJdbc.queryForMap("SELECT * FROM discovery_verification_attempt")
            flyway("161").migrate()
            assertEquals(beforeRun, oldJdbc.queryForMap("SELECT * FROM discovery_verification_run").filterKeys { it != "recheck_json" })
            assertEquals(beforeItem, oldJdbc.queryForMap("SELECT * FROM discovery_verification_item").filterKeys { it != "review_epoch" })
            assertEquals(beforeAttempt, oldJdbc.queryForMap("SELECT * FROM discovery_verification_attempt"))
            val repo = DiscoveryVerificationRepository(oldJdbc)
            assertNull(repo.findRun(42)!!.recheckJson)
            assertEquals(0L, repo.findItem(123)!!.reviewEpoch)
            assertEquals(17, repo.findItem(123)!!.requestCount)
            assertEquals(0L, oldJdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_step", Long::class.java))
        }
    }

    @Test fun `ordinary identity and two real recheck epochs are independent and retry is immutable`() {
        run()
        val ordinary = repository.reserveItem(reservation(), NOW)
        jdbc.update("UPDATE discovery_verification_item SET request_count=9,evidence_json='{\"old\":true}' WHERE id=?", ordinary.id)
        val before = repository.findItem(ordinary.id)!!
        recheckRun(2001); recheckRun(2002)
        val first = parallel(10) { repository.reserveRecheckItem(reservation(owner = 2001), NOW).id }
        val second = repository.reserveRecheckItem(reservation(owner = 2002), NOW)
        assertEquals(1, first.distinct().size)
        assertEquals(3, setOf(ordinary.id, first.first(), second.id).size)
        assertEquals(2001L, repository.findItem(first.first())!!.reviewEpoch)
        assertEquals(2002L, second.reviewEpoch)
        assertEquals(before, repository.reserveItem(reservation(), NOW))
        assertEquals(before, repository.findItem(before.id))
        assertEquals(listOf(before), repository.findItemsByDocIds(listOf("doc-1")))
        assertEquals(3, repository.findHistoryByDocIds(listOf("doc-1")).size)
        assertEquals(listOf(before), repository.listReserved(100))
        assertTrue(repository.readReserved(2001, 100).isEmpty())
        assertFalse(repository.failReserved(second.id, "[]", NOW))
        assertThrows(IllegalArgumentException::class.java) {
            repository.reserveRecheckItem(reservation(owner = 2001).copy(snapshotJson = "{\"changed\":true}"), NOW)
        }
        assertThrows(IllegalArgumentException::class.java) { repository.reserveItem(reservation(owner = 2001), NOW) }
        assertThrows(IllegalArgumentException::class.java) { repository.reserveRecheckItem(reservation(), NOW) }
        assertTrue(repository.findSteps(second.id).isEmpty())
        val expected = DiscoveryVerificationRepository.ReplayExpected(second, null, "{}")
        assertThrows(IllegalArgumentException::class.java) {
            repository.requeuePendingForEvidenceReplay(2002, listOf(expected), NOW)
        }
        assertThrows(IllegalArgumentException::class.java) {
            repository.requeueErrorsForCreditRecovery(2002, listOf(expected), NOW)
        }
    }

    @Test fun `frozen spec scope CAS and parallel claims cannot execute preparing or ready inputs`() {
        val initial = recheckRun(2001)
        val spec = repository.recheck(initial).spec
        assertEquals(initial, repository.createRecheckRun(2001, VerificationMode.ENFORCE, false, "{}", spec, NOW))
        val conflict = assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            repository.createRecheckRun(2001, VerificationMode.ENFORCE, false, "{}", spec.copy(actor = "rewritten"), NOW)
        }
        assertEquals(org.springframework.http.HttpStatus.CONFLICT, conflict.status)
        val item = repository.reserveRecheckItem(reservation(owner = 2001), NOW)
        assertNull(repository.claimDue(NOW, 120))
        assertThrows(IllegalArgumentException::class.java) { repository.activateItem(item.id, 1, NOW) }
        assertTrue(repository.findSteps(item.id).isEmpty())
        val hash = repository.recheckScopeHash(2001)
        assertEquals(hash, repository.recheckScopeHash(2001))
        val revision = repository.findRun(2001)!!.revision
        assertEquals(1, parallel(10) {
            repository.compareAndSetRecheckControl(2001, revision, RecheckControl(RecheckPhase.READY, hash), NOW)
        }.count { it })
        assertTrue(repository.findRun(2001)!!.inputClosed)
        assertEquals(VerificationState.RESERVED, repository.findItem(item.id)!!.state)
        assertTrue(repository.findSteps(item.id).isEmpty())
        assertTrue(repository.readReserved(2001, 100).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { repository.activateItem(item.id, 1, NOW) }
        assertNull(repository.claimDue(NOW, 120))
        assertFalse(repository.compareAndSetRecheckControl(2001, revision, RecheckControl(RecheckPhase.RUNNING, hash), NOW))
        assertThrows(IllegalArgumentException::class.java) {
            repository.compareAndSetRecheckControl(2001, repository.findRun(2001)!!.revision,
                RecheckControl(RecheckPhase.RUNNING, "d".repeat(64)), NOW)
        }
        assertTrue(phase(2001, RecheckPhase.RUNNING))
        assertNull(repository.claimDue(NOW, 120))
        assertEquals(listOf(item.id), repository.readReserved(2001, 100).map { it.id })
        val activated = repository.activateItem(item.id, 1, NOW)
        val steps = repository.findSteps(item.id)
        assertEquals((1..8).toList(), steps.map { it.stepNo })
        assertTrue(steps.all { it.state == VerificationStepState.NOT_STARTED && it.attemptNo == 1 })
        assertEquals(activated, repository.activateItem(item.id, 99, NOW))
        assertEquals(steps, repository.findSteps(item.id))
        val leases = parallel(10) { repository.claimDue(NOW, 120) }.filterNotNull()
        assertEquals(1, leases.size)
        assertEquals(item.id, leases.single().id)
        assertEquals(spec, repository.recheck(repository.findRun(2001)!!).spec)
        assertEquals(item.id, repository.reserveRecheckItem(reservation(owner = 2001), NOW).id)
        assertThrows(IllegalArgumentException::class.java) {
            repository.reserveRecheckItem(reservation("late", 2001), NOW)
        }
    }

    @Test fun `business reads exclude audit queued pending rechecks and include only committed new facts`() {
        run()
        active()
        val original = claim()
        val clear = VerificationResult(VerificationState.COMPLETED, VerificationOutcome.DIRECT_CLEAR,
            VerificationQualification.MET, VerificationRoute.DIRECT, "{}", "[]", admissionRevision = 1,
            projectionState = VerificationProjection.PROJECTED)
        assertTrue(repository.saveEvidenceAndOutcome(original.id, original.leaseToken!!, original.generation, clear, NOW))
        recheckRun(2001, VerificationMode.AUDIT)
        val audit = repository.reserveRecheckItem(reservation(owner = 2001, mode = VerificationMode.AUDIT), NOW)
        recheckRun(2002)
        val enforce = repository.reserveRecheckItem(reservation(owner = 2002), NOW)
        assertEquals(listOf(original.id), repository.findItemsByDocIds(listOf("doc-1")).map { it.id })
        freeze(2001)
        repository.activateItem(audit.id, 1, NOW)
        val auditLease = claim()
        assertTrue(repository.saveEvidenceAndOutcome(audit.id, auditLease.leaseToken!!, auditLease.generation,
            clear.copy(admissionRevision = null, projectionState = VerificationProjection.NOT_REQUIRED), NOW))
        freeze(2002)
        repository.activateItem(enforce.id, 1, NOW)
        val enforceLease = claim()
        assertTrue(repository.saveEvidenceAndOutcome(enforce.id, enforceLease.leaseToken!!, enforceLease.generation, result(), NOW))
        assertEquals(listOf(original.id), repository.findItemsByDocIds(listOf("doc-1")).map { it.id })
        assertEquals(3, repository.findHistoryByDocIds(listOf("doc-1")).size)
        recheckRun(2003)
        val committed = repository.reserveRecheckItem(reservation(owner = 2003), NOW)
        freeze(2003); repository.activateItem(committed.id, 1, NOW)
        val lease = claim()
        TransactionTemplate(manager).executeWithoutResult {
            assertTrue(repository.saveEvidenceAndOutcome(committed.id, lease.leaseToken!!, lease.generation,
                clear.copy(admissionRevision = null, projectionState = VerificationProjection.NOT_REQUIRED), NOW))
            assertEquals(listOf(original.id), repository.findItemsByDocIds(listOf("doc-1")).map { it.id })
            repository.attachAdmission(committed.id, 2, NOW)
        }
        assertEquals(listOf(original.id, committed.id), repository.findItemsByDocIds(listOf("doc-1")).map { it.id })
        assertEquals(4, repository.findHistoryByDocIds(listOf("doc-1")).size)
        recheckRun(2004, VerificationMode.AUDIT)
        val onlyAudit = repository.reserveRecheckItem(reservation("only-audit", 2004, VerificationMode.AUDIT), NOW)
        assertEquals(VerificationContext.UNMANAGED, repository.findManagedContexts(listOf("only-audit"))["only-audit"])
        assertEquals(listOf(onlyAudit), repository.findHistoryByDocIds(listOf("only-audit")))
    }

    @Test fun `eight independent step slots append retries and reject terminal rewrites`() {
        recheckRun(2001)
        val item = repository.reserveRecheckItem(reservation(owner = 2001), NOW)
        freeze(2001); repository.activateItem(item.id, 1, NOW)
        val lease = claim()
        for (number in 1..8) {
            val step = repository.beginStep(item.id, lease.leaseToken!!, lease.generation, number,
                "{\"step\":$number}", "{\"parser\":\"frozen\"}", NOW)!!
            assertEquals(DiscoveryVerificationRepository.replayHash("{\"step\":$number}"), step.inputHash)
            assertThrows(IllegalStateException::class.java) {
                repository.beginStep(item.id, lease.leaseToken!!, lease.generation, number, "{}", "{}", NOW)
            }
            assertTrue(repository.finishStep(item.id, lease.leaseToken!!, lease.generation, step.id,
                VerificationStepState.SUCCESS, "{\"saved\":true}", "[]", NOW))
            assertFalse(repository.finishStep(item.id, lease.leaseToken!!, lease.generation, step.id,
                VerificationStepState.ERROR, null, "[\"late\"]", NOW))
        }
        val before = repository.findSteps(item.id)
        assertEquals((1..8).toList(), before.map { it.stepNo })
        val retry = repository.beginStep(item.id, lease.leaseToken!!, lease.generation, 3, "{\"retry\":true}", "{}", NOW)!!
        assertEquals(2, retry.attemptNo)
        assertEquals(before, repository.findSteps(item.id).filter { it.attemptNo == 1 })
        val invalidStep = assertThrows(org.springframework.jdbc.UncategorizedSQLException::class.java) {
            jdbc.update("""INSERT INTO discovery_verification_step (item_id,step_no,attempt_no,state,created_at)
                VALUES (?,9,1,'NOT_STARTED',?)""", item.id, NOW.verificationUtc())
        }
        assertEquals(3819, invalidStep.sqlException.errorCode)
        assertThrows(org.springframework.dao.DuplicateKeyException::class.java) {
            jdbc.update("""INSERT INTO discovery_verification_step (item_id,step_no,attempt_no,state,created_at)
                VALUES (?,1,1,'NOT_STARTED',?)""", item.id, NOW.verificationUtc())
        }
        val invalidTime = assertThrows(org.springframework.jdbc.UncategorizedSQLException::class.java) {
            jdbc.update("UPDATE discovery_verification_step SET finished_at=? WHERE id=?", NOW.verificationUtc(), retry.id)
        }
        assertEquals(3819, invalidTime.sqlException.errorCode)
    }

    @Test fun `cancellation blocks late external completion new admission and ordinary recovery but keeps committed projection`() {
        recheckRun(2001)
        val items = (1..3).map {
            repository.reserveRecheckItem(reservation("cancel-$it", 2001), NOW)
        }
        freeze(2001)
        items.forEach { repository.activateItem(it.id, 1, NOW) }
        val first = claim()
        val clear = VerificationResult(VerificationState.COMPLETED, VerificationOutcome.DIRECT_CLEAR,
            VerificationQualification.MET, VerificationRoute.DIRECT, "{}", "[]",
            admissionRevision = 7, projectionState = VerificationProjection.PENDING)
        assertTrue(repository.saveEvidenceAndOutcome(first.id, first.leaseToken!!, first.generation, clear, NOW))
        val running = claim()
        val step = repository.beginStep(running.id, running.leaseToken!!, running.generation, 2, "{}", "{}", NOW)!!
        val attempt = detail(running, "blocked-http").attemptId!!
        val released = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val late = pool.submit(Callable {
                released.await()
                repository.completeAttempt(running.id, running.leaseToken!!, running.generation,
                    attempt, 200, "OK", "{}", null, NOW)
            })
            assertTrue(phase(2001, RecheckPhase.CANCELLING))
            released.countDown()
            assertFalse(late.get(30, TimeUnit.SECONDS))
        } finally { released.countDown(); pool.shutdownNow() }
        assertFalse(repository.renewLease(running.id, running.leaseToken!!, running.generation, NOW, 120))
        assertEquals(VerificationBudgetReason.LEASE_LOST, detail(running, "after-cancel").deferred)
        assertFalse(repository.saveEvidenceAndOutcome(running.id, running.leaseToken!!, running.generation, clear, NOW))
        assertThrows(IllegalStateException::class.java) {
            TransactionTemplate(manager).executeWithoutResult { repository.lockForCommit(running.id) }
        }
        assertFalse(repository.cancelRecheckItem(first.id, NOW))
        items.filter { it.id != first.id }.forEach { assertTrue(repository.cancelRecheckItem(it.id, NOW)) }
        assertTrue(phase(2001, RecheckPhase.CANCELLED))
        assertNull(repository.claimDue(NOW.plusSeconds(200), 120))
        assertTrue(repository.listReserved(100).isEmpty())
        assertTrue(repository.readReserved(2001, 100).isEmpty())
        assertEquals(VerificationStepState.CANCELLED, repository.findSteps(running.id).single { it.id == step.id }.state)
        val cancelled = repository.findItem(running.id)!!
        assertEquals(VerificationState.CANCELLED, cancelled.state)
        assertNull(cancelled.outcome); assertNull(cancelled.admissionRevision); assertNotNull(cancelled.completedAt)
        assertEquals(7L, repository.findItem(first.id)!!.admissionRevision)
        assertTrue(repository.markProjection(first.id, 7, VerificationProjection.PROJECTED, null, NOW))
        val counts = repository.reportingCounts(VerificationReportFilter(2001)).getValue(0L)
        assertEquals(2L, counts.cancelled); assertEquals(0L, counts.errors); assertEquals(0L, counts.queued)
        assertEquals(1L, counts.autoAdmitted)
        assertEquals(2L, repository.reportingRecordTotal(VerificationReportFilter(2001, result = "CANCELLED")))
        val spec = repository.recheck(repository.findRun(2001)!!).spec
        assertEquals(RecheckEvidenceMode.REUSE, spec.evidenceMode)
    }

    @Test fun `interrupted control prevents fresh requests and attach but never removes old admission`() {
        recheckRun(2001)
        val item = repository.reserveRecheckItem(reservation(owner = 2001), NOW)
        freeze(2001); repository.activateItem(item.id, 1, NOW)
        val lease = claim()
        assertTrue(phase(2001, RecheckPhase.INTERRUPTED))
        assertEquals(VerificationBudgetReason.LEASE_LOST, detail(lease, "interrupted").deferred)
        assertThrows(IllegalStateException::class.java) {
            TransactionTemplate(manager).executeWithoutResult { repository.attachAdmission(item.id, 3, NOW) }
        }
        assertNull(repository.claimDue(NOW.plusSeconds(121), 120))
        assertTrue(repository.cancelRecheckItem(item.id, NOW))
        assertEquals(VerificationState.CANCELLED, repository.findItem(item.id)!!.state)
    }

    @Test fun `prepare named lock serializes current uuid registration and releases only after transaction`() {
        val key = java.util.UUID.randomUUID().toString()
        val registrations = parallel(8) { index ->
            repository.registerRecheck(key) {
                val id = 5001L + index
                jdbc.update("""INSERT INTO task_execution (id,task_type,trigger_type,status,started_at)
                    VALUES (?,'DISCOVERY_RECHECK_PREPARE','MANUAL','RUNNING',?)""", id, NOW.verificationUtc())
                repository.createRecheckRun(id, VerificationMode.AUDIT, false, "{}",
                    RecheckSpec("fixture", key, "{}", RecheckEvidenceMode.REUSE, NOW, "v", "v"), NOW)
            }
        }
        assertEquals(1, registrations.count { it.second })
        assertEquals(1, registrations.map { it.first.executionId }.distinct().size)
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM task_execution", Long::class.java))
        assertNull(jdbc.queryForObject("SELECT IS_USED_LOCK('discovery_recheck_prepare')", Long::class.java))
        assertThrows(IllegalStateException::class.java) {
            TransactionTemplate(manager).executeWithoutResult {
                repository.registerRecheck(key) { error("must find current row") }
                assertNotNull(jdbc.queryForObject("SELECT IS_USED_LOCK('discovery_recheck_prepare')", Long::class.java))
                error("rollback")
            }
        }
        assertNull(jdbc.queryForObject("SELECT IS_USED_LOCK('discovery_recheck_prepare')", Long::class.java))
        assertThrows(IllegalArgumentException::class.java) { repository.registerRecheck("%") { error("unreachable") } }
    }

    @Test fun `prepare busy is database scoped and failed registration leaves no executable orphan`() {
        jdbc.dataSource!!.connection.use { connection ->
            connection.createStatement().use { it.execute("SELECT GET_LOCK('discovery_recheck_prepare',1)") }
            try {
                val error = assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
                    repository.registerRecheck(java.util.UUID.randomUUID().toString()) { error("must not execute") }
                }
                assertEquals("PREPARE_BUSY", error.reason)
            } finally { connection.createStatement().use { it.execute("SELECT RELEASE_LOCK('discovery_recheck_prepare')") } }
        }
        assertThrows(IllegalStateException::class.java) {
            repository.registerRecheck(java.util.UUID.randomUUID().toString()) {
                recheckRun(5101)
                error("run binding failure")
            }
        }
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM task_execution", Long::class.java))
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_run", Long::class.java))
    }

    @Test fun `atomic start activates frozen roster once and preserves accepted revision across worker changes`() {
        recheckRun(5201)
        val items = (1..3).map { repository.reserveRecheckItem(reservation("fixed-$it", 5201), NOW) }
        assertTrue(phase(5201, RecheckPhase.READY))
        val ready = repository.findRun(5201)!!
        val hash = repository.recheck(ready).control.scopeHash!!
        val started = parallel(8) { repository.startRecheck(5201, hash, ready.revision, NOW) }
        assertTrue(started.all { repository.recheck(it).control.phase == RecheckPhase.RUNNING })
        assertEquals(24L, jdbc.queryForObject("SELECT COUNT(*) FROM discovery_verification_step", Long::class.java))
        assertEquals(3L, repository.recheckCounts(5201).queued)
        val lease = claim()
        assertEquals(hash, repository.recheckScopeHash(5201))
        assertEquals(VerificationState.RUNNING, repository.findItem(lease.id)!!.state)
        assertEquals(repository.findRun(5201), repository.startRecheck(5201, hash, ready.revision, NOW))
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            repository.startRecheck(5201, hash, ready.revision + 1, NOW)
        }
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            repository.startRecheck(5201, "e".repeat(64), ready.revision, NOW)
        }
        val cancelled = repository.cancelRecheck(5201, NOW)
        assertEquals(RecheckPhase.CANCELLED, repository.recheck(cancelled).control.phase)
        assertEquals(3L, repository.recheckCounts(5201).cancelled)
        assertEquals(items.map { it.id }.toSet(), repository.recheckItems(5201, 0, 20).second.map { it.id }.toSet())
        assertFalse(repository.renewLease(lease.id, lease.leaseToken!!, lease.generation, NOW, 120))
    }

    @Test fun `prepare interruption is not ready while running lease recovery retains hash attempts and terminal counts`() {
        recheckRun(5301)
        repository.reserveRecheckItem(reservation(owner = 5301), NOW)
        jdbc.update("UPDATE task_execution SET status='INTERRUPTED' WHERE id=5301")
        repository.reconcileRecheck(5301, NOW)
        val interrupted = repository.findRun(5301)!!
        assertEquals(RecheckPhase.INTERRUPTED, repository.recheck(interrupted).control.phase)
        assertFalse(interrupted.inputClosed)
        assertNull(repository.claimDue(NOW, 120))
        recheckRun(5302)
        val row = repository.reserveRecheckItem(reservation("running-recovery", 5302), NOW)
        assertTrue(phase(5302, RecheckPhase.READY))
        val ready = repository.findRun(5302)!!
        val hash = repository.recheck(ready).control.scopeHash!!
        repository.startRecheck(5302, hash, ready.revision, NOW)
        val first = claim()
        assertNotNull(detail(first, "recovery-request").attemptId)
        repository.reconcileRecheck(5302, NOW)
        val second = repository.claimDue(NOW.plusSeconds(121), 120)!!
        assertEquals(first.id, second.id); assertEquals(1, second.requestCount)
        assertNotEquals(first.leaseToken, second.leaseToken)
        assertEquals(hash, repository.recheck(repository.findRun(5302)!!).control.scopeHash)
        assertTrue(repository.saveEvidenceAndOutcome(row.id, second.leaseToken!!, second.generation, result(), NOW.plusSeconds(121)))
        repository.reconcileRecheck(5302, NOW.plusSeconds(121))
        assertEquals(RecheckPhase.COMPLETED, repository.recheck(repository.findRun(5302)!!).control.phase)
        val counts = repository.recheckCounts(5302)
        assertEquals(counts.total, counts.processed + counts.queued + counts.errors + counts.cancelled)
        assertEquals(1L, counts.processed)
        assertEquals(mapOf("running-recovery" to 5302L), repository.latestRechecks(listOf("running-recovery")))
    }
    @Test fun `recheck read counts partition queued and keep protected as overlapping diagnostic`() {
        recheckRun(5401)
        val states = listOf("RESERVED", "QUEUED", "RETRY_WAIT", "RUNNING", "COMPLETED", "ERROR", "CANCELLED")
        states.forEachIndexed { index, state ->
            val item = repository.reserveRecheckItem(reservation("counts-$index", 5401), NOW)
            jdbc.update("UPDATE discovery_verification_item SET state=?,reasons_json=? WHERE id=?",
                state, if (index in listOf(0, 4, 6)) "[\"REVIEW_PROTECTED\",\"CONTACT_PROTECTED\"]" else "[]", item.id)
        }
        val before = jdbc.queryForList("SELECT * FROM discovery_verification_item WHERE owner_execution_id=? ORDER BY id", 5401)
        val counts = repository.recheckCounts(5401)
        assertEquals(7L, counts.total)
        assertEquals(3L, counts.pending)
        assertEquals(1L, counts.processing)
        assertEquals(counts.queued, counts.pending + counts.processing)
        assertEquals(3L, counts.protected, "multiple protection reasons count a person once, including terminal rows")
        assertEquals(counts.total, counts.processed + counts.queued + counts.errors + counts.cancelled)
        assertEquals(before, jdbc.queryForList("SELECT * FROM discovery_verification_item WHERE owner_execution_id=? ORDER BY id", 5401),
            "counts must not write or recalculate admission")
        assertEquals(0L, repository.recheckCounts(5402).protected)
        assertEquals(0L, repository.recheckCounts(5402).pending)
    }
    @Test fun `scope hash preserves legacy JSON bytes including unicode escaping and numeric epoch`() {
        recheckRun(5900)
        val mapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        assertEquals(DiscoveryVerificationRepository.replayHash("[]"), repository.recheckScopeHash(5900))
        val unicode = "中文 é 𝄞 😀" + '\n' + '\t' + '\\' + '\"'
        listOf("z", "a", "b").forEach { doc ->
            repository.reserveRecheckItem(reservation(doc,5900).copy(snapshotJson=mapper.writeValueAsString(mapOf("evidence" to unicode))), NOW)
        }
        val rows = jdbc.query("""SELECT expert_doc_id,identity_hash,policy_version,review_epoch,snapshot_json,fact_fingerprint
            FROM discovery_verification_item WHERE owner_execution_id=5900 ORDER BY expert_doc_id,identity_hash,policy_version,review_epoch""",
            org.springframework.jdbc.core.RowMapper { rs, _ -> listOf(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getString(5),rs.getString(6)) })
        val expected = DiscoveryVerificationRepository.replayHash(mapper.writeValueAsString(rows))
        assertEquals(expected, repository.recheckScopeHash(5900))
        val before = repository.findRun(5900)
        jdbc.execute("UPDATE discovery_verification_item SET fact_fingerprint=REPEAT('c',64) WHERE expert_doc_id='a'")
        val changedRows = rows.map { if (it[0]=="a") it.dropLast(1)+listOf("c".repeat(64)) else it }
        assertEquals(DiscoveryVerificationRepository.replayHash(mapper.writeValueAsString(changedRows)), repository.recheckScopeHash(5900))
        assertNotEquals(expected, repository.recheckScopeHash(5900))
        assertEquals(before, repository.findRun(5900))
    }

    @Test fun `8594 large frozen snapshots hash freeze and activate within 128 MiB heap`() {
        recheckRun(5901)
        val snapshot = "{\"evidence\":\"" + "x".repeat(40*1024) + "\"}"
        val sql = """INSERT INTO discovery_verification_item
            (owner_execution_id,expert_doc_id,identity_hash,policy_version,review_epoch,source_name,source_item_key,
             batch_number,snapshot_json,fact_fingerprint,created_at,updated_at)
            VALUES (5901,?,?,?,5901,'OPENALEX','large-fixture',0,?,?,?,?)"""
        (1..8594).chunked(100).forEach { ids ->
            jdbc.batchUpdate(sql, ids.map { id -> arrayOf<Any>("large-%05d".format(id),"a".repeat(64),
                VerificationMode.ENFORCE.policyVersion, snapshot,"b".repeat(64),NOW.verificationUtc(),NOW.verificationUtc()) })
        }
        assertTrue(jdbc.queryForObject("SELECT SUM(OCTET_LENGTH(snapshot_json)) FROM discovery_verification_item WHERE owner_execution_id=5901", Long::class.java)!! > 315715363)
        val log = java.nio.file.Files.createTempFile("recheck-small-heap-", ".log")
        val child = ProcessBuilder(System.getProperty("java.home")+"/bin/java", "-Xmx128m", "-cp",
            System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
            DiscoveryVerificationRepositoryIT::class.java.name, mysql.jdbcUrl)
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        val exited = child.waitFor(240,TimeUnit.SECONDS)
        if (!exited) child.destroyForcibly().waitFor()
        val output = java.nio.file.Files.readString(log)
        assertTrue(exited, "Bounded heap child timed out: $output")
        assertEquals(0,child.exitValue(),output)
        assertTrue(output.contains("BOUNDED_HEAP_OK rows=8594"), output)
        val rows = jdbc.query("SELECT batch_number,COUNT(*) FROM discovery_verification_item WHERE owner_execution_id=5901 GROUP BY batch_number ORDER BY batch_number",
            org.springframework.jdbc.core.RowMapper { rs,_ -> rs.getInt(1) to rs.getInt(2) })
        assertEquals((1..17).map { it to 500 }+listOf(18 to 94),rows)
    }

    @Test fun `execution heartbeat isolates task identity owner and terminal state in real SQL`() {
        recheckRun(5951); recheckRun(5952)
        val initial=NOW.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).verificationUtc()
        jdbc.update("UPDATE task_execution SET owner_token='worker-a',heartbeat_at=?",initial)
        val later=initial.plusSeconds(30)
        assertEquals(0,tasks.heartbeatExecution(5951,"wrong-owner",later))
        assertEquals(1,tasks.heartbeatExecution(5951,"worker-a",later))
        assertEquals(later,tasks.findById(5951).orElseThrow().heartbeatAt)
        assertEquals(initial,tasks.findById(5952).orElseThrow().heartbeatAt)
        jdbc.update("UPDATE task_execution SET status='SUCCESS' WHERE id=5951")
        assertEquals(0,tasks.heartbeatExecution(5951,"worker-a",NOW.plusSeconds(60).verificationUtc()))
        assertEquals(later,tasks.findById(5951).orElseThrow().heartbeatAt)
    }

    @Test fun `ORCID 429 RATE_LIMIT retries do not exhaust non-rate-limit request budget until maxRateLimitAttempts`() {
        run(); active("rate-limit-doc")
        val lease = claim()
        fun reserve(key: String) = repository.reserveAttemptWithBudget(
            lease.id, lease.leaseToken!!, lease.generation,
            VerificationAttemptRequest(key, VerificationProvider.ORCID, VerificationQueryKind.ORCID, 1, 1, "{}"),
            100, 1000, maxRequestsPerItem = 3, now = NOW, maxRateLimitAttempts = 5
        )
        repeat(4) { i ->
            val id = reserve("rl-$i").attemptId!!
            assertTrue(repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, id, 429, "RATE_LIMIT", null, null, NOW))
        }
        // Still succeeds even though requestCount == 4 >= maxRequestsPerItem (3), because all 4 were 429 RATE_LIMIT.
        val fifthRl = reserve("rl-4").attemptId!!
        assertTrue(repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, fifthRl, 429, "RATE_LIMIT", null, null, NOW))
        assertEquals(5, repository.findItem(lease.id)!!.requestCount)
        assertEquals(5, repository.findAttempts(lease.id).size)

        // With maxRateLimitAttempts = 5 reached, next ORCID reservation is deferred with ITEM_LIMIT.
        assertEquals(VerificationBudgetReason.ITEM_LIMIT, reserve("rl-blocked").deferred)

        // When raising maxRateLimitAttempts above 5, 3 non-429 attempts still succeed then hit ITEM_LIMIT at maxRequestsPerItem=3.
        fun reserveWithHigherCeiling(key: String) = repository.reserveAttemptWithBudget(
            lease.id, lease.leaseToken!!, lease.generation,
            VerificationAttemptRequest(key, VerificationProvider.ORCID, VerificationQueryKind.ORCID, 1, 1, "{}"),
            100, 1000, maxRequestsPerItem = 3, now = NOW, maxRateLimitAttempts = 20
        )
        repeat(3) { i ->
            val okId = reserveWithHigherCeiling("ok-$i").attemptId!!
            assertTrue(repository.completeAttempt(lease.id, lease.leaseToken!!, lease.generation, okId, 200, "OK", "{}", null, NOW))
        }
        assertEquals(8, repository.findItem(lease.id)!!.requestCount)
        assertEquals(VerificationBudgetReason.ITEM_LIMIT, reserveWithHigherCeiling("ok-blocked").deferred)
    }

    @Test fun `findLatestPendingDocIds filters by sourceName and verificationReason for latest NEEDS_REVIEW pending items`() {
        run(1001); run(1002)
        fun seedCompleted(owner: Long, doc: String, source: String, outcome: VerificationOutcome, reasonsJson: String, decision: String, identityHash: String = "a".repeat(64)) {
            val item = repository.reserveItem(reservation(doc, owner).copy(sourceName = source, identityHash = identityHash), NOW)
            val activeItem = repository.activateItem(item.id, 1, NOW)
            val lease = repository.claimDue(NOW, 120)!!
            val qual = when (outcome) {
                VerificationOutcome.DIRECT_CLEAR -> VerificationQualification.MET
                VerificationOutcome.PROTECTED -> VerificationQualification.NOT_EVALUATED
                else -> VerificationQualification.UNKNOWN
            }
            val route = if (outcome == VerificationOutcome.DIRECT_CLEAR) VerificationRoute.DIRECT else VerificationRoute.NONE
            assertTrue(repository.saveEvidenceAndOutcome(activeItem.id, lease.leaseToken!!, lease.generation,
                VerificationResult(VerificationState.COMPLETED, outcome, qual, route, "{\"schemaVersion\":1}", reasonsJson), NOW))
            jdbc.update("""INSERT INTO expert_discovery_admission (expert_doc_id,identity_hash,decision,revision,updated_at)
                VALUES (?,?,?,1,?) ON DUPLICATE KEY UPDATE decision=VALUES(decision)""",
                doc, identityHash, decision, NOW.verificationUtc())
        }

        seedCompleted(1001, "arxiv-limit", "ARXIV", VerificationOutcome.PENDING, """["ITEM_REQUEST_LIMIT"]""", "NEEDS_REVIEW")
        seedCompleted(1001, "arxiv-approved", "ARXIV", VerificationOutcome.PENDING, """["ITEM_REQUEST_LIMIT"]""", "AUTO_PASSED")
        seedCompleted(1001, "openalex-search", "OPENALEX", VerificationOutcome.PENDING, """["SEARCH_INCOMPLETE"]""", "NEEDS_REVIEW")
        seedCompleted(1001, "openalex-legacy-prot", "OPENALEX", VerificationOutcome.PROTECTED, """["LEGACY_ACADEMIC_FIELDS"]""", "NEEDS_REVIEW")
        seedCompleted(1001, "openalex-contact-prot", "OPENALEX", VerificationOutcome.PROTECTED, """["CONTACT_PRESENT"]""", "NEEDS_REVIEW")
        // Older item was ARXIV PENDING ITEM_REQUEST_LIMIT, newer item on run 1002 completed DIRECT_CLEAR -> must not match.
        seedCompleted(1001, "arxiv-superseded", "ARXIV", VerificationOutcome.PENDING, """["ITEM_REQUEST_LIMIT"]""", "NEEDS_REVIEW", "a".repeat(64))
        seedCompleted(1002, "arxiv-superseded", "ARXIV", VerificationOutcome.DIRECT_CLEAR, """["QUALIFICATION_MET"]""", "NEEDS_REVIEW", "c".repeat(64))
        // Newer CANCELLED recheck row must NOT mask the latest COMPLETED PENDING ITEM_REQUEST_LIMIT item.
        jdbc.update("""INSERT INTO discovery_verification_item
            (owner_execution_id,expert_doc_id,identity_hash,policy_version,review_epoch,source_name,source_item_key,
             batch_number,snapshot_json,fact_fingerprint,state,outcome,qualification,route,completed_at,created_at,updated_at)
            VALUES (1002,'arxiv-limit',?,'APV_20261111_V1',1002,'ARXIV','arxiv-limit',1,'{}',?,'CANCELLED',NULL,'NOT_EVALUATED','NONE',?,?,?)""",
            "a".repeat(64), "b".repeat(64), NOW.verificationUtc(), NOW.verificationUtc(), NOW.verificationUtc())

        assertEquals(listOf("arxiv-limit"), repository.findLatestPendingDocIds("ARXIV", "ITEM_REQUEST_LIMIT"))
        assertEquals(listOf("arxiv-limit"), repository.findLatestPendingDocIds("ARXIV", null))
        assertEquals(listOf("arxiv-limit", "openalex-search"), repository.findLatestPendingDocIds(null, null))
        assertEquals(listOf("openalex-search"), repository.findLatestPendingDocIds("OPENALEX", "SEARCH_INCOMPLETE"))
        assertEquals(listOf("openalex-legacy-prot"), repository.findLatestPendingDocIds(null, "LEGACY_ACADEMIC_FIELDS"))
        assertEquals(listOf("openalex-legacy-prot"), repository.findLatestPendingDocIds("OPENALEX", "LEGACY_ACADEMIC_FIELDS"))
        assertTrue(repository.findLatestPendingDocIds("ARXIV", "LEGACY_ACADEMIC_FIELDS").isEmpty())
        assertTrue(repository.findLatestPendingDocIds("ORCID", null).isEmpty())
    }

    @Test fun `claimDue prioritizes active recheck items ahead of older ordinary discovery items`() {
        run(1001)
        val ordinary = active("ordinary-doc")
        val recheckId = 2001L
        recheckRun(recheckId)
        val reserved = repository.reserveRecheckItem(reservation("recheck-doc", recheckId), NOW)
        assertTrue(phase(recheckId, RecheckPhase.READY))
        assertTrue(phase(recheckId, RecheckPhase.RUNNING))
        val recheckItem = repository.activateItem(reserved.id, 1, NOW)

        val first = repository.claimDue(NOW, 120)!!
        assertEquals(recheckItem.id, first.id)
        assertEquals("recheck-doc", first.expertDocId)
        assertEquals(recheckId, first.ownerExecutionId)

        val second = repository.claimDue(NOW, 120)!!
        assertEquals(ordinary.id, second.id)
        assertEquals(ordinary.expertDocId, second.expertDocId)
        assertEquals(1001L, second.ownerExecutionId)
    }

}
