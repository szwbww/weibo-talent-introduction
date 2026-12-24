package com.weibo.talentintroduction.mail.service

import com.sun.mail.imap.IMAPFolder
import com.weibo.talentintroduction.config.MailAttachmentStorageProperties
import com.weibo.talentintroduction.document.service.ExpertMaterialEligibility
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.Store
import javax.mail.UIDFolder
import javax.mail.internet.ContentType
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility

@Service
class ImapMailReceiveService(
    private val properties: MailAttachmentStorageProperties = MailAttachmentStorageProperties(),
    private val mailBodyCleaner: MailBodyCleaner = MailBodyCleaner()
) : MailReceiveService {
    private val log = LoggerFactory.getLogger(ImapMailReceiveService::class.java)

    override fun listReceiveFolders(account: MailSenderAccount): List<String> {
        val store = Session.getInstance(imapProperties(account.imapPort)).getStore("imap")
        try {
            store.connect(account.imapHost, account.imapPort, account.imapUsername, account.imapPassword)
            // LIST includes unsubscribed folders; LSUB can omit folders needing recovery.
            return (listOf("INBOX") + store.defaultFolder.list("*").filter { folder ->
                isReceiveFolder(folder.fullName, (folder as? IMAPFolder)?.attributes?.toList().orEmpty(),
                    folder.type and Folder.HOLDS_MESSAGES != 0, folder.separator)
            }.map { if (it.fullName.equals("INBOX", true)) "INBOX" else it.fullName }).distinct()
        } finally {
            if (store.isConnected) store.close()
        }
    }

    internal fun isReceiveFolder(name: String, attributes: List<String>, holdsMessages: Boolean, separator: Char = '/'): Boolean {
        if (!holdsMessages) return false
        val excludedFlags = setOf("\\noselect", "\\sent", "\\drafts", "\\outbox")
        if (attributes.any { it.lowercase() in excludedFlags }) return false
        val excludedNames = setOf("sent", "sentmail", "sentitems", "sentmessages", "draft", "drafts", "outbox",
            "已发送", "已发送邮件", "发件箱", "草稿", "草稿箱")
        return name.split(separator).none { it.lowercase().replace(Regex("[\\s_-]"), "") in excludedNames }
    }

    override fun currentInboxPosition(account: MailSenderAccount): InboxPosition =
        withAccountReceiveWindow(account, readOnly = true) { folder, budget ->
            val uidFolder = folder as? UIDFolder ?: error("IMAP INBOX does not support UID lookup")
            val validity = uidFolder.uidValidity
            val next = uidFolder.uidNext
            require(validity > 0 && next > 0) { "IMAP inbox position is unavailable; refusing historical scan" }
            budget.check()
            InboxPosition(validity, next - 1)
        }

    override fun fetchInboundSince(
        account: MailSenderAccount,
        afterUid: Long,
        maxMessages: Int
    ): InboundFetchResult = fetchInboundSince(account, afterUid, maxMessages, "INBOX")

    override fun fetchInboundSince(
        account: MailSenderAccount,
        afterUid: Long,
        maxMessages: Int,
        folder: String
    ): InboundFetchResult {
        require(maxMessages in 1..100) { "maxMessages must be between 1 and 100" }
        require(afterUid >= 0) { "afterUid must be non-negative" }

        // I-2：每次账号接收建立独立 deadline（120s 默认）；到期 watchdog forceClose 该连接，
        // 阻塞中的读立即以异常结束，finally 清理，失败由调用方记 FAILED 后继续下一账号。
        return withAccountReceiveWindow(account, folderName = folder, readOnly = true) { folder, budget ->
            val uidFolder = folder as? UIDFolder
                ?: error("IMAP INBOX does not support UID lookup")
            val uidValidity = uidFolder.uidValidity
            val startUid = if (afterUid == 0L) 1L else afterUid + 1
            val candidates = uidFolder.getMessagesByUID(startUid, UIDFolder.LASTUID)
                .asSequence()
                .mapNotNull { message ->
                    val uid = uidFolder.getUID(message)
                    if (uid <= afterUid) null else message to uid
                }
                .sortedBy { it.second }
                .take(maxMessages)
                .toList()
            // I-2：只预取 ENVELOPE/CONTENT_INFO(BODYSTRUCTURE)/UID 及必要头，不预取 MESSAGE 全内容。
            if (candidates.isNotEmpty()) {
                budget.check()
                val profile = FetchProfile()
                profile.add(FetchProfile.Item.ENVELOPE)
                profile.add(FetchProfile.Item.CONTENT_INFO)
                profile.add(UIDFolder.FetchProfileItem.UID)
                folder.fetch(candidates.map { it.first }.toTypedArray(), profile)
            }
            budget.check()
            val messages = candidates.map { (message, uid) ->
                budget.check()
                convertToReceivedMail(message, account, folder.fullName, uidValidity, uid)
            }
            // 连接已被 watchdog 硬关但单信转换吞掉了 IO 异常时，这里按窗口超时显式失败，
            // 绝不让「读到空正文」冒充一次成功接收。
            budget.check()
            InboundFetchResult(
                mails = messages,
                uidValidity = uidValidity,
                maxUidInWindow = messages.maxOfOrNull { it.imapUid } ?: afterUid
            )
        }
    }

    override fun fetchByUids(account: MailSenderAccount, uids: List<Long>): List<ReceivedMail> {
        require(uids.isNotEmpty()) { "uids must not be empty" }
        require(uids.all { it > 0 }) { "each uid must be positive" }

        // I-2：回补读取同样受单账号接收窗口约束（连接/头/正文目录），到期强制断开。
        return withAccountReceiveWindow(account) { folder, budget ->
            val uidFolder = folder as? UIDFolder
                ?: error("IMAP INBOX does not support UID lookup")
            val messages = uidFolder.getMessagesByUID(uids.toLongArray())
                .filterNotNull()
            // I-2：只预取 ENVELOPE/CONTENT_INFO(BODYSTRUCTURE)/UID 及必要头，不预取 MESSAGE 全内容。
            if (messages.isNotEmpty()) {
                budget.check()
                val profile = FetchProfile()
                profile.add(FetchProfile.Item.ENVELOPE)
                profile.add(FetchProfile.Item.CONTENT_INFO)
                profile.add(UIDFolder.FetchProfileItem.UID)
                folder.fetch(messages.toTypedArray(), profile)
            }
            budget.check()
            val byUid = messages.associateBy { uidFolder.getUID(it) }
            val result = uids.mapNotNull { byUid[it] }.map { msg ->
                budget.check()
                convertToReceivedMail(msg, account, folder.fullName, uidFolder.uidValidity, uidFolder.getUID(msg))
            }
            // 与 fetchInboundSince 一致：窗口超时后的转换不得冒充成功。
            budget.check()
            result
        }
    }

    /**
     * Fetches UNSEEN inbox messages as detached [MimeMessage] copies so callers can parse
     * multipart DSN content after the IMAP connection closes.
     */
    fun fetchUnseenMessages(
        account: MailSenderAccount,
        maxMessages: Int = 100,
        afterUid: Long = 0,
        expectedUidValidity: Long? = null
    ): List<MimeMessage> {
        require(maxMessages in 1..100) { "maxMessages must be between 1 and 100" }
        require(afterUid >= 0) { "afterUid must be non-negative" }

        val session = Session.getInstance(imapProperties(account.imapPort))
        val store = session.getStore("imap")
        store.connect(account.imapHost, account.imapPort, account.imapUsername, account.imapPassword)

        return store.use { connectedStore ->
            val inbox = connectedStore.getFolder("INBOX")
            inbox.open(Folder.READ_ONLY)
            inbox.use { folder ->
                val uidFolder = folder as? UIDFolder ?: error("IMAP INBOX does not support UID lookup")
                require(expectedUidValidity == null || uidFolder.uidValidity == expectedUidValidity) {
                    "IMAP UIDVALIDITY changed before bounce scan"
                }
                uidFolder.getMessagesByUID(afterUid + 1, UIDFolder.LASTUID)
                    .asSequence()
                    .filter { uidFolder.getUID(it) > afterUid }
                    .filterNot { it.flags.contains(Flags.Flag.SEEN) }
                    .take(maxMessages)
                    .map { message -> MimeMessage(message as MimeMessage) }
                    .toList()
            }
        }
    }

    // ------------------------------------------------------------------
    // 单账号接收窗口（I-2）：连接/头/正文目录共用一次 deadline；到期 watchdog
    // 真关闭连接（IMAPFolder.forceClose），阻塞读立即失败；finally 收尾清理。
    // 只约束 IMAP 接收阶段，绝不中断已经开始处理的业务/SMTP 事务。
    // ------------------------------------------------------------------

    /**
     * 打开 INBOX 并在 [properties.accountReceiveTimeoutSeconds] 账号预算内执行 [block]。
     * 预算耗尽：watchdog forceClose 连接；[block] 内 [AccountReceiveBudget.check] 抛
     * [MetadataTimeoutException]（可重试）；finally 取消 watchdog 并清理连接。
     * 异常/超时路径不再等待服务端响应（先硬关再收尾），避免慢服务端拖住清理。
     */
    private fun <T> withAccountReceiveWindow(
        account: MailSenderAccount,
        readOnly: Boolean = false,
        folderName: String = "INBOX",
        block: (folder: Folder, budget: AccountReceiveBudget) -> T
    ): T {
        require(properties.accountReceiveTimeoutSeconds > 0) {
            "accountReceiveTimeoutSeconds must be positive"
        }
        val session = Session.getInstance(imapProperties(account.imapPort))
        val store = session.getStore("imap")
        store.connect(account.imapHost, account.imapPort, account.imapUsername, account.imapPassword)
        val folder = store.getFolder(folderName)
        try {
            folder.open(if (readOnly) Folder.READ_ONLY else Folder.READ_WRITE)
        } catch (e: Exception) {
            runCatching { store.close() }
            throw e
        }
        val budget = AccountReceiveBudget(account.accountCode, properties.accountReceiveTimeoutSeconds)
        budget.arm {
            // 预算到点：真关闭连接，打断阻塞中的读。实测 JavaMail 1.6.x 的
            // IMAPFolder.forceClose()/protocol.disconnect() 都会等待在途 literal 读完成
            // （fixture 滴流下约等于整个响应的发送时长），因此先直接关底层 socket。
            hardCloseFolder(folder)
        }
        try {
            return block(folder, budget)
        } finally {
            budget.cancel()
            try {
                if (budget.isExpired()) {
                    // 超时路径：优雅 CLOSE 会等慢服务端应答，直接硬关。
                    hardCloseFolder(folder)
                } else if (folder.isOpen) {
                    folder.close(false)
                }
            } catch (e: Exception) {
                // 连接可能已被 watchdog 硬关闭
            }
            try {
                if (store.isConnected) {
                    store.close()
                }
            } catch (e: Exception) {
                runCatching { hardCloseFolder(folder) }
            }
        }
    }

    /**
     * 硬关闭账号接收连接：先反射关闭 IMAP 协议底层 socket（打断在途阻塞读），
     * 再调用公开 [IMAPFolder.forceClose] 收尾。全部 runCatching——关闭是尽力而为，
     * 后续 folder/store 清理各自独立容错。
     */
    private fun hardCloseFolder(folder: Folder) {
        val imapFolder = folder as? IMAPFolder ?: return
        runCatching {
            val protocol = findDeclaredField(imapFolder.javaClass, "protocol")
                ?.let { field ->
                    field.isAccessible = true
                    field.get(imapFolder)
                }
                ?: return@runCatching
            val socket = findDeclaredField(protocol.javaClass, "socket")
                ?.let { field ->
                    field.isAccessible = true
                    field.get(protocol) as? java.net.Socket
                }
            socket?.close()
        }
        runCatching { imapFolder.forceClose() }
    }

    private fun findDeclaredField(clazz: Class<*>, name: String): java.lang.reflect.Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(name)
            } catch (e: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    /** 单账号接收窗口的 deadline/check/watchdog 句柄（每次读取独立建立）。 */
    private class AccountReceiveBudget(
        private val accountCode: String,
        timeoutSeconds: Long
    ) {
        private val deadlineNanos: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        private val timeoutSeconds = timeoutSeconds

        @Volatile
        private var watchdogFuture: ScheduledFuture<*>? = null

        /** 在 deadline 到点时调用 [closer]（watchdog forceClose 连接）。 */
        fun arm(closer: () -> Unit) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            watchdogFuture = WATCHDOG_EXECUTOR.schedule(
                { closer() },
                remainingNanos.coerceAtLeast(0L),
                TimeUnit.NANOSECONDS
            )
        }

        fun isExpired(): Boolean = System.nanoTime() > deadlineNanos

        fun check() {
            if (isExpired()) {
                throw MetadataTimeoutException(
                    "IMAP receive window exceeded the $timeoutSeconds" +
                        "s account budget (account=$accountCode)"
                )
            }
        }

        fun cancel() {
            watchdogFuture?.cancel(false)
            watchdogFuture = null
        }
    }

    override fun markSeen(account: MailSenderAccount, imapUid: Long) = markSeen(account, imapUid, "INBOX")

    override fun markSeen(account: MailSenderAccount, imapUid: Long, folder: String) {
        // close(false) is essential when reading Trash: never expunge deleted messages.
        withAccountReceiveWindow(account, folderName = folder) { opened, budget ->
            val uidFolder = opened as? UIDFolder ?: error("IMAP folder does not support UID lookup")
            uidFolder.getMessageByUID(imapUid)?.setFlag(Flags.Flag.SEEN, true)
            budget.check()
        }
    }

    // ------------------------------------------------------------------
    // Message -> ReceivedMail 转换（fetchInboundSince/fetchByUids 共用解析）
    // ------------------------------------------------------------------

    internal fun convertToReceivedMail(
        message: Message,
        account: MailSenderAccount,
        folder: String,
        uidValidity: Long,
        imapUid: Long
    ): ReceivedMail {
        val deadlineNanos = System.nanoTime() +
            TimeUnit.SECONDS.toNanos(properties.metadataTotalTimeoutSeconds)
        val headers = fetchEnvelopeHeaders(message)
        val context = MailSourceContext(
            accountCode = account.accountCode,
            folder = folder,
            uidValidity = uidValidity,
            uid = imapUid,
            messageId = headers.messageId
        )
        val extracted = walkContent(message, context, deadlineNanos)
        // I-2：同一次读取 receivedDate，既用于时间转换也用于「是否为真实到达时间」判断；
        // 缺失时保留 now fallback 兼容旧行为，但 reliable=false，绝不参与五分钟窗口。
        val receivedAt = message.receivedDate
            ?.toInstant()
            ?.atZone(ZoneId.systemDefault())
            ?.toLocalDateTime()
        return ReceivedMail(
            imapUid = imapUid,
            from = extractFromHeader(headers.from) ?: extractFromEnvelope(message),
            subject = headers.subject,
            body = extracted.bodyText,
            messageId = headers.messageId,
            inReplyTo = headers.inReplyTo,
            recipientAddresses = parseTopLevelRecipients(headers.to, headers.cc),
            receivedAt = receivedAt ?: LocalDateTime.now(),
            attachments = extracted.attachments,
            uidValidity = uidValidity,
            bodyTruncated = extracted.bodyTruncated,
            linkedMaterials = extracted.linkedMaterials,
            autoSubmitted = AutoSubmittedHeader.normalize(headers.autoSubmitted),
            receivedAtReliable = receivedAt != null,
            folder = if (folder.equals("INBOX", true)) "INBOX" else folder,
            sourceAccountCode = account.accountCode,
            calendarRsvp = extracted.calendarRsvp
        )
    }

    /** 仅读头字段（trigger 时 JavaMail 只拉 HEADER.FIELDS，不是全量 MESSAGE 预取）。 */
    private data class EnvelopeHeaders(
        val subject: String?,
        val from: String?,
        val messageId: String?,
        val inReplyTo: String?,
        /** I-2：原始顶层收件人头（路由依据；BCC 不会出现在这里）。 */
        val to: String?,
        val cc: String?,
        /** I-1（首封自动回复）：原始顶层 `Auto-Submitted` 全部值，由规范化统一判定。 */
        val autoSubmitted: List<String>?
    )

    private fun fetchEnvelopeHeaders(message: Message): EnvelopeHeaders =
        EnvelopeHeaders(
            // I-4：MIME 主题在头读取处解码（新收信唯一行为差异）。解码只操作已读到的
            // header 字符串，绝不触发 getContent/附件流访问；未知 charset/损坏输入由
            // MailSubjectDecoder 回退原串，不阻断收信。
            subject = MailSubjectDecoder.decode(message.getHeader("Subject")?.firstOrNull()),
            from = message.getHeader("From")?.firstOrNull(),
            messageId = message.getHeader("Message-ID")?.firstOrNull(),
            inReplyTo = message.getHeader("In-Reply-To")?.firstOrNull(),
            // I-2：只读顶层 To/Cc（与 From 同一层头读取路径），不预取完整 MIME；
            // 解析失败/缺头返回空列表，绝不阻断收信。
            to = message.getHeader("To")?.firstOrNull(),
            cc = message.getHeader("Cc")?.firstOrNull(),
            // I-1：顶层 Auto-Submitted 的全部原始值（重复/冲突在规范化时判定为非命中）。
            autoSubmitted = message.getHeader("Auto-Submitted")?.toList()
        )

    /**
     * I-2：解析原始顶层 `To`/`Cc` 邮箱地址。To 在前、Cc 在后，保持头内出现顺序，
     * 不做大小写/去重归一（唯一性判定在路由层按组成员做）；非法地址段跳过，
     * 整段解析失败按空处理——收信绝不因头格式异常而失败。
     */
    private fun parseTopLevelRecipients(to: String?, cc: String?): List<String> =
        listOf(to, cc).flatMap { header ->
            if (header.isNullOrBlank()) {
                emptyList()
            } else {
                runCatching {
                    InternetAddress.parse(header, false)
                        .mapNotNull { address -> address.address?.trim()?.takeIf { it.isNotEmpty() } }
                }.getOrDefault(emptyList())
            }
        }

    private fun extractFromHeader(header: String?): String? {
        if (header.isNullOrBlank()) return null
        return runCatching { InternetAddress.parse(header, false).firstOrNull()?.address }
            .getOrNull()?.takeIf { !it.isNullOrBlank() } ?: header
    }

    private fun extractFromEnvelope(message: Message): String =
        message.from
            ?.filterIsInstance<InternetAddress>()
            ?.firstOrNull()
            ?.address
            ?: error("Received mail has no sender address")

    // ------------------------------------------------------------------
    // MIME 白名单遍历（I-2 / I-3）
    //
    // 先按 filename/disposition 排除附件，再按 MIME 类型走 multipart 容器与
    // 合法正文；附件（含带文件名的 text/*、嵌套 message/rfc822）绝不
    // getInputStream/getContent——metadataOnly 只登记名称/定位，legacy 才读字节。
    // ------------------------------------------------------------------

    internal class MailSourceContext(
        val accountCode: String,
        val folder: String,
        val uidValidity: Long,
        val uid: Long,
        val messageId: String?
    )

    internal class WalkResult(
        val bodyText: String,
        val bodyTruncated: Boolean,
        val attachments: List<ReceivedMailAttachment>,
        /** 真实 MIME 附件之外的外链材料（I-3：与 attachments 分离，只在业务事务入口合并）。 */
        val linkedMaterials: List<ReceivedMailAttachment>,
        val calendarRsvp: InboundCalendarRsvp? = null
    )

    internal fun walkContent(part: Part, context: MailSourceContext, deadlineNanos: Long): WalkResult {
        val counter = NodeCounter()
        val walk = walk(part, context, "", properties.metadataOnly, deadlineNanos, counter)
        return WalkResult(
            bodyText = walk.bodyText,
            bodyTruncated = walk.bodyTruncated,
            attachments = walk.attachments,
            linkedMaterials = GoogleDriveMaterialSource.dedupe(walk.linkedMaterials),
            calendarRsvp = walk.calendarRsvp
        )
    }

    private class NodeCounter {
        var count = 0
    }

    /** 一个节点的遍历结果：正文文本 / 是否截断 / 已登记附件 / 外链材料 / 日历 RSVP 回执。 */
    private class NodeResult(
        val bodyText: String,
        val bodyTruncated: Boolean,
        val attachments: List<ReceivedMailAttachment>,
        val linkedMaterials: List<ReceivedMailAttachment> = emptyList(),
        val calendarRsvp: InboundCalendarRsvp? = null
    )

    private fun checkDeadline(deadlineNanos: Long) {
        if (System.nanoTime() > deadlineNanos) {
            throw MetadataTimeoutException("IMAP metadata fetch exceeded the configured total time limit")
        }
    }

    /**
     * 递归白名单遍历：multipart 容器 -> 合法正文叶/DSN 机器段/嵌套消息；
     * 附件在叶层按 filename/disposition 排除并（视模式）登记。
     */
    private fun walk(
        part: Part,
        context: MailSourceContext,
        pathPrefix: String,
        metadataOnly: Boolean,
        deadlineNanos: Long,
        counter: NodeCounter,
        inMultipartRelated: Boolean = false
    ): NodeResult {
        counter.count++
        if (counter.count > properties.metadataMaxMimeNodes) {
            throw MetadataStructureLimitException(
                "MIME structure exceeds the configured node limit of ${properties.metadataMaxMimeNodes}"
            )
        }
        checkDeadline(deadlineNanos)

        val contentType = runCatching { part.contentType }.getOrNull()
            ?.substringBefore(";")?.trim()?.lowercase() ?: return NodeResult("", false, emptyList())
        val isMultipart = contentType.startsWith("multipart/")

        if (isMultipart) {
            val multipart = part.content as? Multipart ?: return NodeResult("", false, emptyList())
            val joinAll = !part.isMimeType("multipart/alternative")
            val childInRelated = inMultipartRelated || contentType == "multipart/related"
            val segmentTexts = ArrayList<String>()
            var anyTruncated = false
            val allAttachments = ArrayList<ReceivedMailAttachment>()
            val allLinkedMaterials = ArrayList<ReceivedMailAttachment>()
            var calendarRsvp: InboundCalendarRsvp? = null
            for (i in 0 until multipart.count) {
                val child = multipart.getBodyPart(i)
                val childPath = if (pathPrefix.isEmpty()) (i + 1).toString() else "$pathPrefix.${i + 1}"
                val childResult = walk(child, context, childPath, metadataOnly, deadlineNanos, counter, childInRelated)
                if (childResult.bodyText.isNotBlank()) {
                    segmentTexts.add(childResult.bodyText)
                }
                anyTruncated = anyTruncated || childResult.bodyTruncated
                allAttachments.addAll(childResult.attachments)
                allLinkedMaterials.addAll(childResult.linkedMaterials)
                if (calendarRsvp == null && childResult.calendarRsvp != null) {
                    calendarRsvp = childResult.calendarRsvp
                }
            }
            // alternative 各分段是同一内容的多种表现 → 取首个非空；
            // mixed/report/related 等各分段是不同内容 → 按顺序拼接
            val chosen = if (joinAll) {
                segmentTexts.joinToString("\n")
            } else {
                segmentTexts.firstOrNull().orEmpty()
            }
            return NodeResult(chosen, anyTruncated, allAttachments, allLinkedMaterials, calendarRsvp)
        }
        val rawName = part.fileName
        val decodedName = rawName?.let { runCatching { MimeUtility.decodeText(it) }.getOrElse { _ -> it } }.orEmpty()
        // iMIP 日历回执（text/calendar; method=REPLY）在专家材料白名单过滤前提取 UID 与 PARTSTAT，
        // 既不污染邮件正文，也不登记为专家材料附件。
        if (contentType == "text/calendar" || decodedName.endsWith(".ics", ignoreCase = true)) {
            val rsvp = runCatching {
                val icsText = readBoundedText(part, metadataOnly, deadlineNanos).text
                InboundCalendarRsvpParser.parse(icsText)
            }.getOrNull()
            return NodeResult("", false, emptyList(), emptyList(), rsvp)
        }
        if (!ExpertMaterialEligibility.isMaterial(decodedName, part.contentType)) {
            return NodeResult("", false, emptyList())
        }

        // 内联签名图 / HTML 正文嵌图不属于专家材料，在读取流之前直接忽略。
        if (isInlineEmbeddedImage(part, contentType, inMultipartRelated)) {
            return NodeResult("", false, emptyList())
        }

        // 附件叶：metadataOnly 只登记；legacy 读字节（含带文件名的 text/* 附件）。
        if (isAttachmentLeaf(part, contentType)) {
            return NodeResult("", false, listOf(registerAttachment(part, context, pathPrefix, metadataOnly)))
        }

        val isText = contentType == "text/plain" || contentType == "text/html"
        val isDeliveryStatus = contentType == "message/delivery-status"
        if (isText || isDeliveryStatus) {
            // 每个 text 叶只做一次有界读：同一份结果既供既有正文，也供 Drive 扫描，
            // 绝不二次读 part 流（I-6）。
            val read = readBoundedText(part, metadataOnly, deadlineNanos)
            val text = if (contentType == "text/html") stripHtml(read.text) else read.text
            val linkedMaterials = if (metadataOnly && isText) {
                // 只在 metadata 模式启用（I-2）：legacy 附件模式不引入半套外链语义。
                if (contentType == "text/html") {
                    GoogleDriveMaterialSource.fromHtml(read.text, context, mailBodyCleaner)
                } else {
                    GoogleDriveMaterialSource.fromPlainText(read.text, context, mailBodyCleaner)
                }
            } else {
                emptyList()
            }
            return NodeResult(text, read.truncated, emptyList(), linkedMaterials)
        }

        // 无文件名/附件标记的图片等非文本叶不属于正文，也不登记为专家材料。
        // 必须在读取流前排除，避免把二进制按 UTF-8 解码后写入正文。
        if (!contentType.startsWith("message/")) {
            return NodeResult("", false, emptyList())
        }

        // 其余 message/*（rfc822/global/…）：嵌套消息的内容整体只作为「正文源」
        // 走有界读（等效旧的 readPartAsText 兜底），从不把内部附件拆出来。
        return NodeResult(readBoundedText(part, metadataOnly, deadlineNanos).let { it.text }, false, emptyList())
    }

    /**
     * 过滤邮件内联签名图/HTML 嵌图：
     * - 仅作用于 image MIME 类型，绝不影响 Apple Mail 等发出的 inline PDF/文档；
     * - 显式 disposition=ATTACHMENT 的图片（护照、证书扫描件）一律保留；
     * - disposition=INLINE 的图片，或缺少 disposition 但位于 multipart/related
     *   或带 Content-ID 头的图片，判定为正文/签名嵌图，不登记为专家材料。
     */
    private fun isInlineEmbeddedImage(part: Part, contentType: String, inMultipartRelated: Boolean): Boolean {
        if (!contentType.startsWith("image/")) {
            return false
        }
        val disposition = runCatching { part.disposition }.getOrNull()?.trim()
        val hasContentId = runCatching { part.getHeader("Content-ID") }
            .getOrNull()
            ?.any { !it.isNullOrBlank() } == true
        if (Part.INLINE.equals(disposition, ignoreCase = true)) {
            return true
        }
        if (inMultipartRelated && (!Part.ATTACHMENT.equals(disposition, ignoreCase = true) || hasContentId)) {
            return true
        }
        if (disposition.isNullOrBlank() && hasContentId) {
            return true
        }
        return false
    }

    /**
     * 附件判定（I-2）：带文件名即附件（text/plain|text/html 带文件名同样不是正文）；
     * 无文件名时 disposition=ATTACHMENT 登记为“未命名附件-{partPath}”，
     * disposition=INLINE 无文件名（内联签名图等）不构成专家材料。
     */
    private fun isAttachmentLeaf(part: Part, contentType: String): Boolean {
        val rawName = part.fileName
        if (!rawName.isNullOrBlank()) {
            return true
        }
        val isText = contentType == "text/plain" || contentType == "text/html"
        if (isText) {
            // 无文件名 text 叶永远不是附件：正文候选或忽略
            return false
        }
        val disposition = part.disposition
        return Part.ATTACHMENT.equals(disposition, ignoreCase = true)
    }

    private fun registerAttachment(
        part: Part,
        context: MailSourceContext,
        partPath: String,
        metadataOnly: Boolean
    ): ReceivedMailAttachment {
        val rawName = part.fileName
        val fileName = if (rawName.isNullOrBlank()) {
            "未命名附件-$partPath"
        } else {
            runCatching { MimeUtility.decodeText(rawName) }.getOrElse { rawName }
        }
        val contentType = runCatching { part.contentType }.getOrNull()?.substringBefore(";")?.trim()
        val disposition = runCatching { part.disposition }.getOrNull()
        val encodedSize = runCatching { part.size }.getOrNull()?.takeIf { it >= 0 }?.toLong()
        return ReceivedMailAttachment(
            fileName = fileName,
            contentType = contentType,
            content = if (metadataOnly) {
                null // I-1：metadata 模式 content 严格为 null
            } else {
                runCatching { part.inputStream.use { it.readBytes() } }.getOrElse {
                    log.warn("Failed to read attachment content for {}", fileName)
                    ByteArray(0)
                }
            },
            source = ImapAttachmentSource(
                accountCode = context.accountCode,
                folder = context.folder,
                uidValidity = context.uidValidity,
                uid = context.uid,
                partPath = partPath,
                messageId = context.messageId,
                encodedSize = encodedSize,
                disposition = disposition
            )
        )
    }

    /** 有界正文读取结果。 */
    private class BoundedText(val text: String, val truncated: Boolean)

    /**
     * 正文读取（I-3）：字节读取期间即按上限截断（metadataOnly 上限
     * metadataMaxBodyBytes；legacy 无上限）；绝不在 getContent 拿完整
     * String 后再截断。text/plain、text/html、DSN machine 段共用。
     * 解码时按 MIME Content-Type charset（中文编码统一升格 GB18030）优先，
     * 缺失/非法时依次嗅探 HTML meta charset、严格 UTF-8、最后回退 GB18030。
     */
    private fun readBoundedText(part: Part, metadataOnly: Boolean, deadlineNanos: Long): BoundedText {
        checkDeadline(deadlineNanos)
        val maxBytes = if (metadataOnly) properties.metadataMaxBodyBytes else Int.MAX_VALUE
        val rawContentType = runCatching { part.contentType }.getOrNull()
        return try {
            val stream = part.inputStream
            if (stream == null) {
                BoundedText("", false)
            } else {
                stream.use { readBoundedFromStream(it, maxBytes, deadlineNanos, rawContentType) }
            }
        } catch (e: MetadataTimeoutException) {
            // 元数据预算到点：明确可重试失败，不能吞成空正文
            throw e
        } catch (e: MetadataStructureLimitException) {
            throw e
        } catch (_: Exception) {
            BoundedText("", false)
        }
    }

    private fun readBoundedFromStream(
        stream: InputStream,
        maxBytes: Int,
        deadlineNanos: Long,
        rawContentType: String?
    ): BoundedText {
        val buffer = ByteArray(8192)
        val output = ByteArrayOutputStream()
        var total = 0
        var truncated = false
        while (true) {
            checkDeadline(deadlineNanos)
            val n = stream.read(buffer)
            checkDeadline(deadlineNanos)
            if (n < 0) break
            if (maxBytes - total < n) {
                val allowed = (maxBytes - total).coerceAtLeast(0)
                if (allowed > 0) {
                    output.write(buffer, 0, allowed)
                }
                truncated = true
                break
            }
            output.write(buffer, 0, n)
            total += n
        }
        val bytes = output.toByteArray()
        return BoundedText(decodeTextBytes(bytes, rawContentType, truncated), truncated)
    }

    private fun decodeTextBytes(bytes: ByteArray, rawContentType: String?, truncated: Boolean): String {
        if (bytes.isEmpty()) return ""
        val headerCharset = extractCharsetFromContentType(rawContentType)?.let(::resolveCharset)
        if (headerCharset != null) {
            return String(bytes, headerCharset)
        }
        val isHtml = rawContentType?.substringBefore(";")?.trim()?.equals("text/html", ignoreCase = true) == true
        if (isHtml) {
            val metaCharset = extractCharsetFromHtmlMeta(bytes)?.let(::resolveCharset)
            if (metaCharset != null) {
                return String(bytes, metaCharset)
            }
        }
        if (isValidUtf8(bytes, truncated)) {
            return String(bytes, Charsets.UTF_8)
        }
        return String(bytes, GB18030_CHARSET)
    }

    private fun extractCharsetFromContentType(rawContentType: String?): String? {
        if (rawContentType.isNullOrBlank()) return null
        val parsed = runCatching { ContentType(rawContentType).getParameter("charset") }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (parsed != null) return parsed
        return CHARSET_PARAM_REGEX.find(rawContentType)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractCharsetFromHtmlMeta(bytes: ByteArray): String? {
        val probeLen = minOf(bytes.size, HTML_META_PROBE_BYTES)
        val head = String(bytes, 0, probeLen, Charsets.ISO_8859_1)
        return HTML_META_CHARSET_REGEX.find(head)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun resolveCharset(rawCharset: String): Charset? {
        val cleaned = rawCharset.trim().trim('"', '\'')
        if (cleaned.isEmpty()) return null
        if (cleaned.lowercase() in GB_CHARSET_ALIASES) {
            return GB18030_CHARSET
        }
        val javaName = runCatching { MimeUtility.javaCharset(cleaned) }.getOrDefault(cleaned)
        if (javaName.lowercase() in GB_CHARSET_ALIASES) {
            return GB18030_CHARSET
        }
        return runCatching { Charset.forName(javaName) }.getOrNull()
            ?: runCatching { Charset.forName(cleaned) }.getOrNull()
    }

    private fun isValidUtf8(bytes: ByteArray, truncated: Boolean): Boolean {
        val probeLength = if (truncated) trimTrailingIncompleteUtf8Length(bytes) else bytes.size
        if (probeLength <= 0) return true
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, 0, probeLength))
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 仅在字节流被有界截断时使用：若末尾 1..3 字节恰好落在 UTF-8 多字节字符中间，
     * 去掉该不完整尾序列后再做严格 UTF-8 探测，避免合法 UTF-8 正文因截断误判为 GB18030。
     */
    private fun trimTrailingIncompleteUtf8Length(bytes: ByteArray): Int {
        val size = bytes.size
        var contCount = 0
        var idx = size - 1
        while (idx >= 0 && contCount < 3 && (bytes[idx].toInt() and 0xC0) == 0x80) {
            contCount++
            idx--
        }
        if (idx < 0) return size
        val lead = bytes[idx].toInt() and 0xFF
        val expectedBytes = when {
            lead and 0x80 == 0 -> 1
            lead and 0xE0 == 0xC0 -> 2
            lead and 0xF0 == 0xE0 -> 3
            lead and 0xF8 == 0xF0 -> 4
            else -> return size
        }
        val actualBytes = size - idx
        return if (actualBytes < expectedBytes) idx else size
    }

    private fun stripHtml(html: String): String =
        html.replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun imapProperties(port: Int): Properties =
        Properties().apply {
            put("mail.imap.connectiontimeout", "30000")
            put("mail.imap.timeout", "60000")
            put("mail.imap.peek", "true")
            if (port == 993) {
                put("mail.imap.ssl.enable", "true")
            }
        }

    companion object {
        private const val HTML_META_PROBE_BYTES = 4096
        private val GB18030_CHARSET: Charset =
            runCatching { Charset.forName("GB18030") }.getOrElse { Charset.forName("GBK") }
        private val GB_CHARSET_ALIASES = setOf(
            "gb2312",
            "gbk",
            "gb18030",
            "gb_2312-80",
            "gb_2312",
            "csgb2312",
            "x-gbk",
            "cp936",
            "ms936",
            "windows-936",
            "chinese",
            "iso-ir-58"
        )
        private val CHARSET_PARAM_REGEX = Regex("""(?i)(?:^|;)\s*charset\s*=\s*"?([^";\s]+)"?""")
        private val HTML_META_CHARSET_REGEX = Regex("""(?i)<meta\b[^>]*\bcharset\s*=\s*["']?([^"'\s;/>]+)""")

        /** 单账号接收窗口 watchdog：到点 forceClose 对应连接（daemon，常驻轻量）。 */
        private val WATCHDOG_EXECUTOR: ScheduledExecutorService =
            Executors.newScheduledThreadPool(2) { runnable ->
                Thread(runnable, "imap-receive-watchdog").apply { isDaemon = true }
            }
    }
}

private inline fun <T : AutoCloseable, R> T.use(block: (T) -> R): R {
    try {
        return block(this)
    } finally {
        close()
    }
}
