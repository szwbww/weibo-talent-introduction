package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.campaign.domain.MailSendAttempt
import com.weibo.talentintroduction.campaign.domain.MailSendAttemptStatus
import com.weibo.talentintroduction.mail.repository.DelayedManualReplyRepository
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.LocalDateTime

class ScheduledManualReplyServiceTest {

    private val txManager = object : PlatformTransactionManager {
        override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = SimpleTransactionStatus()
        override fun commit(status: TransactionStatus) = Unit
        override fun rollback(status: TransactionStatus) = Unit
    }

    private fun sampleSnapshot(contactId: Long = 10L, draftId: Long = 50L, draftVersion: Long = 2L) =
        DelayedManualReplySnapshot(
            schemaVersion = DELAYED_MANUAL_REPLY_SCHEMA_VERSION,
            payload = DelayedSendPayloadSnapshot(
                orcidId = "0000-0001-2345-6789",
                contactId = contactId,
                inboundProcessingId = 100L,
                accountCode = "acc-1",
                normalizedRecipient = "expert@example.edu",
                subject = "Re: Program Inquiry",
                finalText = "Hello Professor",
                finalHtml = "<p>Hello Professor</p>",
                inReplyTo = "<m1@example.edu>",
                canonicalQaRuleIds = emptyList(),
                primaryRuleId = null,
                sourceAnchor = null,
                idempotencyRequestId = null,
                calendarAttachment = null,
                meetingEvent = null,
                outboundAttachments = emptyList()
            ),
            source = DelayedReplySourceSnapshot(
                smtpInReplyTo = "<m1@example.edu>",
                smtpReferences = null,
                anchorMailRecordId = null,
                sourceMessageId = "<m1@example.edu>",
                inboundProcessingId = 100L,
                accountCode = "acc-1",
                recipient = "expert@example.edu"
            ),
            restore = DelayedDraftRestore(
                owner = "admin",
                draftId = draftId,
                draftVersion = draftVersion,
                contactId = contactId,
                targetKind = "INBOUND",
                processingId = 100L,
                accountScope = "acc-1",
                subject = "Re: Program Inquiry",
                html = "<p>Hello Professor</p>",
                text = "Hello Professor",
                contextJson = "{\"schemaVersion\":1}",
                sendAttemptId = null,
                sendVersion = null
            ),
            evidence = DelayedReplyEvidenceSnapshot(
                carriesQa = false,
                canonicalFactIds = emptyList(),
                serverSuggestedFactIds = emptyList(),
                edited = true,
                ragFactCodes = emptyList(),
                ragCorpusFingerprint = "",
                assembly = null,
                templateTextBody = null,
                auditNote = null,
                bodyPreviewText = "Hello Professor",
                operator = "admin"
            ),
            confirmation = DelayedReplyConfirmationSnapshot(
                safetyWarningConfirmed = false,
                strongConfirmationRequired = false,
                strongConfirmationText = null,
                verifiedContentSha256 = "0".repeat(64)
            )
        )

    private fun sampleRow(
        id: Long = 1L,
        contactId: Long = 10L,
        createdAtMs: Long = 1_700_000_000_000L,
        dueAtMs: Long = 1_700_003_600_000L,
        status: DelayedManualReplyStatus = DelayedManualReplyStatus.WAITING,
        publicErrorCode: String? = null
    ) = DelayedManualReplyRow(
        id = id,
        sendAttemptId = 88L,
        expertContactId = contactId,
        accountCode = "acc-1",
        actorUsername = "admin",
        originKind = DelayedManualReplyOriginKind.DRAFT,
        originId = 50L,
        originVersion = 2L,
        revision = 1L,
        status = status,
        dueAtMs = dueAtMs,
        dispatchToken = null,
        claimedAtMs = null,
        subject = "Re: Program Inquiry",
        textBody = "Hello Professor",
        snapshotJson = DelayedManualReplySnapshotCodec.encode(sampleSnapshot(contactId)),
        publicErrorCode = publicErrorCode,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs
    )

    private fun sampleAttempt(id: Long = 88L) = MailSendAttempt(
        id = id,
        orcidId = "0000-0001-2345-6789",
        mailType = "MANUAL_RICH_REPLY",
        accountCode = "acc-1",
        recipient = "expert@example.edu",
        subject = "Re: Program Inquiry",
        body = "fp",
        messageId = "<msg-$id@qingfei.org>",
        status = MailSendAttemptStatus.PREPARED,
        createdAt = LocalDateTime.now(),
        updatedAt = LocalDateTime.now()
    )

