package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.document.service.ExpertMaterialService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.mail.controller.ConversationListResponse
import com.weibo.talentintroduction.mail.controller.ConversationProjection
import com.weibo.talentintroduction.mail.controller.MailboxConversationController
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository.ConversationFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest
import java.time.Duration
import java.time.LocalDateTime

class MailboxStaleFollowUpTest {

    private fun <T> captureObj(captor: ArgumentCaptor<T>, fallback: T): T {
        captor.capture()
        return fallback
    }

    private fun <T> eqObj(value: T): T {
        Mockito.eq(value)
        return value
    }

    @Test
    fun `staleFollowUpOnly builds SQL requiring FOLLOWING, real reply older than cutoff, not suspended, no pending, and ignoring outbound nudges`() {
        val jdbc = Mockito.mock(NamedParameterJdbcTemplate::class.java)
        val sqlCaptor = ArgumentCaptor.forClass(String::class.java)
        val paramsCaptor = ArgumentCaptor.forClass(MapSqlParameterSource::class.java)
        Mockito.`when`(
            jdbc.queryForObject(
                captureObj(sqlCaptor, ""),
                captureObj(paramsCaptor, MapSqlParameterSource()),
                eqObj(Long::class.java)
            )
        ).thenReturn(3L)

        val repo = MailboxConversationRepository(jdbc)
        val cutoff = LocalDateTime.of(2026, 11, 17, 10, 0)
        val count = repo.countConversations(
            username = "admin",
            filter = ConversationFilter(
                accountCodes = listOf("acc-1"),
                staleFollowUpOnly = true,
                staleFollowUpCutoff = cutoff
            )
        )

        assertEquals(3L, count)
        val sql = sqlCaptor.value
        assertTrue(sql.contains("ef_stale.progress_status = 'FOLLOWING'"), "仅限当前用户跟进中")
        assertTrue(
            sql.contains("SELECT 1 FROM expert_mailbox_suspension ems_not_suspended"),
            "排除已挂起"
        )
        assertTrue(sql.contains("NOT EXISTS"), "使用 NOT EXISTS 排除已挂起与近期回信")
        assertTrue(sql.contains("SUM(u.pending_flag) = 0"), "排除待处理")
        assertTrue(sql.contains("imp_stale_has.reason_type <> 'AUTO_RESPONSE'"), "要求曾有真实来信")
        assertTrue(sql.contains("imp_stale_recent.received_at > :staleFollowUpCutoff"), "要求最近真实来信早于 14 天阈值")
        assertFalse(sql.contains("mr_stale"), "催促跟进出站邮件不得移出待追进")
        assertEquals(cutoff, paramsCaptor.value.getValue("staleFollowUpCutoff"))
    }

