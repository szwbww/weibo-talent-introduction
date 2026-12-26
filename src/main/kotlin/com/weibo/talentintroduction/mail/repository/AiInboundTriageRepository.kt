package com.weibo.talentintroduction.mail.repository

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.mail.service.AiInboundTriageRow
import com.weibo.talentintroduction.mail.service.AiInboundTriageUpsert
import com.weibo.talentintroduction.mail.service.AiQualificationVerdict
import com.weibo.talentintroduction.mail.service.AiTriageChangesSnapshot
import com.weibo.talentintroduction.mail.service.ConversationAiTriageSummary
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

@Repository
class AiInboundTriageRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    private val mapper: ObjectMapper
) {
    fun upsert(input: AiInboundTriageUpsert): AiInboundTriageRow {
        val now = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)
        val gapsJson = mapper.writeValueAsString(input.unconfirmedGaps)
        val changesJson = mapper.writeValueAsString(input.changes)
        val params = MapSqlParameterSource()
            .addValue("contactId", input.expertContactId)
            .addValue("processingId", input.inboundProcessingId)
            .addValue("source", input.source)
            .addValue("verdict", input.qualificationVerdict.name)
            .addValue("summary", input.qualificationSummary)
            .addValue("evidence", input.profileEvidenceText)
            .addValue("intentSummary", input.inboundIntentSummary)
            .addValue("gapsJson", gapsJson)
            .addValue("translation", input.replyChineseTranslation)
            .addValue("strategyNote", input.replyStrategyNote)
            .addValue("changesJson", changesJson)
            .addValue("draftId", input.draftId)
            .addValue("draftVersion", input.draftVersion)
            .addValue("createdBy", input.createdBy)
            .addValue("now", now)
        jdbc.update(UPSERT_SQL, params)
        return findByContactAndProcessing(input.expertContactId, input.inboundProcessingId)
            ?: error("AI triage record missing immediately after upsert: contact=${input.expertContactId}, processing=${input.inboundProcessingId}")
    }

    fun findByContactAndProcessing(contactId: Long, processingId: Long): AiInboundTriageRow? =
        jdbc.query(
            SELECT_BY_PAIR_SQL,
            MapSqlParameterSource()
                .addValue("contactId", contactId)
                .addValue("processingId", processingId),
            rowMapper
        ).firstOrNull()

    fun findLatestByContact(contactId: Long): AiInboundTriageRow? =
        jdbc.query(
            SELECT_LATEST_BY_CONTACT_SQL,
            MapSqlParameterSource("contactId", contactId),
            rowMapper
        ).firstOrNull()

    fun readProgressStatus(username: String, contactId: Long): com.weibo.talentintroduction.mail.service.MailboxProgressStatus {
        val raw = jdbc.queryForList(
            "SELECT progress_status FROM expert_follow WHERE username = :username AND expert_contact_id = :contactId",
            MapSqlParameterSource()
                .addValue("username", username)
                .addValue("contactId", contactId),
            String::class.java
        ).firstOrNull() ?: return com.weibo.talentintroduction.mail.service.MailboxProgressStatus.NONE
        return runCatching { com.weibo.talentintroduction.mail.service.MailboxProgressStatus.valueOf(raw) }
            .getOrDefault(com.weibo.talentintroduction.mail.service.MailboxProgressStatus.NONE)
    }

    fun findTriagedProcessingIds(processingIds: Collection<Long>): Set<Long> {
        val ids = processingIds.distinct()
        if (ids.isEmpty()) return emptySet()
        return jdbc.queryForList(
            "SELECT inbound_processing_id FROM ai_inbound_triage_record WHERE inbound_processing_id IN (:ids)",
            MapSqlParameterSource("ids", ids),
            Long::class.java
        ).toSet()
    }

    fun summariesByProcessingIds(contactToProcessing: Map<Long, Long>): Map<Long, ConversationAiTriageSummary> {
        if (contactToProcessing.isEmpty()) return emptyMap()
        val processingIds = contactToProcessing.values.distinct()
        val rows = jdbc.query(
            "SELECT * FROM ai_inbound_triage_record WHERE inbound_processing_id IN (:ids)",
            MapSqlParameterSource("ids", processingIds),
            rowMapper
        )
        val byPair = rows.associateBy { it.expertContactId to it.inboundProcessingId }
        val out = LinkedHashMap<Long, ConversationAiTriageSummary>()
        for ((contactId, pid) in contactToProcessing) {
            val row = byPair[contactId to pid] ?: continue
            out[contactId] = ConversationAiTriageSummary(
                processingId = row.inboundProcessingId,
                qualificationVerdict = row.qualificationVerdict.name,
                qualificationSummary = row.qualificationSummary,
                hasDraft = row.changes.draftAction == "CREATED" || row.changes.draftAction == "UPDATED",
                addedTags = row.changes.addedTags,
                hasUnconfirmedGaps = row.unconfirmedGaps.isNotEmpty(),
                updatedAt = row.updatedAt.format(ISO)
            )
        }
        return out
    }

    private val rowMapper = RowMapper<AiInboundTriageRow> { rs, _ ->
        val gapsRaw = rs.getString("unconfirmed_gaps_json")
        val gaps = if (gapsRaw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { mapper.readValue(gapsRaw, STRING_LIST_TYPE) }.getOrDefault(emptyList())
        }
        val changesRaw = rs.getString("changes_json")
        val changes = if (changesRaw.isNullOrBlank()) {
            AiTriageChangesSnapshot()
        } else {
            runCatching { mapper.readValue(changesRaw, AiTriageChangesSnapshot::class.java) }
                .getOrDefault(AiTriageChangesSnapshot())
        }
        val verdictRaw = rs.getString("qualification_verdict")
        val verdict = runCatching { AiQualificationVerdict.valueOf(verdictRaw) }
            .getOrDefault(AiQualificationVerdict.PENDING_VERIFICATION)
        val draftIdObj = rs.getObject("draft_id") as? Number
        val draftVerObj = rs.getObject("draft_version") as? Number
        AiInboundTriageRow(
            id = rs.getLong("id"),
            expertContactId = rs.getLong("expert_contact_id"),
            inboundProcessingId = rs.getLong("inbound_processing_id"),
            source = rs.getString("source"),
            qualificationVerdict = verdict,
            qualificationSummary = rs.getString("qualification_summary"),
            profileEvidenceText = rs.getString("profile_evidence_text"),
            inboundIntentSummary = rs.getString("inbound_intent_summary"),
            unconfirmedGaps = gaps,
            replyChineseTranslation = rs.getString("reply_chinese_translation"),
            replyStrategyNote = rs.getString("reply_strategy_note"),
            changes = changes,
            draftId = draftIdObj?.toLong(),
            draftVersion = draftVerObj?.toLong(),
            createdBy = rs.getString("created_by"),
            createdAt = rs.getTimestamp("created_at").toLocalDateTime(),
            updatedAt = rs.getTimestamp("updated_at").toLocalDateTime()
        )
    }

    companion object {
        private val BEIJING = ZoneId.of("Asia/Shanghai")
        private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME
        private val STRING_LIST_TYPE = object : TypeReference<List<String>>() {}

        private val SELECT_BY_PAIR_SQL = """
            SELECT * FROM ai_inbound_triage_record
             WHERE expert_contact_id = :contactId AND inbound_processing_id = :processingId
        """.trimIndent()

        private val SELECT_LATEST_BY_CONTACT_SQL = """
            SELECT * FROM ai_inbound_triage_record
             WHERE expert_contact_id = :contactId
             ORDER BY updated_at DESC, id DESC
             LIMIT 1
        """.trimIndent()

        private val UPSERT_SQL = """
            INSERT INTO ai_inbound_triage_record (
                expert_contact_id, inbound_processing_id, source,
                qualification_verdict, qualification_summary, profile_evidence_text,
                inbound_intent_summary, unconfirmed_gaps_json,
                reply_chinese_translation, reply_strategy_note,
                changes_json, draft_id, draft_version,
                created_by, created_at, updated_at
            ) VALUES (
                :contactId, :processingId, :source,
                :verdict, :summary, :evidence,
                :intentSummary, :gapsJson,
                :translation, :strategyNote,
                :changesJson, :draftId, :draftVersion,
                :createdBy, :now, :now
            )
            ON DUPLICATE KEY UPDATE
                source = VALUES(source),
                qualification_verdict = VALUES(qualification_verdict),
                qualification_summary = VALUES(qualification_summary),
                profile_evidence_text = VALUES(profile_evidence_text),
                inbound_intent_summary = VALUES(inbound_intent_summary),
                unconfirmed_gaps_json = VALUES(unconfirmed_gaps_json),
                reply_chinese_translation = VALUES(reply_chinese_translation),
                reply_strategy_note = VALUES(reply_strategy_note),
                changes_json = VALUES(changes_json),
                draft_id = VALUES(draft_id),
                draft_version = VALUES(draft_version),
                created_by = VALUES(created_by),
                updated_at = VALUES(updated_at)
        """.trimIndent()
    }
}
