package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.enterprise.domain.Enterprise
import com.weibo.talentintroduction.enterprise.repository.EnterpriseRepository
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertManualProfileDto
import com.weibo.talentintroduction.expert.domain.ExpertPriorityManualOverrides
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.FullTimeIntentLevel
import com.weibo.talentintroduction.expert.domain.ResearchAbility
import com.weibo.talentintroduction.expert.repository.ExpertPriorityScoreRepository
import com.weibo.talentintroduction.expert.repository.ExpertPriorityScoreStoredRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.LocalDateTime
import java.util.Optional

class ExpertPriorityScoreServiceTest {

    @Test
    fun `recalculateByExpertKey backfills empty researchAbility and preserves manual overrides`() {
        val scoreRepo = Mockito.mock(ExpertPriorityScoreRepository::class.java)
        val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
        val enterpriseRepo = Mockito.mock(EnterpriseRepository::class.java)
        val searchService = Mockito.mock(ExpertSearchService::class.java)
        val manualService = Mockito.mock(ExpertManualProfileService::class.java)
        val jdbc = Mockito.mock(NamedParameterJdbcTemplate::class.java)
        val mapper = jacksonObjectMapper()

        val contact = ExpertContact(
            id = 42L,
            campaignId = 1L,
            orcidId = "0000-0001-0002-0003",
            expertName = "Alice",
            expertEmail = "alice@uni.de",
            country = "DE",
            currentStatus = "WAITING_REPLY",
            currentIndexLevel = "APPLICATION",
            operatorStatus = "INVITED"
        )
        Mockito.`when`(contactRepo.findById(42L)).thenReturn(Optional.of(contact))
        Mockito.`when`(manualService.findByExpertKey("0000-0001-0002-0003"))
            .thenReturn(ExpertManualProfileDto.empty("0000-0001-0002-0003"))
        Mockito.`when`(searchService.findByOrcidId("0000-0001-0002-0003", ExpertIndexLevel.APPLICATION))
            .thenReturn(
                ExpertProfile(
                    orcidId = "0000-0001-0002-0003",
                    email = "alice@uni.de",
                    givenNames = "Alice",
                    familyNames = "Tester",
                    country = "DE",
                    keyword = null,
                    employment = "Full Professor",
                    nationality = "DE",
                    hIndex = 48,
                    citationCount = 12000,
                    worksCount = 150,
                    tags = listOf("德国", "材料")
                )
            )
        Mockito.`when`(enterpriseRepo.findAllByOrderByIdAsc()).thenReturn(
            listOf(
                Enterprise(
                    id = 1L,
                    name = "晶瑞电子材料股份有限公司",
                    tagsJson = """["愿意配合"]""",
                    wordCloudJson = """[{"term":"光刻胶","category":"RD","weight":5}]""",
                    rdSummary = "电子化学品、光刻胶"
                )
            )
        )
        val lockedOverride = ExpertPriorityManualOverrides(fullTimeIntent = FullTimeIntentLevel.FULL_TIME)
        val existingSummary = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(expertKey = "0000-0001-0002-0003", sourceCountry = "DE")
        ).summary
        Mockito.`when`(scoreRepo.findByExpertKey("0000-0001-0002-0003")).thenReturn(
            ExpertPriorityScoreStoredRow(
                expertKey = "0000-0001-0002-0003",
                contactId = 42L,
                summary = existingSummary,
                breakdown = emptyList(),
                manualOverrides = lockedOverride,
                updatedBy = "admin",
                updatedAt = LocalDateTime.now()
            )
        )

        val service = ExpertPriorityScoreService(
            scoreRepository = scoreRepo,
            expertContactRepository = contactRepo,
            enterpriseRepository = enterpriseRepo,
            expertSearchService = searchService,
            manualProfileService = manualService,
            jdbcTemplate = jdbc,
            objectMapper = mapper
        )

        val detail = service.recalculateByExpertKey(
            expertKey = "0000-0001-0002-0003",
            contactId = 42L,
            source = "AI_TRIAGE",
            actor = "admin",
            backfillResearchAbility = true
        )

        assertEquals(8, detail.summary.fulltimeScore)
        assertEquals(9, detail.summary.researchScore)
        assertEquals("VERY_STRONG", detail.inferredResearchAbility)
        Mockito.verify(manualService).backfillResearchAbilityIfEmpty(
            "0000-0001-0002-0003",
            ResearchAbility.VERY_STRONG,
            "admin"
        )
        val ovCaptor = ArgumentCaptor.forClass(ExpertPriorityManualOverrides::class.java)
        val summaryCaptor = ArgumentCaptor.forClass(com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreSummary::class.java)
        val timeCaptor = ArgumentCaptor.forClass(LocalDateTime::class.java)
        Mockito.verify(scoreRepo).upsert(
            eqVal("0000-0001-0002-0003"),
            eqVal(42L),
            captureVal(summaryCaptor, detail.summary),
            Mockito.anyList(),
            ovCaptor.capture(),
            eqVal(true),
            eqVal("admin"),
            captureVal(timeCaptor, LocalDateTime.now())
        )
        assertEquals(FullTimeIntentLevel.FULL_TIME, ovCaptor.value.fullTimeIntent)
    }

    @Test
    fun `recalculateByExpertKey does not backfill when researchAbility already set`() {
        val scoreRepo = Mockito.mock(ExpertPriorityScoreRepository::class.java)
        val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
        val enterpriseRepo = Mockito.mock(EnterpriseRepository::class.java)
        val searchService = Mockito.mock(ExpertSearchService::class.java)
        val manualService = Mockito.mock(ExpertManualProfileService::class.java)
        val jdbc = Mockito.mock(NamedParameterJdbcTemplate::class.java)
        val mapper = jacksonObjectMapper()

        val filled = ExpertManualProfileDto.empty("0000-0002-0000-0001").let {
            it.copy(matching = it.matching.copy(researchAbility = "STRONG"))
        }
        Mockito.`when`(manualService.findByExpertKey("0000-0002-0000-0001")).thenReturn(filled)
        Mockito.`when`(enterpriseRepo.findAllByOrderByIdAsc()).thenReturn(emptyList())

        val service = ExpertPriorityScoreService(
            scoreRepo, contactRepo, enterpriseRepo, searchService, manualService, jdbc, mapper
        )
        val detail = service.recalculateByExpertKey(
            expertKey = "0000-0002-0000-0001",
            source = "BATCH_SYNC",
            actor = "admin",
            backfillResearchAbility = true
        )
        assertEquals(5, detail.summary.researchScore)
        Mockito.verify(manualService, Mockito.never()).backfillResearchAbilityIfEmpty(
            Mockito.anyString(),
            anyVal(ResearchAbility.AVERAGE),
            Mockito.anyString()
        )
        assertTrue(detail.summary.ruleVersion == "v4")
    }

    private fun <T> eqVal(value: T): T {
        Mockito.eq(value)
        return value
    }

    private fun <T> anyVal(fallback: T): T {
        Mockito.any<T>()
        return fallback
    }

    private fun <T> captureVal(captor: ArgumentCaptor<T>, fallback: T): T {
        captor.capture()
        return fallback
    }
}
