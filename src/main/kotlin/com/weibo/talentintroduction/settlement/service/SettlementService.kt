package com.weibo.talentintroduction.settlement.service

import com.weibo.talentintroduction.campaign.service.MaterialCoverageService
import com.weibo.talentintroduction.expert.service.ExpertRoleBindingService
import com.weibo.talentintroduction.settlement.domain.MaterialSettlementTier
import com.weibo.talentintroduction.settlement.domain.MeetingSettlementDecision
import com.weibo.talentintroduction.settlement.domain.SettlementMaterialItemRow
import com.weibo.talentintroduction.settlement.domain.SettlementMaterialItemView
import com.weibo.talentintroduction.settlement.domain.SettlementMeetingItemRow
import com.weibo.talentintroduction.settlement.domain.SettlementMeetingItemView
import com.weibo.talentintroduction.settlement.domain.SettlementPeriodType
import com.weibo.talentintroduction.settlement.domain.SettlementPeriodWindow
import com.weibo.talentintroduction.settlement.domain.SettlementStatementRow
import com.weibo.talentintroduction.settlement.domain.SettlementStatementSummary
import com.weibo.talentintroduction.settlement.domain.SettlementStatementView
import com.weibo.talentintroduction.settlement.domain.SettlementStatus
import com.weibo.talentintroduction.settlement.domain.UpdateSettlementMaterialRequest
import com.weibo.talentintroduction.settlement.domain.UpdateSettlementMeetingRequest
import com.weibo.talentintroduction.settlement.repository.SettlementRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter

