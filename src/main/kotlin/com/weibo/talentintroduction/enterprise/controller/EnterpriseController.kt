package com.weibo.talentintroduction.enterprise.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.enterprise.domain.EnterpriseBatchTagsRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseBatchTagsResponse
import com.weibo.talentintroduction.enterprise.domain.EnterpriseImportResult
import com.weibo.talentintroduction.enterprise.domain.EnterpriseListResponse
import com.weibo.talentintroduction.enterprise.domain.EnterpriseUpsertRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseView
import com.weibo.talentintroduction.enterprise.domain.EnterpriseWordCloudGenerateRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseWordCloudGenerateResponse
import com.weibo.talentintroduction.enterprise.service.EnterpriseService
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import javax.servlet.http.HttpServletRequest

@RestController
@RequestMapping("/api/enterprises")
class EnterpriseController(
    private val enterpriseService: EnterpriseService
) {

    @GetMapping
    fun list(
        request: HttpServletRequest,
        @RequestParam(required = false) province: String?,
        @RequestParam(required = false) city: String?,
        @RequestParam(required = false) district: String?,
        @RequestParam(required = false) tag: String?,
        @RequestParam(required = false) term: String?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) cooperationStatus: String?,
        @RequestParam(defaultValue = "false") hideNonCooperative: Boolean,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int
    ): EnterpriseListResponse {
        requireAdminActor(request)
        return enterpriseService.list(
            province = province,
            city = city,
            district = district,
            tag = tag,
            term = term,
            q = q,
            cooperationStatus = cooperationStatus,
            hideNonCooperative = hideNonCooperative,
            page = page,
            size = size
        )
    }

    @GetMapping("/{id}")
    fun detail(
        request: HttpServletRequest,
        @PathVariable id: Long
    ): EnterpriseView {
        requireAdminActor(request)
        return enterpriseService.getById(id)
    }

    @PostMapping
    fun create(
        request: HttpServletRequest,
        @RequestBody body: EnterpriseUpsertRequest
    ): EnterpriseView {
        requireAdminActor(request)
        return enterpriseService.create(body)
    }

    @PutMapping("/{id}")
    fun update(
        request: HttpServletRequest,
        @PathVariable id: Long,
        @RequestBody body: EnterpriseUpsertRequest
    ): EnterpriseView {
        requireAdminActor(request)
        return enterpriseService.update(id, body)
    }

    @DeleteMapping("/{id}")
    fun delete(
        request: HttpServletRequest,
        @PathVariable id: Long
    ): Map<String, Any> {
        requireAdminActor(request)
        enterpriseService.delete(id)
        return mapOf("deleted" to true, "id" to id)
    }

    @PostMapping("/batch-tags")
    fun batchTags(
        request: HttpServletRequest,
        @RequestBody body: EnterpriseBatchTagsRequest
    ): EnterpriseBatchTagsResponse {
        requireAdminActor(request)
        return enterpriseService.batchUpdateTags(body)
    }

    @PostMapping("/generate-word-cloud")
    fun generateWordCloudForDraft(
        request: HttpServletRequest,
        @RequestBody body: EnterpriseWordCloudGenerateRequest
    ): EnterpriseWordCloudGenerateResponse {
        requireAdminActor(request)
        return enterpriseService.generateWordCloud(null, body)
    }

    @PostMapping("/{id}/generate-word-cloud")
    fun generateWordCloud(
        request: HttpServletRequest,
        @PathVariable id: Long,
        @RequestBody(required = false) body: EnterpriseWordCloudGenerateRequest?
    ): EnterpriseWordCloudGenerateResponse {
        requireAdminActor(request)
        return enterpriseService.generateWordCloud(id, body)
    }

    @GetMapping("/export.xlsx")
    fun exportExcel(
        request: HttpServletRequest,
        @RequestParam(required = false) ids: List<Long>?,
        @RequestParam(required = false) province: String?,
        @RequestParam(required = false) city: String?,
        @RequestParam(required = false) district: String?,
        @RequestParam(required = false) tag: String?,
        @RequestParam(required = false) term: String?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) cooperationStatus: String?,
        @RequestParam(defaultValue = "false") hideNonCooperative: Boolean
    ): ResponseEntity<ByteArray> {
        requireAdminActor(request)
        val bytes = enterpriseService.exportExcel(
            ids = ids,
            province = province,
            city = city,
            district = district,
            tag = tag,
            term = term,
            q = q,
            cooperationStatus = cooperationStatus,
            hideNonCooperative = hideNonCooperative
        )
        val filename = "企业库清单_${LocalDate.now()}.xlsx"
        return excelResponse(bytes, filename)
    }

    @GetMapping("/import-template.xlsx")
    fun downloadImportTemplate(request: HttpServletRequest): ResponseEntity<ByteArray> {
        requireAdminActor(request)
        val bytes = enterpriseService.exportTemplate()
        return excelResponse(bytes, "企业库导入模板.xlsx")
    }

    @PostMapping("/import", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun importExcel(
        request: HttpServletRequest,
        @RequestParam("file") file: MultipartFile,
        @RequestParam(defaultValue = "false") updateExisting: Boolean
    ): EnterpriseImportResult {
        requireAdminActor(request)
        if (file.isEmpty) throw IllegalArgumentException("上传的 Excel 文件不能为空")
        val label = file.originalFilename?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
        return file.inputStream.use { enterpriseService.importExcel(it, updateExisting, label) }
    }

    private fun excelResponse(bytes: ByteArray, filename: String): ResponseEntity<ByteArray> {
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
