package com.weibo.talentintroduction.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.*
import org.springframework.web.bind.annotation.*
import javax.servlet.http.HttpServletRequest

val toolScopes = mapOf("search_experts" to listOf("expert.read"), "get_reply_context" to listOf("expert.read","mail.read"),
    "get_knowledge" to listOf("knowledge.read"), "preview_draft" to listOf("expert.read","mail.read","draft.preview"))

@RestController
@ConditionalOnProperty(name = ["qingfei-mcp.enabled"], havingValue = "true")
class McpController(private val grants: McpGrants, private val tools: McpTools, private val mapper: ObjectMapper) {
    private fun tool(name: String, description: String, vararg fields: String) = mapOf(
        "name" to name, "description" to description,
        "inputSchema" to mapOf("type" to "object","additionalProperties" to false,
            "required" to fields.filterNot { it == "page" || it == "attachQiming" || it == "meeting" || it == "recommendedSendTime" },
            "properties" to fields.associateWith {
                when(it) {
                    "attachQiming" -> mapOf("type" to "boolean","description" to "Attach the built-in Qiming PDF to this reply only.")
                    "meeting" -> mapOf("type" to "object","additionalProperties" to false,
                        "required" to listOf("zoneId","startLocal","endLocal","zoomUrl"),
                        "description" to "Optional Zoom meeting calendar (.ics) invitation for inbound reply drafts only. Server renders the official MEETING_INVITATION template block.",
                        "properties" to mapOf(
                            "zoneId" to mapOf("type" to "string","description" to "IANA timezone ID or UTC, e.g. Asia/Shanghai or Europe/Budapest."),
                            "startLocal" to mapOf("type" to "string","description" to "Meeting start local time in zoneId, format YYYY-MM-DDTHH:mm."),
                            "endLocal" to mapOf("type" to "string","description" to "Meeting end local time in zoneId, format YYYY-MM-DDTHH:mm."),
                            "zoomUrl" to mapOf("type" to "string","description" to "Valid Zoom meeting URL (https://*.zoom.us/j/... or /my/...)."),
                            "mode" to mapOf("type" to "string","enum" to listOf("replace","append"),"description" to "replace (default): use server MEETING_INVITATION template as draft body; append: keep custom body above and append the server meeting block below.")
                        ))
                    "recommendedSendTime" -> mapOf("type" to "object","additionalProperties" to false,
                        "required" to listOf("beijingTime","localTime"),
                        "description" to "Optional recommended send time inferred from conversation history, expert timezone and local holidays.",
                        "properties" to mapOf(
                            "beijingTime" to mapOf("type" to "string","description" to "Recommended Beijing time, e.g. 12-28（周一）16:00."),
                            "localTime" to mapOf("type" to "string","description" to "Corresponding expert local time with city/zone, e.g. 12-28（周一）09:00（贝尔格莱德）."),
                            "reason" to mapOf("type" to "string","description" to "Optional brief rationale.")
                        ))
                    "page" -> mapOf("type" to "integer","minimum" to 0)
                    "section" -> mapOf("type" to "string","enum" to listOf("rules","qa","examples"))
                    else -> mapOf("type" to "string")
                }
            }))
    private val catalog = listOf(
        tool("search_experts","按姓名或邮箱搜索专家。页码从 0 开始，重名先确认。","query","page"),
        tool("get_reply_context","用选中专家的 handle 查看完整历史、附件名称和草稿。","handle"),
        tool("get_knowledge","每次拟稿前分别读取 rules、qa、examples。","section"),
        tool("preview_draft","用最新 contextId 生成英文预览，向用户展示 reviewUrl，未保存。需要启明 PDF 时传 attachQiming=true；需附 Zoom 会议日历邀请（.ics）时传 meeting；可根据历史对话和专家所在地假期传 recommendedSendTime（beijingTime、localTime、可选 reason）；其他附件由本人在审核页上传。","contextId","subject","body","attachQiming","meeting","recommendedSendTime"))
    private val versions = listOf("2025-11-25","2025-06-18","2025-03-26")

    @PostMapping("/mcp", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun rpc(req: HttpServletRequest, @RequestBody msg: JsonNode): ResponseEntity<*> {
        val origin = req.getHeader("Origin")
        if (origin != null && origin !in listOf(grants.origin,"https://gemini.google.com")) return ResponseEntity.status(403).build<Void>()
        val auth = req.getHeader("Authorization").orEmpty()
        val grant = auth.takeIf { it.startsWith("Bearer ",true) }?.let { grants.bearer(it.substring(7)) }
            ?: return ResponseEntity.status(401).header("WWW-Authenticate",
                """Bearer resource_metadata="${grants.metadataUrl}", scope="${permissions.joinToString(" ")}""""
            ).build<Void>()
        val id = msg.get("id")
        fun result(key: String, value: Any) = ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(mapOf("jsonrpc" to "2.0","id" to (id ?: mapper.nullNode()),key to value))
        fun error(code: Int, message: String) = result("error",mapOf("code" to code,"message" to message))
        if (msg.path("jsonrpc").asText() != "2.0" || !msg.path("method").isTextual ||
            (id != null && !id.isTextual && !id.isIntegralNumber)) return error(-32600,"Invalid request")
        if (id == null) return ResponseEntity.accepted().build<Void>()
        val p = msg.path("params")
        val body: Any = when(msg.path("method").asText()) {
            "initialize" -> mapOf("protocolVersion" to (p.path("protocolVersion").asText().takeIf { it in versions } ?: versions.first()),
                "serverInfo" to mapOf("name" to "qingfei-expert-reply","version" to "1.0.0"),
                "capabilities" to mapOf("tools" to mapOf("listChanged" to false)), "instructions" to FLOW)
            "ping" -> emptyMap<String,String>()
            "tools/list" -> mapOf("tools" to catalog.filter { grant.scopes.containsAll(toolScopes.getValue(it["name"].toString())) })
            "tools/call" -> {
                val name = p.path("name").asText()
                val required = toolScopes[name] ?: return error(-32602,"Unknown tool")
                if (!grant.scopes.containsAll(required)) return ResponseEntity.status(403).build<Void>()
                val output = try {
                    val data = tools.call(grant,name,p.path("arguments"))
                    if (data is String) data else mapper.writeValueAsString(data)
                } catch (e: AttachmentProblem) {
                    return result("result",mapOf("isError" to true,"content" to listOf(mapOf("type" to "text","text" to e.reason))))
                } catch (_: Exception) {
                    return result("result",mapOf("isError" to true,"content" to listOf(mapOf("type" to "text",
                        "text" to "无法完成请求，请检查参数并重新搜索、读取最新上下文。请勿猜测邮件或重复保存。"))))
                }
                mapOf("content" to listOf(mapOf("type" to "text","text" to output)))
            }
            else -> return error(-32601,"Method not found")
        }
        return result("result",body)
    }
}