@Service
class SettlementService internal constructor(
    private val repository: SettlementRepository,
    private val materialCoverageService: MaterialCoverageService,
    private val expertRoleBindingService: ExpertRoleBindingService,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock
) {
    @Autowired
    constructor(
        repository: SettlementRepository,
        materialCoverageService: MaterialCoverageService,
        expertRoleBindingService: ExpertRoleBindingService,
        transactionTemplate: TransactionTemplate
    ) : this(repository, materialCoverageService, expertRoleBindingService, transactionTemplate, Clock.systemUTC())
    companion object {
        const val DEFAULT_ROLE_CODE = "fyl"
        const val DEFAULT_MEETING_UNIT_FEE = 100
        private val BEIJING_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val MATERIAL_LABELS = mapOf(
            "PASSPORT" to "护照",
            "CV" to "简历CV",
            "DEGREE" to "学位证明",
            "EMPLOYMENT" to "工作证明",
            "PATENTS" to "专利",
            "AWARDS" to "荣誉证明",
            "PUBLICATIONS" to "论文",
            "CONFERENCE" to "会议报告",
            "PROJECTS" to "项目经历"
        )
        private val MATERIAL_ORDER = listOf(
            "PASSPORT", "CV", "DEGREE", "EMPLOYMENT", "PATENTS", "AWARDS", "PUBLICATIONS", "CONFERENCE", "PROJECTS"
        )
    }

    fun listStatements(rawRoleCode: String?, rawPeriodType: String?): List<SettlementStatementSummary> {
        val roleCode = normalizeRoleCode(rawRoleCode)
        val periodType = rawPeriodType?.takeIf { it.isNotBlank() }?.let(SettlementPeriodType::parse)
        return repository.listStatements(roleCode, periodType).map { row ->
            val window = SettlementPeriodWindow.resolve(row.periodType, row.periodKey, clock.instant())
            SettlementStatementSummary(
                id = row.id,
                roleCode = row.roleCode,
                periodType = row.periodType.name,
                periodKey = row.periodKey,
                periodLabel = window.label,
                status = row.status.name,
                statusLabel = row.status.label,
                meetingCount = row.meetingCount,
                meetingTotal = row.meetingTotal,
                materialCount = row.materialCount,
                materialTotal = row.materialTotal,
                grandTotal = row.grandTotal,
                confirmedBy = row.confirmedBy,
                confirmedAt = row.confirmedAt?.formatBeijing(),
                paidBy = row.paidBy,
                paidAt = row.paidAt?.formatBeijing()
            )
        }
    }

    fun getOrSyncStatement(
        rawRoleCode: String?,
        rawPeriodType: String?,
        rawPeriodKey: String?,
        actor: String
    ): SettlementStatementView {
        val roleCode = normalizeRoleCode(rawRoleCode)
        val roleDisplayName = resolveRoleDisplayName(roleCode)
        val periodType = SettlementPeriodType.parse(rawPeriodType)
        val window = SettlementPeriodWindow.resolve(periodType, rawPeriodKey, clock.instant())

        val statement = transactionTemplate.execute {
            val existing = repository.findStatement(roleCode, periodType, window.periodKey)
                ?: try {
                    val now = clock.instant()
                    val newId = repository.insertStatement(
                        roleCode = roleCode,
                        periodType = periodType,
                        periodKey = window.periodKey,
                        periodStartUtc = window.startUtc,
                        periodEndUtc = window.endUtc,
                        meetingUnitFee = DEFAULT_MEETING_UNIT_FEE,
                        createdBy = actor,
                        now = now
                    )
                    repository.findStatementById(newId) ?: error("创建对账单失败")
                } catch (_: DuplicateKeyException) {
                    repository.findStatement(roleCode, periodType, window.periodKey)
                        ?: error("并发创建对账单后未能读取")
                }

            val locked = repository.findStatementByIdForUpdate(existing.id) ?: existing
            if (locked.status == SettlementStatus.DRAFT) {
                syncDraftItems(locked)
            }
            repository.findStatementById(locked.id) ?: locked
        } ?: error("读取对账单失败")

        return buildView(statement, roleDisplayName)
    }

    fun getStatementById(statementId: Long): SettlementStatementView {
        val statement = repository.findStatementById(statementId)
            ?: throw IllegalArgumentException("对账单不存在: $statementId")
        val roleDisplayName = resolveRoleDisplayName(statement.roleCode)
        return buildView(statement, roleDisplayName)
    }

    fun updateMeetingItem(
        statementId: Long,
        eventId: Long,
        request: UpdateSettlementMeetingRequest,
        actor: String
    ): SettlementStatementView {
        val decision = MeetingSettlementDecision.parse(request.decision)
        val note = normalizeNote(request.note, 500)

        val updated = transactionTemplate.execute {
            val statement = requireDraftForUpdate(statementId)
            val existing = repository.findMeetingItem(statement.id, eventId)
                ?: throw IllegalArgumentException("该会议明细不存在于当前对账单中: $eventId")
            val payable = if (decision == MeetingSettlementDecision.INCLUDED) existing.unitFee else 0
            val now = clock.instant()
            repository.upsertMeetingItem(
                statementId = statement.id,
                eventId = existing.meetingCalendarEventId,
                expertContactId = existing.expertContactId,
                expertName = existing.expertName,
                expertEmail = existing.expertEmail,
                startsAtUtc = existing.meetingStartsAtUtc,
                endsAtUtc = existing.meetingEndsAtUtc,
                decision = decision,
                unitFee = existing.unitFee,
                payableAmount = payable,
                rolledOverFromPeriod = existing.rolledOverFromPeriod,
                note = note,
                updatedBy = actor,
                now = now
            )
            recalculateTotals(statement.id, now)
            repository.findStatementById(statement.id) ?: statement
        } ?: error("更新会议明细失败")

        return buildView(updated, resolveRoleDisplayName(updated.roleCode))
    }

    fun updateMaterialItem(
        statementId: Long,
        expertContactId: Long,
        request: UpdateSettlementMaterialRequest,
        actor: String
    ): SettlementStatementView {
        val confirmedTier = MaterialSettlementTier.parse(request.confirmedTier)
        val note = normalizeNote(request.note, 500)

        val updated = transactionTemplate.execute {
            val statement = requireDraftForUpdate(statementId)
            val existing = repository.findMaterialItem(statement.id, expertContactId)
                ?: throw IllegalArgumentException("该专家材料明细不存在于当前对账单中: $expertContactId")
            val prevSettled = repository.findPreviouslySettledMaterialAmounts(statement.roleCode, statement.id)[expertContactId] ?: 0
            val payable = if (request.included) maxOf(0, confirmedTier.amount - prevSettled) else 0
            val now = clock.instant()
            repository.upsertMaterialItem(
                statementId = statement.id,
                expertContactId = existing.expertContactId,
                expertName = existing.expertName,
                expertEmail = existing.expertEmail,
                hasMeeting = existing.hasMeeting,
                materials = existing.materials,
                suggestedTier = existing.suggestedTier,
                confirmedTier = confirmedTier,
                tierAmount = confirmedTier.amount,
                previouslySettledAmount = prevSettled,
                included = request.included,
                payableAmount = payable,
                rolledOverFromPeriod = existing.rolledOverFromPeriod,
                note = note,
                updatedBy = actor,
                now = now
            )
            recalculateTotals(statement.id, now)
            repository.findStatementById(statement.id) ?: statement
        } ?: error("更新材料提成明细失败")

        return buildView(updated, resolveRoleDisplayName(updated.roleCode))
    }

    fun updateStatementNote(statementId: Long, rawNote: String?): SettlementStatementView {
        val note = normalizeNote(rawNote, 1000)
        val updated = transactionTemplate.execute {
            val statement = repository.findStatementByIdForUpdate(statementId)
                ?: throw IllegalArgumentException("对账单不存在: $statementId")
            repository.updateStatementNote(statement.id, note, clock.instant())
            repository.findStatementById(statement.id) ?: statement
        } ?: error("更新备注失败")
        return buildView(updated, resolveRoleDisplayName(updated.roleCode))
    }

    fun confirmStatement(statementId: Long, actor: String): SettlementStatementView {
        val updated = transactionTemplate.execute {
            val statement = requireDraftForUpdate(statementId)
            val now = clock.instant()

            // Verify no INCLUDED meeting was already settled in another CONFIRMED/PAID statement
            val alreadySettledMeetings = repository.findSettledMeetingEventIds(statement.id)
            val meetingItems = repository.listMeetingItems(statement.id)
            val duplicateMeetings = meetingItems.filter {
                it.decision == MeetingSettlementDecision.INCLUDED && it.meetingCalendarEventId in alreadySettledMeetings
            }
            if (duplicateMeetings.isNotEmpty()) {
                val ids = duplicateMeetings.joinToString(", ") { "#${it.meetingCalendarEventId}" }
                throw IllegalStateException("以下会议已在其他已确认对账单中结算，请先刷新对账单: $ids")
            }

            // Recompute previouslySettledAmount & payableAmount for all material items before locking
            val prevSettledMap = repository.findPreviouslySettledMaterialAmounts(statement.roleCode, statement.id)
            for (item in repository.listMaterialItems(statement.id)) {
                val prev = prevSettledMap[item.expertContactId] ?: 0
                val payable = if (item.included) maxOf(0, item.confirmedTier.amount - prev) else 0
                if (prev != item.previouslySettledAmount || payable != item.payableAmount) {
                    repository.upsertMaterialItem(
                        statementId = statement.id,
                        expertContactId = item.expertContactId,
                        expertName = item.expertName,
                        expertEmail = item.expertEmail,
                        hasMeeting = item.hasMeeting,
                        materials = item.materials,
                        suggestedTier = item.suggestedTier,
                        confirmedTier = item.confirmedTier,
                        tierAmount = item.confirmedTier.amount,
                        previouslySettledAmount = prev,
                        included = item.included,
                        payableAmount = payable,
                        rolledOverFromPeriod = item.rolledOverFromPeriod,
                        note = item.note,
                        updatedBy = item.updatedBy,
                        now = now
                    )
                }
            }

            recalculateTotals(statement.id, now)
            repository.updateStatementStatus(
                statementId = statement.id,
                status = SettlementStatus.CONFIRMED,
                confirmedBy = actor,
                confirmedAt = now,
                paidBy = null,
                paidAt = null,
                now = now
            )
            repository.findStatementById(statement.id) ?: statement
        } ?: error("确认对账单失败")

        return buildView(updated, resolveRoleDisplayName(updated.roleCode))
    }

    fun reopenStatement(statementId: Long): SettlementStatementView {
        val updated = transactionTemplate.execute {
            val statement = repository.findStatementByIdForUpdate(statementId)
                ?: throw IllegalArgumentException("对账单不存在: $statementId")
            if (statement.status == SettlementStatus.PAID) {
                throw IllegalStateException("已打款的对账单不能直接解锁")
            }
            if (statement.status == SettlementStatus.DRAFT) {
                return@execute statement
            }
            val now = clock.instant()
            repository.updateStatementStatus(
                statementId = statement.id,
                status = SettlementStatus.DRAFT,
                confirmedBy = null,
                confirmedAt = null,
                paidBy = null,
                paidAt = null,
                now = now
            )
            repository.findStatementById(statement.id) ?: statement
        } ?: error("解锁对账单失败")

        return buildView(updated, resolveRoleDisplayName(updated.roleCode))
    }

    fun markPaid(statementId: Long, actor: String): SettlementStatementView {
        val updated = transactionTemplate.execute {
            val statement = repository.findStatementByIdForUpdate(statementId)
                ?: throw IllegalArgumentException("对账单不存在: $statementId")
            if (statement.status != SettlementStatus.CONFIRMED) {
                throw IllegalStateException("请先确认锁定对账单，再标记为已打款")
            }
            val now = clock.instant()
            repository.updateStatementStatus(
                statementId = statement.id,
                status = SettlementStatus.PAID,
                confirmedBy = statement.confirmedBy,
                confirmedAt = statement.confirmedAt,
                paidBy = actor,
                paidAt = now,
                now = now
            )
            repository.findStatementById(statement.id) ?: statement
        } ?: error("标记已打款失败")

        return buildView(updated, resolveRoleDisplayName(updated.roleCode))
    }

    private fun syncDraftItems(statement: SettlementStatementRow) {
        val now = clock.instant()
        syncDraftMeetings(statement, now)
        syncDraftMaterials(statement, now)
        recalculateTotals(statement.id, now)
    }

    private fun syncDraftMeetings(statement: SettlementStatementRow, now: Instant) {
        val settledInOthers = repository.findSettledMeetingEventIds(statement.id)
        val periodMeetings = repository.findBoundMeetingsInWindow(
            statement.roleCode,
            statement.periodStartUtc,
            statement.periodEndUtc
        ).filter { it.eventId !in settledInOthers }

        val deferredRefs = repository.findDeferredMeetingsBefore(statement.roleCode, statement.periodStartUtc)
            .filter { it.eventId !in settledInOthers }
        val deferredOriginByEvent = deferredRefs.associate { it.eventId to it.fromPeriodKey }
        val periodIds = periodMeetings.map { it.eventId }.toSet()
        val missingDeferredIds = deferredOriginByEvent.keys.filter { it !in periodIds }
        val rolledOverMeetings = repository.findBoundMeetingsByIds(statement.roleCode, missingDeferredIds)

        val allCandidates = (periodMeetings + rolledOverMeetings).associateBy { it.eventId }
        val existingByEvent = repository.listMeetingItems(statement.id).associateBy { it.meetingCalendarEventId }

        // Remove stale items no longer eligible
        val staleIds = existingByEvent.keys.filter { it !in allCandidates }
        if (staleIds.isNotEmpty()) {
            repository.deleteMeetingItemsByEventIds(statement.id, staleIds)
        }

        for (candidate in allCandidates.values) {
            val existing = existingByEvent[candidate.eventId]
            val decision = existing?.decision ?: MeetingSettlementDecision.INCLUDED
            val unitFee = existing?.unitFee ?: statement.meetingUnitFee
            val payable = if (decision == MeetingSettlementDecision.INCLUDED) unitFee else 0
            val rolledFrom = if (candidate.eventId in periodIds) null else deferredOriginByEvent[candidate.eventId]
            repository.upsertMeetingItem(
                statementId = statement.id,
                eventId = candidate.eventId,
                expertContactId = candidate.expertContactId,
                expertName = candidate.expertName,
                expertEmail = candidate.expertEmail,
                startsAtUtc = candidate.startsAtUtc,
                endsAtUtc = candidate.endsAtUtc,
                decision = decision,
                unitFee = unitFee,
                payableAmount = payable,
                rolledOverFromPeriod = rolledFrom,
                note = existing?.note,
                updatedBy = existing?.updatedBy,
                now = now
            )
        }
    }

    private fun syncDraftMaterials(statement: SettlementStatementRow, now: Instant) {
        val boundExperts = repository.findBoundExperts(statement.roleCode)
        val coverage = materialCoverageService.read("ANY").entries
        val prevSettledMap = repository.findPreviouslySettledMaterialAmounts(statement.roleCode, statement.id)
        val excludedBeforeMap = repository.findExcludedMaterialsBefore(statement.roleCode, statement.periodStartUtc)
        val existingByContact = repository.listMaterialItems(statement.id).associateBy { it.expertContactId }

        val eligibleExperts = boundExperts.filter { expert ->
            val mats = coverage[expert.expertContactId].orEmpty()
            val prevSettled = prevSettledMap[expert.expertContactId] ?: 0
            mats.isNotEmpty() && prevSettled < MaterialSettlementTier.FULL_SET.amount
        }
        val eligibleIds = eligibleExperts.map { it.expertContactId }.toSet()

        // Remove stale items (unbound, archived, no materials, or already fully settled ¥500 in another confirmed statement)
        val staleContactIds = existingByContact.keys.filter { it !in eligibleIds }
        if (staleContactIds.isNotEmpty()) {
            repository.deleteMaterialItemsByContactIds(statement.id, staleContactIds)
        }

        for (expert in eligibleExperts) {
            val rawMats = coverage[expert.expertContactId].orEmpty()
            val orderedMats = MATERIAL_ORDER.filter { it in rawMats } + rawMats.filter { it !in MATERIAL_ORDER }.sorted()
            val suggestedTier = MaterialSettlementTier.suggest(rawMats)
            val prevSettled = prevSettledMap[expert.expertContactId] ?: 0
            val existing = existingByContact[expert.expertContactId]
            val confirmedTier = if (existing?.updatedBy != null) existing.confirmedTier else MaterialSettlementTier.NONE
            val included = existing?.included ?: true
            val payable = if (included) maxOf(0, confirmedTier.amount - prevSettled) else 0
            val rolledFrom = excludedBeforeMap[expert.expertContactId]

            repository.upsertMaterialItem(
                statementId = statement.id,
                expertContactId = expert.expertContactId,
                expertName = expert.expertName,
                expertEmail = expert.expertEmail,
                hasMeeting = expert.hasMeeting,
                materials = orderedMats,
                suggestedTier = suggestedTier,
                confirmedTier = confirmedTier,
                tierAmount = confirmedTier.amount,
                previouslySettledAmount = prevSettled,
                included = included,
                payableAmount = payable,
                rolledOverFromPeriod = rolledFrom,
                note = existing?.note,
                updatedBy = existing?.updatedBy,
                now = now
            )
        }
    }

    private fun recalculateTotals(statementId: Long, now: Instant) {
        val meetings = repository.listMeetingItems(statementId)
        val materials = repository.listMaterialItems(statementId)

        val includedMeetings = meetings.filter { it.decision == MeetingSettlementDecision.INCLUDED }
        val meetingCount = includedMeetings.size
        val meetingTotal = includedMeetings.sumOf { it.payableAmount }

        val paidMaterials = materials.filter { it.included && it.payableAmount > 0 }
        val materialCount = paidMaterials.size
        val materialTotal = materials.filter { it.included }.sumOf { it.payableAmount }

        repository.updateStatementTotals(
            statementId = statementId,
            meetingCount = meetingCount,
            meetingTotal = meetingTotal,
            materialCount = materialCount,
            materialTotal = materialTotal,
            grandTotal = meetingTotal + materialTotal,
            now = now
        )
    }

    private fun requireDraftForUpdate(statementId: Long): SettlementStatementRow {
        val statement = repository.findStatementByIdForUpdate(statementId)
            ?: throw IllegalArgumentException("对账单不存在: $statementId")
        if (statement.status != SettlementStatus.DRAFT) {
            throw IllegalStateException("当前对账单已锁定（${statement.status.label}），请先解锁后再修改")
        }
        return statement
    }

    private fun buildView(statement: SettlementStatementRow, roleDisplayName: String): SettlementStatementView {
        val window = SettlementPeriodWindow.resolve(statement.periodType, statement.periodKey, clock.instant())
        val meetings = repository.listMeetingItems(statement.id)
        val materials = repository.listMaterialItems(statement.id)
        val contactIdsWithMinutes = repository.findContactIdsWithMeetingMinutes(meetings.map { it.expertContactId }.distinct())

        val meetingViews = meetings.map { row -> toMeetingView(row, row.expertContactId in contactIdsWithMinutes) }
        val materialViews = materials.map { row -> toMaterialView(row) }
        val rolloverCount = meetings.count { it.rolledOverFromPeriod != null } +
            materials.count { it.rolledOverFromPeriod != null }

        return SettlementStatementView(
            id = statement.id,
            roleCode = statement.roleCode,
            roleDisplayName = roleDisplayName,
            periodType = statement.periodType.name,
            periodKey = statement.periodKey,
            periodLabel = window.label,
            status = statement.status.name,
            statusLabel = statement.status.label,
            meetingUnitFee = statement.meetingUnitFee,
            meetingCount = statement.meetingCount,
            meetingExcludedOrDeferredCount = meetings.count { it.decision != MeetingSettlementDecision.INCLUDED },
            meetingTotal = statement.meetingTotal,
            materialCount = statement.materialCount,
            materialExcludedCount = materials.count { !it.included },
            materialTotal = statement.materialTotal,
            rolloverCount = rolloverCount,
            grandTotal = statement.grandTotal,
            note = statement.note,
            confirmedBy = statement.confirmedBy,
            confirmedAt = statement.confirmedAt?.formatBeijing(),
            paidBy = statement.paidBy,
            paidAt = statement.paidAt?.formatBeijing(),
            meetings = meetingViews,
            materials = materialViews
        )
    }

    private fun toMeetingView(row: SettlementMeetingItemRow, hasMinutes: Boolean): SettlementMeetingItemView =
        SettlementMeetingItemView(
            id = row.id,
            meetingCalendarEventId = row.meetingCalendarEventId,
            expertContactId = row.expertContactId,
            expertName = row.expertName?.takeIf { it.isNotBlank() } ?: row.expertEmail,
            expertEmail = row.expertEmail,
            meetingStartsAtBeijing = row.meetingStartsAtUtc.formatBeijing(),
            meetingEndsAtBeijing = row.meetingEndsAtUtc.formatBeijing(),
            hasMeetingMinutes = hasMinutes,
            decision = row.decision.name,
            decisionLabel = row.decision.label,
            unitFee = row.unitFee,
            payableAmount = row.payableAmount,
            rolledOverFromPeriod = row.rolledOverFromPeriod,
            note = row.note
        )

    private fun toMaterialView(row: SettlementMaterialItemRow): SettlementMaterialItemView =
        SettlementMaterialItemView(
            id = row.id,
            expertContactId = row.expertContactId,
            expertName = row.expertName?.takeIf { it.isNotBlank() } ?: row.expertEmail,
            expertEmail = row.expertEmail,
            hasMeeting = row.hasMeeting,
            materials = row.materials,
            materialLabels = row.materials.map { MATERIAL_LABELS[it] ?: it },
            suggestedTier = row.suggestedTier.name,
            suggestedTierLabel = row.suggestedTier.label,
            confirmedTier = row.confirmedTier.name,
            confirmedTierLabel = row.confirmedTier.label,
            tierAmount = row.tierAmount,
            previouslySettledAmount = row.previouslySettledAmount,
            included = row.included,
            payableAmount = row.payableAmount,
            rolledOverFromPeriod = row.rolledOverFromPeriod,
            note = row.note
        )

    private fun normalizeRoleCode(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ROLE_CODE

    private fun resolveRoleDisplayName(roleCode: String): String =
        expertRoleBindingService.listEnabledRoles()
            .firstOrNull { it.roleCode == roleCode }
            ?.displayName
            ?: roleCode

    private fun normalizeNote(raw: String?, maxLen: Int): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        require(trimmed.length <= maxLen) { "备注长度不能超过 $maxLen 字" }
        return trimmed
    }

    private fun Instant.formatBeijing(): String =
        atZone(SettlementPeriodWindow.BEIJING).format(BEIJING_FMT)
}
