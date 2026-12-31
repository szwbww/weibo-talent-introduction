package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.document.service.ExpertMaterialService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.mail.controller.ConversationProjection
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository.ConversationFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito

class MailboxPriorityScoreSortTest {

    @Test
    fun `listConversations passes SCORE_DESC and scoreGrade and rejects invalid grade`() {
        val repo = Mockito.mock(MailboxConversationRepository::class.java)
        val senderRepo = Mockito.mock(MailSenderAccountRepository::class.java)
        val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
        val materialService = Mockito.mock(ExpertMaterialService::class.java)
        val tagService = Mockito.mock(InboundMailTagService::class.java)
        val searchService = Mockito.mock(ExpertSearchService::class.java)
        val mailRecordRepo = Mockito.mock(MailRecordRepository::class.java)
        val readAccessService = Mockito.mock(ExpertMailReadAccessService::class.java)

        Mockito.`when`(senderRepo.findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE))
            .thenReturn(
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
            repo.countConversations(
                Mockito.eq("admin") ?: "admin",
                captureNonNull(filterCaptor, ConversationFilter(emptyList()))
            )
        ).thenReturn(0L)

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

        service.listConversations(
            username = "admin", q = null, followed = false, repliedOnly = false, pendingOnly = false,
            waitingReply = false, accountCode = null, direction = null, startDate = null, endDate = null,
            subject = null, label = null, recipientEmail = null, keyword = null, page = 0, size = 20,
            projection = ConversationProjection.COUNT,
            sortBy = "score_desc",
            scoreGrade = "s"
        )

        assertEquals("SCORE_DESC", filterCaptor.value.sortBy)
        assertEquals("S", filterCaptor.value.scoreGrade)

        service.listConversations(
            username = "admin", q = null, followed = false, repliedOnly = false, pendingOnly = false,
            waitingReply = false, accountCode = null, direction = null, startDate = null, endDate = null,
            subject = null, label = null, recipientEmail = null, keyword = null, page = 0, size = 20,
            projection = ConversationProjection.COUNT,
            sortBy = "recent_reply"
        )
        assertEquals("RECENT_REPLY", filterCaptor.value.sortBy)

        assertThrows(IllegalArgumentException::class.java) {
            service.listConversations(
                username = "admin", q = null, followed = false, repliedOnly = false, pendingOnly = false,
                waitingReply = false, accountCode = null, direction = null, startDate = null, endDate = null,
                subject = null, label = null, recipientEmail = null, keyword = null, page = 0, size = 20,
                scoreGrade = "INVALID"
            )
        }
    }

    private fun <T> captureNonNull(captor: ArgumentCaptor<T>, fallback: T): T {
        captor.capture()
        return fallback
    }
}
