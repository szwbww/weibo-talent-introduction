package com.weibo.talentintroduction.document.service

import com.weibo.talentintroduction.document.domain.DocumentStatus
import com.weibo.talentintroduction.document.domain.ExpertDocument
import com.weibo.talentintroduction.document.repository.ExpertDocumentRepository
import com.weibo.talentintroduction.mail.domain.MailAttachment
import com.weibo.talentintroduction.mail.domain.MailRecord
import com.weibo.talentintroduction.mail.repository.MailAttachmentRepository
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.Optional

class ExpertDocumentBrowseServiceTest {
    @TempDir
    lateinit var tempDir: Path

    private val expertDocumentRepository = Mockito.mock(ExpertDocumentRepository::class.java)
    private val mailAttachmentRepository = Mockito.mock(MailAttachmentRepository::class.java)
    private val mailRecordRepository = Mockito.mock(MailRecordRepository::class.java)
    private val materialService = Mockito.mock(ExpertMaterialService::class.java)
    private lateinit var service: ExpertDocumentBrowseService

    private lateinit var storageDir: Path

    @BeforeEach
    fun setUp() {
        storageDir = tempDir.resolve("1").resolve("100")
        Files.createDirectories(storageDir)
        service = ExpertDocumentBrowseService(
            expertDocumentRepository,
            mailAttachmentRepository,
            mailRecordRepository,
            materialService
        )
    }

    @AfterEach
    fun tearDown() {
        Mockito.reset(expertDocumentRepository, mailAttachmentRepository, mailRecordRepository, materialService)
    }

    private fun createTestFile(name: String, content: String = "test", dir: Path? = null): Path {
        val target = (dir ?: storageDir).resolve(name)
        Files.write(target, content.toByteArray())
        return target
    }

    private fun attachment(id: Long, mailRecordId: Long, fileName: String, contentType: String? = null, path: Path? = null): MailAttachment =
        MailAttachment(
            id = id,
            mailRecordId = mailRecordId,
            fileName = fileName,
            contentType = contentType,
            fileSize = path?.toFile()?.length() ?: 100,
            storagePath = (path ?: createTestFile(fileName)).toString(),
            createdAt = LocalDateTime.now()
        )

    private fun document(id: Long, contactId: Long, attachmentId: Long, docType: String = "CV"): ExpertDocument =
        ExpertDocument(
            id = id,
            expertContactId = contactId,
            mailAttachmentId = attachmentId,
            documentType = docType,
            documentStatus = DocumentStatus.PENDING_REVIEW.name,
            createdAt = LocalDateTime.now(),
            updatedAt = LocalDateTime.now()
        )

    private fun mailRecord(id: Long, contactId: Long): MailRecord =
        MailRecord(
            id = id,
            expertContactId = contactId,
            direction = "INBOUND",
            mailType = "REPLY",
            messageId = "msg-$id",
            inReplyTo = null,
            subject = "Subject",
            body = "Body",
            matchedQaRuleId = null,
            sendStatus = null,
            receivedAt = LocalDateTime.now(),
            sentAt = null
        )

    /** 委托统一就绪解析：mock ExpertMaterialService 返回 ReadyFile（真实落盘路径）。 */
    private fun stubReadyFile(contactId: Long, attachmentId: Long, file: Path, att: MailAttachment) {
        Mockito.`when`(materialService.resolveReadyFile(contactId, attachmentId))
            .thenReturn(ReadyFile(att, file.toRealPath()))
    }

    private fun stubNotReady(contactId: Long, attachmentId: Long, state: String? = "METADATA_ONLY", message: String = "no local file") {
        Mockito.`when`(materialService.resolveReadyFile(contactId, attachmentId))
            .thenThrow(MaterialNotReadyException(attachmentId, state, message))
    }

    private fun stubOwnershipRejected(contactId: Long, attachmentId: Long, message: String) {
        Mockito.`when`(materialService.resolveReadyFile(contactId, attachmentId))
            .thenThrow(IllegalArgumentException(message))
    }

    @Test
    fun `lists documents for expert contact`() {
        val contactId = 1L
        val att = attachment(1, 100, "cv.pdf", "application/pdf")
        val doc = document(1, contactId, 1, "CV")

        Mockito.`when`(expertDocumentRepository.findAllByExpertContactIdOrderByCreatedAtAsc(contactId))
            .thenReturn(listOf(doc))
        Mockito.`when`(mailAttachmentRepository.findById(1L))
            .thenReturn(Optional.of(att))
        Mockito.`when`(mailRecordRepository.findByIdOrNull(100L))
            .thenReturn(mailRecord(100, contactId))

        val result = service.listDocuments(contactId)

        assertEquals(1, result.size)
        assertEquals(1L, result[0].documentId)
        assertEquals(1L, result[0].attachmentId)
        assertEquals(100L, result[0].mailRecordId)
        assertEquals("cv.pdf", result[0].fileName)
        assertEquals("application/pdf", result[0].contentType)
        assertTrue(result[0].previewable)
        assertEquals("CV", result[0].documentType)
        assertEquals("/api/expert-contacts/$contactId/attachments/1/download", result[0].downloadUrl)
        assertEquals("/api/expert-contacts/$contactId/attachments/1/preview", result[0].previewUrl)
    }

