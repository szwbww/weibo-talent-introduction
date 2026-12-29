package com.weibo.talentintroduction.mcp

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.config.MailAttachmentStorageProperties
import com.weibo.talentintroduction.mail.repository.OutboundMailAttachmentRepository
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.web.MockMultipartFile
import java.nio.file.Path
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.domain.AdminUser
import com.weibo.talentintroduction.auth.service.AuthService
import com.weibo.talentintroduction.mail.controller.*
import com.weibo.talentintroduction.mail.service.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.web.MockServletContext
import org.springframework.test.web.servlet.MockMvc
import org.mockito.Mockito
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.mock.web.MockHttpSession
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.LocalDateTime

class McpIntegrationTest {
    private val origin = "https://mail.example.org"
    private val callback = "https://example.org/callback"
    private val session = MockHttpSession().apply { setAttribute(AuthSessionKeys.USERNAME, OWNER) }
    private val mapper = jacksonObjectMapper()
    private val db = DriverManagerDataSource("jdbc:h2:mem:${nonce()};MODE=MySQL;DB_CLOSE_DELAY=-1")
    private val users = Mockito.mock(AuthService::class.java)
    private val conversations = Mockito.mock(MailboxConversationService::class.java)
    private val drafts = Mockito.mock(MailReplyDraftService::class.java)
    @TempDir lateinit var root: Path
    private val contacts = Mockito.mock(ExpertContactRepository::class.java)
    private val repository = Mockito.mock(OutboundMailAttachmentRepository::class.java)
    private val meetings = Mockito.mock(MeetingConfirmationService::class.java)
    private val triageService = Mockito.mock(AiInboundTriageService::class.java)
    private lateinit var grants: McpGrants
    private lateinit var tools: McpTools
    private lateinit var mvc: MockMvc
    private lateinit var context: String
    private lateinit var secret: String

    private fun configure(path: String) {
        context = path
        val servlet = MockServletContext().apply { contextPath = path }
        grants = McpGrants(JdbcTemplate(db),users,origin,callback,true,servlet,"")
        Mockito.doReturn(true).`when`(contacts).existsById(42L)
        val outbound = OutboundAttachmentService(MailAttachmentStorageProperties(root.toString()), repository, contacts)
        val builtins = BuiltinAttachmentService(outbound,contacts)
        tools = McpTools(conversations,drafts,grants,McpAttachments(builtins,outbound),meetings,null,triageService)
        mvc = MockMvcBuilders.standaloneSetup(McpOAuthController(grants,tools),McpController(grants,tools,mapper)).build()
        ResourceDatabasePopulator(
            ClassPathResource("db/migration/V186__mcp_oauth.sql"),
            ClassPathResource("db/migration/V190__mcp_grant_prev_access_grace.sql")
        ).execute(db)
        val time = LocalDateTime.now()
        Mockito.doReturn(AdminUser(null,OWNER,"hash",false,null,time,time)).`when`(users).findUser(OWNER)
        secret = grants.rotate()
    }

    private val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    private val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    private fun authorize(redirect: String = callback) = get("$context/oauth/authorize").contextPath(context).session(session)
        .param("client_id",CLIENT).param("response_type","code").param("redirect_uri",redirect)
        .param("code_challenge_method","S256").param("code_challenge",challenge).param("state","test")

    private fun rpc(token: String) = mvc.perform(post("$context/mcp").contextPath(context).contentType("application/json")
        .header("Authorization","Bearer $token").content("""{"jsonrpc":"2.0","method":"tools/list","id":1}""")).andReturn().response

