package com.weibo.talentintroduction.mail.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.config.MailAttachmentStorageProperties
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.mail.controller.AiInboundTriageController
import com.weibo.talentintroduction.mail.controller.ConversationItemResponse
import com.weibo.talentintroduction.mail.controller.ConversationLatestInboundItem
import com.weibo.talentintroduction.mail.controller.ConversationListResponse
import com.weibo.talentintroduction.mail.domain.InboundMailProcessing
import com.weibo.talentintroduction.mail.repository.AiInboundTriageRepository
import com.weibo.talentintroduction.mail.repository.InboundMailProcessingRepository
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import com.weibo.talentintroduction.mail.repository.OutboundMailAttachmentRepository
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.mock.web.MockHttpSession
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.Optional
import java.util.UUID

class AiInboundTriageServiceTest {
    private val mapper = jacksonObjectMapper()
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var repository: AiInboundTriageRepository
    private lateinit var conversations: MailboxConversationService
    private lateinit var contacts: ExpertContactRepository
    private lateinit var inboundRepo: InboundMailProcessingRepository
    private lateinit var drafts: MailReplyDraftService
    private lateinit var expertSearch: ExpertSearchService
    private lateinit var expertWriter: ExpertIndexWriterService
    private lateinit var followService: ExpertFollowService
    private lateinit var locationService: ExpertContactLocationService
    private lateinit var outboundRepo: OutboundMailAttachmentRepository
    private lateinit var service: AiInboundTriageService
    private lateinit var mvc: MockMvc

    @TempDir
    lateinit var tempDir: Path

    private val adminSession = MockHttpSession().apply {
        setAttribute(AuthSessionKeys.USERNAME, MailReadOnlyPolicy.ADMIN_USERNAME)
    }