    @Test
    fun `lists processing-owned documents with null mailRecordId`() {
        val contactId = 1L
        val att = MailAttachment(
            id = 1L,
            mailRecordId = null,
            inboundProcessingId = 50L,
            fileName = "cv.pdf",
            contentType = "application/pdf",
            fileSize = 100L,
            storagePath = createTestFile("cv.pdf").toString(),
            createdAt = LocalDateTime.now()
        )
        val doc = document(1, contactId, 1, "CV")

        Mockito.`when`(expertDocumentRepository.findAllByExpertContactIdOrderByCreatedAtAsc(contactId))
            .thenReturn(listOf(doc))
        Mockito.`when`(mailAttachmentRepository.findById(1L))
            .thenReturn(Optional.of(att))

        val result = service.listDocuments(contactId)

        assertEquals(1, result.size)
        assertNull(result[0].mailRecordId)
        assertEquals(1L, result[0].attachmentId)
        assertTrue(result[0].previewable)
    }

    @Test
    fun `pdf is previewable via shared readiness resolution`() {
        val contactId = 1L
        val f = createTestFile("doc.pdf")
        val att = attachment(1, 100, "doc.pdf", null, f)
        stubReadyFile(contactId, 1, f, att)

        val result = service.resolveForPreview(contactId, 1)

        assertEquals("application/pdf", result.contentType)
        Mockito.verify(materialService).resolveReadyFile(contactId, 1)
    }

    @Test
    fun `image is previewable`() {
        val contactId = 1L
        val f = createTestFile("photo.png")
        val att = attachment(1, 100, "photo.png", null, f)
        stubReadyFile(contactId, 1, f, att)

        val result = service.resolveForPreview(contactId, 1)

        assertEquals("image/png", result.contentType)
    }

    @Test
    fun `text file is previewable`() {
        val contactId = 1L
        val f = createTestFile("notes.txt")
        val att = attachment(1, 100, "notes.txt", null, f)
        stubReadyFile(contactId, 1, f, att)

        val result = service.resolveForPreview(contactId, 1)

        assertEquals("text/plain;charset=UTF-8", result.contentType)
    }

    @Test
    fun `uppercase pdf mime is normalized and previewable`() {
        val contactId = 1L
        val f = createTestFile("CV.pdf", "%PDF-1.4")
        val att = attachment(1, 100, "CV.pdf", "APPLICATION/PDF", f)
        stubReadyFile(contactId, 1, f, att)

        val result = service.resolveForPreview(contactId, 1)

        assertEquals("application/pdf", result.contentType)
        assertNull(result.htmlBytes)
    }

    @Test
    fun `docx office file renders safe html preview in browser`() {
        val contactId = 1L
        val f = storageDir.resolve("cv.docx")
        org.apache.poi.xwpf.usermodel.XWPFDocument().use { doc ->
            doc.createParagraph().createRun().setText("Hello <script>alert(1)</script> Expert")
            Files.newOutputStream(f).use { doc.write(it) }
        }
        val att = attachment(1, 100, "cv.docx", "APPLICATION/VND.OPENXMLFORMATS-OFFICEDOCUMENT.WORDPROCESSINGML.DOCUMENT", f)
        stubReadyFile(contactId, 1, f, att)

        val result = service.resolveForPreview(contactId, 1)

        assertEquals("text/html;charset=UTF-8", result.contentType)
        val html = String(result.htmlBytes!!, Charsets.UTF_8)
        assertTrue(html.contains("Hello &lt;script&gt;alert(1)&lt;/script&gt; Expert"))
        assertFalse(html.contains("<script>alert(1)</script>"))
        assertTrue(html.contains("./download"))
    }

