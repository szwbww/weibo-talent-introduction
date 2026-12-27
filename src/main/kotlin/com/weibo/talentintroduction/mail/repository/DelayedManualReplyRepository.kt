package com.weibo.talentintroduction.mail.repository

import com.weibo.talentintroduction.mail.service.DELAYED_MANUAL_REPLY_DELAY_MS
import com.weibo.talentintroduction.mail.service.DELAYED_MANUAL_REPLY_MAX_SCHEDULE_MS
import com.weibo.talentintroduction.mail.service.DelayedDraftRestore
import com.weibo.talentintroduction.mail.service.DelayedLegacyRestore
import com.weibo.talentintroduction.mail.service.DelayedManualReplyInsert
import com.weibo.talentintroduction.mail.service.DelayedManualReplyOriginKind
import com.weibo.talentintroduction.mail.service.DelayedManualReplyRow
import com.weibo.talentintroduction.mail.service.DelayedManualReplySnapshotCodec
import com.weibo.talentintroduction.mail.service.DelayedManualReplyStatus
import com.weibo.talentintroduction.mail.service.DelayedReplyRestore
import com.weibo.talentintroduction.mail.service.DelayedReviewRestore
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.ResultSet

/**
 * fast-p 01（I-1/I-10）：`delayed_manual_reply` 仓储。
 *
 * 沿用项目既有 NamedParameterJdbcTemplate + GeneratedKeyHolder + 显式 RowMapper +
 * MANDATORY 事务形态（见 [MailReplyDraftRepository]），不使用 Spring Data JDBC。
 *
 * 所有 SQL 的列名/表名/where 条件均为固定字面量，绝不接受调用方拼接的表名或条件。
 * 状态时间一律为 epoch 毫秒；数据库时钟由 [currentTimeMs] 读取。
 */
@Repository
class DelayedManualReplyRepository(private val jdbc: NamedParameterJdbcTemplate) {

    companion object {
        /** due 扫描固定上限；扫描只读 id，不领取。 */
        const val DUE_SCAN_LIMIT = 20

        private const val COLUMNS =
            "id,send_attempt_id,expert_contact_id,account_code,actor_username,origin_kind,origin_id," +
                "origin_version,revision,status,due_at_ms,dispatch_token,claimed_at_ms,subject,text_body," +
                "snapshot_json,public_error_code,created_at_ms,updated_at_ms"

        private val COMPLETABLE_STATUSES = setOf(
            DelayedManualReplyStatus.SENT,
            DelayedManualReplyStatus.FAILED,
            DelayedManualReplyStatus.UNKNOWN
        )
    }

    private val mapper = RowMapper { r: ResultSet, _: Int -> r.toRow() }

    /** 数据库权威毫秒时间（`CURRENT_TIMESTAMP(3)` 转 epoch），不读 JVM 时钟。 */
    fun currentTimeMs(): Long = jdbc.query(
        "SELECT CAST(ROUND(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000) AS SIGNED) AS now_ms",
        emptyMap<String, Any?>(),
        RowMapper { r: ResultSet, _: Int -> r.getLong("now_ms") }
    ).single()

    fun findById(id: Long): DelayedManualReplyRow? = jdbc.query(
        "SELECT $COLUMNS FROM delayed_manual_reply WHERE id=:id",
        mapOf("id" to id),
        mapper
    ).singleOrNull()

    fun findByIds(ids: Collection<Long>): List<DelayedManualReplyRow> = if (ids.isEmpty()) {
        emptyList()
    } else {
        jdbc.query(
            "SELECT $COLUMNS FROM delayed_manual_reply WHERE id IN (:ids) ORDER BY created_at_ms,id",
            mapOf("ids" to ids),
            mapper
        )
    }