    @ParameterizedTest
    @ValueSource(strings = ["", "/talent"])
    fun authorization(prefix: String) {
        configure(prefix)
        val challengeResponse = rpc("fake")
        assertEquals(401,challengeResponse.status)
        assertTrue(challengeResponse.getHeader("WWW-Authenticate")!!.contains(
            "$origin$prefix/.well-known/oauth-protected-resource/mcp"))
        val login = mvc.perform(get("$prefix/mcp/manage").contextPath(prefix)).andReturn().response
        assertTrue(login.contentAsString.contains("""href="$prefix/""""))
        assertEquals(400,mvc.perform(authorize().param("resource","$origin/wrong/mcp")).andReturn().response.status)
        assertEquals(400,mvc.perform(authorize("https://bad.example")).andReturn().response.status)
        val html = mvc.perform(authorize().param("resource","$origin$prefix/mcp")).andReturn().response.contentAsString
        assertTrue(html.contains("""action="$prefix/oauth/authorize""""))
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(html)!!.groupValues[1]
        fun approve(originHeader: String) = mvc.perform(post("$context/oauth/authorize").contextPath(context).header("Origin",originHeader)
            .session(session).param("csrf",csrf).param("decision","yes")).andReturn().response
        assertEquals(403,approve("https://bad.example").status)
        val redirect = approve(origin).getHeader("Location")!!
        assertTrue(redirect.startsWith("$callback?code="))
        assertEquals(403,approve(origin).status)
        val code = redirect.substringAfter("code=").substringBefore("&")
        fun exchange(v: String) = mvc.perform(post("$context/oauth/token").contextPath(context).contentType("application/x-www-form-urlencoded")
            .param("client_id",CLIENT).param("client_secret",secret).param("code_verifier",v)
            .param("grant_type","authorization_code").param("code",code).param("redirect_uri",callback)).andReturn().response
        assertEquals(400,exchange(nonce()).status)
        val result = mapper.readTree(exchange(verifier).contentAsString)
        assertEquals(400,exchange(verifier).status)
        val access = result["access_token"].asText()
        assertEquals(200,rpc(access).status)
        val catalog = mapper.readTree(rpc(access).contentAsString)["result"]["tools"]
        assertEquals(toolScopes.keys,catalog.map { it["name"].asText() }.toSet())
        val refreshToken = result["refresh_token"].asText()
        assertEquals(ACCESS_TTL_SECONDS, result["expires_in"].asLong())
        val params = mapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken)
        val firstRefresh = grants.exchange(secret,params)
        assertEquals(refreshToken, firstRefresh["refresh_token"])
        assertEquals(ACCESS_TTL_SECONDS, firstRefresh["expires_in"])
        val firstAccess = firstRefresh["access_token"].toString()
        // Previous access_token stays valid during grace window, and concurrent/retried refresh succeeds
        assertEquals(200,rpc(access).status)
        assertEquals(200,rpc(firstAccess).status)
        val secondRefresh = grants.exchange(secret,params)
        assertEquals(refreshToken, secondRefresh["refresh_token"])
        val current = secondRefresh["access_token"].toString()
        // After second refresh, firstAccess is now in grace window while original access is evicted
        assertEquals(401,rpc(access).status)
        assertEquals(200,rpc(firstAccess).status)
        assertEquals(200,rpc(current).status)
        // Failed token request writes audit event outside rolled-back transaction
        val failedRefresh = mvc.perform(post("$context/oauth/token").contextPath(context).contentType("application/x-www-form-urlencoded")
            .param("client_id",CLIENT).param("client_secret",secret)
            .param("grant_type","refresh_token").param("refresh_token","bogus-token")).andReturn().response
        assertEquals(400,failedRefresh.status)
        assertTrue(grants.status().any { it["event_type"] == "token.failed:invalid_grant" })
        // Revoking invalidates current, grace-window, and refresh tokens
        grants.revoke(secret,current)
        assertEquals(401,rpc(firstAccess).status)
        assertEquals(401,rpc(current).status)
        assertThrows(OAuthFailure::class.java) { grants.exchange(secret,params) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "/talent"])
    fun scopeAndKnowledge(prefix: String) {
        configure(prefix)
        session.setAttribute(AuthSessionKeys.USERNAME,"user1")
        assertEquals(403,mvc.perform(authorize()).andReturn().response.status)
        assertEquals(403,mvc.perform(get("$context/mcp/manage").contextPath(context).session(session)).andReturn().response.status)
        val grant = Grant("test",setOf("knowledge.read"))
        for (key in listOf("rules","examples","qa")) {
            val text = tools.call(grant,"get_knowledge",mapper.valueToTree(mapOf("section" to key))).toString()
            assertTrue(text.length > 500)
            if (key == "rules") assertFalse(text.contains("save-draft"))
        }
        assertThrows(IllegalArgumentException::class.java) { tools.call(grant,"search_experts",mapper.createObjectNode()) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "/talent"])
    fun reviewIsExplicitAndBoundToGrantAndVersion(prefix: String) {
        configure(prefix)
        val code = grants.issue(Consent("state",challenge,permissions.joinToString(" "),now()+300))
        val access = grants.exchange(secret,mapOf("code" to code,"code_verifier" to verifier,
            "grant_type" to "authorization_code","redirect_uri" to callback))["access_token"].toString()
        val g = grants.bearer(access)!!
        val row = ConversationItemResponse(42,"Ada","a@example.org","",null,listOf("X"),false,
            1,0,0,1,false,null,ConversationLatestInboundItem(11,"X",null,"today"),0)
        Mockito.doReturn(ConversationListResponse(listOf(row),1,0,20)).`when`(conversations)
            .listConversations(OWNER,"Ada",false,false,false,false,null,null,null,null,null,null,null,null,0,20)
        val m = ConversationMessageItemResponse("INBOUND_PROCESSING",11,42,"INBOUND","X","Hello",
            "Question",null,"today",null,null,0,emptyList(),null,null)
        Mockito.doReturn(ConversationMessageListResponse(listOf(m),null,false)).`when`(conversations)
            .listMessages(42,null,null,50,OWNER)
        val target = MailReplyDraftTarget(42,MailReplyDraftKind.INBOUND,11,"X")
        fun version(v: Long) {
            Mockito.doReturn(MailReplyDraftDetail(version=v)).`when`(drafts).getTarget(OWNER,target)
        }
        version(2)
        fun call(name: String, vararg args: Pair<String,String>) =
            mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(tools.call(g,name,mapper.valueToTree(mapOf(*args))))
        val handle = call("search_experts","query" to "Ada")["items"][0]["handle"].asText()
        fun preview(): String {
            val key = call("get_reply_context","handle" to handle)["contextId"].asText()
            val link = call("preview_draft","contextId" to key,"subject" to "Re","body" to "<hi>")["reviewUrl"].asText()
            assertTrue(link.startsWith("$origin$prefix/mcp/review/"))
            return link.substringAfterLast("/")
        }
        val key = call("get_reply_context","handle" to handle)["contextId"].asText()
        assertThrows(IllegalArgumentException::class.java) {
            call("preview_draft","contextId" to key,"subject" to "a".repeat(256),"body" to "Hello")
        }
        val stale = preview()
        version(3)
        assertThrows(IllegalArgumentException::class.java) { tools.save(stale) }
        val id = preview()
        val path = "/mcp/review/$id"
        val view = mvc.perform(get(context + path).contextPath(context).session(session)).andReturn().response.contentAsString
        assertTrue(view.contains("""action="$prefix$path""""))
        assertTrue(view.contains("&lt;hi&gt;"))
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(view)!!.groupValues[1]
        fun save() = mvc.perform(post(context + path).contextPath(context).session(session).header("Origin",origin)
            .param("csrf",csrf).param("decision","save")).andReturn().response.status
        assertEquals(200,save())
        assertEquals(403,save())
        Mockito.verify(drafts).save(OWNER,target,MailReplyDraftSaveRequest(3,MailReplyDraftContent("Re","<div>&lt;hi&gt;</div>","<hi>")))
        val body = "Please see the attached Qiming_Program_Information.pdf and Partner.pptx."
        val latest = call("get_reply_context","handle" to handle)["contextId"].asText()
        val result = call("preview_draft","contextId" to latest,"subject" to "Re","body" to body)
        assertEquals("Qiming_Program_Information.pdf",result["attachments"][0].asText())
        assertTrue(result["attachmentWarning"].asText().contains("Partner.pptx"))
        val reviewPath = context + "/mcp/review/" + result["reviewUrl"].asText().substringAfterLast("/")
        fun submit(includeFile: Boolean): Int {
            val form = mvc.perform(get(reviewPath).contextPath(context).session(session)).andReturn().response.contentAsString
            assertTrue(form.contains("multipart/form-data"))
            val token = Regex("""name="csrf" value="([^"]+)"""").find(form)!!.groupValues[1]
            val submit = multipart(reviewPath)
            if (includeFile) submit.file(MockMultipartFile("files","Partner.pptx","application/octet-stream",byteArrayOf(1,2)))
            return mvc.perform(submit.contextPath(context).session(session).header("Origin",origin)
                .param("csrf",token).param("decision","save")).andReturn().response.status
        }
        assertEquals(422,submit(false))
        Mockito.verifyNoInteractions(repository)
        assertEquals(200,submit(true))
        val saved = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        val items = saved.content.context.outboundAttachmentDraft!!.items
        assertEquals(listOf("Qiming_Program_Information.pdf","Partner.pptx"),items.map { it.filename })
        assertTrue(items.all { it.state == "ready" && it.sha256.length == 64 })
        assertArrayEquals(ClassPathResource("mail-attachments/Qiming_Program_Information.pdf").inputStream.use { it.readBytes() },
            root.resolve("outbound").resolve(items.first().id!!).toFile().readBytes())
        Mockito.doReturn(MailReplyDraftDetail(version=4,state=MailReplyDraftState.ACTIVE,content=saved.content))
            .`when`(drafts).getTarget(OWNER,target)
        val updated = call("get_reply_context","handle" to handle)
        assertEquals(2,updated["draftAttachments"].size())
        val again = call("preview_draft","contextId" to updated["contextId"].asText(),"subject" to "Re","body" to body)
        assertEquals(2,again["attachments"].size())
        tools.save(again["reviewUrl"].asText().substringAfterLast("/"))
        assertEquals(2,root.resolve("outbound").toFile().listFiles()!!.size)
        val revoked = preview()
        grants.revokeAll()
        assertNull(tools.review(revoked))
        assertThrows(IllegalArgumentException::class.java) { tools.save(revoked) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "/talent"])
    fun discoveryAndClientSecretRotation(prefix: String) {
        configure(prefix)
        val metadata = mvc.perform(get("$context/.well-known/oauth-protected-resource/mcp").contextPath(context)).andReturn().response
        val resource = mapper.readTree(metadata.contentAsString)
        assertEquals("$origin$prefix/mcp",resource["resource"].asText())
        assertEquals("$origin$prefix",resource["authorization_servers"][0].asText())
        val issuer = mvc.perform(get("$context/.well-known/oauth-authorization-server").contextPath(context)).andReturn().response
        val config = mapper.readTree(issuer.contentAsString)
        assertEquals("$origin$prefix",config["issuer"].asText())
        assertEquals("$origin$prefix/oauth/authorize",config["authorization_endpoint"].asText())
        assertEquals("$origin$prefix/oauth/token",config["token_endpoint"].asText())
        assertEquals("$origin$prefix/oauth/revoke",config["revocation_endpoint"].asText())
        assertEquals("S256",config["code_challenge_methods_supported"][0].asText())
        val manage = mvc.perform(get("$context/mcp/manage").contextPath(context).session(session)).andReturn().response.contentAsString
        assertTrue(manage.contains("""action="$prefix/mcp/manage""""))
        assertFalse(manage.contains(secret))
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(manage)!!.groupValues[1]
        val code = grants.issue(Consent("state",challenge,permissions.joinToString(" "),now()+300))
        val header = "Basic " + java.util.Base64.getEncoder().encodeToString("$CLIENT:$secret".toByteArray())
        val response = mvc.perform(post("$context/oauth/token").contextPath(context).contentType("application/x-www-form-urlencoded")
            .header("Authorization",header).param("code_verifier",verifier).param("grant_type","authorization_code")
            .param("code",code).param("redirect_uri",callback)).andReturn().response
        assertEquals(200,response.status)
        val access = mapper.readTree(response.contentAsString)["access_token"].asText()
        assertEquals(200,rpc(access).status)
        assertEquals(403,mvc.perform(post("$context/mcp/manage").contextPath(context).session(session).header("Origin","null")
            .param("csrf",csrf).param("op","rotate")).andReturn().response.status)
        assertEquals(403,mvc.perform(post("$context/mcp/manage").contextPath(context).session(session).header("Origin","https://evil.example").header("Sec-Fetch-Site","same-origin")
            .param("csrf",csrf).param("op","rotate")).andReturn().response.status)
        val rotate = mvc.perform(post("$context/mcp/manage").contextPath(context).session(session).header("Origin","null").header("Sec-Fetch-Site","same-origin")
            .param("csrf",csrf).param("op","rotate")).andReturn().response
        assertEquals(200,rotate.status)
        assertTrue(rotate.contentAsString.contains("""href="$prefix/mcp/manage""""))
        assertEquals(401,rpc(access).status)
        assertThrows(OAuthFailure::class.java) { grants.revoke(secret,access) }
    }

    @Test
    fun proxyPrefixIsExplicitAndValidated() {
        fun configured(path: String) = McpGrants(JdbcTemplate(db),users,origin,callback,true,MockServletContext(),path)
        assertEquals("$origin/talent/mcp",configured("/talent/").resource)
        assertEquals("$origin/mcp",configured("/").resource)
        for (path in listOf("//evil.example", "/../admin", "/a?b", "talent", "/a%2fb")) {
            assertThrows(IllegalArgumentException::class.java) { configured(path) }
        }
    }

    @Test
    fun calendarAttachmentPreviewReviewAndSave() {
        configure("/talent")
        val code = grants.issue(Consent("state",challenge,permissions.joinToString(" "),now()+300))
        val access = grants.exchange(secret,mapOf("code" to code,"code_verifier" to verifier,
            "grant_type" to "authorization_code","redirect_uri" to callback))["access_token"].toString()
        val g = grants.bearer(access)!!
        val row = ConversationItemResponse(42,"Ada","a@example.org","",null,listOf("X"),false,
            1,0,0,1,false,null,ConversationLatestInboundItem(11,"X",null,"today"),0)
        Mockito.doReturn(ConversationListResponse(listOf(row),1,0,20)).`when`(conversations)
            .listConversations(OWNER,"Ada",false,false,false,false,null,null,null,null,null,null,null,null,0,20)
        val m = ConversationMessageItemResponse("INBOUND_PROCESSING",11,42,"INBOUND","X","Hello",
            "Can we meet?",null,"today",null,null,0,emptyList(),null,null)
        Mockito.doReturn(ConversationMessageListResponse(listOf(m),null,false)).`when`(conversations)
            .listMessages(42,null,null,50,OWNER)
        val target = MailReplyDraftTarget(42,MailReplyDraftKind.INBOUND,11,"X")
        Mockito.doReturn(MailReplyDraftDetail(version=2)).`when`(drafts).getTarget(OWNER,target)

        val zoom = "https://us02web.zoom.us/j/123456789"
        val templateText = "Dear Dr. Ada,\n\nOur Zoom meeting is scheduled for Mon, Dec 28, 2026, 2:00 PM - 2:30 PM (UTC+08:00, Asia/Shanghai).\nJoin Zoom: $zoom\n\nBest regards,\nWuWei"
        val templateHtml = "<p>Dear Dr. Ada,</p><p>Our Zoom meeting is scheduled for Mon, Dec 28, 2026, 2:00 PM - 2:30 PM (UTC+08:00, Asia/Shanghai).<br>Join Zoom: <a href=\"$zoom\" target=\"_blank\" rel=\"noopener noreferrer\">$zoom</a></p><p>Best regards,<br>WuWei</p>"
        val meetingPreview = MeetingPreviewResponse(
            targetKey = "42:X",
            resolvedAccountCode = "X",
            meeting = MeetingInput(zoneId="Asia/Shanghai",startLocal="2026-12-28T14:00",endLocal="2026-12-28T14:30",zoomUrl=zoom,generatedAt="2026-12-24T03:00:00Z"),
            textBody = templateText,
            htmlBody = templateHtml,
            meetingTime = "Mon, Dec 28, 2026, 2:00 PM - 2:30 PM (UTC+08:00, Asia/Shanghai)",
            startUtc = "2026-12-28T06:00:00Z",
            endUtc = "2026-12-28T06:30:00Z",
            chinaTime = "2026年12月28日（周一）14:00 - 14:30（北京时间）",
            durationMinutes = 30,
            attachment = MeetingCalendarAttachment(
                filename = "meeting-2026-12-28-abc12345.ics",
                contentType = MeetingConfirmationDomain.CALENDAR_CONTENT_TYPE,
                icsText = "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n",
                byteLength = 31,
                sha256 = "a".repeat(64),
                semanticSha256 = "b".repeat(64)
            )
        )
        Mockito.doReturn(meetingPreview).`when`(meetings).preview(
            11L,
            MeetingPreviewRequest(42L,"X",MeetingInput(zoneId="Asia/Shanghai",startLocal="2026-12-28T14:00",endLocal="2026-12-28T14:30",zoomUrl=zoom,generatedAt=""))
        )
        Mockito.doThrow(IllegalArgumentException("请输入有效的 Zoom 会议链接")).`when`(meetings).preview(
            11L,
            MeetingPreviewRequest(42L,"X",MeetingInput(zoneId="Asia/Shanghai",startLocal="2026-12-28T14:00",endLocal="2026-12-28T14:30",zoomUrl="https://bad.example/zoom",generatedAt=""))
        )

        val mailContent = MailContentService()
        fun normalizeForSend(v: String) = v.replace("\r\n","\n").replace('\r','\n').replace('\u00A0',' ').replace(Regex("\\s+")," ").trim()
        fun assertSendConsistent(savedContent: MailReplyDraftContent) {
            val expected = normalizeForSend(templateText)
            assertTrue(normalizeForSend(savedContent.text).contains(expected))
            assertTrue(normalizeForSend(mailContent.htmlToPlainText(savedContent.html)).contains(expected))
        }

        fun callMap(name: String, args: Map<String,Any>) =
            mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(tools.call(g,name,mapper.valueToTree(args)))

        val handle = callMap("search_experts",mapOf("query" to "Ada"))["items"][0]["handle"].asText()
        val ctxId = callMap("get_reply_context",mapOf("handle" to handle))["contextId"].asText()
        val body = "Dear Dr. Ada,\n\nI have attached the calendar invitation for our Zoom call.\n\nBest regards,\nWuWei"

        // 1. preview_draft with meeting (default replace mode) renders official MEETING_INVITATION template block
        val result = callMap("preview_draft",mapOf(
            "contextId" to ctxId,
            "subject" to "Re: Hello",
            "body" to body,
            "meeting" to mapOf("zoneId" to "Asia/Shanghai","startLocal" to "2026-12-28T14:00","endLocal" to "2026-12-28T14:30","zoomUrl" to zoom)
        ))
        assertEquals("meeting-2026-12-28-abc12345.ics",result["calendarAttachment"]["filename"].asText())
        assertEquals("meeting-2026-12-28-abc12345.ics",result["attachments"][0].asText())
        assertEquals(templateText,result["renderedBody"].asText())
        assertEquals("",result["attachmentWarning"].asText())

        val reviewPath = context + "/mcp/review/" + result["reviewUrl"].asText().substringAfterLast("/")
        val html = mvc.perform(get(reviewPath).contextPath(context).session(session)).andReturn().response.contentAsString
        assertTrue(html.contains("meeting-2026-12-28-abc12345.ics"))
        assertTrue(html.contains("name=\"meetingZoneId\""))
        assertTrue(html.contains("name=\"meetingMode\""))
        assertTrue(html.contains("name=\"clearMeeting\""))
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(html)!!.groupValues[1]
        val saveStatus = mvc.perform(multipart(reviewPath).contextPath(context).session(session).header("Origin",origin)
            .param("csrf",csrf).param("decision","save")
            .param("meetingMode","replace")
            .param("meetingZoneId","Asia/Shanghai").param("meetingStartLocal","2026-12-28T14:00")
            .param("meetingEndLocal","2026-12-28T14:30").param("meetingZoomUrl",zoom)).andReturn().response.status
        assertEquals(200,saveStatus)
        val saved = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        assertEquals("""<div class="meeting-body-block" data-meeting-block="true">$templateHtml</div>""",saved.content.html)
        assertEquals(templateText,saved.content.text)
        assertEquals("ready",saved.content.context.meeting!!.state)
        assertEquals("X",saved.content.context.meetingAccountCode)
        assertEquals("meeting-2026-12-28-abc12345.ics",saved.content.context.meeting!!.preview!!.attachment!!.filename)
        assertTrue(saved.content.context.meeting!!.blockText.contains("Join Zoom: $zoom"))
        assertSendConsistent(saved.content)

        // 1b. append mode keeps custom body above and appends official template block below
        val ctxAppend = callMap("get_reply_context",mapOf("handle" to handle))["contextId"].asText()
        val resAppend = callMap("preview_draft",mapOf(
            "contextId" to ctxAppend,
            "subject" to "Re: Hello",
            "body" to "Thank you for your questions — all details below.",
            "meeting" to mapOf("zoneId" to "Asia/Shanghai","startLocal" to "2026-12-28T14:00","endLocal" to "2026-12-28T14:30","zoomUrl" to zoom,"mode" to "append")
        ))
        tools.save(resAppend["reviewUrl"].asText().substringAfterLast("/"))
        val savedAppend = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        assertTrue(savedAppend.content.text.startsWith("Thank you for your questions — all details below."))
        assertTrue(savedAppend.content.html.contains("""<div class="meeting-body-block" data-meeting-block="true">$templateHtml</div>"""))
        assertSendConsistent(savedAppend.content)

        // 2. preview_draft without meeting warns on calendar claim; review page can supply it (and rejects partial/invalid)
        val ctx2 = callMap("get_reply_context",mapOf("handle" to handle))["contextId"].asText()
        val res2 = callMap("preview_draft",mapOf("contextId" to ctx2,"subject" to "Re: Hello","body" to body))
        assertTrue(res2["attachmentWarning"].asText().contains("日历"))
        val reviewPath2 = context + "/mcp/review/" + res2["reviewUrl"].asText().substringAfterLast("/")
        fun submitMeeting(vararg params: Pair<String,String>): Int {
            val form = mvc.perform(get(reviewPath2).contextPath(context).session(session)).andReturn().response.contentAsString
            val token = Regex("""name="csrf" value="([^"]+)"""").find(form)!!.groupValues[1]
            val req = multipart(reviewPath2).contextPath(context).session(session).header("Origin",origin)
                .param("csrf",token).param("decision","save")
            params.forEach { (k,v) -> req.param(k,v) }
            return mvc.perform(req).andReturn().response.status
        }
        assertEquals(422,submitMeeting("meetingZoneId" to "Asia/Shanghai"))
        assertEquals(422,submitMeeting("meetingZoneId" to "Asia/Shanghai","meetingStartLocal" to "2026-12-28T14:00",
            "meetingEndLocal" to "2026-12-28T14:30","meetingZoomUrl" to "https://bad.example/zoom"))
        assertEquals(200,submitMeeting("meetingZoneId" to "Asia/Shanghai","meetingStartLocal" to "2026-12-28T14:00",
            "meetingEndLocal" to "2026-12-28T14:30","meetingZoomUrl" to zoom))
        val savedFromReview = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        assertSendConsistent(savedFromReview.content)

        // 3. clearing meeting on review page removes meeting block and restores original baseBody
        val ctx3 = callMap("get_reply_context",mapOf("handle" to handle))["contextId"].asText()
        val res3 = callMap("preview_draft",mapOf(
            "contextId" to ctx3,"subject" to "Re: Hello","body" to "See you soon.",
            "meeting" to mapOf("zoneId" to "Asia/Shanghai","startLocal" to "2026-12-28T14:00","endLocal" to "2026-12-28T14:30","zoomUrl" to zoom)
        ))
        val reviewPath3 = context + "/mcp/review/" + res3["reviewUrl"].asText().substringAfterLast("/")
        val form3 = mvc.perform(get(reviewPath3).contextPath(context).session(session)).andReturn().response.contentAsString
        val token3 = Regex("""name="csrf" value="([^"]+)"""").find(form3)!!.groupValues[1]
        assertEquals(200,mvc.perform(multipart(reviewPath3).contextPath(context).session(session).header("Origin",origin)
            .param("csrf",token3).param("decision","save").param("clearMeeting","1")).andReturn().response.status)
        val cleared = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        assertNull(cleared.content.context.meeting)
        assertNull(cleared.content.context.meetingAccountCode)
        assertEquals("See you soon.",cleared.content.text)
        assertEquals("<div>See you soon.</div>",cleared.content.html)

        // 4. OUTBOUND target rejects meeting calendar attachment
        val outRow = ConversationItemResponse(43,"Bob","b@example.org","",null,listOf("X"),false,
            0,1,0,0,false,null,null,0)
        Mockito.doReturn(ConversationListResponse(listOf(outRow),1,0,20)).`when`(conversations)
            .listConversations(OWNER,"Bob",false,false,false,false,null,null,null,null,null,null,null,null,0,20)
        val outMsg = ConversationMessageItemResponse("MAIL_RECORD",21,43,"OUTBOUND","X","Intro",
            "Hi",null,"today","SENT",null,0,emptyList(),null,null)
        Mockito.doReturn(ConversationMessageListResponse(listOf(outMsg),null,false)).`when`(conversations)
            .listMessages(43,null,null,50,OWNER)
        Mockito.doReturn(MailReplyDraftDetail(version=0)).`when`(drafts)
            .getTarget(OWNER,MailReplyDraftTarget(43,MailReplyDraftKind.OUTBOUND))
        val bobHandle = callMap("search_experts",mapOf("query" to "Bob"))["items"][0]["handle"].asText()
        val bobCtx = callMap("get_reply_context",mapOf("handle" to bobHandle))["contextId"].asText()
        assertThrows(AttachmentProblem::class.java) {
            callMap("preview_draft",mapOf(
                "contextId" to bobCtx,"subject" to "Follow-up","body" to "Hello",
                "meeting" to mapOf("zoneId" to "Asia/Shanghai","startLocal" to "2026-12-28T14:00","endLocal" to "2026-12-28T14:30","zoomUrl" to zoom)
            ))
        }
    }

    @Test
    fun recommendedSendTimePreviewReviewSaveAndClear() {
        configure("/talent")
        val code = grants.issue(Consent("state",challenge,permissions.joinToString(" "),now()+300))
        val access = grants.exchange(secret,mapOf("code" to code,"code_verifier" to verifier,
            "grant_type" to "authorization_code","redirect_uri" to callback))["access_token"].toString()
        val g = grants.bearer(access)!!
        val row = ConversationItemResponse(42,"Ada","a@example.org","",null,listOf("X"),false,
            1,0,0,1,false,null,ConversationLatestInboundItem(11,"X",null,"today"),0)
        Mockito.doReturn(ConversationListResponse(listOf(row),1,0,20)).`when`(conversations)
            .listConversations(OWNER,"Ada",false,false,false,false,null,null,null,null,null,null,null,null,0,20)
        val m = ConversationMessageItemResponse("INBOUND_PROCESSING",11,42,"INBOUND","X","Hello",
            "Question",null,"today",null,null,0,emptyList(),null,null)
        Mockito.doReturn(ConversationMessageListResponse(listOf(m),null,false)).`when`(conversations)
            .listMessages(42,null,null,50,OWNER)
        val target = MailReplyDraftTarget(42,MailReplyDraftKind.INBOUND,11,"X")
        Mockito.doReturn(MailReplyDraftDetail(version=1)).`when`(drafts).getTarget(OWNER,target)

        fun callMap(name: String, args: Map<String,Any>) =
            mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(tools.call(g,name,mapper.valueToTree(args)))

        val handle = callMap("search_experts",mapOf("query" to "Ada"))["items"][0]["handle"].asText()
        val replyCtx = callMap("get_reply_context",mapOf("handle" to handle))
        assertTrue(replyCtx["nowBeijing"].asText().isNotBlank())
        assertTrue(replyCtx["draftRecommendedSendTime"].isNull)

        // 1. preview_draft with recommendedSendTime renders on review page and persists to draft
        val res = callMap("preview_draft",mapOf(
            "contextId" to replyCtx["contextId"].asText(),
            "subject" to "Re: Hello",
            "body" to "Thank you for your reply.",
            "recommendedSendTime" to mapOf(
                "beijingTime" to "12-28（周一）16:00",
                "localTime" to "12-28（周一）09:00（贝尔格莱德）",
                "reason" to "避开圣诞假期"
            )
        ))
        assertEquals("12-28（周一）16:00",res["recommendedSendTime"]["beijingTime"].asText())
        assertEquals("12-28（周一）09:00（贝尔格莱德）",res["recommendedSendTime"]["localTime"].asText())

        val reviewPath = context + "/mcp/review/" + res["reviewUrl"].asText().substringAfterLast("/")
        val html = mvc.perform(get(reviewPath).contextPath(context).session(session)).andReturn().response.getContentAsString(Charsets.UTF_8)
        assertTrue(html.contains("推荐发送时间 北京 12-28（周一）16:00 / 当地 12-28（周一）09:00（贝尔格莱德）（避开圣诞假期）"))
        assertTrue(html.contains("name=\"clearRecommendedSendTime\""))
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(html)!!.groupValues[1]
        assertEquals(200,mvc.perform(multipart(reviewPath).contextPath(context).session(session).header("Origin",origin)
            .param("csrf",csrf).param("decision","save")).andReturn().response.status)
        val saved = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        assertEquals(MailReplyDraftRecommendedSendTime("12-28（周一）16:00","12-28（周一）09:00（贝尔格莱德）","避开圣诞假期"),
            saved.content.context.recommendedSendTime)

        // 2. clearing recommendedSendTime on review page sets it to null
        val ctx2 = callMap("get_reply_context",mapOf("handle" to handle))["contextId"].asText()
        val res2 = callMap("preview_draft",mapOf(
            "contextId" to ctx2,
            "subject" to "Re: Hello",
            "body" to "Thank you again.",
            "recommendedSendTime" to mapOf("beijingTime" to "12-28（周一）16:00","localTime" to "12-28（周一）09:00（贝尔格莱德）")
        ))
        val reviewPath2 = context + "/mcp/review/" + res2["reviewUrl"].asText().substringAfterLast("/")
        val html2 = mvc.perform(get(reviewPath2).contextPath(context).session(session)).andReturn().response.contentAsString
        val csrf2 = Regex("""name="csrf" value="([^"]+)"""").find(html2)!!.groupValues[1]
        assertEquals(200,mvc.perform(multipart(reviewPath2).contextPath(context).session(session).header("Origin",origin)
            .param("csrf",csrf2).param("decision","save").param("clearRecommendedSendTime","1")).andReturn().response.status)
        val cleared = Mockito.mockingDetails(drafts).invocations.last { it.method.name == "save" }.arguments[2] as MailReplyDraftSaveRequest
        assertNull(cleared.content.context.recommendedSendTime)
    }

    @Test
    fun batchPendingListProfileKnowledgeAndApplyAiTriage() {
        configure("/talent")
        assertTrue("triage.write" in permissions)
        val readOnlyGrant = Grant("ro", setOf("expert.read", "mail.read", "knowledge.read"))
        val profileKnowledge = tools.call(readOnlyGrant, "get_knowledge", mapper.valueToTree(mapOf("section" to "profile_rules"))).toString()
        assertTrue(profileKnowledge.contains("专业不合适"))
        assertTrue(profileKnowledge.contains("职称不合适"))

        val pendingItem = PendingAiTriageExpertItem(
            contactId = 42L,
            name = "Dr. Kara",
            email = "kara@example.org",
            orcid = "0000-0002-1111-2222",
            currentIndexLevel = "CANDIDATE",
            operatorStatus = "REPLIED",
            progressStatus = "NONE",
            expertTags = listOf("discovered"),
            processingId = 1454L,
            accountCode = "LiLei_QF",
            receivedAt = "2026-12-26T10:00:00",
            hasAiTriage = false
        )
        Mockito.doReturn(
            PendingAiTriageListResponse(batchLimit = 10, unprocessedTotal = 1, returnedCount = 1, items = listOf(pendingItem))
        ).`when`(triageService).listPendingForTriage(OWNER, 10, true)

        val row = ConversationItemResponse(
            42, "Dr. Kara", "kara@example.org", "0000-0002-1111-2222", null, listOf("LiLei_QF"), false,
            1, 1, 0, 1, false, null, ConversationLatestInboundItem(1454, "LiLei_QF", "<m1>", "2026-12-26T10:00:00"), 0,
            expertTags = listOf("discovered")
        )
        Mockito.doReturn(ConversationListResponse(listOf(row), 1, 0, 1)).`when`(conversations).listConversations(
            username = OWNER, q = null, followed = false, repliedOnly = false, pendingOnly = false, waitingReply = false,
            accountCode = null, direction = null, startDate = null, endDate = null, subject = null, label = null,
            recipientEmail = null, keyword = null, page = 0, size = 1, contactIds = listOf(42L)
        )
        val m = ConversationMessageItemResponse(
            "INBOUND_PROCESSING", 1454, 42, "INBOUND", "LiLei_QF", "Re: Collaboration",
            "Interested in post-quantum cryptography collaboration.", null, "2026-12-26T10:00:00", null, "MANUAL_REVIEW", 0, emptyList(), null, null
        )
        Mockito.doReturn(ConversationMessageListResponse(listOf(m), null, false)).`when`(conversations)
            .listMessages(42, null, null, 50, OWNER)
        val target = MailReplyDraftTarget(42, MailReplyDraftKind.INBOUND, 1454, "LiLei_QF")
        Mockito.doReturn(MailReplyDraftDetail(version = 0, target = target)).`when`(drafts).getTarget(OWNER, target)

        // 1. Default list_pending_experts uses batch limit 10 and returns handle
        val listNode = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            tools.call(readOnlyGrant, "list_pending_experts", mapper.createObjectNode())
        )
        assertEquals(10, listNode["batchLimit"].asInt())
        assertEquals(1, listNode["unprocessedTotal"].asInt())
        val handle = listNode["items"][0]["handle"].asText()
        assertTrue(handle.isNotBlank())

        // 2. get_reply_context works directly from list_pending_experts handle and exposes tags/progressStatus
        val ctxNode = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            tools.call(readOnlyGrant, "get_reply_context", mapper.valueToTree(mapOf("handle" to handle)))
        )
        assertEquals("0000-0002-1111-2222", ctxNode["orcid"].asText())
        assertEquals("NONE", ctxNode["progressStatus"].asText())
        assertEquals("discovered", ctxNode["expertTags"][0].asText())
        val contextId = ctxNode["contextId"].asText()

        // 3. apply_ai_triage requires triage.write scope
        val triageArgs = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            mapOf(
                "contextId" to contextId,
                "addTags" to listOf("阿尔及利亚", "网络安全"),
                "markFollowing" to true,
                "location" to mapOf("countryCode" to "DZ", "zoneId" to "Africa/Algiers"),
                "draft" to mapOf(
                    "subject" to "Re: Collaboration",
                    "body" to "Dear Dr. Kara,\n\nPlease refer to the attached Qiming_Program_Information.pdf.\n\nBest regards,\nLiLei",
                    "attachQiming" to true,
                    "recommendedSendTime" to mapOf("beijingTime" to "12-28 16:00", "localTime" to "12-28 09:00（阿尔及尔）", "reason" to "工作日早晨")
                ),
                "aiReport" to mapOf(
                    "qualificationVerdict" to "QUALIFIED",
                    "qualificationSummary" to "后量子密码副教授，符合申报要求",
                    "profileEvidenceText" to "高校主页核实",
                    "inboundIntentSummary" to "愿意开展远程研发合作，询问项目与职责",
                    "unconfirmedGaps" to emptyList<String>(),
                    "replyChineseTranslation" to "尊敬的 Kara 博士……",
                    "replyStrategyNote" to "首回附启明 PDF"
                )
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            tools.call(readOnlyGrant, "apply_ai_triage", triageArgs)
        }

        val writeGrant = Grant("rw", setOf("expert.read", "mail.read", "knowledge.read", "triage.write"))
        val listNodeRw = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            tools.call(writeGrant, "list_pending_experts", mapper.createObjectNode())
        )
        val ctxRw = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            tools.call(writeGrant, "get_reply_context", mapper.valueToTree(mapOf("handle" to listNodeRw["items"][0]["handle"].asText())))
        )
        val expectedView = AiInboundTriageView(
            id = 1L,
            contactId = 42L,
            processingId = 1454L,
            source = "MCP",
            qualificationVerdict = AiQualificationVerdict.QUALIFIED,
            qualificationSummary = "后量子密码副教授，符合申报要求",
            profileEvidenceText = "高校主页核实",
            inboundIntentSummary = "愿意开展远程研发合作，询问项目与职责",
            unconfirmedGaps = emptyList(),
            replyChineseTranslation = "尊敬的 Kara 博士……",
            replyStrategyNote = "首回附启明 PDF",
            changes = AiTriageChangesSnapshot(
                addedTags = listOf("阿尔及利亚", "网络安全"),
                progressStatusBefore = "NONE",
                progressStatusAfter = "FOLLOWING",
                locationAfter = "阿尔及利亚 (Africa/Algiers)",
                draftAction = "CREATED",
                attachedFiles = listOf("Qiming_Program_Information.pdf")
            ),
            draftId = 518L,
            draftVersion = 1L,
            draftModifiedByHuman = false,
            createdBy = OWNER,
            createdAt = "2026-12-26T10:05:00",
            updatedAt = "2026-12-26T10:05:00"
        )
        val expectedReq = ApplyAiInboundTriageRequest(
            processingId = 1454L,
            addTags = listOf("阿尔及利亚", "网络安全"),
            markFollowing = true,
            location = AiTriageLocationInput("DZ", "Africa/Algiers"),
            draft = AiTriageDraftInput(
                subject = "Re: Collaboration",
                body = "Dear Dr. Kara,\n\nPlease refer to the attached Qiming_Program_Information.pdf.\n\nBest regards,\nLiLei",
                attachQiming = true,
                meeting = null,
                recommendedSendTime = MailReplyDraftRecommendedSendTime("12-28 16:00", "12-28 09:00（阿尔及尔）", "工作日早晨")
            ),
            aiReport = AiInboundTriageReportInput(
                qualificationVerdict = AiQualificationVerdict.QUALIFIED,
                qualificationSummary = "后量子密码副教授，符合申报要求",
                profileEvidenceText = "高校主页核实",
                inboundIntentSummary = "愿意开展远程研发合作，询问项目与职责",
                unconfirmedGaps = emptyList(),
                replyChineseTranslation = "尊敬的 Kara 博士……",
                replyStrategyNote = "首回附启明 PDF"
            )
        )
        Mockito.doReturn(expectedView).`when`(triageService).applyTriage(OWNER, "MCP", 42L, expectedReq)

        val rwArgs = (triageArgs.deepCopy() as com.fasterxml.jackson.databind.node.ObjectNode).apply {
            put("contextId", ctxRw["contextId"].asText())
        }
        val applied = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            tools.call(writeGrant, "apply_ai_triage", rwArgs)
        )
        assertEquals("APPLIED", applied["status"].asText())
        assertEquals("QUALIFIED", applied["triage"]["qualificationVerdict"].asText())
        assertEquals("CREATED", applied["triage"]["changes"]["draftAction"].asText())
    }
}
