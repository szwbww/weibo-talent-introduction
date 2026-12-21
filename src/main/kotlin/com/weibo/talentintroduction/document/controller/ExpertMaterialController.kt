package com.weibo.talentintroduction.document.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.document.service.ExpertMaterialArchiveService
import com.weibo.talentintroduction.document.service.MaterialArchiveException
import com.weibo.talentintroduction.document.service.AttachmentTransferQueueFullException
import com.weibo.talentintroduction.document.service.ExpertMaterialPage
import com.weibo.talentintroduction.document.service.ExpertMaterialService
import com.weibo.talentintroduction.document.service.ManualExpertMaterialUploadResponse
import com.weibo.talentintroduction.document.service.ManualExpertMaterialUploadService
import com.weibo.talentintroduction.document.service.MaterialNotReadyException
import com.weibo.talentintroduction.document.service.MaterialTransferBatchResponse
import com.weibo.talentintroduction.document.service.ReconcileResult
import com.weibo.talentintroduction.mail.controller.MailboxAttachmentController
import com.weibo.talentintroduction.mail.service.OutboundAttachmentException
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.DeleteMapping
import com.weibo.talentintroduction.document.service.MaterialFileService
import com.weibo.talentintroduction.document.service.MaterialFileEdit
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.multipart.MultipartFile
import javax.servlet.http.HttpServletRequest
import javax.servlet.http.HttpServletResponse
import java.io.IOException
import java.nio.file.Files

@RestController
@RequestMapping("/api/expert-contacts/{contactId}/materials")
class ExpertMaterialController(
    private val service: ExpertMaterialService,
    // 手动材料上传（V130）：可空默认值只让既有直接构造（standalone / @WebMvcTest 切片）
    // 零改动；Spring 运行时按主构造器完整注入，端点入口显式拒绝未接线的情况，
    // 绝不静默放行（与 OutboundAttachmentController 同款先例）。
    private val uploadService: ManualExpertMaterialUploadService? = null,
    private val archiveService: ExpertMaterialArchiveService? = null,
    private val fileService: MaterialFileService? = null
) {
    @PostMapping("/download-zip")
    fun downloadZip(
        @PathVariable contactId: Long,
        @RequestBody request: MaterialArchiveRequest,
        response: HttpServletResponse
    ) {
        val archive = archiveService ?: throw IllegalStateException("材料打包服务未接线")
        try {
            val ids = request.attachmentIds.map { requireNotNull(it) { "附件 ID 必须为正整数" } }
            archive.withArchive(contactId, ids, request.groupedByCategory) { prepared ->
                response.contentType = "application/zip"
                response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.attachment().filename(prepared.fileName).build().toString())
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
                response.setContentLengthLong(prepared.fileSize)
                Files.newInputStream(prepared.path).use { input -> input.copyTo(response.outputStream) }
                response.flushBuffer()
            }
        } catch (ex: IOException) {
            // Once bytes have been sent, a disconnect cannot be answered with a second JSON body.
            if (!response.isCommitted) {
                response.reset()
                throw MaterialArchiveException.failed(ex)
            }
        }
    }

    /**
     * GET 绝无 IMAP/下载入队/审核写：只做参数化只读查询 + 本地文件核验。
     */
    @GetMapping
    fun listMaterials(
        @PathVariable contactId: Long,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "10") size: Int,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) source: String?,
        @RequestParam(required = false) sourceId: Long?,
        @RequestParam(required = false) state: String?,
        @RequestParam(defaultValue = "ORIGINAL") mode: String = "ORIGINAL",
        @RequestParam(required = false) tag: String? = null,
        @RequestParam(required = false) category: String? = null
    ): ExpertMaterialPage = service.listMaterials(contactId, page, size, q, source, sourceId, state, mode, tag, category)

    @PutMapping("/{attachmentId}/info")
    fun editFile(@PathVariable contactId: Long, @PathVariable attachmentId: Long, @RequestBody request: MaterialFileEdit): Map<String, Boolean> {
        requireNotNull(fileService).edit(contactId, attachmentId, request)
        return mapOf("saved" to true)
    }
    @DeleteMapping("/{attachmentId}")
    fun deleteFile(@PathVariable contactId: Long, @PathVariable attachmentId: Long, @RequestParam(defaultValue = "false") cascade: Boolean): Map<String, Boolean> {
        requireNotNull(fileService).delete(contactId, attachmentId, cascade)
        return mapOf("deleted" to true)
    }
    @PostMapping("/{attachmentId}/restore")
    fun restoreFile(@PathVariable contactId: Long, @PathVariable attachmentId: Long): Map<String, Boolean> {
        requireNotNull(fileService).restore(contactId, attachmentId)
        return mapOf("restored" to true)
    }
    @PostMapping("/{attachmentId}/parse")
    fun parseFile(@PathVariable contactId: Long, @PathVariable attachmentId: Long): Map<String, Int> = requireNotNull(fileService).parse(contactId, attachmentId)

    /**
     * 显式请求下载：Session 登录（AuthInterceptor 之外再取 username 作 requested_by）
     * + 逐 ID 归属先全量校验；任一外来 ID 整批拒绝；容量耗尽 429。
     */
    @PostMapping("/transfers")
    fun requestTransfers(
        @PathVariable contactId: Long,
        @RequestBody request: TransferRequest,
        servletRequest: HttpServletRequest
    ): ResponseEntity<MaterialTransferBatchResponse> {
        val session = servletRequest.getSession(false)
        val username = session?.getAttribute(AuthSessionKeys.USERNAME) as? String
            ?: throw IllegalArgumentException("未登录")
        val response = service.requestTransfers(contactId, request.attachmentIds, username)
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response)
    }

    /**
     * 手动材料上传（V130/I-2）：一次请求一个文件，成功 201。
     *
     * 身份只取会话 `AuthSessionKeys.USERNAME`（不接受客户端 uploadedBy）；未登录在到达本
     * controller 之前由 AuthInterceptor 固定 401。multipart 解析期超限由容器抛
     * `MaxUploadSizeExceededException` → `GlobalExceptionHandler` 固定 413；业务上限
     * 104857600 字节由服务按实际读入字节计数后抛 `OutboundAttachmentException.payloadTooLarge`
     * （同样 413 + `code=PAYLOAD_TOO_LARGE`，且响应不含任何磁盘路径）。`file` 字段用
     * `required = false` 自行判缺：缺失返回 400 业务文案，而不是让
     * `MissingServletRequestPartException` 落到通用 catch(Exception) → 500。
     */
    @PostMapping("/uploads")
    fun uploadMaterial(
        @PathVariable contactId: Long,
        @RequestParam(name = "file", required = false) file: MultipartFile?,
        servletRequest: HttpServletRequest
    ): ResponseEntity<ManualExpertMaterialUploadResponse> {
        val session = servletRequest.getSession(false)
        val username = session?.getAttribute(AuthSessionKeys.USERNAME) as? String
            ?: throw IllegalArgumentException("未登录")
        val upload = uploadService
            ?: throw IllegalStateException("手动材料上传服务未接线")
        // 0 字节文件是合法材料，因此只判字段缺失，不判 part 是否为空。
        val part = file ?: throw OutboundAttachmentException.badRequest("缺少 multipart 字段 file")
        val response = part.inputStream.use { stream ->
            upload.upload(contactId, username, part.originalFilename, part.contentType, stream)
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(response)
    }

    /** 显式历史修复：dryRun 只返回候选不写库；apply 幂等补缺 ExpertDocument。 */
    @PostMapping("/reconcile")
    fun reconcile(
        @PathVariable contactId: Long,
        @RequestBody request: ReconcileRequest
    ): ReconcileResult {
        requireNotNull(request.dryRun) { "dryRun is required" }
        return if (request.dryRun) {
            service.reconcileDryRun(contactId)
        } else {
            service.reconcileApply(contactId)
        }
    }
}

