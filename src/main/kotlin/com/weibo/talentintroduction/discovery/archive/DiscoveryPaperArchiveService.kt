package com.weibo.talentintroduction.discovery.archive

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.task.service.TaskProgressStore
import org.slf4j.LoggerFactory
import com.weibo.talentintroduction.config.DiscoveryPaperArchiveProperties
import com.weibo.talentintroduction.config.DiscoverySampleProperties
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class ArchiveDisk(val total: Long, val unallocated: Long, val usable: Long)

@Service
class DiscoveryPaperArchiveService(
    private val repository: DiscoveryPaperArchiveRepository,
    private val properties: DiscoveryPaperArchiveProperties,
    private val sampleProperties: DiscoverySampleProperties,
    private val mapper: ObjectMapper,
    private val progressStore: TaskProgressStore? = null
) {
    private val lock = ReentrantLock()
    private val recoveryRunning = AtomicBoolean()
    // Capacity recovery survives a failed/cancelled entry until both targets are verified.
    private var capacityRecoveryPending = false
    private val activeWriters = mutableSetOf<Path>()
    private val analysisReaders = mutableMapOf<String, Int>()
    internal data class AnalysisBody(val attempt: ArchiveAttempt, val hash: String, val mediaType: String, val input: InputStream)
    internal inner class AnalysisLease(val record: ArchiveRecord, val bodies: List<AnalysisBody>,
        val fileSet: List<Pair<Long, String>>) : AutoCloseable {
        override fun close() = lock.withLock {
            bodies.forEach { body ->
                try { body.input.close() } finally {
                    val n = analysisReaders.getValue(body.hash) - 1
                    if (n == 0) analysisReaders.remove(body.hash) else analysisReaders[body.hash] = n
                }
            }
        }
    }
    private fun analysisFiles(recordId: Long): List<Pair<Long, String>> = repository.attempts(recordId).mapNotNull { a ->
        val b = a.blobSha256?.let { repository.blob(it) }
        if (a.status == ArchiveAttemptStatus.SAVED && b?.state == ArchiveBlobState.AVAILABLE &&
            Files.isRegularFile(blobPath(b.sha256), LinkOption.NOFOLLOW_LINKS) &&
            Files.size(blobPath(b.sha256)) == b.sizeBytes && hashFile(blobPath(b.sha256)) == b.sha256)
            a.id to b.sha256 else null
    }
    internal fun analysisLease(recordId: Long): AnalysisLease = mutation {
        val r = record(recordId)
        val files = analysisFiles(recordId)
        if (files.isEmpty()) throw ArchiveException("SOURCE_MISSING", 410)
        val first = r.outcomeJson?.let { mapper.readTree(it).path("first") }
        val anchors = first?.path("attemptIds")?.takeIf { it.isArray && !it.isEmpty }?.map { it.asLong() }?.toSet()
        val selected = files.filter { anchors == null || it.first in anchors }
        openAnalysisLease(r, selected, files)
    }
    /** Reads only the frozen references; later attempts never replace a missing selected body. */
    internal fun analysisLease(recordId: Long, attempts: List<Pair<Long, String>>): AnalysisLease = mutation {
        val r = record(recordId)
        if (attempts.isEmpty()) throw ArchiveException("SOURCE_MISSING", 410)
        if (attempts.map { it.first }.distinct().size != attempts.size) throw ArchiveException("INVALID_ATTEMPT", 400)
        val selected = attempts.toList()
        val blobs = linkedMapOf<String, ArchiveBlob>()
        selected.forEach { (attemptId, hash) ->
            id(attemptId)
            if (!hash.matches(Regex("[a-f0-9]{64}"))) throw ArchiveException("INVALID_HASH", 400)
            val a = repository.attempt(attemptId) ?: throw ArchiveException("SOURCE_MISSING", 410)
            if (a.recordId != r.id || a.blobSha256 != hash) throw ArchiveException("SOURCE_CHANGED", 409)
            if (a.status != ArchiveAttemptStatus.SAVED) throw ArchiveException("SOURCE_MISSING", 410)
            val b = repository.blob(hash)?.takeIf { it.state == ArchiveBlobState.AVAILABLE }
                ?: throw ArchiveException("SOURCE_MISSING", 410)
            blobs[hash] = b
        }
        // Validate every selected physical body before opening any of them.
        blobs.forEach { (hash, blob) ->
            val path = blobPath(hash)
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != blob.sizeBytes)
                throw ArchiveException("SOURCE_MISSING", 410)
            if (hashFile(path) != hash) throw ArchiveException("SOURCE_CHANGED", 409)
        }
        openAnalysisLease(r, selected, selected)
    }
    private fun openAnalysisLease(r: ArchiveRecord, selected: List<Pair<Long, String>>,
        files: List<Pair<Long, String>>): AnalysisLease {
        val opened = mutableListOf<AnalysisBody>()
        try {
            selected.distinctBy { it.second }.forEach { (id, hash) ->
                val body = AnalysisBody(repository.attempt(id)!!, hash, repository.blob(hash)!!.mediaType,
                    Files.newInputStream(blobPath(hash), LinkOption.NOFOLLOW_LINKS))
                opened += body
                analysisReaders[hash] = (analysisReaders[hash] ?: 0) + 1
            }
            return AnalysisLease(r, opened, files)
        } catch (e: Exception) {
            AnalysisLease(r, opened, files).close()
            throw e
        }
    }
    internal fun commitAnalysis(lease: AnalysisLease, analysis: JsonNode): ArchiveRecord = mutation {
        if (record(lease.record.id).revision != lease.record.revision || analysisFiles(lease.record.id) != lease.fileSet)
            throw ArchiveException("REVISION_CONFLICT", 409)
        repository.saveAnalysis(lease.record.id, lease.record.revision, json(analysis, 4 * 1024 * 1024), Instant.now())
    }
    internal var failpoint: (String) -> Unit = {}
    internal var diskProbe: (Path) -> ArchiveDisk = { path -> Files.getFileStore(path).let { ArchiveDisk(it.totalSpace, it.unallocatedSpace, it.usableSpace) } }
    internal var clock: () -> Instant = { Instant.now() }
    internal var fullRecoveryIntervalSeconds: Long = FULL_RECOVERY_INTERVAL_SECONDS
    internal var onPhysicalWalk: () -> Unit = {}
    private var lastFullRecoveryAt: Instant? = null
    private data class CachedSizes(
        val root: Path,
        val value: Triple<Long, Long, Long>,
        val measuredAtNanos: Long,
        val blobsMtime: FileTime?,
        val tmpMtime: FileTime?
    )
    private var cachedSizes: CachedSizes? = null
    private val directoryPermissions = PosixFilePermissions.fromString("rwx------")
    private val filePermissions = PosixFilePermissions.fromString("rw-------")

    private fun root(): Path {
        val path = Paths.get(properties.directory)
        val old = Paths.get(sampleProperties.directory).toAbsolutePath().normalize()
        if (!path.isAbsolute || path != path.normalize() || path.startsWith(old) || old.startsWith(path)) throw ArchiveException("INVALID_DIRECTORY", 503)
        checkPath(path)
        return path
    }
    private fun checkPath(path: Path) {
        var current: Path? = path
        while (current != null) {
            if (Files.isSymbolicLink(current)) throw ArchiveException("UNSAFE_PATH", 503)
            current = current.parent
        }
    }
    private fun directory(path: Path) {
        checkPath(path)
        Files.createDirectories(path, PosixFilePermissions.asFileAttribute(directoryPermissions))
        Files.setPosixFilePermissions(path, directoryPermissions)
    }
    private fun prepareRoot(): Path = root().also { directory(it); directory(it.resolve("blobs")); directory(it.resolve(".tmp")) }
    private fun blobPath(hash: String): Path {
        if (!SHA256_REGEX.matches(hash)) throw ArchiveException("INVALID_HASH", 400)
        val blobsDir = root().resolve("blobs")
        if (Files.isSymbolicLink(blobsDir)) throw ArchiveException("UNSAFE_PATH", 503)
        return blobPathUnder(hash, blobsDir)
    }
    private fun blobPathUnder(hash: String, blobsDir: Path): Path {
        if (!SHA256_REGEX.matches(hash)) throw ArchiveException("INVALID_HASH", 400)
        val shard = blobsDir.resolve(hash.substring(0, 2))
        if (Files.isSymbolicLink(shard)) throw ArchiveException("UNSAFE_PATH", 503)
        val file = shard.resolve("$hash.bin")
        if (Files.isSymbolicLink(file)) throw ArchiveException("UNSAFE_PATH", 503)
        return file
    }
    private fun <T> mutation(create: Boolean = false, action: () -> T): T = lock.withLock {
        try {
            if (lock.holdCount > 1) return@withLock action()
            val base = if (create) prepareRoot() else root()
            if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) return@withLock action()
            val lockPath = base.resolve(".archive.lock"); checkPath(lockPath)
            FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                Files.setPosixFilePermissions(lockPath, filePermissions)
                val fileLock = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
                if (fileLock == null) throw ArchiveException("ARCHIVE_BUSY", 503)
                fileLock.use { action() }
            }
        } catch (e: DataAccessException) { throw ArchiveException("DB_UNAVAILABLE", 503) }
        catch (e: java.io.IOException) { throw ArchiveException("STORAGE_UNAVAILABLE", 503) }
    }
    private fun id(value: Long) { if (value <= 0) throw ArchiveException("INVALID_ID", 400) }
    private fun record(id: Long): ArchiveRecord { id(id); return repository.record(id) ?: throw ArchiveException("NOT_FOUND", 404) }
    private fun attempt(recordId: Long, attemptId: Long): ArchiveAttempt {
        record(recordId); id(attemptId)
        return repository.attempt(attemptId)?.takeIf { it.recordId == recordId } ?: throw ArchiveException("NOT_FOUND", 404)
    }
    private fun safeUrl(value: String?): String? = value?.let {
        try { URI(it).takeIf { u -> u.scheme in listOf("https", "http") && u.host != null }?.let { u -> URI(u.scheme, null, u.host, u.port, u.path, null, null).toASCIIString() } }
        catch (_: Exception) { null }
    }
    private fun clean(node: JsonNode, metadata: Boolean = false): JsonNode {
        if (node.isObject) {
            val result = mapper.createObjectNode()
            node.fields().forEachRemaining { (key, value) ->
                val sensitive = key.replace("_", "").replace("-", "").lowercase() in SENSITIVE_FIELDS
                if (!(metadata && key.equals("fullText", true)) && !sensitive) {
                    result.set<JsonNode>(key, clean(value, metadata))
                }
            }
            return result
        }
        if (node.isArray) return mapper.createArrayNode().also { array -> node.forEach { array.add(clean(it, metadata)) } }
        if (node.isTextual) {
            val value = node.asText()
            if (value.startsWith("/")) return mapper.nullNode()
            if (value.matches(Regex("(?is)^https?://.*"))) return safeUrl(value)?.let { mapper.nodeFactory.textNode(it) } ?: mapper.nullNode()
        }
        return node.deepCopy<JsonNode>()
    }
    private fun json(node: JsonNode, max: Int, metadata: Boolean = false): String {
        if (!node.isObject || node.path("schemaVersion").asInt() != 1) throw ArchiveException("INVALID_SCHEMA", 400)
        val value = mapper.writeValueAsString(clean(node, metadata))
        val bytes = value.toByteArray(Charsets.UTF_8).size
        if (bytes > max) throw ArchiveJsonTooLarge(bytes, max)
        return value
    }
    /** A server-issued, short-lived capability; never part of the HTTP DTO surface. */
    internal class ScopePermit internal constructor(val recordId: Long) {
        internal val attempts = mutableSetOf<Long>()
    }
    private val scopePermits = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ScopePermit, Boolean>())
    internal fun beginScope(executionId: Long, source: String, key: String, metadata: JsonNode): ScopePermit? = mutation {
        if (!properties.allowed || !repository.setting().enabled) return@mutation null
        preflight(executionId)
        val record = try {
            beginRecord(executionId, source, key, metadata)
        } catch (e: ArchiveJsonTooLarge) {
            val compact = mapper.createObjectNode().put("schemaVersion", 1)
                .put("title", metadata.path("title").asText("").take(1024)).put("source", source)
            for (field in listOf("doi", "pmid", "pmcId", "pubYear", "entry", "batchNumber", "queueJobId", "downloadUrl", "journal")) {
                metadata.get(field)?.takeIf { it.isValueNode && it.asText().length <= 2048 }
                    ?.let { compact.set<JsonNode>(field, it) }
            }
            val authors = metadata.path("authors")
            compact.putArray("authors")
            if (authors.isArray && mapper.writeValueAsBytes(authors).size <= e.limitBytes / 2) {
                compact.set<JsonNode>("authors", authors)
            }
            compact.set<JsonNode>("retentionWarning", e.diagnostic(mapper, "METADATA").put("originalAuthorCount", authors.size()))
            beginRecord(executionId, source, key, compact).also {
                LOG.warn("Partial paper metadata execution={} source={} paper={} bytes={} limit={}",
                    executionId, source, key, e.actualBytes, e.limitBytes)
            }
        }
        ScopePermit(record.id).also { scopePermits.add(it) }
    }
    private fun permit(value: ScopePermit) {
        if (!scopePermits.contains(value)) throw ArchiveException("INVALID_SCOPE", 409)
    }
    /** Run before any source request; disabled retention remains a no-op. */
    fun ensureCapacity(executionId: Long, checkContinue: () -> Unit = {}) = mutation {
        id(executionId)
        if (!properties.allowed || !repository.setting().enabled) return@mutation
        preflight(executionId, checkContinue = checkContinue)
    }
    private fun preflight(executionId: Long, bytes: Long = 0, requireHeadroom: Boolean = true,
        keepHash: String? = null, checkContinue: () -> Unit = {}) {
        if (!properties.allowed) throw ArchiveException("ARCHIVE_DISABLED", 409)
        val settings = repository.setting()
        val base = root()
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(base)) throw ArchiveException("STORAGE_UNAVAILABLE", 503)
        val taskType = "EXPERT_DISCOVERY" // Pipeline and legacy share this execution slot.
        var reclaimed = 0L
        var lastProgress = 0L
        fun report(phase: String, force: Boolean = false) {
            val now = System.nanoTime()
            if (!force && now - lastProgress < 1_000_000_000L) return
            lastProgress = now
            val current = progressStore?.peek(taskType)?.takeIf { it.executionId == executionId && executionId > 0 } ?: return
            val label = when (phase) {
                "READY" -> "原文容量恢复完成"
                "BLOCKED" -> "可安全清理的原文不足，停止下载；本页未消费"
                "CANCELLED" -> "原文清理已取消；本页未消费"
                else -> "正在按历史任务先后清理原文"
            }
            progressStore?.update(taskType, current.copy(
                message = "$label，已回收 $reclaimed 字节；磁盘目标 ${settings.recoveryFreeBytes + bytes} 字节",
                details = (current.details ?: emptyMap()) + mapOf("archiveCleanup" to mapOf(
                    "executionId" to executionId, "phase" to phase, "reclaimedBytes" to reclaimed,
                    "recoveryFreeBytes" to settings.recoveryFreeBytes, "recoveryMaxBytes" to settings.recoveryMaxBytes
                ))
            ), executionId)
        }
        fun checkActive() {
            if (Thread.currentThread().isInterrupted || progressStore?.isCancelled(taskType, executionId) == true) {
                report("CANCELLED", true)
                throw ArchiveException("ARCHIVE_CLEANUP_CANCELLED", 409)
            }
            try { checkContinue() } catch (e: ArchiveException) {
                if (e.code == "ARCHIVE_CLEANUP_CANCELLED") report("CANCELLED", true)
                throw e
            }
        }
        checkActive()
        var initial = sizes(authoritative = false)
        var used = initial.first + initial.second
        if (capacityRecoveryPending || settings.maxBytes - used <= bytes + SIZE_CACHE_HEADROOM_BYTES) {
            initial = sizes(authoritative = true)
            used = initial.first + initial.second
        }
        fun fits(recovering: Boolean): Boolean {
            val quota = if (recovering) settings.recoveryMaxBytes else settings.maxBytes
            val reserve = if (recovering) settings.recoveryFreeBytes else settings.minFreeBytes
            return bytes <= quota - used &&
                (!requireHeadroom || bytes != 0L || used < settings.maxBytes) &&
                diskProbe(base).usable - bytes >= reserve
        }
        if (!capacityRecoveryPending && fits(false)) return
        // An impossible single body must not evict the entire archive.
        if (bytes > settings.recoveryMaxBytes) throw ArchiveException("ARCHIVE_STORAGE_BLOCKED", 409,
            "原文超过清理恢复后的可用配额，本页未消费")
        capacityRecoveryPending = true
        report("CLEANING", true)
        fun verified(): Boolean {
            if (!fits(true)) return false
            // Only the final authoritative check traverses the archive again.
            val actual = sizes(authoritative = true); used = actual.first + actual.second
            if (!fits(true)) return false
            checkActive()
            capacityRecoveryPending = false
            report("READY", true)
            return true
        }
        if (verified()) return
        val selectedExecutions = mutableSetOf<Long>()
        val activeRecords = scopePermits.map { it.recordId }.toSet()
        for (oldExecution in repository.cleanupExecutions(executionId)) {
            checkActive()
            selectedExecutions.add(oldExecution)
            var afterHash = ""
            while (true) {
                checkActive()
                val candidates = repository.cleanupBlobs(oldExecution, afterHash)
                if (candidates.isEmpty()) break
                for (blob in candidates) {
                    checkActive()
                    afterHash = blob.sha256
                    if (blob.sha256 == keepHash || (analysisReaders[blob.sha256] ?: 0) > 0) continue
                    val refs = repository.references(blob.sha256)
                    if (refs.isEmpty() || refs.any { ref ->
                        val r = repository.record(ref.recordId)
                        r == null || r.protected || r.executionId !in selectedExecutions || r.id in activeRecords
                    }) continue
                    if (!validBlob(blob)) continue
                    val deleted = deleteBlob(blob)
                    if (deleted) { used -= blob.sizeBytes; reclaimed += blob.sizeBytes }
                    LOG.info("event=DISCOVERY_PAPER_AUTO_CLEANUP executionId={} sourceExecutionId={} hash={} bytes={} deleted={}",
                        executionId, oldExecution, blob.sha256, blob.sizeBytes, deleted)
                    checkActive()
                    report("CLEANING")
                    if (verified()) return
                }
            }
        }
        // Failed unlink/finalization or external filesystem changes require a fresh final measurement.
        val actual = sizes(authoritative = true); used = actual.first + actual.second
        if (verified()) return
        report("BLOCKED", true)
        throw ArchiveException("ARCHIVE_STORAGE_BLOCKED", 409,
            "可安全清理的原文不足：磁盘需恢复至 ${settings.recoveryFreeBytes + bytes} 字节，原文库需降至 ${settings.recoveryMaxBytes - bytes} 字节；本页未消费")
    }
    internal fun beginScopeAttempt(value: ScopePermit, extractionId: UUID, sequence: Int, kind: ArchiveAttemptKind, url: String?): ArchiveAttempt = mutation {
        permit(value); preflight(record(value.recordId).executionId)
        beginAttempt(value.recordId, extractionId, sequence, kind, url).also { value.attempts.add(it.id) }
    }
    internal fun saveScopeBody(value: ScopePermit, attemptId: Long, bytes: ByteArray, mediaType: String): ArchiveAttempt = mutation {
        permit(value)
        if (attemptId !in value.attempts) throw ArchiveException("INVALID_SCOPE", 409)
        saveBodyInternal(attemptId, bytes, mediaType, value)
    }
    internal fun endScope(value: ScopePermit) = lock.withLock { scopePermits.remove(value); Unit }
    fun beginRecord(executionId: Long, sourceName: String, paperKey: String, metadata: JsonNode): ArchiveRecord = mutation {
        id(executionId)
        if (!sourceName.matches(Regex("[A-Z0-9_]{1,32}")) || paperKey.isBlank() || paperKey.length > 160) throw ArchiveException("INVALID_RECORD", 400)
        repository.beginRecord(executionId, sourceName, paperKey, json(metadata, 512 * 1024, true), Instant.now())
    }
    fun beginAttempt(recordId: Long, extractionId: UUID, sequence: Int, kind: ArchiveAttemptKind, sourceUrl: String? = null): ArchiveAttempt = mutation {
        record(recordId)
        if (sequence < 0) throw ArchiveException("INVALID_ATTEMPT", 400)
        repository.beginAttempt(recordId, sha("$recordId:$extractionId:$sequence".toByteArray()), kind, safeUrl(sourceUrl), Instant.now())
    }
    fun finishAttempt(attemptId: Long, status: ArchiveAttemptStatus, reasonCode: String? = null, httpStatus: Int? = null, completedBytes: Long = 0): ArchiveAttempt = mutation {
        id(attemptId)
        if (status !in listOf(ArchiveAttemptStatus.DOWNLOAD_FAILED, ArchiveAttemptStatus.TOO_LARGE, ArchiveAttemptStatus.SAVE_ERROR) || completedBytes < 0 || (reasonCode != null && !reasonCode.matches(Regex("[A-Z0-9_]{1,64}")))) throw ArchiveException("INVALID_ATTEMPT", 400)
        repository.finishAttempt(attemptId, status, reasonCode, httpStatus, completedBytes, Instant.now())
    }
    fun finishExtraction(recordId: Long, outcome: JsonNode): ArchiveRecord = mutation {
        record(recordId); repository.finishExtraction(recordId, json(outcome, 4 * 1024 * 1024), Instant.now())
    }
    fun saveAnalysis(recordId: Long, revision: Long, analysis: JsonNode): ArchiveRecord = mutation {
        record(recordId); repository.saveAnalysis(recordId, revision, json(analysis, 4 * 1024 * 1024), Instant.now())
    }
    fun saveBody(attemptId: Long, bytes: ByteArray, mediaType: String): ArchiveAttempt =
        saveBodyInternal(attemptId, bytes, mediaType, null)
    private fun saveBodyInternal(attemptId: Long, bytes: ByteArray, mediaType: String, scope: ScopePermit?): ArchiveAttempt = mutation(create = true) {
        id(attemptId)
        val a = repository.attempt(attemptId) ?: throw ArchiveException("NOT_FOUND", 404)
        if (a.status == ArchiveAttemptStatus.SAVED) {
            val b = a.blobSha256?.let { repository.blob(it) } ?: throw ArchiveException("SOURCE_MISSING", 410)
            if (!validBlob(b, true) || sha(bytes) != b.sha256) throw ArchiveException("ATTEMPT_IDENTITY_CONFLICT", 409)
            return@mutation a
        }
        if (a.status != ArchiveAttemptStatus.STARTED) throw ArchiveException("ATTEMPT_FINISHED", 409)
        val settings = repository.setting()
        if (!properties.allowed || (scope == null && !settings.enabled)) throw ArchiveException("ARCHIVE_DISABLED", 409)
        if (scope != null) permit(scope)
        val hash = sha(bytes); val existing = repository.blob(hash)
        if (existing?.state == ArchiveBlobState.DELETING) throw ArchiveException("DELETE_IN_PROGRESS", 409)
        val reusable = existing?.takeIf { it.state == ArchiveBlobState.AVAILABLE && validBlob(it, true) }
        // Download admission needs headroom; verified reuse adds no physical bytes.
        if (scope != null) preflight(record(a.recordId).executionId,
            if (reusable == null) bytes.size.toLong() else 0, requireHeadroom = false, keepHash = hash)
        if (reusable != null) {
            repository.saveBody(attemptId, hash, reusable.sizeBytes, reusable.mediaType, true, Instant.now())
            return@mutation repository.attempt(attemptId)!!
        }
        if (scope == null) {
            preflight(record(a.recordId).executionId, bytes.size.toLong(), requireHeadroom = false, keepHash = hash)
        }
        val media = if (PaperContentFormat.detect(bytes, a.kind) == "PDF") "application/pdf" else "text/plain"
        val temp = root().resolve(".tmp").resolve(UUID.randomUUID().toString())
        activeWriters.add(temp)
        var committed = false
        try {
            FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                Files.setPosixFilePermissions(temp, filePermissions)
                val buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            failpoint("BEFORE_RENAME")
            if (Files.size(temp) != bytes.size.toLong() || hashFile(temp) != hash) throw ArchiveException("SAVE_ERROR", 503)
            val final = blobPath(hash); directory(final.parent)
            val previousSize = if (Files.isRegularFile(final, LinkOption.NOFOLLOW_LINKS)) Files.size(final) else null
            Files.move(temp, final, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            Files.setPosixFilePermissions(final, filePermissions)
            FileChannel.open(final.parent, StandardOpenOption.READ).use { it.force(true) }
            adjustCachedSizesOnBlobWrite(bytes.size.toLong(), previousSize)
            failpoint("AFTER_RENAME")
            val candidateAfter = sizes(authoritative = false)
            val after = if (settings.maxBytes - (candidateAfter.first + candidateAfter.second) <= SIZE_CACHE_HEADROOM_BYTES) {
                sizes(authoritative = true)
            } else candidateAfter
            val afterDisk = diskProbe(root())
            if (after.first + after.second > settings.maxBytes || afterDisk.usable < settings.minFreeBytes) throw ArchiveException("ARCHIVE_STORAGE_BLOCKED", 409)
            repository.saveBody(attemptId, hash, bytes.size.toLong(), media, false, Instant.now())
            committed = true
            repository.attempt(attemptId)!!
        } catch (e: Exception) {
            // Never remove a final file here: it may be an older committed/shared blob.
            cachedSizes = null
            try { repository.finishAttempt(attemptId, ArchiveAttemptStatus.SAVE_ERROR, "SAVE_ERROR", null, 0, Instant.now()) } catch (_: Exception) { }
            if (e is ArchiveException) throw e
            if (e is DataAccessException) throw ArchiveException("DB_UNAVAILABLE", 503)
            throw ArchiveException("SAVE_ERROR", 503)
        } finally {
            if (!committed) cachedSizes = null
            activeWriters.remove(temp)
            Files.deleteIfExists(temp)
        }
    }
    private fun hashFile(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(8192)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return hex(digest.digest())
    }
    private fun validBlob(blob: ArchiveBlob, hash: Boolean = false, blobsDir: Path? = null): Boolean {
        if (blob.state != ArchiveBlobState.AVAILABLE) return false
        val path = if (blobsDir != null) blobPathUnder(blob.sha256, blobsDir) else blobPath(blob.sha256)
        val valid = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == blob.sizeBytes && (!hash || hashFile(path) == blob.sha256)
        if (!valid) repository.blobState(blob.sha256, ArchiveBlobState.MISSING)
        return valid
    }
    private fun fileMtimeOrNull(path: Path): FileTime? = try {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS) else null
    } catch (_: NoSuchFileException) { null }
    private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f'
    private fun hasOnlyExpectedShardEntries(blobsDir: Path): Boolean {
        if (!Files.isDirectory(blobsDir, LinkOption.NOFOLLOW_LINKS)) return !Files.exists(blobsDir, LinkOption.NOFOLLOW_LINKS)
        Files.newDirectoryStream(blobsDir).use { stream ->
            for (entry in stream) {
                val name = entry.fileName.toString()
                if (name.length != 2 || !isHex(name[0]) || !isHex(name[1])) return false
            }
        }
        return true
    }
    private fun adjustCachedSizesOnBlobWrite(writtenBytes: Long, previousSize: Long?) {
        val cached = cachedSizes ?: return
        val base = cached.root
        val deltaBytes = if (previousSize == null) writtenBytes else writtenBytes - previousSize
        val deltaFiles = if (previousSize == null) 1L else 0L
        cachedSizes = cached.copy(
            value = Triple(maxOf(0L, cached.value.first + deltaBytes), cached.value.second, maxOf(0L, cached.value.third + deltaFiles)),
            blobsMtime = fileMtimeOrNull(base.resolve("blobs")),
            tmpMtime = fileMtimeOrNull(base.resolve(".tmp"))
        )
    }
    private fun adjustCachedSizesOnBlobDelete(removedBytes: Long) {
        val cached = cachedSizes ?: return
        val base = cached.root
        cachedSizes = cached.copy(
            value = Triple(maxOf(0L, cached.value.first - removedBytes), cached.value.second, maxOf(0L, cached.value.third - 1L)),
            blobsMtime = fileMtimeOrNull(base.resolve("blobs")),
            tmpMtime = fileMtimeOrNull(base.resolve(".tmp"))
        )
    }
    private fun sizes(authoritative: Boolean = true): Triple<Long, Long, Long> {
        val base = root()
        if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) {
            cachedSizes = null
            return Triple(0, 0, 0)
        }
        val blobsDir = base.resolve("blobs")
        val tmpDir = base.resolve(".tmp")
        val nowNanos = System.nanoTime()
        if (!authoritative) {
            val cached = cachedSizes
            if (cached != null && cached.root == base &&
                nowNanos - cached.measuredAtNanos < SIZE_CACHE_TTL_NANOS &&
                !Files.isSymbolicLink(blobsDir) && !Files.isSymbolicLink(tmpDir) &&
                fileMtimeOrNull(blobsDir) == cached.blobsMtime &&
                fileMtimeOrNull(tmpDir) == cached.tmpMtime &&
                hasOnlyExpectedShardEntries(blobsDir)) {
                return cached.value
            }
        }
        onPhysicalWalk()
        var blobs = 0L; var temp = 0L; var files = 0L
        Files.walkFileTree(base, java.util.EnumSet.noneOf(FileVisitOption::class.java), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) throw ArchiveException("UNSAFE_PATH", 503)
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) throw ArchiveException("UNSAFE_PATH", 503)
                if (attrs.isRegularFile) {
                    if (file.startsWith(blobsDir)) { blobs += attrs.size(); files++ }
                    else if (file.startsWith(tmpDir)) temp += attrs.size()
                }
                return FileVisitResult.CONTINUE
            }
        })
        val result = Triple(blobs, temp, files)
        cachedSizes = CachedSizes(base, result, nowNanos, fileMtimeOrNull(blobsDir), fileMtimeOrNull(tmpDir))
        return result
    }
    private fun nearestParent(path: Path): Path {
        var p = path
        while (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) p = p.parent ?: throw ArchiveException("STORAGE_UNAVAILABLE", 503)
        checkPath(p); return p
    }
    private fun storage(s: ArchiveSetting): ArchiveStorage {
        val available = try { Files.isDirectory(root(), LinkOption.NOFOLLOW_LINKS) } catch (_: Exception) { false }
        val measured = Instant.now()
        val size = try { sizes(authoritative = true) } catch (_: Exception) { null }
        val disk = try { diskProbe(nearestParent(root())) } catch (_: Exception) { null }
        val enabled = s.enabled && properties.allowed
        val gate = when {
            size == null || disk == null -> ArchiveGate.UNAVAILABLE
            !enabled -> ArchiveGate.DISABLED
            !available || capacityRecoveryPending || size.first + size.second > s.maxBytes || disk.usable < s.minFreeBytes -> ArchiveGate.BLOCKED
            else -> ArchiveGate.READY
        }
        val reason = when (gate) { ArchiveGate.READY -> null; ArchiveGate.DISABLED -> "ARCHIVE_DISABLED"; ArchiveGate.UNAVAILABLE -> "STORAGE_UNAVAILABLE"; else -> "ARCHIVE_STORAGE_BLOCKED" }
        return ArchiveStorage(available, size?.let { it.first + it.second }, size?.first, size?.second, size?.third,
            repository.protectedCount(), disk?.total, disk?.let { it.total - it.unallocated }, disk?.usable,
            disk?.let { maxOf(0, it.unallocated - it.usable) }, s.maxBytes, s.minFreeBytes, enabled, gate, reason, measured)
    }
    fun settings(): ArchiveSettingsResponse = mutation {
        val s = repository.setting(); val storage = storage(s)
        ArchiveSettingsResponse(s.revision, s.enabled, s.maxBytes, s.minFreeBytes, s.enabled && properties.allowed && storage.directoryAvailable,
            storage.gate, storage.reasonCode, s.updatedAt)
    }
    fun updateSettings(request: ArchiveSettingsRequest): ArchiveSettingsResponse = mutation(create = request.enabled && properties.allowed) {
        ArchiveSetting(request.revision, request.enabled, request.maxBytes, request.minFreeBytes).validate()
        repository.saveSetting(request, Instant.now()); settings()
    }
    fun stats(executionId: Long? = null): ArchiveStats = mutation {
        executionId?.let { id(it) }
        val blobsDir = root().resolve("blobs")
        if (Files.isSymbolicLink(blobsDir)) throw ArchiveException("UNSAFE_PATH", 503)
        repository.blobsByStates(listOf(ArchiveBlobState.AVAILABLE)).forEach { validBlob(it, blobsDir = blobsDir) }
        ArchiveStats(executionId, storage(repository.setting()), repository.counts(executionId))
    }
    private fun row(r: ArchiveRecord): ArchiveRow {
        val paper = mapper.readTree(r.metadataJson); val attempts = repository.attempts(r.id)
        val readable = attempts.filter { it.status == ArchiveAttemptStatus.SAVED && it.blobSha256?.let { hash -> repository.blob(hash)?.let { validBlob(it) } } == true }
        val state = when {
            attempts.any { it.status == ArchiveAttemptStatus.SAVE_ERROR } -> ArchiveRecordState.SAVE_ERROR
            readable.isNotEmpty() -> ArchiveRecordState.STORED
            attempts.any { it.status == ArchiveAttemptStatus.STARTED } -> ArchiveRecordState.PROCESSING
            attempts.isNotEmpty() && attempts.all { it.status == ArchiveAttemptStatus.DELETED } -> ArchiveRecordState.DELETED
            else -> ArchiveRecordState.NOT_STORED
        }
        val outcome = r.outcomeJson?.let { raw ->
            try {
                mapper.readTree(raw)?.let {
                    if (it.path("schemaVersion").asInt() == 1) it.path("first").get("outcome") else it
                }
            } catch (_: Exception) { null }
        }
        val summary = outcome?.get("emails")?.takeIf { it.isArray }?.let { emails ->
            val resolved = emails.count {
                it.path("givenNames").isTextual && it.path("givenNames").asText().isNotBlank() &&
                    it.path("familyNames").isTextual && it.path("familyNames").asText().isNotBlank()
            }
            ArchiveExtractionSummary(emails.size(), resolved, emails.size() - resolved)
        }
        val analysis = r.analysisJson?.let { mapper.readTree(it) }
        return ArchiveRow(r.id,r.revision,r.executionId,r.sourceName,r.paperKey,paper.path("title").takeUnless { it.isMissingNode || it.isNull }?.asText(),paper.path("doi").takeUnless { it.isMissingNode || it.isNull }?.asText(),
            (paper.get("pubYear") ?: paper.get("year"))?.takeIf { it.isIntegralNumber }?.asInt(),state,r.protected,
            readable.mapNotNull { it.blobSha256 }.distinct().sumOf { repository.blob(it)!!.sizeBytes },attempts.size,readable.map { it.id },r.createdAt,r.updatedAt,summary,analysis?.let { value ->
                mapper.createObjectNode().also { projection ->
                    listOf("schemaVersion", "analysisVersion", "parserVersion", "analyzedAt", "baselineCoverage",
                        "coverage", "delta", "deltaAddedBindings", "hasGain").forEach { key ->
                        value.get(key)?.let { projection.set<JsonNode>(key, it) }
                    }
                }
            })
    }
    fun list(query: ArchiveQuery): ArchivePage = mutation {
        if (query.page < 0 || query.size !in listOf(20,50,100) || (query.q?.length ?: 0) > 200) throw ArchiveException("INVALID_QUERY", 400)
        query.executionId?.let { id(it) }
        val (records, total) = repository.list(query)
        ArchivePage(records.map { row(it) }, total, query.page, query.size)
    }
    fun detail(id: Long): ArchiveDetail = mutation {
        val r = record(id); val row = row(r)
        ArchiveDetail(row, clean(mapper.readTree(r.metadataJson)), repository.attempts(id).map { a ->
            ArchiveAttemptDetail(a.id,a.kind,a.status,safeUrl(a.sourceUrl),a.blobSha256,a.blobSha256?.let { repository.blob(it)?.mediaType },a.completedBytes,a.reused,a.httpStatus,a.reasonCode,a.id in row.readableAttemptIds)
        }, r.outcomeJson?.let { clean(mapper.readTree(it)) },r.analysisJson?.let { clean(mapper.readTree(it)) })
    }
    /** Streams under the same lock as deletion, with no absolute path in the public descriptor. */
    fun <T> withContent(recordId: Long, attemptId: Long, action: (ArchiveContent, InputStream) -> T): T = mutation {
        val a = attempt(recordId, attemptId)
        if (a.status == ArchiveAttemptStatus.DELETED) throw ArchiveException("SOURCE_DELETED", 410)
        val b = a.blobSha256?.let { repository.blob(it) } ?: throw ArchiveException("SOURCE_MISSING", 410)
        if (a.status != ArchiveAttemptStatus.SAVED || !validBlob(b)) throw ArchiveException("SOURCE_MISSING", 410)
        Files.newInputStream(blobPath(b.sha256), LinkOption.NOFOLLOW_LINKS).use { input ->
            val magic = ByteArray(5); val count = input.read(magic)
            val pdf = count == 5 && PaperContentFormat.detect(magic) == "PDF"
            Files.newInputStream(blobPath(b.sha256), LinkOption.NOFOLLOW_LINKS).use { body -> action(ArchiveContent(if (pdf) "application/pdf" else "text/plain;charset=UTF-8",b.sizeBytes,"paper-$recordId-$attemptId.${if (pdf) "pdf" else "txt"}"), body) }
        }
    }
    private fun ids(ids: List<Long>): List<Long> {
        if (ids.isEmpty() || ids.size > 200 || ids.any { it <= 0 } || ids.distinct().size != ids.size) throw ArchiveException("INVALID_IDS", 400)
        return ids.sorted()
    }
    fun protection(request: ArchiveProtectionRequest): ArchiveProtectionResult = mutation {
        ids(request.items.map { it.id })
        var changed = 0; var unchanged = 0; val conflicts = mutableListOf<ArchiveConflict>(); val items = mutableListOf<ArchiveProtectedItem>()
        request.items.forEach { item ->
            try {
                repository.transaction {
                    val r = record(item.id)
                    if (repository.attempts(r.id).any { a -> a.blobSha256?.let { repository.blob(it)?.state == ArchiveBlobState.DELETING } == true }) throw ArchiveException("DELETE_IN_PROGRESS", 409)
                    if (item.revision != r.revision) throw ArchiveException("REVISION_CONFLICT", 409)
                    val updated = if (r.protected == request.protected) { unchanged++; r } else repository.protect(r.id,r.revision,request.protected,Instant.now()).also { changed++ }
                    items += ArchiveProtectedItem(updated.id,updated.protected,updated.revision)
                    true
                }
            } catch (e: ArchiveException) { conflicts += ArchiveConflict(item.id,e.code) }
        }
        ArchiveProtectionResult(changed,unchanged,conflicts,items)
    }
    private data class Deletion(val preview: ArchiveDeletePreview, val blobs: List<ArchiveBlob>)
    private fun deletion(selected: List<Long>): Deletion {
        val ids = ids(selected); val records = ids.associateWith { repository.record(it) }
        val hashes = records.values.filterNotNull().flatMap { repository.attempts(it.id) }.filter { it.status == ArchiveAttemptStatus.SAVED }.mapNotNull { it.blobSha256 }.distinct().sorted()
        val shared = mutableListOf<String>(); val busy = mutableListOf<String>(); val deletable = mutableListOf<ArchiveBlob>()
        val canonical = mapper.createObjectNode(); val recordSnapshot = mapper.createArrayNode(); val blobSnapshot = mapper.createArrayNode()
        ids.forEach { id -> recordSnapshot.add(mapper.valueToTree<JsonNode>(mapOf("id" to id,"revision" to records[id]?.revision,"protected" to records[id]?.protected,"attempts" to repository.attempts(id)))) }
        hashes.forEach { hash ->
            val blob = repository.blob(hash); val refs = repository.references(hash)
            val references = refs.map { a -> listOf(a.id,a.recordId,repository.record(a.recordId)?.revision,repository.record(a.recordId)?.protected) }
            blobSnapshot.add(mapper.valueToTree<JsonNode>(listOf(hash,blob?.state?.name,references)))
            when {
                blob == null || blob.state == ArchiveBlobState.MISSING -> {}
                (analysisReaders[hash] ?: 0) > 0 -> busy += hash
                blob.state == ArchiveBlobState.DELETING -> busy += hash
                refs.any { it.recordId !in ids || repository.record(it.recordId)?.protected == true } -> shared += hash
                validBlob(blob) -> deletable += blob
            }
        }
        canonical.set<JsonNode>("records",recordSnapshot); canonical.set<JsonNode>("blobs",blobSnapshot)
        val notStored = ids.filter { id -> repository.attempts(id).none { it.status == ArchiveAttemptStatus.SAVED && it.blobSha256?.let { h -> repository.blob(h)?.let { validBlob(it) } } == true } }
        val protected = ids.filter { records[it]?.protected == true }
        val items = ids.map { id ->
            val a = repository.attempts(id); val reasons = mutableListOf<String>()
            if (records[id] == null) reasons += "NOT_FOUND"
            if (id in protected) reasons += "PROTECTED"
            if (id in notStored) reasons += "NOT_STORED"
            if (a.any { it.blobSha256 in shared }) reasons += "SHARED_FILE"
            if (a.any { it.blobSha256 in busy })
                reasons += if (a.any { (analysisReaders[it.blobSha256] ?: 0) > 0 }) "BUSY" else "DELETE_IN_PROGRESS"
            ArchiveDeleteItem(id,reasons)
        }
        return Deletion(ArchiveDeletePreview(ids,sha(mapper.writeValueAsBytes(canonical)),deletable.size,deletable.sumOf { it.sizeBytes },protected,shared,busy,notStored,items),deletable)
    }
    fun deletePreview(ids: List<Long>): ArchiveDeletePreview = mutation { deletion(ids).preview }
    /** Called under mutation; durable intent lets recovery finish an interrupted unlink. */
    private fun deleteBlob(blob: ArchiveBlob): Boolean {
        repository.transaction { repository.blobState(blob.sha256, ArchiveBlobState.DELETING); true }
        failpoint("AFTER_DELETING")
        var finished = false
        return try {
            val path = blobPath(blob.sha256)
            val existingSize = if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Files.size(path) else null
            val removed = Files.deleteIfExists(path)
            if (removed && existingSize != null) adjustCachedSizesOnBlobDelete(existingSize) else cachedSizes = null
            failpoint("AFTER_UNLINK")
            repository.finishDelete(blob.sha256, Instant.now())
            finished = true
            true
        } catch (_: Exception) {
            cachedSizes = null
            false
        } finally {
            if (!finished) cachedSizes = null
        }
    }
    fun delete(request: ArchiveDeleteRequest): ArchiveDeleteResult = mutation {
        val d = deletion(request.ids)
        if (request.snapshotHash != d.preview.snapshotHash) throw ArchiveException("DELETE_SNAPSHOT_CHANGED",409,preview=d.preview)
        var files = 0; var bytes = 0L; val failed = mutableListOf<ArchiveConflict>()
        d.blobs.forEach { blob ->
            val refs = repository.references(blob.sha256)
            if (deleteBlob(blob)) {
                files++; bytes += blob.sizeBytes
            } else refs.map { it.recordId }.distinct().forEach { failed += ArchiveConflict(it,"DELETE_IO_ERROR") }
        }
        ArchiveDeleteResult(files,bytes,d.preview.items.flatMap { item -> item.reasonCodes.map { ArchiveConflict(item.id,it) } },failed,sizes(authoritative = true).third)
    }
    @EventListener(ApplicationReadyEvent::class)
    fun startupRecovery() {
        try {
            // Avoid full-archive SHA-256 verification on Tomcat's startup thread; scheduledRecovery runs full checks periodically.
            recoverLightweight()
        } catch (e: Exception) {
            LOG.warn("event=DISCOVERY_PAPER_RECOVERY_UNAVAILABLE reasonCode={}", (e as? ArchiveException)?.code ?: "RECOVERY_FAILED")
        }
    }
    @Scheduled(fixedDelay = 300000, initialDelay = 300000)
    fun scheduledRecovery() {
        try {
            val now = clock()
            val last = lastFullRecoveryAt
            if (last == null) {
                lastFullRecoveryAt = now
                recoverLightweight()
            } else if (java.time.Duration.between(last, now).seconds >= fullRecoveryIntervalSeconds) {
                recover()
            } else {
                recoverLightweight()
            }
        } catch (e: Exception) {
            LOG.warn("event=DISCOVERY_PAPER_RECOVERY_UNAVAILABLE reasonCode={}", (e as? ArchiveException)?.code ?: "RECOVERY_FAILED")
        }
    }
    private data class RecoveryFileIdentity(val key: Any?, val size: Long, val modified: FileTime,
        val created: FileTime, val regular: Boolean)
    private data class RecoveryCheck(val blob: ArchiveBlob, val path: Path, val identity: RecoveryFileIdentity?)
    internal var recoveryAttributes: (Path) -> BasicFileAttributes = {
        Files.readAttributes(it, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }
    private fun recoveryIdentity(path: Path): RecoveryFileIdentity? {
        checkPath(path)
        return try {
            recoveryAttributes(path).let {
                RecoveryFileIdentity(it.fileKey(), it.size(), it.lastModifiedTime(), it.creationTime(), it.isRegularFile)
            }
        } catch (_: NoSuchFileException) { null }
    }
    private fun recoverBlob(hash: String, now: Instant, verifyContent: Boolean = true) {
        val candidate = mutation {
            // The scan snapshot may be stale after another short mutation; always read current state.
            val blob = repository.blob(hash) ?: return@mutation null
            when {
                (analysisReaders[hash] ?: 0) > 0 -> null
                blob.state == ArchiveBlobState.DELETING -> {
                    // Once DELETING commits, new references/protection are forbidden until this finishes.
                    if (Files.deleteIfExists(blobPath(hash))) cachedSizes = null
                    repository.finishDelete(hash, now)
                    null
                }
                repository.references(hash).isEmpty() -> {
                    if (Files.deleteIfExists(blobPath(hash))) cachedSizes = null
                    repository.deleteUnreferencedBlob(hash)
                    null
                }
                verifyContent && blob.state == ArchiveBlobState.AVAILABLE -> {
                    val path = blobPath(hash)
                    val identity = recoveryIdentity(path)
                    analysisReaders[hash] = (analysisReaders[hash] ?: 0) + 1
                    RecoveryCheck(blob, path, identity)
                }
                else -> null
            }
        } ?: return
        try {
            // Pin against deletion while hashing without the process or filesystem mutation lock.
            failpoint("RECOVERY_BEFORE_HASH")
            checkPath(candidate.path)
            val valid = candidate.identity?.regular == true && candidate.identity.size == candidate.blob.sizeBytes &&
                hashFile(candidate.path) == hash
            failpoint("RECOVERY_AFTER_HASH")
            if (!valid) mutation {
                // A concurrent writer can repair/replace this path; never apply an old hash result to it.
                if (repository.blob(hash) == candidate.blob && recoveryIdentity(candidate.path) == candidate.identity) {
                    // Without a file key, equal timestamps/size cannot identify a repaired file.
                    // Recheck just this blob under mutation before changing durable state.
                    if (candidate.identity != null && candidate.identity.key == null) validBlob(candidate.blob, true)
                    else repository.blobState(hash, ArchiveBlobState.MISSING)
                }
            }
        } finally {
            lock.withLock {
                val remaining = analysisReaders.getValue(hash) - 1
                if (remaining == 0) analysisReaders.remove(hash) else analysisReaders[hash] = remaining
            }
        }
    }
    private fun cleanupStaleTempFiles(base: Path, now: Instant) {
        val temp = base.resolve(".tmp")
        checkPath(temp)
        if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) Files.list(temp).use { paths -> paths.forEach { path ->
            mutation {
                checkPath(path)
                if (path !in activeWriters && Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
                    Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(now.minusSeconds(3600))) {
                    if (Files.deleteIfExists(path)) cachedSizes = null
                }
            }
        } }
    }
    private fun cleanupStaleStartedAttempts(now: Instant) {
        val cutoff = now.minusSeconds(3600)
        val attemptIds = mutation { repository.staleStartedAttemptIds(cutoff) }
        attemptIds.forEach { attemptId -> mutation {
            val attempt = repository.attempt(attemptId)
            if (attempt?.status == ArchiveAttemptStatus.STARTED && attempt.updatedAt.isBefore(cutoff))
                repository.finishAttempt(attemptId, ArchiveAttemptStatus.SAVE_ERROR, "INTERRUPTED_WRITE", null, 0, now)
        } }
    }
    private fun recoverLightweight() {
        if (!recoveryRunning.compareAndSet(false, true)) return
        try {
            val base = mutation { root().takeIf { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } } ?: return
            val now = clock()
            val candidates = mutation {
                val deleting = repository.blobsByStates(listOf(ArchiveBlobState.DELETING)).map { it.sha256 }
                val unreferenced = repository.unreferencedAvailableBlobHashes()
                (deleting + unreferenced).distinct()
            }
            candidates.forEach { recoverBlob(it, now, verifyContent = false) }
            cleanupStaleTempFiles(base, now)
            cleanupStaleStartedAttempts(now)
        } catch (e: DataAccessException) { throw ArchiveException("DB_UNAVAILABLE", 503) }
        catch (e: java.io.IOException) { throw ArchiveException("STORAGE_UNAVAILABLE", 503) }
        finally { recoveryRunning.set(false) }
    }
    fun recover() {
        if (!recoveryRunning.compareAndSet(false, true)) return
        try {
            val base = mutation { root().takeIf { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } } ?: return
            val now = clock()
            val candidates = mutation {
                repository.blobsByStates(listOf(ArchiveBlobState.DELETING, ArchiveBlobState.AVAILABLE)).map { it.sha256 }
            }
            candidates.forEach { recoverBlob(it, now, verifyContent = true) }
            val blobs = base.resolve("blobs")
            checkPath(blobs)
            if (Files.exists(blobs, LinkOption.NOFOLLOW_LINKS)) Files.walk(blobs).use { paths -> paths.forEach { path ->
                mutation {
                    checkPath(path)
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        val hash = path.fileName.toString().removeSuffix(".bin")
                        val blob = repository.blob(hash)
                        if (blob == null || (blob.state == ArchiveBlobState.MISSING &&
                                (analysisReaders[hash] ?: 0) == 0 && repository.references(hash).isEmpty())) {
                            if (Files.deleteIfExists(path)) cachedSizes = null
                        }
                    }
                }
            } }
            cleanupStaleTempFiles(base, now)
            cleanupStaleStartedAttempts(now)
            lastFullRecoveryAt = clock()
        } catch (e: DataAccessException) { throw ArchiveException("DB_UNAVAILABLE", 503) }
        catch (e: java.io.IOException) { throw ArchiveException("STORAGE_UNAVAILABLE", 503) }
        finally { recoveryRunning.set(false) }
    }
    companion object {
        private val LOG = LoggerFactory.getLogger(DiscoveryPaperArchiveService::class.java)
        private val SHA256_REGEX = Regex("[a-f0-9]{64}")
        private const val SIZE_CACHE_TTL_NANOS = 30_000_000_000L
        private const val SIZE_CACHE_HEADROOM_BYTES = 64L * 1024L * 1024L
        private const val FULL_RECOVERY_INTERVAL_SECONDS = 12L * 3600L
        private val SENSITIVE_FIELDS = setOf("password", "credentials", "credential", "apikey", "token",
            "accesstoken", "refreshtoken", "authorization", "localpath", "filepath", "absolutepath", "directory")
        fun sha(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
