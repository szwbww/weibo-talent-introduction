package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.auth.config.MailReadAccessDeniedException
import com.weibo.talentintroduction.campaign.domain.Campaign
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.CampaignRepository
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.ExpertEmailAliasService
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.time.LocalDateTime

class ExternalMailContactServiceTest {

    private lateinit var expertContactRepository: ExpertContactRepository
    private lateinit var campaignRepository: CampaignRepository
    private lateinit var expertEmailAliasService: ExpertEmailAliasService
    private lateinit var mailSenderAccountRepository: MailSenderAccountRepository
    private lateinit var mailboxConversationRepository: MailboxConversationRepository
    private lateinit var service: ExternalMailContactService

    @BeforeEach
    fun setUp() {
        expertContactRepository = Mockito.mock(ExpertContactRepository::class.java)
        campaignRepository = Mockito.mock(CampaignRepository::class.java)
        expertEmailAliasService = Mockito.mock(ExpertEmailAliasService::class.java)
        mailSenderAccountRepository = Mockito.mock(MailSenderAccountRepository::class.java)
        mailboxConversationRepository = Mockito.mock(MailboxConversationRepository::class.java)
        service = ExternalMailContactService(
            expertContactRepository = expertContactRepository,
            campaignRepository = campaignRepository,
            expertEmailAliasService = expertEmailAliasService,
            mailSenderAccountRepository = mailSenderAccountRepository,
            mailboxConversationRepository = mailboxConversationRepository
        )
    }

