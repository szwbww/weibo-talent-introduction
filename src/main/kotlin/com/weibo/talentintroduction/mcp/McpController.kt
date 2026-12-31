package com.weibo.talentintroduction.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.mail.service.AiInboundTriageException
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.*
import org.springframework.web.bind.annotation.*
import javax.servlet.http.HttpServletRequest

val toolScopes = mapOf(
    "search_experts" to listOf("expert.read"),
    "list_pending_experts" to listOf("expert.read", "mail.read"),
    "get_reply_context" to listOf("expert.read", "mail.read"),
    "get_knowledge" to listOf("knowledge.read"),
    "preview_draft" to listOf("expert.read", "mail.read", "draft.preview"),
    "apply_ai_triage" to listOf("expert.read", "mail.read", "triage.write")
)

@RestController
@ConditionalOnProperty(name = ["qingfei-mcp.enabled"], havingValue = "true")
class McpController(private val grants: McpGrants, private val tools: McpTools, private val mapper: ObjectMapper) {
    private val meetingSchema = mapOf(
        "type" to "object", "additionalProperties" to false,
        "required" to listOf("zoneId", "startLocal", "endLocal", "zoomUrl"),
        "description" to "Optional Zoom meeting calendar (.ics) invitation for inbound reply drafts only. Server renders the official MEETING_INVITATION template block.",
        "properties" to mapOf(
            "zoneId" to mapOf("type" to "string", "description" to "IANA timezone ID or UTC, e.g. Asia/Shanghai or Europe/Budapest."),
            "startLocal" to mapOf("type" to "string", "description" to "Meeting start local time in zoneId, format YYYY-MM-DDTHH:mm."),
            "endLocal" to mapOf("type" to "string", "description" to "Meeting end local time in zoneId, format YYYY-MM-DDTHH:mm."),
            "zoomUrl" to mapOf("type" to "string", "description" to "Valid Zoom meeting URL (https://*.zoom.us/j/... or /my/...)."),
            "mode" to mapOf("type" to "string", "enum" to listOf("replace", "append"), "description" to "replace (default): use server MEETING_INVITATION template as draft body; append: keep custom body above and append the server meeting block below.")
        )
    )
    private val recommendedSendTimeSchema = mapOf(
        "type" to "object", "additionalProperties" to false,
        "required" to listOf("beijingTime", "localTime"),
        "description" to "Optional recommended send time inferred from conversation history, expert timezone and local holidays.",
        "properties" to mapOf(
            "beijingTime" to mapOf("type" to "string", "description" to "Recommended Beijing time, e.g. 12-28（周一）16:00."),
            "localTime" to mapOf("type" to "string", "description" to "Corresponding expert local time with city/zone, e.g. 12-28（周一）09:00（贝尔格莱德）."),
            "reason" to mapOf("type" to "string", "description" to "Optional brief rationale.")
        )
    )
    private val aiReportSchema = mapOf(
        "type" to "object", "additionalProperties" to false,
        "required" to listOf("qualificationVerdict", "qualificationSummary", "inboundIntentSummary"),
        "description" to "Structured AI triage & drafting explanation displayed above the mailbox reply box.",
        "properties" to mapOf(
            "qualificationVerdict" to mapOf(
                "type" to "string",
                "enum" to listOf("QUALIFIED", "PENDING_VERIFICATION", "UNSUITABLE_MAJOR", "UNSUITABLE_TITLE", "FOLLOW_UP_ROUND"),
                "description" to "Qualification decision per profile_rules."
            ),
            "qualificationSummary" to mapOf("type" to "string", "description" to "Concise Chinese summary of why the expert meets or fails Qiming requirements."),
            "profileEvidenceText" to mapOf("type" to "string", "description" to "Optional 7-item dossier markdown table & source URLs."),
            "inboundIntentSummary" to mapOf("type" to "string", "description" to "Chinese distillation of the expert's latest unread email attitude and numbered questions."),
            "unconfirmedGaps" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "Questions not covered by confirmed QA requiring human confirmation."),
            "replyChineseTranslation" to mapOf("type" to "string", "description" to "Full Chinese translation corresponding to the drafted English reply."),
            "replyStrategyNote" to mapOf("type" to "string", "description" to "Brief Chinese note explaining the reply strategy and QA rules used.")
        )
    )

    private val optionalFields = setOf(
        "page", "attachQiming", "meeting", "recommendedSendTime",
        "limit", "unprocessedOnly", "addTags", "markFollowing", "location", "draft", "profileSnapshot"
    )

    private fun tool(name: String, description: String, vararg fields: String) = mapOf(
        "name" to name, "description" to description,
        "inputSchema" to mapOf(
            "type" to "object", "additionalProperties" to false,
            "required" to fields.filterNot { it in optionalFields },
            "properties" to fields.associateWith {
                when (it) {
                    "attachQiming" -> mapOf("type" to "boolean", "description" to "Attach the built-in Qiming PDF to this reply only.")
                    "meeting" -> meetingSchema
                    "recommendedSendTime" -> recommendedSendTimeSchema
                    "page" -> mapOf("type" to "integer", "minimum" to 0)
                    "limit" -> mapOf("type" to "integer", "minimum" to 1, "maximum" to 20, "description" to "Batch size of pending experts to fetch (default 10).")
                    "unprocessedOnly" -> mapOf("type" to "boolean", "description" to "Only return pending experts whose latest inbound has no AI triage record and no human draft (default true).")
                    "section" -> mapOf("type" to "string", "enum" to listOf("rules", "qa", "examples", "profile_rules"))
                    "addTags" -> mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "Chinese tags to add on current ES level (e.g. [\"法国\", \"纳米材料\"] or [\"智利\", \"应用数学\", \"专业不合适\"]). Never promotes level.")
                    "markFollowing" -> mapOf("type" to "boolean", "description" to "Set mailbox progress status to FOLLOWING (跟进中) when qualified.")
                    "location" -> mapOf(
                        "type" to "object", "additionalProperties" to false,
                        "required" to listOf("countryCode"),
                        "properties" to mapOf(
                            "countryCode" to mapOf("type" to "string", "description" to "ISO-2 country code, e.g. FR, US, DE."),
                            "zoneId" to mapOf("type" to "string", "description" to "Optional IANA timezone ID belonging to countryCode, e.g. Europe/Paris.")
                        )
                    )
                    "draft" -> mapOf(
                        "type" to "object", "additionalProperties" to false,
                        "required" to listOf("subject", "body"),
                        "description" to "Optional English reply draft to save into mailbox (omit when unsuitable).",
                        "properties" to mapOf(
                            "subject" to mapOf("type" to "string"),
                            "body" to mapOf("type" to "string"),
                            "attachQiming" to mapOf("type" to "boolean"),
                            "meeting" to meetingSchema,
                            "recommendedSendTime" to recommendedSendTimeSchema
                        )
                    )
                    "profileSnapshot" -> mapOf(
                        "type" to "object", "additionalProperties" to false,
                        "description" to "Optional structured profile snapshot to non-destructively backfill empty expert_manual_profile fields (title, researchAbility, location, nationality, overseasChinese) and trigger V4 priority scoring.",
                        "properties" to mapOf(
                            "sourceCountry" to mapOf("type" to "string"),
                            "nationality" to mapOf("type" to "string"),
                            "professionalTitle" to mapOf("type" to "string"),
                            "researchAbility" to mapOf("type" to "string", "enum" to listOf("VERY_STRONG", "STRONG", "ABOVE_AVERAGE", "AVERAGE", "FAIR", "LOW")),
                            "chinaConnections" to mapOf("type" to "string"),
                            "industry" to mapOf("type" to "string"),
                            "technicalExpertise" to mapOf("type" to "string"),
                            "overseasChinese" to mapOf("type" to "boolean"),
                            "fullTimeIntent" to mapOf("type" to "string", "enum" to listOf("FULL_TIME", "PERIODIC_VISITS", "FLEXIBLE", "REJECTED"))
                        )
                    )
                    "aiReport" -> aiReportSchema
                    else -> mapOf("type" to "string")
                }
            }
        )
    )

    private val catalog = listOf(
        tool("search_experts", "按姓名或邮箱搜索专家。页码从 0 开始，重名先确认。", "query", "page"),
        tool("list_pending_experts", "拉取收发件箱待处理（MANUAL_REVIEW）专家队列，默认单批 10 位且自动跳过已做过 AI 预审或已有人工草稿的专家。", "limit", "unprocessedOnly"),
        tool("get_reply_context", "用选中专家的 handle 查看完整历史、当前标签/跟进状态、附件名称和草稿。", "handle"),
        tool("get_knowledge", "拟稿与核验前分别读取 profile_rules（专家简介七项核验与资格分流）、rules、qa、examples。", "section"),
        tool("preview_draft", "用最新 contextId 生成英文预览，向用户展示 reviewUrl，未保存。需要启明 PDF 时传 attachQiming=true；需附 Zoom 会议日历邀请（.ics）时传 meeting；可根据历史对话和专家所在地假期传 recommendedSendTime；其他附件由本人在审核页上传。", "contextId", "subject", "body", "attachQiming", "meeting", "recommendedSendTime"),
        tool("apply_ai_triage", "批量或单人 AI 预审写入：基于最新 contextId 为待处理专家打标签（国家+专业 / 专业不合适 / 职称不合适）、设置跟进中与时区、非覆盖补全职位/科研能力等 profileSnapshot 并自动计算优先评分、可选写入英文回复草稿（含启明 PDF/日历/推荐发送时间），并强制记录 AI 改动项与中英文对照说明。严禁发信，不会晋升有效层级。", "contextId", "addTags", "markFollowing", "location", "draft", "aiReport", "profileSnapshot")
    )
    private val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")

    @PostMapping("/mcp", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun rpc(req: HttpServletRequest, @RequestBody msg: JsonNode): ResponseEntity<*> {
        val origin = req.getHeader("Origin")
        if (origin != null && origin !in listOf(grants.origin, "https://gemini.google.com")) return ResponseEntity.status(403).build<Void>()
        val auth = req.getHeader("Authorization").orEmpty()
        val grant = auth.takeIf { it.startsWith("Bearer ", true) }?.let { grants.bearer(it.substring(7)) }
            ?: return ResponseEntity.status(401).header(
                "WWW-Authenticate",
                """Bearer resource_metadata="${grants.metadataUrl}", scope="${permissions.joinToString(" ")}""""
            ).build<Void>()
        val id = msg.get("id")
        fun result(key: String, value: Any) = ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(mapOf("jsonrpc" to "2.0", "id" to (id ?: mapper.nullNode()), key to value))
        fun error(code: Int, message: String) = result("error", mapOf("code" to code, "message" to message))
        if (msg.path("jsonrpc").asText() != "2.0" || !msg.path("method").isTextual ||
            (id != null && !id.isTextual && !id.isIntegralNumber)) return error(-32600, "Invalid request")
        if (id == null) return ResponseEntity.accepted().build<Void>()
        val p = msg.path("params")
        val body: Any = when (msg.path("method").asText()) {
            "initialize" -> mapOf(
                "protocolVersion" to (p.path("protocolVersion").asText().takeIf { it in versions } ?: versions.first()),
                "serverInfo" to mapOf("name" to "qingfei-expert-reply", "version" to "1.0.0"),
                "capabilities" to mapOf("tools" to mapOf("listChanged" to false)), "instructions" to FLOW
            )
            "ping" -> emptyMap<String, String>()
            "tools/list" -> mapOf("tools" to catalog.filter { grant.scopes.containsAll(toolScopes.getValue(it["name"].toString())) })
            "tools/call" -> {
                val name = p.path("name").asText()
                val required = toolScopes[name] ?: return error(-32602, "Unknown tool")
                if (!grant.scopes.containsAll(required)) return ResponseEntity.status(403).build<Void>()
                val output = try {
                    val data = tools.call(grant, name, p.path("arguments"))
                    if (data is String) data else mapper.writeValueAsString(data)
                } catch (e: AttachmentProblem) {
                    return result("result", mapOf("isError" to true, "content" to listOf(mapOf("type" to "text", "text" to e.reason))))
                } catch (e: AiInboundTriageException) {
                    return result("result", mapOf("isError" to true, "content" to listOf(mapOf("type" to "text", "text" to "${e.code}: ${e.message}"))))
                } catch (_: Exception) {
                    return result("result", mapOf("isError" to true, "content" to listOf(mapOf("type" to "text",
                        "text" to "无法完成请求，请检查参数并重新搜索、读取最新上下文。请勿猜测邮件或重复保存。"))))
                }
                mapOf("content" to listOf(mapOf("type" to "text", "text" to output)))
            }
            else -> return error(-32601, "Method not found")
        }
        return result("result", body)
    }
}
