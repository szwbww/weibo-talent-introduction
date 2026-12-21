package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.config.MailAttachmentStorageProperties
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Properties
import javax.mail.Message
import javax.mail.Part
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

/**
 * I-1 / I-2 / I-3 回归护栏：extractBody/extractAttachments 的 multipart 白名单分流、
 * 正文/附件互斥、metadata 描述符完整性、正文有界截断。
 * 全部夹具经 writeTo + 重解析往返，复现真实 IMAP 收到的 InputStream 分段路径。
 */
class ImapMailReceiveServiceTest {
    private val service = ImapMailReceiveService(MailAttachmentStorageProperties(metadataOnly = false))

    @Test
    fun `incoming folders include junk archive trash and custom folders but exclude outbound content`() {
        listOf("INBOX", "Junk", "Spam", "Archive/Experts", "Trash", "垃圾邮件", "[Gmail]/All Mail").forEach {
            assertTrue(service.isReceiveFolder(it, emptyList(), true), it)
        }
        listOf("Sent Items", "INBOX/Sent", "Drafts", "已发送邮件", "Outbox").forEach {
            assertFalse(service.isReceiveFolder(it, emptyList(), true), it)
        }
        assertFalse(service.isReceiveFolder("Gesendet", listOf("\\Sent"), true))
        assertFalse(service.isReceiveFolder("Container", emptyList(), false))
        assertFalse(service.isReceiveFolder("Container", listOf("\\Noselect"), true))
    }
    private val metadataService = ImapMailReceiveService(
        MailAttachmentStorageProperties(metadataOnly = true)
    )
    private val tinyCapMetadataService = ImapMailReceiveService(
        MailAttachmentStorageProperties(
            metadataOnly = true,
            metadataMaxBodyBytes = 16
        )
    )
    private val account = MailSenderAccount(
        accountCode = "unit-test-account",
        senderEmail = "sender@example.com",
        senderName = "Sender",
        senderTitle = null,
        senderDisplayName = null,
        teamName = null,
        countryName = null,
        smtpHost = "smtp.example.com",
        smtpPort = 465,
        smtpUsername = "sender",
        smtpPassword = "secret",
        imapHost = "imap.example.com",
        imapPort = 993,
        imapUsername = "sender",
        imapPassword = "secret"
    )

    private companion object {
        /** 2026-09-12 生产真实样本（只读验证过的分享链接）。 */
        const val DRIVE_SAMPLE_FILE_ID = "1eUOvutQu2yinCWYHiWIbVAVt2icbSwW9"
        const val DRIVE_SAMPLE_URL =
            "https://drive.google.com/file/d/$DRIVE_SAMPLE_FILE_ID/view?usp=drive_web"
    }

    private fun convert(message: Message, metadataOnly: Boolean = false, tinyCap: Boolean = false): ReceivedMail {
        val svc = when {
            tinyCap -> tinyCapMetadataService
            metadataOnly -> metadataService
            else -> service
        }
        return svc.convertToReceivedMail(
            message as MimeMessage,
            account = account,
            folder = "INBOX",
            uidValidity = 42L,
            imapUid = 7L
        )
    }

    @Test
    fun `signature leaves never open streams in signed containers and preserve CV locator`() {
        for (metadataOnly in listOf(false, true)) {
            for ((name, mime) in listOf(
                "smime.p7s" to "application/octet-stream",
                "hidden.p7s" to "text/plain",
                "signature.bin" to "application/pkcs7-signature",
                null to "application/x-pkcs7-signature"
            )) {
                var opened = false
                val signature = object : MimeBodyPart() {
                    override fun getInputStream(): InputStream {
                        opened = true
                        throw IOException("signature stream must never open")
                    }
                    override fun getContent(): Any {
                        opened = true
                        throw IOException("signature content must never open")
                    }
                }.apply {
                    setHeader("Content-Type", mime)
                    if (name != null) fileName = name
                }
                val message = multipartMessage(parts = listOf(
                    MimeBodyPart().apply { setText("Body preserved") },
                    signature,
                    attachmentPdf()
                ), subtype = "signed")
                val received = convert(message, metadataOnly)
                assertFalse(opened)
                assertTrue(received.body.contains("Body preserved"))
                assertEquals(listOf("cv.pdf"), received.attachments.map { it.fileName })
                assertEquals("3", received.attachments.single().source!!.partPath)
            }
        }
    }

    @Test
    fun `legacy mode returns original attachment bytes and keeps legacy DTO shape`() {
        val message = roundTrip(multipartMessage(parts = listOf(attachmentPdf())))
        val received = convert(message)

        assertEquals(1, received.attachments.size)
        val attachment = received.attachments[0]
        assertNotNull(attachment.content)
        assertEquals("pdf-bytes".toByteArray().toList(), attachment.content!!.toList())
        assertEquals(7L, received.imapUid)
        assertEquals(42L, received.uidValidity)
        assertFalse(received.bodyTruncated)
    }