    @Test
    fun `enqueue rejects scheduledSendAtMs not at least one minute in the future`() {
        val repo = Mockito.mock(DelayedManualReplyRepository::class.java)
        val attempts = Mockito.mock(ManualReplySendAttemptService::class.java)
        val drafts = Mockito.mock(MailReplyDraftService::class.java)
        val reviews = Mockito.mock(MailReviewDraftService::class.java)
        val guard = Mockito.mock(ExpertMailPermissionGuard::class.java)
        val mailRecords = Mockito.mock(MailRecordRepository::class.java)
        val attachments = Mockito.mock(OutboundAttachmentService::class.java)

        val now = 1_700_000_000_000L
        val snapshot = sampleSnapshot()
        val target = MailReplyDraftTarget(10L, MailReplyDraftKind.INBOUND, 100L, "acc-1")
        val lockedDraft = MailReplyDraftRow(
            id = 50L, username = "admin", target = target,
            version = 2L, state = MailReplyDraftState.ACTIVE,
            subject = "Re: Program Inquiry", html = "<p>Hello Professor</p>", text = "Hello Professor",
            contextJson = null, sendAttemptId = null, sendVersion = null,
            createdAt = LocalDateTime.now(), updatedAt = LocalDateTime.now()
        )
        val validatedRef = ValidatedDraftSendRef(
            owner = "admin", id = 50L, version = 2L, target = target,
            content = MailReplyDraftContent("Re: Program Inquiry", "<p>Hello Professor</p>", "Hello Professor"),
            sendAttemptId = null, sendVersion = null
        )
        Mockito.`when`(drafts.lockDelayedSource(anyNonNull(), anyNonNull()))
            .thenReturn(DelayedDraftSource(lockedDraft, validatedRef, true))
        Mockito.`when`(attempts.reserveDelayed(anyNonNull())).thenReturn(
            ManualReplySendAttemptService.DelayedReservation(
                attemptId = 88L,
                messageId = "<msg-88@qingfei.org>",
                state = ManualReplySendAttemptService.DelayedReservationState.PREPARED
            )
        )
        Mockito.`when`(repo.lockByAttemptId(88L)).thenReturn(null)
        Mockito.`when`(repo.findByOrigin(DelayedManualReplyOriginKind.DRAFT, 50L)).thenReturn(emptyList())
        Mockito.`when`(repo.currentTimeMs()).thenReturn(now)

        val service = DelayedManualReplyService(
            repo, attempts, drafts, reviews, guard, mailRecords, attachments,
            transactionManager = txManager
        )

        val exPast = assertThrows(DelayedManualReplyException::class.java) {
            service.enqueue(snapshot, "admin", scheduledSendAtMs = now + 30_000L)
        }
        assertEquals(422, exPast.status)
        assertEquals("INVALID_SCHEDULED_TIME", exPast.code)

        val exTooFar = assertThrows(DelayedManualReplyException::class.java) {
            service.enqueue(snapshot, "admin", scheduledSendAtMs = now + DELAYED_MANUAL_REPLY_MAX_SCHEDULE_MS + 1000L)
        }
        assertEquals(422, exTooFar.status)
        assertEquals("INVALID_SCHEDULED_TIME", exTooFar.code)
    }

