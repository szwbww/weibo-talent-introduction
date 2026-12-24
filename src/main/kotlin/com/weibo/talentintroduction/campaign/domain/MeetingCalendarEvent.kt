package com.weibo.talentintroduction.campaign.domain

import java.time.Instant

/** Structured calendar row. UTC values are mapped explicitly by the JDBC repository. */
data class MeetingCalendarEvent(
    val id: Long? = null,
    val expertContactId: Long,
    val sourceMailRecordId: Long? = null,
    val startsAtUtc: Instant,
    val endsAtUtc: Instant,
    val meetingLink: String? = null,
    val note: String? = null,
    val cancelReason: String? = null,
    val status: String = ACTIVE,
    val createdAt: Instant,
    val updatedAt: Instant,
    val confirmationStatus: String = CONFIRMATION_PENDING,
    val confirmationSource: String? = null,
    val confirmedAt: Instant? = null,
    val confirmedBy: String? = null
) {
    companion object {
        const val ACTIVE = "ACTIVE"
        const val CANCELLED = "CANCELLED"

        const val CONFIRMATION_PENDING = "PENDING"
        const val CONFIRMATION_CONFIRMED = "CONFIRMED"
        const val CONFIRMATION_TENTATIVE = "TENTATIVE"
        const val CONFIRMATION_DECLINED = "DECLINED"

        const val CONFIRMATION_SOURCE_AUTO_RSVP = "AUTO_RSVP"
        const val CONFIRMATION_SOURCE_MANUAL = "MANUAL"

        val VALID_CONFIRMATION_STATUSES: Set<String> = setOf(
            CONFIRMATION_PENDING,
            CONFIRMATION_CONFIRMED,
            CONFIRMATION_TENTATIVE,
            CONFIRMATION_DECLINED
        )
    }
}

/** Input used by the successful-send integration point. Values are already UTC instants. */
data class MeetingCalendarInput(
    val startUtc: Instant,
    val endUtc: Instant,
    val meetingLink: String? = null
)