    @Test
    fun `CcRecipientsCodec normalizes deduplicates excludes primary and serializes cleanly`() {
        val normalized = CcRecipientsCodec.normalizeAndValidate(
            raw = listOf("  HR@BeliefBioMed.com ", "gr_bbm@beliefbiomed.com", "ceo@beliefbiomed.com", "hr@beliefbiomed.com", "  "),
            primaryTo = "GR_BBM@beliefbiomed.com"
        )
        assertEquals(listOf("hr@beliefbiomed.com", "ceo@beliefbiomed.com"), normalized)

        assertNull(CcRecipientsCodec.serialize(emptyList()))
        val json = CcRecipientsCodec.serialize(normalized)
        assertEquals("""["hr@beliefbiomed.com","ceo@beliefbiomed.com"]""", json)
        assertEquals(normalized, CcRecipientsCodec.parseOrEmpty(json))
        assertEquals(emptyList<String>(), CcRecipientsCodec.parseOrEmpty(null))
        assertEquals(emptyList<String>(), CcRecipientsCodec.parseOrEmpty("not-json"))

        assertThrows(IllegalArgumentException::class.java) {
            CcRecipientsCodec.normalizeAndValidate(listOf("bad-email"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CcRecipientsCodec.normalizeAndValidate((1..11).map { "u$it@example.com" })
        }
    }

    @Test
    fun `findOrCreateExternalContact creates isolated EXTERNAL contact and campaign without ES`() {
        val sender = sampleAccount(id = 7L, accountCode = "WuWei_QF")
        Mockito.`when`(expertEmailAliasService.findContactByEmailOrAlias("gr_bbm@beliefbiomed.com")).thenReturn(null)
        Mockito.`when`(campaignRepository.findByCampaignCode(ExternalMailContactService.EXTERNAL_CAMPAIGN_CODE))
            .thenReturn(null)
        Mockito.`when`(mailSenderAccountRepository.findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE))
            .thenReturn(listOf(sender))
        Mockito.`when`(campaignRepository.save(Mockito.any(Campaign::class.java))).thenAnswer { inv ->
            (inv.arguments[0] as Campaign).copy(id = 99L)
        }
        val expectedOrcid = ExternalMailContactService.externalOrcidId("gr_bbm@beliefbiomed.com")
        Mockito.`when`(expertContactRepository.findByCampaignIdAndOrcidId(99L, expectedOrcid)).thenReturn(null)
        var savedContact: ExpertContact? = null
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java))).thenAnswer { inv ->
            val entity = inv.arguments[0] as ExpertContact
            savedContact = entity
            entity.copy(id = 88001L)
        }
        Mockito.`when`(mailboxConversationRepository.contactAnchorPresence(88001L, listOf("WuWei_QF")))
            .thenReturn(MailboxConversationRepository.ContactAnchorPresence(hasSentOutbound = false, hasInbound = false))

        val item = service.findOrCreateExternalContact(
            username = "admin",
            rawEmail = "  GR_BBM@BeliefBioMed.com ",
            rawName = "信念医药 GR"
        )

        assertEquals(88001L, item.contactId)
        assertEquals("信念医药 GR", item.name)
        assertEquals("gr_bbm@beliefbiomed.com", item.email)
        assertEquals(expectedOrcid, item.orcid)
        assertTrue(item.orcid.startsWith("EXT-"))
        assertEquals("EXTERNAL", item.currentIndexLevel)
        assertEquals(0L, item.sentCount)
        assertEquals(0L, item.receivedCount)

        val persisted = requireNotNull(savedContact)
        assertEquals(99L, persisted.campaignId)
        assertFalse(persisted.autoReplyEnabled)
        assertEquals("EXTERNAL", persisted.currentIndexLevel)
        assertEquals("NEW", persisted.currentStatus)
        assertTrue(ExternalMailContactService.isExternalContact(persisted))
    }

    @Test
    fun `findOrCreateExternalContact reuses existing expert or external contact by email or alias`() {
        val existing = ExpertContact(
            id = 55L,
            campaignId = 1L,
            orcidId = "0000-0001-2345-6789",
            expertEmail = "expert@uni.edu",
            expertName = "Dr. Existing",
            currentStatus = "WAITING_REPLY",
            boundSenderAccountCode = "WuWei_QF",
            autoReplyEnabled = true,
            currentIndexLevel = "APPLICATION",
            createdAt = LocalDateTime.now(),
            updatedAt = LocalDateTime.now()
        )
        Mockito.`when`(expertEmailAliasService.findContactByEmailOrAlias("expert@uni.edu")).thenReturn(existing)
        Mockito.`when`(mailSenderAccountRepository.findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE))
            .thenReturn(listOf(sampleAccount(id = 7L, accountCode = "WuWei_QF")))
        Mockito.`when`(mailboxConversationRepository.contactAnchorPresence(55L, listOf("WuWei_QF")))
            .thenReturn(MailboxConversationRepository.ContactAnchorPresence(hasSentOutbound = true, hasInbound = true))

        val item = service.findOrCreateExternalContact(
            username = "admin",
            rawEmail = "EXPERT@UNI.EDU",
            rawName = "Ignored Override"
        )

        assertEquals(55L, item.contactId)
        assertEquals("Dr. Existing", item.name)
        assertEquals("APPLICATION", item.currentIndexLevel)
        assertEquals("WuWei_QF", item.boundSenderAccountCode)
        assertEquals(1L, item.sentCount)
        assertEquals(1L, item.receivedCount)
        Mockito.verify(expertContactRepository, Mockito.never()).save(Mockito.any(ExpertContact::class.java))
    }

    @Test
    fun `findOrCreateExternalContact rejects reader user1 and invalid emails`() {
        assertThrows(MailReadAccessDeniedException::class.java) {
            service.findOrCreateExternalContact(
                username = "user1",
                rawEmail = "hr@beliefbiomed.com",
                rawName = "HR"
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.findOrCreateExternalContact(
                username = "admin",
                rawEmail = "invalid-email",
                rawName = "Bad"
            )
        }
        Mockito.verifyNoInteractions(expertContactRepository)
    }

    private fun sampleAccount(id: Long, accountCode: String): MailSenderAccount =
        MailSenderAccount(
            id = id,
            accountCode = accountCode,
            senderEmail = "$accountCode@example.com",
            senderName = "Sender $accountCode",
            senderTitle = null,
            senderDisplayName = null,
            teamName = null,
            countryName = null,
            smtpHost = "smtp.example.com",
            smtpPort = 465,
            smtpUsername = "$accountCode@example.com",
            smtpPassword = "secret",
            imapHost = "imap.example.com",
            imapPort = 993,
            imapUsername = "$accountCode@example.com",
            imapPassword = "secret",
            enabled = true
        )
}
