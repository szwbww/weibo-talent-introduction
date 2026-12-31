package com.weibo.talentintroduction.expert.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadAccessDeniedException
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.common.controller.ApiErrorResponse
import com.weibo.talentintroduction.expert.domain.ExpertPriorityManualOverrides
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import com.weibo.talentintroduction.expert.service.ExpertPriorityScoreService
import com.weibo.talentintroduction.mail.service.ExpertMailReadAccessService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import javax.servlet.http.HttpServletRequest

@RestController
@RequestMapping("/api/experts/priority-scores")
class ExpertPriorityScoreController(
    private val scoreService: ExpertPriorityScoreService,
    private val readAccessService: ExpertMailReadAccessService,
    private val jdbc: NamedParameterJdbcTemplate
) {
    @GetMapping("/willing-enterprises")
    fun listWillingEnterprises(request: HttpServletRequest): ResponseEntity<Any> {
        sessionUsername(request) ?: return unauthorized()
        return ResponseEntity.ok(mapOf("items" to scoreService.listWillingEnterpriseOptions()))
    }

    @GetMapping("/by-contact/{contactId}")
    fun getByContact(
        request: HttpServletRequest,
        @PathVariable contactId: Long
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        if (MailReadOnlyPolicy.isReader(username) && !readAccessService.accessLevel(contactId).canRead) {
            throw MailReadAccessDeniedException(MailReadOnlyPolicy.MAIL_READ_FORBIDDEN, "无权查看该专家评分")
        }
        val detail = scoreService.getDetailByContactId(contactId)
            ?: return ResponseEntity.ok(mapOf("scored" to false, "detail" to null))
        return ResponseEntity.ok(mapOf("scored" to true, "detail" to detail))
    }

    @GetMapping("/{expertKey}")
    fun getByExpertKey(
        request: HttpServletRequest,
        @PathVariable expertKey: String,
        @RequestParam(required = false) contactId: Long?
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        if (MailReadOnlyPolicy.isReader(username)) {
            requireReaderAccessByExpertKey(username, expertKey, contactId)
        }
        val detail = scoreService.getDetailByExpertKey(expertKey, contactId)
            ?: return ResponseEntity.ok(mapOf("scored" to false, "detail" to null))
        return ResponseEntity.ok(mapOf("scored" to true, "detail" to detail))
    }

    @PutMapping("/{expertKey}/overrides")
    fun saveOverrides(
        request: HttpServletRequest,
        @PathVariable expertKey: String,
        @RequestBody(required = false) overrides: ExpertPriorityManualOverrides?
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        MailReadOnlyPolicy.requireAdmin(username)
        val detail = scoreService.saveManualOverrides(expertKey, overrides, username)
        return ResponseEntity.ok(mapOf("scored" to true, "detail" to detail))
    }

    @PostMapping("/{expertKey}/recalculate")
    fun recalculateOne(
        request: HttpServletRequest,
        @PathVariable expertKey: String,
        @RequestParam(required = false) contactId: Long?,
        @RequestParam(defaultValue = "false") backfillResearchAbility: Boolean
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        MailReadOnlyPolicy.requireAdmin(username)
        val detail = scoreService.recalculateByExpertKey(
            expertKey = expertKey,
            contactId = contactId,
            source = "MANUAL_RECALC",
            actor = username,
            backfillResearchAbility = backfillResearchAbility
        )
        return ResponseEntity.ok(mapOf("scored" to true, "detail" to detail))
    }

    @PostMapping("/recalculate-all")
    fun recalculateAll(
        request: HttpServletRequest,
        @RequestParam(defaultValue = "true") backfillResearchAbility: Boolean
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        MailReadOnlyPolicy.requireAdmin(username)
        val result = scoreService.recalculateFollowUpPool(
            backfillResearchAbility = backfillResearchAbility,
            actor = username
        )
        return ResponseEntity.ok(result)
    }

    @ExceptionHandler(MailReadAccessDeniedException::class)
    fun handleForbidden(ex: MailReadAccessDeniedException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiErrorResponse(ex.code, ex.message ?: "无权限", null))

    @ExceptionHandler(IllegalArgumentException::class)
    fun handleBadRequest(ex: IllegalArgumentException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.badRequest().body(ApiErrorResponse("INVALID_REQUEST", ex.message ?: "请求参数无效", null))

    private fun requireReaderAccessByExpertKey(username: String, expertKey: String, contactId: Long?) {
        if (contactId != null && contactId > 0) {
            if (!readAccessService.accessLevel(contactId).canRead) {
                throw MailReadAccessDeniedException(MailReadOnlyPolicy.MAIL_READ_FORBIDDEN, "无权查看该专家评分")
            }
            return
        }
        val normalized = ExpertIdNormalizer.normalize(expertKey)
        val count = jdbc.queryForObject(
            """
            SELECT COUNT(*)
              FROM expert_contact ec
              JOIN expert_mail_read_access a ON a.expert_contact_id = ec.id
             WHERE a.username = :username
               AND UPPER(TRIM(ec.orcid_id)) = UPPER(:key)
            """.trimIndent(),
            MapSqlParameterSource("username", username).addValue("key", normalized),
            Long::class.java
        ) ?: 0L
        if (count == 0L) {
            throw MailReadAccessDeniedException(MailReadOnlyPolicy.MAIL_READ_FORBIDDEN, "无权查看该专家评分")
        }
    }

    private fun sessionUsername(request: HttpServletRequest): String? =
        (request.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun unauthorized(): ResponseEntity<Any> =
        ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiErrorResponse("UNAUTHORIZED", "请先登录", null))
}
