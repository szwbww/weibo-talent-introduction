package com.weibo.talentintroduction.campaign.service

import com.weibo.talentintroduction.audit.domain.OperatorActionType
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.mail.domain.TriggeredBy
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@Service
class ExpertIndexLevelOperationService(
    private val expertContactRepository: ExpertContactRepository,
    private val expertIndexWriterService: ExpertIndexWriterService,
    private val operatorActionLogService: OperatorActionLogService,
    transactionManager: PlatformTransactionManager? = null
) {
    private val transactionTemplate: TransactionTemplate? =
        transactionManager?.let { TransactionTemplate(it) }

    fun changeLevel(
        contactId: Long,
        targetLevel: String,
        operatorName: String?,
        note: String?,
        inboundProcessingId: Long? = null
    ): ExpertContact {
        val contact = expertContactRepository.findById(contactId)
            .orElseThrow { error("Expert contact not found: $contactId") }

        if (contact.currentIndexLevel == targetLevel) return contact

        val oldLevel = contact.currentIndexLevel
        val oldApplicationIndexed = contact.applicationIndexed

        // ES 晋级/降级必须在持有 expert_contact 行锁的事务外执行：
        // promoteToApplication 内部会以 REQUIRES_NEW 向带外键约束的 expert_application_promotion 插入审计行，
        // 若外层已对 expert_contact 加 FOR UPDATE 排他锁，InnoDB 外键校验请求的共享锁会与外层事务自死锁。
        val targetApplicationIndexed = when {
            oldLevel == "RAW" && targetLevel == "CANDIDATE" -> {
                promoteRawToCandidateInEs(contact)
                contact.applicationIndexed
            }
            oldLevel == "RAW" && targetLevel == "APPLICATION" -> {
                promoteRawToApplicationInEs(contact)
                true
            }
            oldLevel == "CANDIDATE" && targetLevel == "APPLICATION" -> {
                if (contact.applicationIndexed) return contact
                promoteCandidateToApplicationInEs(contact)
                true
            }
            targetLevel == "RAW" -> {
                demoteToRawInEs(contact)
                false
            }
            oldLevel == "APPLICATION" && targetLevel == "CANDIDATE" ->
                error("APPLICATION can only be demoted to RAW; demotion to CANDIDATE is not supported")
            else -> error("Unsupported level transition: $oldLevel -> $targetLevel")
        }

        return inTransaction {
            expertContactRepository.lockByIdForUpdate(contactId)
            val lockedContact = expertContactRepository.findById(contactId)
                .orElseThrow { error("Expert contact not found: $contactId") }
            val updated = persistIndexLevel(lockedContact, targetLevel, targetApplicationIndexed)

            operatorActionLogService.record(
                targetType = "EXPERT_CONTACT",
                targetId = contactId,
                actionType = OperatorActionType.CHANGE_INDEX_LEVEL,
                expertContactId = contactId,
                inboundProcessingId = inboundProcessingId,
                before = mapOf(
                    "currentIndexLevel" to oldLevel,
                    "applicationIndexed" to oldApplicationIndexed
                ),
                after = mapOf(
                    "currentIndexLevel" to updated.currentIndexLevel,
                    "applicationIndexed" to updated.applicationIndexed
                ),
                operatorName = operatorName,
                note = note
            )

            updated
        }
    }

    private fun <T> inTransaction(block: () -> T): T {
        val template = transactionTemplate ?: return block()
        return template.execute { block() }!!
    }

    private fun promoteRawToCandidateInEs(contact: ExpertContact) {
        require(contact.currentIndexLevel == "RAW") { "Only RAW contact can be promoted to CANDIDATE" }
        val ok = expertIndexWriterService.promoteToCandidate(contact.orcidId, contact)
        require(ok) { "Failed to promote contact ${contact.id} to CANDIDATE in ES" }
    }

    private fun promoteRawToApplicationInEs(contact: ExpertContact) {
        require(contact.currentIndexLevel == "RAW") { "Only RAW contact can be promoted to APPLICATION" }
        val firstReplyInstant = if (contact.firstReplyAt != null) {
            contact.firstReplyAt.toInstant(java.time.ZoneId.systemDefault().rules.getOffset(contact.firstReplyAt))
        } else {
            java.time.Instant.now()
        }
        val ok = expertIndexWriterService.promoteToApplication(
            orcid = contact.orcidId,
            contact = contact,
            firstReplyAt = firstReplyInstant,
            triggeredBy = TriggeredBy.OPERATOR
        )
        require(ok) { "Failed to promote to application index" }
    }

    private fun promoteCandidateToApplicationInEs(contact: ExpertContact) {
        val firstReplyInstant = if (contact.firstReplyAt != null) {
            contact.firstReplyAt.toInstant(java.time.ZoneId.systemDefault().rules.getOffset(contact.firstReplyAt))
        } else {
            java.time.Instant.now()
        }
        val ok = expertIndexWriterService.promoteToApplication(
            orcid = contact.orcidId,
            contact = contact,
            firstReplyAt = firstReplyInstant,
            triggeredBy = TriggeredBy.OPERATOR
        )
        require(ok) { "Failed to promote to application index" }
    }

    private fun demoteToRawInEs(contact: ExpertContact) {
        require(contact.currentIndexLevel != "RAW") { "Contact already in RAW" }
        val ok = expertIndexWriterService.demoteToRaw(contact.orcidId, contact)
        require(ok) { "Failed to demote contact ${contact.id} to RAW in ES" }
    }

    /**
     * 仅更新 current_index_level / application_indexed 两列，禁止整行 save() 覆写 operator_status 等并发修改列。
     */
    private fun persistIndexLevel(
        contact: ExpertContact,
        targetLevel: String,
        applicationIndexed: Boolean
    ): ExpertContact {
        val contactId = contact.id ?: error("Expert contact id is required")
        expertContactRepository.updateIndexLevelById(contactId, targetLevel, applicationIndexed)
        return contact.copy(currentIndexLevel = targetLevel, applicationIndexed = applicationIndexed)
    }
}