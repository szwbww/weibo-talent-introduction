package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.enterprise.domain.EnterpriseCooperationStatus
import com.weibo.talentintroduction.enterprise.domain.WordCloudItem
import com.weibo.talentintroduction.enterprise.repository.EnterpriseRepository
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertManualProfileDto
import com.weibo.talentintroduction.expert.domain.ExpertPriorityManualOverrides
import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreDetail
import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreDirtyEvent
import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreSummary
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.RecalculateAllScoresResponse
import com.weibo.talentintroduction.expert.domain.WillingEnterpriseOption
import com.weibo.talentintroduction.expert.domain.WillingEnterprisesChangedEvent
import com.weibo.talentintroduction.expert.repository.ExpertPriorityScoreRepository
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.annotation.PreDestroy

@Service
class ExpertPriorityScoreService(
    private val scoreRepository: ExpertPriorityScoreRepository,
    private val expertContactRepository: ExpertContactRepository,
    private val enterpriseRepository: EnterpriseRepository,
    private val expertSearchService: ExpertSearchService,
    private val manualProfileService: ExpertManualProfileService,
    private val jdbcTemplate: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper
) {
    private val log = LoggerFactory.getLogger(ExpertPriorityScoreService::class.java)
    private val enterpriseRefreshScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "expert-priority-enterprise-refresh").apply { isDaemon = true }
    }
    private val pendingRefresh = AtomicReference<ScheduledFuture<*>?>(null)

    @PreDestroy
    fun shutdown() {
        enterpriseRefreshScheduler.shutdownNow()
    }

    fun getDetailByExpertKey(expertKey: String, contactId: Long? = null): ExpertPriorityScoreDetail? {
        val normalized = ExpertIdNormalizer.normalize(expertKey)
        if (normalized.isBlank()) return null
        val existing = scoreRepository.findByExpertKey(normalized)
        if (existing != null) {
            return scoreRepository.toDetail(existing)
        }
        val contact = if (contactId != null && contactId > 0) {
            expertContactRepository.findById(contactId).orElse(null)
        } else {
            findLatestContactByExpertKey(normalized)
        }
        if (contact != null && isFollowUpEligible(contact)) {
            return runCatching {
                recalculateByExpertKey(
                    expertKey = normalized,
                    contactId = contact.id,
                    source = "AUTO",
                    actor = "system",
                    backfillResearchAbility = false
                )
            }.onFailure { log.warn("On-demand score compute failed for {}", normalized, it) }.getOrNull()
        }
        return null
    }

    fun getDetailByContactId(contactId: Long): ExpertPriorityScoreDetail? {
        if (contactId <= 0) return null
        val existing = scoreRepository.findByContactId(contactId)
        if (existing != null) {
            return scoreRepository.toDetail(existing)
        }
        val contact = expertContactRepository.findById(contactId).orElse(null) ?: return null
        if (!isFollowUpEligible(contact) || contact.orcidId.isBlank()) return null
        return runCatching {
            recalculateByExpertKey(
                expertKey = contact.orcidId,
                contactId = contact.id,
                source = "AUTO",
                actor = "system",
                backfillResearchAbility = false
            )
        }.onFailure { log.warn("On-demand score compute failed for contactId={}", contactId, it) }.getOrNull()
    }

    fun recalculateByContactId(
        contactId: Long,
        source: String = "AUTO",
        actor: String = "system",
        backfillResearchAbility: Boolean = false
    ): ExpertPriorityScoreDetail? {
        val contact = expertContactRepository.findById(contactId).orElse(null) ?: return null
        if (contact.orcidId.isBlank() || contact.orcidId.startsWith("EXT-")) return null
        return recalculateByExpertKey(
            expertKey = contact.orcidId,
            contactId = contact.id,
            source = source,
            actor = actor,
            backfillResearchAbility = backfillResearchAbility
        )
    }

    fun recalculateByExpertKey(
        expertKey: String,
        contactId: Long? = null,
        source: String = "AUTO",
        actor: String = "system",
        backfillResearchAbility: Boolean = false,
        preloadedEnterprises: List<WillingEnterpriseSnapshot>? = null,
        preloadedContact: ExpertContact? = null,
        preloadedProfile: ExpertProfile? = null,
        preloadedManual: ExpertManualProfileDto? = null,
        preloadedInbounds: List<String>? = null
    ): ExpertPriorityScoreDetail {
        val normalizedKey = ExpertIdNormalizer.normalize(expertKey)
        val contact = preloadedContact
            ?: (if (contactId != null && contactId > 0) expertContactRepository.findById(contactId).orElse(null) else null)
            ?: findLatestContactByExpertKey(normalizedKey)
        val resolvedContactId = contactId ?: contact?.id
        val manual = preloadedManual ?: manualProfileService.findByExpertKey(normalizedKey)
        val esProfile = preloadedProfile ?: readEsProfile(contact, normalizedKey)
        val inbounds = preloadedInbounds ?: resolvedContactId?.let(::readRecentInboundBodies).orEmpty()
        val enterprises = preloadedEnterprises ?: loadWillingEnterpriseSnapshots()
        val existingRow = scoreRepository.findByExpertKey(normalizedKey)
        val overrides = existingRow?.manualOverrides
        val now = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)

        val result = ExpertPriorityScoringEngine.score(
            buildInput(
                expertKey = normalizedKey,
                contact = contact,
                manual = manual,
                esProfile = esProfile,
                inboundBodies = inbounds,
                enterprises = enterprises,
                overrides = overrides,
                source = source,
                computedAt = now
            )
        )

        if (backfillResearchAbility && manual?.matching?.researchAbility.isNullOrBlank()) {
            runCatching {
                manualProfileService.backfillResearchAbilityIfEmpty(normalizedKey, result.inferredResearchAbility, actor)
            }.onFailure { log.warn("Failed to backfill research_ability for {}", normalizedKey, it) }
        }

        scoreRepository.upsert(
            expertKey = normalizedKey,
            contactId = resolvedContactId,
            summary = result.summary,
            breakdown = result.breakdown,
            manualOverrides = overrides,
            preserveExistingOverridesWhenNull = true,
            updatedBy = actor,
            now = now
        )
        return ExpertPriorityScoreDetail(
            expertKey = normalizedKey,
            contactId = resolvedContactId,
            summary = result.summary,
            breakdown = result.breakdown,
            manualOverrides = overrides,
            inferredResearchAbility = result.inferredResearchAbility.name,
            updatedBy = actor,
            updatedAt = now.format(ISO)
        )
    }

    fun saveManualOverrides(
        expertKey: String,
        overrides: ExpertPriorityManualOverrides?,
        actor: String
    ): ExpertPriorityScoreDetail {
        val normalizedKey = ExpertIdNormalizer.normalize(expertKey)
        require(normalizedKey.isNotBlank()) { "expertKey 不能为空" }
        val cleaned = overrides?.let { ov ->
            val geo = ov.geoTierOverride?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            if (geo != null && geo !in setOf("1", "2", "3", "CHINA")) {
                throw IllegalArgumentException("非法 geoTierOverride: $geo")
            }
            val entScore = ov.enterpriseScoreOverride?.let { it.coerceIn(0, 8) }
            val pinned = ov.pinnedEnterprises?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.take(5)
            val note = ov.note?.trim()?.take(500)?.ifEmpty { null }
            ExpertPriorityManualOverrides(
                overseasChinese = ov.overseasChinese,
                geoTierOverride = geo,
                fullTimeIntent = ov.fullTimeIntent,
                chinaConnection = ov.chinaConnection,
                highTechField = ov.highTechField,
                enterpriseScoreOverride = entScore,
                pinnedEnterprises = pinned?.ifEmpty { null },
                note = note
            ).takeIf { it.hasAnyOverride() }
        }

        val contact = findLatestContactByExpertKey(normalizedKey)
        val manual = manualProfileService.findByExpertKey(normalizedKey)
        val esProfile = readEsProfile(contact, normalizedKey)
        val inbounds = contact?.id?.let(::readRecentInboundBodies).orEmpty()
        val enterprises = loadWillingEnterpriseSnapshots()
        val now = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)

        val result = ExpertPriorityScoringEngine.score(
            buildInput(
                expertKey = normalizedKey,
                contact = contact,
                manual = manual,
                esProfile = esProfile,
                inboundBodies = inbounds,
                enterprises = enterprises,
                overrides = cleaned,
                source = "MANUAL_OVERRIDE",
                computedAt = now
            )
        )
        scoreRepository.upsert(
            expertKey = normalizedKey,
            contactId = contact?.id,
            summary = result.summary,
            breakdown = result.breakdown,
            manualOverrides = cleaned,
            preserveExistingOverridesWhenNull = false,
            updatedBy = actor,
            now = now
        )
        return ExpertPriorityScoreDetail(
            expertKey = normalizedKey,
            contactId = contact?.id,
            summary = result.summary,
            breakdown = result.breakdown,
            manualOverrides = cleaned,
            inferredResearchAbility = result.inferredResearchAbility.name,
            updatedBy = actor,
            updatedAt = now.format(ISO)
        )
    }

    fun recalculateFollowUpPool(
        backfillResearchAbility: Boolean = true,
        actor: String = "system"
    ): RecalculateAllScoresResponse {
        val eligibleContacts = queryFollowUpPoolContacts()
        val uniqueByKey = linkedMapOf<String, ExpertContact>()
        for (contact in eligibleContacts) {
            val key = ExpertIdNormalizer.normalize(contact.orcidId)
            if (key.isBlank() || key.startsWith("EXT-")) continue
            val prev = uniqueByKey[key]
            if (prev == null || (contact.updatedAt ?: LocalDateTime.MIN) > (prev.updatedAt ?: LocalDateTime.MIN)) {
                uniqueByKey[key] = contact
            }
        }
        val enterprises = loadWillingEnterpriseSnapshots()
        var scored = 0
        var backfilled = 0
        var skipped = 0
        for ((key, contact) in uniqueByKey) {
            try {
                val manual = manualProfileService.findByExpertKey(key)
                val wasEmpty = manual?.matching?.researchAbility.isNullOrBlank()
                val detail = recalculateByExpertKey(
                    expertKey = key,
                    contactId = contact.id,
                    source = "BATCH_SYNC",
                    actor = actor,
                    backfillResearchAbility = backfillResearchAbility,
                    preloadedEnterprises = enterprises,
                    preloadedContact = contact,
                    preloadedManual = manual
                )
                scored++
                if (backfillResearchAbility && wasEmpty && !detail.inferredResearchAbility.isNullOrBlank()) {
                    backfilled++
                }
            } catch (ex: Exception) {
                skipped++
                log.warn("Batch priority scoring skipped {} (contactId={})", key, contact.id, ex)
            }
        }
        return RecalculateAllScoresResponse(
            totalEligible = uniqueByKey.size,
            scoredCount = scored,
            backfilledResearchAbilityCount = backfilled,
            skippedCount = skipped
        )
    }

    fun listWillingEnterpriseOptions(): List<WillingEnterpriseOption> =
        loadWillingEnterpriseSnapshots().map {
            WillingEnterpriseOption(id = it.id, name = it.name, rdSummary = it.rdSummary)
        }

    fun loadWillingEnterpriseSnapshots(): List<WillingEnterpriseSnapshot> =
        enterpriseRepository.findAllByOrderByIdAsc()
            .filter { it.cooperationStatus != EnterpriseCooperationStatus.NON_COOPERATIVE.name }
            .filter { ent -> parseTags(ent.tagsJson).any { it == WILLING_TAG } }
            .map { ent ->
                WillingEnterpriseSnapshot(
                    id = ent.id ?: 0L,
                    name = ent.name,
                    rdSummary = ent.rdSummary,
                    profile = ent.profile,
                    wordCloud = parseWordCloud(ent.wordCloudJson)
                )
            }

    @EventListener
    fun onDirty(event: ExpertPriorityScoreDirtyEvent) {
        runCatching {
            val contact = when {
                event.contactId != null && event.contactId > 0 ->
                    expertContactRepository.findById(event.contactId).orElse(null)
                !event.expertKey.isNullOrBlank() ->
                    findLatestContactByExpertKey(ExpertIdNormalizer.normalize(event.expertKey))
                else -> null
            }
            val key = event.expertKey?.takeIf { it.isNotBlank() }?.let { ExpertIdNormalizer.normalize(it) }
                ?: contact?.orcidId?.takeIf { it.isNotBlank() }?.let { ExpertIdNormalizer.normalize(it) }
                ?: return
            if (key.startsWith("EXT-")) return
            val shouldScore = scoreRepository.existsByExpertKey(key) || (contact != null && isFollowUpEligible(contact))
            if (!shouldScore) return
            recalculateByExpertKey(
                expertKey = key,
                contactId = contact?.id,
                source = event.source,
                actor = event.actor,
                backfillResearchAbility = false,
                preloadedContact = contact
            )
        }.onFailure {
            log.warn("Incremental priority score refresh failed for event={}", event, it)
        }
    }

    @EventListener
    fun onEnterprisesChanged(event: WillingEnterprisesChangedEvent) {
        val next = enterpriseRefreshScheduler.schedule({
            recalculateExistingScoresForEnterprises(event.reason)
        }, 2, TimeUnit.SECONDS)
        val prev = pendingRefresh.getAndSet(next)
        prev?.cancel(false)
    }

    internal fun recalculateExistingScoresForEnterprises(reason: String) {
        runCatching {
            val existing = scoreRepository.findAllScoredKeys()
            if (existing.isEmpty()) return
            val enterprises = loadWillingEnterpriseSnapshots()
            var count = 0
            for ((key, cid) in existing) {
                runCatching {
                    recalculateByExpertKey(
                        expertKey = key,
                        contactId = cid,
                        source = "ENTERPRISE_SYNC",
                        actor = "system",
                        backfillResearchAbility = false,
                        preloadedEnterprises = enterprises
                    )
                    count++
                }.onFailure { log.warn("Enterprise sync score refresh failed for {}", key, it) }
            }
            log.info("Refreshed {} expert priority scores after enterprise change ({})", count, reason)
        }.onFailure {
            log.warn("Enterprise sync score batch failed ({})", reason, it)
        }
    }

    private fun buildInput(
        expertKey: String,
        contact: ExpertContact?,
        manual: ExpertManualProfileDto?,
        esProfile: ExpertProfile?,
        inboundBodies: List<String>,
        enterprises: List<WillingEnterpriseSnapshot>,
        overrides: ExpertPriorityManualOverrides?,
        source: String,
        computedAt: LocalDateTime
    ): ExpertPriorityScoringInput {
        val sourceCountry = manual?.identity?.sourceCountry?.takeIf { it.isNotBlank() }
            ?: esProfile?.country?.takeIf { it.isNotBlank() }
        val nationality = manual?.identity?.nationality?.takeIf { it.isNotBlank() }
            ?: esProfile?.nationality?.takeIf { it.isNotBlank() }
        val keyword = manual?.identity?.keyword?.takeIf { it.isNotBlank() }
            ?: esProfile?.keyword?.takeIf { it.isNotBlank() }
        return ExpertPriorityScoringInput(
            expertKey = expertKey,
            sourceCountry = sourceCountry,
            nationality = nationality,
            graduatedSchool = manual?.education?.graduatedSchool,
            chinaConnections = manual?.education?.chinaConnections,
            professionalTitle = manual?.education?.professionalTitle,
            employment = esProfile?.employment,
            industry = manual?.technology?.industry,
            technicalExpertise = manual?.technology?.technicalExpertise,
            keyword = keyword,
            researchFields = esProfile?.researchFields,
            tags = esProfile?.tags.orEmpty(),
            researchAbility = manual?.matching?.researchAbility,
            hIndex = esProfile?.hIndex,
            citationCount = esProfile?.citationCount,
            worksCount = esProfile?.worksCount,
            expertType = esProfile?.expertClassification?.type?.name,
            inboundBodies = inboundBodies,
            willingEnterprises = enterprises,
            manualOverrides = overrides,
            scoreSource = source,
            computedAt = computedAt
        )
    }

    private fun findLatestContactByExpertKey(normalizedKey: String): ExpertContact? {
        val variants = ExpertRoleBindingService.expandEsOrcidVariants(listOf(normalizedKey))
        if (variants.isEmpty()) return null
        return expertContactRepository.findByOrcidIdIn(variants)
            .filter { it.archivedAt == null }
            .maxByOrNull { it.updatedAt ?: LocalDateTime.MIN }
    }

    private fun readEsProfile(contact: ExpertContact?, normalizedKey: String): ExpertProfile? {
        val candidates = buildList {
            contact?.currentIndexLevel?.let { lvl ->
                ExpertIndexLevel.values().firstOrNull { it.name == lvl }?.let(::add)
            }
            add(ExpertIndexLevel.APPLICATION)
            add(ExpertIndexLevel.CANDIDATE)
            add(ExpertIndexLevel.RAW)
        }.distinct()
        val variants = ExpertRoleBindingService.expandEsOrcidVariants(listOf(normalizedKey))
        for (level in candidates) {
            for (variant in variants) {
                val found = runCatching { expertSearchService.findByOrcidId(variant, level) }.getOrNull()
                if (found != null) return found
            }
        }
        return null
    }

    private fun readRecentInboundBodies(contactId: Long): List<String> =
        runCatching {
            jdbcTemplate.query(
                """
                SELECT COALESCE(cleaned_body, body) AS text_body
                  FROM inbound_mail_processing
                 WHERE expert_contact_id = :contactId
                 ORDER BY received_at DESC, id DESC
                 LIMIT 5
                """.trimIndent(),
                MapSqlParameterSource("contactId", contactId)
            ) { rs, _ -> rs.getString("text_body") }
                .filterNotNull()
                .filter { it.isNotBlank() }
        }.getOrDefault(emptyList())

    private fun isFollowUpEligible(contact: ExpertContact): Boolean {
        if (contact.archivedAt != null) return false
        if (contact.currentIndexLevel == ExpertIndexLevel.APPLICATION.name) return true
        if (contact.operatorStatus in FOLLOW_UP_OPERATOR_STATUSES) return true
        val cid = contact.id ?: return false
        val count = jdbcTemplate.queryForObject(
            """
            SELECT (
                EXISTS (SELECT 1 FROM expert_follow ef WHERE ef.expert_contact_id = :cid)
                OR EXISTS (SELECT 1 FROM inbound_mail_processing imp WHERE imp.expert_contact_id = :cid)
            ) AS eligible
            """.trimIndent(),
            MapSqlParameterSource("cid", cid),
            Int::class.java
        ) ?: 0
        return count > 0
    }

    private fun queryFollowUpPoolContacts(): List<ExpertContact> {
        val ids = jdbcTemplate.queryForList(
            """
            SELECT ec.id
              FROM expert_contact ec
             WHERE ec.archived_at IS NULL
               AND (
                   ec.current_index_level = 'APPLICATION'
                   OR ec.operator_status IN ('REPLIED', 'MATERIALS_RECEIVED', 'INVITED', 'COMPLETED')
                   OR EXISTS (SELECT 1 FROM expert_follow ef WHERE ef.expert_contact_id = ec.id)
                   OR EXISTS (SELECT 1 FROM inbound_mail_processing imp WHERE imp.expert_contact_id = ec.id)
               )
            """.trimIndent(),
            MapSqlParameterSource(),
            Long::class.java
        )
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(500).flatMap { chunk -> expertContactRepository.findAllById(chunk).toList() }
    }

    private fun parseTags(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching { objectMapper.readValue<List<String>>(json) }.getOrDefault(emptyList())
    }

    private fun parseWordCloud(json: String?): List<WordCloudItem> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching { objectMapper.readValue<List<WordCloudItem>>(json) }.getOrDefault(emptyList())
    }

    companion object {
        const val WILLING_TAG = "愿意配合"
        private val BEIJING = ZoneId.of("Asia/Shanghai")
        private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME
        private val FOLLOW_UP_OPERATOR_STATUSES = setOf("REPLIED", "MATERIALS_RECEIVED", "INVITED", "COMPLETED")
    }
}
