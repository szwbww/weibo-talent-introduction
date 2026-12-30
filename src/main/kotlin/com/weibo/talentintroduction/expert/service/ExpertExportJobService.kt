package com.weibo.talentintroduction.expert.service

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import javax.annotation.PreDestroy

enum class ExpertExportJobType(
    val displayLabel: String,
    val processingLabel: String,
    val filePrefix: String,
    val extension: String,
    val contentType: String
) {
    EXCEL(
        displayLabel = "专家总表 Excel",
        processingLabel = "正在生成专家总表",
        filePrefix = "专家总表",
        extension = ".xlsx",
        contentType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    ),
    DESENSITIZED_CV(
        displayLabel = "脱敏简历",
        processingLabel = "正在打包脱敏简历",
        filePrefix = "脱敏简历",
        extension = ".zip",
        contentType = "application/zip"
    ),
    PUBLICATION_PATENT(
        displayLabel = "论文专利清单",
        processingLabel = "正在打包论文专利清单",
        filePrefix = "论文专利清单",
        extension = ".zip",
        contentType = "application/zip"
    );

    companion object {
        fun parse(raw: String?): ExpertExportJobType {
            val key = raw?.trim()?.uppercase().orEmpty()
            return values().firstOrNull { it.name == key }
                ?: throw ExportInvalidRequestException("不支持的导出类型：$raw")
        }
    }
}

enum class ExpertExportJobStatus {
    QUEUED,
    PREPARING,
    PROCESSING,
    COMPLETED,
    FAILED
}

data class ExpertExportJobView(
    val jobId: String,
    val type: String,
    val status: String,
    val phaseLabel: String,
    val processedCount: Int,
    val totalCount: Int,
    val percent: Int,
    val currentItem: String?,
    val fileName: String?,
    val contentType: String?,
    val fileSize: Long?,
    val errorCode: String?,
    val errorMessage: String?,
    val createdAt: String,
    val updatedAt: String
)

data class ExportJobDownload(
    val fileName: String,
    val contentType: String,
    val fileSize: Long,
    val path: Path
)

class ExportJobNotFoundException(message: String) : NoSuchElementException(message)

class ExportJobConflictException(message: String) : IllegalStateException(message)

