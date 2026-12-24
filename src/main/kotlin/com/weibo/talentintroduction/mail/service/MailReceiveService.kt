package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import java.time.LocalDateTime

interface MailReceiveService {
    /** Snapshot only: never fetch old message bodies or change their flags. */
    fun currentInboxPosition(account: MailSenderAccount): InboxPosition

    fun fetchInboundSince(account: MailSenderAccount, afterUid: Long, maxMessages: Int): InboundFetchResult

    fun fetchByUids(account: MailSenderAccount, uids: List<Long>): List<ReceivedMail>

    fun markSeen(account: MailSenderAccount, imapUid: Long)

    fun listReceiveFolders(account: MailSenderAccount): List<String> = listOf("INBOX")

    fun fetchInboundSince(account: MailSenderAccount, afterUid: Long, maxMessages: Int, folder: String): InboundFetchResult {
        require(folder == "INBOX")
        return fetchInboundSince(account, afterUid, maxMessages)
    }

    fun markSeen(account: MailSenderAccount, imapUid: Long, folder: String) {
        require(folder == "INBOX")
        markSeen(account, imapUid)
    }
}

data class InboxPosition(val uidValidity: Long, val lastUid: Long)

data class InboundFetchResult(
    val mails: List<ReceivedMail>,
    val uidValidity: Long,
    val maxUidInWindow: Long
)

data class ReceivedMail(
    val imapUid: Long,
    val from: String,
    val subject: String?,
    val body: String,
    val messageId: String?,
    val inReplyTo: String?,
    /**
     * 原始顶层 `To`/`Cc` 的邮箱地址（I-2 逻辑账号路由的唯一依据）：只读顶层头字段，
     * To 在前、Cc 在后、保持出现顺序、不去重；缺头或无法解析时为空列表
     * （默认值保证旧构造/旧测试兼容）。
     */
    val recipientAddresses: List<String> = emptyList(),
    val receivedAt: LocalDateTime,
    val attachments: List<ReceivedMailAttachment> = emptyList(),
    /** 实际 IMAP UIDVALIDITY（04 持久化契约：新收信必须为正值，不能补猜）。 */
    val uidValidity: Long = 0L,
    /** 正文是否因超过单信读取上限而被有界截断（默认 false；true 时后续必须转人工，不得自动回复）。 */
    val bodyTruncated: Boolean = false,
    /**
     * 正文中的受控 Google Drive 文件分享链接（I-2/I-3）：只登记元数据、content 恒为 null，
     * 与 MIME [attachments] 分离——self-check/bounce/DMARC 等机器邮件继续只读真实 MIME
     * 附件，linked material 只在公共业务事务入口并入资料写链。
     */
    val linkedMaterials: List<ReceivedMailAttachment> = emptyList(),
    /**
     * I-1（首封自动回复）：规范化后的顶层 `Auto-Submitted`（去参数、小写）。只在内存中
     * 传递，不落库；缺失/重复冲突时为 null。`no`/`auto-generated` 等值不等于命中。
     */
    val autoSubmitted: String? = null,
    /**
     * I-2：`receivedAt` 是否来自 IMAP 实际 `receivedDate`；false 表示缺失时间后的
     * fallback（now），绝不能用于五分钟窗口判断。
     */
    val receivedAtReliable: Boolean = false,
    val folder: String = "INBOX",
    /** 实际登录账号，不是业务收件人或转发组主账号。 */
    val sourceAccountCode: String? = null,
    /** 补收不自动发信。 */
    val recoveryOnly: Boolean = false,
    /** 入站 iMIP 日历回执（METHOD:REPLY 解析出的 UID 与 PARTSTAT），供自动同步会议确认状态。 */
    val calendarRsvp: InboundCalendarRsvp? = null
)

data class InboundCalendarRsvp(
    val uid: String?,
    val partstat: String,
    val method: String = "REPLY"
)

/** 纯函数解析 RFC 5545 METHOD:REPLY 日历回执中的 UID 与 ATTENDEE PARTSTAT。 */
object InboundCalendarRsvpParser {
    private val VALID_PARTSTATS = setOf("ACCEPTED", "DECLINED", "TENTATIVE")
    private val PARTSTAT_PARAM = Regex("""(?:^|;)PARTSTAT=([A-Z-]+)(?:;|$)""", RegexOption.IGNORE_CASE)

    fun parse(icsText: String?): InboundCalendarRsvp? {
        if (icsText.isNullOrBlank()) return null
        val unfolded = icsText
            .replace("\r\n ", "")
            .replace("\r\n\t", "")
            .replace("\n ", "")
            .replace("\n\t", "")
        var method: String? = null
        var uid: String? = null
        var partstat: String? = null
        for (rawLine in unfolded.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val nameAndParams = line.substring(0, colonIdx)
            val value = line.substring(colonIdx + 1).trim()
            val propName = nameAndParams.substringBefore(';').uppercase()
            when (propName) {
                "METHOD" -> if (method == null) method = value.uppercase()
                "UID" -> if (uid == null && value.isNotEmpty()) uid = value
                "ATTENDEE" -> if (partstat == null) {
                    val params = nameAndParams.substringAfter(';', "")
                    val found = PARTSTAT_PARAM.find(params)?.groupValues?.get(1)?.uppercase()
                    if (found in VALID_PARTSTATS) {
                        partstat = found
                    }
                }
            }
        }
        if (method != "REPLY" || partstat == null) return null
        return InboundCalendarRsvp(uid = uid, partstat = partstat, method = method)
    }
}

/**
 * 远端附件来源描述（I-1：metadataOnly 模式下 content=null，定位信息只存在于
 * source；partPath 是点分 1-based MIME 路径，或受控外链来源的 `gdrive:{fileId}`
 * （见 [GoogleDriveMaterialSource]），绝不按文件名定位）。
 */
data class ImapAttachmentSource(
    val accountCode: String,
    val folder: String,
    val uidValidity: Long,
    val uid: Long,
    val partPath: String,
    val messageId: String? = null,
    /** BODYSTRUCTURE 编码大小，只是估算；永不写入实际 file_size。 */
    val encodedSize: Long? = null,
    val disposition: String? = null
)

data class ReceivedMailAttachment(
    val fileName: String,
    val contentType: String?,
    /** metadataOnly 模式下恒为 null（配合 [source] 使用）；旧模式非 null，兼容既有 ByteArray 消费者。 */
    val content: ByteArray?,
    /** 仅旧模式允许为 null；metadataOnly 模式必须完整非空。 */
    val source: ImapAttachmentSource? = null
)

/** content=null（metadata 模式）下被当作有内容消费时的显式失败。 */
class MetadataContentUnavailableException(message: String) : IllegalStateException(message)

/** MIME 结构超限（节点数等）的明确可重试失败，绝不静默假完整。 */
class MetadataStructureLimitException(message: String) : IllegalStateException(message)

/** 元数据读取总时限超时的明确可重试失败；调用方不得推进游标。 */
class MetadataTimeoutException(message: String) : IllegalStateException(message)
