package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.campaign.domain.Campaign
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.CampaignRepository
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.ExpertEmailAliasService
import com.weibo.talentintroduction.mail.controller.ConversationInitialCandidateItem
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.Locale

/**
 * 外部非专家邮箱联系人（如企业 GR / HR / 合作方）的轻量建联与隔离服务：
 * - 仅写入 MySQL `expert_contact`，绝不写 ES；
 * - 优先按主邮箱/别名查重复用，绝不覆盖或重复创建已有专家；
 * - 使用独立活动 EXTERNAL_DIRECT、独立前缀 EXT-、currentIndexLevel=EXTERNAL 与 autoReplyEnabled=false，
 *   确保不进入批量冷触达、自动回复、ES 晋级或专家联系人管理列表。
 */
@Service
class ExternalMailContactService(
    private val expertContactRepository: ExpertContactRepository,
    private val campaignRepository: CampaignRepository,
    private val expertEmailAliasService: ExpertEmailAliasService,
    private val mailSenderAccountRepository: MailSenderAccountRepository,
    private val mailboxConversationRepository: MailboxConversationRepository
) {
    companion object {
        const val EXTERNAL_INDEX_LEVEL = "EXTERNAL"
        const val EXTERNAL_CAMPAIGN_CODE = "EXTERNAL_DIRECT"
        const val EXTERNAL_ORCID_PREFIX = "EXT-"
        private const val MAX_NAME_LENGTH = 120

        fun isExternalContact(contact: ExpertContact): Boolean =
            contact.currentIndexLevel == EXTERNAL_INDEX_LEVEL ||
                contact.orcidId.startsWith(EXTERNAL_ORCID_PREFIX)

        fun externalOrcidId(normalizedEmail: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(normalizedEmail.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(19)
            return "$EXTERNAL_ORCID_PREFIX$digest"
        }
    }

    fun findOrCreateExternalContact(
        username: String?,
        rawEmail: String,
        rawName: String?
    ): ConversationInitialCandidateItem {
        MailReadOnlyPolicy.requireAdmin(username)
        val normalizedList = CcRecipientsCodec.normalizeAndValidate(listOf(rawEmail))
        require(normalizedList.size == 1) { "请输入有效的外部邮箱地址" }
        val normalizedEmail = normalizedList.single()
        val displayName = rawName?.trim()?.takeIf { it.isNotEmpty() }
        if (displayName != null) {
            require(displayName.length <= MAX_NAME_LENGTH && displayName.none { it.isISOControl() }) {
                "联系人名称过长或包含非法字符（最多 $MAX_NAME_LENGTH 字符）"
            }
        }

        // 1) 优先查重复用已有专家或已有外部联系人
        expertEmailAliasService.findContactByEmailOrAlias(normalizedEmail)?.let { existing ->
            return toCandidateItem(existing)
        }

        // 2) 创建外部直连联系人（仅写 MySQL，不写 ES）
        val campaignId = resolveExternalCampaignId()
        val orcidId = externalOrcidId(normalizedEmail)
        expertContactRepository.findByCampaignIdAndOrcidId(campaignId, orcidId)?.let { existing ->
            return toCandidateItem(existing)
        }

        val now = LocalDateTime.now()
        val saved = try {
            expertContactRepository.save(
                ExpertContact(
                    campaignId = campaignId,
                    orcidId = orcidId,
                    expertEmail = normalizedEmail,
                    expertName = displayName ?: normalizedEmail,
                    currentStatus = "NEW",
                    autoReplyEnabled = false,
                    currentIndexLevel = EXTERNAL_INDEX_LEVEL,
                    createdAt = now,
                    updatedAt = now
                )
            )
        } catch (_: DuplicateKeyException) {
            expertContactRepository.findByCampaignIdAndOrcidId(campaignId, orcidId)
                ?: expertEmailAliasService.findContactByEmailOrAlias(normalizedEmail)
                ?: throw IllegalStateException("External contact creation race failed for $normalizedEmail")
        }
        return toCandidateItem(saved)
    }

    private fun resolveExternalCampaignId(): Long {
        campaignRepository.findByCampaignCode(EXTERNAL_CAMPAIGN_CODE)?.id?.let { return it }
        val fallbackSenderId = mailSenderAccountRepository
            .findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
            .firstOrNull { it.enabled }?.id
            ?: mailSenderAccountRepository.findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
                .firstOrNull()?.id
            ?: mailSenderAccountRepository.findAll().firstOrNull()?.id
            ?: error("No mail sender account available to initialize EXTERNAL_DIRECT campaign")
        val now = LocalDateTime.now()
        val saved = try {
            campaignRepository.save(
                Campaign(
                    campaignCode = EXTERNAL_CAMPAIGN_CODE,
                    campaignName = "外部直连邮箱会话",
                    description = "收发件箱直接联系的非专家外部邮箱（企业/合作方），不参与自动群发与自动回复",
                    status = "ACTIVE",
                    senderAccountId = fallbackSenderId,
                    createdAt = now,
                    updatedAt = now
                )
            )
        } catch (_: DuplicateKeyException) {
            campaignRepository.findByCampaignCode(EXTERNAL_CAMPAIGN_CODE)
                ?: error("Failed to initialize EXTERNAL_DIRECT campaign")
        }
        return requireNotNull(saved.id) { "EXTERNAL_DIRECT campaign id is null" }
    }

    private fun toCandidateItem(contact: ExpertContact): ConversationInitialCandidateItem {
        val contactId = requireNotNull(contact.id) { "Contact id is required" }
        val activeCodes = mailSenderAccountRepository
            .findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
            .map { it.accountCode }
        val presence = mailboxConversationRepository.contactAnchorPresence(contactId, activeCodes)
        return ConversationInitialCandidateItem(
            contactId = contactId,
            name = contact.expertName,
            email = contact.expertEmail,
            orcid = contact.orcidId,
            currentStatus = contact.currentStatus,
            boundSenderAccountCode = contact.boundSenderAccountCode,
            sentCount = if (presence.hasSentOutbound) 1L else 0L,
            receivedCount = if (presence.hasInbound) 1L else 0L,
            currentIndexLevel = contact.currentIndexLevel
        )
    }
}