    /** Only server-selected timeline ids are admitted; READ never selects snapshot_json. */
    internal fun pageRows(contactId: Long, accountCodes: List<String>, ids: Collection<Long>,
                          privateData: Boolean): List<DelayedManualReplyRow> {
        require(ids.size <= 100 && ids.all { it > 0 } && contactId > 0)
        if (ids.isEmpty() || accountCodes.isEmpty()) return emptyList()
        val columns = COLUMNS.split(',').joinToString(",") {
            if (it == "snapshot_json" && !privateData) "'' AS snapshot_json" else "j.$it"
        }
        return jdbc.query("SELECT $columns FROM delayed_manual_reply j WHERE j.id IN (:ids) " +
            "AND j.expert_contact_id=:contact AND j.account_code IN (:accounts)",
            mapOf("ids" to ids, "contact" to contactId, "accounts" to accountCodes), mapper)
    }

    internal fun pageEvidence(contactId: Long, accountCodes: List<String>, ids: Collection<Long>,
                              contextToken: String?): Map<Long, Map<String, Any?>> {
        require(ids.size <= 100 && ids.all { it > 0 } && contactId > 0)
        if (ids.isEmpty() || accountCodes.isEmpty()) return emptyMap()
        return jdbc.queryForList("""
            SELECT j.id, a.status AS attempt_status, a.body AS fingerprint,
                   a.recipient AS recipient, a.account_code AS attempt_account,
                   a.message_id AS attempt_message_id,
                   mr.id AS sent_record_id,
                   c.orcid_id AS contact_orcid, c.expert_email AS contact_email,
                   acc.enabled AS account_enabled,
                   EXISTS(SELECT 1 FROM admin_user au WHERE au.username=j.actor_username) AS actor_exists,
                   EXISTS(SELECT 1 FROM expert_mail_read_access g WHERE g.username=j.actor_username
                     AND g.expert_contact_id=j.expert_contact_id AND g.access_level='FULL') AS actor_full,
                   -- A coercible RHS preserves indexed es.email's own collation across mixed schemas.
                   EXISTS(SELECT 1 FROM email_suppression es
                     WHERE es.email=JSON_UNQUOTE(JSON_QUOTE(LOWER(TRIM(c.expert_email))))) AS suppressed,
                   p.id AS inbound_id, p.expert_contact_id AS inbound_contact,
                   p.sender_account_code AS inbound_account, p.message_id AS inbound_message,
                   anchor.id AS anchor_id, anchor.expert_contact_id AS anchor_contact,
                   anchor.sender_account_code AS anchor_account, anchor.direction AS anchor_direction,
                   anchor.send_status AS anchor_status, anchor.message_id AS anchor_message,
                   anchor.in_reply_to AS anchor_reply,
                   EXISTS(SELECT 1 FROM expert_mail_read_access g
                     WHERE g.username=review.owner_username AND g.expert_contact_id=j.expert_contact_id
                       AND g.access_level IN ('READ','FULL')) AS review_owner_read,
                   confirmation.payload_json AS confirmation_payload
              FROM delayed_manual_reply j
              LEFT JOIN mail_send_attempt a ON a.id=j.send_attempt_id
              LEFT JOIN mail_record mr ON mr.mail_send_attempt_id=j.send_attempt_id AND mr.send_status='SENT'
              LEFT JOIN expert_contact c ON c.id=j.expert_contact_id
              LEFT JOIN mail_sender_account acc ON acc.account_code=j.account_code
              LEFT JOIN mailbox_review_draft review ON j.origin_kind='REVIEW' AND review.id=j.origin_id
              LEFT JOIN mailbox_review_draft_event confirmation ON confirmation.id=(
                  SELECT MAX(e.id) FROM mailbox_review_draft_event e
                   WHERE e.draft_id=review.id AND e.draft_version=review.version
                     AND e.event_type='CONTEXT_CONFIRMED' AND e.actor_username=j.actor_username
                     AND JSON_UNQUOTE(JSON_EXTRACT(e.payload_json,'$.contextToken'))=:contextToken)
              LEFT JOIN inbound_mail_processing p ON p.id=JSON_UNQUOTE(JSON_EXTRACT(
                IF(JSON_VALID(j.snapshot_json),j.snapshot_json,'{}'),'$.payload.inboundProcessingId'))
              LEFT JOIN mail_record anchor ON anchor.id=JSON_UNQUOTE(JSON_EXTRACT(
                IF(JSON_VALID(j.snapshot_json),j.snapshot_json,'{}'),'$.source.anchorMailRecordId'))
             WHERE j.id IN (:ids) AND j.expert_contact_id=:contact AND j.account_code IN (:accounts)
        """.trimIndent(), mapOf("ids" to ids, "contact" to contactId, "accounts" to accountCodes,
            "contextToken" to contextToken))
            .associateBy { (it.getValue("id") as Number).toLong() }
    }

