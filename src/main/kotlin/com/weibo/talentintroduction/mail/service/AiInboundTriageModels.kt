package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreSummary
import org.springframework.http.HttpStatus
import java.time.LocalDateTime

enum class AiQualificationVerdict {
    QUALIFIED,
    PENDING_VERIFICATION,
    UNSUITABLE_MAJOR,
    UNSUITABLE_TITLE,
    FOLLOW_UP_ROUND;

    val unsuitable: Boolean
        get() = this == UNSUITABLE_MAJOR || this == UNSUITABLE_TITLE
}

data class AiTriageLocationInput(
    val countryCode: String,
    val zoneId: String? = null
)

data class AiTriageMeetingInput(
    val zoneId: String,
    val startLocal: String,
    val endLocal: String,
    val zoomUrl: String,
    val mode: String = "replace"
)

data class AiTriageDraftInput(
    val subject: String,
    val body: String,
    val attachQiming: Boolean? = null,
    val meeting: AiTriageMeetingInput? = null,
    val recommendedSendTime: MailReplyDraftRecommendedSendTime? = null
)

data class AiInboundTriageReportInput(
    val qualificationVerdict: AiQualificationVerdict,
    val qualificationSummary: String,
    val profileEvidenceText: String? = null,
    val inboundIntentSummary: String,
    val unconfirmedGaps: List<String> = emptyList(),
    val replyChineseTranslation: String? = null,
    val replyStrategyNote: String? = null
)

data class AiTriageProfileSnapshotInput(
    val sourceCountry: String? = null,
    val nationality: String? = null,
    val professionalTitle: String? = null,
    val researchAbility: String? = null,
    val chinaConnections: String? = null,
    val industry: String? = null,
    val technicalExpertise: String? = null,
    val overseasChinese: Boolean? = null,
    val fullTimeIntent: String? = null
)

data class ApplyAiInboundTriageRequest(
    val processingId: Long,
    val addTags: List<String> = emptyList(),
    val markFollowing: Boolean = false,
    val location: AiTriageLocationInput? = null,
    val draft: AiTriageDraftInput? = null,
    val aiReport: AiInboundTriageReportInput,
    val profileSnapshot: AiTriageProfileSnapshotInput? = null
)

data class AiTriageChangesSnapshot(
    val addedTags: List<String> = emptyList(),
    val skippedTagReason: String? = null,
    val progressStatusBefore: String = "NONE",
    val progressStatusAfter: String = "NONE",
    val locationBefore: String? = null,
    val locationAfter: String? = null,
    val draftAction: String = "NONE",
    val attachedFiles: List<String> = emptyList(),
    val calendarFilename: String? = null,
    val recommendedSendTime: MailReplyDraftRecommendedSendTime? = null,
    val backfilledProfileFields: List<String> = emptyList()
)

data class AiInboundTriageUpsert(
    val expertContactId: Long,
    val inboundProcessingId: Long,
    val source: String,
    val qualificationVerdict: AiQualificationVerdict,
    val qualificationSummary: String,
    val profileEvidenceText: String?,
    val inboundIntentSummary: String,
    val unconfirmedGaps: List<String>,
    val replyChineseTranslation: String?,
    val replyStrategyNote: String?,
    val changes: AiTriageChangesSnapshot,
    val draftId: Long?,
    val draftVersion: Long?,
    val createdBy: String
)

data class AiInboundTriageRow(
    val id: Long,
    val expertContactId: Long,
    val inboundProcessingId: Long,
    val source: String,
    val qualificationVerdict: AiQualificationVerdict,
    val qualificationSummary: String,
    val profileEvidenceText: String?,
    val inboundIntentSummary: String,
    val unconfirmedGaps: List<String>,
    val replyChineseTranslation: String?,
    val replyStrategyNote: String?,
    val changes: AiTriageChangesSnapshot,
    val draftId: Long?,
    val draftVersion: Long?,
    val createdBy: String,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime
)

data class AiInboundTriageView(
    val id: Long,
    val contactId: Long,
    val processingId: Long,
    val source: String,
    val qualificationVerdict: AiQualificationVerdict,
    val qualificationSummary: String,
    val profileEvidenceText: String?,
    val inboundIntentSummary: String,
    val unconfirmedGaps: List<String>,
    val replyChineseTranslation: String?,
    val replyStrategyNote: String?,
    val changes: AiTriageChangesSnapshot,
    val draftId: Long?,
    val draftVersion: Long?,
    val draftModifiedByHuman: Boolean,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String,
    val priorityScore: ExpertPriorityScoreSummary? = null
)

data class ConversationAiTriageSummary(
    val processingId: Long,
    val qualificationVerdict: String,
    val qualificationSummary: String,
    val hasDraft: Boolean,
    val addedTags: List<String> = emptyList(),
    val hasUnconfirmedGaps: Boolean = false,
    val updatedAt: String,
    val priorityScore: ExpertPriorityScoreSummary? = null
)

data class PendingAiTriageExpertItem(
    val contactId: Long,
    val name: String?,
    val email: String,
    val orcid: String,
    val currentIndexLevel: String,
    val operatorStatus: String,
    val progressStatus: String,
    val expertTags: List<String>,
    val processingId: Long,
    val accountCode: String,
    val receivedAt: String,
    val hasAiTriage: Boolean = false
)

data class PendingAiTriageListResponse(
    val batchLimit: Int,
    val unprocessedTotal: Int,
    val returnedCount: Int,
    val items: List<PendingAiTriageExpertItem>
)

open class AiInboundTriageException(
    val status: HttpStatus,
    val code: String,
    override val message: String
) : IllegalStateException(message)

class AiInboundTriageConflictException(code: String, message: String) :
    AiInboundTriageException(HttpStatus.CONFLICT, code, message)

class AiInboundTriageBadRequestException(code: String, message: String) :
    AiInboundTriageException(HttpStatus.BAD_REQUEST, code, message)

class AiInboundTriageNotFoundException(message: String) :
    AiInboundTriageException(HttpStatus.NOT_FOUND, "NOT_FOUND", message)
