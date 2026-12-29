package com.weibo.talentintroduction.mcp

import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.*
import org.springframework.web.bind.annotation.*
import org.springframework.web.util.HtmlUtils
import java.net.URLEncoder
import java.time.Instant
import javax.servlet.http.HttpServletRequest

fun esc(value: Any?) = HtmlUtils.htmlEscape(value.toString(), "UTF-8")
private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

@RestController
@ConditionalOnProperty(name = ["qingfei-mcp.enabled"], havingValue = "true")
class McpOAuthController(private val grants: McpGrants, private val tools: McpTools) {
    @GetMapping("/.well-known/oauth-protected-resource/mcp", "/.well-known/oauth-protected-resource")
    fun metadata() = mapOf("resource" to grants.resource, "authorization_servers" to listOf(grants.issuer),
        "bearer_methods_supported" to listOf("header"), "scopes_supported" to permissions)

    @GetMapping("/.well-known/oauth-authorization-server")
    fun issuer() = mapOf("issuer" to grants.issuer, "authorization_endpoint" to "${grants.issuer}/oauth/authorize",
        "token_endpoint" to "${grants.issuer}/oauth/token", "revocation_endpoint" to "${grants.issuer}/oauth/revoke",
        "response_types_supported" to listOf("code"), "grant_types_supported" to listOf("authorization_code","refresh_token"),
        "code_challenge_methods_supported" to listOf("S256"), "scopes_supported" to permissions,
        "token_endpoint_auth_methods_supported" to listOf("client_secret_basic","client_secret_post"))

    private fun params(req: HttpServletRequest): Map<String,String> {
        if (req.parameterMap.values.any { it.size != 1 }) throw OAuthFailure("invalid_request")
        return req.parameterMap.mapValues { it.value.single() }
    }

    private fun secret(req: HttpServletRequest, p: Map<String,String>): String {
        if (req.queryString != null) throw OAuthFailure("invalid_request")
        val basic = req.getHeader("Authorization")
        if (basic != null) {
            if ("client_secret" in p) throw OAuthFailure("invalid_request")
            val auth = try { ClientSecretBasic.parse(basic) } catch (_: Exception) { throw OAuthFailure("invalid_client") }
            if (auth.clientID.value != CLIENT || p["client_id"]?.let { it != CLIENT } == true) throw OAuthFailure("invalid_client")
            return auth.clientSecret.value
        }
        if (p["client_id"] != CLIENT) throw OAuthFailure("invalid_client")
        return p["client_secret"] ?: throw OAuthFailure("invalid_client")
    }