    /** Public result linkage does not fetch any private snapshot or attachment data. */
    internal fun pageSentRecordIds(contactId: Long, accountCodes: List<String>, ids: Collection<Long>): Map<Long, Long> {
        require(ids.size <= 100 && ids.all { it > 0 } && contactId > 0)
        if (ids.isEmpty() || accountCodes.isEmpty()) return emptyMap()
        return jdbc.query("""SELECT j.id,mr.id AS record_id FROM delayed_manual_reply j
            JOIN mail_record mr ON mr.mail_send_attempt_id=j.send_attempt_id
              AND mr.expert_contact_id=j.expert_contact_id AND mr.sender_account_code=j.account_code
              AND mr.direction='OUTBOUND' AND mr.send_status='SENT'
            WHERE j.id IN (:ids) AND j.expert_contact_id=:contact AND j.account_code IN (:accounts)
              AND j.status='SENT'""",
            mapOf("ids" to ids, "contact" to contactId, "accounts" to accountCodes)) { r, _ ->
            r.getLong("id") to r.getLong("record_id")
        }.toMap()
    }

    internal fun pageAttachments(contactId: Long, accountCodes: List<String>, ids: Collection<Long>):
        Map<String, com.weibo.talentintroduction.mail.domain.OutboundMailAttachment> {
        require(ids.size <= 100 && ids.all { it > 0 } && contactId > 0)
        if (ids.isEmpty() || accountCodes.isEmpty()) return emptyMap()
        return jdbc.query("""SELECT DISTINCT f.* FROM delayed_manual_reply j
            JOIN outbound_mail_attachment f ON f.expert_contact_id=j.expert_contact_id AND
              JSON_CONTAINS(JSON_EXTRACT(IF(JSON_VALID(j.snapshot_json),j.snapshot_json,'{}'),
                '$.payload.outboundAttachments[*].id'),JSON_QUOTE(f.id))
            WHERE j.id IN (:ids) AND j.expert_contact_id=:contact AND j.account_code IN (:accounts)""",
            mapOf("ids" to ids, "contact" to contactId, "accounts" to accountCodes)) { r, _ ->
            com.weibo.talentintroduction.mail.domain.OutboundMailAttachment(
                r.getString("id"), r.getLong("expert_contact_id"), r.getString("created_by"),
                r.getString("file_name"), r.getString("content_type"), r.getLong("byte_length"),
                r.getString("sha256"), r.getTimestamp("created_at").toLocalDateTime())
        }.associateBy { it.id }
    }

    fun findByAttemptId(attemptId: Long): DelayedManualReplyRow? = jdbc.query(
        "SELECT $COLUMNS FROM delayed_manual_reply WHERE send_attempt_id=:attempt",
        mapOf("attempt" to attemptId),
        mapper
    ).singleOrNull()

    fun findByOrigin(kind: DelayedManualReplyOriginKind, originId: Long): List<DelayedManualReplyRow> = jdbc.query(
        "SELECT $COLUMNS FROM delayed_manual_reply WHERE origin_kind=:kind AND origin_id=:origin ORDER BY id",
        mapOf("kind" to kind.name, "origin" to originId),
        mapper
    )