    @BeforeEach
    fun setUp() {
        val ds = DriverManagerDataSource("jdbc:h2:mem:triage_${UUID.randomUUID()};MODE=MySQL;DB_CLOSE_DELAY=-1")
        jdbc = NamedParameterJdbcTemplate(ds)
        jdbc.jdbcOperations.execute(
            """
            CREATE TABLE expert_contact (
                id BIGINT PRIMARY KEY,
                expert_email VARCHAR(255) NOT NULL
            );
            CREATE TABLE expert_follow (
                username VARCHAR(64) NOT NULL,
                expert_contact_id BIGINT NOT NULL,
                created_at DATETIME NOT NULL,
                progress_status VARCHAR(32) NOT NULL,
                PRIMARY KEY (username, expert_contact_id)
            );
            CREATE TABLE expert_contact_location (
                expert_contact_id BIGINT PRIMARY KEY,
                country_code VARCHAR(16) NOT NULL,
                zone_id VARCHAR(64) NULL
            );
            """.trimIndent()
        )
        ResourceDatabasePopulator(ClassPathResource("db/migration/V188__create_ai_inbound_triage_record.sql")).execute(ds)

        repository = AiInboundTriageRepository(jdbc, mapper)
        conversations = Mockito.mock(MailboxConversationService::class.java)
        contacts = Mockito.mock(ExpertContactRepository::class.java)
        inboundRepo = Mockito.mock(InboundMailProcessingRepository::class.java)
        drafts = Mockito.mock(MailReplyDraftService::class.java)
        expertSearch = Mockito.mock(ExpertSearchService::class.java)
        expertWriter = Mockito.mock(ExpertIndexWriterService::class.java)
        outboundRepo = Mockito.mock(OutboundMailAttachmentRepository::class.java)

        followService = ExpertFollowService(jdbc)
        val senderAccountRepo = Mockito.mock(MailSenderAccountRepository::class.java)
        val locationCatalog = Mockito.mock(ExpertContactLocationCatalog::class.java)
        Mockito.doReturn(
            ContactCountryEntry(
                code = "FR",
                labelZh = "法国",
                defaultZoneId = "Europe/Paris",
                zones = listOf(ContactTimezoneEntry("Europe/Paris", "巴黎"))
            )
        ).`when`(locationCatalog).country("FR")
        locationService = ExpertContactLocationService(jdbc, locationCatalog, senderAccountRepo)
        val outboundService = OutboundAttachmentService(
            MailAttachmentStorageProperties(tempDir.toString()),
            outboundRepo,
            contacts
        )
        val builtinService = BuiltinAttachmentService(outboundService, contacts)
        val meetings = Mockito.mock(MeetingConfirmationService::class.java)

        service = AiInboundTriageService(
            repository = repository,
            conversations = conversations,
            contacts = contacts,
            inboundRepository = inboundRepo,
            drafts = drafts,
            builtins = builtinService,
            meetings = meetings,
            followService = followService,
            locationService = locationService,
            expertSearchService = expertSearch,
            expertIndexWriterService = expertWriter
        )
        mvc = MockMvcBuilders.standaloneSetup(AiInboundTriageController(service)).build()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> anyObj(): T {
        Mockito.any<T>()
        return null as T
    }

    private fun <T> eqObj(value: T): T {
        Mockito.eq(value)
        return value
    }

    private fun seedContactRow(id: Long, orcid: String = "0000-0001-0000-${id.toString().padStart(4, '0')}", level: String = "CANDIDATE"): ExpertContact {
        jdbc.jdbcOperations.update("INSERT INTO expert_contact (id, expert_email) VALUES (?, ?)", id, "e$id@example.org")
        val contact = ExpertContact(
            id = id,
            campaignId = 1L,
            orcidId = orcid,
            expertEmail = "e$id@example.org",
            expertName = "Expert $id",
            currentIndexLevel = level,
            operatorStatus = "REPLIED"
        )
        Mockito.doReturn(true).`when`(contacts).existsById(id)
        Mockito.doReturn(Optional.of(contact)).`when`(contacts).findById(id)
        return contact
    }

    private fun seedInbound(processingId: Long, contactId: Long, accountCode: String = "WuWei_QF"): InboundMailProcessing {
        val inbound = InboundMailProcessing(
            id = processingId,
            senderAccountCode = accountCode,
            mailboxOwnerCode = accountCode,
            uidValidity = 1L,
            imapUid = processingId,
            messageId = "<m$processingId>",
            fromEmail = "e$contactId@example.org",
            subject = "Re: Research collaboration",
            receivedAt = LocalDateTime.of(2026, 12, 26, 10, 0),
            processStatus = "MANUAL_REVIEW",
            processReason = "MANUAL_REVIEW",
            expertContactId = contactId
        )
        Mockito.doReturn(Optional.of(inbound)).`when`(inboundRepo).findById(processingId)
        return inbound
    }

    @Test
    fun `listPendingForTriage defaults to batch limit 10 and skips already triaged or human-drafted items`() {
        val allContacts = (1L..14L).map { id -> seedContactRow(id) }
        Mockito.doReturn(allContacts).`when`(contacts).findAllById(Mockito.anyList())

        val convItems = (1L..14L).map { id ->
            val pid = 1000L + id
            val target = MailReplyDraftTarget(id, MailReplyDraftKind.INBOUND, pid, "WuWei_QF")
            val draftDetail = if (id == 2L) {
                // Contact 2 already has a human-authored active draft
                MailReplyDraftDetail(
                    id = 99L,
                    version = 1L,
                    state = MailReplyDraftState.ACTIVE,
                    target = target,
                    content = MailReplyDraftContent(subject = "Re:", html = "<div>Hi</div>", text = "Hi")
                )
            } else {
                MailReplyDraftDetail(version = 0L, target = target)
            }
            Mockito.doReturn(draftDetail).`when`(drafts).getTarget(MailReadOnlyPolicy.ADMIN_USERNAME, target)
            ConversationItemResponse(
                contactId = id,
                name = "Expert $id",
                email = "e$id@example.org",
                orcid = "0000-0001-0000-${id.toString().padStart(4, '0')}",
                institution = null,
                accountCodes = listOf("WuWei_QF"),
                followed = false,
                receivedCount = 1,
                sentCount = 1,
                failedCount = 0,
                pendingCount = 1,
                waitingReply = false,
                latestMessage = null,
                latestInbound = ConversationLatestInboundItem(pid, "WuWei_QF", "<m$id>", "2026-12-26T10:00:00"),
                materialCount = 0,
                expertTags = listOf("discovered")
            )
        }

        // Contact 1 already has an AI triage record for processingId 1001
        repository.upsert(
            AiInboundTriageUpsert(
                expertContactId = 1L,
                inboundProcessingId = 1001L,
                source = "MCP",
                qualificationVerdict = AiQualificationVerdict.QUALIFIED,
                qualificationSummary = "达标",
                profileEvidenceText = null,
                inboundIntentSummary = "询问详情",
                unconfirmedGaps = emptyList(),
                replyChineseTranslation = "感谢来信",
                replyStrategyNote = "首回",
                changes = AiTriageChangesSnapshot(),
                draftId = null,
                draftVersion = null,
                createdBy = "admin"
            )
        )

        Mockito.doReturn(ConversationListResponse(convItems, 14L, 0, 50)).`when`(conversations).listConversations(
            username = MailReadOnlyPolicy.ADMIN_USERNAME,
            q = null,
            followed = false,
            repliedOnly = false,
            pendingOnly = true,
            waitingReply = false,
            accountCode = null,
            direction = null,
            startDate = null,
            endDate = null,
            subject = null,
            label = null,
            recipientEmail = null,
            keyword = null,
            page = 0,
            size = 50
        )

        val response = mvc.perform(get("/api/mail/mailbox/ai-triage/pending").session(adminSession))
            .andReturn().response
        assertEquals(200, response.status)
        val json = mapper.readTree(response.getContentAsString(Charsets.UTF_8))
        assertEquals(10, json["batchLimit"].asInt())
        assertEquals(12, json["unprocessedTotal"].asInt()) // 14 minus contact 1 (triaged) and contact 2 (human draft)
        assertEquals(10, json["items"].size())
        assertEquals((3L..12L).toList(), json["items"].map { it["contactId"].asLong() })
        assertEquals("CANDIDATE", json["items"][0]["currentIndexLevel"].asText())
    }

    @Test
    fun `applyTriage for qualified expert adds tags without promoting level, sets FOLLOWING, attaches PDF and records factual diff`() {
        val contact = seedContactRow(42L, orcid = "0000-0002-1234-5678", level = "CANDIDATE")
        seedInbound(1501L, 42L, "WuWei_QF")
        val target = MailReplyDraftTarget(42L, MailReplyDraftKind.INBOUND, 1501L, "WuWei_QF")
        Mockito.doReturn(MailReplyDraftDetail(version = 0L, target = target)).`when`(drafts)
            .getTarget(MailReadOnlyPolicy.ADMIN_USERNAME, target)

        val esProfile = ExpertProfile(
            esDocId = "doc-42",
            orcidId = contact.orcidId,
            email = contact.expertEmail,
            givenNames = "Sabine",
            familyNames = "Test",
            country = "FR",
            keyword = null,
            employment = "University of Lille",
            tags = listOf("discovered")
        )
        Mockito.doReturn(esProfile).`when`(expertSearch).findByOrcidId(contact.orcidId, ExpertIndexLevel.CANDIDATE)
        Mockito.doReturn(true).`when`(expertWriter).addTag("doc-42", "法国", ExpertIndexLevel.CANDIDATE)
        Mockito.doReturn(true).`when`(expertWriter).addTag("doc-42", "纳米材料", ExpertIndexLevel.CANDIDATE)

        Mockito.doAnswer { inv ->
            val saveReq = inv.getArgument<MailReplyDraftSaveRequest>(2)
            MailReplyDraftDetail(
                id = 517L,
                version = 1L,
                state = MailReplyDraftState.ACTIVE,
                target = target,
                content = saveReq.content
            )
        }.`when`(drafts).save(eqObj(MailReadOnlyPolicy.ADMIN_USERNAME), eqObj(target), anyObj())

        val reqBody = mapOf(
            "processingId" to 1501L,
            "addTags" to listOf("法国", "纳米材料", "discovered"),
            "markFollowing" to true,
            "location" to mapOf("countryCode" to "FR", "zoneId" to "Europe/Paris"),
            "draft" to mapOf(
                "subject" to "Re: Research collaboration",
                "body" to "Dear Prof. Test,\n\nPlease see the attached Qiming_Program_Information.pdf.\n\nhttps://en.wikipedia.org/wiki/Thousand_Talents_Plan\n\nBest regards,\nWuWei",
                "attachQiming" to true,
                "recommendedSendTime" to mapOf(
                    "beijingTime" to "12-28（周一）16:00",
                    "localTime" to "12-28（周一）09:00（巴黎）",
                    "reason" to "工作日早晨"
                )
            ),
            "aiReport" to mapOf(
                "qualificationVerdict" to "QUALIFIED",
                "qualificationSummary" to "法国里尔大学正教授，纳米生物传感器方向，OpenAlex h=68，满足强科研与产业化标准",
                "profileEvidenceText" to "| 项目 | 结果 | 来源 |\n|---|---|---|\n| 职称 | Full Professor | https://univ-lille.fr/profile |",
                "inboundIntentSummary" to "专家态度积极，询问合作模式与项目详情。",
                "unconfirmedGaps" to emptyList<String>(),
                "replyChineseTranslation" to "尊敬的 Test 教授：\n\n请参阅附件启明计划介绍 PDF……",
                "replyStrategyNote" to "首次回信标准介绍并附启明 PDF"
            )
        )

        val postResp = mvc.perform(
            post("/api/mail/mailbox/conversations/42/ai-triage")
                .session(adminSession)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(reqBody))
        ).andReturn().response
        assertEquals(200, postResp.status)

        val view = mapper.readTree(postResp.getContentAsString(Charsets.UTF_8))
        assertEquals("QUALIFIED", view["qualificationVerdict"].asText())
        assertEquals(listOf("法国", "纳米材料"), view["changes"]["addedTags"].map { it.asText() })
        assertEquals("NONE", view["changes"]["progressStatusBefore"].asText())
        assertEquals("FOLLOWING", view["changes"]["progressStatusAfter"].asText())
        assertEquals("法国 (Europe/Paris)", view["changes"]["locationAfter"].asText())
        assertEquals("CREATED", view["changes"]["draftAction"].asText())
        assertEquals(listOf("Qiming_Program_Information.pdf"), view["changes"]["attachedFiles"].map { it.asText() })
        assertFalse(view["draftModifiedByHuman"].asBoolean())

        // Verify ONLY addTag was called on expertWriter (level was NEVER promoted to APPLICATION)
        assertEquals(
            listOf("addTag", "addTag"),
            Mockito.mockingDetails(expertWriter).invocations.map { it.method.name }
        )
        // Verify saved HTML preserves <br><br> paragraphs and bare clickable URL
        val savedReq = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        assertTrue(savedReq.content.html.contains("<br><br>"))
        assertTrue(savedReq.content.html.contains("""<a href="https://en.wikipedia.org/wiki/Thousand_Talents_Plan">https://en.wikipedia.org/wiki/Thousand_Talents_Plan</a>"""))
        assertEquals(1, savedReq.content.context.outboundAttachmentDraft!!.items.size)
        assertEquals("12-28（周一）16:00", savedReq.content.context.recommendedSendTime!!.beijingTime)
    }

