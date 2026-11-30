package com.weibo.talentintroduction.mail.repository

import com.weibo.talentintroduction.document.service.ExpertMaterialEligibility
import com.weibo.talentintroduction.mail.domain.MailRecord
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.data.repository.CrudRepository
import java.time.LocalDateTime

data class SenderAccountDailyStats(
    val senderAccountCode: String,
    val introductionCount: Long,
    val autoReplyCount: Long,
    val failedCount: Long,
    val lastSentAt: LocalDateTime?
)

data class CountryCount(
    val country: String?,
    val count: Long
)

data class CountryCohortStat(
    val country: String?,
    val cohortCount: Long,
    val repliedCount: Long,
    val matureCohortCount: Long,
    val matureRepliedCount: Long
)

data class DomainCohortStat(
    val domain: String?,
    val cohortCount: Long,
    val repliedCount: Long,
    val matureCohortCount: Long,
    val matureRepliedCount: Long
)

data class DomainUndeliveredCount(
    val domain: String?,
    val undeliveredCount: Long
)

interface MailRecordRepository : CrudRepository<MailRecord, Long> {
    fun findByMailSendAttemptId(mailSendAttemptId: Long): MailRecord?
    fun findAllByExpertContactIdOrderByCreatedAtAsc(expertContactId: Long): List<MailRecord>

    @Query(
        """
        SELECT * FROM mail_record
        WHERE expert_contact_id = :contactId AND direction = 'INBOUND'
        ORDER BY COALESCE(received_at, created_at) DESC, id DESC
        LIMIT 1
        """
    )
    fun findLatestInboundByExpertContactId(contactId: Long): MailRecord?

    @Query(
        """
        SELECT mr.expert_contact_id
        FROM mail_record mr
        INNER JOIN expert_contact ec ON ec.id = mr.expert_contact_id
        WHERE mr.direction = 'INBOUND'
          AND mr.expert_contact_id IS NOT NULL
          AND (:keyword IS NULL OR :keyword = ''
               OR ec.expert_name LIKE CONCAT('%', :keyword, '%')
               OR ec.expert_email LIKE CONCAT('%', :keyword, '%'))
        GROUP BY mr.expert_contact_id
        ORDER BY MAX(mr.id) DESC
        LIMIT :limit
        """
    )
    fun findExpertContactIdsWithInboundMail(keyword: String?, limit: Int): List<Long>

    @Query(
        """
        SELECT mr.* FROM mail_record mr
        INNER JOIN (
            SELECT expert_contact_id, MAX(id) AS latest_id
            FROM mail_record
            WHERE direction = 'INBOUND'
              AND expert_contact_id IS NOT NULL
              AND (:unrestricted = true OR expert_contact_id IN (:contactIds))
              AND (:qaRuleId IS NULL OR EXISTS (
                    SELECT 1 FROM inbound_mail_tag t
                    JOIN inbound_mail_processing p ON p.id = t.inbound_processing_id
                    WHERE p.expert_contact_id = mail_record.expert_contact_id
                      AND t.qa_rule_id = :qaRuleId))
              AND (:customLabel IS NULL OR EXISTS (
                    SELECT 1 FROM inbound_mail_tag t2
                    JOIN inbound_mail_processing p2 ON p2.id = t2.inbound_processing_id
                    WHERE p2.expert_contact_id = mail_record.expert_contact_id
                      AND t2.tag_type = 'CUSTOM'
                      AND t2.label = :customLabel))
            GROUP BY expert_contact_id
        ) latest ON mr.id = latest.latest_id
        ORDER BY mr.id DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun findInboundMailsForSimulation(
        unrestricted: Boolean,
        contactIds: List<Long>,
        qaRuleId: Long?,
        customLabel: String?,
        limit: Int,
        offset: Int
    ): List<MailRecord>

    @Query(
        """
        SELECT COUNT(*) FROM (
            SELECT expert_contact_id
            FROM mail_record
            WHERE direction = 'INBOUND'
              AND expert_contact_id IS NOT NULL
              AND (:unrestricted = true OR expert_contact_id IN (:contactIds))
              AND (:qaRuleId IS NULL OR EXISTS (
                    SELECT 1 FROM inbound_mail_tag t
                    JOIN inbound_mail_processing p ON p.id = t.inbound_processing_id
                    WHERE p.expert_contact_id = mail_record.expert_contact_id
                      AND t.qa_rule_id = :qaRuleId))
              AND (:customLabel IS NULL OR EXISTS (
                    SELECT 1 FROM inbound_mail_tag t2
                    JOIN inbound_mail_processing p2 ON p2.id = t2.inbound_processing_id
                    WHERE p2.expert_contact_id = mail_record.expert_contact_id
                      AND t2.tag_type = 'CUSTOM'
                      AND t2.label = :customLabel))
            GROUP BY expert_contact_id
        ) grouped
        """
    )
    fun countInboundMailsForSimulation(
        unrestricted: Boolean,
        contactIds: List<Long>,
        qaRuleId: Long?,
        customLabel: String?
    ): Long

    fun existsByExpertContactIdAndDirectionAndMailType(
        expertContactId: Long,
        direction: String,
        mailType: String
    ): Boolean

    fun findByMessageId(messageId: String): MailRecord?

    fun findFirstByMessageIdOrderByCreatedAtDesc(messageId: String): MailRecord?

    /**
     * I-2/03：入站回信头（`In-Reply-To`）/退信原始 Message-ID 的只读归属候选 —— 仅
     * `direction='OUTBOUND'` 的精确命中，**返回列表**：空列表与多条都表示不能唯一归属，
     * 调用方必须拒绝歧义，不得取第一条。调用方用 [MessageIdNormalizer] 产出候选并逐条
     * 查询后按 id 去重。只读：不参与任何写入或状态迁移。
     */
    @Query(
        """
        SELECT * FROM mail_record
        WHERE direction = 'OUTBOUND'
          AND message_id = :messageId
        ORDER BY id ASC
        """
    )
    fun findOutboundCandidatesByMessageId(messageId: String): List<MailRecord>

    @Query(
        """
        SELECT * FROM mail_record
        WHERE expert_contact_id = :expertContactId
          AND sender_account_code = :senderAccountCode
          AND direction = 'INBOUND'
          AND mail_type = 'REPLY'
          AND ((:subject IS NULL AND subject IS NULL) OR subject = :subject)
          AND COALESCE(cleaned_body, '') = :cleanedBody
          AND received_at >= :since
          AND received_at <= :receivedAt
        ORDER BY received_at DESC, id DESC
        LIMIT 1
        """
    )
    fun findRecentDuplicateInbound(
        expertContactId: Long,
        senderAccountCode: String,
        subject: String?,
        cleanedBody: String,
        since: LocalDateTime,
        receivedAt: LocalDateTime
    ): MailRecord?

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE direction = 'OUTBOUND' AND mail_type = :mailType
          AND sent_at >= :from AND sent_at < :to
        """
    )
    fun countOutboundByMailTypeBetween(mailType: String, from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE direction = 'INBOUND' AND received_at >= :from AND received_at < :to
        """
    )
    fun countInboundBetween(from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT COUNT(DISTINCT expert_contact_id) FROM mail_record
        WHERE direction = 'INBOUND' AND received_at >= :from AND received_at < :to
        """
    )
    fun countDistinctRepliedExpertsBetween(from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE direction = 'OUTBOUND' AND triggered_by = 'SYSTEM'
          AND mail_type IN ('QA_REPLY', 'MEETING_INVITATION', 'MEETING_CONFIRMATION')
          AND sent_at >= :from AND sent_at < :to
        """
    )
    fun countAutoRepliesBetween(from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE direction = 'OUTBOUND'
          AND (triggered_by = 'OPERATOR' OR triggered_by IS NULL)
          AND sent_at >= :from AND sent_at < :to
        """
    )
    fun countOperatorOutboundBetween(from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE direction = 'OUTBOUND'
          AND send_status = 'FAILED'
          AND created_at >= :from AND created_at < :to
        """
    )
    fun countFailedOutboundBetween(from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT * FROM mail_record
        WHERE direction = 'OUTBOUND' AND mail_type = 'INTRODUCTION'
          AND (:from IS NULL OR sent_at >= :from)
          AND (:to IS NULL OR sent_at < :to)
          AND (:senderAccountCode IS NULL OR sender_account_code = :senderAccountCode)
        ORDER BY sent_at DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun listIntroductions(
        from: LocalDateTime?,
        to: LocalDateTime?,
        senderAccountCode: String?,
        limit: Int,
        offset: Int
    ): List<MailRecord>

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE direction = 'OUTBOUND' AND mail_type = 'INTRODUCTION'
          AND (:from IS NULL OR sent_at >= :from)
          AND (:to IS NULL OR sent_at < :to)
          AND (:senderAccountCode IS NULL OR sender_account_code = :senderAccountCode)
        """
    )
    fun countIntroductions(
        from: LocalDateTime?,
        to: LocalDateTime?,
        senderAccountCode: String?
    ): Long