    /**
     * fast-p 03（T1/I-3）：LEGACY 任务没有 origin_id（V174 CHECK 强制），未决任务按联系人
     * 读取后由调用方用真实来源（restore.inboundProcessingId）精确筛选，绝不按名称或
     * requestId 猜测归属。
     */
    fun findUnresolvedByContact(contactId: Long): List<DelayedManualReplyRow> = jdbc.query(
        "SELECT $COLUMNS FROM delayed_manual_reply WHERE expert_contact_id=:contact " +
            "AND status IN ('WAITING','SENDING','FAILED','UNKNOWN') ORDER BY id",
        mapOf("contact" to contactId),
        mapper
    )

    /** 查询指定联系人当前处于 WAITING 的定时发送任务（due_at_ms > created_at_ms + 60s）。 */
    fun findWaitingScheduledByContact(contactId: Long): List<DelayedManualReplyRow> = jdbc.query(
        "SELECT $COLUMNS FROM delayed_manual_reply WHERE expert_contact_id=:contact " +
            "AND status='WAITING' AND (due_at_ms - created_at_ms) > :delayMs ORDER BY id",
        mapOf("contact" to contactId, "delayMs" to DELAYED_MANUAL_REPLY_DELAY_MS),
        mapper
    )

    /** 检查在定时任务创建之后，该联系人是否收到了新的真实来信（用于自动拦截兜底）。 */
    fun hasNewerInboundSince(contactId: Long, sinceMs: Long): Boolean = (jdbc.queryForObject(
        """SELECT COUNT(*) FROM inbound_mail_processing
            WHERE expert_contact_id=:contact
              AND process_status NOT IN ('DUPLICATE_IMAP_UID','DUPLICATE_MESSAGE_ID','IGNORED_SELF_PROBE','IGNORED_DMARC')
              AND UNIX_TIMESTAMP(created_at) * 1000 > :sinceMs""",
        mapOf("contact" to contactId, "sinceMs" to sinceMs),
        Long::class.java
    ) ?: 0L) > 0L

    data class ScheduledContactSummary(
        val nextScheduledSendAtMs: Long?,
        val scheduledInterceptedAtMs: Long?
    )

