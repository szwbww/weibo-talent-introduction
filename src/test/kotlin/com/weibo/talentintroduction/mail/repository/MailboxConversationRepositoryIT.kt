package com.weibo.talentintroduction.mail.repository

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.data.jdbc.DataJdbcTest
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.mail.service.MailboxProgressStatus
import com.weibo.talentintroduction.mail.service.InboundAutoResponseDetector
import com.weibo.talentintroduction.mail.service.ReceivedMail
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Statement
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 专家会话查询真实 MySQL 集成测试（fast-p 07；G-1 门禁，mysqlIt）。
 *
 * 走 mysqlIt 门禁显式启用，运行时须覆盖 datasource 指向隔离的一次性 MySQL；
 * Flyway 启动即迁移到当前版本，不依赖内存 mock
 * 证明 GROUP BY/分页正确。真实数据覆盖：
 * - I-1：同信只计 processing 一次（INBOUND mail_record 绝不重复计入）；
 * - I-2：mixed 记录口径 + 全历史聚合（日期筛选只限定 membership，不改计数）+
 *   waitingReply（仅 SENT 计发、FAILED 单列）+ pendingOnly（MANUAL_REVIEW 谓词）；
 * - 多标签 membership 无重复行；方向/主题/姓名邮箱 q 筛选；
 * - 同 timestamp 分页稳定（跨页无重复/缺失）；EXPLAIN 计划健全性；
 * - latestInbound 携带真实 processing.id；
 * - I-2 平局证据：同秒跨来源 rank 2 胜出、同来源更大 id 胜出、latestInbound 取真实最大
 *   processing id；账号收窄口径不越界选取其他账号的更新消息；
 * - 无窗口函数源码级回归见同文件 [MailboxConversationRepositorySqlCompatTest]（随
 *   `mvn test` 全量执行，不依赖 mysqlIt 门禁）。
 */
@EnabledIfSystemProperty(named = "mysqlIt", matches = "true")
@DataJdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(
    properties = [
        "spring.flyway.placeholder-replacement=false"
    ]
)
@Import(MailboxConversationRepository::class, InboundAutoResponseDetector::class)
class MailboxConversationRepositoryIT {
    @Autowired
    private lateinit var inboundProcessingRepository: InboundMailProcessingRepository


    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var repository: MailboxConversationRepository

    @Autowired
    private lateinit var inboundAutoResponseDetector: InboundAutoResponseDetector

    @Autowired
    private lateinit var transactions: PlatformTransactionManager

    private val allAccounts = listOf("acc-a", "acc-b", "acc-c")

    @BeforeEach
    fun setUp() {
        cleanup()
        seedAccount("acc-a")
        seedAccount("acc-b")
        seedAccount("acc-c")
        seedAccount("inactive-acc")
        seedContact(1, "Alice Expert", "alice@example.org", "0000-0000-0000-0001")
        seedContact(2, "Bob Expert", "bob@example.org", "0000-0000-0000-0002")
        seedContact(3, "Carol Expert", "carol@example.org", "0000-0000-0000-0003")
        seedContact(4, "Dan Expert", "dan@example.org", "0000-0000-0000-0004")
    }

    @AfterEach
    fun tearDown() {
        cleanup()
    }

    // ------------------------------------------------------------------
    // 测试
    // ------------------------------------------------------------------

    @Test
    fun `owner pending and expert scopes share SQL paging while All preserves both owners`() {
        jdbcTemplate.update("UPDATE mail_sender_account SET enabled=FALSE WHERE account_code='acc-b'")
        seedAccount("SIMULATOR_NOOP")
        for (id in 1L..3L) {
            insertReadAccess(id)
            jdbcTemplate.update("UPDATE expert_mail_read_access SET access_level='FULL' WHERE expert_contact_id=?", id)
            insertProcessing(id, "acc-a", 8000 + id, "MANUAL_REVIEW", "Topic", "2026-10-01 09:00:00",
                "admin-$id", "expert$id@example.org", owner = "admin")
            insertProcessing(id, "acc-b", 8100 + id, "MANUAL_REVIEW", "Topic", "2026-10-01 09:00:00",
                "reader-$id", "expert$id@example.org", owner = "user1")
        }
        insertProcessing(1, "SIMULATOR_NOOP", 8201, "MANUAL_REVIEW", "Simulator", "2026-10-01 09:00:00",
            "sim", "expert1@example.org", owner = "admin")
        val all = emptyFilter()
        val pending = all.copy(pendingOnly = true)
        for (actor in listOf("admin", "user1")) {
            assertEquals(3L, repository.countConversations(actor, pending))
            val pages = listOf(0L, 2L).flatMap { repository.pageConversations(actor, pending, 2, it) }
            assertEquals(listOf(3L, 2L, 1L), pages.map { it.expertContactId })
            assertTrue(pages.all { it.pendingCount == 1L && it.receivedCount == 2L })
            val plan = repository.explainConversationsPage(actor, pending, 2, 0)
            assertTrue(plan.isNotEmpty())
            println("OWNER_EXPLAIN $actor $plan")
        }
        val ownerIndex = jdbcTemplate.queryForList("EXPLAIN SELECT id FROM inbound_mail_processing WHERE pending_owner_username='user1' AND process_status='MANUAL_REVIEW' AND expert_contact_id=1")
        assertTrue(ownerIndex.any { it["possible_keys"]?.toString()?.contains("idx_inbound_pending_owner") == true })
        println("OWNER_INDEX_EXPLAIN $ownerIndex")
        assertEquals(2, repository.timelineMessages(1, all, null, 10).rows.size)
        assertTrue(repository.pageConversations("admin", pending.copy(accountCode = "acc-b"), 10, 0).isEmpty())
        assertEquals(3L, repository.countConversations("user1", pending.copy(accountCode = "acc-b")))
        insertSuspension("user1", 2, "Waiting")
        insertMark("admin", 1, "PROVIDED")
        assertEquals(2L, repository.countConversations("user1", pending))
        assertEquals(3L, repository.countConversations("admin", pending))
        assertEquals(1L, repository.countConversations("admin", pending.copy(providedOnly = true)))
        assertEquals(0L, repository.countConversations("user1", pending.copy(providedOnly = true)))
        jdbcTemplate.update("UPDATE expert_mail_read_access SET access_level='READ' WHERE expert_contact_id=3")
        assertEquals(1L, repository.countConversations("user1", pending))
        assertEquals(3L, repository.countConversations("user1", all))
        val full = all.copy(expertScope = "USER1_FULL", direction = "INBOUND", keyword = "Topic", accountCode = "acc-b")
        assertEquals(2L, repository.countConversations("admin", full))
        assertEquals(listOf(2L, 1L), repository.pageConversations("admin", full, 10, 0).map { it.expertContactId })
        assertTrue(repository.explainConversationsPage("admin", full, 10, 0).isNotEmpty())
        for ((id, account, state) in listOf(Triple(1L, "acc-a", "SUBMITTED"),
                Triple(1L, "acc-b", "SUBMITTED"), Triple(2L, "acc-a", "DRAFT"),
                Triple(3L, "SIMULATOR_NOOP", "SUBMITTED"), Triple(3L, "missing", "SUBMITTED"))) {
            jdbcTemplate.update("""INSERT INTO mailbox_review_draft
                (owner_username,expert_contact_id,client_request_id,target_kind,target_id,account_code,version,state,subject,html_body,text_body,created_at,updated_at)
                VALUES ('user1',?,?,'INBOUND',1,?,1,?,'Subject','Body','Body',NOW(),NOW())""",
                id, java.util.UUID.randomUUID().toString(), account, state)
        }
        val review = all.copy(expertScope = "PENDING_REVIEW")
        assertEquals(1L, repository.countConversations("admin", review))
        assertEquals(listOf(1L), repository.pageConversations("admin", review, 10, 0).map { it.expertContactId })
        assertEquals(0L, repository.countConversations("admin", review.copy(q = "Bob")))
        assertTrue(repository.explainConversationsPage("admin", review, 10, 0).isNotEmpty())
        assertEquals(2L to 2L, repository.filterCounts(allAccounts))
    }

    @Test
    fun `mixed record kinds aggregate by source authority with full-history counts`() {
        // A(1)：2 封 SENT + 无来信 → sent=2 / received=0 / waitingReply 命中
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A1", "2026-09-01 09:00:00")
        insertOutbound(1, "acc-a", "QA_REPLY", "SENT", "Auto A2", "2026-09-02 09:00:00")
        // B(2)：仅 1 封 FAILED → sent=0 / failed=1，waitingReply 绝不命中
        insertOutbound(2, "acc-a", "INTRODUCTION", "FAILED", "Intro B", "2026-09-01 10:00:00")
        // C(3)：10 天前来信 + 今日发件 → received=1 / sent=1 / waiting=false
        val cInboundId = insertProcessing(3, "acc-a", 101, "PROCESSED", "Re: Intro C",
            "2026-08-29 10:00:00", "msg-c-in", "carol@example.org")
        insertOutbound(3, "acc-a", "MEETING_INVITATION", "SENT", "Invite C", "2026-09-08 10:00:00")
        // D(4)：1 封 MANUAL_REVIEW 待处理来信 → pending=1 / pendingOnly 命中
        val dInboundId = insertProcessing(4, "acc-a", 102, "MANUAL_REVIEW", "Re: Intro D",
            "2026-09-07 10:00:00", "msg-d-in", "dan@example.org")

        // I-1：权威来源 —— processing 同信关联的历史 INBOUND mail_record 绝不重复计数
        insertInboundMailRecord(1, "acc-a", "legacy-inbound-1", "2026-09-03 10:00:00")
        insertInboundMailRecord(1, "acc-a", "legacy-inbound-2", "2026-09-04 10:00:00")

        val rows = page(emptyFilter())

        assertEquals(4, rows.size, "四类专家都在列表中")
        val alice = rows.first { it.expertContactId == 1L }
        assertEquals(0L, alice.receivedCount, "INBOUND mail_record 不进入计数；A 无 processing 来信")
        assertEquals(2L, alice.sentCount)
        assertEquals(0L, alice.failedCount)
        assertEquals(0L, alice.pendingCount)

        val bob = rows.first { it.expertContactId == 2L }
        assertEquals(0L, bob.sentCount, "FAILED 不计为 sent")
        assertEquals(1L, bob.failedCount)

        val carol = rows.first { it.expertContactId == 3L }
        assertEquals(1L, carol.receivedCount)
        assertEquals(1L, carol.sentCount)
        assertEquals(0L, carol.pendingCount)

        val dan = rows.first { it.expertContactId == 4L }
        assertEquals(1L, dan.pendingCount)
        // pendingCount 只数 processing MANUAL_REVIEW（复用现有谓词）
        assertEquals(1L, dan.receivedCount)

        // 真实 processing id 作为 latestInbound（never derived from mail_record）
        val latestInbound = repository.latestInboundByContacts(listOf(1L, 2L, 3L, 4L), allAccounts, null)
        assertEquals(cInboundId, latestInbound[3L]!!.processingId)
        assertEquals(dInboundId, latestInbound[4L]!!.processingId)
        assertNull(latestInbound[1L], "A 无任何 processing 来信 → latestInbound null")
        assertNull(latestInbound[2L])

        // latestMessage：C 最新事件为今日发件（MAIL_RECORD）；A 为较新的 SENT
        val latest = repository.latestMessageByContacts(listOf(1L, 2L, 3L, 4L), allAccounts, null)
        assertEquals(MailboxConversationRepository.SOURCE_MAIL_RECORD, latest[3L]!!.source)
        assertEquals("Invite C", latest[3L]!!.subject)
        assertEquals(MailboxConversationRepository.SOURCE_MAIL_RECORD, latest[1L]!!.source)
    }

