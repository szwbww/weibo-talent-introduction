package com.weibo.talentintroduction.settlement.domain

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.IsoFields
import java.time.temporal.WeekFields

enum class SettlementPeriodType {
    WEEKLY,
    MONTHLY;

    companion object {
        fun parse(raw: String?): SettlementPeriodType = when (raw?.trim()?.uppercase()) {
            "MONTHLY", "MONTH" -> MONTHLY
            "WEEKLY", "WEEK", null, "" -> WEEKLY
            else -> throw IllegalArgumentException("不支持的结算周期类型: $raw")
        }
    }
}

enum class SettlementStatus(val label: String) {
    DRAFT("核对中"),
    CONFIRMED("已确认锁定"),
    PAID("已打款");

    companion object {
        fun parse(raw: String): SettlementStatus =
            entries.firstOrNull { it.name == raw } ?: DRAFT
    }
}

enum class MeetingSettlementDecision(val label: String) {
    INCLUDED("计入本期"),
    DEFERRED("排除顺延"),
    EXCLUDED("不计入");

    companion object {
        fun parse(raw: String?): MeetingSettlementDecision = when (raw?.trim()?.uppercase()) {
            "INCLUDED" -> INCLUDED
            "DEFERRED" -> DEFERRED
            "EXCLUDED" -> EXCLUDED
            else -> throw IllegalArgumentException("无效的会议结算状态: $raw")
        }
    }
}

enum class MaterialSettlementTier(val amount: Int, val label: String) {
    NONE(0, "未达标 (¥0)"),
    OTHER_ONLY(100, "除护照外材料 (¥100)"),
    PASSPORT_ONLY(300, "仅完整护照 (¥300)"),
    FULL_SET(500, "全套材料齐套 (¥500)");

    companion object {
        fun parse(raw: String?): MaterialSettlementTier = when (raw?.trim()?.uppercase()) {
            "NONE" -> NONE
            "OTHER_ONLY" -> OTHER_ONLY
            "PASSPORT_ONLY" -> PASSPORT_ONLY
            "FULL_SET" -> FULL_SET
            else -> throw IllegalArgumentException("无效的材料提成档位: $raw")
        }

        fun suggest(materials: Set<String>): MaterialSettlementTier {
            if (materials.isEmpty()) return NONE
            val hasPassport = "PASSPORT" in materials
            val hasOther = materials.any { it != "PASSPORT" }
            return when {
                hasPassport && hasOther -> FULL_SET
                hasPassport -> PASSPORT_ONLY
                hasOther -> OTHER_ONLY
                else -> NONE
            }
        }
    }
}

data class SettlementPeriodWindow(
    val periodType: SettlementPeriodType,
    val periodKey: String,
    val label: String,
    val startUtc: Instant,
    val endUtc: Instant
) {
    companion object {
        val BEIJING: ZoneId = ZoneId.of("Asia/Shanghai")
        private val WEEK_PATTERN = Regex("^(\\d{4})-W(\\d{2})$")
        private val MONTH_PATTERN = Regex("^(\\d{4})-(\\d{2})$")

        fun resolve(periodType: SettlementPeriodType, rawKey: String?, now: Instant = Instant.now()): SettlementPeriodWindow {
            val today = now.atZone(BEIJING).toLocalDate()
            return when (periodType) {
                SettlementPeriodType.WEEKLY -> {
                    val (year, week) = if (rawKey.isNullOrBlank()) {
                        today.get(IsoFields.WEEK_BASED_YEAR) to today.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
                    } else {
                        val m = WEEK_PATTERN.matchEntire(rawKey.trim().uppercase())
                            ?: throw IllegalArgumentException("周周期格式应为 YYYY-Www（如 2026-W52）")
                        m.groupValues[1].toInt() to m.groupValues[2].toInt()
                    }
                    require(week in 1..53) { "周次无效: $week" }
                    val monday = LocalDate.of(year, 1, 4)
                        .with(WeekFields.ISO.weekBasedYear(), year.toLong())
                        .with(WeekFields.ISO.weekOfWeekBasedYear(), week.toLong())
                        .with(WeekFields.ISO.dayOfWeek(), 1)
                    // Validate week actually belongs to that week-based year (e.g. reject W53 in 52-week year)
                    require(monday.get(IsoFields.WEEK_BASED_YEAR) == year &&
                        monday.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) == week) {
                        "周周期不存在: $rawKey"
                    }
                    val sunday = monday.plusDays(6)
                    val nextMonday = monday.plusDays(7)
                    val key = "%04d-W%02d".format(year, week)
                    SettlementPeriodWindow(
                        periodType = SettlementPeriodType.WEEKLY,
                        periodKey = key,
                        label = "$key (${monday} ~ ${sunday})",
                        startUtc = monday.atStartOfDay(BEIJING).toInstant(),
                        endUtc = nextMonday.atStartOfDay(BEIJING).toInstant()
                    )
                }

                SettlementPeriodType.MONTHLY -> {
                    val ym = if (rawKey.isNullOrBlank()) {
                        YearMonth.from(today)
                    } else {
                        val m = MONTH_PATTERN.matchEntire(rawKey.trim())
                            ?: throw IllegalArgumentException("月周期格式应为 YYYY-MM（如 2026-12）")
                        YearMonth.of(m.groupValues[1].toInt(), m.groupValues[2].toInt())
                    }
                    val firstDay = ym.atDay(1)
                    val nextMonthFirstDay = ym.plusMonths(1).atDay(1)
                    val key = ym.toString()
                    SettlementPeriodWindow(
                        periodType = SettlementPeriodType.MONTHLY,
                        periodKey = key,
                        label = "$key (${firstDay} ~ ${ym.atEndOfMonth()})",
                        startUtc = firstDay.atStartOfDay(BEIJING).toInstant(),
                        endUtc = nextMonthFirstDay.atStartOfDay(BEIJING).toInstant()
                    )
                }
            }
        }
    }
}

