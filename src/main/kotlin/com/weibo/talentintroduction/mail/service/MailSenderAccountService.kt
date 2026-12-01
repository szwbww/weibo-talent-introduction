package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.campaign.repository.CampaignRepository
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.LocalDateTime

@Service
class MailSenderAccountService(
    private val repository: MailSenderAccountRepository,
    private val selfCheckService: SenderAccountSelfCheckService,
    private val smtpSenderFactory: SmtpSenderFactory,
    private val warmup: SenderWarmupService,
    private val connectivityService: MailAccountConnectivityService,
    private val campaignRepository: CampaignRepository,
    private val expertContactRepository: ExpertContactRepository
) {
    fun listAccounts(): List<MailSenderAccount> =
        repository.findAllByOrderByAccountCodeAsc()

    fun bindingCountsByAccount(): Map<String, Long> =
        expertContactRepository.countBindingsByAccount()
            .associate { it.accountCode to it.boundCount }

    fun effectiveDailyLimitFor(account: MailSenderAccount): Int =
        warmup.effectiveDailyLimit(account)

    fun getEnabledAccount(accountCode: String): MailSenderAccount =
        repository.findByAccountCodeAndEnabledTrue(accountCode)
            ?: error("Enabled mail sender account not found: $accountCode")

    fun getAccount(accountCode: String): MailSenderAccount =
        repository.findByAccountCode(accountCode)
            ?: error("Mail sender account not found: $accountCode")

    fun listEnabledAccounts(): List<MailSenderAccount> =
        repository.findAllByEnabledTrue()

    /**
     * I-1：物理轮询列表只含独立收件箱主账号（`inbound_mailbox_code IS NULL`）。
     * 共享组内的别名账号不再进入轮询——同一物理邮箱每次检查只登录一次。
     * `enabled` 与收信无关，禁用账号照旧返回。
     */
    fun listAutoReceiveAccounts(): List<MailSenderAccount> =
        repository.findAllByAccountCodeNot(SIMULATOR_ACCOUNT_CODE)
            .filter { it.inboundMailboxCode == null }

    fun getReceiveAccount(accountCode: String): MailSenderAccount {
        val account = repository.findByAccountCode(accountCode)
            ?: error("Mail sender account not found: $accountCode")
        if (account.accountCode == SIMULATOR_ACCOUNT_CODE) {
            error("Mail sender account is not allowed for receive: $accountCode")
        }
        return account
    }

    fun getAutoReceiveAccount(accountCode: String): MailSenderAccount =
        resolveInboundOwner(getReceiveAccount(accountCode))

    /**
     * I-1：把逻辑账号解析为其物理收件箱主账号（自身即独立收件箱时原样返回）。
     * 单层关系由 [requireValidInboundMailbox] 保证，故只跟随一级。
     */
    fun resolveInboundOwner(account: MailSenderAccount): MailSenderAccount {
        val ownerCode = account.inboundMailboxCode ?: return account
        return repository.findByAccountCode(ownerCode)
            ?: error("Mail sender account not found: $ownerCode")
    }

    fun getAutoReceiveAccountOrNull(accountCode: String): MailSenderAccount? =
        try {
            getAutoReceiveAccount(accountCode)
        } catch (_: Exception) {
            null
        }

    fun getManualSendAccount(accountCode: String): MailSenderAccount {
        val account = repository.findByAccountCode(accountCode)
            ?: error("Mail sender account not found: $accountCode")
        if (account.accountCode == SIMULATOR_ACCOUNT_CODE) {
            error("Mail sender account is not allowed for manual send: $accountCode")
        }
        return account
    }

    fun createAccount(command: MailSenderAccountCreateCommand): MailSenderAccount {
        require(command.accountCode.isNotBlank()) { "accountCode is required" }
        require(command.senderEmail.isNotBlank()) { "senderEmail is required" }
        require(command.smtpHost.isNotBlank()) { "smtpHost is required" }
        require(command.strategyWeight > 0) { "strategyWeight must be positive" }
        require(command.dailySendLimit > 0) { "dailySendLimit must be positive" }
        require(!repository.existsByAccountCode(command.accountCode)) {
            "Mail sender account already exists: ${command.accountCode}"
        }
        require(command.smtpPassword.isNotBlank()) { "smtpPassword is required" }

        val inboundMailboxCode = normalizeInboundMailboxCode(command.inboundMailboxCode)
        if (inboundMailboxCode == null) {
            requireImapConfig(command.imapHost, command.imapPort, command.imapUsername, command.imapPassword)
        }
        requireValidInboundMailbox(
            accountCode = command.accountCode,
            inboundMailboxCode = inboundMailboxCode,
            senderEmail = command.senderEmail
        )

        return repository.save(
            command.toDomain().copy(enabled = false, inboundMailboxCode = inboundMailboxCode)
        )
    }

    fun updateAccount(accountCode: String, command: MailSenderAccountUpdateCommand): MailSenderAccount {
        val existing = getAccount(accountCode)
        require(command.strategyWeight > 0) { "strategyWeight must be positive" }
        require(command.dailySendLimit > 0) { "dailySendLimit must be positive" }
        require(command.todaySentCount >= 0) { "todaySentCount must not be negative" }
        require(command.todaySentCount <= command.dailySendLimit) {
            "todaySentCount must not exceed dailySendLimit"
        }

        val inboundMailboxCode = normalizeInboundMailboxCode(command.inboundMailboxCode)
        requireValidInboundMailbox(
            accountCode = accountCode,
            inboundMailboxCode = inboundMailboxCode,
            senderEmail = command.senderEmail
        )

        val smtpPassword = if (command.smtpPassword.isNullOrBlank()) {
            existing.smtpPassword
        } else {
            command.smtpPassword
        }
        val imapPassword = if (command.imapPassword.isNullOrBlank()) {
            existing.imapPassword
        } else {
            command.imapPassword
        }
        // Disabled IMAP inputs are omitted by the browser; retain the account's own settings.
        val imapHost = command.imapHost ?: existing.imapHost
        val imapPort = command.imapPort ?: existing.imapPort
        val imapUsername = command.imapUsername ?: existing.imapUsername
        if (inboundMailboxCode == null) {
            requireImapConfig(imapHost, imapPort, imapUsername, imapPassword)
        }

        if (!existing.enabled && command.enabled) {
            requireConnectivityPassed(accountCode)
        }

        warmup.validateWarmupStepsJson(command.warmupStepsJson)
        val warmupStartedAt = parseWarmupStartedAt(command.warmupStartedAt)

        val updated = repository.save(
            existing.copy(
                senderEmail = command.senderEmail,
                senderName = command.senderName,
                senderTitle = command.senderTitle,
                senderDisplayName = command.senderDisplayName,
                teamName = command.teamName,
                countryName = command.countryName,
                inboundMailboxCode = inboundMailboxCode,
                smtpHost = command.smtpHost,
                smtpPort = command.smtpPort,
                smtpUsername = command.smtpUsername,
                smtpPassword = smtpPassword,
                imapHost = imapHost,
                imapPort = imapPort,
                imapUsername = imapUsername,
                imapPassword = imapPassword,
                strategyWeight = command.strategyWeight,
                dailySendLimit = command.dailySendLimit,
                todaySentCount = command.todaySentCount,
                enabled = command.enabled,
                warmupEnabled = command.warmupEnabled,
                warmupStartedAt = warmupStartedAt,
                warmupStepsJson = command.warmupStepsJson?.trim()?.takeIf { it.isNotEmpty() }
            )
        )
        smtpSenderFactory.evict(accountCode)
        return updated
    }

    fun setEnabled(accountCode: String, enabled: Boolean): MailSenderAccount {
        if (enabled) {
            requireConnectivityPassed(accountCode)
        }
        val existing = getAccount(accountCode)
        val updated = repository.save(existing.copy(enabled = enabled))
        if (!enabled) {
            smtpSenderFactory.evict(accountCode)
        }
        return updated
    }

    fun deleteAccount(accountCode: String) {
        val account = getAccount(accountCode)
        if (account.accountCode == SIMULATOR_ACCOUNT_CODE) {
            throw IllegalStateException("模拟器账号不可删除")
        }
        val children = childrenOf(accountCode)
        if (children.isNotEmpty()) {
            throw IllegalStateException(
                "该账号是 ${children.size} 个账号的共享收件箱主账号，无法删除：" +
                    children.joinToString("、") { it.accountCode }
            )
        }
        val accountId = account.id ?: error("Mail sender account id is null: $accountCode")
        if (campaignRepository.existsBySenderAccountId(accountId)) {
            throw IllegalStateException("该账号已被活动引用，无法删除")
        }
        smtpSenderFactory.evict(accountCode)
        repository.deleteById(accountId)
    }

    fun resetTodaySentCount(accountCode: String): MailSenderAccount {
        val existing = getAccount(accountCode)
        return repository.save(existing.copy(todaySentCount = 0))
    }

    /**
     * 每日重置：清零 todaySentCount + 解除限额暂停。
     * 由定时任务调用。
     */
    @Transactional
    fun resetDailyCounts(): DailyResetResult {
        val todayStart = LocalDate.now().atStartOfDay()
        val countReset = repository.resetDailyCountsBeforeDate(todayStart)
        val pauseResumed = repository.resumeDailyLimitPausedAccounts()
        return DailyResetResult(countReset = countReset, pauseResumed = pauseResumed)
    }

    fun pauseAutoSend(accountCode: String, reason: String) {
        repository.pauseAutoSend(accountCode, reason, java.time.LocalDateTime.now())
    }

    fun resumeAutoSend(accountCode: String) {
        repository.resumeAutoSend(accountCode)
        selfCheckService.invalidate(accountCode)
    }

    fun selectAccountForSending(): MailSenderAccount =
        repository.findAllByEnabledTrue()
            .filter { isSendable(it) }
            .maxWithOrNull(compareBy<MailSenderAccount> { selectionScore(it) }.thenBy { it.id ?: 0L })
            ?: error("No available mail sender account")

    fun selectAccountForManualSending(): MailSenderAccount =
        repository.findAllByAccountCodeNot(SIMULATOR_ACCOUNT_CODE)
            .filter { isManualSendable(it) }
            .maxWithOrNull(compareBy<MailSenderAccount> { selectionScore(it) }.thenBy { it.id ?: 0L })
            ?: error("No available mail sender account for manual send")

    fun listSendableAccounts(ignoreWarmup: Boolean = false): List<MailSenderAccount> =
        repository.findAllByEnabledTrue().filter { isSendable(it, ignoreWarmup) }

    fun listManualSendableAccounts(): List<MailSenderAccount> =
        repository.findAllByAccountCodeNot(SIMULATOR_ACCOUNT_CODE)
            .filter { isManualSendable(it) }
            .sortedBy { it.accountCode }

    fun remainingDailyCapacity(ignoreWarmup: Boolean = false): Int =
        listEnabledAccounts()
            .filter { it.accountCode != SIMULATOR_ACCOUNT_CODE && !it.autoSendPaused }
            .sumOf { warmup.remainingCapacity(it, ignoreWarmup = ignoreWarmup) }

    fun warmupActiveCount(): Int =
        listEnabledAccounts()
            .filter { it.accountCode != SIMULATOR_ACCOUNT_CODE && !it.autoSendPaused }
            .count { warmup.isWarmupActive(it) }

    fun todayTotalCapacity(): Int =
        listEnabledAccounts()
            .filter { it.accountCode != SIMULATOR_ACCOUNT_CODE && !it.autoSendPaused }
            .sumOf { warmup.effectiveDailyLimit(it) }

    private fun isSendable(account: MailSenderAccount, ignoreWarmup: Boolean = false): Boolean =
        account.enabled &&
            !account.autoSendPaused &&
            account.todaySentCount < warmup.effectiveDailyLimit(account, ignoreWarmup = ignoreWarmup) &&
            account.accountCode != SIMULATOR_ACCOUNT_CODE

    private fun isManualSendable(account: MailSenderAccount): Boolean =
        account.enabled &&
            account.accountCode != SIMULATOR_ACCOUNT_CODE

    private fun selectionScore(account: MailSenderAccount): Double {
        val effectiveLimit = warmup.effectiveDailyLimit(account)
        val remainingRatio = (effectiveLimit - account.todaySentCount).toDouble() / effectiveLimit
        return account.strategyWeight * remainingRatio
    }

    /**
     * I-1 单层共享收件箱校验：主账号必须存在、非模拟器、自身为独立收件箱
     * （inbound_mailbox_code IS NULL），且不得是当前账号；已有关联子账号的主账号
     * 不能再归属到别的收件箱。`sender_email` 没有全局唯一约束，故按归属组
     * （主账号代码，或自身账号代码）做大小写无关的邮箱冲突校验。
     */
    private fun requireValidInboundMailbox(
        accountCode: String,
        inboundMailboxCode: String?,
        senderEmail: String
    ) {
        if (inboundMailboxCode != null) {
            require(inboundMailboxCode != accountCode) { "共享收件箱主账号不能指向自己：$accountCode" }
            val children = childrenOf(accountCode)
            require(children.isEmpty()) {
                "该账号已是 ${children.size} 个账号的共享收件箱主账号，不能再归属到其他收件箱：" +
                    children.joinToString("、") { it.accountCode }
            }
            val owner = repository.findByAccountCode(inboundMailboxCode)
                ?: throw IllegalArgumentException("共享收件箱主账号不存在：$inboundMailboxCode")
            require(owner.accountCode != SIMULATOR_ACCOUNT_CODE) {
                "模拟器账号不能作为共享收件箱主账号：$inboundMailboxCode"
            }
            require(owner.inboundMailboxCode == null) {
                "共享收件箱只允许单层关联：$inboundMailboxCode 已是 ${owner.inboundMailboxCode} 的收件箱"
            }
        }
        val group = inboundMailboxCode ?: accountCode
        val email = senderEmail.trim()
        val conflict = repository.findAllByOrderByAccountCodeAsc().any { candidate ->
            candidate.accountCode != accountCode &&
                (candidate.inboundMailboxCode ?: candidate.accountCode) == group &&
                candidate.senderEmail.trim().equals(email, ignoreCase = true)
        }
        require(!conflict) { "同一共享收件箱组内发信邮箱不能重复：$email" }
    }

    /** 以 accountCode 为共享收件箱主账号的账号（I-1：单层、不级联）。 */
    private fun childrenOf(accountCode: String): List<MailSenderAccount> =
        repository.findAllByOrderByAccountCodeAsc().filter { it.inboundMailboxCode == accountCode }

    private fun normalizeInboundMailboxCode(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }

    private fun requireImapConfig(host: String, port: Int, username: String, password: String) {
        require(host.isNotBlank()) { "独立收件箱必须填写 IMAP 服务器（imapHost）" }
        require(port in 1..65535) { "IMAP 端口必须在 1–65535 之间" }
        require(username.isNotBlank()) { "独立收件箱必须填写 IMAP 用户名（imapUsername）" }
        require(password.isNotBlank()) { "独立收件箱必须填写 IMAP 授权码（imapPassword）" }
    }

    private fun requireConnectivityPassed(accountCode: String) {
        val result = connectivityService.testAccount(accountCode)
        if (!result.passed) {
            throw IllegalStateException(
                "连通性测试未通过: SMTP=${result.smtp.message}, IMAP=${result.imap.message}"
            )
        }
    }

    private fun parseWarmupStartedAt(value: String?): LocalDateTime? {
        if (value.isNullOrBlank()) {
            return null
        }
        return try {
            LocalDateTime.parse(value.trim())
        } catch (_: Exception) {
            throw IllegalArgumentException("warmupStartedAt must be an ISO-8601 datetime")
        }
    }

    companion object {
        const val SIMULATOR_ACCOUNT_CODE = "SIMULATOR_NOOP"
    }
}