    @Test
    fun `interceptWaitingForNewInbound cancels waiting scheduled jobs and releases draft lock`() {
        val repo = Mockito.mock(DelayedManualReplyRepository::class.java)
        val attempts = Mockito.mock(ManualReplySendAttemptService::class.java)
        val drafts = Mockito.mock(MailReplyDraftService::class.java)
        val reviews = Mockito.mock(MailReviewDraftService::class.java)
        val guard = Mockito.mock(ExpertMailPermissionGuard::class.java)
        val mailRecords = Mockito.mock(MailRecordRepository::class.java)
        val attachments = Mockito.mock(OutboundAttachmentService::class.java)

        val row = sampleRow(id = 77L, contactId = 10L)
        val now = row.createdAtMs + 120_000L
        val lockedDraft = MailReplyDraftRow(
            id = 50L, username = "admin",
            target = MailReplyDraftTarget(10L, MailReplyDraftKind.INBOUND, 100L, "acc-1"),
            version = 2L, state = MailReplyDraftState.ACTIVE,
            subject = "Re: Program Inquiry", html = "<p>Hello Professor</p>", text = "Hello Professor",
            contextJson = null, sendAttemptId = 88L, sendVersion = 2L,
            createdAt = LocalDateTime.now(), updatedAt = LocalDateTime.now()
        )
        Mockito.`when`(repo.findWaitingScheduledByContact(10L)).thenReturn(listOf(row))
        Mockito.`when`(repo.findById(77L)).thenReturn(row)
        Mockito.`when`(repo.lockById(77L)).thenReturn(row)
        Mockito.`when`(attempts.lockDelayedAttempt(88L)).thenReturn(sampleAttempt(88L))
        Mockito.`when`(repo.currentTimeMs()).thenReturn(now)
        Mockito.`when`(repo.interceptWaiting(77L, 1L, DelayedReplyPublicError.NEW_INBOUND_INTERCEPTED.code, now))
            .thenReturn(true)
        Mockito.`when`(drafts.lockDelayedTransition("admin", 50L)).thenReturn(lockedDraft)

        val service = DelayedManualReplyService(
            repo, attempts, drafts, reviews, guard, mailRecords, attachments,
            transactionManager = txManager
        )
        val suspensionService = Mockito.mock(MailboxSuspensionService::class.java)
        service.setMailboxSuspensionService(suspensionService)

        val count = service.interceptWaitingForNewInbound(10L)
        assertEquals(1, count)
        Mockito.verify(repo).interceptWaiting(77L, 1L, DelayedReplyPublicError.NEW_INBOUND_INTERCEPTED.code, now)
        Mockito.verify(drafts).releaseDelayedBinding(lockedDraft, 88L)
        Mockito.verify(suspensionService).clearAwaitingReplyForContact(10L)

        val view = service.view(row, now)
        assertTrue(view.scheduled)
        val nonScheduledView = service.view(row.copy(dueAtMs = row.createdAtMs + DELAYED_MANUAL_REPLY_DELAY_MS), now)
        assertFalse(nonScheduledView.scheduled)
    }

    @Test
    fun `scheduled enqueue moves contact to awaiting reply and manual cancel returns contact from awaiting reply`() {
        val repo = Mockito.mock(DelayedManualReplyRepository::class.java)
        val attempts = Mockito.mock(ManualReplySendAttemptService::class.java)
        val drafts = Mockito.mock(MailReplyDraftService::class.java)
        val reviews = Mockito.mock(MailReviewDraftService::class.java)
        val guard = Mockito.mock(ExpertMailPermissionGuard::class.java)
        val mailRecords = Mockito.mock(MailRecordRepository::class.java)
        val attachments = Mockito.mock(OutboundAttachmentService::class.java)
        val suspensionService = Mockito.mock(MailboxSuspensionService::class.java)

        val now = 1_700_000_000_000L
        val dueAt = now + 3_600_000L
        val snapshot = sampleSnapshot()
        val target = MailReplyDraftTarget(10L, MailReplyDraftKind.INBOUND, 100L, "acc-1")
        val lockedDraft = MailReplyDraftRow(
            id = 50L, username = "admin", target = target,
            version = 2L, state = MailReplyDraftState.ACTIVE,
            subject = "Re: Program Inquiry", html = "<p>Hello Professor</p>", text = "Hello Professor",
            contextJson = null, sendAttemptId = null, sendVersion = null,
            createdAt = LocalDateTime.now(), updatedAt = LocalDateTime.now()
        )
        val validatedRef = ValidatedDraftSendRef(
            owner = "admin", id = 50L, version = 2L, target = target,
            content = MailReplyDraftContent("Re: Program Inquiry", "<p>Hello Professor</p>", "Hello Professor"),
            sendAttemptId = null, sendVersion = null
        )
        val insertedRow = sampleRow(id = 88L, contactId = 10L, createdAtMs = now, dueAtMs = dueAt)
        val cancelledRow = insertedRow.copy(status = DelayedManualReplyStatus.CANCELLED, revision = 2L)

        Mockito.`when`(drafts.lockDelayedSource(anyNonNull(), anyNonNull()))
            .thenReturn(DelayedDraftSource(lockedDraft, validatedRef, true))
        Mockito.`when`(attempts.reserveDelayed(anyNonNull())).thenReturn(
            ManualReplySendAttemptService.DelayedReservation(
                attemptId = 88L,
                messageId = "<msg-88@qingfei.org>",
                state = ManualReplySendAttemptService.DelayedReservationState.PREPARED
            )
        )
        Mockito.`when`(repo.lockByAttemptId(88L)).thenReturn(null)
        Mockito.`when`(repo.findByOrigin(DelayedManualReplyOriginKind.DRAFT, 50L)).thenReturn(emptyList())
        Mockito.`when`(repo.currentTimeMs()).thenReturn(now)
        Mockito.`when`(repo.insert(anyNonNull())).thenReturn(88L)
        Mockito.`when`(repo.findById(88L)).thenReturn(insertedRow, insertedRow, cancelledRow)
        Mockito.`when`(repo.lockById(88L)).thenReturn(insertedRow)
        Mockito.`when`(attempts.lockDelayedAttempt(88L)).thenReturn(sampleAttempt(88L))
        Mockito.`when`(repo.cancelWaiting(88L, 1L, now)).thenReturn(true)
        Mockito.`when`(drafts.lockDelayedTransition("admin", 50L)).thenReturn(lockedDraft.copy(sendAttemptId = 88L, sendVersion = 2L))

        val service = DelayedManualReplyService(
            repo, attempts, drafts, reviews, guard, mailRecords, attachments,
            transactionManager = txManager
        )
        service.setMailboxSuspensionService(suspensionService)

        val expectedReason = "定时发送：北京 " + java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .format(java.time.Instant.ofEpochMilli(dueAt).atZone(java.time.ZoneId.of("Asia/Shanghai")))
        service.enqueue(snapshot, "admin", scheduledSendAtMs = dueAt)
        Mockito.verify(suspensionService).markAwaitingReplyForScheduledSend("admin", 10L, expectedReason)

        service.cancel(88L, "admin", 1L)
        Mockito.verify(suspensionService).clearAwaitingReplyForContact(10L)
    }