    @Query(
        """
        SELECT * FROM mail_record
        WHERE direction = 'OUTBOUND'
          AND (:from IS NULL OR sent_at >= :from)
          AND (:to IS NULL OR sent_at < :to)
          AND (:triggeredBy IS NULL OR (triggered_by = :triggeredBy
                                        OR (:triggeredBy = 'OPERATOR' AND triggered_by IS NULL)))
          AND (:mailType IS NULL OR mail_type = :mailType)
          AND (:senderAccountCode IS NULL OR sender_account_code = :senderAccountCode)
          AND (:sendStatus IS NULL OR send_status = :sendStatus)
        ORDER BY sent_at DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun listOutboundReplies(
        from: LocalDateTime?,
        to: LocalDateTime?,
        triggeredBy: String?,
        mailType: String?,
        senderAccountCode: String?,
        sendStatus: String?,
        limit: Int,
        offset: Int
    ): List<MailRecord>

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE direction = 'OUTBOUND'
          AND (:from IS NULL OR sent_at >= :from)
          AND (:to IS NULL OR sent_at < :to)
          AND (:triggeredBy IS NULL OR (triggered_by = :triggeredBy
                                        OR (:triggeredBy = 'OPERATOR' AND triggered_by IS NULL)))
          AND (:mailType IS NULL OR mail_type = :mailType)
          AND (:senderAccountCode IS NULL OR sender_account_code = :senderAccountCode)
          AND (:sendStatus IS NULL OR send_status = :sendStatus)
        """
    )
    fun countOutboundReplies(
        from: LocalDateTime?,
        to: LocalDateTime?,
        triggeredBy: String?,
        mailType: String?,
        senderAccountCode: String?,
        sendStatus: String?
    ): Long