    /** 批量查询本页联系人的定时发送摘要：最近一条 WAITING 定时时间，以及最近一条被新来信拦截的定时记录时间。 */
    fun findScheduledSummariesByContacts(
        contactIds: Collection<Long>,
        accountCodes: Collection<String>,
        accountCode: String?
    ): Map<Long, ScheduledContactSummary> {
        if (contactIds.isEmpty() || accountCodes.isEmpty()) return emptyMap()
        val params = mapOf(
            "contacts" to contactIds,
            "accounts" to accountCodes,
            "accountCode" to accountCode,
            "delayMs" to DELAYED_MANUAL_REPLY_DELAY_MS
        )
        val rows = jdbc.query(
            """SELECT j.expert_contact_id,
                      MIN(CASE WHEN j.status='WAITING' AND (j.due_at_ms - j.created_at_ms) > :delayMs THEN j.due_at_ms END) AS next_due_ms,
                      MAX(CASE WHEN j.status='CANCELLED' AND j.public_error_code='NEW_INBOUND_INTERCEPTED' THEN j.updated_at_ms END) AS intercepted_at_ms,
                      MAX(CASE WHEN j.status='SENT' THEN j.updated_at_ms END) AS latest_sent_ms
                 FROM delayed_manual_reply j
                WHERE j.expert_contact_id IN (:contacts)
                  AND j.account_code IN (:accounts)
                  AND (:accountCode IS NULL OR j.account_code = :accountCode)
                GROUP BY j.expert_contact_id""",
            params
        ) { rs, _ ->
            val contactId = rs.getLong("expert_contact_id")
            val nextDue = (rs.getObject("next_due_ms") as? Number)?.toLong()
            val interceptedAt = (rs.getObject("intercepted_at_ms") as? Number)?.toLong()
            val latestSent = (rs.getObject("latest_sent_ms") as? Number)?.toLong()
            val activeIntercepted = if (nextDue == null && interceptedAt != null && (latestSent == null || interceptedAt > latestSent)) {
                interceptedAt
            } else {
                null
            }
            contactId to ScheduledContactSummary(nextDue, activeIntercepted)
        }
        return rows.toMap()
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun lockLegacySource(contactId: Long, processingId: Long?, accountCode: String): Boolean {
        mandatory()
        return if (processingId != null) {
            jdbc.queryForList("""SELECT id FROM inbound_mail_processing
                WHERE id=:id AND expert_contact_id=:contact AND sender_account_code=:account FOR UPDATE""",
                mapOf("id" to processingId, "contact" to contactId, "account" to accountCode)).size == 1
        } else {
            jdbc.queryForList("SELECT id FROM expert_contact WHERE id=:contact FOR UPDATE",
                mapOf("contact" to contactId)).size == 1
        }
    }

    fun enabledAccountExists(accountCode: String): Boolean = jdbc.queryForObject(
        "SELECT COUNT(*) FROM mail_sender_account WHERE account_code=:account AND enabled=TRUE AND account_code<>'SIMULATOR_NOOP'",
        mapOf("account" to accountCode), Long::class.java) == 1L

    /** 超时 SENDING 扫描：只返回 id，恢复必须逐条重新加锁核对。 */
    fun scanStaleSendingIds(claimedBeforeMs: Long): List<Long> = jdbc.query(
        "SELECT id FROM delayed_manual_reply WHERE status='SENDING' AND claimed_at_ms<=:cutoff " +
            "ORDER BY claimed_at_ms,id LIMIT $DUE_SCAN_LIMIT",
        mapOf("cutoff" to claimedBeforeMs),
        RowMapper { r: ResultSet, _: Int -> r.getLong("id") }
    )

    /**
     * 到期扫描：只返回 id，不先领取；固定 LIMIT 20，按 due/id 升序。
     * 领取必须由 [claimDue] 在同一短事务内以 revision CAS 完成。
     */
    fun scanDueIds(nowMs: Long): List<Long> = jdbc.query(
        "SELECT id FROM delayed_manual_reply WHERE status='WAITING' AND due_at_ms<=:now " +
            "ORDER BY due_at_ms,id LIMIT $DUE_SCAN_LIMIT",
        mapOf("now" to nowMs),
        RowMapper { r: ResultSet, _: Int -> r.getLong("id") }
    )

    /** 显式行锁。调用方必须已在事务中，并按既有锁序（源草稿/审核→attempt→job）持有更早的锁。 */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockById(id: Long): DelayedManualReplyRow? {
        mandatory()
        return jdbc.query(
            "SELECT $COLUMNS FROM delayed_manual_reply WHERE id=:id FOR UPDATE",
            mapOf("id" to id),
            mapper
        ).singleOrNull()
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun lockByAttemptId(attemptId: Long): DelayedManualReplyRow? {
        mandatory()
        return jdbc.query(
            "SELECT $COLUMNS FROM delayed_manual_reply WHERE send_attempt_id=:attempt FOR UPDATE",
            mapOf("attempt" to attemptId),
            mapper
        ).singleOrNull()
    }

    /**
     * 首次排队插入；revision 固定从 1 开始，状态固定 WAITING。
     *
     * `subject/text_body` 只在此处从快照派生（I-4），调用方不能单独传入；
     * `due_at_ms` 必须是 `created_at_ms + 60000`（I-1），且来源身份必须与快照逐项一致。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun insert(insert: DelayedManualReplyInsert): Long {
        mandatory()
        val snapshot = insert.snapshot
        DelayedManualReplySnapshotCodec.validate(snapshot)
        val payload = snapshot.payload
        require(insert.expertContactId == payload.contactId) {
            "insert.expertContactId must match snapshot.payload.contactId"
        }
        require(insert.accountCode == payload.accountCode) {
            "insert.accountCode must match snapshot.payload.accountCode"
        }
        // fast-p 03 (I-7)：job.actor_username 是**服务端认证身份**，不是请求体的展示名
        // （snapshot.evidence.operator 保留展示名供审计）。取消/重试/领取授权、FULL 权限
        // 复核都以该身份为准，绝不接受客户端自报的 operatorName 冒充。这里只要求它是
        // 归一化后的真实身份串。
        require(insert.actorUsername.isNotBlank() && insert.actorUsername == insert.actorUsername.trim()) {
            "insert.actorUsername must be the normalized authenticated actor"
        }
        require(insert.originKind.matches(snapshot.restore)) {
            "insert.originKind must match snapshot.restore"
        }
        require(
            insert.dueAtMs >= insert.createdAtMs + DELAYED_MANUAL_REPLY_DELAY_MS &&
                insert.dueAtMs <= insert.createdAtMs + DELAYED_MANUAL_REPLY_MAX_SCHEDULE_MS
        ) {
            "insert.dueAtMs must be between createdAtMs + $DELAYED_MANUAL_REPLY_DELAY_MS and createdAtMs + $DELAYED_MANUAL_REPLY_MAX_SCHEDULE_MS"
        }
        val snapshotJson = DelayedManualReplySnapshotCodec.encode(snapshot)
        val params = MapSqlParameterSource()
            .addValue("attempt", insert.sendAttemptId)
            .addValue("contact", insert.expertContactId)
            .addValue("account", insert.accountCode)
            .addValue("actor", insert.actorUsername)
            .addValue("originKind", insert.originKind.name)
            .addValue("originId", insert.originId)
            .addValue("originVersion", insert.originVersion)
            .addValue("dueAt", insert.dueAtMs)
            .addValue("subject", payload.subject)
            .addValue("text", payload.finalText)
            .addValue("snapshot", snapshotJson)
            .addValue("createdAt", insert.createdAtMs)
            .addValue("updatedAt", insert.updatedAtMs)
        val key = GeneratedKeyHolder()
        jdbc.update(
            """INSERT INTO delayed_manual_reply
                (send_attempt_id,expert_contact_id,account_code,actor_username,origin_kind,origin_id,origin_version,
                 revision,status,due_at_ms,subject,text_body,snapshot_json,created_at_ms,updated_at_ms)
                VALUES (:attempt,:contact,:account,:actor,:originKind,:originId,:originVersion,
                        1,'WAITING',:dueAt,:subject,:text,:snapshot,:createdAt,:updatedAt)""",
            params,
            key,
            arrayOf("id")
        )
        return requireNotNull(key.key).toLong()
    }

    private fun DelayedManualReplyOriginKind.matches(restore: DelayedReplyRestore): Boolean = when (this) {
        DelayedManualReplyOriginKind.DRAFT -> restore is DelayedDraftRestore
        DelayedManualReplyOriginKind.REVIEW -> restore is DelayedReviewRestore
        DelayedManualReplyOriginKind.LEGACY -> restore is DelayedLegacyRestore
    }

    /**
     * WAITING→CANCELLED 条件更新：revision 匹配且数据库时间严格早于 dueAt。
     * 与 [claimDue] 竞争时由同一修订号 CAS 决定唯一赢家（I-2）。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun cancelWaiting(id: Long, expectedRevision: Long, nowMs: Long): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='CANCELLED',revision=revision+1,updated_at_ms=:now
                WHERE id=:id AND status='WAITING' AND revision=:revision AND :now<due_at_ms""",
            mapOf("id" to id, "revision" to expectedRevision, "now" to nowMs)
        ) == 1
    }

    /**
     * 新来信自动拦截取消：将 WAITING 定时任务转为 CANCELLED 并记录 NEW_INBOUND_INTERCEPTED。
     * 不要求 :now < due_at_ms，以便 Worker 在到期领取前也能拦截。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun interceptWaiting(id: Long, expectedRevision: Long, publicErrorCode: String, nowMs: Long): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='CANCELLED',public_error_code=:error,revision=revision+1,updated_at_ms=:now
                WHERE id=:id AND status='WAITING' AND revision=:revision""",
            mapOf("id" to id, "revision" to expectedRevision, "error" to publicErrorCode, "now" to nowMs)
        ) == 1
    }

    /**
     * WAITING→SENDING 条件更新：revision 匹配且数据库时间达到 dueAt，写入 claim 令牌。
     * SMTP 只能在本方法返回 true 的事务提交后调用。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun claimDue(id: Long, expectedRevision: Long, dispatchToken: String, nowMs: Long): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='SENDING',revision=revision+1,dispatch_token=:token,claimed_at_ms=:now,updated_at_ms=:now
                WHERE id=:id AND status='WAITING' AND revision=:revision AND due_at_ms<=:now""",
            mapOf("id" to id, "revision" to expectedRevision, "token" to dispatchToken, "now" to nowMs)
        ) == 1
    }

    /**
     * SENDING→{SENT,FAILED,UNKNOWN} 条件更新，必须携带 claim 赢家令牌。
     * 旧令牌不能改写新代次；迟到结果由调用方按同一令牌收敛。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun completeSending(
        id: Long,
        dispatchToken: String,
        status: DelayedManualReplyStatus,
        publicErrorCode: String?,
        nowMs: Long
    ): Boolean {
        mandatory()
        require(status in COMPLETABLE_STATUSES) { "completeSending accepts SENT/FAILED/UNKNOWN only" }
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status=:status,public_error_code=:error,revision=revision+1,updated_at_ms=:now
                WHERE id=:id AND status='SENDING' AND dispatch_token=:token""",
            mapOf(
                "id" to id,
                "token" to dispatchToken,
                "status" to status.name,
                "error" to publicErrorCode,
                "now" to nowMs
            )
        ) == 1
    }

    /**
     * CANCELLED→WAITING 重排（fast-p 03 T2/I-1）：revision 必须匹配当前代次，
     * 新的 `due_at_ms` 由调用方按数据库时钟 + 60000 计算；正文/附件快照字节只在
     * [originVersion]/[snapshotJson] 显式给出时随重新验证的源更新，冻结正文本身不变。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requeue(
        id: Long,
        expectedRevision: Long,
        nowMs: Long,
        dueAtMs: Long,
        originVersion: Long?,
        snapshotJson: String?
    ): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='WAITING',revision=revision+1,due_at_ms=:dueAt,
                      origin_version=COALESCE(:originVersion,origin_version),
                      snapshot_json=COALESCE(:snapshot,snapshot_json),
                      dispatch_token=NULL,claimed_at_ms=NULL,public_error_code=NULL,updated_at_ms=:now
                WHERE id=:id AND status='CANCELLED' AND revision=:revision""",
            mapOf(
                "id" to id,
                "revision" to expectedRevision,
                "now" to nowMs,
                "dueAt" to dueAtMs,
                "originVersion" to originVersion,
                "snapshot" to snapshotJson
            )
        ) == 1
    }

    /** FAILED→WAITING 显式重试（fast-p 03 T2）：同样按 revision CAS 并重设完整 60 秒。 */
    @Transactional(propagation = Propagation.MANDATORY)
    fun retryFailed(
        id: Long,
        expectedRevision: Long,
        nowMs: Long,
        dueAtMs: Long,
        originVersion: Long?,
        snapshotJson: String?
    ): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='WAITING',revision=revision+1,due_at_ms=:dueAt,
                      origin_version=COALESCE(:originVersion,origin_version),
                      snapshot_json=COALESCE(:snapshot,snapshot_json),
                      public_error_code=NULL,updated_at_ms=:now
                WHERE id=:id AND status='FAILED' AND revision=:revision""",
            mapOf(
                "id" to id,
                "revision" to expectedRevision,
                "now" to nowMs,
                "dueAt" to dueAtMs,
                "originVersion" to originVersion,
                "snapshot" to snapshotJson
            )
        ) == 1
    }

    /**
     * WAITING→FAILED 的投递前失败（fast-p 03 T2/I-10）：只接受固定公开错误码，
     * 绝不写入 SMTP 原文；revision 匹配保证不覆盖后续代次。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun failBeforeDelivery(id: Long, expectedRevision: Long, publicErrorCode: String, nowMs: Long): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='FAILED',revision=revision+1,public_error_code=:code,updated_at_ms=:now
                WHERE id=:id AND status='WAITING' AND revision=:revision""",
            mapOf("id" to id, "revision" to expectedRevision, "code" to publicErrorCode, "now" to nowMs)
        ) == 1
    }