    @Test
    fun `date filter only gates membership while aggregation stays full history`() {
        // C：10 天前来信 + 今日发件；7 天窗口内只有发件命中 membership。
        insertProcessing(3, "acc-a", 201, "PROCESSED", "Re: Intro C",
            "2026-08-29 10:00:00", "msg-c-in", "carol@example.org")
        insertOutbound(3, "acc-a", "MEETING_INVITATION", "SENT", "Invite C", "2026-09-08 10:00:00")

        // 默认（无日期筛选）：full-history 口径
        val default = page(emptyFilter())
        assertEquals(1L, default.size.toLong())
        assertEquals(1L, default[0].receivedCount)
        assertEquals(1L, default[0].sentCount)

        // 最近 7 天筛选：C 因今日发件仍是成员，但计数仍是全历史（received=1）
        // → 不因 7 天过滤被误判成"从未回复"（I-2 验收 C 场景）。
        val recent = page(
            MailboxConversationRepository.ConversationFilter(
                accountCodes = allAccounts,
                startTime = LocalDateTime.of(2026, 9, 1, 0, 0),
                endTime = LocalDateTime.of(2026, 9, 9, 0, 0)
            )
        )
        assertEquals(1, recent.size)
        assertEquals(1L, recent[0].receivedCount)
        assertEquals(1L, recent[0].sentCount)

        // 7 天窗口内没有消息的专家不因"账号范围历史存在"而出现
        seedContact(5, "NoRecent Expert", "norecent@example.org", "0000-0000-0000-0005")
        insertOutbound(5, "acc-a", "INTRODUCTION", "SENT", "Intro old", "2026-08-01 10:00:00")
        val recent2 = page(
            MailboxConversationRepository.ConversationFilter(
                accountCodes = allAccounts,
                startTime = LocalDateTime.of(2026, 9, 1, 0, 0),
                endTime = LocalDateTime.of(2026, 9, 9, 0, 0)
            )
        )
        assertTrue(recent2.none { it.expertContactId == 5L }, "窗口外专家不进入 membership")

        // direction=INBOUND 只按来信 membership（历史 10 天来信 → 无日期时不丢）
        val inboundOnly = page(
            MailboxConversationRepository.ConversationFilter(
                accountCodes = allAccounts,
                direction = "INBOUND"
            )
        )
        assertEquals(1, inboundOnly.size)
        assertEquals(3L, inboundOnly[0].expertContactId)
    }

    @Test
    fun `waiting and pending filters use account-range full history`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A1", "2026-09-01 09:00:00")
        insertOutbound(1, "acc-a", "QA_REPLY", "SENT", "A2", "2026-09-02 09:00:00")
        insertOutbound(2, "acc-a", "INTRODUCTION", "FAILED", "B1", "2026-09-01 10:00:00")
        // C：10 天前有来信（received>0）→ 永不 waiting；同时有今日发件
        insertProcessing(3, "acc-a", 301, "PROCESSED", "Re: Intro C",
            "2026-08-29 10:00:00", "msg-c-in", "carol@example.org")
        insertOutbound(3, "acc-a", "MEETING_INVITATION", "SENT", "Invite C", "2026-09-08 10:00:00")
        // D：1 封 MANUAL_REVIEW
        insertProcessing(4, "acc-a", 302, "MANUAL_REVIEW", "Re: Intro D",
            "2026-09-07 10:00:00", "msg-d-in", "dan@example.org")
        // E(2) 另在 acc-b 有历史 FAILED（8-01）：sent 仍为 0，waiting 判定不受账号数影响
        insertOutbound(2, "acc-b", "INTRODUCTION", "FAILED", "B-old", "2026-08-01 10:00:00")

        val waiting = page(filter(waitingReply = true))
        assertEquals(listOf(1L), waiting.map { it.expertContactId },
            "A(2 SENT 无来信)命中；B/C(FAILED-only 或已收到)不命中")

        val pending = page(filter(pendingOnly = true))
        assertEquals(listOf(4L), pending.map { it.expertContactId })