data class TransferRequest(
    val attachmentIds: List<Long>
)

data class MaterialArchiveRequest(
    val attachmentIds: List<Long?>,
    val groupedByCategory: Boolean = false
)

data class ReconcileRequest(
    val dryRun: Boolean? = null
)

data class MaterialNotReadyResponse(
    val code: String = "MATERIAL_NOT_READY",
    val attachmentId: Long,
    val state: String?,
    val message: String
)

data class TransferQueueFullResponse(
    val code: String = "TRANSFER_QUEUE_FULL",
    val message: String
)

/**
 * 只作用于新材料控制器 + 既有三个文件控制器的高优先级 advice：
 * MaterialNotReadyException → 409 MATERIAL_NOT_READY；传输容量 → 429。
 * 不能依赖 GlobalExceptionHandler（其 catch(Exception) 会把裸异常变 500），
 * 故本 advice 必须 @Order(HIGHEST_PRECEDENCE) 抢在全局 advice 前。
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(
    assignableTypes = [
        ExpertMaterialController::class,
        ExpertDocumentBrowseController::class,
        ExpertDocumentAnalysisController::class,
        MailboxAttachmentController::class
    ]
)
class ExpertMaterialHttpExceptionAdvice {
    @ExceptionHandler(MaterialArchiveException::class)
    fun handleArchive(ex: MaterialArchiveException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(ex.status).body(mapOf("code" to ex.code, "message" to ex.message.orEmpty()))

    @ExceptionHandler(MaterialNotReadyException::class)
    fun handleNotReady(ex: MaterialNotReadyException): ResponseEntity<MaterialNotReadyResponse> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(
            MaterialNotReadyResponse(
                attachmentId = ex.attachmentId,
                state = ex.state,
                message = ex.message ?: "Material is not ready"
            )
        )

    @ExceptionHandler(AttachmentTransferQueueFullException::class)
    fun handleTransferQueueFull(
        ex: AttachmentTransferQueueFullException
    ): ResponseEntity<TransferQueueFullResponse> =
        ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(
            TransferQueueFullResponse(message = ex.message ?: "Attachment transfer queue is full")
        )
}