    @Test
    fun `worker intercepts due scheduled job instead of sending when newer inbound mail arrived`() {
        val repo = Mockito.mock(DelayedManualReplyRepository::class.java)
        val lifecycle = Mockito.mock(DelayedManualReplyService::class.java)
        val pending = Mockito.mock(PendingMailOperationService::class.java)
        val attempts = Mockito.mock(ManualReplySendAttemptService::class.java)

        val row = sampleRow(id = 91L, contactId = 10L)
        Mockito.`when`(repo.currentTimeMs()).thenReturn(row.dueAtMs + 1000L)
        Mockito.`when`(repo.scanDueIds(row.dueAtMs + 1000L)).thenReturn(listOf(91L))
        Mockito.`when`(repo.findById(91L)).thenReturn(row)
        Mockito.`when`(repo.hasNewerInboundSince(10L, row.createdAtMs)).thenReturn(true)

        val worker = DelayedManualReplyWorker(repo, lifecycle, pending, attempts, txManager)
        try {
            worker.dispatchDue()
            Mockito.verify(lifecycle).interceptWaitingForNewInbound(10L)
            Mockito.verify(lifecycle, Mockito.never()).claim(91L)
        } finally {
            worker.close()
        }
    }

    @Test
    fun `worker resolves all pending inbounds for contact after scheduled job is delivered`() {
        val repo = Mockito.mock(DelayedManualReplyRepository::class.java)
        val lifecycle = Mockito.mock(DelayedManualReplyService::class.java)
        val pending = Mockito.mock(PendingMailOperationService::class.java)
        val attempts = Mockito.mock(ManualReplySendAttemptService::class.java)

        val row = sampleRow(id = 92L, contactId = 10L)
        val attempt = sampleAttempt(88L).copy(body = "0".repeat(64))
        val contact = com.weibo.talentintroduction.campaign.domain.ExpertContact(
            id = 10L,
            campaignId = 1L,
            orcidId = "0000-0001-2345-6789",
            expertName = "Prof. Test",
            expertEmail = "expert@example.edu",
            country = "Iran",
            currentIndexLevel = "CANDIDATE",
            currentStatus = "WAITING_REPLY",
            autoReplyEnabled = false,
            needsManualAttention = true,
            createdAt = LocalDateTime.now(),
            updatedAt = LocalDateTime.now()
        )
        val account = com.weibo.talentintroduction.mail.domain.MailSenderAccount(
            id = 1L,
            accountCode = "acc-1",
            senderName = "Grace",
            senderEmail = "grace@qingfei.org",
            senderTitle = "Consultant",
            senderDisplayName = "Grace",
            teamName = "Qingfei",
            countryName = "China",
            smtpHost = "smtp.example.org",
            smtpPort = 465,
            smtpUsername = "grace@qingfei.org",
            smtpPassword = "secret",
            imapHost = "imap.example.org",
            imapPort = 993,
            imapUsername = "grace@qingfei.org",
            imapPassword = "secret",
            enabled = true,
            dailySendLimit = 100,
            strategyWeight = 1,
            createdAt = LocalDateTime.now(),
            updatedAt = LocalDateTime.now()
        )
        val payload = ManualReplySendAttemptService.SendPayload(
            orcidId = "0000-0001-2345-6789",
            contactId = 10L,
            inboundProcessingId = 100L,
            accountCode = "acc-1",
            normalizedRecipient = "expert@example.edu",
            subject = "Re: Program Inquiry",
            finalText = "Hello Professor",
            finalHtml = "<p>Hello Professor</p>",
            inReplyTo = "<m1@example.edu>",
            canonicalQaRuleIds = emptyList(),
            primaryRuleId = null
        )
        val prepared = PreparedManualReply(
            source = ManualRichSendSource(
                contact = contact,
                contactId = 10L,
                inboundProcessingId = 100L,
                inboundRecord = null,
                account = account,
                accountCode = "acc-1",
                persistInReplyTo = "<m1@example.edu>",
                smtpInReplyTo = "<m1@example.edu>",
                smtpReferences = null,
                anchorMailRecordId = null,
                requestId = null
            ),
            payload = payload,
            renderedSubject = "Re: Program Inquiry",
            finalTextBody = "Hello Professor",
            finalHtmlBody = "<p>Hello Professor</p>",
            calendarSnapshot = null,
            attachmentFileSet = OutboundAttachmentFileSet(emptyList(), emptyList()),
            evidence = ManualReplyEvidenceContext(runInboundSemanticChecks = false),
            operatorName = "admin",
            authenticatedUsername = "admin",
            requiresStrong = false,
            safetyWarningConfirmed = false,
            strongConfirmationText = null,
            bodyPreviewText = "Hello Professor",
            auditNote = "",
            rawSubject = "Re: Program Inquiry",
            rawHtmlBody = "<p>Hello Professor</p>",
            rawTextBody = "Hello Professor",
            draftSendRef = null,
            reviewSendRef = null
        )
        Mockito.`when`(attempts.lockDelayedAttempt(88L)).thenReturn(attempt)
        Mockito.`when`(attempts.computeFingerprint(payload)).thenReturn(
            ManualReplySendAttemptService.Fingerprint(
                fullHex = "0".repeat(64),
                shortKey = "0".repeat(16),
                messageId = "<msg-88@qingfei.org>"
            )
        )
        Mockito.`when`(pending.rehydrateDelayed(anyNonNull(), anyNonNull(), Mockito.anyBoolean())).thenReturn(prepared)
        Mockito.`when`(repo.currentTimeMs()).thenReturn(row.dueAtMs + 1000L)
        Mockito.`when`(repo.scanDueIds(row.dueAtMs + 1000L)).thenReturn(listOf(92L))
        Mockito.`when`(repo.findById(92L)).thenReturn(row)
        Mockito.`when`(repo.hasNewerInboundSince(10L, row.createdAtMs)).thenReturn(false)
        val dispatchRef = DelayedDispatchRef(92L, 2L, "tok-92")
        Mockito.`when`(lifecycle.claim(92L)).thenReturn(DelayedClaimRow(row, dispatchRef))
        Mockito.`when`(pending.deliverPrepared(anyNonNull(), anyNonNull(), anyNonNull())).thenReturn(
            PendingMailSendResult(
                contactId = 10L,
                senderAccountCode = "acc-1",
                mailType = "MANUAL_RICH_REPLY",
                subject = "Re: Program Inquiry",
                sendStatus = "SENT",
                messageId = "<msg-88@qingfei.org>"
            )
        )

        val worker = DelayedManualReplyWorker(repo, lifecycle, pending, attempts, txManager)
        try {
            worker.dispatchDue()
            Mockito.verify(pending).resolveAllPendingForScheduledSend(10L, "admin")
        } finally {
            worker.close()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> anyNonNull(): T {
        Mockito.any<T>()
        return null as T
    }
}
