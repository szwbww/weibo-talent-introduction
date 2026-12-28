package com.weibo.talentintroduction.settlement.repository

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.settlement.domain.MaterialSettlementTier
import com.weibo.talentintroduction.settlement.domain.MeetingSettlementDecision
import com.weibo.talentintroduction.settlement.domain.SettlementMaterialItemRow
import com.weibo.talentintroduction.settlement.domain.SettlementMeetingItemRow
import com.weibo.talentintroduction.settlement.domain.SettlementPeriodType
import com.weibo.talentintroduction.settlement.domain.SettlementStatementRow
import com.weibo.talentintroduction.settlement.domain.SettlementStatus
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

@Repository
class SettlementRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper
) {
    data class BoundMeetingCandidate(
        val eventId: Long,
        val expertContactId: Long,
        val orcidId: String,
        val expertName: String?,
        val expertEmail: String,
        val startsAtUtc: Instant,
        val endsAtUtc: Instant
    )

    data class BoundExpertInfo(
        val expertContactId: Long,
        val orcidId: String,
        val expertName: String?,
        val expertEmail: String,
        val hasMeeting: Boolean
    )

    data class DeferredMeetingRef(
        val eventId: Long,
        val fromPeriodKey: String
    )

    private val statementMapper = RowMapper { rs: ResultSet, _: Int ->
        SettlementStatementRow(
            id = rs.getLong("id"),
            roleCode = rs.getString("role_code"),
            periodType = SettlementPeriodType.parse(rs.getString("period_type")),
            periodKey = rs.getString("period_key"),
            periodStartUtc = rs.getUtcInstant("period_start_utc"),
            periodEndUtc = rs.getUtcInstant("period_end_utc"),
            status = SettlementStatus.parse(rs.getString("status")),
            meetingUnitFee = rs.getInt("meeting_unit_fee"),
            meetingCount = rs.getInt("meeting_count"),
            meetingTotal = rs.getInt("meeting_total"),
            materialCount = rs.getInt("material_count"),
            materialTotal = rs.getInt("material_total"),
            grandTotal = rs.getInt("grand_total"),
            note = rs.getString("note"),
            confirmedBy = rs.getString("confirmed_by"),
            confirmedAt = rs.getUtcInstantOrNull("confirmed_at"),
            paidBy = rs.getString("paid_by"),
            paidAt = rs.getUtcInstantOrNull("paid_at"),
            createdBy = rs.getString("created_by"),
            createdAt = rs.getUtcInstant("created_at"),
            updatedAt = rs.getUtcInstant("updated_at")
        )
    }

    private val meetingItemMapper = RowMapper { rs: ResultSet, _: Int ->
        SettlementMeetingItemRow(
            id = rs.getLong("id"),
            statementId = rs.getLong("statement_id"),
            meetingCalendarEventId = rs.getLong("meeting_calendar_event_id"),
            expertContactId = rs.getLong("expert_contact_id"),
            expertName = rs.getString("expert_name"),
            expertEmail = rs.getString("expert_email"),
            meetingStartsAtUtc = rs.getUtcInstant("meeting_starts_at_utc"),
            meetingEndsAtUtc = rs.getUtcInstant("meeting_ends_at_utc"),
            decision = MeetingSettlementDecision.parse(rs.getString("decision")),
            unitFee = rs.getInt("unit_fee"),
            payableAmount = rs.getInt("payable_amount"),
            rolledOverFromPeriod = rs.getString("rolled_over_from_period"),
            note = rs.getString("note"),
            updatedBy = rs.getString("updated_by"),
            updatedAt = rs.getUtcInstant("updated_at")
        )
    }

    private val materialItemMapper = RowMapper { rs: ResultSet, _: Int ->
        val materialsJson = rs.getString("materials_snapshot_json") ?: "[]"
        val materials = runCatching {
            objectMapper.readValue(materialsJson, object : TypeReference<List<String>>() {})
        }.getOrDefault(emptyList())
        SettlementMaterialItemRow(
            id = rs.getLong("id"),
            statementId = rs.getLong("statement_id"),
            expertContactId = rs.getLong("expert_contact_id"),
            expertName = rs.getString("expert_name"),
            expertEmail = rs.getString("expert_email"),
            hasMeeting = rs.getBoolean("has_meeting"),
            materials = materials,
            suggestedTier = MaterialSettlementTier.parse(rs.getString("suggested_tier")),
            confirmedTier = MaterialSettlementTier.parse(rs.getString("confirmed_tier")),
            tierAmount = rs.getInt("tier_amount"),
            previouslySettledAmount = rs.getInt("previously_settled_amount"),
            included = rs.getBoolean("included"),
            payableAmount = rs.getInt("payable_amount"),
            rolledOverFromPeriod = rs.getString("rolled_over_from_period"),
            note = rs.getString("note"),
            updatedBy = rs.getString("updated_by"),
            updatedAt = rs.getUtcInstant("updated_at")
        )
    }

    fun findStatementById(id: Long): SettlementStatementRow? =
        jdbc.query(
            "SELECT * FROM settlement_statement WHERE id = :id",
            MapSqlParameterSource("id", id),
            statementMapper
        ).firstOrNull()

    fun findStatementByIdForUpdate(id: Long): SettlementStatementRow? =
        jdbc.query(
            "SELECT * FROM settlement_statement WHERE id = :id FOR UPDATE",
            MapSqlParameterSource("id", id),
            statementMapper
        ).firstOrNull()

    fun findStatement(roleCode: String, periodType: SettlementPeriodType, periodKey: String): SettlementStatementRow? =
        jdbc.query(
            """
            SELECT * FROM settlement_statement
             WHERE role_code = :roleCode AND period_type = :periodType AND period_key = :periodKey
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("roleCode", roleCode)
                .addValue("periodType", periodType.name)
                .addValue("periodKey", periodKey),
            statementMapper
        ).firstOrNull()

    fun listStatements(roleCode: String, periodType: SettlementPeriodType?): List<SettlementStatementRow> {
        val params = MapSqlParameterSource("roleCode", roleCode)
        val filter = if (periodType != null) {
            params.addValue("periodType", periodType.name)
            "AND period_type = :periodType"
        } else {
            ""
        }
        return jdbc.query(
            """
            SELECT * FROM settlement_statement
             WHERE role_code = :roleCode $filter
             ORDER BY period_start_utc DESC, id DESC
             LIMIT 100
            """.trimIndent(),
            params,
            statementMapper
        )
    }

    fun insertStatement(
        roleCode: String,
        periodType: SettlementPeriodType,
        periodKey: String,
        periodStartUtc: Instant,
        periodEndUtc: Instant,
        meetingUnitFee: Int,
        createdBy: String,
        now: Instant
    ): Long {
        val keyHolder = GeneratedKeyHolder()
        val params = MapSqlParameterSource()
            .addValue("roleCode", roleCode)
            .addValue("periodType", periodType.name)
            .addValue("periodKey", periodKey)
            .addValue("periodStartUtc", periodStartUtc.toUtcLocalDateTime())
            .addValue("periodEndUtc", periodEndUtc.toUtcLocalDateTime())
            .addValue("meetingUnitFee", meetingUnitFee)
            .addValue("createdBy", createdBy)
            .addValue("now", now.toUtcLocalDateTime())
        jdbc.update(
            """
            INSERT INTO settlement_statement
                (role_code, period_type, period_key, period_start_utc, period_end_utc,
                 status, meeting_unit_fee, meeting_count, meeting_total,
                 material_count, material_total, grand_total, created_by, created_at, updated_at)
            VALUES
                (:roleCode, :periodType, :periodKey, :periodStartUtc, :periodEndUtc,
                 'DRAFT', :meetingUnitFee, 0, 0, 0, 0, 0, :createdBy, :now, :now)
            """.trimIndent(),
            params,
            keyHolder,
            arrayOf("id")
        )
        return keyHolder.key?.toLong() ?: error("Failed to insert settlement_statement")
    }

    fun updateStatementTotals(
        statementId: Long,
        meetingCount: Int,
        meetingTotal: Int,
        materialCount: Int,
        materialTotal: Int,
        grandTotal: Int,
        now: Instant
    ) {
        jdbc.update(
            """
            UPDATE settlement_statement
               SET meeting_count = :meetingCount,
                   meeting_total = :meetingTotal,
                   material_count = :materialCount,
                   material_total = :materialTotal,
                   grand_total = :grandTotal,
                   updated_at = :now
             WHERE id = :id
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", statementId)
                .addValue("meetingCount", meetingCount)
                .addValue("meetingTotal", meetingTotal)
                .addValue("materialCount", materialCount)
                .addValue("materialTotal", materialTotal)
                .addValue("grandTotal", grandTotal)
                .addValue("now", now.toUtcLocalDateTime())
        )
    }

    fun updateStatementStatus(
        statementId: Long,
        status: SettlementStatus,
        confirmedBy: String?,
        confirmedAt: Instant?,
        paidBy: String?,
        paidAt: Instant?,
        now: Instant
    ) {
        jdbc.update(
            """
            UPDATE settlement_statement
               SET status = :status,
                   confirmed_by = :confirmedBy,
                   confirmed_at = :confirmedAt,
                   paid_by = :paidBy,
                   paid_at = :paidAt,
                   updated_at = :now
             WHERE id = :id
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", statementId)
                .addValue("status", status.name)
                .addValue("confirmedBy", confirmedBy)
                .addValue("confirmedAt", confirmedAt?.toUtcLocalDateTime())
                .addValue("paidBy", paidBy)
                .addValue("paidAt", paidAt?.toUtcLocalDateTime())
                .addValue("now", now.toUtcLocalDateTime())
        )
    }

    fun updateStatementNote(statementId: Long, note: String?, now: Instant) {
        jdbc.update(
            "UPDATE settlement_statement SET note = :note, updated_at = :now WHERE id = :id",
            MapSqlParameterSource()
                .addValue("id", statementId)
                .addValue("note", note)
                .addValue("now", now.toUtcLocalDateTime())
        )
    }

    fun listMeetingItems(statementId: Long): List<SettlementMeetingItemRow> =
        jdbc.query(
            """
            SELECT * FROM settlement_meeting_item
             WHERE statement_id = :statementId
             ORDER BY meeting_starts_at_utc ASC, id ASC
            """.trimIndent(),
            MapSqlParameterSource("statementId", statementId),
            meetingItemMapper
        )

    fun findMeetingItem(statementId: Long, eventId: Long): SettlementMeetingItemRow? =
        jdbc.query(
            """
            SELECT * FROM settlement_meeting_item
             WHERE statement_id = :statementId AND meeting_calendar_event_id = :eventId
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("statementId", statementId)
                .addValue("eventId", eventId),
            meetingItemMapper
        ).firstOrNull()

    fun upsertMeetingItem(
        statementId: Long,
        eventId: Long,
        expertContactId: Long,
        expertName: String?,
        expertEmail: String,
        startsAtUtc: Instant,
        endsAtUtc: Instant,
        decision: MeetingSettlementDecision,
        unitFee: Int,
        payableAmount: Int,
        rolledOverFromPeriod: String?,
        note: String?,
        updatedBy: String?,
        now: Instant
    ) {
        val existing = findMeetingItem(statementId, eventId)
        val params = MapSqlParameterSource()
            .addValue("statementId", statementId)
            .addValue("eventId", eventId)
            .addValue("expertContactId", expertContactId)
            .addValue("expertName", expertName)
            .addValue("expertEmail", expertEmail)
            .addValue("startsAtUtc", startsAtUtc.toUtcLocalDateTime())
            .addValue("endsAtUtc", endsAtUtc.toUtcLocalDateTime())
            .addValue("decision", decision.name)
            .addValue("unitFee", unitFee)
            .addValue("payableAmount", payableAmount)
            .addValue("rolledOverFromPeriod", rolledOverFromPeriod)
            .addValue("note", note)
            .addValue("updatedBy", updatedBy)
            .addValue("now", now.toUtcLocalDateTime())
        if (existing == null) {
            jdbc.update(
                """
                INSERT INTO settlement_meeting_item
                    (statement_id, meeting_calendar_event_id, expert_contact_id, expert_name, expert_email,
                     meeting_starts_at_utc, meeting_ends_at_utc, decision, unit_fee, payable_amount,
                     rolled_over_from_period, note, updated_by, updated_at)
                VALUES
                    (:statementId, :eventId, :expertContactId, :expertName, :expertEmail,
                     :startsAtUtc, :endsAtUtc, :decision, :unitFee, :payableAmount,
                     :rolledOverFromPeriod, :note, :updatedBy, :now)
                """.trimIndent(),
                params
            )
        } else {
            jdbc.update(
                """
                UPDATE settlement_meeting_item
                   SET expert_name = :expertName,
                       expert_email = :expertEmail,
                       meeting_starts_at_utc = :startsAtUtc,
                       meeting_ends_at_utc = :endsAtUtc,
                       decision = :decision,
                       unit_fee = :unitFee,
                       payable_amount = :payableAmount,
                       rolled_over_from_period = :rolledOverFromPeriod,
                       note = :note,
                       updated_by = :updatedBy,
                       updated_at = :now
                 WHERE statement_id = :statementId AND meeting_calendar_event_id = :eventId
                """.trimIndent(),
                params
            )
        }
    }

    fun deleteMeetingItemsByEventIds(statementId: Long, eventIds: Collection<Long>) {
        if (eventIds.isEmpty()) return
        jdbc.update(
            """
            DELETE FROM settlement_meeting_item
             WHERE statement_id = :statementId AND meeting_calendar_event_id IN (:eventIds)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("statementId", statementId)
                .addValue("eventIds", eventIds)
        )
    }

    fun listMaterialItems(statementId: Long): List<SettlementMaterialItemRow> =
        jdbc.query(
            """
            SELECT * FROM settlement_material_item
             WHERE statement_id = :statementId
             ORDER BY payable_amount DESC, expert_contact_id ASC
            """.trimIndent(),
            MapSqlParameterSource("statementId", statementId),
            materialItemMapper
        )

    fun findMaterialItem(statementId: Long, expertContactId: Long): SettlementMaterialItemRow? =
        jdbc.query(
            """
            SELECT * FROM settlement_material_item
             WHERE statement_id = :statementId AND expert_contact_id = :expertContactId
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("statementId", statementId)
                .addValue("expertContactId", expertContactId),
            materialItemMapper
        ).firstOrNull()

    fun upsertMaterialItem(
        statementId: Long,
        expertContactId: Long,
        expertName: String?,
        expertEmail: String,
        hasMeeting: Boolean,
        materials: List<String>,
        suggestedTier: MaterialSettlementTier,
        confirmedTier: MaterialSettlementTier,
        tierAmount: Int,
        previouslySettledAmount: Int,
        included: Boolean,
        payableAmount: Int,
        rolledOverFromPeriod: String?,
        note: String?,
        updatedBy: String?,
        now: Instant
    ) {
        val existing = findMaterialItem(statementId, expertContactId)
        val params = MapSqlParameterSource()
            .addValue("statementId", statementId)
            .addValue("expertContactId", expertContactId)
            .addValue("expertName", expertName)
            .addValue("expertEmail", expertEmail)
            .addValue("hasMeeting", if (hasMeeting) 1 else 0)
            .addValue("materialsJson", objectMapper.writeValueAsString(materials))
            .addValue("suggestedTier", suggestedTier.name)
            .addValue("confirmedTier", confirmedTier.name)
            .addValue("tierAmount", tierAmount)
            .addValue("previouslySettledAmount", previouslySettledAmount)
            .addValue("included", if (included) 1 else 0)
            .addValue("payableAmount", payableAmount)
            .addValue("rolledOverFromPeriod", rolledOverFromPeriod)
            .addValue("note", note)
            .addValue("updatedBy", updatedBy)
            .addValue("now", now.toUtcLocalDateTime())
        if (existing == null) {
            jdbc.update(
                """
                INSERT INTO settlement_material_item
                    (statement_id, expert_contact_id, expert_name, expert_email, has_meeting,
                     materials_snapshot_json, suggested_tier, confirmed_tier, tier_amount,
                     previously_settled_amount, included, payable_amount, rolled_over_from_period,
                     note, updated_by, updated_at)
                VALUES
                    (:statementId, :expertContactId, :expertName, :expertEmail, :hasMeeting,
                     :materialsJson, :suggestedTier, :confirmedTier, :tierAmount,
                     :previouslySettledAmount, :included, :payableAmount, :rolledOverFromPeriod,
                     :note, :updatedBy, :now)
                """.trimIndent(),
                params
            )
        } else {
            jdbc.update(
                """
                UPDATE settlement_material_item
                   SET expert_name = :expertName,
                       expert_email = :expertEmail,
                       has_meeting = :hasMeeting,
                       materials_snapshot_json = :materialsJson,
                       suggested_tier = :suggestedTier,
                       confirmed_tier = :confirmedTier,
                       tier_amount = :tierAmount,
                       previously_settled_amount = :previouslySettledAmount,
                       included = :included,
                       payable_amount = :payableAmount,
                       rolled_over_from_period = :rolledOverFromPeriod,
                       note = :note,
                       updated_by = :updatedBy,
                       updated_at = :now
                 WHERE statement_id = :statementId AND expert_contact_id = :expertContactId
                """.trimIndent(),
                params
            )
        }
    }

    fun deleteMaterialItemsByContactIds(statementId: Long, contactIds: Collection<Long>) {
        if (contactIds.isEmpty()) return
        jdbc.update(
            """
            DELETE FROM settlement_material_item
             WHERE statement_id = :statementId AND expert_contact_id IN (:contactIds)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("statementId", statementId)
                .addValue("contactIds", contactIds)
        )
    }

    /** Active meetings for experts bound to [roleCode] within [startUtc, endUtc). */
    fun findBoundMeetingsInWindow(
        roleCode: String,
        startUtc: Instant,
        endUtc: Instant
    ): List<BoundMeetingCandidate> = jdbc.query(
        """
        SELECT e.id AS event_id, e.expert_contact_id, c.orcid_id, c.expert_name, c.expert_email,
               e.starts_at_utc, e.ends_at_utc
          FROM meeting_calendar_event e
          JOIN expert_contact c ON c.id = e.expert_contact_id
          JOIN expert_role_binding rb ON rb.expert_key = c.orcid_id AND rb.role_code = :roleCode
         WHERE c.archived_at IS NULL
           AND e.status = 'ACTIVE'
           AND e.starts_at_utc >= :startUtc
           AND e.starts_at_utc < :endUtc
         ORDER BY e.starts_at_utc ASC, e.id ASC
        """.trimIndent(),
        MapSqlParameterSource()
            .addValue("roleCode", roleCode)
            .addValue("startUtc", startUtc.toUtcLocalDateTime())
            .addValue("endUtc", endUtc.toUtcLocalDateTime())
    ) { rs, _ ->
        BoundMeetingCandidate(
            eventId = rs.getLong("event_id"),
            expertContactId = rs.getLong("expert_contact_id"),
            orcidId = rs.getString("orcid_id"),
            expertName = rs.getString("expert_name"),
            expertEmail = rs.getString("expert_email"),
            startsAtUtc = rs.getUtcInstant("starts_at_utc"),
            endsAtUtc = rs.getUtcInstant("ends_at_utc")
        )
    }

    fun findBoundMeetingsByIds(roleCode: String, eventIds: Collection<Long>): List<BoundMeetingCandidate> {
        if (eventIds.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT e.id AS event_id, e.expert_contact_id, c.orcid_id, c.expert_name, c.expert_email,
                   e.starts_at_utc, e.ends_at_utc
              FROM meeting_calendar_event e
              JOIN expert_contact c ON c.id = e.expert_contact_id
              JOIN expert_role_binding rb ON rb.expert_key = c.orcid_id AND rb.role_code = :roleCode
             WHERE c.archived_at IS NULL
               AND e.status = 'ACTIVE'
               AND e.id IN (:eventIds)
             ORDER BY e.starts_at_utc ASC, e.id ASC
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("roleCode", roleCode)
                .addValue("eventIds", eventIds)
        ) { rs, _ ->
            BoundMeetingCandidate(
                eventId = rs.getLong("event_id"),
                expertContactId = rs.getLong("expert_contact_id"),
                orcidId = rs.getString("orcid_id"),
                expertName = rs.getString("expert_name"),
                expertEmail = rs.getString("expert_email"),
                startsAtUtc = rs.getUtcInstant("starts_at_utc"),
                endsAtUtc = rs.getUtcInstant("ends_at_utc")
            )
        }
    }

    /** Meeting event IDs already settled (INCLUDED) in other CONFIRMED/PAID statements. */
    fun findSettledMeetingEventIds(excludeStatementId: Long): Set<Long> =
        jdbc.queryForList(
            """
            SELECT mi.meeting_calendar_event_id
              FROM settlement_meeting_item mi
              JOIN settlement_statement s ON s.id = mi.statement_id
             WHERE s.id <> :excludeStatementId
               AND s.status IN ('CONFIRMED', 'PAID')
               AND mi.decision = 'INCLUDED'
            """.trimIndent(),
            MapSqlParameterSource("excludeStatementId", excludeStatementId),
            Long::class.java
        ).toSet()

    /**
     * Meetings marked DEFERRED in earlier periods (period_start_utc < currentStartUtc) for [roleCode]
     * that have NOT been settled (INCLUDED in CONFIRMED/PAID) or permanently EXCLUDED in a later period.
     */
    fun findDeferredMeetingsBefore(roleCode: String, currentStartUtc: Instant): List<DeferredMeetingRef> {
        val rows = jdbc.query(
            """
            SELECT mi.meeting_calendar_event_id, s.period_key, s.period_start_utc, mi.decision
              FROM settlement_meeting_item mi
              JOIN settlement_statement s ON s.id = mi.statement_id
             WHERE s.role_code = :roleCode
               AND s.period_start_utc < :currentStartUtc
             ORDER BY s.period_start_utc ASC, s.id ASC
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("roleCode", roleCode)
                .addValue("currentStartUtc", currentStartUtc.toUtcLocalDateTime())
        ) { rs, _ ->
            Triple(
                rs.getLong("meeting_calendar_event_id"),
                rs.getString("period_key"),
                rs.getString("decision")
            )
        }
        // Keep the latest earlier decision per meeting event; only roll over if latest earlier decision is DEFERRED.
        val latestByEvent = linkedMapOf<Long, Pair<String, String>>()
        for ((eventId, periodKey, decision) in rows) {
            latestByEvent[eventId] = periodKey to decision
        }
        return latestByEvent.entries
            .filter { it.value.second == MeetingSettlementDecision.DEFERRED.name }
            .map { DeferredMeetingRef(it.key, it.value.first) }
    }

    /** All non-archived experts bound to [roleCode], with whether they have ever had an ACTIVE meeting. */
    fun findBoundExperts(roleCode: String): List<BoundExpertInfo> = jdbc.query(
        """
        SELECT c.id AS expert_contact_id, c.orcid_id, c.expert_name, c.expert_email,
               EXISTS (
                   SELECT 1 FROM meeting_calendar_event e
                    WHERE e.expert_contact_id = c.id AND e.status = 'ACTIVE'
               ) AS has_meeting
          FROM expert_contact c
          JOIN expert_role_binding rb ON rb.expert_key = c.orcid_id AND rb.role_code = :roleCode
         WHERE c.archived_at IS NULL
         ORDER BY c.id ASC
        """.trimIndent(),
        MapSqlParameterSource("roleCode", roleCode)
    ) { rs, _ ->
        BoundExpertInfo(
            expertContactId = rs.getLong("expert_contact_id"),
            orcidId = rs.getString("orcid_id"),
            expertName = rs.getString("expert_name"),
            expertEmail = rs.getString("expert_email"),
            hasMeeting = rs.getBoolean("has_meeting")
        )
    }

    /** Total material commission already settled for each contact across OTHER CONFIRMED/PAID statements. */
    fun findPreviouslySettledMaterialAmounts(roleCode: String, excludeStatementId: Long): Map<Long, Int> {
        val result = mutableMapOf<Long, Int>()
        jdbc.query(
            """
            SELECT mi.expert_contact_id, SUM(mi.payable_amount) AS total_paid
              FROM settlement_material_item mi
              JOIN settlement_statement s ON s.id = mi.statement_id
             WHERE s.role_code = :roleCode
               AND s.id <> :excludeStatementId
               AND s.status IN ('CONFIRMED', 'PAID')
               AND mi.included = 1
             GROUP BY mi.expert_contact_id
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("roleCode", roleCode)
                .addValue("excludeStatementId", excludeStatementId)
        ) { rs ->
            result[rs.getLong("expert_contact_id")] = rs.getInt("total_paid")
        }
        return result
    }

    /**
     * Experts whose material commission was excluded (included=0) in an earlier period
     * (latest earlier statement before [currentStartUtc] had included=0), mapped to that period_key.
     */
    fun findExcludedMaterialsBefore(roleCode: String, currentStartUtc: Instant): Map<Long, String> {
        val rows = jdbc.query(
            """
            SELECT mi.expert_contact_id, s.period_key, mi.included
              FROM settlement_material_item mi
              JOIN settlement_statement s ON s.id = mi.statement_id
             WHERE s.role_code = :roleCode
               AND s.period_start_utc < :currentStartUtc
             ORDER BY s.period_start_utc ASC, s.id ASC
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("roleCode", roleCode)
                .addValue("currentStartUtc", currentStartUtc.toUtcLocalDateTime())
        ) { rs, _ ->
            Triple(rs.getLong("expert_contact_id"), rs.getString("period_key"), rs.getBoolean("included"))
        }
        val latest = linkedMapOf<Long, Pair<String, Boolean>>()
        for ((contactId, periodKey, included) in rows) {
            latest[contactId] = periodKey to included
        }
        return latest.filterValues { !it.second }.mapValues { it.value.first }
    }

    /** Expert contact IDs that have at least one meeting record in expert_meeting_record. */
    fun findContactIdsWithMeetingMinutes(contactIds: Collection<Long>): Set<Long> {
        if (contactIds.isEmpty()) return emptySet()
        return jdbc.queryForList(
            """
            SELECT DISTINCT c.id
              FROM expert_contact c
              JOIN expert_meeting_record mr ON mr.expert_key = c.orcid_id
             WHERE c.id IN (:contactIds)
            """.trimIndent(),
            MapSqlParameterSource("contactIds", contactIds),
            Long::class.java
        ).toSet()
    }
}

private fun ResultSet.getUtcInstant(column: String): Instant =
    LocalDateTime.parse(getString(column).replace(' ', 'T')).toInstant(ZoneOffset.UTC)

private fun ResultSet.getUtcInstantOrNull(column: String): Instant? =
    getString(column)?.takeIf { it.isNotBlank() }?.let {
        LocalDateTime.parse(it.replace(' ', 'T')).toInstant(ZoneOffset.UTC)
    }

private fun Instant.toUtcLocalDateTime(): LocalDateTime = LocalDateTime.ofInstant(this, ZoneOffset.UTC)