    @Test
    fun `binary archive file is not previewable`() {
        val contactId = 1L
        val f = createTestFile("bundle.zip")
        val att = attachment(1, 100, "bundle.zip", "application/zip", f)
        stubReadyFile(contactId, 1, f, att)

        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.resolveForPreview(contactId, 1)
        }
        assertTrue(ex.message!!.contains("not previewable"))
    }

    @Test
    fun `document not belonging to contact is rejected by the shared readiness resolver`() {
        val f = createTestFile("cv.pdf")
        val att = attachment(1, 100, "cv.pdf", "application/pdf", f)
        stubOwnershipRejected(1, 1, "Document for attachment 1 does not belong to expert contact 1")

        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.resolveForDownload(1, 1)
        }
        assertTrue(ex.message!!.contains("does not belong"))
    }

    @Test
    fun `mail record not belonging to contact is rejected by the shared readiness resolver`() {
        val f = createTestFile("cv.pdf")
        val att = attachment(1, 100, "cv.pdf", "application/pdf", f)
        stubOwnershipRejected(1, 1, "Attachment 1 does not belong to expert contact 1")

        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.resolveForDownload(1, 1)
        }
        assertTrue(ex.message!!.contains("does not belong"))
    }

    @Test
    fun `path outside basePath is rejected by the shared readiness resolver`() {
        val outsideDir = Files.createTempDirectory("outside")
        val outsideFile = outsideDir.resolve("bad.txt")
        Files.write(outsideFile, "test".toByteArray())
        stubOwnershipRejected(1, 1, "Attachment path is outside configured base path")

        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.resolveForDownload(1, 1)
        }
        assertTrue(ex.message!!.contains("outside configured base path"))
    }

    @Test
    fun `content type inferred from extension when null`() {
        val contactId = 1L
        val f = createTestFile("doc.pdf")
        val att = attachment(1, 100, "doc.pdf", null, f)
        val doc = document(1, contactId, 1)

        Mockito.`when`(expertDocumentRepository.findAllByExpertContactIdOrderByCreatedAtAsc(contactId))
            .thenReturn(listOf(doc))
        Mockito.`when`(mailAttachmentRepository.findById(1L))
            .thenReturn(Optional.of(att))
        Mockito.`when`(mailRecordRepository.findByIdOrNull(100L))
            .thenReturn(mailRecord(100, contactId))

        val result = service.listDocuments(contactId)

        assertEquals("application/pdf", result[0].contentType)
        assertTrue(result[0].previewable)
    }

    @Test
    fun `symlink pointing outside basePath is rejected by the shared readiness resolver`() {
        val outsideDir = Files.createTempDirectory("outside-link")
        val outsideFile = outsideDir.resolve("target.txt")
        Files.write(outsideFile, "secret".toByteArray())
        stubOwnershipRejected(1, 1, "Attachment path is outside configured base path")

        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.resolveForDownload(1, 1)
        }
        assertTrue(ex.message!!.contains("outside configured base path"))
    }

    @Test
    fun `listDocuments rejects document whose mail record belongs to different contact`() {
        val contactId = 1L
        val att = attachment(1, 100, "cv.pdf", "application/pdf")
        val doc = document(1, contactId, 1, "CV")

        Mockito.`when`(expertDocumentRepository.findAllByExpertContactIdOrderByCreatedAtAsc(contactId))
            .thenReturn(listOf(doc))
        Mockito.`when`(mailAttachmentRepository.findById(1L))
            .thenReturn(Optional.of(att))
        Mockito.`when`(mailRecordRepository.findByIdOrNull(100L))
            .thenReturn(mailRecord(100, 999))

        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.listDocuments(contactId)
        }
        assertTrue(ex.message!!.contains("does not belong"))
    }

    @Test
    fun `metadata-only attachment lists null size and no urls and is not previewable`() {
        val contactId = 1L
        val att = MailAttachment(
            id = 1L,
            mailRecordId = 100L,
            fileName = "cv.pdf",
            contentType = "application/pdf",
            fileSize = null,
            storagePath = null,
            createdAt = LocalDateTime.now()
        )
        val doc = document(1, contactId, 1, "CV")

        Mockito.`when`(expertDocumentRepository.findAllByExpertContactIdOrderByCreatedAtAsc(contactId))
            .thenReturn(listOf(doc))
        Mockito.`when`(mailAttachmentRepository.findById(1L))
            .thenReturn(Optional.of(att))
        Mockito.`when`(mailRecordRepository.findByIdOrNull(100L))
            .thenReturn(mailRecord(100, contactId))

        val result = service.listDocuments(contactId)

        assertEquals(1, result.size)
        assertNull(result[0].fileSize)
        assertNull(result[0].downloadUrl)
        assertNull(result[0].previewUrl)
        assertFalse(result[0].previewable)
        assertEquals("cv.pdf", result[0].fileName)
    }

    @Test
    fun `resolveForDownload rejects metadata-only attachment with MATERIAL_NOT_READY`() {
        val contactId = 1L
        val att = MailAttachment(
            id = 1L,
            mailRecordId = 100L,
            fileName = "not-landed.pdf",
            contentType = "application/pdf",
            fileSize = null,
            storagePath = null,
            createdAt = LocalDateTime.now()
        )
        stubNotReady(contactId, 1, state = "METADATA_ONLY", message = "no local file")

        val ex = assertThrows(MaterialNotReadyException::class.java) {
            service.resolveForDownload(contactId, 1)
        }
        assertEquals(1L, ex.attachmentId)
        assertEquals("METADATA_ONLY", ex.state)
        assertTrue(ex.message!!.contains("no local file"))
        Mockito.verify(materialService).resolveReadyFile(contactId, 1)
        Mockito.verifyNoInteractions(expertDocumentRepository)
    }

    @Test
    fun `resolveForDownload reports actual size of the verified file not the stored value`() {
        val contactId = 1L
        val f = createTestFile("stale-size.pdf", content = "test")
        val att = MailAttachment(
            id = 1L,
            mailRecordId = 100L,
            fileName = "stale-size.pdf",
            contentType = "application/pdf",
            fileSize = 999L,
            storagePath = f.toString(),
            createdAt = LocalDateTime.now()
        )
        stubReadyFile(contactId, 1, f, att)

        val result = service.resolveForDownload(contactId, 1)

        assertEquals(4L, result.fileSize)
        assertEquals("test", Files.readString(result.path))
    }
}
