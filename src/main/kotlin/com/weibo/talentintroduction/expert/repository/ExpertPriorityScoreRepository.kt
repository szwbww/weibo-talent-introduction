package com.weibo.talentintroduction.expert.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.weibo.talentintroduction.expert.domain.ExpertPriorityManualOverrides
import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreDetail
import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreSummary
import com.weibo.talentintroduction.expert.domain.MatchedEnterpriseItem
import com.weibo.talentintroduction.expert.domain.ScoreDimensionDetail
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class ExpertPriorityScoreStoredRow(
    val expertKey: String,
    val contactId: Long?,
    val summary: ExpertPriorityScoreSummary,
    val breakdown: List<ScoreDimensionDetail>,
    val manualOverrides: ExpertPriorityManualOverrides?,
    val updatedBy: String,
    val updatedAt: LocalDateTime
)

@Repository
class ExpertPriorityScoreRepository(
    private val jdbcTemplate: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper
) {
    private val log = LoggerFactory.getLogger(ExpertPriorityScoreRepository::class.java)

    fun upsert(
        expertKey: String,
        contactId: Long?,
        summary: ExpertPriorityScoreSummary,
        breakdown: List<ScoreDimensionDetail>,
        manualOverrides: ExpertPriorityManualOverrides?,
        preserveExistingOverridesWhenNull: Boolean,
        updatedBy: String,
        now: LocalDateTime
    ) {
        val normalizedKey = ExpertIdNormalizer.normalize(expertKey)
        val matchedJson = objectMapper.writeValueAsString(summary.matchedEnterprises)
        val breakdownJson = objectMapper.writeValueAsString(
            StoredBreakdownEnvelope(
                dimensions = breakdown,
                capReasons = summary.capReasons
            )
        )
        val overridesJson = manualOverrides?.takeIf { it.hasAnyOverride() }?.let {
            objectMapper.writeValueAsString(it)
        }
        val sql = if (preserveExistingOverridesWhenNull) {
            UPSERT_PRESERVE_OVERRIDES_SQL
        } else {
            UPSERT_REPLACE_OVERRIDES_SQL
        }
        jdbcTemplate.update(
            sql,
            MapSqlParameterSource()
                .addValue("expertKey", normalizedKey)
                .addValue("contactId", contactId)
                .addValue("totalScore", summary.totalScore)
                .addValue("rawScore", summary.rawScore)
                .addValue("grade", summary.grade)
                .addValue("priorityGroup", summary.priorityGroup)
                .addValue("isOverseasChinese", if (summary.isOverseasChinese) 1 else 0)
                .addValue("anchorScore", summary.anchorScore)
                .addValue("fulltimeScore", summary.fulltimeScore)
                .addValue("chinaScore", summary.chinaScore)
                .addValue("hightechScore", summary.hightechScore)
                .addValue("researchScore", summary.researchScore)
                .addValue("enterpriseScore", summary.enterpriseScore)
                .addValue("matchedEnterprisesJson", matchedJson)
                .addValue("breakdownJson", breakdownJson)
                .addValue("manualOverridesJson", overridesJson)
                .addValue("ruleVersion", summary.ruleVersion)
                .addValue("scoreSource", summary.scoreSource)
                .addValue("computedAt", Timestamp.valueOf(now))
                .addValue("updatedBy", updatedBy.take(64))
                .addValue("updatedAt", Timestamp.valueOf(now))
        )
    }

    fun findByExpertKey(expertKey: String): ExpertPriorityScoreStoredRow? {
        val normalized = ExpertIdNormalizer.normalize(expertKey)
        return jdbcTemplate.query(
            "$BASE_SELECT WHERE expert_key = :expertKey LIMIT 1",
            MapSqlParameterSource("expertKey", normalized),
            rowMapper
        ).firstOrNull()
    }

    fun findByContactId(contactId: Long): ExpertPriorityScoreStoredRow? {
        if (contactId <= 0) return null
        return jdbcTemplate.query(
            "$BASE_SELECT WHERE expert_contact_id = :contactId ORDER BY updated_at DESC, id DESC LIMIT 1",
            MapSqlParameterSource("contactId", contactId),
            rowMapper
        ).firstOrNull()
    }

    fun findSummariesByExpertKeys(keys: Collection<String>): Map<String, ExpertPriorityScoreSummary> {
        val normalized = keys.map { it.trim() }.filter { it.isNotEmpty() }.map { ExpertIdNormalizer.normalize(it) }.distinct()
        if (normalized.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, ExpertPriorityScoreSummary>()
        normalized.chunked(BATCH_SIZE).forEach { chunk ->
            jdbcTemplate.query(
                "$BASE_SELECT WHERE expert_key IN (:keys)",
                MapSqlParameterSource("keys", chunk),
                rowMapper
            ).forEach { row ->
                result[ExpertIdNormalizer.normalize(row.expertKey)] = row.summary
            }
        }
        return result
    }

    fun findSummariesByContactIds(contactIds: Collection<Long>): Map<Long, ExpertPriorityScoreSummary> {
        val ids = contactIds.filter { it > 0L }.distinct()
        if (ids.isEmpty()) return emptyMap()
        val result = mutableMapOf<Long, ExpertPriorityScoreSummary>()
        ids.chunked(BATCH_SIZE).forEach { chunk ->
            jdbcTemplate.query(
                "$BASE_SELECT WHERE expert_contact_id IN (:ids) ORDER BY total_score DESC, id DESC",
                MapSqlParameterSource("ids", chunk),
                rowMapper
            ).forEach { row ->
                val cid = row.contactId ?: return@forEach
                result.putIfAbsent(cid, row.summary)
            }
        }
        return result
    }

    fun findExpertKeysByGrade(grade: String): List<String> {
        val normalized = grade.trim().uppercase()
        if (normalized.isEmpty()) return emptyList()
        return jdbcTemplate.queryForList(
            "SELECT expert_key FROM expert_priority_score WHERE grade = :grade ORDER BY total_score DESC, is_overseas_chinese DESC, anchor_score DESC, expert_key ASC",
            MapSqlParameterSource("grade", normalized),
            String::class.java
        )
    }

    fun findOrderedScoreEntries(grade: String? = null): List<Pair<String, ExpertPriorityScoreSummary>> {
        val normalizedGrade = grade?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val sql = if (normalizedGrade != null) {
            "$BASE_SELECT WHERE grade = :grade ORDER BY total_score DESC, is_overseas_chinese DESC, anchor_score DESC, research_score DESC, expert_key ASC"
        } else {
            "$BASE_SELECT ORDER BY total_score DESC, is_overseas_chinese DESC, anchor_score DESC, research_score DESC, expert_key ASC"
        }
        val params = if (normalizedGrade != null) MapSqlParameterSource("grade", normalizedGrade) else MapSqlParameterSource()
        return jdbcTemplate.query(sql, params, rowMapper).map {
            ExpertIdNormalizer.normalize(it.expertKey) to it.summary
        }
    }

    fun findAllScoredKeys(): List<Pair<String, Long?>> =
        jdbcTemplate.query(
            "SELECT expert_key, expert_contact_id FROM expert_priority_score ORDER BY id ASC",
            MapSqlParameterSource()
        ) { rs, _ ->
            val cid = rs.getLong("expert_contact_id").takeUnless { rs.wasNull() }
            rs.getString("expert_key") to cid
        }

    fun existsByExpertKey(expertKey: String): Boolean {
        val normalized = ExpertIdNormalizer.normalize(expertKey)
        val count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM expert_priority_score WHERE expert_key = :expertKey",
            MapSqlParameterSource("expertKey", normalized),
            Long::class.java
        ) ?: 0L
        return count > 0L
    }

    fun toDetail(row: ExpertPriorityScoreStoredRow, inferredResearchAbility: String? = null): ExpertPriorityScoreDetail =
        ExpertPriorityScoreDetail(
            expertKey = row.expertKey,
            contactId = row.contactId,
            summary = row.summary,
            breakdown = row.breakdown,
            manualOverrides = row.manualOverrides,
            inferredResearchAbility = inferredResearchAbility,
            updatedBy = row.updatedBy,
            updatedAt = row.updatedAt.format(ISO)
        )

    private val rowMapper = RowMapper { rs, _ ->
        val matched = parseMatchedEnterprises(rs.getString("matched_enterprises_json"))
        val envelope = parseBreakdown(rs.getString("breakdown_json"))
        val overrides = parseOverrides(rs.getString("manual_overrides_json"))
        val computedAt = rs.getTimestamp("computed_at").toLocalDateTime()
        val updatedAt = rs.getTimestamp("updated_at").toLocalDateTime()
        val total = rs.getInt("total_score")
        val raw = rs.getInt("raw_score")
        val summary = ExpertPriorityScoreSummary(
            totalScore = total,
            rawScore = raw,
            grade = rs.getString("grade"),
            priorityGroup = rs.getString("priority_group"),
            isOverseasChinese = rs.getInt("is_overseas_chinese") == 1,
            anchorScore = rs.getInt("anchor_score"),
            fulltimeScore = rs.getInt("fulltime_score"),
            chinaScore = rs.getInt("china_score"),
            hightechScore = rs.getInt("hightech_score"),
            researchScore = rs.getInt("research_score"),
            enterpriseScore = rs.getInt("enterprise_score"),
            matchedEnterprises = matched,
            capped = envelope.capReasons.isNotEmpty() || total < raw,
            capReasons = envelope.capReasons,
            ruleVersion = rs.getString("rule_version"),
            scoreSource = rs.getString("score_source"),
            computedAt = computedAt.format(ISO)
        )
        val cid = rs.getLong("expert_contact_id").takeUnless { rs.wasNull() }
        ExpertPriorityScoreStoredRow(
            expertKey = rs.getString("expert_key"),
            contactId = cid,
            summary = summary,
            breakdown = envelope.dimensions,
            manualOverrides = overrides,
            updatedBy = rs.getString("updated_by"),
            updatedAt = updatedAt
        )
    }

    private fun parseMatchedEnterprises(json: String?): List<MatchedEnterpriseItem> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching { objectMapper.readValue<List<MatchedEnterpriseItem>>(json) }
            .onFailure { log.warn("Failed to parse matched_enterprises_json", it) }
            .getOrDefault(emptyList())
    }

    private fun parseBreakdown(json: String?): StoredBreakdownEnvelope {
        if (json.isNullOrBlank()) return StoredBreakdownEnvelope()
        return runCatching {
            val trimmed = json.trim()
            if (trimmed.startsWith("[")) {
                StoredBreakdownEnvelope(dimensions = objectMapper.readValue(trimmed))
            } else {
                objectMapper.readValue<StoredBreakdownEnvelope>(trimmed)
            }
        }.onFailure { log.warn("Failed to parse breakdown_json", it) }
            .getOrDefault(StoredBreakdownEnvelope())
    }

    private fun parseOverrides(json: String?): ExpertPriorityManualOverrides? {
        if (json.isNullOrBlank()) return null
        return runCatching { objectMapper.readValue<ExpertPriorityManualOverrides>(json) }
            .onFailure { log.warn("Failed to parse manual_overrides_json", it) }
            .getOrNull()
    }

    private data class StoredBreakdownEnvelope(
        val dimensions: List<ScoreDimensionDetail> = emptyList(),
        val capReasons: List<String> = emptyList()
    )

    companion object {
        private const val BATCH_SIZE = 500
        private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME

        private const val BASE_SELECT = """
            SELECT expert_key, expert_contact_id, total_score, raw_score, grade, priority_group,
                   is_overseas_chinese, anchor_score, fulltime_score, china_score, hightech_score,
                   research_score, enterprise_score, matched_enterprises_json, breakdown_json,
                   manual_overrides_json, rule_version, score_source, computed_at, updated_by, updated_at
              FROM expert_priority_score
        """

        private const val UPSERT_PRESERVE_OVERRIDES_SQL = """
            INSERT INTO expert_priority_score (
                expert_key, expert_contact_id, total_score, raw_score, grade, priority_group,
                is_overseas_chinese, anchor_score, fulltime_score, china_score, hightech_score,
                research_score, enterprise_score, matched_enterprises_json, breakdown_json,
                manual_overrides_json, rule_version, score_source, computed_at, updated_by, updated_at
            ) VALUES (
                :expertKey, :contactId, :totalScore, :rawScore, :grade, :priorityGroup,
                :isOverseasChinese, :anchorScore, :fulltimeScore, :chinaScore, :hightechScore,
                :researchScore, :enterpriseScore, :matchedEnterprisesJson, :breakdownJson,
                :manualOverridesJson, :ruleVersion, :scoreSource, :computedAt, :updatedBy, :updatedAt
            )
            ON DUPLICATE KEY UPDATE
                expert_contact_id = COALESCE(:contactId, expert_contact_id),
                total_score = :totalScore,
                raw_score = :rawScore,
                grade = :grade,
                priority_group = :priorityGroup,
                is_overseas_chinese = :isOverseasChinese,
                anchor_score = :anchorScore,
                fulltime_score = :fulltimeScore,
                china_score = :chinaScore,
                hightech_score = :hightechScore,
                research_score = :researchScore,
                enterprise_score = :enterpriseScore,
                matched_enterprises_json = :matchedEnterprisesJson,
                breakdown_json = :breakdownJson,
                manual_overrides_json = COALESCE(:manualOverridesJson, manual_overrides_json),
                rule_version = :ruleVersion,
                score_source = :scoreSource,
                computed_at = :computedAt,
                updated_by = :updatedBy,
                updated_at = :updatedAt
        """

        private const val UPSERT_REPLACE_OVERRIDES_SQL = """
            INSERT INTO expert_priority_score (
                expert_key, expert_contact_id, total_score, raw_score, grade, priority_group,
                is_overseas_chinese, anchor_score, fulltime_score, china_score, hightech_score,
                research_score, enterprise_score, matched_enterprises_json, breakdown_json,
                manual_overrides_json, rule_version, score_source, computed_at, updated_by, updated_at
            ) VALUES (
                :expertKey, :contactId, :totalScore, :rawScore, :grade, :priorityGroup,
                :isOverseasChinese, :anchorScore, :fulltimeScore, :chinaScore, :hightechScore,
                :researchScore, :enterpriseScore, :matchedEnterprisesJson, :breakdownJson,
                :manualOverridesJson, :ruleVersion, :scoreSource, :computedAt, :updatedBy, :updatedAt
            )
            ON DUPLICATE KEY UPDATE
                expert_contact_id = COALESCE(:contactId, expert_contact_id),
                total_score = :totalScore,
                raw_score = :rawScore,
                grade = :grade,
                priority_group = :priorityGroup,
                is_overseas_chinese = :isOverseasChinese,
                anchor_score = :anchorScore,
                fulltime_score = :fulltimeScore,
                china_score = :chinaScore,
                hightech_score = :hightechScore,
                research_score = :researchScore,
                enterprise_score = :enterpriseScore,
                matched_enterprises_json = :matchedEnterprisesJson,
                breakdown_json = :breakdownJson,
                manual_overrides_json = :manualOverridesJson,
                rule_version = :ruleVersion,
                score_source = :scoreSource,
                computed_at = :computedAt,
                updated_by = :updatedBy,
                updated_at = :updatedAt
        """
    }
}
