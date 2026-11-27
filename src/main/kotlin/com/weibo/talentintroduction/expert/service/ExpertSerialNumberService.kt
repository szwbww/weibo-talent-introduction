package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.audit.domain.OperatorActionType
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.expert.domain.InitialInvitedSerialBackfillCatalog
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

class SerialInvalidRequestException(message: String) : IllegalArgumentException(message)

class SerialConflictException(message: String) : IllegalStateException(message)

data class ExpertSerialRecord(
    val expertKey: String,
    val serialCode: String,
    val continentPrefix: String?,
    val seqNum: Int?,
    val assignSource: String,
    val updatedBy: String,
    val updatedAt: LocalDateTime
)

data class ExpertSerialUpdateResult(
    val expertKey: String,
    val serialCode: String?,
    val continentPrefix: String?,
    val seqNum: Int?,
    val cleared: Boolean
)

data class InitialSerialBackfillResult(
    val totalCatalog: Int,
    val matchedContacts: Int,
    val insertedSerials: Int,
    val updatedSourceCountries: Int
)

/**
 * 专家序号（`expert_serial_number` / `expert_serial_sequence`）持久化与发号服务。
 *
 * - 不在状态推进时自动后台发号；
 * - 允许手动编辑或清空：任意文件名安全字符串（1..32 字符）只要不与其它专家重复即可保存；
 * - 导出自动补全时按大洲行锁取号并跳过已被手动占用的序号。
 */