    /**
     * SENDING→UNKNOWN 的超时恢复（fast-p 03 T4/I-5）：保留原 dispatch_token 供迟到成功
     * 收敛，且只恢复 `claimed_at_ms<=cutoff` 的行 —— 晚到的恢复不会把刚领取的任务标未知。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun recoverToUnknown(
        id: Long,
        dispatchToken: String,
        publicErrorCode: String,
        claimedBeforeMs: Long,
        nowMs: Long
    ): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='UNKNOWN',revision=revision+1,public_error_code=:code,updated_at_ms=:now
                WHERE id=:id AND status='SENDING' AND dispatch_token=:token AND claimed_at_ms<=:cutoff""",
            mapOf(
                "id" to id,
                "token" to dispatchToken,
                "code" to publicErrorCode,
                "cutoff" to claimedBeforeMs,
                "now" to nowMs
            )
        ) == 1
    }

    /**
     * UNKNOWN→SENT 的迟到成功收敛（fast-p 03 T4/I-5）：必须携带原 claim 令牌，
     * 只有同一轮投递的确定成功可以收敛，绝不接受新代次或旧失败覆盖。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lateSuccess(id: Long, dispatchToken: String, nowMs: Long): Boolean {
        mandatory()
        return jdbc.update(
            """UPDATE delayed_manual_reply
                  SET status='SENT',revision=revision+1,public_error_code=NULL,updated_at_ms=:now
                WHERE id=:id AND status='UNKNOWN' AND dispatch_token=:token""",
            mapOf("id" to id, "token" to dispatchToken, "now" to nowMs)
        ) == 1
    }

    private fun mandatory() {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Delayed manual reply write operations require an existing transaction"
        }
    }

    private fun ResultSet.toRow(): DelayedManualReplyRow = DelayedManualReplyRow(
        id = getLong("id"),
        sendAttemptId = getLong("send_attempt_id"),
        expertContactId = getLong("expert_contact_id"),
        accountCode = getString("account_code"),
        actorUsername = getString("actor_username"),
        originKind = DelayedManualReplyOriginKind.valueOf(getString("origin_kind")),
        originId = getObject("origin_id")?.let { (it as Number).toLong() },
        originVersion = getObject("origin_version")?.let { (it as Number).toLong() },
        revision = getLong("revision"),
        status = DelayedManualReplyStatus.valueOf(getString("status")),
        dueAtMs = getLong("due_at_ms"),
        dispatchToken = getString("dispatch_token"),
        claimedAtMs = getObject("claimed_at_ms")?.let { (it as Number).toLong() },
        subject = getString("subject"),
        textBody = getString("text_body"),
        snapshotJson = getString("snapshot_json"),
        publicErrorCode = getString("public_error_code"),
        createdAtMs = getLong("created_at_ms"),
        updatedAtMs = getLong("updated_at_ms")
    )
}
