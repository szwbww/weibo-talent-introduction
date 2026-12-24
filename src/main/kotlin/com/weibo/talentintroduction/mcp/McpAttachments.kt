package com.weibo.talentintroduction.mcp

import com.weibo.talentintroduction.mail.service.*
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile

class AttachmentProblem(val reason: String) : IllegalArgumentException(reason)

data class AttachmentPlan(
    val existing: List<MailReplyDraftAttachmentItem>,
    val builtin: BuiltinAttachmentOption?,
    val requiredNames: List<String>,
    val minimumFiles: Int,
    val calendarFilename: String? = null,
    val requiresCalendar: Boolean = false
) {
    val fileNames = existing.map { it.filename } + listOfNotNull(builtin?.filename)
    val names = fileNames + listOfNotNull(calendarFilename)
    // A multi-word filename in prose may only yield its last token.
    fun missingFrom(files: List<String>) = requiredNames.filterNot { name ->
        files.any { it.equals(name,true) || it.endsWith(" $name",true) }
    }
    fun warningFor(files: List<String>, hasCalendar: Boolean): String {
        val missing = missingFrom(files)
        val parts = buildList {
            if (missing.isNotEmpty()) add("请在审核页添加文件 " + missing.joinToString())
            if (requiresCalendar && !hasCalendar) add("正文提及日历邀请，请补充会议时间与 Zoom 链接以生成日历附件。")
            if (isEmpty() && files.size < minimumFiles) add("正文提及附件，请在审核页补齐文件（至少 ${minimumFiles} 个）。")
        }
        return parts.joinToString(" ")
    }
    val warning = warningFor(names, calendarFilename != null)
}

@Service
class McpAttachments(private val builtins: BuiltinAttachmentService, private val outbound: OutboundAttachmentService) {
    private val filename = Regex("""(?i)(?<![\w.-])[\w-]+(?:\.[\w-]+)*\.(?:pdf|pptx?|docx?|xlsx?|zip)\b""")
    private val positive = Regex("""(?i)\b(?:attached|attaching|enclosed|enclosing|the attachments?|we attach|i attach)\b""")
    private val historical = Regex("""(?i)\b(?:previously|earlier|previous|already sent|sent before|you attached|you have attached|your attachment|your attached|received|did you receive|not attached|no attachment|will attach|can attach|without attachment)\b""")

    private val overview = Regex("""(?i)\b(?:qiming (?:program )?(?:overview|information|brochure|pdf)|program (?:overview|brochure|information))\b""")
    private val calendarMention = Regex("""(?i)(?:\b(?:calendar\s+(?:invite|invitation|event|file|attachment)|ics\s+file)\b|\.ics\b)""")

    fun plan(contact: Long, content: MailReplyDraftContent, requested: Boolean?,
             calendarFilename: String? = null): AttachmentPlan {
        val old = content.context.outboundAttachmentDraft?.items.orEmpty()
        if (old.any { it.state != "ready" }) throw AttachmentProblem("请先在收发件箱处理不可用的草稿附件。")
        val claims = content.text.split(Regex("""(?<=[.!?])\s+|\n"""))
            .filter { positive.containsMatchIn(it) && !historical.containsMatchIn(it) }
        val names = claims.flatMap { sentence -> filename.findAll(sentence).map { it.value } }.distinct()
        val qiming = names.any { it.equals("Qiming_Program_Information.pdf",true) }
        val include = requested ?: (qiming || (names.isEmpty() && claims.any { overview.containsMatchIn(it) }))
        val builtin = if (include) {
            builtins.list(contact).single { it.id == "qiming-program-information-v1" }
                .takeUnless { file -> old.any { it.filename.equals(file.filename,true) } }
        } else null
        val requiresCalendar = claims.any { calendarMention.containsMatchIn(it) }
        val minimum = when {
            claims.isEmpty() -> 0
            claims.any { Regex("""(?i)\b(?:two attachments|two attached|attached two|both attachments)\b""").containsMatchIn(it) } -> 2
            else -> 1
        }
        return AttachmentPlan(old,builtin,names,minimum,calendarFilename,requiresCalendar)
    }

    // Only the authenticated review form can supply file bytes. MCP cannot open paths or URLs.
    fun apply(contact: Long, request: MailReplyDraftSaveRequest, plan: AttachmentPlan,
              files: List<MultipartFile>, effectiveCalendarFilename: String? = plan.calendarFilename): MailReplyDraftSaveRequest {
        val uploads = files.filterNot { it.isEmpty && it.originalFilename.isNullOrBlank() }
        val names = uploads.map { normalizeOutboundFileName(it.originalFilename) }
        val allFiles = plan.fileNames + names
        val all = allFiles + listOfNotNull(effectiveCalendarFilename)
        if (allFiles.size > MAX_FILES || uploads.any { it.size !in 1..MAX_FILE_BYTES } ||
            plan.existing.sumOf { it.byteLength } + (plan.builtin?.byteLength ?: 0L) + uploads.sumOf { it.size } > MAX_TOTAL_BYTES)
            throw AttachmentProblem("附件最多 10 个，单个非空且不超过 10 MB，总计不超过 20 MB。")
        if (names.distinctBy { it.lowercase() }.size != names.size || names.any { n -> plan.fileNames.any { it.equals(n,true) } })
            throw AttachmentProblem("请去掉重复选择的同名文件。")
        val warning = plan.warningFor(all, effectiveCalendarFilename != null)
        if (warning.isNotEmpty())
            throw AttachmentProblem(warning)
        if (uploads.isEmpty() && plan.builtin == null) return request

        val added = buildList {
            plan.builtin?.let { add(builtins.add(contact,it.id,OWNER)) }
            uploads.forEach { file ->
                add(file.inputStream.use { outbound.upload(contact,OWNER,file.originalFilename,file.contentType,it) })
            }
        }.map { MailReplyDraftAttachmentItem(it.id,"ready",it.id,it.filename,it.contentType,it.byteLength,it.sha256) }
        val ctx = request.content.context
        val attachments = MailReplyDraftAttachments((ctx.outboundAttachmentDraft?.revision ?: 0L) + 1,plan.existing + added)
        return request.copy(content=request.content.copy(context=ctx.copy(outboundAttachmentDraft=attachments)))
    }
}