    @Test
    fun `applyTriage for unsuitable expert tags 专业不合适, does not mark FOLLOWING, and creates no draft`() {
        val contact = seedContactRow(77L, orcid = "0000-0002-7777-8888", level = "CANDIDATE")
        seedInbound(1602L, 77L, "LiLei_QF")
        val target = MailReplyDraftTarget(77L, MailReplyDraftKind.INBOUND, 1602L, "LiLei_QF")
        Mockito.doReturn(MailReplyDraftDetail(version = 0L, target = target)).`when`(drafts)
            .getTarget(MailReadOnlyPolicy.ADMIN_USERNAME, target)

        val esProfile = ExpertProfile(
            esDocId = "doc-77",
            orcidId = contact.orcidId,
            email = contact.expertEmail,
            givenNames = "Emilio",
            familyNames = "Math",
            country = "CL",
            keyword = null,
            employment = "UOH",
            tags = listOf("discovered")
        )
        Mockito.doReturn(esProfile).`when`(expertSearch).findByOrcidId(contact.orcidId, ExpertIndexLevel.CANDIDATE)
        Mockito.doReturn(true).`when`(expertWriter).addTag("doc-77", "智利", ExpertIndexLevel.CANDIDATE)
        Mockito.doReturn(true).`when`(expertWriter).addTag("doc-77", "应用数学", ExpertIndexLevel.CANDIDATE)
        Mockito.doReturn(true).`when`(expertWriter).addTag("doc-77", "专业不合适", ExpertIndexLevel.CANDIDATE)

        val result = service.applyTriage(
            owner = MailReadOnlyPolicy.ADMIN_USERNAME,
            source = "MAILBOT",
            contactId = 77L,
            request = ApplyAiInboundTriageRequest(
                processingId = 1602L,
                addTags = listOf("智利", "应用数学", "专业不合适"),
                markFollowing = true, // Even if caller mistakenly passes true, service enforces NONE for unsuitable verdicts!
                location = null,
                draft = null,
                aiReport = AiInboundTriageReportInput(
                    qualificationVerdict = AiQualificationVerdict.UNSUITABLE_MAJOR,
                    qualificationSummary = "纯数学与变分分析方向，命中学科负向黑名单，无直接工业产线场景",
                    profileEvidenceText = "智利奥伊金斯大学数学副教授",
                    inboundIntentSummary = "询问具体合作高校与报酬结构",
                    unconfirmedGaps = emptyList(),
                    replyChineseTranslation = null,
                    replyStrategyNote = null
                )
            )
        )

        assertEquals(AiQualificationVerdict.UNSUITABLE_MAJOR, result.qualificationVerdict)
        assertEquals(listOf("智利", "应用数学", "专业不合适"), result.changes.addedTags)
        assertEquals("NONE", result.changes.progressStatusBefore)
        assertEquals("NONE", result.changes.progressStatusAfter)
        assertEquals("NONE", result.changes.draftAction)
        assertEquals(
            listOf("addTag", "addTag", "addTag"),
            Mockito.mockingDetails(expertWriter).invocations.map { it.method.name }
        )
        assertEquals(0, Mockito.mockingDetails(drafts).invocations.count { it.method.name == "save" })
    }

