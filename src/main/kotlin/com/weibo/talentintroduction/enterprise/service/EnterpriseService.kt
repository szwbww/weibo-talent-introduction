package com.weibo.talentintroduction.enterprise.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.weibo.talentintroduction.enterprise.domain.Enterprise
import com.weibo.talentintroduction.enterprise.domain.EnterpriseBatchTagsRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseBatchTagsResponse
import com.weibo.talentintroduction.enterprise.domain.EnterpriseCooperationStatus
import com.weibo.talentintroduction.enterprise.domain.EnterpriseFilterOptions
import com.weibo.talentintroduction.enterprise.domain.EnterpriseImportResult
import com.weibo.talentintroduction.enterprise.domain.EnterpriseListResponse
import com.weibo.talentintroduction.enterprise.domain.EnterpriseUpsertRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseView
import com.weibo.talentintroduction.enterprise.domain.EnterpriseWordCloudGenerateRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseWordCloudGenerateResponse
import com.weibo.talentintroduction.enterprise.domain.TagCountItem
import com.weibo.talentintroduction.enterprise.domain.WordCloudCategory
import com.weibo.talentintroduction.enterprise.domain.WordCloudItem
import com.weibo.talentintroduction.enterprise.repository.EnterpriseRepository
import com.weibo.talentintroduction.expert.domain.WillingEnterprisesChangedEvent
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Service
class EnterpriseService(
    private val repository: EnterpriseRepository,
    private val objectMapper: ObjectMapper,
    private val wordCloudGenerator: EnterpriseWordCloudGenerator,
    private val excelService: EnterpriseExcelService,
    private val eventPublisher: ApplicationEventPublisher? = null
) {

    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }

    fun list(
        province: String? = null,
        city: String? = null,
        district: String? = null,
        tag: String? = null,
        term: String? = null,
        q: String? = null,
        cooperationStatus: String? = null,
        hideNonCooperative: Boolean = false,
        page: Int = 1,
        size: Int = 20
    ): EnterpriseListResponse {
        val allViews = repository.findAllByOrderByIdAsc().map { toView(it) }
        val filterOptions = buildFilterOptions(allViews, province, city)
        val filtered = filterViews(
            allViews = allViews,
            province = province,
            city = city,
            district = district,
            tag = tag,
            term = term,
            q = q,
            cooperationStatus = cooperationStatus,
            hideNonCooperative = hideNonCooperative
        )
        val safeSize = size.coerceIn(1, 200)
        val total = filtered.size
        val maxPage = maxOf(1, (total + safeSize - 1) / safeSize)
        val safePage = page.coerceIn(1, maxPage)
        val fromIdx = (safePage - 1) * safeSize
        val toIdx = minOf(fromIdx + safeSize, total)
        val pageItems = if (fromIdx < total) filtered.subList(fromIdx, toIdx) else emptyList()

        return EnterpriseListResponse(
            items = pageItems,
            total = total,
            page = safePage,
            size = safeSize,
            allTotal = allViews.size,
            filterOptions = filterOptions
        )
    }

    fun getById(id: Long): EnterpriseView {
        val entity = repository.findById(id)
            .orElseThrow { IllegalArgumentException("企业不存在: $id") }
        return toView(entity)
    }

    fun create(request: EnterpriseUpsertRequest): EnterpriseView {
        val name = request.name.trim()
        if (name.isBlank()) throw IllegalArgumentException("企业名称不能为空")
        if (repository.findByName(name) != null) {
            throw IllegalArgumentException("企业已存在：$name")
        }
        val rdSummary = request.rdSummary?.trim().orEmpty().take(500)
        val profile = request.profile?.trim().orEmpty()
        val remark = request.remark?.trim().orEmpty()
        val wordCloud = normalizeWordCloud(request.wordCloud).ifEmpty {
            if (rdSummary.isNotBlank() || profile.isNotBlank()) {
                wordCloudGenerator.extractRuleBased(name, rdSummary, profile, remark)
            } else {
                emptyList()
            }
        }
        val now = LocalDateTime.now()
        val saved = repository.save(
            Enterprise(
                name = name,
                province = request.province?.trim().orEmpty(),
                city = request.city?.trim().orEmpty(),
                district = request.district?.trim().orEmpty(),
                zone = request.zone?.trim().orEmpty(),
                tagsJson = objectMapper.writeValueAsString(normalizeTags(request.tags)),
                wordCloudJson = objectMapper.writeValueAsString(wordCloud),
                rdSummary = rdSummary,
                profile = profile,
                cooperationStatus = EnterpriseCooperationStatus.fromNullable(request.cooperationStatus).name,
                remark = remark,
                sourceBatch = request.sourceBatch?.trim().orEmpty().ifBlank { "手工新增" }.take(128),
                createdAt = now,
                updatedAt = now
            )
        )
        eventPublisher?.publishEvent(WillingEnterprisesChangedEvent("enterprise.created:${saved.id}"))
        return toView(saved)
    }

    fun update(id: Long, request: EnterpriseUpsertRequest): EnterpriseView {
        val existing = repository.findById(id)
            .orElseThrow { IllegalArgumentException("企业不存在: $id") }
        val name = request.name.trim()
        if (name.isBlank()) throw IllegalArgumentException("企业名称不能为空")
        val conflict = repository.findByName(name)
        if (conflict != null && conflict.id != id) {
            throw IllegalArgumentException("已存在同名企业：$name")
        }
        val updated = repository.save(
            existing.copy(
                name = name,
                province = request.province?.trim() ?: existing.province,
                city = request.city?.trim() ?: existing.city,
                district = request.district?.trim() ?: existing.district,
                zone = request.zone?.trim() ?: existing.zone,
                tagsJson = if (request.tags != null) {
                    objectMapper.writeValueAsString(normalizeTags(request.tags))
                } else existing.tagsJson,
                wordCloudJson = if (request.wordCloud != null) {
                    objectMapper.writeValueAsString(normalizeWordCloud(request.wordCloud))
                } else existing.wordCloudJson,
                rdSummary = (request.rdSummary?.trim() ?: existing.rdSummary).take(500),
                profile = request.profile?.trim() ?: existing.profile,
                cooperationStatus = if (request.cooperationStatus != null) {
                    EnterpriseCooperationStatus.fromNullable(request.cooperationStatus).name
                } else existing.cooperationStatus,
                remark = request.remark?.trim() ?: existing.remark,
                updatedAt = LocalDateTime.now()
            )
        )
        eventPublisher?.publishEvent(WillingEnterprisesChangedEvent("enterprise.updated:${updated.id}"))
        return toView(updated)
    }

    fun delete(id: Long) {
        if (!repository.existsById(id)) {
            throw IllegalArgumentException("企业不存在: $id")
        }
        repository.deleteById(id)
        eventPublisher?.publishEvent(WillingEnterprisesChangedEvent("enterprise.deleted:$id"))
    }

    fun batchUpdateTags(request: EnterpriseBatchTagsRequest): EnterpriseBatchTagsResponse {
        val ids = request.ids.distinct()
        if (ids.isEmpty()) throw IllegalArgumentException("请至少选择一家企业")
        val mode = request.mode.trim().uppercase()
        if (mode !in setOf("ADD", "REPLACE", "REMOVE")) {
            throw IllegalArgumentException("不支持的批量标签模式: ${request.mode}")
        }
        val targetTags = normalizeTags(request.tags)
        if (mode != "REPLACE" && targetTags.isEmpty()) {
            throw IllegalArgumentException("请至少输入一个标签")
        }
        val now = LocalDateTime.now()
        var updatedCount = 0
        for (id in ids) {
            val entity = repository.findById(id).orElse(null) ?: continue
            val current = parseTags(entity.tagsJson)
            val next = when (mode) {
                "ADD" -> (current + targetTags).distinct()
                "REPLACE" -> targetTags
                "REMOVE" -> current.filterNot { it in targetTags.toSet() }
                else -> current
            }
            repository.save(
                entity.copy(
                    tagsJson = objectMapper.writeValueAsString(next),
                    updatedAt = now
                )
            )
            updatedCount++
        }
        if (updatedCount > 0) {
            eventPublisher?.publishEvent(WillingEnterprisesChangedEvent("enterprise.batchTags:$updatedCount"))
        }
        return EnterpriseBatchTagsResponse(updatedCount = updatedCount)
    }

    fun generateWordCloud(
        id: Long?,
        request: EnterpriseWordCloudGenerateRequest?
    ): EnterpriseWordCloudGenerateResponse {
        val existing = if (id != null) {
            repository.findById(id).orElseThrow { IllegalArgumentException("企业不存在: $id") }
        } else null
        val name = request?.name?.trim()?.takeIf { it.isNotBlank() } ?: existing?.name.orEmpty()
        val rdSummary = request?.rdSummary?.trim() ?: existing?.rdSummary.orEmpty()
        val profile = request?.profile?.trim() ?: existing?.profile.orEmpty()
        val remark = request?.remark?.trim() ?: existing?.remark.orEmpty()
        if (name.isBlank() && rdSummary.isBlank() && profile.isBlank()) {
            throw IllegalArgumentException("请先填写企业名称、研发方向或企业简介")
        }
        val result = wordCloudGenerator.generate(name, rdSummary, profile, remark)
        return EnterpriseWordCloudGenerateResponse(
            wordCloud = result.items,
            usedLlm = result.usedLlm
        )
    }

    fun exportExcel(
        ids: List<Long>? = null,
        province: String? = null,
        city: String? = null,
        district: String? = null,
        tag: String? = null,
        term: String? = null,
        q: String? = null,
        cooperationStatus: String? = null,
        hideNonCooperative: Boolean = false
    ): ByteArray {
        val allViews = repository.findAllByOrderByIdAsc().map { toView(it) }
        val target = if (!ids.isNullOrEmpty()) {
            val idSet = ids.toSet()
            allViews.filter { it.id in idSet }
        } else {
            filterViews(
                allViews = allViews,
                province = province,
                city = city,
                district = district,
                tag = tag,
                term = term,
                q = q,
                cooperationStatus = cooperationStatus,
                hideNonCooperative = hideNonCooperative
            )
        }
        return excelService.export(target)
    }

    fun exportTemplate(): ByteArray = excelService.exportTemplate()

    fun importExcel(
        inputStream: InputStream,
        updateExisting: Boolean = false,
        sourceLabel: String? = null
    ): EnterpriseImportResult {
        val rows = excelService.parseImport(inputStream)
        val batchName = sourceLabel?.trim()?.takeIf { it.isNotBlank() }
            ?: "Excel导入-${LocalDate.now()}"
        var inserted = 0
        var updated = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        val now = LocalDateTime.now()

        rows.forEachIndexed { idx, row ->
            try {
                val explicitWc = row.rdTerms.map { WordCloudItem(it, WordCloudCategory.RD, 4) } +
                    row.highlightTerms.map { WordCloudItem(it, WordCloudCategory.HIGHLIGHT, 4) }
                val existing = repository.findByName(row.name)
                if (existing != null) {
                    if (!updateExisting) {
                        skipped++
                    } else {
                        val mergedTags = (parseTags(existing.tagsJson) + row.tags).distinct()
                        val nextWc = explicitWc.ifEmpty { parseWordCloud(existing.wordCloudJson) }
                        repository.save(
                            existing.copy(
                                province = row.province.ifBlank { existing.province },
                                city = row.city.ifBlank { existing.city },
                                district = row.district.ifBlank { existing.district },
                                zone = row.zone.ifBlank { existing.zone },
                                tagsJson = objectMapper.writeValueAsString(mergedTags),
                                wordCloudJson = objectMapper.writeValueAsString(nextWc),
                                rdSummary = row.rdSummary.ifBlank { existing.rdSummary }.take(500),
                                profile = row.profile.ifBlank { existing.profile },
                                cooperationStatus = row.cooperationStatus.name,
                                remark = row.remark.ifBlank { existing.remark },
                                updatedAt = now
                            )
                        )
                        updated++
                    }
                } else {
                    val finalWc = explicitWc.ifEmpty {
                        wordCloudGenerator.extractRuleBased(row.name, row.rdSummary, row.profile, row.remark)
                    }
                    repository.save(
                        Enterprise(
                            name = row.name,
                            province = row.province,
                            city = row.city,
                            district = row.district,
                            zone = row.zone,
                            tagsJson = objectMapper.writeValueAsString(row.tags),
                            wordCloudJson = objectMapper.writeValueAsString(finalWc),
                            rdSummary = row.rdSummary.take(500),
                            profile = row.profile,
                            cooperationStatus = row.cooperationStatus.name,
                            remark = row.remark,
                            sourceBatch = batchName.take(128),
                            createdAt = now,
                            updatedAt = now
                        )
                    )
                    inserted++
                }
            } catch (ex: Exception) {
                errors.add("第 ${idx + 2} 行（${row.name}）：${ex.message}")
            }
        }
        if (inserted > 0 || updated > 0) {
            eventPublisher?.publishEvent(WillingEnterprisesChangedEvent("enterprise.imported:${inserted + updated}"))
        }
        return EnterpriseImportResult(
            totalRows = rows.size,
            insertedCount = inserted,
            updatedCount = updated,
            skippedCount = skipped,
            errors = errors
        )
    }

    private fun filterViews(
        allViews: List<EnterpriseView>,
        province: String?,
        city: String?,
        district: String?,
        tag: String?,
        term: String?,
        q: String?,
        cooperationStatus: String?,
        hideNonCooperative: Boolean
    ): List<EnterpriseView> {
        val pv = province?.trim().orEmpty()
        val ct = city?.trim().orEmpty()
        val dt = district?.trim().orEmpty()
        val tg = tag?.trim().orEmpty()
        val tm = term?.trim().orEmpty()
        val query = q?.trim()?.lowercase().orEmpty()
        val st = cooperationStatus?.trim()?.uppercase().orEmpty()

        return allViews.filter { item ->
            if (pv.isNotBlank() && item.province != pv) return@filter false
            if (ct.isNotBlank() && item.city != ct) return@filter false
            if (dt.isNotBlank() && item.district != dt) return@filter false
            if (tg.isNotBlank() && tg !in item.tags) return@filter false
            if (tm.isNotBlank() && item.wordCloud.none { it.term.equals(tm, ignoreCase = true) }) return@filter false
            if (st.isNotBlank() && item.cooperationStatus != st) return@filter false
            if (hideNonCooperative && item.cooperationStatus == EnterpriseCooperationStatus.NON_COOPERATIVE.name) return@filter false
            if (query.isNotBlank()) {
                val hay = buildString {
                    append(item.name).append(' ')
                    append(item.province).append(' ')
                    append(item.city).append(' ')
                    append(item.district).append(' ')
                    append(item.zone).append(' ')
                    append(item.tags.joinToString(" ")).append(' ')
                    append(item.wordCloud.joinToString(" ") { it.term }).append(' ')
                    append(item.rdSummary).append(' ')
                    append(item.remark).append(' ')
                    append(item.profile)
                }.lowercase()
                if (!hay.contains(query)) return@filter false
            }
            true
        }
    }

    private fun buildFilterOptions(
        allViews: List<EnterpriseView>,
        province: String?,
        city: String?
    ): EnterpriseFilterOptions {
        val pv = province?.trim().orEmpty()
        val ct = city?.trim().orEmpty()
        val provinces = allViews.map { it.province }.filter { it.isNotBlank() }.distinct().sorted()
        val cities = allViews
            .filter { pv.isBlank() || it.province == pv }
            .map { it.city }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        val districts = allViews
            .filter { (pv.isBlank() || it.province == pv) && (ct.isBlank() || it.city == ct) }
            .map { it.district }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        val tagCounts = linkedMapOf<String, Int>()
        allViews.forEach { v ->
            v.tags.forEach { t -> tagCounts[t] = (tagCounts[t] ?: 0) + 1 }
        }
        val tags = tagCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { TagCountItem(it.key, it.value) }
        return EnterpriseFilterOptions(
            provinces = provinces,
            cities = cities,
            districts = districts,
            tags = tags
        )
    }

    private fun toView(entity: Enterprise): EnterpriseView {
        val status = EnterpriseCooperationStatus.fromNullable(entity.cooperationStatus)
        return EnterpriseView(
            id = entity.id ?: 0L,
            name = entity.name,
            province = entity.province,
            city = entity.city,
            district = entity.district,
            zone = entity.zone,
            tags = parseTags(entity.tagsJson),
            wordCloud = parseWordCloud(entity.wordCloudJson),
            rdSummary = entity.rdSummary,
            profile = entity.profile,
            cooperationStatus = status.name,
            cooperationStatusLabel = status.label,
            remark = entity.remark,
            sourceBatch = entity.sourceBatch,
            createdAt = entity.createdAt.format(TIME_FMT),
            updatedAt = entity.updatedAt.format(TIME_FMT)
        )
    }

    private fun parseTags(json: String): List<String> {
        if (json.isBlank()) return emptyList()
        return try {
            objectMapper.readValue<List<String>>(json)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseWordCloud(json: String): List<WordCloudItem> {
        if (json.isBlank()) return emptyList()
        return try {
            objectMapper.readValue<List<WordCloudItem>>(json)
                .filter { it.term.isNotBlank() }
                .map { it.copy(term = it.term.trim(), weight = it.weight.coerceIn(1, 5)) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun normalizeTags(tags: List<String>?): List<String> =
        tags.orEmpty().map { it.trim() }.filter { it.isNotBlank() }.distinct()

    private fun normalizeWordCloud(items: List<WordCloudItem>?): List<WordCloudItem> {
        val dedup = linkedMapOf<String, WordCloudItem>()
        items.orEmpty().forEach { item ->
            val term = item.term.trim()
            if (term.isBlank()) return@forEach
            val key = "${item.category.name}:${term.lowercase()}"
            dedup.putIfAbsent(key, WordCloudItem(term, item.category, item.weight.coerceIn(1, 5)))
        }
        return dedup.values.toList()
    }
}
