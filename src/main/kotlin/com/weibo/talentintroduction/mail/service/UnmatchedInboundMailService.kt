package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.audit.domain.OperatorActionType
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.ExpertEmailAliasService
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.mail.domain.InboundMailProcessing
import com.weibo.talentintroduction.mail.domain.TriggeredBy
import com.weibo.talentintroduction.mail.repository.InboundMailProcessingRepository
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime
import java.time.ZoneId

@Service
class UnmatchedInboundMailService(
    private val inboundMailProcessingRepository: InboundMailProcessingRepository,
    private val expertContactRepository: ExpertContactRepository,
    private val expertEmailAliasService: ExpertEmailAliasService,
    private val mailRecordRepository: MailRecordRepository,
    private val senderAccountRepository: MailSenderAccountRepository,
    private val expertIndexWriterService: ExpertIndexWriterService,
    private val operatorActionLogService: OperatorActionLogService,
    /** 04：绑定后按已有 processing-owner 附件幂等补 ExpertDocument（开关启用时；零文件 I/O）。 */
    private val mailAttachmentService: MailAttachmentService,
    transactionManager: PlatformTransactionManager? = null
) {
    private val transactionTemplate: TransactionTemplate? =
        transactionManager?.let { TransactionTemplate(it) }
    fun listManualReviewQueue(
        reasonType: String? = null,
        email: String? = null,
        subject: String? = null,
        pageSize: Int = 20,
        pageOffset: Int = 0,
        unmatchedOnly: Boolean = false,
        query: String? = null,
        actor: String = "admin"
    ): ManualReviewQueueResult {
        require(actor.isNotBlank()) { "未登录" }
        // I-2：账号范围与顶部 badge 同源（非模拟器），不附加 enabled 条件。
        val activeCodes = senderAccountRepository
            .findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
            .map { it.accountCode }
        val (records, totalCount) = if (unmatchedOnly) {
            // 待确认包含未匹配来信和未人工确认的自动回复。
            val normalizedQuery = query?.trim()?.takeIf { it.isNotEmpty() }
            if (activeCodes.isEmpty()) {
                // 账号集合为空：直接返回空结果，禁止生成空 IN (...) SQL。
                emptyList<InboundMailProcessing>() to 0L
            } else {
                inboundMailProcessingRepository.findUnmatchedManualReviewQueue(
                    activeCodes, normalizedQuery, pageSize, pageOffset, actor
                ) to inboundMailProcessingRepository.countUnmatchedManualReviewQueue(activeCodes, normalizedQuery, actor)
            }
        } else {
            inboundMailProcessingRepository.findManualReviewQueue(
                reasonType = reasonType,
                email = email,
                subject = subject,
                limit = pageSize,
                offset = pageOffset,
                actor = actor
            ) to inboundMailProcessingRepository.countManualReviewQueue(
                reasonType = reasonType,
                email = email,
                subject = subject,
                actor = actor
            )
        }
        val (manualReviewTotal, counts) = if (activeCodes.isEmpty()) {
            0L to emptyMap()
        } else {
            val total = inboundMailProcessingRepository.countManualReviewByAccounts(activeCodes, actor)
            val grouped = inboundMailProcessingRepository.countGroupedByReasonTypeForAccounts(activeCodes, actor)
                .associate { it.reasonType to it.count }
            total to grouped
        }
        return ManualReviewQueueResult(
            records = records,
            totalCount = totalCount,
            manualReviewTotal = manualReviewTotal,
            countsByReasonType = counts
        )
    }

    fun getDetail(id: Long): InboundMailProcessing {
        val record = inboundMailProcessingRepository.findById(id)
            .orElseThrow { error("Inbound mail processing not found: $id") }
        return record
    }

    fun suggestCandidates(record: InboundMailProcessing): List<CandidateSuggestion> {
        val candidates = mutableListOf<CandidateSuggestion>()

        val inReplyTo = record.inReplyTo
        if (inReplyTo != null) {
            val outboundMail = MessageIdNormalizer.candidatesFor(inReplyTo)
                .firstNotNullOfOrNull { mailRecordRepository.findByMessageId(it) }
            if (outboundMail != null) {
                val contact = expertContactRepository.findById(outboundMail.expertContactId).orElse(null)
                if (contact != null) {
                    candidates.add(
                        CandidateSuggestion(
                            contact = contact,
                            reason = "IN_REPLY_TO",
                            confidence = 90
                        )
                    )
                }
            }
        }

        val fromEmailLower = record.fromEmail.lowercase()
        val fromName = record.subject?.let { extractNameFromSubject(it) }
        if (fromName != null) {
            val nameMatches = expertContactRepository
                .findAllByExpertNameContainingIgnoreCaseOrExpertEmailContainingIgnoreCaseOrderByUpdatedAtDesc(fromName, fromEmailLower)
            nameMatches.forEach { contact ->
                if (candidates.none { it.contact.id == contact.id }) {
                    candidates.add(
                        CandidateSuggestion(
                            contact = contact,
                            reason = "NAME_OR_EMAIL_MATCH",
                            confidence = 60
                        )
                    )
                }
            }
        }

        val emailMatches = expertContactRepository
            .findAllByExpertNameContainingIgnoreCaseOrExpertEmailContainingIgnoreCaseOrderByUpdatedAtDesc(fromEmailLower, fromEmailLower)
        emailMatches.forEach { contact ->
            if (candidates.none { it.contact.id == contact.id }) {
                candidates.add(
                    CandidateSuggestion(
                        contact = contact,
                        reason = "EMAIL_SIMILARITY",
                        confidence = 50
                    )
                )
            }
        }

        return candidates.distinctBy { it.contact.id }.take(5)
    }

    fun searchContacts(query: String): List<ExpertContact> =
        expertContactRepository.findAllByOrcidIdContainingIgnoreCaseOrExpertNameContainingIgnoreCaseOrExpertEmailContainingIgnoreCaseOrderByUpdatedAtDesc(
            query, query, query
        )

    fun bindToContact(
        recordId: Long,
        contactId: Long,
        resolvedBy: String,
        promoteToApplication: Boolean = false
    ): InboundMailProcessing {
        val preRecord = inboundMailProcessingRepository.findById(recordId)
            .orElseThrow { error("Inbound mail processing not found: $recordId") }
        require(preRecord.expertContactId == null) { "Already bound to a contact" }

        val preContact = expertContactRepository.findById(contactId)
            .orElseThrow { error("Expert contact not found: $contactId") }

        // ES 晋级必须在持有 expert_contact 行锁的事务外执行，避免 promoteToApplication 内
        // REQUIRES_NEW 写 expert_application_promotion 的外键 S 锁与外层 FOR UPDATE X 锁自死锁。
        var promotedFirstReplyAt: LocalDateTime? = null
        if (promoteToApplication && !preContact.applicationIndexed) {
            val firstReplyAt = preContact.firstReplyAt ?: preRecord.receivedAt
            val updatedContact = preContact.copy(firstReplyAt = firstReplyAt)
            val ok = expertIndexWriterService.promoteToApplication(
                orcid = preContact.orcidId,
                contact = updatedContact,
                firstReplyAt = firstReplyAt.toInstant(ZoneId.systemDefault().rules.getOffset(firstReplyAt)),
                triggeredBy = TriggeredBy.OPERATOR,
                operatorName = resolvedBy
            )
            if (!ok) {
                error("Failed to promote expert to Application index")
            }
            promotedFirstReplyAt = firstReplyAt
        }

        return inTransaction {
            val record = inboundMailProcessingRepository.findById(recordId)
                .orElseThrow { error("Inbound mail processing not found: $recordId") }
            require(record.expertContactId == null) { "Already bound to a contact" }

            check(inboundMailProcessingRepository.lockPendingContact(contactId) == contactId) {
                "Expert contact not found: $contactId"
            }
            val contact = expertContactRepository.findById(contactId)
                .orElseThrow { error("Expert contact not found: $contactId") }

            expertEmailAliasService.bindAlias(
                expertContactId = contactId,
                email = record.fromEmail,
                source = "MANUAL_BIND"
            )

            var currentContact = contact.copy(needsManualAttention = true)
            if (promotedFirstReplyAt != null && !contact.applicationIndexed) {
                currentContact = currentContact.copy(
                    firstReplyAt = contact.firstReplyAt ?: promotedFirstReplyAt,
                    applicationIndexed = true,
                    currentIndexLevel = "APPLICATION"
                )
            }

            expertContactRepository.save(currentContact)

            val now = LocalDateTime.now()
            check(inboundMailProcessingRepository.bindPendingContact(recordId, contactId, now) == 1) {
                "Inbound mail changed concurrently: $recordId"
            }
            val saved = inboundMailProcessingRepository.findById(recordId).orElseThrow {
                error("Inbound mail processing not found: $recordId")
            }

            // 04（I-3/I-4）：开关启用时，按已有 processing-owner 附件幂等补 ExpertDocument——
            // 复用同一 attachmentId、零文件 I/O、不搬迁 owner/路径、不改 review/document
            // 状态；历史已绑定未建档数据不在此猜测回填（06 显式关联修复入口处理）。
            mailAttachmentService.ensureDocumentsForProcessingAttachments(recordId, contactId)

            operatorActionLogService.record(
                targetType = "INBOUND_MAIL_PROCESSING",
                targetId = recordId,
                actionType = OperatorActionType.BIND_INBOUND_MAIL,
                expertContactId = contactId,
                inboundProcessingId = recordId,
                before = mapOf(
                    "expertContactId" to null,
                    "processStatus" to record.processStatus,
                    "processReason" to record.processReason
                ),
                after = mapOf(
                    "expertContactId" to contactId,
                    "processStatus" to saved.processStatus,
                    "processReason" to saved.processReason
                ),
                operatorName = resolvedBy,
                note = "Bound unmatched inbound mail to expert contact $contactId"
            )

            saved
        }
    }

    private fun <T> inTransaction(block: () -> T): T {
        val template = transactionTemplate ?: return block()
        return template.execute { block() }!!
    }

    @Transactional
    fun markResolved(recordId: Long, resolvedBy: String, note: String?): InboundMailProcessing {
        val record = inboundMailProcessingRepository.findById(recordId)
            .orElseThrow { error("Inbound mail processing not found: $recordId") }
        require(record.processStatus == "MANUAL_REVIEW" ||
            (record.processStatus == "PROCESSED" && record.reasonType == "AUTO_RESPONSE" && record.resolvedAt == null)) { "Record $recordId is not in MANUAL_REVIEW" }
        record.expertContactId?.let { contactId ->
            check(inboundMailProcessingRepository.lockPendingContact(contactId) == contactId) {
                "Expert contact not found: $contactId"
            }
        }
        val now = LocalDateTime.now()
        check(inboundMailProcessingRepository.resolvePending(recordId, resolvedBy, now) == 1) {
            "Inbound mail changed concurrently: $recordId"
        }
        val saved = inboundMailProcessingRepository.findById(recordId).orElseThrow {
            error("Inbound mail processing not found: $recordId")
        }

        val contactId = record.expertContactId
        if (contactId != null) {
            val remaining = inboundMailProcessingRepository.countByExpertContactIdAndProcessStatus(contactId, "MANUAL_REVIEW")
            if (remaining == 0L) {
                expertContactRepository.findById(contactId).ifPresent { contact ->
                    if (contact.needsManualAttention) {
                        expertContactRepository.save(contact.copy(needsManualAttention = false))
                    }
                }
            }
        }
        return saved
    }

    private fun extractNameFromSubject(subject: String): String? {
        val cleaned = subject
            .replace(Regex("""\bRe:\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\bFwd:\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleaned.isBlank()) return null
        val words = cleaned.split(Regex("\\s+")).filter { it.length > 2 }
        return words.firstOrNull()
    }
}

data class CandidateSuggestion(
    val contact: ExpertContact,
    val reason: String,
    val confidence: Int
)

data class ManualReviewQueueResult(
    val records: List<InboundMailProcessing>,
    val totalCount: Long,
    val manualReviewTotal: Long,
    val countsByReasonType: Map<String, Long>
)