    @PostMapping("/oauth/token", consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE])
    fun token(req: HttpServletRequest): ResponseEntity<*> {
        return try {
            val p = params(req)
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(grants.exchange(secret(req,p),p))
        } catch (ex: OAuthFailure) {
            grants.audit("token.failed:${ex.error}")
            throw ex
        }
    }

    @PostMapping("/oauth/revoke", consumes = [MediaType.APPLICATION_FORM_URLENCODED_VALUE])
    fun revoke(req: HttpServletRequest): ResponseEntity<Void> {
        val p = params(req)
        grants.revoke(secret(req,p), p["token"] ?: throw OAuthFailure("invalid_request"))
        return ResponseEntity.ok().build()
    }

    @ExceptionHandler(OAuthFailure::class)
    fun failure(ex: OAuthFailure): ResponseEntity<*> {
        val response = if (ex.error == "invalid_client") ResponseEntity.status(401).header("WWW-Authenticate","Basic")
            else ResponseEntity.badRequest()
        return response.cacheControl(CacheControl.noStore()).body(mapOf("error" to ex.error))
    }

    private fun page(title: String, body: String, status: Int = 200) = ResponseEntity.status(status)
        .contentType(MediaType(MediaType.TEXT_HTML, Charsets.UTF_8)).cacheControl(CacheControl.noStore())
        .header("Referrer-Policy","same-origin")
        .header("Content-Security-Policy","default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'")
        .body("""<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>青飞 · $title</title><style>
        body{max-width:760px;margin:6vh auto;padding:0 22px;color:#153542;background:#f6f9fb;font:16px/1.7 system-ui}
        main{background:white;border:1px solid #dce6eb;border-radius:18px;padding:6%}
        small,a{color:#08786a}button{background:#09695f;color:white;border:none;padding:12px 20px;border-radius:8px;margin:4px;cursor:pointer}
        button+button{background:#536673}pre,code{white-space:pre-wrap;overflow-wrap:anywhere}pre{background:#eef5f7;padding:16px}
        </style><main><small>青飞 / 专家邮件</small><h1>$title</h1>$body</main></html>""")

    private fun admin(req: HttpServletRequest) = req.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) == OWNER && grants.active()
    private fun login() = page("请先登录管理员账号",
        """<a href="${grants.basePath}/" target="_blank" rel="noopener">打开后台登录</a><p>完成登录或首次改密后，返回此页并刷新。</p>""",403)

    private fun form(req: HttpServletRequest, action: String, buttons: String, data: Any = true, multipart: Boolean = false): String {
        val csrf = nonce()
        req.session.setAttribute("mcp:${action.substringBeforeLast('/')}", csrf to data)
        val encoding = if (multipart) " enctype=\"multipart/form-data\"" else ""
        return """<form method="post"$encoding action="${grants.basePath}$action"><input type="hidden" name="csrf" value="$csrf">$buttons</form>"""
    }

    // Chromium 在 no-referrer 页面提交表单时可能发送 Origin: null；仅在浏览器自报 same-origin 时放行。
    private fun sameOriginPost(req: HttpServletRequest): Boolean {
        val origin = req.getHeader("Origin")
        return origin == grants.origin ||
            ((origin == null || origin == "null") && req.getHeader("Sec-Fetch-Site") == "same-origin")
    }

    private fun consume(req: HttpServletRequest): Any? {
        if (!admin(req) || !sameOriginPost(req)) return null
        val key = "mcp:${req.servletPath.ifEmpty { req.requestURI.removePrefix(req.contextPath) }.substringBeforeLast('/')}"
        synchronized(req.session) {
            val entry = req.session.getAttribute(key) as? Pair<*,*> ?: return null
            if (entry.first != req.getParameter("csrf")) return null
            req.session.removeAttribute(key)
            return entry.second
        }
    }

    @GetMapping("/oauth/authorize")
    fun authorize(req: HttpServletRequest): ResponseEntity<String> {
        val p = params(req)
        val challenge = p["code_challenge"].orEmpty()
        val state = p["state"].orEmpty()
        if (p["client_id"] != CLIENT || !grants.registered() || p["redirect_uri"] != grants.callback ||
            p["response_type"] != "code" || p["code_challenge_method"] != "S256" ||
            !challenge.matches(Regex("[A-Za-z0-9_-]{43}")) || state.length !in 1..2048 ||
            p["resource"]?.let { it != grants.resource } == true) throw OAuthFailure("invalid_request")
        val scopes = p["scope"]?.trim()?.split(Regex("\\s+"))?.distinct() ?: permissions
        if (!permissions.containsAll(scopes)) throw OAuthFailure("invalid_scope")
        if (!admin(req)) return login()
        val consent = Consent(state,challenge,scopes.joinToString(" "),now()+300)
        val labels = mapOf("expert.read" to "搜索专家姓名和邮箱", "mail.read" to "读取历史邮件、附件名称和草稿",
            "knowledge.read" to "读取内部 QA、案例和回复规范", "draft.preview" to "创建待审核的英文草稿预览",
            "triage.write" to "批量预审待处理专家：添加标签、设置跟进中与时区、保存回复草稿及 AI 改动说明（不能发送邮件，不能晋升有效层级）")
        return page("允许 Gemini 访问青飞？", "<p>授权账号 admin，所选内容将提供给 Gemini。</p><ul>" +
            scopes.joinToString("") { "<li>${labels[it]}</li>" } + "</ul><p>保存需另行审核，不能发送邮件。</p>" +
            form(req,"/oauth/authorize","""<button name="decision" value="yes">允许</button><button name="decision" value="no">拒绝</button>""",consent))
    }

    @PostMapping("/oauth/authorize")
    fun consent(req: HttpServletRequest): ResponseEntity<*> {
        val consent = consume(req) as? Consent ?: return login()
        if (consent.expires <= now()) throw OAuthFailure("invalid_request")
        val result = if (req.getParameter("decision") == "yes") "code=${grants.issue(consent)}" else "error=access_denied"
        return ResponseEntity.status(303).header("Location","${grants.callback}?$result&state=${encode(consent.state)}")
            .header("Referrer-Policy","no-referrer").cacheControl(CacheControl.noStore()).build<Void>()
    }

    @GetMapping("/mcp/manage")
    fun manage(req: HttpServletRequest): ResponseEntity<String> {
        if (!admin(req)) return login()
        val status = when {
            grants.connected() -> "已授权"
            grants.registered() -> "等待授权"
            else -> "未注册"
        }
        val log = grants.status().joinToString("") { "${Instant.ofEpochSecond((it["event_at"] as Number).toLong())}   ${esc(it["event_type"])}\n" }
        return page("Gemini 授权管理","<p>$status</p><pre>${esc(grants.resource)}\nClient ID   $CLIENT\n回调   ${esc(grants.callback)}</pre>" +
            "<p>重新生成密钥将撤销现有授权。密钥仅显示一次。</p>" +
            form(req,"/mcp/manage","""<button name="op" value="rotate">生成或重置密钥</button><button name="op" value="revoke">撤销全部授权</button>""") +
            "<h2>近期活动 · UTC</h2><pre>$log</pre>")
    }

    @PostMapping("/mcp/manage")
    fun update(req: HttpServletRequest): ResponseEntity<String> {
        if (consume(req) != true) return login()
        val result = when(req.getParameter("op")) {
            "rotate" -> "<p>Client Secret · 仅显示一次</p><pre>${grants.rotate()}</pre>"
            "revoke" -> { grants.revokeAll(); "授权已撤销" }
            else -> throw OAuthFailure("invalid_request")
        }
        return page("Gemini",result + """<p><a href="${grants.basePath}/mcp/manage">返回授权管理</a></p>""")
    }

    @GetMapping("/mcp/review/{id}")
    fun review(req: HttpServletRequest, @PathVariable id: String): ResponseEntity<String> {
        if (!admin(req)) return login()
        val view = tools.reviewView(id) ?: return page("预览已失效","请重新生成。",410)
        val calendarFields = if (view.canAttachCalendar) {
            val m = view.meeting
            val mode = m?.mode ?: "replace"
            val clearBox = if (view.hasCalendar) """<p><label><input type="checkbox" name="clearMeeting" value="1"> 移除日历附件</label></p>""" else ""
            """<fieldset style="margin:16px 0;padding:12px 16px;border:1px solid #dce6eb;border-radius:8px"><legend>日历附件（.ics，可选）</legend>
                <p><label>插入模式<br><select name="meetingMode" style="width:100%"><option value="replace"${if (mode == "replace") " selected" else ""}>替换正文（使用系统会议邀请模板）</option><option value="append"${if (mode == "append") " selected" else ""}>追加到正文末尾（保留上方自定义内容）</option></select></label></p>
                <p><label>时区（IANA，如 Asia/Shanghai）<br><input type="text" name="meetingZoneId" value="${esc(m?.zoneId.orEmpty())}" placeholder="Asia/Shanghai" style="width:100%"></label></p>
                <p><label>开始时间（YYYY-MM-DDTHH:mm）<br><input type="text" name="meetingStartLocal" value="${esc(m?.startLocal.orEmpty())}" placeholder="2026-12-28T14:00" style="width:100%"></label></p>
                <p><label>结束时间（YYYY-MM-DDTHH:mm）<br><input type="text" name="meetingEndLocal" value="${esc(m?.endLocal.orEmpty())}" placeholder="2026-12-28T14:30" style="width:100%"></label></p>
                <p><label>Zoom 链接<br><input type="url" name="meetingZoomUrl" value="${esc(m?.zoomUrl.orEmpty())}" placeholder="https://us02web.zoom.us/j/..." style="width:100%"></label></p>
                $clearBox</fieldset>"""
        } else ""
        val clearTimingBox = if (view.hasRecommendedSendTime) """<p><label><input type="checkbox" name="clearRecommendedSendTime" value="1"> 移除推荐发送时间</label></p>""" else ""
        return page("审核草稿","<pre>${esc(view.summary)}</pre><p>保存会替换原草稿正文并清除旧 QA 绑定，不发送邮件。取消请关闭本页。</p>" +
            form(req,"/mcp/review/$id","""<label>追加企业介绍、合作方案等附件（单个 10 MB，总计 20 MB，最多 10 个）
                <input type="file" name="files" multiple></label>$calendarFields$clearTimingBox<p><button name="decision" value="save">确认保存草稿</button></p>""",id,multipart=true))
    }

    @PostMapping("/mcp/review/{id}")
    fun save(req: HttpServletRequest, @PathVariable id: String): ResponseEntity<String> {
        if (consume(req) != id || req.getParameter("decision") != "save") return login()
        return try {
            val files = (req as? org.springframework.web.multipart.MultipartHttpServletRequest)?.getFiles("files").orEmpty()
            val meeting = parseMeetingUpdate(req)
            val clearTiming = req.getParameter("clearRecommendedSendTime") == "1"
            tools.save(id,files,meeting,clearTiming)
            page("草稿已保存","未发送邮件。")
        } catch (e: AttachmentProblem) {
            page("附件待核对","<p>${esc(e.reason)}</p><a href=\"${grants.basePath}/mcp/review/${esc(id)}\">返回审核并重新选择文件</a>",422)
        } catch (_: Exception) {
            page("请回读最新草稿","授权、邮件或草稿可能已变化，请检查保存结果后重新预览。",409)
        }
    }

    private fun parseMeetingUpdate(req: HttpServletRequest): McpMeetingUpdate? {
        if (req.getParameter("clearMeeting") == "1") return McpMeetingUpdate(clear=true)
        val zoneId = req.getParameter("meetingZoneId")?.trim().orEmpty()
        val startLocal = req.getParameter("meetingStartLocal")?.trim().orEmpty()
        val endLocal = req.getParameter("meetingEndLocal")?.trim().orEmpty()
        val zoomUrl = req.getParameter("meetingZoomUrl")?.trim().orEmpty()
        val values = listOf(zoneId,startLocal,endLocal,zoomUrl)
        if (values.all { it.isEmpty() }) return null
        if (values.any { it.isEmpty() }) throw AttachmentProblem("挂载日历附件需完整填写时区、开始时间、结束时间和 Zoom 链接。")
        val mode = req.getParameter("meetingMode")?.trim()?.takeIf { it.isNotEmpty() } ?: "replace"
        return McpMeetingUpdate(input=McpMeetingRequest(zoneId,startLocal,endLocal,zoomUrl,mode))
    }
}
