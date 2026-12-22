package com.weibo.talentintroduction.mcp

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.domain.AdminUser
import com.weibo.talentintroduction.auth.service.AuthService
import com.weibo.talentintroduction.mail.controller.*
import com.weibo.talentintroduction.mail.service.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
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
    private val grants = McpGrants(JdbcTemplate(db),users,origin,callback,true)
    private val tools = McpTools(conversations,drafts,grants)
    private val mvc = MockMvcBuilders.standaloneSetup(McpOAuthController(grants,tools),McpController(grants,tools,mapper)).build()
    private val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    private val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    private val secret: String

    init {
        ResourceDatabasePopulator(ClassPathResource("db/migration/V186__mcp_oauth.sql")).execute(db)
        val time = LocalDateTime.now()
        Mockito.doReturn(AdminUser(null,OWNER,"hash",false,null,time,time)).`when`(users).findUser(OWNER)
        secret = grants.rotate()
    }

    private fun authorize(redirect: String = callback) = get("/oauth/authorize").session(session)
        .param("client_id",CLIENT).param("response_type","code").param("redirect_uri",redirect)
        .param("code_challenge_method","S256").param("code_challenge",challenge).param("state","test")

    private fun rpc(token: String) = mvc.perform(post("/mcp").contentType("application/json")
        .header("Authorization","Bearer $token").content("""{"jsonrpc":"2.0","method":"tools/list","id":1}""")).andReturn().response

    @Test
    fun authorization() {
        assertEquals(401,rpc("fake").status)
        assertEquals(400,mvc.perform(authorize("https://bad.example")).andReturn().response.status)
        val html = mvc.perform(authorize()).andReturn().response.contentAsString
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(html)!!.groupValues[1]
        fun approve(originHeader: String) = mvc.perform(post("/oauth/authorize").header("Origin",originHeader)
            .session(session).param("csrf",csrf).param("decision","yes")).andReturn().response
        assertEquals(403,approve("https://bad.example").status)
        val redirect = approve(origin).getHeader("Location")!!
        assertTrue(redirect.startsWith("$callback?code="))
        assertEquals(403,approve(origin).status)
        val code = redirect.substringAfter("code=").substringBefore("&")
        fun exchange(v: String) = mvc.perform(post("/oauth/token").contentType("application/x-www-form-urlencoded")
            .param("client_id",CLIENT).param("client_secret",secret).param("code_verifier",v)
            .param("grant_type","authorization_code").param("code",code).param("redirect_uri",callback)).andReturn().response
        assertEquals(400,exchange(nonce()).status)
        val result = mapper.readTree(exchange(verifier).contentAsString)
        assertEquals(400,exchange(verifier).status)
        val access = result["access_token"].asText()
        assertEquals(200,rpc(access).status)
        val catalog = mapper.readTree(rpc(access).contentAsString)["result"]["tools"]
        assertEquals(toolScopes.keys,catalog.map { it["name"].asText() }.toSet())
        val params = mapOf("grant_type" to "refresh_token", "refresh_token" to result["refresh_token"].asText())
        val rotated = grants.exchange(secret,params)
        assertThrows(OAuthFailure::class.java) { grants.exchange(secret,params) }
        assertEquals(401,rpc(access).status)
        val current = rotated["access_token"].toString()
        assertEquals(200,rpc(current).status)
        grants.revoke(secret,current)
        assertEquals(401,rpc(current).status)
    }

    @Test
    fun scopeAndKnowledge() {
        session.setAttribute(AuthSessionKeys.USERNAME,"user1")
        assertEquals(403,mvc.perform(authorize()).andReturn().response.status)
        assertEquals(403,mvc.perform(get("/mcp/manage").session(session)).andReturn().response.status)
        val grant = Grant("test",setOf("knowledge.read"))
        for (key in listOf("rules","examples","qa")) {
            val text = tools.call(grant,"get_knowledge",mapper.valueToTree(mapOf("section" to key))).toString()
            assertTrue(text.length > 500)
            if (key == "rules") assertFalse(text.contains("save-draft"))
        }
        assertThrows(IllegalArgumentException::class.java) { tools.call(grant,"search_experts",mapper.createObjectNode()) }
    }

    @Test
    fun reviewIsExplicitAndBoundToGrantAndVersion() {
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
            return call("preview_draft","contextId" to key,"subject" to "Re","body" to "<hi>")["reviewUrl"].asText().substringAfterLast("/")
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
        val view = mvc.perform(get(path).session(session)).andReturn().response.contentAsString
        assertTrue(view.contains("&lt;hi&gt;"))
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(view)!!.groupValues[1]
        fun save() = mvc.perform(post(path).session(session).header("Origin",origin)
            .param("csrf",csrf).param("decision","save")).andReturn().response.status
        assertEquals(200,save())
        assertEquals(403,save())
        Mockito.verify(drafts).save(OWNER,target,MailReplyDraftSaveRequest(3,MailReplyDraftContent("Re","<div>&lt;hi&gt;</div>","<hi>")))
        val revoked = preview()
        grants.revokeAll()
        assertNull(tools.review(revoked))
        assertThrows(IllegalArgumentException::class.java) { tools.save(revoked) }
    }

    @Test
    fun discoveryAndClientSecretRotation() {
        val metadata = mvc.perform(get("/.well-known/oauth-protected-resource/mcp")).andReturn().response
        assertEquals(grants.resource,mapper.readTree(metadata.contentAsString)["resource"].asText())
        val issuer = mvc.perform(get("/.well-known/oauth-authorization-server")).andReturn().response
        assertEquals("S256",mapper.readTree(issuer.contentAsString)["code_challenge_methods_supported"][0].asText())
        val manage = mvc.perform(get("/mcp/manage").session(session)).andReturn().response.contentAsString
        assertFalse(manage.contains(secret))
        val csrf = Regex("""name="csrf" value="([^"]+)"""").find(manage)!!.groupValues[1]
        val code = grants.issue(Consent("state",challenge,permissions.joinToString(" "),now()+300))
        val header = "Basic " + java.util.Base64.getEncoder().encodeToString("$CLIENT:$secret".toByteArray())
        val response = mvc.perform(post("/oauth/token").contentType("application/x-www-form-urlencoded")
            .header("Authorization",header).param("code_verifier",verifier).param("grant_type","authorization_code")
            .param("code",code).param("redirect_uri",callback)).andReturn().response
        assertEquals(200,response.status)
        val access = mapper.readTree(response.contentAsString)["access_token"].asText()
        assertEquals(200,rpc(access).status)
        val rotate = mvc.perform(post("/mcp/manage").session(session).header("Origin",origin)
            .param("csrf",csrf).param("op","rotate")).andReturn().response
        assertEquals(200,rotate.status)
        assertEquals(401,rpc(access).status)
        assertThrows(OAuthFailure::class.java) { grants.revoke(secret,access) }
    }
}
