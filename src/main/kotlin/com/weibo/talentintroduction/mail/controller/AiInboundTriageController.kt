package com.weibo.talentintroduction.mail.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.common.controller.ApiErrorResponse
import com.weibo.talentintroduction.mail.service.AiInboundTriageException
import com.weibo.talentintroduction.mail.service.AiInboundTriageService
import com.weibo.talentintroduction.mail.service.ApplyAiInboundTriageRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import javax.servlet.http.HttpServletRequest

@RestController
@RequestMapping("/api/mail/mailbox")
class AiInboundTriageController(
    private val service: AiInboundTriageService
) {
    @GetMapping("/ai-triage/pending")
    fun listPending(
        request: HttpServletRequest,
        @RequestParam(defaultValue = "10") limit: Int,
        @RequestParam(defaultValue = "true") unprocessedOnly: Boolean
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return ResponseEntity.ok(service.listPendingForTriage(username, limit, unprocessedOnly))
    }

    @GetMapping("/conversations/{contactId}/ai-triage", "/ai-triage/conversations/{contactId}")
    fun getConversationTriage(
        request: HttpServletRequest,
        @PathVariable contactId: Long,
        @RequestParam(required = false) processingId: Long?
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        val record = service.getForConversation(username, contactId, processingId)
        return ResponseEntity.ok(mapOf("item" to record))
    }

    @PostMapping("/conversations/{contactId}/ai-triage")
    fun applyConversationTriage(
        request: HttpServletRequest,
        @PathVariable contactId: Long,
        @RequestBody body: ApplyAiInboundTriageRequest
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return ResponseEntity.ok(service.applyTriage(username, "MAILBOT", contactId, body))
    }

    @ExceptionHandler(AiInboundTriageException::class)
    fun handleTriageException(ex: AiInboundTriageException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(ex.status).body(ApiErrorResponse(code = ex.code, message = ex.message, detail = null))

    private fun sessionUsername(request: HttpServletRequest): String? =
        (request.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun unauthorized(): ResponseEntity<Any> =
        ResponseEntity.status(HttpStatus.UNAUTHORIZED)
            .body(ApiErrorResponse(code = "UNAUTHORIZED", message = "未登录", detail = null))
}