@Service
class ExpertSerialNumberService(
    private val jdbcTemplate: NamedParameterJdbcTemplate,
    private val transactionTemplate: TransactionTemplate,
    private val expertContactRepository: ExpertContactRepository,
    private val operatorActionLogService: OperatorActionLogService
) {
    fun findByExpertKeys(rawIds: Collection<String>): Map<String, String> {
        val cleaned = rawIds.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        if (cleaned.isEmpty()) return emptyMap()
        val normalizedToRaw = cleaned.groupBy { ExpertIdNormalizer.normalize(it) }
        val keys = normalizedToRaw.keys.toList()
        val byNormalized = linkedMapOf<String, String>()
        keys.chunked(QUERY_BATCH_SIZE).forEach { batch ->
            val rows = jdbcTemplate.query(
                "SELECT expert_key, serial_code FROM expert_serial_number WHERE expert_key IN (:keys)",
                MapSqlParameterSource("keys", batch)
            ) { rs, _ -> rs.getString("expert_key") to rs.getString("serial_code") }
            rows.forEach { (key, code) -> byNormalized[key] = code }
        }
        if (byNormalized.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        byNormalized.forEach { (normalizedKey, code) ->
            result[normalizedKey] = code
            normalizedToRaw[normalizedKey].orEmpty().forEach { original ->
                result[original] = code
            }
        }
        return result
    }

    fun findBySerialCode(rawCode: String): ExpertSerialRecord? {
        val code = rawCode.trim().uppercase(Locale.ROOT)
        if (code.isEmpty()) return null
        return jdbcTemplate.query(
            """
            SELECT expert_key, serial_code, continent_prefix, seq_num, assign_source, updated_by, updated_at
              FROM expert_serial_number
             WHERE serial_code = :serialCode
            """.trimIndent(),
            MapSqlParameterSource("serialCode", code),
            RECORD_ROW_MAPPER
        ).firstOrNull()
    }

    fun saveManualSerial(expertId: String, rawSerialCode: String?, username: String): ExpertSerialUpdateResult {
        val actor = username.trim().takeIf { it.isNotEmpty() }
            ?: throw SerialInvalidRequestException("缺少操作人")
        val rawId = expertId.trim()
        if (rawId.isEmpty()) {
            throw SerialInvalidRequestException("缺少专家标识")
        }
        val expertKey = ExpertIdNormalizer.normalize(rawId)
        val lookupKeys = listOf(rawId, expertKey).distinct()
        val contacts = expertContactRepository.findByOrcidIdIn(lookupKeys)
        val representativeContact = contacts.maxByOrNull { it.updatedAt ?: LocalDateTime.MIN }
        val now = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)

        val trimmedSerial = rawSerialCode?.trim().orEmpty()
        if (trimmedSerial.isEmpty()) {
            return transactionTemplate.execute {
                val existing = lockExistingByExpertKey(expertKey)
                if (existing != null) {
                    jdbcTemplate.update(
                        "DELETE FROM expert_serial_number WHERE expert_key = :expertKey",
                        MapSqlParameterSource("expertKey", expertKey)
                    )
                    operatorActionLogService.record(
                        targetType = "EXPERT_SERIAL_NUMBER",
                        targetId = representativeContact?.id ?: 0L,
                        actionType = OperatorActionType.EDIT_EXPERT_SERIAL_NUMBER,
                        expertContactId = representativeContact?.id,
                        before = mapOf("expertKey" to expertKey, "serialCode" to existing.serialCode),
                        after = mapOf("expertKey" to expertKey, "serialCode" to null),
                        operatorName = actor
                    )
                }
                ExpertSerialUpdateResult(
                    expertKey = expertKey,
                    serialCode = null,
                    continentPrefix = null,
                    seqNum = null,
                    cleared = true
                )
            } ?: error("事务执行失败")
        }

        val normalizedCode = validateAndNormalizeSerialCode(trimmedSerial)
        val parsed = parseContinentAndSeq(normalizedCode)

        return transactionTemplate.execute {
            val existing = lockExistingByExpertKey(expertKey)
            if (existing == null) {
                val isEligible = contacts.any {
                    it.currentIndexLevel == "APPLICATION" && it.operatorStatus == "INVITED"
                }
                if (!isEligible) {
                    throw SerialInvalidRequestException("当前仅针对「有效 · 已邀约」状态的专家设置序号")
                }
            }

            val holder = jdbcTemplate.query(
                "SELECT expert_key FROM expert_serial_number WHERE serial_code = :serialCode FOR UPDATE",
                MapSqlParameterSource("serialCode", normalizedCode)
            ) { rs, _ -> rs.getString("expert_key") }.firstOrNull()
            if (holder != null && holder != expertKey) {
                throw SerialConflictException("序号 $normalizedCode 已被其他专家占用（$holder）")
            }

            val params = MapSqlParameterSource()
                .addValue("expertKey", expertKey)
                .addValue("serialCode", normalizedCode)
                .addValue("continentPrefix", parsed?.first?.toString())
                .addValue("seqNum", parsed?.second)
                .addValue("assignSource", "MANUAL")
                .addValue("updatedBy", actor)
                .addValue("updatedAt", now)

            try {
                if (existing == null) {
                    jdbcTemplate.update(
                        """
                        INSERT INTO expert_serial_number (
                            expert_key, serial_code, continent_prefix, seq_num, assign_source, updated_by, updated_at
                        ) VALUES (
                            :expertKey, :serialCode, :continentPrefix, :seqNum, :assignSource, :updatedBy, :updatedAt
                        )
                        """.trimIndent(),
                        params
                    )
                } else {
                    jdbcTemplate.update(
                        """
                        UPDATE expert_serial_number
                           SET serial_code = :serialCode,
                               continent_prefix = :continentPrefix,
                               seq_num = :seqNum,
                               assign_source = :assignSource,
                               updated_by = :updatedBy,
                               updated_at = :updatedAt
                         WHERE expert_key = :expertKey
                        """.trimIndent(),
                        params
                    )
                }
            } catch (ex: DuplicateKeyException) {
                throw SerialConflictException("序号 $normalizedCode 已被其他专家占用")
            }

            if (existing?.serialCode != normalizedCode) {
                operatorActionLogService.record(
                    targetType = "EXPERT_SERIAL_NUMBER",
                    targetId = representativeContact?.id ?: 0L,
                    actionType = OperatorActionType.EDIT_EXPERT_SERIAL_NUMBER,
                    expertContactId = representativeContact?.id,
                    before = mapOf("expertKey" to expertKey, "serialCode" to existing?.serialCode),
                    after = mapOf("expertKey" to expertKey, "serialCode" to normalizedCode),
                    operatorName = actor
                )
            }

            ExpertSerialUpdateResult(
                expertKey = expertKey,
                serialCode = normalizedCode,
                continentPrefix = parsed?.first?.toString(),
                seqNum = parsed?.second,
                cleared = false
            )
        } ?: error("事务执行失败")
    }

    /**
     * 在外层事务中为有效已邀约专家补全序号：锁定对应大洲发号器，跳过所有已被手动占用的序号。
     */
    fun allocateAutoSerialInTx(
        expertKey: String,
        prefix: Char,
        username: String,
        now: LocalDateTime = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)
    ): String {
        val normalizedKey = ExpertIdNormalizer.normalize(expertKey)
        val existing = lockExistingByExpertKey(normalizedKey)
        if (existing != null) {
            return existing.serialCode
        }
        require(prefix in ALLOWED_PREFIXES) { "不支持的大洲前缀: $prefix" }
        val prefixStr = prefix.toString()

        var nextSeq = jdbcTemplate.query(
            "SELECT next_seq FROM expert_serial_sequence WHERE continent_prefix = :prefix FOR UPDATE",
            MapSqlParameterSource("prefix", prefixStr)
        ) { rs, _ -> rs.getInt("next_seq") }.firstOrNull()

        if (nextSeq == null) {
            try {
                jdbcTemplate.update(
                    "INSERT INTO expert_serial_sequence (continent_prefix, next_seq, updated_at) VALUES (:prefix, 2000, :now)",
                    MapSqlParameterSource().addValue("prefix", prefixStr).addValue("now", now)
                )
            } catch (_: DuplicateKeyException) {
                // Concurrent init; re-lock below.
            }
            nextSeq = jdbcTemplate.query(
                "SELECT next_seq FROM expert_serial_sequence WHERE continent_prefix = :prefix FOR UPDATE",
                MapSqlParameterSource("prefix", prefixStr)
            ) { rs, _ -> rs.getInt("next_seq") }.firstOrNull() ?: START_SEQ
        }

        var candidateSeq = maxOf(START_SEQ, nextSeq)
        while (serialCodeExists("$prefixStr$candidateSeq")) {
            candidateSeq += 1
        }
        val serialCode = "$prefixStr$candidateSeq"

        jdbcTemplate.update(
            """
            INSERT INTO expert_serial_number (
                expert_key, serial_code, continent_prefix, seq_num, assign_source, updated_by, updated_at
            ) VALUES (
                :expertKey, :serialCode, :continentPrefix, :seqNum, 'EXPORT_AUTO', :updatedBy, :updatedAt
            )
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("expertKey", normalizedKey)
                .addValue("serialCode", serialCode)
                .addValue("continentPrefix", prefixStr)
                .addValue("seqNum", candidateSeq)
                .addValue("updatedBy", username.trim().ifEmpty { "system" })
                .addValue("updatedAt", now)
        )

        jdbcTemplate.update(
            "UPDATE expert_serial_sequence SET next_seq = :nextSeq, updated_at = :now WHERE continent_prefix = :prefix",
            MapSqlParameterSource()
                .addValue("nextSeq", candidateSeq + 1)
                .addValue("now", now)
                .addValue("prefix", prefixStr)
        )

        return serialCode
    }

    fun backfillInitial44(username: String): InitialSerialBackfillResult {
        val actor = username.trim().takeIf { it.isNotEmpty() }
            ?: throw SerialInvalidRequestException("缺少操作人")
        val now = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)

        return transactionTemplate.execute {
            var matchedContacts = 0
            var insertedSerials = 0
            var updatedSourceCountries = 0

            InitialInvitedSerialBackfillCatalog.ENTRIES.forEach { entry ->
                val existsInContacts = (jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM expert_contact WHERE UPPER(TRIM(orcid_id)) = UPPER(:expertKey)",
                    MapSqlParameterSource("expertKey", entry.expertKey),
                    Long::class.java
                ) ?: 0L) > 0L
                if (!existsInContacts) return@forEach

                matchedContacts += 1
                val hasExpertRow = lockExistingByExpertKey(entry.expertKey) != null
                if (!hasExpertRow && !serialCodeExists(entry.serialCode)) {
                    jdbcTemplate.update(
                        """
                        INSERT INTO expert_serial_number (
                            expert_key, serial_code, continent_prefix, seq_num, assign_source, updated_by, updated_at
                        ) VALUES (
                            :expertKey, :serialCode, :continentPrefix, :seqNum, 'BACKFILL', :updatedBy, :updatedAt
                        )
                        """.trimIndent(),
                        MapSqlParameterSource()
                            .addValue("expertKey", entry.expertKey)
                            .addValue("serialCode", entry.serialCode)
                            .addValue("continentPrefix", entry.continentPrefix.toString())
                            .addValue("seqNum", entry.seqNum)
                            .addValue("updatedBy", actor)
                            .addValue("updatedAt", now)
                    )
                    insertedSerials += 1
                }

                val existingProfileSource = jdbcTemplate.query(
                    "SELECT source_country FROM expert_manual_profile WHERE expert_key = :expertKey FOR UPDATE",
                    MapSqlParameterSource("expertKey", entry.expertKey)
                ) { rs, _ -> rs.getString("source_country") }

                if (existingProfileSource.isEmpty()) {
                    jdbcTemplate.update(
                        """
                        INSERT INTO expert_manual_profile (
                            expert_key, source_country, company_match_status, version, updated_by, updated_at
                        ) VALUES (
                            :expertKey, :sourceCountry, 'NOT_MATCHED', 1, :updatedBy, :updatedAt
                        )
                        """.trimIndent(),
                        MapSqlParameterSource()
                            .addValue("expertKey", entry.expertKey)
                            .addValue("sourceCountry", entry.sourceCountry)
                            .addValue("updatedBy", actor)
                            .addValue("updatedAt", now)
                    )
                    updatedSourceCountries += 1
                } else if (existingProfileSource.first().isNullOrBlank()) {
                    jdbcTemplate.update(
                        """
                        UPDATE expert_manual_profile
                           SET source_country = :sourceCountry,
                               version = version + 1,
                               updated_by = :updatedBy,
                               updated_at = :updatedAt
                         WHERE expert_key = :expertKey
                        """.trimIndent(),
                        MapSqlParameterSource()
                            .addValue("expertKey", entry.expertKey)
                            .addValue("sourceCountry", entry.sourceCountry)
                            .addValue("updatedBy", actor)
                            .addValue("updatedAt", now)
                    )
                    updatedSourceCountries += 1
                }
            }

            jdbcTemplate.update(
                """
                UPDATE expert_serial_sequence s
                JOIN (
                    SELECT continent_prefix, MAX(seq_num) + 1 AS target_next
                    FROM expert_serial_number
                    WHERE continent_prefix IS NOT NULL AND seq_num IS NOT NULL
                    GROUP BY continent_prefix
                ) m ON m.continent_prefix = s.continent_prefix
                SET s.next_seq = GREATEST(s.next_seq, m.target_next),
                    s.updated_at = :now
                """.trimIndent(),
                MapSqlParameterSource("now", now)
            )

            InitialSerialBackfillResult(
                totalCatalog = InitialInvitedSerialBackfillCatalog.ENTRIES.size,
                matchedContacts = matchedContacts,
                insertedSerials = insertedSerials,
                updatedSourceCountries = updatedSourceCountries
            )
        } ?: error("事务执行失败")
    }

    private fun lockExistingByExpertKey(expertKey: String): ExpertSerialRecord? =
        jdbcTemplate.query(
            """
            SELECT expert_key, serial_code, continent_prefix, seq_num, assign_source, updated_by, updated_at
              FROM expert_serial_number
             WHERE expert_key = :expertKey
               FOR UPDATE
            """.trimIndent(),
            MapSqlParameterSource("expertKey", expertKey),
            RECORD_ROW_MAPPER
        ).firstOrNull()

    private fun serialCodeExists(serialCode: String): Boolean =
        (jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM expert_serial_number WHERE serial_code = :serialCode",
            MapSqlParameterSource("serialCode", serialCode),
            Long::class.java
        ) ?: 0L) > 0L

    companion object {
        const val START_SEQ = 2000
        const val MAX_SERIAL_CODE_LENGTH = 32
        private const val QUERY_BATCH_SIZE = 500
        private val ALLOWED_PREFIXES = setOf('A', 'E', 'N', 'S', 'F', 'O')
        private val SERIAL_CODE_PARTS_PATTERN = Regex("^([AENSFO])(\\d{4,9})$")
        private val FORBIDDEN_FILENAME_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        private val BEIJING = ZoneId.of("Asia/Shanghai")

        private val RECORD_ROW_MAPPER = RowMapper { rs, _ ->
            val seqObj = rs.getObject("seq_num")
            ExpertSerialRecord(
                expertKey = rs.getString("expert_key"),
                serialCode = rs.getString("serial_code"),
                continentPrefix = rs.getString("continent_prefix"),
                seqNum = (seqObj as? Number)?.toInt(),
                assignSource = rs.getString("assign_source"),
                updatedBy = rs.getString("updated_by"),
                updatedAt = rs.getTimestamp("updated_at").toLocalDateTime()
            )
        }

        fun validateAndNormalizeSerialCode(raw: String): String {
            val normalized = raw.trim().uppercase(Locale.ROOT)
            if (normalized.isEmpty()) {
                throw SerialInvalidRequestException("序号不能为空")
            }
            if (normalized.codePointCount(0, normalized.length) > MAX_SERIAL_CODE_LENGTH) {
                throw SerialInvalidRequestException("序号最多 $MAX_SERIAL_CODE_LENGTH 个字符")
            }
            if (normalized.any { it.isWhitespace() || Character.isISOControl(it) || it in FORBIDDEN_FILENAME_CHARS }) {
                throw SerialInvalidRequestException("序号不能包含空格、控制字符或文件名非法字符（/ \\ : * ? \" < > |）")
            }
            if (normalized == "." || normalized == ".." || normalized.endsWith(".")) {
                throw SerialInvalidRequestException("序号不能为 . / .. 或以点结尾")
            }
            return normalized
        }

        fun parseContinentAndSeq(serialCode: String): Pair<Char, Int>? {
            val match = SERIAL_CODE_PARTS_PATTERN.matchEntire(serialCode) ?: return null
            val prefix = match.groupValues[1].first()
            val seq = match.groupValues[2].toIntOrNull() ?: return null
            return prefix to seq
        }
    }
}
