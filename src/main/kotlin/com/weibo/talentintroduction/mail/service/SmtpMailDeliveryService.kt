package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.campaign.service.ExpertContactArchiveGuard
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import org.slf4j.LoggerFactory
import org.springframework.mail.MailException
import org.springframework.stereotype.Service
import javax.mail.AuthenticationFailedException
import javax.mail.MessagingException
import javax.mail.SendFailedException

@Service
class SmtpMailDeliveryService(
    private val smtpSenderFactory: SmtpSenderFactory,
    private val unsubscribeTokenService: UnsubscribeTokenService,
    private val mailContentService: MailContentService,
    private val emailSuppressionService: EmailSuppressionService,
    private val mailOpenTrackingService: MailOpenTrackingService,
    private val archiveGuard: ExpertContactArchiveGuard? = null
) : MailDeliveryService {
    @org.springframework.transaction.annotation.Transactional(noRollbackFor = [Exception::class])
    override fun send(account: MailSenderAccount, mail: ComposedMail): DeliveredMail {
        mail.expertContactId?.let { archiveGuard?.requireActive(it) }
        // I-1: 兜底 fail-closed 拦截。必须位于接触任何 SMTP 资源（getSender）之前；
        // 命中且未显式 override 时抛异常，绝不返回 DeliveredMail（I-2）。
        if (!mail.allowSuppressedRecipient && emailSuppressionService.isSuppressed(mail.to)) {
            throw RecipientSuppressedException(mail.to)
        }
        val normalizedCc = CcRecipientsCodec.normalizeAndValidate(mail.cc, mail.to)
        if (!mail.allowSuppressedRecipient) {
            normalizedCc.firstOrNull { emailSuppressionService.isSuppressed(it) }?.let { suppressed ->
                throw RecipientSuppressedException(suppressed)
            }
        }
        val cleanedMail = if (mail.html) mail.copy(body = mailContentService.stripOpenTrackingImages(mail.body)) else mail
        var openTrackingId: Long? = null
        val wireMail = if (!mail.isReply &&
            mail.inReplyTo.isNullOrBlank() && mail.references.isNullOrBlank() &&
            !REPLY_SUBJECT.containsMatchIn(mail.subject)
        ) {
            try {
                val reservation = mailOpenTrackingService.reserve(mail.to)
                if (reservation == null) cleanedMail else {
                    val html = if (cleanedMail.html) cleanedMail.body else mailContentService.plainTextToHtml(cleanedMail.body)
                    val pixel = "<img data-mail-open-tracking=\"1\" src=\"${escapeAttribute(reservation.url)}\" width=\"1\" height=\"1\" alt=\"\">"
                    val bodyEnd = BODY_END.findAll(html).lastOrNull()?.range?.first ?: html.length
                    val trackedHtml = html.substring(0, bodyEnd) + pixel + html.substring(bodyEnd)
                    openTrackingId = reservation.id
                    if (cleanedMail.html) cleanedMail.copy(body = trackedHtml)
                    else cleanedMail.copy(body = trackedHtml, html = true, text = cleanedMail.body)
                }
            } catch (e: Exception) {
                log.warn("Mail open tracking preparation unavailable: {}", e.javaClass.simpleName)
                openTrackingId = null
                cleanedMail
            }
        } else cleanedMail

        val sender = smtpSenderFactory.getSender(account)

        val mailSession = sender.session
        val message = if (mail.messageId != null) {
            object : javax.mail.internet.MimeMessage(mailSession) {
                override fun updateMessageID() {
                    setHeader("Message-ID", mail.messageId)
                }
            }
        } else {
            sender.createMimeMessage()
        }

        // J-2: 仅在 senderDisplayName trim 后非空时使用显示名；非 ASCII 由三参构造器
        // 完成 RFC 2047 编码，禁止手工拼接。为空时逐字退回裸地址形态。
        val displayName = account.senderDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        if (displayName != null) {
            message.setFrom(javax.mail.internet.InternetAddress(account.senderEmail, displayName, "UTF-8"))
        } else {
            message.setFrom(account.senderEmail)
        }
        message.setRecipients(javax.mail.Message.RecipientType.TO, mail.to)
        if (normalizedCc.isNotEmpty()) {
            message.setRecipients(
                javax.mail.Message.RecipientType.CC,
                normalizedCc.map { javax.mail.internet.InternetAddress(it) }.toTypedArray()
            )
        }
        message.subject = mail.subject
        mail.inReplyTo?.takeIf { it.isNotBlank() }?.let { message.setHeader("In-Reply-To", it) }
        mail.references?.takeIf { it.isNotBlank() }?.let { message.setHeader("References", it) }
        val calendar = mail.calendarAttachment
        val outboundAttachments = mail.outboundAttachments
        if (calendar == null && outboundAttachments.isEmpty()) {
            // fast-p 02 (I-3): 无附件分支逐字保留旧实现（正文/MIME 与旧状态机完全一致）。
            if (wireMail.html) {
                val plain = wireMail.text?.takeIf { it.isNotBlank() }
                    ?: mailContentService.htmlToPlainText(wireMail.body)
                val multipart = javax.mail.internet.MimeMultipart("alternative")
                multipart.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                    setText(plain, Charsets.UTF_8.name())
                })
                multipart.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                    setContent(wireMail.body, "text/html; charset=UTF-8")
                })
                message.setContent(multipart)
            } else {
                message.setText(wireMail.body, Charsets.UTF_8.name())
            }
        } else {
            // 任一附件存在 → multipart/mixed 外层；part 1 包原文（当 ICS 含 METHOD:REQUEST 等
            // iMIP 方法时，在 multipart/alternative 中内嵌 text/calendar; method=<METHOD> 以支持
            // Gmail/Outlook/Apple Mail 顶部 RSVP 确认卡片），之后保留 ICS 附件兜底兼容老客户端，
            // 再按选择顺序附通用附件。
            val mixed = javax.mail.internet.MimeMultipart("mixed")
            val calendarMethod = calendar?.let { extractCalendarMethod(it.icsText) }
            mixed.addBodyPart(originalBodyPart(wireMail, calendar, calendarMethod))
            if (calendar != null) {
                val attachmentContentType = if (calendarMethod != null) {
                    "text/calendar; charset=UTF-8; method=$calendarMethod"
                } else {
                    calendar.contentType
                }
                mixed.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                    dataHandler = javax.activation.DataHandler(
                        javax.mail.util.ByteArrayDataSource(
                            calendar.icsText.toByteArray(Charsets.UTF_8),
                            attachmentContentType
                        )
                    )
                    fileName = calendar.filename
                    disposition = javax.mail.Part.ATTACHMENT
                })
            }
            outboundAttachments.forEach { file ->
                mixed.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                    dataHandler = javax.activation.DataHandler(
                        javax.mail.util.ByteArrayDataSource(file.bytes, file.snapshot.contentType)
                    )
                    fileName = file.snapshot.filename
                    disposition = javax.mail.Part.ATTACHMENT
                })
            }
            message.setContent(mixed)
        }

        if (unsubscribeTokenService.enabled()) {
            val httpsUrl = unsubscribeTokenService.unsubscribeUrl(mail.to)
            val mailto = "mailto:${account.senderEmail}?subject=unsubscribe"
            message.addHeader("List-Unsubscribe", "<$httpsUrl>, <$mailto>")
            message.addHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click")
        }

        return try {
            sender.send(message)
            DeliveredMail(
                messageId = message.messageID ?: mail.messageId,
                status = "SENT",
                openTrackingId = openTrackingId
            )
        } catch (e: SendFailedException) {
            SmtpErrorClassifier.fromSendFailedException(e, mail.messageId)
        } catch (e: AuthenticationFailedException) {
            SmtpErrorClassifier.fromAuthenticationFailedException(e, mail.messageId)
        } catch (e: MessagingException) {
            SmtpErrorClassifier.fromMessagingException(e, mail.messageId)
        } catch (e: MailException) {
            SmtpErrorClassifier.fromMailException(e, mail.messageId)
        }
    }

    /**
     * mixed 外层的 part 1：html 或携带 iMIP 日历邀请时构造 multipart/alternative
     * （plain [+ html] [+ inline text/calendar; method=...]），否则单 text/plain。
     */
    private fun originalBodyPart(
        mail: ComposedMail,
        calendar: CalendarAttachmentSnapshot? = null,
        calendarMethod: String? = null
    ): javax.mail.internet.MimeBodyPart =
        javax.mail.internet.MimeBodyPart().apply {
            val includeInlineCalendar = calendar != null && calendarMethod != null
            if (mail.html || includeInlineCalendar) {
                val alternative = javax.mail.internet.MimeMultipart("alternative")
                if (mail.html) {
                    val plain = mail.text?.takeIf { it.isNotBlank() }
                        ?: mailContentService.htmlToPlainText(mail.body)
                    alternative.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                        setText(plain, Charsets.UTF_8.name())
                    })
                    alternative.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                        setContent(mail.body, "text/html; charset=UTF-8")
                    })
                } else {
                    alternative.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                        setText(mail.body, Charsets.UTF_8.name())
                    })
                }
                if (includeInlineCalendar) {
                    alternative.addBodyPart(javax.mail.internet.MimeBodyPart().apply {
                        dataHandler = javax.activation.DataHandler(
                            javax.mail.util.ByteArrayDataSource(
                                calendar!!.icsText.toByteArray(Charsets.UTF_8),
                                "text/calendar; charset=UTF-8; method=$calendarMethod"
                            )
                        )
                    })
                }
                setContent(alternative, alternative.contentType)
            } else {
                setText(mail.body, Charsets.UTF_8.name())
            }
        }

    private fun extractCalendarMethod(icsText: String): String? {
        val unfolded = icsText.replace("\r\n ", "").replace("\r\n\t", "")
        return unfolded.lineSequence()
            .map { it.trim() }
            .firstNotNullOfOrNull { line ->
                if (line.startsWith("METHOD:", ignoreCase = true)) {
                    line.substringAfter(':').trim().uppercase()
                        .takeIf { CALENDAR_METHOD_REGEX.matches(it) }
                } else {
                    null
                }
            }
    }

    private fun escapeAttribute(value: String): String = value
        .replace("&", "&amp;").replace("\"", "&quot;")
        .replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;")

    private companion object {
        val log = LoggerFactory.getLogger(SmtpMailDeliveryService::class.java)
        val REPLY_SUBJECT = Regex("""(?i)^\s*(?:re(?:\[\d+\])?|回复|答复)\s*[:：]""")
        val BODY_END = Regex("</body\\s*>", RegexOption.IGNORE_CASE)
        val CALENDAR_METHOD_REGEX = Regex("^[A-Z0-9-]+$")
    }
}