    @Test
    fun `metadata mode has null content and complete per attachment remote source`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("Hello body") },
                    attachmentPdf()
                )
            )
        )
        val received = convert(message, metadataOnly = true)

        assertEquals(1, received.attachments.size)
        val attachment = received.attachments[0]
        assertNull(attachment.content, "metadata mode must never carry content")
        val source = attachment.source
        assertNotNull(source, "metadata mode must carry per-attachment remote source")
        assertEquals("unit-test-account", source!!.accountCode)
        assertEquals("INBOX", source.folder)
        assertEquals(42L, source.uidValidity)
        assertEquals(7L, source.uid)
        assertEquals("2", source.partPath)
        assertEquals("cv.pdf", attachment.fileName)
        assertEquals("application/pdf", attachment.contentType)
        assertEquals("attachment", source.disposition?.lowercase())
        // encodedSize 只是估算（>=0 或 null），不是实际 file_size
        val encodedSize = source.encodedSize
        assertTrue(encodedSize == null || encodedSize >= 0L)
        assertEquals("Hello body", received.body)
        assertFalse(received.bodyTruncated)
    }

    @Test
    fun `legacy constructor shape stays compatible with existing callers`() {
        val attachment = ReceivedMailAttachment(
            fileName = "legacy.pdf",
            contentType = "application/pdf",
            content = "legacy".toByteArray()
        )
        assertEquals("legacy", String(attachment.content!!))
        assertNull(attachment.source)
    }

    @Test
    fun `encoded and folded mime subjects decode at header read without content access`() {
        // 假消息任何正文/附件内容访问都失败并计数（I-4/P3）：证明 subject 解码只发生在
        // 已读取的 header 字符串上，不新增 getContent / 附件流访问；walkContent 原有的
        // 一次 inputStream 正文读取尝试保持不变（被 fixture 拒绝 → 空正文，与改动前一致）。
        val session = Session.getDefaultInstance(Properties())
        val blocked = ContentBlockedMessage(session)
        blocked.setFrom(InternetAddress("expert@university.edu"))
        blocked.setHeader(
            "Subject",
            "=?UTF-8?Q?Re:_Remote_advisory_collaboration?=\r\n =?UTF-8?Q?_request?="
        )
        blocked.setHeader("Message-ID", "<blocked-content@example.com>")

        val received = convert(blocked, metadataOnly = true)

        assertEquals("Re: Remote advisory collaboration request", received.subject,
            "合法 folding 的 Q 两段必须在头读取处解码成可读文本")
        assertEquals(0, blocked.contentAccesses, "subject 解码绝不触发 getContent")
        assertEquals(1, blocked.streamAccesses, "仅 walkContent 既有的一次 inputStream 读取尝试")
        assertEquals("", received.body, "被拒绝的正文保持原行为（空正文，不冒充成功）")
        assertTrue(received.attachments.isEmpty())
    }

    @Test
    fun `non-ascii subject round trips through writeTo and decodes at header read`() {
        val original = "Re: Remote advisory collaboration request 会议邀请"
        val message = subjectMessage(original)
        val received = convert(message, metadataOnly = true)

        assertEquals(original, received.subject,
            "writeTo 重解析后的 RFC2047（含 folding）subject 必须还原为原文本")
        assertTrue(received.body.contains("Hello body"), "正文解析不受 subject 解码影响")
        assertFalse(received.bodyTruncated)
    }

    @Test
    fun `unknown charset subject stays raw and never blocks receiving`() {
        val session = Session.getDefaultInstance(Properties())
        val message = MimeMessage(session)
        message.setFrom(InternetAddress("expert@university.edu"))
        message.setHeader("Subject", "=?x-unknown-charset?Q?abc?=")
        message.setHeader("Message-ID", "<unknown-charset-subject@example.com>")
        message.setContent("Hello body", "text/plain; charset=utf-8")
        message.saveChanges()

        val received = convert(message, metadataOnly = true)

        assertEquals("=?x-unknown-charset?Q?abc?=", received.subject,
            "未知 charset 回退原串，不抛异常、不阻断收信")
        assertEquals("Hello body", received.body)
    }

    @Test
    fun `encoded Chinese and overlong attachment names survive metadata mode`() {
        val longName = "A".repeat(400) + ".pdf"
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("Hello body") },
                    MimeBodyPart().apply {
                        setContent("x".toByteArray(), "application/pdf")
                        setFileName("中文简历.pdf")
                    },
                    MimeBodyPart().apply {
                        setContent("y".toByteArray(), "application/pdf")
                        setFileName(longName)
                    }
                )
            )
        )
        val received = convert(message, metadataOnly = true)
        val names = received.attachments.map { it.fileName }
        assertTrue(names.any { it.contains("中文简历") }, "encoded Chinese name should be decoded, got $names")
        assertTrue(names.any { it.length == 404 && it.endsWith(".pdf") }, "overlong name should survive whole")
        assertEquals(2, received.attachments.size)
        assertNull(received.attachments[0].content)
        assertNotNull(received.attachments[0].source)
    }

    @Test
    fun `text attachment with filename is not body and not listed in metadata mode`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("Real body") },
                    MimeBodyPart().apply {
                        setContent("notes-line", "text/plain")
                        setFileName("notes.txt")
                    }
                )
            )
        )
        val received = convert(message, metadataOnly = true)
        assertEquals("Real body", received.body)
        assertEquals(1, received.attachments.size)
        assertEquals("notes.txt", received.attachments[0].fileName)
        assertNull(received.attachments[0].content)
    }

    @Test
    fun `unnamed inline signature is not an expert material`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("Body with signature") },
                    MimeBodyPart().apply {
                        setContent(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0, 0xff.toByte()), "image/png")
                        disposition = Part.INLINE
                    }
                )
            )
        )
        val received = convert(message, metadataOnly = true)
        assertEquals("Body with signature", received.body)
        assertTrue(received.attachments.isEmpty())
    }

    @Test
    fun `unnamed binary parts without disposition never contaminate body in either mode`() {
        for (metadataOnly in listOf(false, true)) {
            for (mimeType in listOf("image/png", "application/octet-stream", "audio/mpeg", "video/mp4")) {
                val message = roundTrip(multipartMessage(parts = listOf(
                    MimeBodyPart().apply { setText("Expert reply") },
                    MimeBodyPart().apply {
                        setContent(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0, 0xff.toByte()), mimeType)
                    }
                )))
                val received = convert(message, metadataOnly = metadataOnly)
                assertEquals("Expert reply", received.body, "$mimeType metadataOnly=$metadataOnly")
                assertTrue(received.attachments.isEmpty())
            }
        }
    }

    @Test
    fun `ignored binary leaf is never opened`() {
        val binary = object : MimeBodyPart() {
            override fun getInputStream(): InputStream = error("Binary content must not be read")
            override fun getContent(): Any = error("Binary content must not be read")
        }.apply { setHeader("Content-Type", "image/png") }
        for (svc in listOf(service, metadataService)) {
            val result = svc.walkContent(binary,
                ImapMailReceiveService.MailSourceContext("unit-test-account", "Junk", 42, 506, null),
                System.nanoTime() + 10_000_000_000L)
            assertEquals("", result.bodyText)
            assertTrue(result.attachments.isEmpty())
        }
    }

    @Test
    fun `named png remains an attachment in either mode`() {
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        for (metadataOnly in listOf(false, true)) {
            val received = convert(roundTrip(multipartMessage(parts = listOf(
                MimeBodyPart().apply { setText("Expert reply") },
                MimeBodyPart().apply { setContent(bytes, "image/png"); fileName = "figure.png" }
            ))), metadataOnly = metadataOnly)
            assertEquals("Expert reply", received.body)
            assertEquals("figure.png", received.attachments.single().fileName)
            if (metadataOnly) assertNull(received.attachments.single().content)
            else assertTrue(bytes.contentEquals(received.attachments.single().content!!))
        }
    }

    @Test
    fun `unnamed attachment with attachment disposition registers with part path`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("Body") },
                    MimeBodyPart().apply {
                        setContent(ByteArray(4), "application/octet-stream")
                        disposition = Part.ATTACHMENT
                    }
                )
            )
        )
        val received = convert(message, metadataOnly = true)
        assertEquals(1, received.attachments.size)
        assertEquals("未命名附件-2", received.attachments[0].fileName)
        assertEquals("2", received.attachments[0].source?.partPath)
        assertNull(received.attachments[0].content)
    }

    @Test
    fun `nested rfc822 with filename is one opaque attachment`() {
        val session = Session.getDefaultInstance(Properties())
        val nested = MimeMessage(session).apply {
            setFrom(InternetAddress("inner@example.com"))
            subject = "nested subject"
            setText("Inner secret body")
            setHeader("Message-ID", "<inner-nested@example.com>")
        }
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("Outer body") },
                    MimeBodyPart().apply {
                        setContent(nested, "message/rfc822")
                        setFileName("original.eml")
                    }
                )
            )
        )
        val received = convert(message, metadataOnly = true)
        assertEquals("Outer body", received.body)
        assertEquals(1, received.attachments.size)
        assertEquals("original.eml", received.attachments[0].fileName)
        assertEquals("message/rfc822", received.attachments[0].contentType)
        assertNull(received.attachments[0].content)
        assertEquals("2", received.attachments[0].source?.partPath)
    }

    @Test
    fun `extractBody includes delivery-status segment for multipart report`() {
        val message = roundTrip(reportMimeDsn())
        val received = convert(message)
        assertTrue(received.body.contains("Status: 5.1.1"))
        assertTrue(received.body.contains("Delivery failed"))
    }

    @Test
    fun `extractBody does not duplicate content for multipart alternative`() {
        val message = roundTrip(alternativeMessage())
        val received = convert(message)
        assertEquals("Hello", received.body)
        assertEquals(1, Regex("Hello").findAll(received.body).count())
    }

    // ------------------------------------------------------------------
    // 受控 Google Drive 外链材料识别（I-1/I-2/I-5/I-6/I-7）
    // ------------------------------------------------------------------

    @Test
    fun `plain text drive link registers one metadata material and leaves body untouched`() {
        val body = "请查收材料：\n\nChina_Collaborator.zip <$DRIVE_SAMPLE_URL>"
        val message = roundTrip(
            multipartMessage(parts = listOf(MimeBodyPart().apply { setText(body) }))
        )

        val received = convert(message, metadataOnly = true)

        assertEquals(
            convert(message, metadataOnly = false).body,
            received.body,
            "正文不得因材料识别而改写（与 legacy 解析逐字一致）"
        )
        assertTrue(received.body.contains("China_Collaborator.zip <$DRIVE_SAMPLE_URL>"))
        assertFalse(received.bodyTruncated)
        assertTrue(received.attachments.isEmpty(), "外链与真实 MIME 附件必须分离")
        assertEquals(1, received.linkedMaterials.size)
        val material = received.linkedMaterials.single()
        assertEquals("China_Collaborator.zip", material.fileName)
        assertNull(material.content, "识别阶段不得携带内容")
        assertNull(material.contentType, "外链登记时 contentType 为空，由后续按文件名推断")
        val source = material.source
        assertNotNull(source)
        assertEquals("unit-test-account", source!!.accountCode)
        assertEquals("INBOX", source.folder)
        assertEquals(42L, source.uidValidity)
        assertEquals(7L, source.uid)
        assertEquals("gdrive:$DRIVE_SAMPLE_FILE_ID", source.partPath)
        assertEquals(received.messageId, source.messageId)
        assertNull(source.encodedSize)
        assertEquals("external-link", source.disposition)
    }

    @Test
    fun `html anchor and bare url for the same file id register exactly one material`() {
        val html = """
            <p>Here is the archive:</p>
            <p><a href="$DRIVE_SAMPLE_URL">China_Collaborator.zip</a></p>
            <p>Mirror: $DRIVE_SAMPLE_URL</p>
        """.trimIndent()
        val message = roundTrip(
            multipartMessage(parts = listOf(MimeBodyPart().apply { setContent(html, "text/html") }))
        )

        val received = convert(message, metadataOnly = true)

        assertEquals(1, received.linkedMaterials.size, "同一 fileId 在同一叶内至多一份")
        val material = received.linkedMaterials.single()
        assertEquals("China_Collaborator.zip", material.fileName, "锚文本优先于裸 URL 前缀")
        assertEquals("gdrive:$DRIVE_SAMPLE_FILE_ID", material.source?.partPath)
        assertFalse(received.body.contains("<a href"), "正文仍走既有 stripHtml，不保留标签")
    }

    @Test
    fun `multipart alternative plain and html forms of the same link register one material`() {
        val session = Session.getDefaultInstance(Properties())
        val message = MimeMessage(session)
        message.setFrom(InternetAddress("expert@university.edu"))
        message.subject = "Re: Introduction"
        message.setHeader("Message-ID", "<gdrive-alternative@example.com>")
        val multipart = MimeMultipart("alternative")
        multipart.addBodyPart(MimeBodyPart().apply { setText("China_Collaborator.zip <$DRIVE_SAMPLE_URL>") })
        multipart.addBodyPart(
            MimeBodyPart().apply {
                setContent("<p><a href=\"$DRIVE_SAMPLE_URL\">China_Collaborator.zip</a></p>", "text/html")
            }
        )
        message.setContent(multipart)
        message.saveChanges()

        val received = convert(roundTrip(message), metadataOnly = true)

        assertEquals(1, received.linkedMaterials.size, "plain + HTML 同 fileId 只登记一份")
        assertEquals("gdrive:$DRIVE_SAMPLE_FILE_ID", received.linkedMaterials.single().source?.partPath)
        assertEquals(
            "China_Collaborator.zip <$DRIVE_SAMPLE_URL>",
            received.body,
            "alternative 正文仍取首个非空分段"
        )
    }

    @Test
    fun `non file url shapes and quoted history never register materials`() {
        val fileId = DRIVE_SAMPLE_FILE_ID
        val rejected = listOf(
            "http://drive.google.com/file/d/$fileId/view",
            "https://drive.google.com.evil/file/d/$fileId/view",
            "https://drive.google.com:8443/file/d/$fileId/view",
            "https://user@drive.google.com/file/d/$fileId/view",
            "https://drive.google.com/open?id=$fileId",
            "https://drive.google.com/file/d/$fileId/edit",
            "https://drive.google.com/drive/folders/$fileId",
            "https://drive.google.com/file/d//view",
            "https://drive.google.com/file/d/${"A".repeat(249)}/view",
            "https://docs.google.com/document/d/$fileId/edit"
        )
        for (url in rejected) {
            val message = roundTrip(
                multipartMessage(parts = listOf(MimeBodyPart().apply { setText("See $url") }))
            )
            val received = convert(message, metadataOnly = true)
            assertTrue(
                received.linkedMaterials.isEmpty(),
                "must not register $url (got ${received.linkedMaterials.map { it.fileName }})"
            )
        }

        val quoted = """
            Thanks, here is the new reply.

            On 2026-09-10 10:00, Sam <sam@example.com> wrote:
            China_Collaborator.zip <$DRIVE_SAMPLE_URL>
        """.trimIndent()
        val quotedMessage = roundTrip(
            multipartMessage(parts = listOf(MimeBodyPart().apply { setText(quoted) }))
        )
        val quotedReceived = convert(quotedMessage, metadataOnly = true)
        assertTrue(
            quotedReceived.linkedMaterials.isEmpty(),
            "引用历史中的旧链接不得重复导入 (got ${quotedReceived.linkedMaterials.map { it.fileName }})"
        )
    }

    @Test
    fun `invalid anchor text falls back to the generated drive file name`() {
        val html = "<p><a href=\"$DRIVE_SAMPLE_URL\">click here</a></p>"
        val message = roundTrip(
            multipartMessage(parts = listOf(MimeBodyPart().apply { setContent(html, "text/html") }))
        )

        val received = convert(message, metadataOnly = true)

        assertEquals(
            "GoogleDrive-$DRIVE_SAMPLE_FILE_ID",
            received.linkedMaterials.single().fileName
        )
    }

    @Test
    fun `legacy attachment mode never registers linked materials`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("China_Collaborator.zip <$DRIVE_SAMPLE_URL>") },
                    attachmentPdf()
                )
            )
        )

        val received = convert(message, metadataOnly = false)

        assertTrue(received.linkedMaterials.isEmpty(), "legacy 附件模式不引入外链语义")
        assertEquals(1, received.attachments.size)
        assertNotNull(received.attachments[0].content)
    }

    @Test
    fun `metadata mode keeps mime attachments separate from drive materials`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("China_Collaborator.zip <$DRIVE_SAMPLE_URL>") },
                    attachmentPdf()
                )
            )
        )

        val received = convert(message, metadataOnly = true)

        assertEquals(listOf("2"), received.attachments.map { it.source?.partPath })
        assertEquals(listOf("gdrive:$DRIVE_SAMPLE_FILE_ID"), received.linkedMaterials.map { it.source?.partPath })
    }

    @Test
    fun `body over metadata cap is bounded and flagged while remaining readable`() {
        val longText = "a".repeat(200)
        val message = roundTrip(
            multipartMessage(
                parts = listOf(MimeBodyPart().apply { setText(longText) })
            )
        )
        val received = convert(message, tinyCap = true)
        assertTrue(received.bodyTruncated, "body over metadata cap must be flagged truncated")
        assertTrue(received.body.length <= 16, "body must be bounded by metadata cap")
        assertFalse(received.body.isEmpty())
    }

    @Test
    fun `mime node explosion raises explicit structure limit error`() {
        val limitedService = ImapMailReceiveService(
            MailAttachmentStorageProperties(metadataOnly = true, metadataMaxMimeNodes = 2)
        )
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("a") },
                    MimeBodyPart().apply { setText("b") },
                    MimeBodyPart().apply { setText("c") }
                )
            )
        )
        val failure = runCatching {
            limitedService.convertToReceivedMail(
                message as MimeMessage,
                account = account,
                folder = "INBOX",
                uidValidity = 42L,
                imapUid = 8L
            )
        }.exceptionOrNull()
        assertTrue(
            failure is MetadataStructureLimitException,
            "node overflow must raise an explicit retryable error, got ${failure?.javaClass?.simpleName}"
        )
    }

    @Test
    fun `metadata deadline expiry raises explicit timeout error`() {
        val expiredService = ImapMailReceiveService(
            MailAttachmentStorageProperties(metadataOnly = true, metadataTotalTimeoutSeconds = 0)
        )
        val message = roundTrip(
            multipartMessage(parts = listOf(MimeBodyPart().apply { setText("body") }))
        )
        val failure = runCatching {
            expiredService.convertToReceivedMail(
                message as MimeMessage,
                account = account,
                folder = "INBOX",
                uidValidity = 42L,
                imapUid = 9L
            )
        }.exceptionOrNull()
        assertTrue(
            failure is MetadataTimeoutException,
            "deadline expiry must raise an explicit retryable error, got ${failure?.javaClass?.simpleName}"
        )
    }

    // ------------------------------------------------------------------
    // I-2 原始顶层收件人解析（逻辑账号路由的唯一依据）
    // ------------------------------------------------------------------

    @Test
    fun `missing to and cc headers yield no recipient addresses`() {
        val message = roundTrip(multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") })))

        val received = convert(message, metadataOnly = true)

        assertTrue(received.recipientAddresses.isEmpty(), "缺头必须为空列表，绝不猜测收件人")
        assertEquals("Hello body", received.body)
        assertEquals(7L, received.imapUid)
    }

    @Test
    fun `top level to and cc addresses keep order and strip display names`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(MimeBodyPart().apply { setText("Hello body") }),
                to = "\"LuKai Team\" <updates@qftechtalent.com>, QF <qf@qftechtalent.com>",
                cc = "third@qftechtalent.com, \"Fourth\" <fourth@qftechtalent.com>"
            )
        )

        val received = convert(message, metadataOnly = true)

        assertEquals(
            listOf(
                "updates@qftechtalent.com",
                "qf@qftechtalent.com",
                "third@qftechtalent.com",
                "fourth@qftechtalent.com"
            ),
            received.recipientAddresses,
            "To 在前、Cc 在后，保持头内顺序并只保留邮箱地址"
        )
    }

    @Test
    fun `recipient address case is preserved for case-insensitive routing`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(MimeBodyPart().apply { setText("Hello body") }),
                to = "Owner@Example.COM"
            )
        )

        val received = convert(message, metadataOnly = true)

        assertEquals(listOf("Owner@Example.COM"), received.recipientAddresses)
    }

    @Test
    fun `nested rfc822 to header never becomes a routing recipient`() {
        val session = Session.getDefaultInstance(Properties())
        val nested = MimeMessage(session).apply {
            setFrom(InternetAddress("inner@example.com"))
            subject = "nested subject"
            setHeader("To", "nested-recipient@qftechtalent.com")
            setHeader("Message-ID", "<inner-nested@example.com>")
            setText("Inner secret body")
        }
        val message = roundTrip(
            multipartMessage(
                parts = listOf(
                    MimeBodyPart().apply { setText("Outer body") },
                    MimeBodyPart().apply {
                        setContent(nested, "message/rfc822")
                        setFileName("original.eml")
                    }
                ),
                to = "outer-recipient@qftechtalent.com"
            )
        )

        val received = convert(message, metadataOnly = true)

        assertEquals(
            listOf("outer-recipient@qftechtalent.com"),
            received.recipientAddresses,
            "只读顶层头：嵌套 message/rfc822 的 To 绝不参与路由"
        )
    }

    @Test
    fun `malformed recipient header never blocks receiving`() {
        val message = roundTrip(
            multipartMessage(
                parts = listOf(MimeBodyPart().apply { setText("Hello body") }),
                to = "not-an-address"
            )
        )

        val received = convert(message, metadataOnly = true)

        assertEquals("Hello body", received.body)
        assertEquals(42L, received.uidValidity)
    }

    @Test
    fun `top-level auto-submitted is normalized and params are stripped`() {
        val message = multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") }))
        message.setHeader("Auto-Submitted", "Auto-Replied; owner=ml@university.edu")

        val received = convert(message, metadataOnly = true)

        assertEquals("auto-replied", received.autoSubmitted)
        assertEquals("Hello body", received.body)
    }

    @Test
    fun `non auto-replied and conflicting auto-submitted values never count as a single hit`() {
        val noHeader = multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") }))
        noHeader.setHeader("Auto-Submitted", "no")
        assertEquals("no", convert(noHeader, metadataOnly = true).autoSubmitted)

        val generated = multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") }))
        generated.setHeader("Auto-Submitted", "auto-generated")
        assertEquals("auto-generated", convert(generated, metadataOnly = true).autoSubmitted)

        val conflicting = multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") }))
        conflicting.addHeader("Auto-Submitted", "auto-replied")
        conflicting.addHeader("Auto-Submitted", "no")
        assertNull(convert(conflicting, metadataOnly = true).autoSubmitted)
    }

    @Test
    fun `duplicate identical auto-submitted headers do not collapse into a single hit`() {
        val duplicated = multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") }))
        duplicated.addHeader("Auto-Submitted", "auto-replied")
        duplicated.addHeader("Auto-Submitted", "auto-replied")
        assertNull(
            convert(duplicated, metadataOnly = true).autoSubmitted,
            "重复（即使值相同）头不得折叠成单值命中"
        )

        val single = multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") }))
        single.setHeader("Auto-Submitted", "auto-replied")
        assertEquals("auto-replied", convert(single, metadataOnly = true).autoSubmitted)
    }

    @Test
    fun `real imap received date is converted once and marked reliable`() {
        val date = java.util.Date(1_760_000_000_000L)
        val message = FixedReceivedDateMessage(Session.getDefaultInstance(Properties()), date)
        message.setFrom(InternetAddress("expert@university.edu"))
        message.subject = "Re: Introduction"
        message.setHeader("Message-ID", "<received-date@example.com>")
        val multipart = MimeMultipart("mixed")
        multipart.addBodyPart(MimeBodyPart().apply { setText("Hello body") })
        message.setContent(multipart)
        message.saveChanges()

        val received = convert(message, metadataOnly = true)

        assertTrue(received.receivedAtReliable)
        assertEquals(
            date.toInstant().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime(),
            received.receivedAt
        )
    }

    @Test
    fun `missing imap received date keeps the fallback time but is never reliable`() {
        val received = convert(
            multipartMessage(parts = listOf(MimeBodyPart().apply { setText("Hello body") })),
            metadataOnly = true
        )

        assertFalse(received.receivedAtReliable, "缺失真实到达时间时不得把 fallback 当可判定时间")
        assertNotNull(received.receivedAt)
    }

    private fun subjectMessage(subject: String): MimeMessage {
        val session = Session.getDefaultInstance(Properties())
        val message = MimeMessage(session)
        message.setFrom(InternetAddress("expert@university.edu"))
        message.subject = subject
        message.setHeader("Message-ID", "<subject-fixture@example.com>")
        val multipart = MimeMultipart("mixed")
        multipart.addBodyPart(MimeBodyPart().apply { setText("Hello body") })
        message.setContent(multipart)
        message.saveChanges()
        return roundTrip(message)
    }

    private fun roundTrip(message: MimeMessage): MimeMessage {
        val buf = ByteArrayOutputStream()
        message.writeTo(buf)
        return MimeMessage(
            Session.getDefaultInstance(Properties()),
            ByteArrayInputStream(buf.toByteArray())
        )
    }

    private fun multipartMessage(
        parts: List<MimeBodyPart>,
        to: String? = null,
        cc: String? = null,
        subtype: String = "mixed"
    ): MimeMessage {
        val session = Session.getDefaultInstance(Properties())
        val message = MimeMessage(session)
        message.setFrom(InternetAddress("expert@university.edu"))
        message.subject = "Re: Introduction"
        message.setHeader("Message-ID", "<unit-test@example.com>")
        to?.let { message.setHeader("To", it) }
        cc?.let { message.setHeader("Cc", it) }
        val multipart = MimeMultipart(subtype)
        parts.forEach { multipart.addBodyPart(it) }
        message.setContent(multipart)
        message.saveChanges()
        return message
    }

    private fun attachmentPdf(): MimeBodyPart =
        MimeBodyPart().apply {
            setContent("pdf-bytes".toByteArray(), "application/pdf")
            setFileName("cv.pdf")
        }

    private fun reportMimeDsn(): MimeMessage {
        val session = Session.getDefaultInstance(Properties())
        val message = MimeMessage(session)
        message.setFrom(InternetAddress("system@example.com"))
        message.subject = "notice"
        message.setHeader("Message-ID", "<report-mime@example.com>")

        val multipart = MimeMultipart("report; report-type=delivery-status")
        val textPart = MimeBodyPart()
        textPart.setText("Delivery failed")
        multipart.addBodyPart(textPart)

        val dsnPart = MimeBodyPart()
        dsnPart.setContent(
            """
            Reporting-MTA: dns; example.com
            Status: 5.1.1
            """.trimIndent(),
            "message/delivery-status"
        )
        multipart.addBodyPart(dsnPart)

        message.setContent(multipart)
        message.saveChanges()
        return message
    }

    private fun alternativeMessage(): MimeMessage {
        val session = Session.getDefaultInstance(Properties())
        val message = MimeMessage(session)
        message.setFrom(InternetAddress("expert@university.edu"))
        message.subject = "Re: Introduction"
        message.setHeader("Message-ID", "<alternative@example.com>")

        val multipart = MimeMultipart("alternative")
        val plainPart = MimeBodyPart()
        plainPart.setText("Hello")
        multipart.addBodyPart(plainPart)

        val htmlPart = MimeBodyPart()
        htmlPart.setContent("<p>Hello</p>", "text/html")
        multipart.addBodyPart(htmlPart)

        message.setContent(multipart)
        message.saveChanges()
        return message
    }

    @Test
    fun `gbk and gb2312 plain text bodies decode without replacement characters`() {
        val gbkText = "Dear LuKai,\r\n\r\n感谢您的邮件，我非常愿意考虑这样的机会，请您随时联系我。"
        val gbkBase64 = java.util.Base64.getMimeEncoder().encodeToString(gbkText.toByteArray(java.nio.charset.Charset.forName("GBK")))
        val gbkMessage = rawMimeMessage(
            """
            From: yixin.chen@mpinat.mpg.de
            Subject: Re: An enquiry about advisory work with companies in China
            Message-ID: <gbk-plain@example.com>
            MIME-Version: 1.0
            Content-Type: text/plain; charset="gbk"
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            gbkBase64
        )

        for (metadataOnly in listOf(false, true)) {
            val received = convert(gbkMessage, metadataOnly = metadataOnly)
            assertTrue(received.body.contains("感谢您的邮件，我非常愿意考虑这样的机会，请您随时联系我。"), received.body)
            assertFalse(received.body.contains('\uFFFD'), received.body)
        }

        // GB2312 声明但包含 GB18030/GBK 扩展字符（如“镕”“€”），应按 GB18030 超集正常解码
        val gb18030Text = "您好，我是王镕，预算约100€。"
        val gb18030Base64 = java.util.Base64.getMimeEncoder().encodeToString(
            gb18030Text.toByteArray(java.nio.charset.Charset.forName("GB18030"))
        )
        val gb2312Message = rawMimeMessage(
            """
            From: expert@example.com
            Subject: Re: Test GB2312 superset
            Message-ID: <gb2312-superset@example.com>
            MIME-Version: 1.0
            Content-Type: text/plain; charset=gb2312
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            gb18030Base64
        )
        val receivedSuperset = convert(gb2312Message, metadataOnly = true)
        assertEquals(gb18030Text, receivedSuperset.body)
        assertFalse(receivedSuperset.body.contains('\uFFFD'))
    }

    @Test
    fun `gbk html bodies decode via header charset or meta charset`() {
        val gbk = java.nio.charset.Charset.forName("GBK")
        val htmlWithHeader = "<html><body><p>感谢来信，我对启明项目很感兴趣。</p></body></html>"
        val msgHeader = rawMimeMessage(
            """
            From: expert@example.com
            Subject: Re: HTML GBK
            Message-ID: <gbk-html-header@example.com>
            MIME-Version: 1.0
            Content-Type: text/html; charset=GBK
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            java.util.Base64.getMimeEncoder().encodeToString(htmlWithHeader.toByteArray(gbk))
        )
        assertEquals("感谢来信，我对启明项目很感兴趣。", convert(msgHeader, metadataOnly = true).body)

        val htmlWithMeta = """<html><head><meta http-equiv="Content-Type" content="text/html; charset=gb2312"></head><body><p>请发一下项目资料。</p></body></html>"""
        val msgMeta = rawMimeMessage(
            """
            From: expert@example.com
            Subject: Re: HTML meta GB2312
            Message-ID: <gbk-html-meta@example.com>
            MIME-Version: 1.0
            Content-Type: text/html
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            java.util.Base64.getMimeEncoder().encodeToString(htmlWithMeta.toByteArray(gbk))
        )
        assertEquals("请发一下项目资料。", convert(msgMeta, metadataOnly = true).body)
    }

    @Test
    fun `missing or unknown charset falls back safely between utf8 and gb18030`() {
        val gbk = java.nio.charset.Charset.forName("GBK")
        val gbkNoCharset = rawMimeMessage(
            """
            From: expert@example.com
            Subject: Re: No charset GBK
            Message-ID: <no-charset-gbk@example.com>
            MIME-Version: 1.0
            Content-Type: text/plain
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            java.util.Base64.getMimeEncoder().encodeToString("中文内容未声明编码".toByteArray(gbk))
        )
        assertEquals("中文内容未声明编码", convert(gbkNoCharset, metadataOnly = true).body)

        val unknownCharsetUtf8 = rawMimeMessage(
            """
            From: expert@example.com
            Subject: Re: Unknown charset UTF-8
            Message-ID: <unknown-charset-utf8@example.com>
            MIME-Version: 1.0
            Content-Type: text/plain; charset=x-bogus-999
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            java.util.Base64.getMimeEncoder().encodeToString("未知编码回退UTF8".toByteArray(Charsets.UTF_8))
        )
        assertEquals("未知编码回退UTF8", convert(unknownCharsetUtf8, metadataOnly = true).body)
    }

    @Test
    fun `truncated multibyte gbk and utf8 streams stay bounded without error`() {
        val gbk = java.nio.charset.Charset.forName("GBK")
        // 16 字节上限：前 1 字节 ASCII 'A' + 后续 2 字节汉字会在第 16 字节处劈开一个 GBK 字符
        val gbkPayload = "A" + "感谢您的邮件我非常愿意考虑"
        val gbkMsg = rawMimeMessage(
            """
            From: expert@example.com
            Subject: Re: Truncated GBK
            Message-ID: <trunc-gbk@example.com>
            MIME-Version: 1.0
            Content-Type: text/plain; charset=gbk
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            java.util.Base64.getMimeEncoder().encodeToString(gbkPayload.toByteArray(gbk))
        )
        val gbkResult = convert(gbkMsg, tinyCap = true)
        assertTrue(gbkResult.bodyTruncated)
        assertTrue(gbkResult.body.startsWith("A感谢您的邮件我"), gbkResult.body)

        // 无 charset 声明的 UTF-8 在第 16 字节截断（5 个汉字 = 15 字节 + 1 字节半个汉字），不应误判为 GB18030
        val utf8Payload = "感谢您的邮件我非常愿意"
        val utf8Msg = rawMimeMessage(
            """
            From: expert@example.com
            Subject: Re: Truncated UTF-8 no charset
            Message-ID: <trunc-utf8@example.com>
            MIME-Version: 1.0
            Content-Type: text/plain
            Content-Transfer-Encoding: base64
            """.trimIndent(),
            java.util.Base64.getMimeEncoder().encodeToString(utf8Payload.toByteArray(Charsets.UTF_8))
        )
        val utf8Result = convert(utf8Msg, tinyCap = true)
        assertTrue(utf8Result.bodyTruncated)
        assertTrue(utf8Result.body.startsWith("感谢您的邮"), utf8Result.body)
    }

    @Test
    fun `inline and related embedded images are ignored while attachment images and inline pdfs are kept`() {
        val session = Session.getInstance(Properties())
        val related = MimeMultipart("related").apply {
            addBodyPart(MimeBodyPart().apply {
                setContent("<p>Hi</p><img src=\"cid:sig1\">", "text/html; charset=UTF-8")
            })
            // 带文件名的 inline 签名图
            addBodyPart(MimeBodyPart().apply {
                setContent(ByteArray(32) { 1 }, "IMAGE/PNG; name=\"image.png\"")
                fileName = "image.png"
                disposition = Part.INLINE
                setHeader("Content-ID", "<sig1>")
            })
            // 缺少 Content-Disposition 的 multipart/related 内联图（仅 Content-Type 携带 name）
            addBodyPart(MimeBodyPart().apply {
                setContent(ByteArray(32) { 2 }, "image/png; name=\"image001.png\"")
                setHeader("Content-Type", "image/png; name=\"image001.png\"")
                removeHeader("Content-Disposition")
            })
        }
        val mixed = MimeMultipart("mixed").apply {
            addBodyPart(MimeBodyPart().apply { setContent(related) })
            // 顶层无 disposition 但带 Content-ID 的内联图
            addBodyPart(MimeBodyPart().apply {
                setContent(ByteArray(32) { 3 }, "image/jpeg; name=\"logo.jpg\"")
                setHeader("Content-Type", "image/jpeg; name=\"logo.jpg\"")
                removeHeader("Content-Disposition")
                setHeader("Content-ID", "<logo>")
            })
            // 真正的 attachment 图片（护照扫描件）→ 必须保留
            addBodyPart(MimeBodyPart().apply {
                setContent(ByteArray(64) { 4 }, "image/jpeg; name=\"passport.jpg\"")
                fileName = "passport.jpg"
                disposition = Part.ATTACHMENT
            })
            // Apple Mail 风格的 inline PDF 简历 → 必须保留
            addBodyPart(MimeBodyPart().apply {
                setContent("pdf-bytes".toByteArray(), "application/pdf; name=\"CV.pdf\"")
                fileName = "CV.pdf"
                disposition = Part.INLINE
            })
        }
        val message = MimeMessage(session).apply {
            setFrom(InternetAddress("expert@example.com"))
            subject = "Re: Materials"
            setContent(mixed)
            saveChanges()
        }
        val roundTripped = roundTrip(message)

        for (metadataOnly in listOf(false, true)) {
            val received = convert(roundTripped, metadataOnly = metadataOnly)
            assertEquals(listOf("passport.jpg", "CV.pdf"), received.attachments.map { it.fileName })
        }
    }

    private fun rawMimeMessage(headers: String, body: String): MimeMessage {
        val session = Session.getInstance(Properties())
        val raw = "$headers\r\n\r\n$body"
            .replace("\r\n", "\n")
            .replace("\n", "\r\n")
        return MimeMessage(session, ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1)))
    }
}

/**
 * 仅头可读的假消息（I-4/P3）：任何正文/附件内容访问（getContent / 附件 inputStream）
 * 都抛 IOException 并计数。subject 解码只允许操作已读到的 header 字符串；若实现
 * 顺手触发内容访问，计数断言立即失败。
 */
private class ContentBlockedMessage(session: Session) : MimeMessage(session) {
    var contentAccesses = 0
        private set
    var streamAccesses = 0
        private set

    override fun getContent(): Any {
        contentAccesses++
        throw IOException("content access blocked by fixture")
    }

    override fun getInputStream(): InputStream {
        streamAccesses++
        throw IOException("stream access blocked by fixture")
    }
}

/** 固定 IMAP `receivedDate` 的夹具（MimeMessage 不提供公开 setter，只读日期由服务端提供）。 */
private class FixedReceivedDateMessage(
    session: Session,
    private val receivedDate: java.util.Date
) : MimeMessage(session) {
    override fun getReceivedDate(): java.util.Date = receivedDate
}