    @Test
    fun `refuses overwriting human edited draft and flags draftModifiedByHuman when version advances`() {
        seedContactRow(88L)
        seedInbound(1703L, 88L, "WuWei_QF")
        val target = MailReplyDraftTarget(88L, MailReplyDraftKind.INBOUND, 1703L, "WuWei_QF")

        // Existing human draft (no triage record yet) -> must fail with 409 conflict
        Mockito.doReturn(
            MailReplyDraftDetail(
                id = 300L,
                version = 2L,
                state = MailReplyDraftState.ACTIVE,
                target = target,
                content = MailReplyDraftContent("Re:", "<div>Human text</div>", "Human text")
            )
        ).`when`(drafts).getTarget(MailReadOnlyPolicy.ADMIN_USERNAME, target)

        val ex = assertThrows(AiInboundTriageConflictException::class.java) {
            service.applyTriage(
                owner = MailReadOnlyPolicy.ADMIN_USERNAME,
                source = "MCP",
                contactId = 88L,
                request = ApplyAiInboundTriageRequest(
                    processingId = 1703L,
                    addTags = emptyList(),
                    markFollowing = false,
                    location = null,
                    draft = AiTriageDraftInput(subject = "Re:", body = "AI overwrite attempt"),
                    aiReport = AiInboundTriageReportInput(
                        qualificationVerdict = AiQualificationVerdict.FOLLOW_UP_ROUND,
                        qualificationSummary = "老专家二轮答疑",
                        inboundIntentSummary = "询问补贴细节"
                    )
                )
            )
        }
        assertTrue(ex.message!!.contains("人工"))

        // If AI had created draft v1, and human later edited it to v2, getForConversation detects draftModifiedByHuman = true
        repository.upsert(
            AiInboundTriageUpsert(
                expertContactId = 88L,
                inboundProcessingId = 1703L,
                source = "MCP",
                qualificationVerdict = AiQualificationVerdict.QUALIFIED,
                qualificationSummary = "达标",
                profileEvidenceText = null,
                inboundIntentSummary = "来意",
                unconfirmedGaps = listOf("经费能否拨付至本国高校"),
                replyChineseTranslation = "中文译文",
                replyStrategyNote = "策略",
                changes = AiTriageChangesSnapshot(draftAction = "CREATED"),
                draftId = 300L,
                draftVersion = 1L,
                createdBy = "admin"
            )
        )
        val loaded = service.getForConversation(MailReadOnlyPolicy.ADMIN_USERNAME, 88L, 1703L)
        assertNotNull(loaded)
        assertTrue(loaded!!.draftModifiedByHuman)
        assertEquals(listOf("经费能否拨付至本国高校"), loaded.unconfirmedGaps)
    }

