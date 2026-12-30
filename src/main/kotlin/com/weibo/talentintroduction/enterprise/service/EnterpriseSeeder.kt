package com.weibo.talentintroduction.enterprise.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.weibo.talentintroduction.enterprise.domain.Enterprise
import com.weibo.talentintroduction.enterprise.domain.EnterpriseCooperationStatus
import com.weibo.talentintroduction.enterprise.domain.WordCloudCategory
import com.weibo.talentintroduction.enterprise.domain.WordCloudItem
import com.weibo.talentintroduction.enterprise.repository.EnterpriseRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.stereotype.Component
import java.time.LocalDateTime

@Component
class EnterpriseSeeder(
    private val repository: EnterpriseRepository,
    private val objectMapper: ObjectMapper
) : ApplicationRunner {

    private val logger = LoggerFactory.getLogger(EnterpriseSeeder::class.java)

    override fun run(args: ApplicationArguments?) {
        try {
            val result = seedMissing()
            logger.info("enterprise seed: inserted={} skipped={}", result.first, result.second)
        } catch (ex: Exception) {
            logger.warn("enterprise seed failed: {}", ex.message, ex)
        }
    }

    fun seedMissing(): Pair<Int, Int> {
        val seeds = loadSeeds()
        var inserted = 0
        var skipped = 0
        val now = LocalDateTime.now()
        seeds.forEach { seed ->
            val normalizedName = seed.name.trim()
            if (normalizedName.isBlank()) return@forEach
            if (repository.findByName(normalizedName) != null) {
                skipped++
            } else {
                val normalizedTags = seed.tags.map { it.trim() }.filter { it.isNotBlank() }.distinct()
                val normalizedWc = seed.wordCloud
                    .mapNotNull { w ->
                        val t = w.term.trim()
                        if (t.isBlank()) null
                        else WordCloudItem(t, WordCloudCategory.fromNullable(w.category), w.weight.coerceIn(1, 5))
                    }
                repository.save(
                    Enterprise(
                        name = normalizedName,
                        province = seed.province.trim(),
                        city = seed.city.trim(),
                        district = seed.district.trim(),
                        zone = seed.zone.trim(),
                        tagsJson = objectMapper.writeValueAsString(normalizedTags),
                        wordCloudJson = objectMapper.writeValueAsString(normalizedWc),
                        rdSummary = seed.rdSummary.trim().take(500),
                        profile = seed.profile.trim(),
                        cooperationStatus = EnterpriseCooperationStatus.fromNullable(seed.cooperationStatus).name,
                        remark = seed.remark.trim(),
                        sourceBatch = seed.sourceBatch.trim().take(128),
                        createdAt = now,
                        updatedAt = now
                    )
                )
                inserted++
            }
        }
        return inserted to skipped
    }

    fun loadSeeds(): List<EnterpriseSeedEntry> {
        val stream = javaClass.classLoader.getResourceAsStream("enterprise/enterprise-seed.json")
            ?: throw IllegalStateException("Missing classpath resource enterprise/enterprise-seed.json")
        return objectMapper.readValue(stream)
    }

    data class SeedWordCloudEntry(
        val term: String,
        val category: String = "RD",
        val weight: Int = 4
    )

    data class EnterpriseSeedEntry(
        val name: String,
        val province: String = "江苏省",
        val city: String = "",
        val district: String = "",
        val zone: String = "",
        val tags: List<String> = emptyList(),
        val wordCloud: List<SeedWordCloudEntry> = emptyList(),
        val rdSummary: String = "",
        val profile: String = "",
        val cooperationStatus: String = "ACTIVE",
        val remark: String = "",
        val sourceBatch: String = ""
    )
}