        // accountCode 范围收窄：B 的 FAILED 在 acc-a；D 的 pending 在 acc-a。
        val pendingAccB = page(filter(pendingOnly = true, accountCode = "acc-b"))
        assertTrue(pendingAccB.isEmpty(), "acc-b 无 pending 行")
    }

    @Test
    fun `replied filter excludes followed and dismissed experts until a new inbound arrives`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A", "2026-09-01 09:00:00")
        insertProcessing(1, "acc-a", 1801, "PROCESSED", "Re A", "2026-09-02 09:00:00", "reply-a", "alice@example.org")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "Intro B", "2026-09-01 09:00:00")
        val bInbound = insertProcessing(2, "acc-a", 1802, "PROCESSED", "Re B", "2026-09-02 09:00:00", "reply-b", "bob@example.org")
        insertOutbound(3, "acc-a", "INTRODUCTION", "SENT", "Intro C", "2026-09-01 09:00:00")
        insertProcessing(4, "acc-a", 1804, "PROCESSED", "Incoming only", "2026-09-02 09:00:00", "incoming-d", "dan@example.org")
        jdbcTemplate.update("INSERT INTO expert_follow (username, expert_contact_id, created_at) VALUES ('op1', 1, NOW())")
        jdbcTemplate.update("INSERT INTO expert_replied_dismissal (username, expert_contact_id, last_inbound_id, dismissed_at) VALUES ('op1', 2, ?, NOW())", bInbound)

        val replied = MailboxConversationRepository.ConversationFilter(accountCodes = allAccounts, repliedOnly = true)
        assertTrue(page(replied, username = "op1").isEmpty())
        assertEquals(listOf(1L, 2L, 3L, 4L), page(emptyFilter()).map { it.expertContactId }.sorted())
        assertEquals(listOf(1L, 2L), page(replied, username = "op2").map { it.expertContactId }.sorted())

        insertProcessing(2, "acc-a", 1805, "PROCESSED", "Re B again", "2026-09-03 09:00:00", "reply-b2", "bob@example.org")
        assertEquals(listOf(2L), page(replied, username = "op1").map { it.expertContactId })
        assertEquals(1L, repository.countConversations("op1", replied))
    }

    @Test
    fun `multi-label membership never duplicates rows and label filters by source`() {
        // E(5) 两封来信打不同 CUSTOM label
        seedContact(5, "Eve Expert", "eve@example.org", "0000-0000-0000-0005")
        val p1 = insertProcessing(5, "acc-a", 401, "PROCESSED", "Re: E1", "2026-09-01 10:00:00",
            "msg-e1", "eve@example.org")
        val p2 = insertProcessing(5, "acc-a", 402, "PROCESSED", "Re: E2", "2026-09-02 10:00:00",
            "msg-e2", "eve@example.org")
        insertTag(p1, "CUSTOM", "跟进")
        insertTag(p2, "CUSTOM", "材料")
        insertOutbound(5, "acc-a", "QA_REPLY", "SENT", "Auto E", "2026-09-03 10:00:00")

        val labelFollow = page(filter(label = "跟进"))
        assertEquals(1, labelFollow.size, "多标签专家只出现一行（label 经 EXISTS，无重复行）")
        assertEquals(5L, labelFollow[0].expertContactId)
        assertEquals(2L, labelFollow[0].receivedCount, "聚合仍为全历史")

        val labelMaterial = page(filter(label = "材料"))
        assertEquals(1, labelMaterial.size)
        assertEquals(5L, labelMaterial[0].expertContactId)

        val labelMissing = page(filter(label = "不存在"))
        assertEquals(0, labelMissing.size)

        // direction=OUTBOUND + label：outbound 侧无 label 可满足 → 空集
        val impossible = page(filter(label = "跟进", direction = "OUTBOUND"))
        assertTrue(impossible.isEmpty())
    }

    @Test
    fun `q matches real expert name or email`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro Alice", "2026-09-01 09:00:00")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "Intro Bob", "2026-09-01 09:00:00")

        val byName = page(filter(q = "alice"))
        assertEquals(listOf(1L), byName.map { it.expertContactId })

        val byEmail = page(filter(q = "bob@example.org"))
        assertEquals(listOf(2L), byEmail.map { it.expertContactId })
    }

    @Test
    fun `subject filter restricts membership without changing counts`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Quantum Physics Intro", "2026-09-01 09:00:00")
        insertOutbound(1, "acc-a", "QA_REPLY", "SENT", "Unrelated reply", "2026-09-02 09:00:00")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "Materials Science Intro", "2026-09-01 09:00:00")

        val rows = page(filter(subject = "Quantum"))
        assertEquals(listOf(1L), rows.map { it.expertContactId })
        assertEquals(2L, rows[0].sentCount, "subject 只限定 membership，计数仍为全历史 2")
    }

    @Test
    fun `account range narrows full history per account`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A acc-a", "2026-09-01 09:00:00")
        insertOutbound(1, "acc-b", "INTRODUCTION", "SENT", "A acc-b", "2026-09-02 09:00:00")
        insertProcessing(1, "acc-b", 501, "PROCESSED", "Re: acc-b", "2026-09-03 10:00:00",
            "msg-acc-b", "alice@example.org")

        val all = page(emptyFilter())
        assertEquals(1, all.size)
        assertEquals(2L, all[0].sentCount)
        assertEquals(1L, all[0].receivedCount)
        val codes = repository.accountCodesByContacts(listOf(1L), allAccounts, null)[1L].orEmpty()
        assertEquals(listOf("acc-a", "acc-b"), codes.sorted())

        val onlyA = page(filter(accountCode = "acc-a"))
        assertEquals(1L, onlyA[0].sentCount, "收窄到 acc-a 后 sent 只计该账号全历史")
        assertEquals(0L, onlyA[0].receivedCount)
        val onlyB = page(filter(accountCode = "acc-b"))
        assertEquals(1L, onlyB[0].sentCount)
        assertEquals(1L, onlyB[0].receivedCount)
    }

    @Test
    fun `follow up lists partition at calendar month end and switch back on real reply`() {
        insertMark("op1", 1L, "FOLLOWING")
        insertProcessing(1, "acc-a", 801, "PROCESSED", "Reply", "2026-01-31 10:00:00",
            "jan-reply", "alice@example.org")
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Nudge", "2026-02-27 12:00:00")
        val due = LocalDateTime.of(2026, 2, 28, 10, 0)
        fun checkLists(now: LocalDateTime, stale: Boolean) {
            for (isStale in listOf(true, false)) {
                val query = filter(followed = !isStale).copy(staleFollowUpOnly = isStale, followUpAsOf = now)
                val expected = if (isStale == stale) listOf(1L) else emptyList()
                assertEquals(expected.size.toLong(), repository.countConversations("op1", query))
                val rows = page(query)
                assertEquals(expected, rows.map { it.expertContactId })
                assertTrue(rows.all { it.followed })
            }
        }
        checkLists(due.minusSeconds(1), false)
        checkLists(due, true)
        insertSuspension("op1", 1L, "pause")
        checkLists(due, false)
        jdbcTemplate.update("UPDATE expert_mailbox_suspension SET hold_type='AWAITING_REPLY' WHERE expert_contact_id=1")
        checkLists(due, false)
        jdbcTemplate.update("DELETE FROM expert_mailbox_suspension WHERE expert_contact_id=1")
        jdbcTemplate.update("UPDATE inbound_mail_processing SET process_status='MANUAL_REVIEW' WHERE expert_contact_id=1")
        checkLists(due, false)
        jdbcTemplate.update("UPDATE inbound_mail_processing SET process_status='PROCESSED' WHERE expert_contact_id=1")
        checkLists(due, true)
        insertProcessing(1, "acc-b", 802, "PROCESSED", "New reply", "2026-02-28 11:00:00",
            "feb-reply", "alice@example.org")
        checkLists(due.plusHours(2), false)
    }

    @Test
    fun `followed filter and flag come from expert_follow ownership`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A1", "2026-09-01 09:00:00")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "B1", "2026-09-01 09:00:00")
        insertOutbound(3, "acc-a", "INTRODUCTION", "SENT", "C1", "2026-09-01 09:00:00")
        jdbcTemplate.update(
            "INSERT INTO expert_follow (username, expert_contact_id, created_at) VALUES (?, ?, ?)",
            "op1", 1L, Timestamp.valueOf(LocalDateTime.of(2026, 9, 1, 10, 0))
        )
        jdbcTemplate.update(
            "INSERT INTO expert_follow (username, expert_contact_id, created_at) VALUES (?, ?, ?)",
            "op2", 2L, Timestamp.valueOf(LocalDateTime.of(2026, 9, 1, 10, 0))
        )

        val followedForOp1 = page(username = "op1", filter = filter(followed = true))
        assertEquals(listOf(1L), followedForOp1.map { it.expertContactId })
        val allForOp1 = page(username = "op1", filter = emptyFilter())
        assertTrue(allForOp1.first { it.expertContactId == 1L }.followed)
        assertFalse(allForOp1.first { it.expertContactId == 2L }.followed, "op2 的关注不属于 op1")
        assertFalse(allForOp1.first { it.expertContactId == 3L }.followed)
    }

    @Test
    fun `same-timestamp pagination is stable across pages without duplicates or gaps`() {
        // 60 位专家，事件时间全部相同（含跨来源同秒）。I-1 后排序只看最近来信：每人补一封
        // 同秒来信使「无来信置底组」为空 → 退化为纯 contactId DESC 破平局，仍测跨页无重复/缺失。
        val sharedTime = "2026-09-05 08:00:00"
        val expectedIds = (5L..64L).toMutableList()
        for (id in 5L..64L) {
            seedContact(id, "Expert $id", "expert$id@example.org", "0000-0000-0000-%04d".format(id))
            insertOutbound(id, if (id % 2L == 0L) "acc-a" else "acc-b", "INTRODUCTION", "SENT",
                "Intro $id", sharedTime)
            insertProcessing(id, "acc-a", 600L + id, "PROCESSED", "Re $id", sharedTime,
                "msg-$id", "expert$id@example.org")
        }
        // 与 1..4 号相比时间较新，确保排序正确性独立于 setUp 数据
        expectedIds.addAll(listOf(1L, 2L, 3L, 4L))
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A1", sharedTime)
        insertProcessing(1, "acc-a", 701, "PROCESSED", "A-in", sharedTime, "msg-a", "alice@example.org")
        insertOutbound(2, "acc-a", "INTRODUCTION", "FAILED", "B1", sharedTime)
        insertProcessing(2, "acc-a", 702, "PROCESSED", "B-in", sharedTime, "msg-b", "bob@example.org")
        insertProcessing(3, "acc-a", 700, "PROCESSED", "C-in", sharedTime, "msg-c", "carol@example.org")
        insertOutbound(4, "acc-a", "INTRODUCTION", "SENT", "D1", sharedTime)
        insertProcessing(4, "acc-a", 704, "PROCESSED", "D-in", sharedTime, "msg-d", "dan@example.org")

        val size = 17
        var offset = 0L
        val collected = mutableListOf<Long>()
        var guard = 0
        while (guard++ < 10) {
            val rows = page(emptyFilter(), size = size, offset = offset)
            if (rows.isEmpty()) break
            collected += rows.map { it.expertContactId }
            // 跨页顺序 = latest_event_at DESC, contactId DESC（时间全同 → 纯 contactId DESC）
            val ids = rows.map { it.expertContactId }
            assertEquals(ids.sortedDescending(), ids, "页内顺序必须稳定 DESC")
            if (rows.size < size) break
            offset += size
        }
        assertEquals(64, collected.size, "60+4 位专家全部出现")
        assertEquals(collected.sortedDescending(), collected, "同 timestamp 全局顺序按 contactId DESC")
        assertEquals(expectedIds.sortedDescending(), collected, "无重复、无缺失")
    }

    @Test
    fun `timeline keyset is stable under equal timestamps across both sources`() {
        // E 专家：5 条消息同一时刻（跨 MAIL_RECORD / INBOUND_PROCESSING）
        seedContact(5, "Eve Expert", "eve@example.org", "0000-0000-0000-0005")
        val sharedTime = "2026-09-06 12:00:00"
        val sharedInstant = LocalDateTime.of(2026, 9, 6, 12, 0, 0)
        insertOutbound(5, "acc-a", "INTRODUCTION", "SENT", "S1", sharedTime)
        insertOutbound(5, "acc-a", "QA_REPLY", "SENT", "S2", sharedTime)
        insertOutbound(5, "acc-a", "QA_REPLY", "FAILED", "S3", sharedTime)
        insertProcessing(5, "acc-a", 801, "PROCESSED", "R1", sharedTime, "m-r1", "eve@example.org")
        insertProcessing(5, "acc-a", 802, "MANUAL_REVIEW", "R2", sharedTime, "m-r2", "eve@example.org")

        val filter = MailboxConversationRepository.ConversationFilter(accountCodes = allAccounts)
        val page1 = repository.timelineMessages(5L, filter, before = null, limit = 2)
        assertTrue(page1.hasMore)
        assertEquals(2, page1.rows.size)
        assertEquals(page1.rows.map { it.eventAt }, page1.rows.map { sharedInstant })

        val oldest1 = page1.rows.last()
        val keyset = MailboxConversationRepository.ConversationKeyset(
            beforeTime = oldest1.eventAt,
            beforeSourceRank = sourceRank(oldest1.source),
            beforeId = oldest1.id
        )
        val page2 = repository.timelineMessages(5L, filter, before = keyset, limit = 2)
        assertTrue(page2.hasMore)
        val page3 = repository.timelineMessages(5L, filter,
            before = MailboxConversationRepository.ConversationKeyset(
                beforeTime = page2.rows.last().eventAt,
                beforeSourceRank = sourceRank(page2.rows.last().source),
                beforeId = page2.rows.last().id
            ), limit = 2)
        assertFalse(page3.hasMore)

        val seen = (page1.rows + page2.rows + page3.rows).map { it.source to it.id }
        assertEquals(5, seen.size, "同 timestamp 下 keyset 分页无重复/缺失")
        assertEquals(seen.size, seen.toSet().size)
        // 降序键必须严格单调：(event_at DESC, source_rank DESC, id DESC)
        val keys = (page1.rows + page2.rows + page3.rows).map {
            Triple(it.eventAt, sourceRank(it.source), it.id)
        }
        assertEquals(keys.sortedWith(compareByDescending<Triple<LocalDateTime, Int, Long>> { it.first }
            .thenByDescending { it.second }.thenByDescending { it.third }), keys)
    }

    @Test
    fun `outbound-only experts rank last by stable id regardless of send time`() {
        // I-1/X2：排序只看最近来信。1 有 08-01 旧发件 + 09-01 来信（非空组，置前）；2 只有
        // 更新的 09-08 发件、3 只有 09-05 FAILED 发件 → 都进「无来信置底组」，按 contactId DESC。
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "old", "2026-08-01 09:00:00")
        insertProcessing(1, "acc-a", 750, "PROCESSED", "Re old", "2026-09-01 09:00:00",
            "out-only-1", "alice@example.org")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "new", "2026-09-08 09:00:00")
        insertOutbound(3, "acc-a", "INTRODUCTION", "FAILED", "mid", "2026-09-05 09:00:00")

        val rows = page(emptyFilter())
        assertEquals(listOf(1L, 3L, 2L), rows.map { it.expertContactId },
            "有来信者在前；仅发件者（即使发件更新/FAILED）不参与排序，置底按 contactId DESC")
        assertEquals(1L, rows[0].sentCount)
        assertEquals(1L, rows[1].failedCount)
        assertEquals(1L, rows[2].sentCount)
    }

    @Test
    fun `explain on summary page query is sane`() {
        for (id in 5L..40L) {
            seedContact(id, "Expert $id", "expert$id@example.org", "0000-0000-0000-%04d".format(id))
            insertOutbound(id, "acc-a", "INTRODUCTION", "SENT", "Intro $id", "2026-09-%02d 09:00:00".format(1 + (id % 27L)))
        }
        val plan = repository.explainConversationsPage(
            username = "op1",
            filter = filter(accountCode = "acc-a"),
            size = 20,
            offset = 0
        )
        assertTrue(plan.isNotEmpty(), "EXPLAIN 必须产出计划行")
        // 计划健全性：主查询存在、无语法/命名参数错误；账号列过滤落在可检索路径上。
        // 具体访问方式随数据分布变化，这里只做结构性 sanity（真实数据量下计划可执行）。
        val tableNames = plan.mapNotNull { it["table"] as? String }
        assertTrue(tableNames.isNotEmpty())
        val accessTypes = plan.mapNotNull { it["type"] as? String }
        assertTrue(accessTypes.none { it == "ALL" && tableNames[accessTypes.indexOf(it)] in listOf("expert_contact") },
            "expert_contact 不应全表扫描：${plan.take(4)}")
        // 重复执行结果一致（稳定性）
        val plan2 = repository.explainConversationsPage("op1", filter(accountCode = "acc-a"), 20, 0)
        assertEquals(plan.size, plan2.size)
    }

    @Test
    fun `latest groupwise max breaks ties by source rank then id and stays inbound-scoped`() {
        // I-2：同一专家同一秒存在 OUTBOUND（rank 1）与两封同来源来信（rank 2）。
        val shared = "2026-09-08 12:00:00"
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Outbound T", shared)
        insertProcessing(1, "acc-a", 900, "PROCESSED", "Re low", shared, "msg-tie-low", "alice@example.org")
        val inboundHigh = insertProcessing(1, "acc-a", 901, "PROCESSED", "Re high", shared,
            "msg-tie-high", "alice@example.org")

        // 同秒跨来源平局：rank 2（INBOUND_PROCESSING）胜出；同来源同秒：更大 processing id 胜出。
        val latest = repository.latestMessageByContacts(listOf(1L), allAccounts, null)
        assertEquals(MailboxConversationRepository.SOURCE_INBOUND_PROCESSING, latest[1L]!!.source)
        assertEquals(inboundHigh, latest[1L]!!.id)
        assertEquals("Re high", latest[1L]!!.subject)

        // latestInbound 指向同秒下真实的最大 processing id（绝不取自 mail_record）。
        val inbound = repository.latestInboundByContacts(listOf(1L), allAccounts, null)
        assertEquals(inboundHigh, inbound[1L]!!.processingId)

        // 更晚的 OUTBOUND 只改 latestMessage；latestInbound 候选恒为 processing，不受其扰动。
        insertOutbound(1, "acc-a", "QA_REPLY", "SENT", "Later outbound", "2026-09-08 13:00:00")
        val later = repository.latestMessageByContacts(listOf(1L), allAccounts, null)
        assertEquals(MailboxConversationRepository.SOURCE_MAIL_RECORD, later[1L]!!.source)
        assertEquals("Later outbound", later[1L]!!.subject)
        val inboundAfter = repository.latestInboundByContacts(listOf(1L), allAccounts, null)
        assertEquals(inboundHigh, inboundAfter[1L]!!.processingId)

        // I-4：空 contactIds 短路仍返回空（不执行 IN () 查询）。
        assertTrue(repository.latestMessageByContacts(emptyList(), allAccounts, null).isEmpty())
        assertTrue(repository.latestInboundByContacts(emptyList(), allAccounts, null).isEmpty())
    }

    @Test
    fun `latest respects accountCode scope despite newer rows on other accounts`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A acc-a", "2026-09-01 09:00:00")
        insertOutbound(1, "acc-a", "QA_REPLY", "SENT", "A2 acc-a", "2026-09-02 09:00:00")
        // 专家在 acc-b 存在更晚的来信：全账号口径胜出，但 acc-a 收窄口径不得越界选取。
        insertProcessing(1, "acc-b", 951, "PROCESSED", "Re acc-b", "2026-09-08 10:00:00",
            "msg-acc-b-new", "alice@example.org")

        val narrowed = repository.latestMessageByContacts(listOf(1L), allAccounts, "acc-a")
        assertEquals(MailboxConversationRepository.SOURCE_MAIL_RECORD, narrowed[1L]!!.source)
        assertEquals("A2 acc-a", narrowed[1L]!!.subject, "acc-a 口径不得选中 acc-b 的更新消息")
        val narrowedInbound = repository.latestInboundByContacts(listOf(1L), allAccounts, "acc-a")
        assertNull(narrowedInbound[1L], "acc-a 无 processing 来信 → latestInbound 为空（不越界）")

        val all = repository.latestMessageByContacts(listOf(1L), allAccounts, null)
        assertEquals(MailboxConversationRepository.SOURCE_INBOUND_PROCESSING, all[1L]!!.source)
        assertEquals("Re acc-b", all[1L]!!.subject)
        val allInbound = repository.latestInboundByContacts(listOf(1L), allAccounts, null)
        assertEquals("msg-acc-b-new", allInbound[1L]!!.messageId)
    }

    @Test
    fun `i1 ordering matrix across pending processed and outbound-only experts`() {
        // A(1)=09-01 待处理；B(2)=09-09 已处理；C(3)=仅 09-10 发件（无来信）；D(4)=09-08 待处理。
        insertProcessing(1, "acc-a", 901, "MANUAL_REVIEW", "A pending", "2026-09-01 09:00:00",
            "i1-msg-a", "alice@example.org")
        insertProcessing(2, "acc-a", 902, "PROCESSED", "B done", "2026-09-09 09:00:00",
            "i1-msg-b", "bob@example.org")
        insertOutbound(3, "acc-a", "INTRODUCTION", "SENT", "C outbound", "2026-09-10 09:00:00")
        val dProcessingId = insertProcessing(4, "acc-a", 904, "MANUAL_REVIEW", "D pending",
            "2026-09-08 09:00:00", "i1-msg-d", "dan@example.org")
        listOf(1L, 2L, 3L, 4L).forEach { id ->
            jdbcTemplate.update(
                "INSERT INTO expert_follow (username, expert_contact_id, created_at) VALUES (?, ?, ?)",
                "op1", id, Timestamp.valueOf(LocalDateTime.of(2026, 9, 1, 10, 0))
            )
        }

        val recent = filter().copy(sortBy = "RECENT_REPLY")
        // 全部：待处理组(D,A)在前、组内来信倒序；B 次之；无来信 C（即使发件最新）置底。
        assertEquals(4L, repository.countConversations("op1", recent))
        assertEquals(listOf(4L, 1L, 2L, 3L), page(recent, size = 100).map { it.expertContactId })
        assertEquals(listOf(4L, 1L), page(recent, size = 2, offset = 0).map { it.expertContactId },
            "第 1 页 = D,A")
        assertEquals(listOf(2L, 3L), page(recent, size = 2, offset = 2).map { it.expertContactId },
            "第 2 页 = B,C；有待处理的第 2 页专家不被第 1 页普通专家压住")

        // 关注：不加待处理优先，纯来信倒序 + NULL(无来信)置底 → B,D,A,C
        val followed = page(username = "op1", filter = recent.copy(followed = true))
        assertEquals(listOf(2L, 4L, 1L, 3L), followed.map { it.expertContactId },
            "关注 B,D,A,C（C 无来信恒最后，即使其发件最新）")

        // 待处理：只含 pending 专家、来信倒序 → D,A
        val pending = page(username = "op1", filter = recent.copy(pendingOnly = true))
        assertEquals(listOf(4L, 1L), pending.map { it.expertContactId })
        assertTrue(pending.all { it.pendingCount > 0L })

        // 把 D 的待处理信标为已处理后再看全部：只剩 A 待处理 → A,B,D,C
        jdbcTemplate.update("UPDATE inbound_mail_processing SET process_status = 'PROCESSED' WHERE id = ?",
            dProcessingId)
        val afterProcess = page(recent, size = 100)
        assertEquals(listOf(1L, 2L, 4L, 3L), afterProcess.map { it.expertContactId },
            "D 处理后全部 = A,B,D,C")
        assertEquals(listOf(1L, 2L), page(recent, size = 2, offset = 0).map { it.expertContactId })
        assertEquals(listOf(4L, 3L), page(recent, size = 2, offset = 2).map { it.expertContactId })

        // X2：给 C 再发一封更晚的发件 → latestMessage 更新，但专家排序不提升（C 仍最后）。
        insertOutbound(3, "acc-a", "QA_REPLY", "SENT", "C outbound later", "2026-09-11 09:00:00")
        val afterNewOutbound = page(recent, size = 100)
        assertEquals(listOf(1L, 2L, 4L, 3L), afterNewOutbound.map { it.expertContactId },
            "新发件只影响 latestMessage，不提升无来信专家的排序")
        val latest = repository.latestMessageByContacts(listOf(3L), allAccounts, null)
        assertEquals("C outbound later", latest[3L]!!.subject)
        assertEquals(MailboxConversationRepository.SOURCE_MAIL_RECORD, latest[3L]!!.source)
    }

    @Test
    fun `page and count are empty when no mail exists in the account range`() {
        assertEquals(0L, repository.countConversations("", emptyFilter()))
        assertTrue(page(emptyFilter()).isEmpty())
        assertTrue(page(emptyFilter(), size = 2, offset = 0).isEmpty())
    }

    @Test
    fun `keyword matches subject or body inside one message and never leaks into summary`() {
        seedContact(5, "Eve Expert", "eve@example.org", "0000-0000-0000-0005")
        seedContact(6, "Fay Expert", "fay@example.org", "0000-0000-0000-0006")
        // 专家 5：两封来信——P1 正文含 meeting-z9（主题/clean 不含），P2 无关键词。
        insertProcessing(5, "acc-a", 1001, "PROCESSED", "Weekly sync", "2026-09-02 09:00:00",
            "kw-p1", "eve@example.org", body = "discuss meeting-z9 agenda", cleanedBody = "cleaned-p1")
        insertProcessing(5, "acc-a", 1002, "PROCESSED", "No keyword here", "2026-09-04 09:00:00",
            "kw-p2", "eve@example.org", body = "plain body", cleanedBody = "plain cleaned")
        // 专家 6：主题含关键词（正文不含）。
        insertProcessing(6, "acc-a", 1003, "PROCESSED", "meeting-z9 agenda", "2026-09-03 09:00:00",
            "kw-p3", "fay@example.org", body = "no keyword inside", cleanedBody = "cleaned-p3")

        val byBody = page(filter(keyword = "meeting-z9"))
        assertEquals(listOf(5L, 6L), byBody.map { it.expertContactId },
            "正文-only 命中 5、主题命中 6；来信倒序稳定（5 最新来信 09-04 > 6 的 09-03）")
        assertEquals(2L, byBody.first { it.expertContactId == 5L }.receivedCount,
            "keyword 只限定 membership，聚合仍是全历史 2 封")
        assertEquals(1L, byBody.first { it.expertContactId == 6L }.receivedCount)

        // 旧 subject 参数继续只搜主题：5 的正文-only 关键词不命中，6 命中。
        val bySubject = page(filter(subject = "meeting-z9"))
        assertEquals(listOf(6L), bySubject.map { it.expertContactId })

        // count 与 page 口径一致
        assertEquals(2L, repository.countConversations("", filter(keyword = "meeting-z9")))
    }

    @Test
    fun `recipient email matches outbound via contact email and inbound via from alias separately`() {
        seedContact(5, "Eve Expert", "eve@example.org", "0000-0000-0000-0005")
        seedContact(6, "Fay Expert", "fay@example.org", "0000-0000-0000-0006")
        insertOutbound(5, "acc-a", "INTRODUCTION", "SENT", "To Eve", "2026-09-02 09:00:00")
        insertOutbound(6, "acc-a", "INTRODUCTION", "SENT", "To Fay", "2026-09-02 09:00:00")
        // Fay 的来信 from_email 是别名，与 expert_email 不同（证明走 inbound 侧匹配）。
        insertProcessing(6, "acc-a", 1101, "PROCESSED", "Re: intro", "2026-09-05 09:00:00",
            "rec-alias", "alias-fay@elsewhere.org")

        val byContactEmail = page(filter(recipientEmail = "fay@example.org"))
        assertEquals(listOf(6L), byContactEmail.map { it.expertContactId },
            "专家邮箱命中 Fay 的出站 EXISTS")
        val byAlias = page(filter(recipientEmail = "alias-fay@elsewhere.org"))
        assertEquals(listOf(6L), byAlias.map { it.expertContactId },
            "别名命中 Fay 的入站 from_email EXISTS（不得要求同专家邮箱）")
        val byEve = page(filter(recipientEmail = "eve@example.org"))
        assertEquals(listOf(5L), byEve.map { it.expertContactId })

        val miss = page(filter(recipientEmail = "nobody@example.org"))
        assertTrue(miss.isEmpty())
    }

    @Test
    fun `one message must satisfy every message level condition across directions`() {
        seedContact(7, "Grace Expert", "grace@example.org", "0000-0000-0000-0007")
        // G(7)：出站主题 Quantum（09-01），入站主题 Other（09-08）——主题与日期分属两封。
        insertOutbound(7, "acc-a", "INTRODUCTION", "SENT", "Quantum", "2026-09-01 09:00:00")
        insertProcessing(7, "acc-a", 1201, "PROCESSED", "Other", "2026-09-08 09:00:00",
            "mix-g", "grace@example.org")

        // 主题匹配出站、日期窗口只覆盖入站：同一封消息不成立 → 不联合凑出 G。
        val mixed = page(
            filter(
                startTime = LocalDateTime.of(2026, 9, 5, 0, 0),
                endTime = LocalDateTime.of(2026, 9, 9, 0, 0),
                subject = "Quantum"
            )
        )
        assertTrue(mixed.isEmpty(), "方向/主题/日期不得跨消息拼凑出专家")

        // 单独日期窗口命中入站（Other 09-08）；单独主题命中出站。
        assertEquals(listOf(7L),
            page(filter(startTime = LocalDateTime.of(2026, 9, 5, 0, 0), endTime = LocalDateTime.of(2026, 9, 9, 0, 0)))
                .map { it.expertContactId })
        assertEquals(listOf(7L), page(filter(subject = "Quantum")).map { it.expertContactId })
    }

    @Test
    fun `q and followed can never be bypassed by the other direction EXISTS`() {
        // Alice(1)：出站 Quantum。Bob(2)：出站 Other + 一封任意入站（旧括号缺陷下会经
        // 入站 EXISTS 绕过 q/followed）。
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Quantum", "2026-09-01 09:00:00")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "Other", "2026-09-01 09:00:00")
        insertProcessing(2, "acc-a", 1301, "PROCESSED", "Anything", "2026-09-08 09:00:00",
            "bypass-bob", "bob@example.org")
        jdbcTemplate.update(
            "INSERT INTO expert_follow (username, expert_contact_id, created_at) VALUES (?, ?, ?)",
            "op1", 1L, Timestamp.valueOf(LocalDateTime.of(2026, 9, 1, 10, 0))
        )

        // q=alice + subject=Quantum：Bob 姓/邮箱不匹配 q，入站 EXISTS 不得把他带进来。
        val qFiltered = page(username = "op1", filter = filter(q = "alice", subject = "Quantum"))
        assertEquals(listOf(1L), qFiltered.map { it.expertContactId })

        // followed=true + subject=Quantum：Bob 未关注，入站 EXISTS 不得绕过关注。
        val followedFiltered = page(username = "op1", filter = filter(followed = true, subject = "Quantum"))
        assertEquals(listOf(1L), followedFiltered.map { it.expertContactId })
        assertEquals(1L, repository.countConversations("op1", filter(followed = true, subject = "Quantum")))
    }

    @Test
    fun `keyword and recipient filters keep pending count and latest inbound at full range`() {
        seedContact(8, "Helen Expert", "helen@example.org", "0000-0000-0000-0008")
        // H(8)：一封 MANUAL_REVIEW（pending）+ 一封 PROCESSED（正文含 unique-term）。
        insertProcessing(8, "acc-a", 1401, "MANUAL_REVIEW", "Pending topic", "2026-09-01 09:00:00",
            "full-h", "h@example.org")
        insertProcessing(8, "acc-a", 1402, "PROCESSED", "Processed topic", "2026-09-06 09:00:00",
            "full-h2", "h@example.org", body = "contains alpha-marker-77", cleanedBody = "cleaned-h2")

        val rows = page(filter(keyword = "alpha-marker-77"))
        assertEquals(listOf(8L), rows.map { it.expertContactId })
        assertEquals(2L, rows[0].receivedCount, "筛选后聚合仍为全账号范围")
        assertEquals(1L, rows[0].pendingCount, "pending 由另一封 MANUAL_REVIEW 统计，不随关键词 membership 缩水")
        assertEquals(1L, repository.countConversations("", filter(keyword = "alpha-marker-77")))

        val latestInbound = repository.latestInboundByContacts(listOf(8L), allAccounts, null)
        assertEquals("full-h2", latestInbound[8L]!!.messageId, "最近来信仍取全账号范围最新一封")
    }

    // ------------------------------------------------------------------
    // 01：挂起筛选与批量摘要
    // ------------------------------------------------------------------

    @Test
    fun `suspended experts leave pending and replied but remain in all and followed`() {
        // 1：有 SENT 出站 + 真实来信 → 具备已回复资格（未关注）
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A", "2026-09-01 09:00:00")
        insertProcessing(1, "acc-a", 2001, "PROCESSED", "Re A", "2026-09-02 09:00:00",
            "susp-a", "alice@example.org")
        // 3：同样具备已回复资格，但被 op1 关注 → 原 repliedOnly 语义将其排除
        insertOutbound(3, "acc-a", "INTRODUCTION", "SENT", "Intro C", "2026-09-01 09:00:00")
        insertProcessing(3, "acc-a", 2003, "PROCESSED", "Re C", "2026-09-02 09:00:00",
            "susp-c", "carol@example.org")
        // 4：一封 MANUAL_REVIEW 待处理
        insertProcessing(4, "acc-a", 2004, "MANUAL_REVIEW", "Re D", "2026-09-03 09:00:00",
            "susp-d", "dan@example.org")
        jdbcTemplate.update(
            "INSERT INTO expert_follow (username, expert_contact_id, created_at) VALUES ('op1', 3, NOW())"
        )
        insertSuspension("op1", 4L, "等待材料")

        // 待处理：D 被当前用户挂起后移出（NOT EXISTS）
        assertTrue(page(username = "op1", filter = filter(pendingOnly = true)).isEmpty(),
            "挂起的待处理专家不再进待处理")
        // 已挂起：只看有行（不加 pending>0）
        assertEquals(listOf(4L),
            page(username = "op1", filter = filter(suspendedOnly = true)).map { it.expertContactId })
        assertEquals(1L, repository.countConversations("op1", filter(suspendedOnly = true)))
        // 已回复：1 命中；3 因被 op1 关注按原规则排除，D 无出站资格
        assertEquals(listOf(1L),
            page(username = "op1", filter = filter(repliedOnly = true)).map { it.expertContactId })
        // 全部：挂起专家仍保留
        assertTrue(page(username = "op1", filter = emptyFilter()).any { it.expertContactId == 4L })
        // 关注：挂起不改变关注可见性
        assertEquals(listOf(3L),
            page(username = "op1", filter = filter(followed = true)).map { it.expertContactId })

        // 挂起已回复专家后也移出已回复；另一用户不受影响
        insertSuspension("op1", 1L, null)
        assertTrue(page(username = "op1", filter = filter(repliedOnly = true)).isEmpty(),
            "挂起的已回复专家移出已回复")
        assertEquals(listOf(1L, 3L),
            page(username = "op2", filter = filter(repliedOnly = true)).map { it.expertContactId }.sorted(),
            "op1 的挂起/关注不影响 op2")
        assertTrue(page(username = "op2", filter = filter(suspendedOnly = true)).isEmpty())

        // suspendedOnly 与 pendingOnly 同传：冲突条件按 AND 得空集
        assertTrue(page(username = "op1", filter = filter(pendingOnly = true, suspendedOnly = true)).isEmpty())

        // 取消行后恢复原归类（只删挂起行，不动其它状态）
        jdbcTemplate.update(
            "DELETE FROM expert_mailbox_suspension WHERE username = 'op1' AND expert_contact_id = 4"
        )
        assertEquals(listOf(4L),
            page(username = "op1", filter = filter(pendingOnly = true)).map { it.expertContactId })
    }

    @Test
    fun `suspension state batch aggregates cross account pending excluding simulator and missing accounts`() {
        seedAccount("SIMULATOR_NOOP")
        seedContact(5, "Eve Expert", "eve@example.org", "0000-0000-0000-0005")
        // 4：acc-a + disabled inactive-acc 的真实待处理都计入；模拟器/不存在账号/已处理不计。
        insertProcessing(4, "acc-a", 2101, "MANUAL_REVIEW", "p1", "2026-09-01 09:00:00",
            "batch-1", "dan@example.org")
        insertProcessing(4, "inactive-acc", 2102, "MANUAL_REVIEW", "p2", "2026-09-02 09:00:00",
            "batch-2", "dan@example.org")
        insertProcessing(4, "SIMULATOR_NOOP", 2103, "MANUAL_REVIEW", "p3", "2026-09-03 09:00:00",
            "batch-3", "dan@example.org")
        insertProcessing(4, "ghost-acc", 2104, "MANUAL_REVIEW", "p4", "2026-09-04 09:00:00",
            "batch-4", "dan@example.org")
        insertProcessing(4, "acc-a", 2105, "PROCESSED", "p5", "2026-09-05 09:00:00",
            "batch-5", "dan@example.org")
        insertSuspension("op1", 4L, "等待材料")
        insertSuspension("op1", 5L, null)

        val states = repository.suspensionStatesByContacts("op1", listOf(4L, 5L, 1L))
        assertTrue(states[4L]!!.suspended)
        assertEquals("等待材料", states[4L]!!.suspendReason)
        assertEquals(2L, states[4L]!!.suspensionPendingCount,
            "acc-a 与 disabled inactive-acc 计入；模拟器/不存在账号/已处理不计")
        assertTrue(states[5L]!!.suspended, "reason=null 仍是挂起（I-1）")
        assertNull(states[5L]!!.suspendReason)
        assertEquals(0L, states[5L]!!.suspensionPendingCount)
        assertFalse(states[1L]!!.suspended)
        assertEquals(0L, states[1L]!!.suspensionPendingCount)

        // 挂起和待处理均按当前处理人隔离。
        val op2 = repository.suspensionStatesByContacts("op2", listOf(4L))
        assertFalse(op2[4L]!!.suspended, "op1 的挂起不属于 op2")
        assertEquals(0L, op2[4L]!!.suspensionPendingCount)

        // 空集合短路：不执行 IN ()。
        assertTrue(repository.suspensionStatesByContacts("op1", emptyList()).isEmpty())
    }

    @Test
    fun `suspended pagination keeps count and page on the same predicate even at zero pending`() {
        // 45 位专家：奇数号已处理（0 待处理）后挂起，偶数号留待处理但未挂起。
        for (id in 5L..49L) {
            seedContact(id, "Expert $id", "expert$id@example.org", "0000-0000-0000-%04d".format(id))
            insertProcessing(
                id, "acc-a", 3000L + id,
                if (id % 2L == 0L) "MANUAL_REVIEW" else "PROCESSED",
                "Re $id", "2026-09-%02d 09:00:00".format(1 + (id % 27L)),
                "susp-page-$id", "expert$id@example.org"
            )
        }
        val suspendedIds = (5L..49L).filter { it % 2L == 1L }
        suspendedIds.forEach { insertSuspension("op1", it, null) }

        val suspendedFilter = filter(suspendedOnly = true)
        assertEquals(suspendedIds.size.toLong(), repository.countConversations("op1", suspendedFilter),
            "count 与 page 同谓词；零待处理的挂起专家仍计数")

        val collected = mutableListOf<Long>()
        var offset = 0L
        while (true) {
            val rows = page(username = "op1", filter = suspendedFilter, size = 10, offset = offset)
            if (rows.isEmpty()) break
            collected += rows.map { it.expertContactId }
            offset += 10
        }
        assertEquals(suspendedIds.sorted(), collected.sorted(), "跨页无重复/缺失")
        assertEquals(collected.size, collected.toSet().size)

        // explain 与 count/page 同筛选（不抛异常且产出计划行）。
        assertTrue(repository.explainConversationsPage("op1", suspendedFilter, 10, 0).isNotEmpty())
    }

    // ------------------------------------------------------------------
    // 01：三态标记筛选、分页、排序与投影
    // ------------------------------------------------------------------

    @Test
    fun `progress status projection and provided filter are per user`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A1", "2026-09-01 09:00:00")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "B1", "2026-09-01 09:00:00")
        insertOutbound(3, "acc-a", "INTRODUCTION", "SENT", "C1", "2026-09-01 09:00:00")
        insertMark("op1", 1L, "PROVIDED")
        insertMark("op1", 2L, "FOLLOWING")
        insertMark("op2", 3L, "PROVIDED")

        val all = page(username = "op1", filter = emptyFilter())
        assertEquals(MailboxProgressStatus.PROVIDED, all.first { it.expertContactId == 1L }.progressStatus)
        assertFalse(all.first { it.expertContactId == 1L }.followed, "已提供不是跟进中")
        assertEquals(MailboxProgressStatus.FOLLOWING, all.first { it.expertContactId == 2L }.progressStatus)
        assertTrue(all.first { it.expertContactId == 2L }.followed)
        assertEquals(MailboxProgressStatus.NONE, all.first { it.expertContactId == 3L }.progressStatus,
            "op2 的标记不属于 op1，投影为 NONE")

        assertEquals(listOf(1L),
            page(username = "op1", filter = filter(providedOnly = true)).map { it.expertContactId })
        assertEquals(listOf(2L),
            page(username = "op1", filter = filter(followed = true)).map { it.expertContactId })
        assertEquals(listOf(3L),
            page(username = "op2", filter = filter(providedOnly = true)).map { it.expertContactId })

        // I-4：同一行状态互斥，同传两个筛选得空集（count 与 page 同谓词）。
        val conflicting = filter(followed = true, providedOnly = true)
        assertTrue(page(username = "op1", filter = conflicting).isEmpty())
        assertEquals(0L, repository.countConversations("op1", conflicting))
        assertEquals(1L, repository.countConversations("op1", filter(providedOnly = true)))
        assertEquals(1L, repository.countConversations("op1", filter(followed = true)))
    }

    @Test
    fun `provided pagination keeps total and page on the same predicate`() {
        val providedIds = (5L..25L).toList()
        for (id in providedIds) {
            seedContact(id, "Expert $id", "expert$id@example.org", "0000-0000-0000-%04d".format(id))
            insertOutbound(id, "acc-a", "INTRODUCTION", "SENT", "Intro $id",
                "2026-09-%02d 09:00:00".format(1 + (id % 27L)))
            insertMark("op1", id, "PROVIDED")
        }
        val f = filter(providedOnly = true)
        assertEquals(providedIds.size.toLong(), repository.countConversations("op1", f))

        val first = page(username = "op1", filter = f, size = 20, offset = 0)
        val second = page(username = "op1", filter = f, size = 20, offset = 20)
        assertEquals(20, first.size)
        assertEquals(1, second.size)
        val collected = (first + second).map { it.expertContactId }
        assertEquals(providedIds.sorted(), collected.sorted(), "21 位 = 20 + 1，无重复无缺失")
        assertEquals(collected.size, collected.toSet().size)

        // EXPLAIN 与 page 共用同一投影与谓词，可执行且产出计划行。
        val plan = repository.explainConversationsPage("op1", f, 20, 0)
        assertTrue(plan.isNotEmpty())
    }

    @Test
    fun `provided filter ANDs with q account date subject and label`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Quantum Progress", "2026-09-05 09:00:00")
        insertOutbound(2, "acc-b", "INTRODUCTION", "SENT", "Materials Progress", "2026-09-05 09:00:00")
        val inbound1 = insertProcessing(1, "acc-a", 4301, "PROCESSED", "Re A",
            "2026-09-06 09:00:00", "prov-a", "alice@example.org")
        insertTag(inbound1, "CUSTOM", "提供材料")
        insertMark("op1", 1L, "PROVIDED")
        insertMark("op1", 2L, "PROVIDED")

        assertEquals(listOf(1L),
            page(username = "op1", filter = filter(providedOnly = true, q = "alice")).map { it.expertContactId },
            "已提供 AND q")
        assertEquals(listOf(1L),
            page(username = "op1", filter = filter(providedOnly = true, accountCode = "acc-a"))
                .map { it.expertContactId },
            "已提供 AND 账号")
        assertEquals(listOf(1L),
            page(
                username = "op1",
                filter = filter(
                    providedOnly = true,
                    subject = "Quantum",
                    startTime = LocalDateTime.of(2026, 9, 4, 0, 0),
                    endTime = LocalDateTime.of(2026, 9, 9, 0, 0)
                )
            ).map { it.expertContactId },
            "已提供 AND 主题/日期")
        assertEquals(listOf(1L),
            page(username = "op1", filter = filter(providedOnly = true, label = "提供材料"))
                .map { it.expertContactId },
            "已提供 AND 标签")
        assertEquals(1L, repository.countConversations(
            "op1", filter(providedOnly = true, q = "alice")
        ))
    }

    @Test
    fun `provided ordering follows latest real inbound then contact id with nulls last`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A", "2026-09-01 09:00:00")
        insertProcessing(1, "acc-a", 4401, "PROCESSED", "Re A", "2026-09-02 09:00:00",
            "ord-a", "alice@example.org")
        // 2：只有发件（无真实来信）→ 置底，即使发件时间最新。
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "B", "2026-09-09 09:00:00")
        insertOutbound(3, "acc-a", "INTRODUCTION", "SENT", "C", "2026-09-05 09:00:00")
        insertProcessing(3, "acc-a", 4403, "PROCESSED", "Re C", "2026-09-06 09:00:00",
            "ord-c", "carol@example.org")
        listOf(1L, 2L, 3L).forEach { insertMark("op1", it, "PROVIDED") }

        assertEquals(listOf(3L, 1L, 2L),
            page(username = "op1", filter = filter(providedOnly = true)).map { it.expertContactId },
            "最近真实来信倒序，无来信置底，不因发送时间提升")
    }

    @Test
    fun `replied filter excludes both provided and following until the mark is cleared`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "A", "2026-09-01 09:00:00")
        insertProcessing(1, "acc-a", 4501, "PROCESSED", "Re A", "2026-09-02 09:00:00",
            "rp-a", "alice@example.org")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "B", "2026-09-01 09:00:00")
        insertProcessing(2, "acc-a", 4502, "PROCESSED", "Re B", "2026-09-02 09:00:00",
            "rp-b", "bob@example.org")
        insertMark("op1", 1L, "PROVIDED")
        insertMark("op1", 2L, "FOLLOWING")

        assertTrue(page(username = "op1", filter = filter(repliedOnly = true)).isEmpty(),
            "FOLLOWING 与 PROVIDED 都按 NOT EXISTS 整行排除")
        assertEquals(listOf(1L, 2L),
            page(username = "op2", filter = filter(repliedOnly = true)).map { it.expertContactId }.sorted(),
            "op1 的标记不影响 op2")

        // 取消标记（删行）后按原已回复资格恢复；不改变水位。
        jdbcTemplate.update("DELETE FROM expert_follow WHERE username = 'op1' AND expert_contact_id = 1")
        assertEquals(listOf(1L),
            page(username = "op1", filter = filter(repliedOnly = true)).map { it.expertContactId })
        assertTrue(page(username = "op1", filter = filter(providedOnly = true)).isEmpty(),
            "取消标记后已提供队列不再含该专家")
        assertEquals(listOf(2L),
            page(username = "op1", filter = filter(followed = true)).map { it.expertContactId },
            "取消 1 的标记不影响仍为跟进中的 2")
    }

    // ------------------------------------------------------------------
    // 首封自动回复归类后的队列/挂起计数（I-3/I-7）
    // ------------------------------------------------------------------

    @Test
    fun `auto-response reclassification removes only that first reply from pending views`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A", "2026-09-01 09:00:00")
        insertProcessing(1, "acc-a", 5101, "MANUAL_REVIEW", "Re: Intro A",
            "2026-09-01 09:00:19", "auto-a", "alice@example.org")
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "Intro B", "2026-09-01 09:00:00")
        insertProcessing(2, "acc-a", 5102, "MANUAL_REVIEW", "Re: Intro B",
            "2026-09-01 10:00:00", "manual-b", "bob@example.org")
        // 未关联来信必须保持原 MANUAL_REVIEW，不受本次归类影响。
        jdbcTemplate.update(
            """
            INSERT INTO inbound_mail_processing
                (sender_account_code, uid_validity, imap_uid, message_id, from_email, subject,
                 body, cleaned_body, received_at, process_status, process_reason, reason_type, expert_contact_id)
            VALUES ('acc-a', 1, 5103, 'unmatched-c', 'stranger@example.org', 'Re: something',
                    'body', 'cleaned', '2026-09-01 09:30:00', 'MANUAL_REVIEW', 'CONTACT_NOT_FOUND',
                    'UNMATCHED_CONTACT', NULL)
            """.trimIndent()
        )

        assertEquals(listOf(1L, 2L), page(filter(pendingOnly = true)).map { it.expertContactId }.sorted())
        assertEquals(1L, repository.suspensionStatesByContacts("op1", listOf(1L))[1L]!!.suspensionPendingCount)

        // I-3：与收信事务同形的条件写入（只改四个归类字段）。
        jdbcTemplate.update(
            """
            UPDATE inbound_mail_processing
               SET process_status = 'PROCESSED',
                   process_reason = 'AUTO_RESPONSE_FAST_5M',
                   reason_type = 'AUTO_RESPONSE',
                   resolved_at = NULL,
                   resolved_by = NULL,
                   updated_at = NOW()
             WHERE message_id = 'auto-a' AND process_status = 'MANUAL_REVIEW'
            """.trimIndent()
        )

        assertTrue(page(filter(repliedOnly = true)).none { it.expertContactId == 1L },
            "尚未确认的自动回复不进入已回复")
        jdbcTemplate.update("UPDATE inbound_mail_processing SET pending_owner_username = 'admin' WHERE message_id = 'auto-a'")
        val confirmation = inboundProcessingRepository.findUnmatchedManualReviewQueue(listOf("acc-a"), null, 20, 0)
        assertEquals(setOf("auto-a", "unmatched-c"), confirmation.map { it.messageId }.toSet())
        assertEquals(2L, inboundProcessingRepository.countUnmatchedManualReviewQueue(listOf("acc-a"), null))
        assertEquals(listOf("auto-a"), inboundProcessingRepository
            .findUnmatchedManualReviewQueue(listOf("acc-a"), "Intro A", 1, 0).map { it.messageId })
        val pending = page(filter(pendingOnly = true))
        assertEquals(listOf(2L), pending.map { it.expertContactId },
            "被排除的首封离开待处理；第二封普通回复保持待处理")
        val alice = page(emptyFilter()).first { it.expertContactId == 1L }
        assertEquals(0L, alice.pendingCount)
        assertEquals(1L, alice.receivedCount, "已排除首封仍计入已收件统计")
        assertEquals(0L, repository.suspensionStatesByContacts("op1", listOf(1L))[1L]!!.suspensionPendingCount)
        assertEquals(1L, repository.suspensionStatesByContacts("op1", listOf(2L))[2L]!!.suspensionPendingCount)
        assertEquals(2L, jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM inbound_mail_processing WHERE process_status = 'MANUAL_REVIEW'",
            Long::class.java
        ), "未关联来信与第二封仍为 MANUAL_REVIEW")
        assertEquals(1L, jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM inbound_mail_processing WHERE process_status = 'PROCESSED' " +
                "AND process_reason = 'AUTO_RESPONSE_FAST_5M' AND reason_type = 'AUTO_RESPONSE' " +
                "AND resolved_at IS NULL AND resolved_by IS NULL",
            Long::class.java
        ))
    }

    @Test
    fun `concurrent first replies serialize on the contact row and only the committed one is eligible`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A", "2026-09-01 09:00:00")
        val received = firstReplyReceived(6001, "2026-09-01 09:00:10")
        val firstResult = AtomicReference<String?>()
        val secondResult = AtomicReference<String?>()
        val firstLocked = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit(Callable {
                TransactionTemplate(transactions).execute {
                    inboundAutoResponseDetector.lockContact(1L)
                    firstResult.set(inboundAutoResponseDetector.evaluateFirstReply(1L, "acc-a", received))
                    firstLocked.countDown()
                    check(releaseFirst.await(20, TimeUnit.SECONDS)) { "first transaction was not released" }
                    insertProcessing(1, "acc-a", 6001, "MANUAL_REVIEW", "Re: Intro A",
                        "2026-09-01 09:00:10", "concurrent-1", "alice@example.org")
                }
            })
            assertTrue(firstLocked.await(20, TimeUnit.SECONDS), "first transaction must acquire the contact lock")
            val second = pool.submit(Callable {
                TransactionTemplate(transactions).execute {
                    secondStarted.countDown()
                    inboundAutoResponseDetector.lockContact(1L)
                    secondResult.set(inboundAutoResponseDetector.evaluateFirstReply(1L, "acc-a", received))
                }
            })
            assertTrue(secondStarted.await(20, TimeUnit.SECONDS))
            releaseFirst.countDown()
            first.get(30, TimeUnit.SECONDS)
            second.get(30, TimeUnit.SECONDS)
        } finally {
            releaseFirst.countDown()
            pool.shutdownNow()
        }

        assertEquals(InboundAutoResponseDetector.AUTO_RESPONSE_FAST_5M, firstResult.get())
        assertNull(secondResult.get(), "第二事务在锁释放后必须看见已提交的首封记录")
    }

    @Test
    fun `rolled back first reply does not consume first-reply eligibility`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A", "2026-09-01 09:00:00")
        val received = firstReplyReceived(6002, "2026-09-01 09:00:10")
        val tx = TransactionTemplate(transactions)

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            tx.execute {
                inboundAutoResponseDetector.lockContact(1L)
                assertEquals(
                    InboundAutoResponseDetector.AUTO_RESPONSE_FAST_5M,
                    inboundAutoResponseDetector.evaluateFirstReply(1L, "acc-a", received)
                )
                insertProcessing(1, "acc-a", 6002, "MANUAL_REVIEW", "Re: Intro A",
                    "2026-09-01 09:00:10", "rollback-1", "alice@example.org")
                throw IllegalStateException("force rollback")
            }
        }

        val reason = tx.execute {
            inboundAutoResponseDetector.lockContact(1L)
            inboundAutoResponseDetector.evaluateFirstReply(1L, "acc-a", received)
        }
        assertEquals(InboundAutoResponseDetector.AUTO_RESPONSE_FAST_5M, reason,
            "回滚释放资格，下一次事务仍是首封")
        assertEquals(0L, jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM inbound_mail_processing WHERE message_id = 'rollback-1'",
            Long::class.java
        ))
    }

    @Test
    fun `any existing reply history blocks eligibility across accounts and both tables`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A", "2026-09-01 09:00:00")
        // 只有 INBOUND mail_record 的历史（人工绑定等场景可能没有 processing）。
        insertInboundMailRecord(1, "acc-a", "legacy-history", "2026-09-01 09:05:00")
        // 只有 processing 的历史，且发生在另一个逻辑账号。
        insertOutbound(2, "acc-a", "INTRODUCTION", "SENT", "Intro B", "2026-09-01 09:00:00")
        insertProcessing(2, "acc-b", 6101, "PROCESSED", "Re: Intro B",
            "2026-09-01 09:04:00", "bound-history", "bob@example.org")
        val tx = TransactionTemplate(transactions)

        assertNull(tx.execute {
            inboundAutoResponseDetector.lockContact(1L)
            inboundAutoResponseDetector.evaluateFirstReply(
                1L, "acc-a", firstReplyReceived(6102, "2026-09-01 09:00:10")
            )
        }, "已有 INBOUND 记录必须阻止首封资格")
        assertNull(tx.execute {
            inboundAutoResponseDetector.lockContact(2L)
            inboundAutoResponseDetector.evaluateFirstReply(
                2L, "acc-a", firstReplyReceived(6103, "2026-09-01 09:00:10")
            )
        }, "首封范围跨账号：其他逻辑账号的 processing 历史也算已有回复")
    }

    @Test
    fun `five minute anchor is scoped to the same logical account`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "Intro A", "2026-09-01 09:00:00")
        insertOutbound(1, "acc-b", "INTRODUCTION", "SENT", "Intro A2", "2026-09-01 09:00:00")
        val received = firstReplyReceived(6201, "2026-09-01 09:00:19")
        val tx = TransactionTemplate(transactions)

        assertEquals(InboundAutoResponseDetector.AUTO_RESPONSE_FAST_5M, tx.execute {
            inboundAutoResponseDetector.lockContact(1L)
            inboundAutoResponseDetector.evaluateFirstReply(1L, "acc-a", received)
        })
        assertNull(tx.execute {
            inboundAutoResponseDetector.lockContact(1L)
            inboundAutoResponseDetector.evaluateFirstReply(1L, "acc-c", received)
        }, "其他逻辑账号的成功发信不得作为本账号的时间锚点")
    }

    // ------------------------------------------------------------------
    // 02 (I-1/I-2/I-4)：只读账号的 grant 成员过滤与准入读取
    // ------------------------------------------------------------------

    @Test
    fun `reader grant filter counts and pages only the twenty three interleaved grants`() {
        val mailAt = "2026-09-01 09:00:00"
        // 45 名有邮件专家（id 100..144），全部只有同一天发件（无来信 → 稳定 contactId DESC）。
        for (id in 100L..144L) {
            seedContact(id, "Expert $id", "expert$id@example.org", "0000-0000-0000-%04d".format(id))
            insertOutbound(id, "acc-a", "INTRODUCTION", "SENT", "Intro $id", mailAt)
        }
        val granted = (100L..144L).filter { it % 2L == 0L }
        assertEquals(23, granted.size, "23 名交错授权")
        granted.forEach { insertReadAccess(it) }

        // I-4：非 reader 身份口径完全不变；I-1：reader 只数有邮件且授权的专家。
        assertEquals(45L, repository.countConversations("op1", emptyFilter()))
        assertEquals(45L, repository.countConversations("", emptyFilter()))
        assertEquals(23L, repository.countConversations(MailReadOnlyPolicy.READER_USERNAME, emptyFilter()))

        val pages = listOf(0L, 20L, 40L).map { offset ->
            page(emptyFilter(), size = 20, offset = offset, username = MailReadOnlyPolicy.READER_USERNAME)
        }
        assertEquals(listOf(20, 3, 0), pages.map { it.size }, "size=20 → 20 + 3 + 0")
        val ids = pages.flatten().map { it.expertContactId }
        assertEquals(23, ids.size)
        assertEquals(23, ids.toSet().size, "页间无重复")
        assertTrue(ids.all { it in granted }, "页内绝不出现未授权专家：$ids")
    }

    @Test
    fun `reader without any grant sees zero experts while admin stays unchanged`() {
        insertOutbound(1, "acc-a", "INTRODUCTION", "SENT", "s1", "2026-09-01 09:00:00")
        insertOutbound(2, "acc-b", "INTRODUCTION", "SENT", "s2", "2026-09-02 09:00:00")

        assertEquals(0L, repository.countConversations(MailReadOnlyPolicy.READER_USERNAME, emptyFilter()))
        assertTrue(page(emptyFilter(), username = MailReadOnlyPolicy.READER_USERNAME).isEmpty())
        assertEquals(2L, repository.countConversations("op1", emptyFilter()))
    }

    @Test
    fun `reader acl ANDs with q account direction date subject keyword and status filters`() {
        seedContact(5, "Eve Expert", "eve@example.org", "0000-0000-0000-0005")
        seedContact(6, "Fay Expert", "fay@example.org", "0000-0000-0000-0006")
        insertOutbound(5, "acc-a", "INTRODUCTION", "SENT", "Alpha intro", "2026-09-01 09:00:00")
        insertOutbound(6, "acc-a", "INTRODUCTION", "SENT", "Beta intro", "2026-09-02 09:00:00")
        insertProcessing(5, "acc-a", 5001, "MANUAL_REVIEW", "Re Alpha", "2026-09-03 09:00:00",
            "acl-p5", "eve@example.org", body = "alpha keyword", cleanedBody = "alpha keyword")
        insertReadAccess(5)
        insertMark("user1", 5, "FOLLOWING")

        val reader = MailReadOnlyPolicy.READER_USERNAME
        // 姓名/邮箱 q：未授权专家的姓名与邮箱都不可见。
        assertEquals(1L, repository.countConversations(reader, filter(q = "Eve")))
        assertEquals(0L, repository.countConversations(reader, filter(q = "Fay")))
        assertEquals(0L, repository.countConversations(reader, filter(q = "fay@example.org")))
        // 账号范围：accepted 账号内也只在授权集内计数。
        assertEquals(1L, repository.countConversations(reader, filter(accountCode = "acc-a")))
        assertEquals(0L, repository.countConversations(reader, filter(accountCode = "acc-b")))
        // 方向 + 主题 + 关键词 + 日期：只有已授权专家 5 的消息可命中。
        assertEquals(1L, repository.countConversations(reader, filter(direction = "INBOUND")))
        assertEquals(1L, repository.countConversations(reader, filter(subject = "Re Alpha")))
        assertEquals(0L, repository.countConversations(reader, filter(subject = "Beta")))
        assertEquals(1L, repository.countConversations(reader, filter(keyword = "alpha keyword")))
        assertEquals(0L, repository.countConversations(reader, filter(keyword = "Beta")))
        // 日期区间只覆盖未授权专家 6 的发件日 → reader 0，admin 1（ACL 与日期同时成立）。
        val onlySecondDay = filter(
            startTime = LocalDateTime.of(2026, 9, 2, 0, 0),
            endTime = LocalDateTime.of(2026, 9, 3, 0, 0)
        )
        assertEquals(0L, repository.countConversations(reader, onlySecondDay))
        assertEquals(1L, repository.countConversations("op1", onlySecondDay))
        // 状态筛选与 ACL 同层 AND。
        assertEquals(0L, repository.countConversations(reader, filter(pendingOnly = true)),
            "READ grant does not transfer another actor's pending mail")
        assertEquals(1L, repository.countConversations(reader, filter(followed = true)))

        // 页面同样受 ACL：q=Fay 的空结果不是「先取全量页再过滤」的表象。
        assertTrue(page(filter(q = "Fay"), username = reader).isEmpty())
        assertEquals(listOf(5L), page(emptyFilter(), username = reader).map { it.expertContactId })
    }

    @Test
    fun `reader explain keeps the grant exists in the plan`() {
        for (id in 5L..24L) {
            seedContact(id, "Expert $id", "expert$id@example.org", "0000-0000-0000-%04d".format(id))
            insertOutbound(id, "acc-a", "INTRODUCTION", "SENT", "Intro $id", "2026-09-01 09:00:00")
            insertReadAccess(id)
        }
        val plan = repository.explainConversationsPage(
            MailReadOnlyPolicy.READER_USERNAME,
            filter(accountCode = "acc-a"),
            size = 20,
            offset = 0
        )
        assertTrue(plan.isNotEmpty(), "EXPLAIN 必须产出计划行")
        // MySQL 的 EXPLAIN `table` 列是 SQL 里的表**别名**（grant 子句用 `emra`），不是基表名；
        // 只要计划里出现该半连接行即证明过滤是 SQL 层 EXISTS，而非应用层取全量再 filter。
        assertTrue(
            plan.any { (it["table"] as? String) == "emra" },
            "grant 过滤必须是 SQL 层 EXISTS（不是应用层 filter）：$plan"
        )
        // 计划可重复执行（稳定性），且与 page 使用同一 SQL 形状。
        val again = repository.explainConversationsPage(
            MailReadOnlyPolicy.READER_USERNAME, filter(accountCode = "acc-a"), 20, 0
        )
        assertEquals(plan.size, again.size)
        assertEquals(20, page(emptyFilter(), username = MailReadOnlyPolicy.READER_USERNAME).size)
    }

    @Test
    fun `hasReadAccess is a parameterized existence read that honours revocation immediately`() {
        assertFalse(repository.hasReadAccess(MailReadOnlyPolicy.READER_USERNAME, 1L))
        insertReadAccess(1)
        assertTrue(repository.hasReadAccess(MailReadOnlyPolicy.READER_USERNAME, 1L))
        assertFalse(repository.hasReadAccess("op1", 1L), "grant 只属于固定只读账号")
        assertFalse(repository.hasReadAccess(MailReadOnlyPolicy.READER_USERNAME, 999999L),
            "专家不存在与无授权同为 false（统一 403，不泄露存在性）")
        jdbcTemplate.update("DELETE FROM expert_mail_read_access WHERE expert_contact_id = 1")
        assertFalse(repository.hasReadAccess(MailReadOnlyPolicy.READER_USERNAME, 1L),
            "撤销后同一请求周期之后的读取立即不可见（无缓存）")
    }

    @Test
    fun `chipCounts matches separate countConversations for pending awaitingReply and suspended`() {
        // contact 1: pending (MANUAL_REVIEW, not held)
        insertProcessing(1, "acc-a", 9101, "MANUAL_REVIEW", "Pending 1", "2026-10-01 10:00:00", "m-9101", "alice@example.org", owner = "admin")
        // contact 2: held as AWAITING_REPLY even though it also has MANUAL_REVIEW (must count as awaitingReply, NOT pending)
        insertProcessing(2, "acc-a", 9102, "MANUAL_REVIEW", "Awaiting 2", "2026-10-01 10:05:00", "m-9102", "bob@example.org", owner = "admin")
        jdbcTemplate.update(
            "INSERT INTO expert_mailbox_suspension (username, expert_contact_id, reason, hold_type) " +
                "VALUES ('admin', 2, 'waiting', 'AWAITING_REPLY')"
        )
        // contact 3: held as SUSPENDED with outbound only
        insertOutbound(3, "acc-a", "INTRODUCTION", "SENT", "Intro 3", "2026-10-01 10:10:00")
        jdbcTemplate.update(
            "INSERT INTO expert_mailbox_suspension (username, expert_contact_id, reason, hold_type) " +
                "VALUES ('admin', 3, 'paused', 'SUSPENDED')"
        )
        // contact 4: processed only (not in any of the 3 chips)
        insertProcessing(4, "acc-b", 9104, "PROCESSED", "Done 4", "2026-10-01 10:15:00", "m-9104", "dan@example.org", owner = "admin")

        val base = emptyFilter()
        val chips = repository.chipCounts("admin", base)
        assertEquals(repository.countConversations("admin", base.copy(pendingOnly = true)), chips.pending)
        assertEquals(repository.countConversations("admin", base.copy(awaitingReplyOnly = true)), chips.awaitingReply)
        assertEquals(repository.countConversations("admin", base.copy(suspendedOnly = true)), chips.suspended)
        assertEquals(1L, chips.pending)
        assertEquals(1L, chips.awaitingReply)
        assertEquals(1L, chips.suspended)

        val scoped = base.copy(accountCode = "acc-b")
        val scopedChips = repository.chipCounts("admin", scoped)
        assertEquals(0L, scopedChips.pending)
        assertEquals(0L, scopedChips.awaitingReply)
        assertEquals(0L, scopedChips.suspended)
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private fun emptyFilter() = MailboxConversationRepository.ConversationFilter(accountCodes = allAccounts)

    /** 首封检测用的真实到达时间来信（reliable=true 才允许五分钟规则）。 */
    private fun firstReplyReceived(uid: Long, receivedAt: String): ReceivedMail =
        ReceivedMail(
            imapUid = uid,
            from = "alice@example.org",
            subject = "Re: Intro A",
            body = "body",
            messageId = "msg-$uid",
            inReplyTo = "out-intro",
            receivedAt = LocalDateTime.parse(receivedAt.replace(' ', 'T')),
            uidValidity = 1,
            receivedAtReliable = true
        )

    private fun filter(
        q: String? = null,
        followed: Boolean = false,
        repliedOnly: Boolean = false,
        waitingReply: Boolean = false,
        pendingOnly: Boolean = false,
        accountCode: String? = null,
        direction: String? = null,
        subject: String? = null,
        label: String? = null,
        startTime: LocalDateTime? = null,
        endTime: LocalDateTime? = null,
        recipientEmail: String? = null,
        keyword: String? = null,
        suspendedOnly: Boolean = false,
        providedOnly: Boolean = false
    ) = MailboxConversationRepository.ConversationFilter(
        accountCodes = allAccounts,
        followUpAsOf = LocalDateTime.of(2026, 9, 30, 12, 0),
        accountCode = accountCode,
        q = q,
        followed = followed,
        repliedOnly = repliedOnly,
        waitingReply = waitingReply,
        pendingOnly = pendingOnly,
        direction = direction,
        subject = subject,
        label = label,
        startTime = startTime,
        endTime = endTime,
        recipientEmail = recipientEmail,
        keyword = keyword,
        suspendedOnly = suspendedOnly,
        providedOnly = providedOnly
    )

    private fun page(
        filter: MailboxConversationRepository.ConversationFilter,
        size: Int = 100,
        offset: Long = 0,
        username: String = "op1"
    ): List<MailboxConversationRepository.ConversationSummarySqlRow> =
        repository.pageConversations(username, filter, size, offset)

    private fun sourceRank(source: String): Int = when (source) {
        "MAIL_RECORD" -> 1
        "INBOUND_PROCESSING" -> 2
        else -> error("unexpected source $source")
    }

    private fun cleanup() {
        jdbcTemplate.update("DELETE FROM delayed_manual_reply")
        jdbcTemplate.update("DELETE FROM mailbox_review_draft_event")
        jdbcTemplate.update("DELETE FROM mailbox_review_draft")
        jdbcTemplate.update("DELETE FROM expert_replied_dismissal")
        jdbcTemplate.update("DELETE FROM expert_follow")
        // 01：挂起表 FK→expert_contact，必须在删联系人前清理。
        jdbcTemplate.update("DELETE FROM expert_mailbox_suspension")
        // 02：grant 表 FK→expert_contact（ON DELETE CASCADE），显式清理保证用例间不串。
        jdbcTemplate.update("DELETE FROM expert_mail_read_access")
        jdbcTemplate.update("DELETE FROM inbound_mail_tag")
        jdbcTemplate.update("DELETE FROM mail_attachment_transfer")
        jdbcTemplate.update("DELETE FROM expert_document")
        jdbcTemplate.update("DELETE FROM mail_attachment")
        jdbcTemplate.update("DELETE FROM inbound_mail_processing")
        jdbcTemplate.update("DELETE FROM mail_record")
        jdbcTemplate.update("DELETE FROM expert_contact")
        jdbcTemplate.update("DELETE FROM campaign")
        jdbcTemplate.update("DELETE FROM mail_sender_account")
    }

    private fun seedAccount(code: String) {
        jdbcTemplate.update(
            """
            INSERT INTO mail_sender_account
                (account_code, sender_email, sender_name, smtp_host, smtp_port,
                 smtp_username, smtp_password, imap_host, imap_port, imap_username, imap_password)
            VALUES (?, ?, ?, 'smtp.fixture', 465, ?, ?, 'imap.fixture', 993, ?, ?)
            """.trimIndent(),
            code, "$code@fixture.local", code, code, "pw", code, "pw"
        )
    }

    private fun seedContact(id: Long, name: String, email: String, orcid: String) {
        jdbcTemplate.update("INSERT INTO campaign (id, campaign_code, campaign_name, sender_account_id) " +
            "VALUES (?, ?, 'Fixture', (SELECT id FROM mail_sender_account WHERE account_code = 'acc-a'))",
            id, "FIXTURE-$id")
        jdbcTemplate.update(
            """
            INSERT INTO expert_contact (id, campaign_id, orcid_id, expert_email, expert_name, current_status)
            VALUES (?, ?, ?, ?, ?, 'NEW')
            """.trimIndent(),
            id, id, orcid, email, name
        )
    }

    /** 02 (I-1/I-2)：admin 授予固定只读账号的专家查看权（唯一写路径是 01 的服务，这里直接落库）。 */
    private fun insertReadAccess(contactId: Long, username: String = MailReadOnlyPolicy.READER_USERNAME) {
        jdbcTemplate.update(
            "INSERT INTO expert_mail_read_access (username, expert_contact_id, granted_by, created_at) " +
                "VALUES (?, ?, 'admin', ?)",
            username, contactId, Timestamp.valueOf(LocalDateTime.of(2026, 10, 1, 9, 0))
        )
    }

    private fun insertMark(username: String, contactId: Long, status: String) {
        jdbcTemplate.update(
            "INSERT INTO expert_follow (username, expert_contact_id, created_at, progress_status) " +
                "VALUES (?, ?, ?, ?)",
            username, contactId, Timestamp.valueOf(LocalDateTime.of(2026, 9, 1, 10, 0)), status
        )
    }

    private fun insertOutbound(
        contactId: Long,
        accountCode: String,
        mailType: String,
        sendStatus: String,
        subject: String,
        eventAt: String
    ): Long {
        val (sentAt, createdAt) = if (sendStatus == "SENT") {
            eventAt to eventAt
        } else {
            null to eventAt // FAILED 行 sent_at 恒 NULL；事件时间取 created_at
        }
        return insertAndGetKey(
            """
            INSERT INTO mail_record
                (expert_contact_id, direction, mail_type, sender_account_code, triggered_by,
                 message_id, subject, body, send_status, sent_at, created_at)
            VALUES (?, 'OUTBOUND', ?, ?, 'SYSTEM', ?, ?, 'body', ?, ?, ?)
            """.trimIndent(),
            contactId, mailType, accountCode, "out-${subject.hashCode()}", subject, sendStatus,
            sentAt?.let { Timestamp.valueOf(LocalDateTime.parse(it.replace(' ', 'T'))) },
            Timestamp.valueOf(LocalDateTime.parse(createdAt.replace(' ', 'T')))
        )
    }

    private fun insertInboundMailRecord(
        contactId: Long,
        accountCode: String,
        messageId: String,
        receivedAt: String
    ): Long = insertAndGetKey(
        """
        INSERT INTO mail_record
            (expert_contact_id, direction, mail_type, sender_account_code, message_id,
             subject, body, send_status, received_at, created_at)
        VALUES (?, 'INBOUND', 'REPLY', ?, ?, 'legacy', 'body', 'SENT', ?, ?)
        """.trimIndent(),
        contactId, accountCode, messageId,
        Timestamp.valueOf(LocalDateTime.parse(receivedAt.replace(' ', 'T'))),
        Timestamp.valueOf(LocalDateTime.parse(receivedAt.replace(' ', 'T')))
    )

    private fun insertProcessing(
        contactId: Long,
        accountCode: String,
        imapUid: Long,
        processStatus: String,
        subject: String,
        receivedAt: String,
        messageId: String,
        fromEmail: String,
        body: String = "body",
        cleanedBody: String = "cleaned",
        owner: String = "op1"
    ): Long = insertAndGetKey(
        """
        INSERT INTO inbound_mail_processing
            (sender_account_code, uid_validity, imap_uid, message_id, from_email, subject,
             body, cleaned_body, received_at, process_status, process_reason, expert_contact_id, pending_owner_username)
        VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, 'QA_AUTO_REPLIED', ?, ?)
        """.trimIndent(),
        accountCode, imapUid, messageId, fromEmail, subject, body, cleanedBody,
        Timestamp.valueOf(LocalDateTime.parse(receivedAt.replace(' ', 'T'))),
        processStatus, contactId, owner
    )

    private fun insertTag(processingId: Long, tagType: String, label: String) {
        jdbcTemplate.update(
            """
            INSERT INTO inbound_mail_tag (inbound_processing_id, tag_type, label, source, created_at)
            VALUES (?, ?, ?, 'MANUAL', ?)
            """.trimIndent(),
            processingId, tagType, label,
            Timestamp.valueOf(LocalDateTime.of(2026, 9, 1, 10, 0))
        )
    }

    private fun insertSuspension(username: String, contactId: Long, reason: String?) {
        jdbcTemplate.update(
            """
            INSERT INTO expert_mailbox_suspension (username, expert_contact_id, reason)
            VALUES (?, ?, ?)
            """.trimIndent(),
            username, contactId, reason
        )
    }

    private fun insertAndGetKey(sql: String, vararg args: Any?): Long {
        val keyHolder = org.springframework.jdbc.support.GeneratedKeyHolder()
        jdbcTemplate.update(
            { connection ->
                connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).apply {
                    args.forEachIndexed { index, arg ->
                        when (arg) {
                            is Long -> setLong(index + 1, arg)
                            is Int -> setInt(index + 1, arg)
                            is String -> setString(index + 1, arg)
                            is Timestamp -> setTimestamp(index + 1, arg)
                            null -> setNull(index + 1, java.sql.Types.NULL)
                            else -> setObject(index + 1, arg)
                        }
                    }
                }
            },
            keyHolder
        )
        return keyHolder.key!!.toLong()
    }
}

