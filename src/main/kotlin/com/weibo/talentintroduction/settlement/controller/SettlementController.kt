package com.weibo.talentintroduction.settlement.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.settlement.domain.SettlementStatementSummary
import com.weibo.talentintroduction.settlement.domain.SettlementStatementView
import com.weibo.talentintroduction.settlement.domain.UpdateSettlementMaterialRequest
import com.weibo.talentintroduction.settlement.domain.UpdateSettlementMeetingRequest
import com.weibo.talentintroduction.settlement.domain.UpdateStatementNoteRequest
import com.weibo.talentintroduction.settlement.service.SettlementExcelExporter
import com.weibo.talentintroduction.settlement.service.SettlementService
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets
import javax.servlet.http.HttpServletRequest

@RestController
@RequestMapping("/api/settlement")
class SettlementController(
    private val settlementService: SettlementService,
    private val excelExporter: SettlementExcelExporter
) {
    @GetMapping("/statements")
    fun listStatements(
        request: HttpServletRequest,
        @RequestParam(required = false) roleCode: String?,
        @RequestParam(required = false) periodType: String?
    ): List<SettlementStatementSummary> {
        requireAdminActor(request)
        return settlementService.listStatements(roleCode, periodType)
    }

    @GetMapping("/statement")
    fun getOrSyncStatement(
        request: HttpServletRequest,
        @RequestParam(required = false) roleCode: String?,
        @RequestParam(required = false) periodType: String?,
        @RequestParam(required = false) periodKey: String?
    ): SettlementStatementView {
        val actor = requireAdminActor(request)
        return settlementService.getOrSyncStatement(roleCode, periodType, periodKey, actor)
    }

    @GetMapping("/statements/{statementId}")
    fun getStatementById(
        request: HttpServletRequest,
        @PathVariable statementId: Long
    ): SettlementStatementView {
        requireAdminActor(request)
        return settlementService.getStatementById(statementId)
    }

    @PutMapping("/statements/{statementId}/meetings/{eventId}")
    fun updateMeetingItem(
        request: HttpServletRequest,
        @PathVariable statementId: Long,
        @PathVariable eventId: Long,
        @RequestBody body: UpdateSettlementMeetingRequest
    ): SettlementStatementView {
        val actor = requireAdminActor(request)
        return settlementService.updateMeetingItem(statementId, eventId, body, actor)
    }

    @PutMapping("/statements/{statementId}/materials/{expertContactId}")
    fun updateMaterialItem(
        request: HttpServletRequest,
        @PathVariable statementId: Long,
        @PathVariable expertContactId: Long,
        @RequestBody body: UpdateSettlementMaterialRequest
    ): SettlementStatementView {
        val actor = requireAdminActor(request)
        return settlementService.updateMaterialItem(statementId, expertContactId, body, actor)
    }

    @PutMapping("/statements/{statementId}/note")
    fun updateStatementNote(
        request: HttpServletRequest,
        @PathVariable statementId: Long,
        @RequestBody body: UpdateStatementNoteRequest
    ): SettlementStatementView {
        requireAdminActor(request)
        return settlementService.updateStatementNote(statementId, body.note)
    }

    @PostMapping("/statements/{statementId}/confirm")
    fun confirmStatement(
        request: HttpServletRequest,
        @PathVariable statementId: Long
    ): SettlementStatementView {
        val actor = requireAdminActor(request)
        return settlementService.confirmStatement(statementId, actor)
    }

    @PostMapping("/statements/{statementId}/reopen")
    fun reopenStatement(
        request: HttpServletRequest,
        @PathVariable statementId: Long
    ): SettlementStatementView {
        requireAdminActor(request)
        return settlementService.reopenStatement(statementId)
    }

    @PostMapping("/statements/{statementId}/mark-paid")
    fun markPaid(
        request: HttpServletRequest,
        @PathVariable statementId: Long
    ): SettlementStatementView {
        val actor = requireAdminActor(request)
        return settlementService.markPaid(statementId, actor)
    }

    @GetMapping("/statements/{statementId}/export.xlsx")
    fun exportExcel(
        request: HttpServletRequest,
        @PathVariable statementId: Long
    ): ResponseEntity<ByteArray> {
        requireAdminActor(request)
        val view = settlementService.getStatementById(statementId)
        val bytes = excelExporter.export(view)
        val filename = "对账单_${view.roleCode}_${view.periodKey}.xlsx"
        val headers = HttpHeaders().apply {
            contentType = MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            contentDisposition = ContentDisposition.attachment()
                .filename(filename, StandardCharsets.UTF_8)
                .build()
        }
        return ResponseEntity.ok().headers(headers).body(bytes)
    }

    private fun requireAdminActor(request: HttpServletRequest): String {
        val actor = (request.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String)
            ?.takeIf { it.isNotBlank() }
        MailReadOnlyPolicy.requireAdmin(actor)
        return actor!!
    }
}
