package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.ExpertContactArchiveGuard
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.expert.domain.ExpertApplicationPromotion
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.repository.ExpertApplicationPromotionRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.springframework.http.HttpEntity
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.client.RestTemplate
import java.time.Instant
import java.time.LocalDateTime

class ExpertPromotionAuditServiceTest {
    @Test
    fun `audit writes always run in an independent transaction`() {
        val writeMethods = ExpertPromotionAuditService::class.java.declaredMethods
            .filter { it.name in setOf("create", "markSuccess", "markFailed") }

        assertEquals(3, writeMethods.size)
        writeMethods.forEach { method ->
            val transaction = method.getAnnotation(Transactional::class.java)
            assertNotNull(transaction, "${method.name} must be transactional")
            assertEquals(Propagation.REQUIRES_NEW, transaction.propagation)
        }
    }

    @Test
    fun `markSuccess and markFailed update status column only without touching FK column`() {
        val repo = Mockito.mock(ExpertApplicationPromotionRepository::class.java)
        val service = ExpertPromotionAuditService(repo)
        val audit = ExpertApplicationPromotion(
            id = 42L,
            expertContactId = 17609L,
            orcidId = "0000-0001-9035-9778",
            triggeredBy = "OPERATOR",
            promotionStatus = "PENDING"
        )

        service.markSuccess(audit)
        service.markFailed(audit, "es error")

        Mockito.verify(repo).updateStatusById(
            eqOf(42L),
            eqOf("SUCCESS"),
            Mockito.isNull(),
            anyOf(LocalDateTime.now())
        )
        Mockito.verify(repo).updateStatusById(
            eqOf(42L),
            eqOf("FAILED"),
            eqOf("es error"),
            anyOf(LocalDateTime.now())
        )
        Mockito.verify(repo, Mockito.never()).save(anyOf(audit))
    }

    @Test
    fun `promoteToApplication creates PENDING audit before acquiring archiveGuard FOR UPDATE lock`() {
        val restTemplate = Mockito.mock(RestTemplate::class.java)
        val properties = ElasticsearchProperties(
            baseUrl = "https://es.example.com:9200",
            username = "elastic",
            password = "secret",
            rawIndexName = "orcid_info",
            candidateIndexName = "orcid_info_candidate",
            applicationIndexName = "orcid_info_application"
        )
        val indexService = Mockito.mock(ExpertIndexService::class.java)
        val mapper = ObjectMapper()
        val auditService = Mockito.mock(ExpertPromotionAuditService::class.java)
        val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
        val archiveGuard = Mockito.mock(ExpertContactArchiveGuard::class.java)
        val writer = ExpertIndexWriterService(
            restTemplate, properties, indexService, mapper, auditService, contactRepo, archiveGuard
        )

        Mockito.`when`(indexService.indexName(ExpertIndexLevel.CANDIDATE)).thenReturn("orcid_info_candidate")
        Mockito.`when`(indexService.indexName(ExpertIndexLevel.APPLICATION)).thenReturn("orcid_info_application")
        Mockito.`when`(archiveGuard.isIdentityArchived("0000-0001-9035-9778")).thenReturn(false)
        Mockito.`when`(archiveGuard.lockIdentityIsActive("0000-0001-9035-9778")).thenReturn(true)
        val audit = ExpertApplicationPromotion(
            id = 99L,
            expertContactId = 17609L,
            orcidId = "0000-0001-9035-9778",
            triggeredBy = "OPERATOR",
            promotionStatus = "PENDING"
        )
        Mockito.`when`(
            auditService.create(anyOf(contact()), anyString(), Mockito.isNull(), eqOf("OPERATOR"), Mockito.isNull())
        ).thenReturn(audit)
        val candidateNode = mapper.createObjectNode().apply {
            set<com.fasterxml.jackson.databind.node.ObjectNode>("_source", mapper.createObjectNode().put("orcidId", "0000-0001-9035-9778"))
        }
        Mockito.`when`(
            restTemplate.exchange(
                eqOf("https://es.example.com:9200/orcid_info_candidate/_doc/0000-0001-9035-9778"),
                eqOf(HttpMethod.GET),
                any(HttpEntity::class.java),
                eqOf(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(candidateNode, HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eqOf("https://es.example.com:9200/orcid_info_application/_doc/0000-0001-9035-9778"),
                eqOf(HttpMethod.PUT),
                any(HttpEntity::class.java),
                eqOf(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eqOf("https://es.example.com:9200/orcid_info_candidate/_doc/0000-0001-9035-9778"),
                eqOf(HttpMethod.DELETE),
                any(HttpEntity::class.java),
                eqOf(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        val ok = writer.promoteToApplication(
            orcid = "0000-0001-9035-9778",
            contact = contact(),
            firstReplyAt = Instant.parse("2026-12-21T00:00:00Z"),
            triggeredBy = "OPERATOR"
        )

        assertTrue(ok)
        val order = Mockito.inOrder(auditService, archiveGuard)
        order.verify(auditService).create(anyOf(contact()), eqOf("0000-0001-9035-9778"), Mockito.isNull(), eqOf("OPERATOR"), Mockito.isNull())
        order.verify(archiveGuard).lockIdentityIsActive("0000-0001-9035-9778")
        order.verify(auditService).markSuccess(audit)
    }

    private fun <T> anyOf(fallback: T): T = Mockito.any<T>() ?: fallback

    private fun <T> eqOf(value: T): T = Mockito.eq(value) ?: value

    private fun contact() = ExpertContact(
        id = 17609L,
        campaignId = 1L,
        orcidId = "0000-0001-9035-9778",
        expertEmail = "a@b.com",
        expertName = "Test",
        currentStatus = "WAITING_REPLY"
    )
}