data class DailyResetResult(val countReset: Int, val pauseResumed: Int)

data class MailSenderAccountCreateCommand(
    val accountCode: String,
    val senderEmail: String,
    val senderName: String,
    val senderTitle: String?,
    val senderDisplayName: String?,
    val teamName: String?,
    val countryName: String?,
    /**
     * 共享收件箱主账号代码（I-1）：null/空 = 独立收件箱（本账号）。
     * 关联不修改 sender_email、SMTP/IMAP 凭据、enabled 或发信计数。
     */
    val inboundMailboxCode: String? = null,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpUsername: String,
    val smtpPassword: String,
    val imapHost: String,
    val imapPort: Int,
    val imapUsername: String,
    val imapPassword: String,
    val strategyWeight: Int = 100,
    val dailySendLimit: Int = 100,
    val enabled: Boolean = true
) {
    fun toDomain(): MailSenderAccount {
        val now = LocalDateTime.now()
        return MailSenderAccount(
            accountCode = accountCode,
            senderEmail = senderEmail,
            senderName = senderName,
            senderTitle = senderTitle,
            senderDisplayName = senderDisplayName,
            teamName = teamName,
            countryName = countryName,
            inboundMailboxCode = inboundMailboxCode,
            smtpHost = smtpHost,
            smtpPort = smtpPort,
            smtpUsername = smtpUsername,
            smtpPassword = smtpPassword,
            imapHost = imapHost,
            imapPort = imapPort,
            imapUsername = imapUsername,
            imapPassword = imapPassword,
            strategyWeight = strategyWeight,
            dailySendLimit = dailySendLimit,
            enabled = enabled,
            createdAt = now,
            updatedAt = now
        )
    }
}

data class MailSenderAccountUpdateCommand(
    val senderEmail: String,
    val senderName: String,
    val senderTitle: String?,
    val senderDisplayName: String?,
    val teamName: String?,
    val countryName: String?,
    /** 共享收件箱主账号代码（I-1）：null/空 = 独立收件箱（本账号）。 */
    val inboundMailboxCode: String? = null,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpUsername: String,
    val smtpPassword: String?,
    val imapHost: String? = null,
    val imapPort: Int? = null,
    val imapUsername: String? = null,
    val imapPassword: String?,
    val strategyWeight: Int,
    val dailySendLimit: Int,
    val todaySentCount: Int,
    val enabled: Boolean,
    val warmupEnabled: Boolean? = null,
    val warmupStartedAt: String? = null,
    val warmupStepsJson: String? = null
)