@Service
class ExpertExportJobService(
    private val exportService: ExpertExportService,
    private val clock: Clock = Clock.systemUTC(),
    private val executor: ExecutorService = defaultExecutor(),
    private val workDir: Path = Files.createTempDirectory("talent-expert-export-"),
    private val ttl: Duration = DEFAULT_TTL
) {
    @Autowired
    constructor(exportService: ExpertExportService) : this(exportService, executor = defaultExecutor())

    private val log = LoggerFactory.getLogger(ExpertExportJobService::class.java)
    private val jobs = ConcurrentHashMap<String, MutableExportJob>()

    fun createJob(
        type: ExpertExportJobType,
        expertIds: List<String>,
        ignoreMissingSerial: Boolean,
        ignoreIncomplete: Boolean,
        username: String
    ): ExpertExportJobView {
        val owner = username.trim().ifEmpty { throw ExportInvalidRequestException("未登录") }
        val cleaned = expertIds.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .distinctBy { ExpertIdNormalizer.normalize(it) }
        if (cleaned.isEmpty()) {
            throw ExportInvalidRequestException("请至少选择一位专家")
        }
        if (cleaned.size > ExpertExportService.MAX_EXPORT_SELECTION) {
            throw ExportInvalidRequestException("单次最多导出 ${ExpertExportService.MAX_EXPORT_SELECTION} 位专家")
        }

        evictExpired()
        val activeForUser = jobs.values.count {
            it.ownerUsername == owner &&
                (it.status == ExpertExportJobStatus.QUEUED ||
                    it.status == ExpertExportJobStatus.PREPARING ||
                    it.status == ExpertExportJobStatus.PROCESSING)
        }
        if (activeForUser >= MAX_CONCURRENT_JOBS_PER_USER) {
            throw ExportJobConflictException("当前已有 $activeForUser 个导出任务正在执行，请等待完成后再试")
        }

        val now = clock.instant()
        val jobId = UUID.randomUUID().toString()
        val job = MutableExportJob(
            jobId = jobId,
            ownerUsername = owner,
            type = type,
            status = ExpertExportJobStatus.QUEUED,
            phaseLabel = "等待开始导出…",
            processedCount = 0,
            totalCount = cleaned.size,
            currentItem = null,
            fileName = null,
            filePath = null,
            fileSize = null,
            errorCode = null,
            errorMessage = null,
            createdAt = now,
            updatedAt = now
        )
        jobs[jobId] = job

        executor.submit {
            runJob(job, cleaned, ignoreMissingSerial, ignoreIncomplete)
        }
        return job.toView()
    }

    fun getJob(jobId: String, username: String): ExpertExportJobView {
        evictExpired()
        val job = requireOwnedJob(jobId, username)
        return job.toView()
    }

    fun getDownload(jobId: String, username: String): ExportJobDownload {
        evictExpired()
        val job = requireOwnedJob(jobId, username)
        synchronized(job) {
            if (job.status != ExpertExportJobStatus.COMPLETED) {
                throw ExportJobConflictException("导出任务尚未完成，当前状态：${job.phaseLabel}")
            }
            val path = job.filePath ?: throw ExportJobNotFoundException("导出文件已清理，请重新导出")
            if (!Files.isRegularFile(path)) {
                throw ExportJobNotFoundException("导出文件已清理，请重新导出")
            }
            val fileName = job.fileName ?: "${job.type.filePrefix}${job.type.extension}"
            val size = job.fileSize ?: Files.size(path)
            return ExportJobDownload(
                fileName = fileName,
                contentType = job.type.contentType,
                fileSize = size,
                path = path
            )
        }
    }

    private fun runJob(
        job: MutableExportJob,
        expertIds: List<String>,
        ignoreMissingSerial: Boolean,
        ignoreIncomplete: Boolean
    ) {
        Files.createDirectories(workDir)
        val tmpPath = workDir.resolve("${job.jobId}.tmp")
        val finalPath = workDir.resolve("${job.jobId}${job.type.extension}")
        try {
            updateJob(job) {
                status = ExpertExportJobStatus.PREPARING
                phaseLabel = "正在核验信息与序号…"
                processedCount = 0
                totalCount = expertIds.size
                currentItem = null
            }

            val progressListener = ExportProgressListener { phase, processed, total, currentItem ->
                updateJob(job) {
                    if (phase == "PREPARING") {
                        status = ExpertExportJobStatus.PREPARING
                        phaseLabel = "正在核验信息与序号…"
                    } else {
                        status = ExpertExportJobStatus.PROCESSING
                        phaseLabel = job.type.processingLabel
                    }
                    processedCount = processed.coerceAtLeast(0)
                    totalCount = total.coerceAtLeast(0)
                    this.currentItem = currentItem
                }
            }

            when (job.type) {
                ExpertExportJobType.EXCEL -> {
                    val bytes = exportService.exportExcel(
                        expertIds = expertIds,
                        ignoreMissingSerial = ignoreMissingSerial,
                        username = job.ownerUsername,
                        progressListener = progressListener
                    )
                    Files.write(tmpPath, bytes)
                }
                ExpertExportJobType.DESENSITIZED_CV -> {
                    Files.newOutputStream(tmpPath).use { out ->
                        exportService.writeDesensitizedCvZip(
                            expertIds = expertIds,
                            ignoreIncomplete = ignoreIncomplete,
                            username = job.ownerUsername,
                            outputStream = out,
                            progressListener = progressListener
                        )
                    }
                }
                ExpertExportJobType.PUBLICATION_PATENT -> {
                    Files.newOutputStream(tmpPath).use { out ->
                        exportService.writePublicationPatentZip(
                            expertIds = expertIds,
                            ignoreIncomplete = ignoreIncomplete,
                            username = job.ownerUsername,
                            outputStream = out,
                            progressListener = progressListener
                        )
                    }
                }
            }

            Files.move(tmpPath, finalPath, StandardCopyOption.REPLACE_EXISTING)
            val fileSize = Files.size(finalPath)
            val dateStamp = LocalDate.now(BEIJING).format(DATE_STAMP)
            val fileName = "${job.type.filePrefix}_${dateStamp}${job.type.extension}"
            updateJob(job) {
                status = ExpertExportJobStatus.COMPLETED
                phaseLabel = "打包完成，准备下载"
                if (totalCount > 0) processedCount = totalCount
                this.fileName = fileName
                this.filePath = finalPath
                this.fileSize = fileSize
            }
        } catch (ex: ExportIncompleteException) {
            deleteQuietly(tmpPath)
            deleteQuietly(finalPath)
            updateJob(job) {
                status = ExpertExportJobStatus.FAILED
                phaseLabel = "导出中止"
                errorCode = ex.code
                errorMessage = ex.message
            }
        } catch (ex: ExportInvalidRequestException) {
            deleteQuietly(tmpPath)
            deleteQuietly(finalPath)
            updateJob(job) {
                status = ExpertExportJobStatus.FAILED
                phaseLabel = "导出失败"
                errorCode = "INVALID_REQUEST"
                errorMessage = ex.message ?: "请求参数无效"
            }
        } catch (ex: Exception) {
            deleteQuietly(tmpPath)
            deleteQuietly(finalPath)
            log.error("Expert export job failed: jobId={} type={}", job.jobId, job.type, ex)
            updateJob(job) {
                status = ExpertExportJobStatus.FAILED
                phaseLabel = "导出失败"
                errorCode = "EXPORT_FAILED"
                errorMessage = ex.message?.takeIf { it.isNotBlank() } ?: "导出任务执行失败，请稍后重试"
            }
        }
    }

    private fun requireOwnedJob(jobId: String, username: String): MutableExportJob {
        val owner = username.trim()
        val job = jobs[jobId.trim()] ?: throw ExportJobNotFoundException("导出任务不存在或已过期")
        if (owner.isEmpty() || job.ownerUsername != owner) {
            throw ExportJobNotFoundException("导出任务不存在或已过期")
        }
        return job
    }

    private fun updateJob(job: MutableExportJob, block: MutableExportJob.() -> Unit) {
        synchronized(job) {
            job.block()
            job.updatedAt = clock.instant()
        }
    }

    internal fun evictExpired() {
        val cutoff = clock.instant().minus(ttl)
        val expiredIds = jobs.entries
            .filter { (_, job) ->
                synchronized(job) {
                    (job.status == ExpertExportJobStatus.COMPLETED || job.status == ExpertExportJobStatus.FAILED) &&
                        job.updatedAt.isBefore(cutoff)
                }
            }
            .map { it.key }
        expiredIds.forEach { id ->
            jobs.remove(id)?.let { job ->
                synchronized(job) {
                    job.filePath?.let(::deleteQuietly)
                }
            }
        }
    }

    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
        jobs.values.forEach { job ->
            synchronized(job) {
                job.filePath?.let(::deleteQuietly)
            }
        }
        jobs.clear()
        deleteQuietly(workDir)
    }

    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (_: Exception) {
        }
    }

    private class MutableExportJob(
        val jobId: String,
        val ownerUsername: String,
        val type: ExpertExportJobType,
        var status: ExpertExportJobStatus,
        var phaseLabel: String,
        var processedCount: Int,
        var totalCount: Int,
        var currentItem: String?,
        var fileName: String?,
        var filePath: Path?,
        var fileSize: Long?,
        var errorCode: String?,
        var errorMessage: String?,
        val createdAt: Instant,
        var updatedAt: Instant
    ) {
        fun toView(): ExpertExportJobView = synchronized(this) {
            val pct = when (status) {
                ExpertExportJobStatus.COMPLETED -> 100
                ExpertExportJobStatus.PROCESSING ->
                    if (totalCount > 0) ((processedCount.toLong() * 100L) / totalCount.toLong()).toInt().coerceIn(0, 99)
                    else 0
                else -> 0
            }
            ExpertExportJobView(
                jobId = jobId,
                type = type.name,
                status = status.name,
                phaseLabel = phaseLabel,
                processedCount = processedCount,
                totalCount = totalCount,
                percent = pct,
                currentItem = currentItem,
                fileName = fileName,
                contentType = if (status == ExpertExportJobStatus.COMPLETED) type.contentType else null,
                fileSize = fileSize,
                errorCode = errorCode,
                errorMessage = errorMessage,
                createdAt = createdAt.toString(),
                updatedAt = updatedAt.toString()
            )
        }
    }

    companion object {
        private val BEIJING = ZoneId.of("Asia/Shanghai")
        private val DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd")
        private val DEFAULT_TTL: Duration = Duration.ofMinutes(10)
        private const val MAX_CONCURRENT_JOBS_PER_USER = 2

        private fun defaultExecutor(): ExecutorService {
            val seq = AtomicInteger(1)
            val factory = ThreadFactory { r ->
                Thread(r, "expert-export-job-${seq.getAndIncrement()}").apply { isDaemon = true }
            }
            return Executors.newFixedThreadPool(2, factory)
        }
    }
}