    @Query("SELECT * FROM mail_record WHERE id = :id")
    fun findByIdOrNull(id: Long): MailRecord?

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
        WHERE expert_contact_id = :expertContactId
          AND direction = 'INBOUND'
          AND mail_type = 'REPLY'
        """
    )
    fun countInboundReplies(expertContactId: Long): Long

    @Query(
        """
        SELECT sender_account_code,
               SUM(CASE WHEN mail_type = 'INTRODUCTION' THEN 1 ELSE 0 END) AS introduction_count,
               SUM(CASE WHEN triggered_by = 'SYSTEM'
                         AND mail_type IN ('QA_REPLY','MEETING_INVITATION','MEETING_CONFIRMATION')
                        THEN 1 ELSE 0 END) AS auto_reply_count,
               SUM(CASE WHEN send_status = 'FAILED' THEN 1 ELSE 0 END) AS failed_count,
               MAX(sent_at) AS last_sent_at
          FROM mail_record
         WHERE direction = 'OUTBOUND'
           AND sender_account_code IS NOT NULL
           AND sent_at >= :from AND sent_at < :to
         GROUP BY sender_account_code
        """
    )
    fun aggregateSenderAccountStats(from: LocalDateTime, to: LocalDateTime): List<SenderAccountDailyStats>

    // 队列口径：分母 = 窗口内首发 INTRODUCTION 按 expert_contact_id 去重的人数。
    // 每位专家至多一封 INTRODUCTION（mail_send_attempt 的 uq_orcid_mail_type (orcid_id, mail_type)
    // + ManualInitialOutreachService 发信前的 findByOrcidIdAndMailType 存在性判定），故 MIN(sent_at)
    // 即其唯一首发时间；该前提保证内层 INBOUND 子查询不必按每封 INTRODUCTION 分别归因。
    // 分子 = 队列成员中，存在 received_at >= 其首发时间的 INBOUND 的人数（first_reply_at 仅作子查询别名，
    // 不读取 expert_contact.first_reply_at）。发送失败的 INTRODUCTION sent_at 为 null，天然不进队列，
    // 无需 send_status 过滤。sent_at 非空即已发出。
    // 7 日成熟口径：:matureBefore = 查询时刻 - 7 天，天数与 MailMonitoringService.MATURITY_DAYS 是同一常量。
    @Query(
        """
        SELECT ec.country AS country,
               COUNT(*) AS cohort_count,
               SUM(CASE WHEN r.first_reply_at IS NOT NULL THEN 1 ELSE 0 END) AS replied_count,
               SUM(CASE WHEN s.first_sent_at < :matureBefore THEN 1 ELSE 0 END) AS mature_cohort_count,
               SUM(CASE WHEN s.first_sent_at < :matureBefore
                         AND r.first_reply_at IS NOT NULL
                         AND r.first_reply_at < DATE_ADD(s.first_sent_at, INTERVAL 7 DAY)
                        THEN 1 ELSE 0 END) AS mature_replied_count
          FROM (SELECT expert_contact_id, MIN(sent_at) AS first_sent_at
                  FROM mail_record
                 WHERE direction = 'OUTBOUND' AND mail_type = 'INTRODUCTION'
                   AND sent_at >= :from AND sent_at < :to
                 GROUP BY expert_contact_id) s
          JOIN expert_contact ec ON ec.id = s.expert_contact_id
          LEFT JOIN (SELECT inb.expert_contact_id, MIN(inb.received_at) AS first_reply_at
                       FROM mail_record inb
                       JOIN (SELECT expert_contact_id, MIN(sent_at) AS first_sent_at
                               FROM mail_record
                              WHERE direction = 'OUTBOUND' AND mail_type = 'INTRODUCTION'
                                AND sent_at >= :from AND sent_at < :to
                              GROUP BY expert_contact_id) c
                         ON c.expert_contact_id = inb.expert_contact_id
                        AND inb.received_at >= c.first_sent_at
                      WHERE inb.direction = 'INBOUND' AND inb.received_at IS NOT NULL
                        AND inb.received_at >= :from
                      GROUP BY inb.expert_contact_id) r
            ON r.expert_contact_id = s.expert_contact_id
         GROUP BY ec.country
        """
    )
    fun aggregateIntroCohortByCountry(
        from: LocalDateTime,
        to: LocalDateTime,
        matureBefore: LocalDateTime
    ): List<CountryCohortStat>

    // 与 aggregateIntroCohortByCountry 同一语义，仅按专家邮箱域名分组
    // （SUBSTRING_INDEX(ec.expert_email, '@', -1)）；队列口径与成熟度口径逐字一致。
    @Query(
        """
        SELECT SUBSTRING_INDEX(ec.expert_email, '@', -1) AS domain,
               COUNT(*) AS cohort_count,
               SUM(CASE WHEN r.first_reply_at IS NOT NULL THEN 1 ELSE 0 END) AS replied_count,
               SUM(CASE WHEN s.first_sent_at < :matureBefore THEN 1 ELSE 0 END) AS mature_cohort_count,
               SUM(CASE WHEN s.first_sent_at < :matureBefore
                         AND r.first_reply_at IS NOT NULL
                         AND r.first_reply_at < DATE_ADD(s.first_sent_at, INTERVAL 7 DAY)
                        THEN 1 ELSE 0 END) AS mature_replied_count
          FROM (SELECT expert_contact_id, MIN(sent_at) AS first_sent_at
                  FROM mail_record
                 WHERE direction = 'OUTBOUND' AND mail_type = 'INTRODUCTION'
                   AND sent_at >= :from AND sent_at < :to
                 GROUP BY expert_contact_id) s
          JOIN expert_contact ec ON ec.id = s.expert_contact_id
          LEFT JOIN (SELECT inb.expert_contact_id, MIN(inb.received_at) AS first_reply_at
                       FROM mail_record inb
                       JOIN (SELECT expert_contact_id, MIN(sent_at) AS first_sent_at
                               FROM mail_record
                              WHERE direction = 'OUTBOUND' AND mail_type = 'INTRODUCTION'
                                AND sent_at >= :from AND sent_at < :to
                              GROUP BY expert_contact_id) c
                         ON c.expert_contact_id = inb.expert_contact_id
                        AND inb.received_at >= c.first_sent_at
                      WHERE inb.direction = 'INBOUND' AND inb.received_at IS NOT NULL
                        AND inb.received_at >= :from
                      GROUP BY inb.expert_contact_id) r
            ON r.expert_contact_id = s.expert_contact_id
         GROUP BY SUBSTRING_INDEX(ec.expert_email, '@', -1)
        """
    )
    fun aggregateIntroCohortByDomain(
        from: LocalDateTime,
        to: LocalDateTime,
        matureBefore: LocalDateTime
    ): List<DomainCohortStat>

    // I-2: FAILED 行 sent_at 恒为 NULL（写入点均写 null），来源 (a) 必须按 created_at 过滤；
    // 来源 (b) 退信按事件时间 received_at 落窗口。UNION 去重后按专家邮箱域名分桶（I-3）。
    @Query(
        """
        SELECT SUBSTRING_INDEX(ec.expert_email, '@', -1) AS domain,
               COUNT(DISTINCT u.expert_contact_id) AS undelivered_count
          FROM (
                SELECT expert_contact_id
                  FROM mail_record
                 WHERE direction = 'OUTBOUND' AND mail_type = 'INTRODUCTION'
                   AND send_status = 'FAILED'
                   AND created_at >= :from AND created_at < :to
                UNION
                SELECT original_expert_contact_id AS expert_contact_id
                  FROM bounce_record
                 WHERE original_expert_contact_id IS NOT NULL
                   AND received_at >= :from AND received_at < :to
               ) u
          JOIN expert_contact ec ON ec.id = u.expert_contact_id
         GROUP BY SUBSTRING_INDEX(ec.expert_email, '@', -1)
        """
    )
    fun aggregateUndeliveredByDomain(from: LocalDateTime, to: LocalDateTime): List<DomainUndeliveredCount>

    @Query(
        """
        SELECT DISTINCT sender_account_code FROM mail_record
        WHERE expert_contact_id IN (:contactIds) AND sender_account_code IS NOT NULL
        """
    )
    fun findDistinctSenderAccountCodesByExpertContactIds(contactIds: List<Long>): List<String>

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
         WHERE sender_account_code = :accountCode
           AND direction = 'OUTBOUND'
           AND send_status = 'SENT'
           AND sent_at >= :since
        """
    )
    fun countSentByAccountSince(accountCode: String, since: LocalDateTime): Long

    @Query(
        """
        SELECT COUNT(*) FROM mail_record
         WHERE direction = 'OUTBOUND'
           AND mail_type = :mailType
           AND send_status = 'SENT'
           AND sent_at >= :since
        """
    )
    fun countSentByMailTypeSince(mailType: String, since: LocalDateTime): Long

    @Query(
        """
        SELECT * FROM (
          SELECT CONVERT('MAIL_RECORD' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS source,
                 mr.id AS id, mr.expert_contact_id,
                 CONVERT(mr.direction USING utf8mb4) COLLATE utf8mb4_unicode_ci AS direction,
                 CONVERT(mr.mail_type USING utf8mb4) COLLATE utf8mb4_unicode_ci AS mail_type,
                 CONVERT(mr.sender_account_code USING utf8mb4) COLLATE utf8mb4_unicode_ci AS sender_account_code,
                 CONVERT(mr.triggered_by USING utf8mb4) COLLATE utf8mb4_unicode_ci AS triggered_by,
                 mr.matched_qa_rule_id,
                 CONVERT(mr.send_status USING utf8mb4) COLLATE utf8mb4_unicode_ci AS send_status,
                 CONVERT(mr.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
                 CONVERT(SUBSTRING(COALESCE(mr.cleaned_body, mr.body), 1, 200) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS body_preview,
                 mr.sent_at, CAST(NULL AS DATETIME) AS received_at,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS process_status,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS reason_type,
                 CONVERT(ec.expert_email USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_email,
                 CONVERT(ec.expert_name USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_name,
                 CAST(EXISTS(SELECT 1 FROM mail_attachment a WHERE a.mail_record_id = mr.id AND ${ExpertMaterialEligibility.MATERIAL_SQL}) AS SIGNED) AS has_attachment,
                 CAST(NULL AS SIGNED) AS inbound_processing_id
            FROM mail_record mr
            LEFT JOIN expert_contact ec ON mr.expert_contact_id = ec.id
           WHERE mr.direction = 'OUTBOUND'
             AND mr.sender_account_code IN (:accountCodes)
             AND (:direction IS NULL OR :direction = 'OUTBOUND')
             AND (:onlyPending = 0)
             AND (:accountCode IS NULL OR mr.sender_account_code = :accountCode)
             AND (:keyword IS NULL OR mr.subject LIKE CONCAT('%', :keyword, '%')
                                    OR COALESCE(mr.cleaned_body, mr.body) LIKE CONCAT('%', :keyword, '%'))
             AND (:recipientEmail IS NULL OR ec.expert_email LIKE CONCAT('%', :recipientEmail, '%'))
             AND (:startTime IS NULL OR mr.sent_at >= :startTime)
             AND (:endTime IS NULL OR mr.sent_at < :endTime)
          UNION ALL
          SELECT CONVERT('INBOUND_PROCESSING' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS source,
                 imp.id AS id, imp.expert_contact_id,
                 CONVERT('INBOUND' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS direction,
                 CONVERT('REPLY' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS mail_type,
                 CONVERT(imp.sender_account_code USING utf8mb4) COLLATE utf8mb4_unicode_ci AS sender_account_code,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS triggered_by,
                 CAST(NULL AS SIGNED) AS matched_qa_rule_id,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS send_status,
                 CONVERT(imp.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
                 CONVERT(SUBSTRING(COALESCE(imp.cleaned_body, imp.body), 1, 200) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS body_preview,
                 CAST(NULL AS DATETIME) AS sent_at, imp.received_at,
                 CONVERT(imp.process_status USING utf8mb4) COLLATE utf8mb4_unicode_ci AS process_status,
                 CONVERT(imp.reason_type USING utf8mb4) COLLATE utf8mb4_unicode_ci AS reason_type,
                 CONVERT(COALESCE(ec2.expert_email, imp.from_email) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_email,
                 CONVERT(ec2.expert_name USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_name,
                 CAST(EXISTS(
                   SELECT 1 FROM mail_attachment a
                     JOIN mail_record mr2 ON a.mail_record_id = mr2.id
                    WHERE mr2.message_id = imp.message_id AND mr2.direction = 'INBOUND'
                      AND ${ExpertMaterialEligibility.MATERIAL_SQL}
                 ) AS SIGNED) AS has_attachment,
                 imp.id AS inbound_processing_id
            FROM inbound_mail_processing imp
            LEFT JOIN expert_contact ec2 ON imp.expert_contact_id = ec2.id
           WHERE imp.sender_account_code IN (:accountCodes)
             AND (:direction IS NULL OR :direction = 'INBOUND')
             AND (:onlyPending = 0 OR imp.process_status = 'MANUAL_REVIEW')
             AND (:accountCode IS NULL OR imp.sender_account_code = :accountCode)
             AND (:keyword IS NULL OR imp.subject LIKE CONCAT('%', :keyword, '%')
                                    OR COALESCE(imp.cleaned_body, imp.body) LIKE CONCAT('%', :keyword, '%'))
             AND (:recipientEmail IS NULL OR imp.from_email LIKE CONCAT('%', :recipientEmail, '%'))
             AND (:startTime IS NULL OR imp.received_at >= :startTime)
             AND (:endTime IS NULL OR imp.received_at < :endTime)
        ) u
        ORDER BY COALESCE(u.sent_at, u.received_at) DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun listMailbox(
        accountCodes: List<String>,
        direction: String?,
        accountCode: String?,
        keyword: String?,
        recipientEmail: String?,
        startTime: LocalDateTime?,
        endTime: LocalDateTime?,
        onlyPending: Int,
        limit: Int,
        offset: Long
    ): List<MailboxRow>

    @Query(
        """
        SELECT COUNT(*) FROM (
          SELECT mr.id
            FROM mail_record mr
            LEFT JOIN expert_contact ec ON mr.expert_contact_id = ec.id
           WHERE mr.direction = 'OUTBOUND'
             AND mr.sender_account_code IN (:accountCodes)
             AND (:direction IS NULL OR :direction = 'OUTBOUND')
             AND (:onlyPending = 0)
             AND (:accountCode IS NULL OR mr.sender_account_code = :accountCode)
             AND (:keyword IS NULL OR mr.subject LIKE CONCAT('%', :keyword, '%')
                                    OR COALESCE(mr.cleaned_body, mr.body) LIKE CONCAT('%', :keyword, '%'))
             AND (:recipientEmail IS NULL OR ec.expert_email LIKE CONCAT('%', :recipientEmail, '%'))
             AND (:startTime IS NULL OR mr.sent_at >= :startTime)
             AND (:endTime IS NULL OR mr.sent_at < :endTime)
          UNION ALL
          SELECT imp.id
            FROM inbound_mail_processing imp
            LEFT JOIN expert_contact ec2 ON imp.expert_contact_id = ec2.id
           WHERE imp.sender_account_code IN (:accountCodes)
             AND (:direction IS NULL OR :direction = 'INBOUND')
             AND (:onlyPending = 0 OR imp.process_status = 'MANUAL_REVIEW')
             AND (:accountCode IS NULL OR imp.sender_account_code = :accountCode)
             AND (:keyword IS NULL OR imp.subject LIKE CONCAT('%', :keyword, '%')
                                    OR COALESCE(imp.cleaned_body, imp.body) LIKE CONCAT('%', :keyword, '%'))
             AND (:recipientEmail IS NULL OR imp.from_email LIKE CONCAT('%', :recipientEmail, '%'))
             AND (:startTime IS NULL OR imp.received_at >= :startTime)
             AND (:endTime IS NULL OR imp.received_at < :endTime)
        ) u
        """
    )
    fun countMailbox(
        accountCodes: List<String>,
        direction: String?,
        accountCode: String?,
        keyword: String?,
        recipientEmail: String?,
        startTime: LocalDateTime?,
        endTime: LocalDateTime?,
        onlyPending: Int
    ): Long

    @Query(
        """
        SELECT u.expert_contact_id AS expert_contact_id,
               ec.expert_name AS expert_name,
               ec.expert_email AS expert_email,
               ec.orcid_id AS orcid_id,
               ec.operator_status AS operator_status,
               ec.current_index_level AS current_index_level,
               COUNT(*) AS mail_count,
               SUM(u.pending_flag) AS pending_count,
               SUM(u.received_flag) AS received_count,
               SUM(u.sent_flag) AS sent_count,
               SUM(u.failed_flag) AS failed_count,
               MAX(u.event_at) AS latest_event_at
          FROM (
              SELECT mr.expert_contact_id, COALESCE(mr.sent_at, mr.created_at) AS event_at,
                     0 AS pending_flag,
                     0 AS received_flag,
                     CASE WHEN mr.send_status = 'SENT' THEN 1 ELSE 0 END AS sent_flag,
                     CASE WHEN mr.send_status = 'FAILED' THEN 1 ELSE 0 END AS failed_flag
                FROM mail_record mr
                JOIN expert_contact ec1 ON ec1.id = mr.expert_contact_id
               WHERE mr.direction = 'OUTBOUND'
                 AND mr.expert_contact_id IS NOT NULL
                 AND (:expertContactId IS NULL OR mr.expert_contact_id = :expertContactId)
                 AND mr.sender_account_code IN (:accountCodes)
                 AND (:direction IS NULL OR :direction = 'OUTBOUND')
                 AND (:onlyPending = 0)
                 AND (:accountCode IS NULL OR mr.sender_account_code = :accountCode)
                 AND (:keyword IS NULL OR mr.subject LIKE CONCAT('%', :keyword, '%')
                                        OR COALESCE(mr.cleaned_body, mr.body) LIKE CONCAT('%', :keyword, '%'))
                 AND (:recipientEmail IS NULL OR ec1.expert_email LIKE CONCAT('%', :recipientEmail, '%'))
                 AND (:startTime IS NULL OR COALESCE(mr.sent_at, mr.created_at) >= :startTime)
                 AND (:endTime IS NULL OR COALESCE(mr.sent_at, mr.created_at) < :endTime)
                 AND (:tag IS NULL OR :tag = '专家' OR :tag = '发件'
                      OR (:tag = '自动回复' AND (mr.triggered_by = 'SYSTEM'
                          OR mr.matched_qa_rule_id IS NOT NULL
                          OR mr.mail_type IN ('QA_REPLY', 'MEETING_INVITATION', 'MEETING_CONFIRMATION')))
                      OR (:tag = '手动回复' AND (mr.triggered_by IN ('OPERATOR', 'MANUAL')
                          OR mr.mail_type = 'MANUAL_QA_REPLY'))
                      OR (:tag = '首发' AND mr.mail_type = 'INTRODUCTION'))
              UNION ALL
              SELECT imp.expert_contact_id, imp.received_at AS event_at,
                     CASE WHEN imp.process_status = 'MANUAL_REVIEW' THEN 1 ELSE 0 END AS pending_flag,
                     1 AS received_flag, 0 AS sent_flag, 0 AS failed_flag
                FROM inbound_mail_processing imp
                JOIN expert_contact ec2 ON ec2.id = imp.expert_contact_id
               WHERE imp.expert_contact_id IS NOT NULL
                 AND (:expertContactId IS NULL OR imp.expert_contact_id = :expertContactId)
                 AND imp.sender_account_code IN (:accountCodes)
                 AND (:direction IS NULL OR :direction = 'INBOUND')
                 AND (:onlyPending = 0 OR imp.process_status = 'MANUAL_REVIEW')
                 AND (:accountCode IS NULL OR imp.sender_account_code = :accountCode)
                 AND (:keyword IS NULL OR imp.subject LIKE CONCAT('%', :keyword, '%')
                                        OR COALESCE(imp.cleaned_body, imp.body) LIKE CONCAT('%', :keyword, '%'))
                 AND (:recipientEmail IS NULL OR COALESCE(ec2.expert_email, imp.from_email) LIKE CONCAT('%', :recipientEmail, '%'))
                 AND (:startTime IS NULL OR imp.received_at >= :startTime)
                 AND (:endTime IS NULL OR imp.received_at < :endTime)
                 AND (:tag IS NULL OR :tag = '专家' OR :tag = '收件'
                      OR (:tag = '待处理' AND imp.process_status = 'MANUAL_REVIEW'))
          ) u
          JOIN expert_contact ec ON u.expert_contact_id = ec.id
         GROUP BY u.expert_contact_id, ec.expert_name, ec.expert_email, ec.orcid_id,
                  ec.operator_status, ec.current_index_level
         ORDER BY latest_event_at DESC, u.expert_contact_id DESC
         LIMIT :limit OFFSET :offset
        """
    )
    fun listMailboxExpertSummaries(
        accountCodes: List<String>,
        direction: String?,
        accountCode: String?,
        keyword: String?,
        recipientEmail: String?,
        startTime: LocalDateTime?,
        endTime: LocalDateTime?,
        onlyPending: Int,
        tag: String?,
        limit: Int,
        offset: Long,
        expertContactId: Long? = null
    ): List<MailboxExpertSummaryRow>

    @Query(
        """
        SELECT COUNT(DISTINCT u.expert_contact_id)
          FROM (
              SELECT mr.expert_contact_id
                FROM mail_record mr
                JOIN expert_contact ec1 ON ec1.id = mr.expert_contact_id
               WHERE mr.direction = 'OUTBOUND'
                 AND mr.expert_contact_id IS NOT NULL
                 AND (:expertContactId IS NULL OR mr.expert_contact_id = :expertContactId)
                 AND mr.sender_account_code IN (:accountCodes)
                 AND (:direction IS NULL OR :direction = 'OUTBOUND')
                 AND (:onlyPending = 0)
                 AND (:accountCode IS NULL OR mr.sender_account_code = :accountCode)
                 AND (:keyword IS NULL OR mr.subject LIKE CONCAT('%', :keyword, '%')
                                        OR COALESCE(mr.cleaned_body, mr.body) LIKE CONCAT('%', :keyword, '%'))
                 AND (:recipientEmail IS NULL OR ec1.expert_email LIKE CONCAT('%', :recipientEmail, '%'))
                 AND (:startTime IS NULL OR COALESCE(mr.sent_at, mr.created_at) >= :startTime)
                 AND (:endTime IS NULL OR COALESCE(mr.sent_at, mr.created_at) < :endTime)
                 AND (:tag IS NULL OR :tag = '专家' OR :tag = '发件'
                      OR (:tag = '自动回复' AND (mr.triggered_by = 'SYSTEM'
                          OR mr.matched_qa_rule_id IS NOT NULL
                          OR mr.mail_type IN ('QA_REPLY', 'MEETING_INVITATION', 'MEETING_CONFIRMATION')))
                      OR (:tag = '手动回复' AND (mr.triggered_by IN ('OPERATOR', 'MANUAL')
                          OR mr.mail_type = 'MANUAL_QA_REPLY'))
                      OR (:tag = '首发' AND mr.mail_type = 'INTRODUCTION'))
              UNION ALL
              SELECT imp.expert_contact_id
                FROM inbound_mail_processing imp
                JOIN expert_contact ec2 ON ec2.id = imp.expert_contact_id
               WHERE imp.expert_contact_id IS NOT NULL
                 AND (:expertContactId IS NULL OR imp.expert_contact_id = :expertContactId)
                 AND imp.sender_account_code IN (:accountCodes)
                 AND (:direction IS NULL OR :direction = 'INBOUND')
                 AND (:onlyPending = 0 OR imp.process_status = 'MANUAL_REVIEW')
                 AND (:accountCode IS NULL OR imp.sender_account_code = :accountCode)
                 AND (:keyword IS NULL OR imp.subject LIKE CONCAT('%', :keyword, '%')
                                        OR COALESCE(imp.cleaned_body, imp.body) LIKE CONCAT('%', :keyword, '%'))
                 AND (:recipientEmail IS NULL OR COALESCE(ec2.expert_email, imp.from_email) LIKE CONCAT('%', :recipientEmail, '%'))
                 AND (:startTime IS NULL OR imp.received_at >= :startTime)
                 AND (:endTime IS NULL OR imp.received_at < :endTime)
                 AND (:tag IS NULL OR :tag = '专家' OR :tag = '收件'
                      OR (:tag = '待处理' AND imp.process_status = 'MANUAL_REVIEW'))
          ) u
        """
    )
    fun countMailboxExperts(
        accountCodes: List<String>,
        direction: String?,
        accountCode: String?,
        keyword: String?,
        recipientEmail: String?,
        startTime: LocalDateTime?,
        endTime: LocalDateTime?,
        onlyPending: Int,
        tag: String?,
        expertContactId: Long? = null
    ): Long

    @Query(
        """
        SELECT * FROM (
          SELECT CONVERT('MAIL_RECORD' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS source,
                 mr.id AS id, mr.expert_contact_id,
                 CONVERT(mr.direction USING utf8mb4) COLLATE utf8mb4_unicode_ci AS direction,
                 CONVERT(mr.mail_type USING utf8mb4) COLLATE utf8mb4_unicode_ci AS mail_type,
                 CONVERT(mr.sender_account_code USING utf8mb4) COLLATE utf8mb4_unicode_ci AS sender_account_code,
                 CONVERT(mr.triggered_by USING utf8mb4) COLLATE utf8mb4_unicode_ci AS triggered_by,
                 mr.matched_qa_rule_id,
                 CONVERT(mr.send_status USING utf8mb4) COLLATE utf8mb4_unicode_ci AS send_status,
                 CONVERT(mr.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
                 CONVERT(SUBSTRING(COALESCE(mr.cleaned_body, mr.body), 1, 200) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS body_preview,
                 COALESCE(mr.sent_at, mr.created_at) AS sent_at, CAST(NULL AS DATETIME) AS received_at,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS process_status,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS reason_type,
                 CONVERT(ec1.expert_email USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_email,
                 CONVERT(ec1.expert_name USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_name,
                 CAST(EXISTS(SELECT 1 FROM mail_attachment a WHERE a.mail_record_id = mr.id AND ${ExpertMaterialEligibility.MATERIAL_SQL}) AS SIGNED) AS has_attachment,
                 CAST(NULL AS SIGNED) AS inbound_processing_id
            FROM mail_record mr
            JOIN expert_contact ec1 ON ec1.id = mr.expert_contact_id
           WHERE mr.direction = 'OUTBOUND'
             AND mr.expert_contact_id IN (:expertContactIds)
             AND mr.sender_account_code IN (:accountCodes)
             AND (:direction IS NULL OR :direction = 'OUTBOUND')
             AND (:onlyPending = 0)
             AND (:accountCode IS NULL OR mr.sender_account_code = :accountCode)
             AND (:keyword IS NULL OR mr.subject LIKE CONCAT('%', :keyword, '%')
                                    OR COALESCE(mr.cleaned_body, mr.body) LIKE CONCAT('%', :keyword, '%'))
             AND (:recipientEmail IS NULL OR ec1.expert_email LIKE CONCAT('%', :recipientEmail, '%'))
             AND (:startTime IS NULL OR COALESCE(mr.sent_at, mr.created_at) >= :startTime)
             AND (:endTime IS NULL OR COALESCE(mr.sent_at, mr.created_at) < :endTime)
             AND (:tag IS NULL OR :tag = '专家' OR :tag = '发件'
                  OR (:tag = '自动回复' AND (mr.triggered_by = 'SYSTEM'
                      OR mr.matched_qa_rule_id IS NOT NULL
                      OR mr.mail_type IN ('QA_REPLY', 'MEETING_INVITATION', 'MEETING_CONFIRMATION')))
                  OR (:tag = '手动回复' AND (mr.triggered_by IN ('OPERATOR', 'MANUAL')
                      OR mr.mail_type = 'MANUAL_QA_REPLY'))
                  OR (:tag = '首发' AND mr.mail_type = 'INTRODUCTION'))
          UNION ALL
          SELECT CONVERT('INBOUND_PROCESSING' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS source,
                 imp.id AS id, imp.expert_contact_id,
                 CONVERT('INBOUND' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS direction,
                 CONVERT('REPLY' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS mail_type,
                 CONVERT(imp.sender_account_code USING utf8mb4) COLLATE utf8mb4_unicode_ci AS sender_account_code,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS triggered_by,
                 CAST(NULL AS SIGNED) AS matched_qa_rule_id,
                 CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS send_status,
                 CONVERT(imp.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
                 CONVERT(SUBSTRING(COALESCE(imp.cleaned_body, imp.body), 1, 200) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS body_preview,
                 CAST(NULL AS DATETIME) AS sent_at, imp.received_at,
                 CONVERT(imp.process_status USING utf8mb4) COLLATE utf8mb4_unicode_ci AS process_status,
                 CONVERT(imp.reason_type USING utf8mb4) COLLATE utf8mb4_unicode_ci AS reason_type,
                 CONVERT(COALESCE(ec2.expert_email, imp.from_email) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_email,
                 CONVERT(ec2.expert_name USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_name,
                 CAST(EXISTS(
                   SELECT 1 FROM mail_attachment a
                     JOIN mail_record mr2 ON a.mail_record_id = mr2.id
                    WHERE mr2.message_id = imp.message_id AND mr2.direction = 'INBOUND'
                      AND ${ExpertMaterialEligibility.MATERIAL_SQL}
                 ) AS SIGNED) AS has_attachment,
                 imp.id AS inbound_processing_id
            FROM inbound_mail_processing imp
            JOIN expert_contact ec2 ON ec2.id = imp.expert_contact_id
           WHERE imp.expert_contact_id IN (:expertContactIds)
             AND imp.sender_account_code IN (:accountCodes)
             AND (:direction IS NULL OR :direction = 'INBOUND')
             AND (:onlyPending = 0 OR imp.process_status = 'MANUAL_REVIEW')
             AND (:accountCode IS NULL OR imp.sender_account_code = :accountCode)
             AND (:keyword IS NULL OR imp.subject LIKE CONCAT('%', :keyword, '%')
                                    OR COALESCE(imp.cleaned_body, imp.body) LIKE CONCAT('%', :keyword, '%'))
             AND (:recipientEmail IS NULL OR COALESCE(ec2.expert_email, imp.from_email) LIKE CONCAT('%', :recipientEmail, '%'))
             AND (:startTime IS NULL OR imp.received_at >= :startTime)
             AND (:endTime IS NULL OR imp.received_at < :endTime)
             AND (:tag IS NULL OR :tag = '专家' OR :tag = '收件'
                  OR (:tag = '待处理' AND imp.process_status = 'MANUAL_REVIEW'))
        ) u
        ORDER BY u.expert_contact_id DESC, COALESCE(u.sent_at, u.received_at) DESC, u.id DESC
        """
    )
    fun listMailboxByExpertContactIds(
        expertContactIds: List<Long>,
        accountCodes: List<String>,
        direction: String?,
        accountCode: String?,
        keyword: String?,
        recipientEmail: String?,
        startTime: LocalDateTime?,
        endTime: LocalDateTime?,
        onlyPending: Int,
        tag: String?
    ): List<MailboxRow>

    /**
     * I2b-3/I2b-4（B4）：按任务执行过滤的收发件箱数据源。
     * 不 join task_execution（P3 保留清理删除执行行后悬垂 id 仍正常返回邮件）。
     * 刻意追加在接口末尾，避免行号钉死的守卫测试（OperatorStatusWriteSeamGuardTest）误报。
     */
    fun findAllByTaskExecutionIdOrderByIdAsc(taskExecutionId: Long): List<MailRecord>

    /** T2b-4（B4）：/{id}/detail 的 drilldownCount（MAIL_BY_EXECUTION）计数。 */
    fun countByTaskExecutionId(taskExecutionId: Long): Long

    /**
     * 会话自由回信锚点（I-1）：最近一封真实可发送的成功出站记录 —— 排除空账号/模拟器；
     * accountScope 非空时只在该账号内找（聊天页有账号筛选时不回退其他账号）。刻意追加在
     * 接口末尾，避免行号钉死的守卫测试（OperatorStatusWriteSeamGuardTest）误报。
     */
    @Query(
        """
        SELECT * FROM mail_record
        WHERE expert_contact_id = :contactId
          AND direction = 'OUTBOUND'
          AND send_status = 'SENT'
          AND sender_account_code IS NOT NULL
          AND TRIM(sender_account_code) <> ''
          AND (:excludedAccountCode IS NULL OR sender_account_code <> :excludedAccountCode)
          AND (:accountScope IS NULL OR :accountScope = '' OR sender_account_code = :accountScope)
        ORDER BY COALESCE(sent_at, created_at) DESC, id DESC
        LIMIT 1
        """
    )
    fun findLatestSentOutboundAnchor(
        contactId: Long,
        accountScope: String?,
        excludedAccountCode: String?
    ): MailRecord?

    @Query(
        """
        SELECT * FROM mail_record
        WHERE expert_contact_id IN (:contactIds)
          AND direction = 'OUTBOUND'
          AND mail_type = 'INTRODUCTION'
        """
    )
    fun findOutboundIntroductionByExpertContactIdIn(contactIds: Collection<Long>): List<MailRecord>
}

data class MailboxExpertSummaryRow(
    val expertContactId: Long,
    val expertName: String?,
    val expertEmail: String,
    val orcidId: String,
    val operatorStatus: String,
    val currentIndexLevel: String,
    val mailCount: Long,
    val pendingCount: Long,
    val receivedCount: Long = 0,
    val sentCount: Long = 0,
    val failedCount: Long = 0,
    val latestEventAt: LocalDateTime
)

data class MailboxRow(
    val source: String,
    val id: Long,
    val expertContactId: Long?,
    val direction: String,
    val mailType: String,
    val senderAccountCode: String?,
    val triggeredBy: String?,
    val matchedQaRuleId: Long?,
    val subject: String?,
    val bodyPreview: String?,
    val sendStatus: String?,
    val sentAt: LocalDateTime?,
    val receivedAt: LocalDateTime?,
    val processStatus: String?,
    val reasonType: String?,
    val expertEmail: String?,
    val expertName: String?,
    val hasAttachment: Long,
    val inboundProcessingId: Long?
)