/**
 * 源码级兼容回归（无 DB、不依赖 mysqlIt 门禁）：两条 latest 查询不得再生成
 * `ROW_NUMBER` / `OVER` 窗口函数——线上旧 MySQL（5.7/旧 MariaDB）解析
 * `OVER (PARTITION BY ...)` 报 1064，收发信箱刷新整体失败。
 *
 * 只断言 SQL 形态，不断言语义；groupwise-max 的平局/范围语义由
 * [MailboxConversationRepositoryIT] 在真实 MySQL（mysqlIt）上证明。
 *
 * fast-p 01（I-1）追加源码级断言：page/explain 的排序必须走同一私有
 * `orderByClause(filter)` 片段（模板字面量），不再出现旧 `ORDER BY latest_event_at DESC`
 * 别名排序——防止排序实现只改 page 忘改 explain，或退回按发件时间排。
 */
class MailboxConversationRepositorySqlCompatTest {

    private val sourceFile = Path.of(
        "src/main/kotlin/com/weibo/talentintroduction/mail/repository/MailboxConversationRepository.kt"
    )

    @Test
    fun `latest queries must not use ROW_NUMBER or OVER window functions`() {
        assertTrue(Files.exists(sourceFile),
            "找不到被测源码（cwd=${Path.of("").toAbsolutePath()}）：${sourceFile.toAbsolutePath()}")
        val source = Files.readString(sourceFile)
        for (method in listOf("latestMessageByContacts(", "latestInboundByContacts(")) {
            val body = methodBody(source, "fun $method")
            assertFalse(body.contains("ROW_NUMBER"), "$method 不得使用 ROW_NUMBER")
            assertFalse(Regex("\\bOVER\\s*\\(").containsMatchIn(body), "$method 不得使用 OVER 窗口子句")
        }
    }