data class SettlementStatementRow(
    val id: Long,
    val roleCode: String,
    val periodType: SettlementPeriodType,
    val periodKey: String,
    val periodStartUtc: Instant,
    val periodEndUtc: Instant,
    val status: SettlementStatus,
    val meetingUnitFee: Int,
    val meetingCount: Int,
    val meetingTotal: Int,
    val materialCount: Int,
    val materialTotal: Int,
    val grandTotal: Int,
    val note: String?,
    val confirmedBy: String?,
    val confirmedAt: Instant?,
    val paidBy: String?,
    val paidAt: Instant?,
    val createdBy: String,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class SettlementMeetingItemRow(
    val id: Long,
    val statementId: Long,
    val meetingCalendarEventId: Long,
    val expertContactId: Long,
    val expertName: String?,
    val expertEmail: String,
    val meetingStartsAtUtc: Instant,
    val meetingEndsAtUtc: Instant,
    val decision: MeetingSettlementDecision,
    val unitFee: Int,
    val payableAmount: Int,
    val rolledOverFromPeriod: String?,
    val note: String?,
    val updatedBy: String?,
    val updatedAt: Instant
)

data class SettlementMaterialItemRow(
    val id: Long,
    val statementId: Long,
    val expertContactId: Long,
    val expertName: String?,
    val expertEmail: String,
    val hasMeeting: Boolean,
    val materials: List<String>,
    val suggestedTier: MaterialSettlementTier,
    val confirmedTier: MaterialSettlementTier,
    val tierAmount: Int,
    val previouslySettledAmount: Int,
    val included: Boolean,
    val payableAmount: Int,
    val rolledOverFromPeriod: String?,
    val note: String?,
    val updatedBy: String?,
    val updatedAt: Instant
)

data class SettlementStatementSummary(
    val id: Long,
    val roleCode: String,
    val periodType: String,
    val periodKey: String,
    val periodLabel: String,
    val status: String,
    val statusLabel: String,
    val meetingCount: Int,
    val meetingTotal: Int,
    val materialCount: Int,
    val materialTotal: Int,
    val grandTotal: Int,
    val confirmedBy: String?,
    val confirmedAt: String?,
    val paidBy: String?,
    val paidAt: String?
)

data class SettlementMeetingItemView(
    val id: Long,
    val meetingCalendarEventId: Long,
    val expertContactId: Long,
    val expertName: String,
    val expertEmail: String,
    val meetingStartsAtBeijing: String,
    val meetingEndsAtBeijing: String,
    val hasMeetingMinutes: Boolean,
    val decision: String,
    val decisionLabel: String,
    val unitFee: Int,
    val payableAmount: Int,
    val rolledOverFromPeriod: String?,
    val note: String?
)

data class SettlementMaterialItemView(
    val id: Long,
    val expertContactId: Long,
    val expertName: String,
    val expertEmail: String,
    val hasMeeting: Boolean,
    val materials: List<String>,
    val materialLabels: List<String>,
    val suggestedTier: String,
    val suggestedTierLabel: String,
    val confirmedTier: String,
    val confirmedTierLabel: String,
    val tierAmount: Int,
    val previouslySettledAmount: Int,
    val included: Boolean,
    val payableAmount: Int,
    val rolledOverFromPeriod: String?,
    val note: String?
)

data class SettlementStatementView(
    val id: Long,
    val roleCode: String,
    val roleDisplayName: String,
    val periodType: String,
    val periodKey: String,
    val periodLabel: String,
    val status: String,
    val statusLabel: String,
    val meetingUnitFee: Int,
    val meetingCount: Int,
    val meetingExcludedOrDeferredCount: Int,
    val meetingTotal: Int,
    val materialCount: Int,
    val materialExcludedCount: Int,
    val materialTotal: Int,
    val rolloverCount: Int,
    val grandTotal: Int,
    val note: String?,
    val confirmedBy: String?,
    val confirmedAt: String?,
    val paidBy: String?,
    val paidAt: String?,
    val meetings: List<SettlementMeetingItemView>,
    val materials: List<SettlementMaterialItemView>
)

data class UpdateSettlementMeetingRequest(
    val decision: String,
    val note: String? = null
)

data class UpdateSettlementMaterialRequest(
    val confirmedTier: String,
    val included: Boolean = true,
    val note: String? = null
)

data class UpdateStatementNoteRequest(
    val note: String? = null
)