    @Test
    fun `applyTriage backfills profileSnapshot non-destructively, adds overseas Chinese tag, and returns priorityScore`() {
        val contactId = 91L
        val processingId = 1801L
        val orcid = "0000-0009-0001-0001"
        seedContactRow(contactId)
        val contact = ExpertContact(
            id = contactId,
            campaignId = 1L,
            orcidId = orcid,
            expertName = "Fengqiao Test",
            expertEmail = "ft@example.edu",
            country = "US",
            currentStatus = "WAITING_REPLY",
            currentIndexLevel = "CANDIDATE",
            operatorStatus = "REPLIED"
        )
        Mockito.doReturn(Optional.of(contact)).`when`(contacts).findById(contactId)
        seedInbound(processingId, contactId, "WuWei_QF")
        val target = MailReplyDraftTarget(contactId, MailReplyDraftKind.INBOUND, processingId, "WuWei_QF")
        Mockito.doReturn(MailReplyDraftDetail(version = 0L, target = target))
            .`when`(drafts).getTarget(MailReadOnlyPolicy.ADMIN_USERNAME, target)
        Mockito.doReturn(
            ExpertProfile(
                orcidId = orcid,
                esDocId = orcid,
                email = "ft@example.edu",
                givenNames = "Fengqiao",
                familyNames = "Test",
                country = "US",
                keyword = null,
                employment = null,
                tags = listOf("discovered")
            )
        ).`when`(expertSearch).findByOrcidId(orcid, ExpertIndexLevel.CANDIDATE)
        Mockito.doReturn(true).`when`(expertWriter).addTag(eqObj(orcid), anyObj(), eqObj(ExpertIndexLevel.CANDIDATE))

        val manualSvc = Mockito.mock(com.weibo.talentintroduction.expert.service.ExpertManualProfileService::class.java)
        val scoreSvc = Mockito.mock(com.weibo.talentintroduction.expert.service.ExpertPriorityScoreService::class.java)
        Mockito.doReturn(listOf("professionalTitle", "researchAbility"))
            .`when`(manualSvc)
            .backfillEmptyFields(eqObj(orcid), anyObj(), eqObj(MailReadOnlyPolicy.ADMIN_USERNAME))

        val expectedScore = com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreSummary(
            totalScore = 88,
            rawScore = 88,
            grade = "S",
            priorityGroup = "P1_OC_T1",
            isOverseasChinese = true,
            anchorScore = 58,
            fulltimeScore = 8,
            chinaScore = 7,
            hightechScore = 10,
            researchScore = 5,
            enterpriseScore = 0,
            computedAt = "2026-12-31T10:00:00"
        )
        Mockito.doReturn(
            com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreDetail(
                expertKey = orcid,
                contactId = contactId,
                summary = expectedScore,
                breakdown = emptyList(),
                updatedBy = "admin",
                updatedAt = "2026-12-31T10:00:00"
            )
        ).`when`(scoreSvc).recalculateByContactId(contactId, "AI_TRIAGE", MailReadOnlyPolicy.ADMIN_USERNAME, true)

        val triageWithScore = AiInboundTriageService(
            repository = repository,
            conversations = conversations,
            contacts = contacts,
            inboundRepository = inboundRepo,
            drafts = drafts,
            builtins = BuiltinAttachmentService(
                OutboundAttachmentService(MailAttachmentStorageProperties(tempDir.toString()), outboundRepo, contacts),
                contacts
            ),
            meetings = Mockito.mock(MeetingConfirmationService::class.java),
            followService = followService,
            locationService = locationService,
            expertSearchService = expertSearch,
            expertIndexWriterService = expertWriter,
            manualProfileService = manualSvc,
            priorityScoreService = scoreSvc
        )

        val view = triageWithScore.applyTriage(
            owner = MailReadOnlyPolicy.ADMIN_USERNAME,
            source = "MCP",
            contactId = contactId,
            request = ApplyAiInboundTriageRequest(
                processingId = processingId,
                addTags = listOf("美国", "人工智能"),
                markFollowing = true,
                location = null,
                draft = null,
                aiReport = AiInboundTriageReportInput(
                    qualificationVerdict = AiQualificationVerdict.QUALIFIED,
                    qualificationSummary = "美国华人学者，愿意全职",
                    inboundIntentSummary = "明确表达全职合作意向"
                ),
                profileSnapshot = AiTriageProfileSnapshotInput(
                    sourceCountry = "美国",
                    nationality = "美国",
                    professionalTitle = "Senior ML Engineer",
                    researchAbility = "STRONG",
                    overseasChinese = true,
                    fullTimeIntent = "FULL_TIME"
                )
            )
        )

        assertTrue(view.changes.addedTags.contains("海外华人"))
        assertTrue(view.changes.addedTags.contains("愿意全职"))
        assertEquals(listOf("professionalTitle", "researchAbility"), view.changes.backfilledProfileFields)
        assertEquals(expectedScore, view.priorityScore)
        assertEquals("CANDIDATE", contact.currentIndexLevel)
        Mockito.verify(scoreSvc).recalculateByContactId(contactId, "AI_TRIAGE", MailReadOnlyPolicy.ADMIN_USERNAME, true)
    }
}