    @Test
    fun `summary page and explain share the private I-1 order helper`() {
        assertTrue(Files.exists(sourceFile),
            "找不到被测源码（cwd=${Path.of("").toAbsolutePath()}）：${sourceFile.toAbsolutePath()}")
        val source = Files.readString(sourceFile)

        val pageBody = methodBody(source, "fun pageConversations(")
        val explainBody = methodBody(source, "fun explainConversationsPage(")
        for (body in listOf(pageBody, explainBody)) {
            assertTrue(body.contains("ORDER BY \${orderByClause(filter)}"),
                "page/explain 必须共用 orderByClause(filter) 排序片段")
            assertFalse(body.contains("ORDER BY latest_event_at DESC"),
                "不得再按旧 MAX(event) 别名（latest_event_at）排序")
            assertFalse(body.contains("ORDER BY latest_event_at,"),
                "不得再按旧 MAX(event) 别名（latest_event_at）排序")
        }

        // 排序核心：来信时间投影 + pending 首项 + NULL 置底 + contactId DESC 稳定（5.7 无窗口函数）。
        val helperBody = methodBody(source, "private fun orderByClause(")
        assertTrue(helperBody.contains("MAX(CASE WHEN u.source = 'INBOUND_PROCESSING' THEN u.event_at END)"),
            "orderByClause 必须以 INBOUND_PROCESSING 来信时间为排序键")
        assertTrue(helperBody.contains("SUM(u.pending_flag) > 0 THEN 0 ELSE 1 END ASC"),
            "全部视图必须保留待处理优先首项")
        assertTrue(helperBody.contains("u.expert_contact_id DESC"), "必须保留 contactId DESC 稳定键")
        assertFalse(Regex("\\bOVER\\s*\\(").containsMatchIn(helperBody), "排序片段不得使用 OVER 窗口子句")
    }

    private fun methodBody(source: String, funSignature: String): String {
        val start = source.indexOf(funSignature)
        check(start >= 0) { "源码中找不到 $funSignature" }
        val nextMethod = source.indexOf("\n    fun ", start)
        return source.substring(start, if (nextMethod >= 0) nextMethod else source.length)
    }
}