    @Test
    fun `service sets 14-day cutoff for staleFollowUpOnly`() {
        val repo = Mockito.mock(MailboxConversationRepository::class.java)
        val senderRepo = Mockito.mock(MailSenderAccountRepository::class.java)
        val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
        val materialService = Mockito.mock(ExpertMaterialService::class.java)
        val tagService = Mockito.mock(InboundMailTagService::class.java)
        val searchService = Mockito.mock(ExpertSearchService::class.java)
        val mailRecordRepo = Mockito.mock(MailRecordRepository::class.java)
        val readAccessService = Mockito.mock(ExpertMailReadAccessService::class.java)

        Mockito.`when`(
            senderRepo.findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
        ).thenReturn(
            listOf(
                MailSenderAccount(
                    id = 1L,
                    accountCode = "acc-1",
                    senderEmail = "acc1@example.com",
                    senderName = "Acc 1",
                    senderTitle = null,
                    senderDisplayName = "Acc 1",
                    teamName = null,
                    countryName = null,
                    smtpHost = "smtp.example.com",
                    smtpPort = 465,
                    smtpUsername = "acc1@example.com",
                    smtpPassword = "secret",
                    imapHost = "imap.example.com",
                    imapPort = 993,
                    imapUsername = "acc1@example.com",
                    imapPassword = "secret",
                    enabled = true
                )
            )
        )
        val filterCaptor = ArgumentCaptor.forClass(ConversationFilter::class.java)
        Mockito.`when`(
            repo.countConversations(eqObj("admin"), captureObj(filterCaptor, ConversationFilter(emptyList())))
        ).thenReturn(4L)

        val service = MailboxConversationService(
            repository = repo,
            senderAccountRepository = senderRepo,
            expertContactRepository = contactRepo,
            expertMaterialService = materialService,
            inboundMailTagService = tagService,
            expertSearchService = searchService,
            mailRecordRepository = mailRecordRepo,
            readAccessService = readAccessService
        )

        val before = LocalDateTime.now().minusDays(MailboxConversationRepository.STALE_FOLLOW_UP_DAYS)
        val result = service.listConversations(
            username = "admin",
            q = null,
            followed = false,
            repliedOnly = false,
            pendingOnly = false,
            waitingReply = false,
            accountCode = null,
            direction = null,
            startDate = null,
            endDate = null,
            subject = null,
            label = null,
            recipientEmail = null,
            keyword = null,
            page = 0,
            size = 1,
            projection = ConversationProjection.COUNT,
            staleFollowUpOnly = true
        )
        val after = LocalDateTime.now().minusDays(MailboxConversationRepository.STALE_FOLLOW_UP_DAYS)

        assertEquals(4L, result.total)
        val captured = filterCaptor.value
        assertTrue(captured.staleFollowUpOnly)
        assertNotNull(captured.staleFollowUpCutoff)
        val cutoff = captured.staleFollowUpCutoff!!
        assertTrue(
            !cutoff.isBefore(before.minusSeconds(2)) && !cutoff.isAfter(after.plusSeconds(2)),
            "cutoff 应为当前时间往前 14 天，实际=$cutoff，差值=${Duration.between(before, cutoff).seconds}s"
        )
    }

    @Test
    fun `controller forwards staleFollowUpOnly parameter to service`() {
        val service = Mockito.mock(MailboxConversationService::class.java)
        val controller = MailboxConversationController(
            conversationService = service,
            expertFollowService = Mockito.mock(ExpertFollowService::class.java),
            expertRepliedDismissalService = Mockito.mock(ExpertRepliedDismissalService::class.java),
            pendingMailOperationService = Mockito.mock(PendingMailOperationService::class.java),
            mailboxSuspensionService = Mockito.mock(MailboxSuspensionService::class.java)
        )
        val request = MockHttpServletRequest()
        request.session!!.setAttribute(AuthSessionKeys.USERNAME, "admin")
        Mockito.`when`(
            service.listConversations(
                username = "admin",
                q = null,
                followed = false,
                repliedOnly = false,
                pendingOnly = false,
                waitingReply = false,
                accountCode = null,
                direction = null,
                startDate = null,
                endDate = null,
                subject = null,
                label = null,
                recipientEmail = null,
                keyword = null,
                page = 0,
                size = 20,
                suspendedOnly = false,
                providedOnly = false,
                reviewPendingOnly = false,
                expertScope = "ALL",
                accessLevel = "ALL",
                draftsOnly = false,
                projection = ConversationProjection.FULL,
                staleFollowUpOnly = true
            )
        ).thenReturn(ConversationListResponse(emptyList(), 2, 0, 20))

        val resp = controller.list(
            request = request,
            page = 0,
            size = 20,
            q = null,
            followed = false,
            repliedOnly = false,
            pendingOnly = false,
            waitingReply = false,
            accountCode = null,
            direction = null,
            startDate = null,
            endDate = null,
            subject = null,
            label = null,
            recipientEmail = null,
            keyword = null,
            suspendedOnly = false,
            providedOnly = false,
            staleFollowUpOnly = true
        )
        assertEquals(2L, resp.total)
    }
}
