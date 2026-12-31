package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertManualProfileFields
import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreSummary
import com.weibo.talentintroduction.expert.domain.ResearchAbility
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertManualProfileService
import com.weibo.talentintroduction.expert.service.ExpertPriorityScoreService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.mail.repository.AiInboundTriageRepository
import com.weibo.talentintroduction.mail.repository.InboundMailProcessingRepository
import org.springframework.stereotype.Service
import org.springframework.web.util.HtmlUtils
import java.text.Normalizer
import java.time.format.DateTimeFormatter

/**
 * 待处理专家批量 AI 预审与改动项服务（MCP 与 mailbox_bot.py 共用唯一业务入口）。
 *
 * 硬护栏：
 * 1. 绝不发送任何邮件（物理不注入 MailDeliveryService）。
 * 2. 绝不把专家层级修改为有效（APPLICATION）；仅在当前已有 ES 层级（CANDIDATE 等）补充标签。
 * 3. 绝不覆盖人工手写或人工修改过的 ACTIVE 草稿（409 HUMAN_DRAFT_EXISTS）。
 */
@Service
class AiInboundTriageService(
    private val repository: AiInboundTriageRepository,
    private val conversations: MailboxConversationService,
    private val contacts: ExpertContactRepository,
    private val inboundRepository: InboundMailProcessingRepository,
    private val drafts: MailReplyDraftService,
    private val builtins: BuiltinAttachmentService,
    private val meetings: MeetingConfirmationService,
    private val followService: ExpertFollowService,
    private val locationService: ExpertContactLocationService,
    private val expertSearchService: ExpertSearchService,
    private val expertIndexWriterService: ExpertIndexWriterService,
    private val manualProfileService: ExpertManualProfileService? = null,
    private val priorityScoreService: ExpertPriorityScoreService? = null
) {
    private val mailContent = MailContentService()

    fun listPendingForTriage(
        owner: String = MailReadOnlyPolicy.ADMIN_USERNAME,
        limit: Int = DEFAULT_BATCH_LIMIT,
        unprocessedOnly: Boolean = true
    ): PendingAiTriageListResponse {
        requireAdmin(owner)
        val effectiveLimit = limit.coerceIn(1, MAX_BATCH_LIMIT)
        val matched = mutableListOf<PendingAiTriageExpertItem>()
        var unprocessedTotal = 0
        var page = 0
        while (page < MAX_SCAN_PAGES) {
            val pageResp = conversations.listConversations(
                username = owner,
                q = null,
                followed = false,
                repliedOnly = false,
                pendingOnly = true,
                waitingReply = false,
                accountCode = null,
                direction = null,
                startDate = null,
                endDate = null,
                subject = null,
                label = null,
                recipientEmail = null,
                keyword = null,
                page = page,
                size = SCAN_PAGE_SIZE
            )
            if (pageResp.items.isEmpty()) break
            val latestByContact = pageResp.items.mapNotNull { item ->
                val inbound = item.latestInbound ?: return@mapNotNull null
                item to inbound
            }
            val triagedPids = repository.findTriagedProcessingIds(latestByContact.map { it.second.processingId })
            val contactMap = contacts.findAllById(latestByContact.map { it.first.contactId })
                .associateBy { it.id }

            for ((item, inbound) in latestByContact) {
                val hasTriage = inbound.processingId in triagedPids
                val target = MailReplyDraftTarget(
                    contactId = item.contactId,
                    kind = MailReplyDraftKind.INBOUND,
                    processingId = inbound.processingId,
                    accountScope = inbound.accountCode
                )
                val existingDraft = runCatching { drafts.getTarget(owner, target) }.getOrNull()
                val hasHumanActiveDraft = !hasTriage && existingDraft?.state == MailReplyDraftState.ACTIVE
                if (unprocessedOnly && (hasTriage || hasHumanActiveDraft)) {
                    continue
                }
                unprocessedTotal += 1
                if (matched.size < effectiveLimit) {
                    val contact = contactMap[item.contactId]
                    matched += PendingAiTriageExpertItem(
                        item.contactId,
                        item.name ?: contact?.expertName,
                        item.email,
                        contact?.orcidId ?: item.orcid,
                        contact?.currentIndexLevel ?: item.currentIndexLevel ?: "CANDIDATE",
                        contact?.operatorStatus ?: item.operatorStatus ?: "REPLIED",
                        item.progressStatus.name,
                        item.expertTags.orEmpty(),
                        inbound.processingId,
                        inbound.accountCode,
                        inbound.receivedAt,
                        hasTriage
                    )
                }
            }
            if ((page + 1).toLong() * SCAN_PAGE_SIZE >= pageResp.total) break
            page += 1
        }
        return PendingAiTriageListResponse(
            batchLimit = effectiveLimit,
            unprocessedTotal = unprocessedTotal,
            returnedCount = matched.size,
            items = matched
        )
    }

    fun getForConversation(
        owner: String,
        contactId: Long,
        processingId: Long? = null
    ): AiInboundTriageView? {
        requireAdmin(owner)
        if (contactId <= 0) throw AiInboundTriageBadRequestException("INVALID_CONTACT", "非法专家 ID")
        val row = if (processingId != null && processingId > 0) {
            repository.findByContactAndProcessing(contactId, processingId)
        } else {
            repository.findLatestByContact(contactId)
        } ?: return null
        return toView(owner, row)
    }

    fun applyTriage(
        owner: String,
        source: String,
        contactId: Long,
        request: ApplyAiInboundTriageRequest
    ): AiInboundTriageView {
        requireAdmin(owner)
        validateRequest(contactId, request)
        val contact = contacts.findById(contactId).orElseThrow {
            AiInboundTriageNotFoundException("专家联系人不存在：$contactId")
        }
        val inbound = inboundRepository.findById(request.processingId).orElseThrow {
            AiInboundTriageNotFoundException("待处理来信不存在：${request.processingId}")
        }
        if (inbound.expertContactId != contactId) {
            throw AiInboundTriageBadRequestException(
                "PROCESSING_CONTACT_MISMATCH",
                "来信 #${request.processingId} 不属于专家 #$contactId"
            )
        }
        val accountCode = inbound.senderAccountCode.trim()
        if (accountCode.isEmpty() || accountCode == MailSenderAccountService.SIMULATOR_ACCOUNT_CODE) {
            throw AiInboundTriageBadRequestException("INVALID_ACCOUNT", "来信账号不支持创建草稿")
        }

        val target = MailReplyDraftTarget(
            contactId = contactId,
            kind = MailReplyDraftKind.INBOUND,
            processingId = request.processingId,
            accountScope = accountCode
        )
        val previousTriage = repository.findByContactAndProcessing(contactId, request.processingId)
        val currentDraft = drafts.getTarget(owner, target)

        // 1. 先做草稿冲突校验（先校验后写，避免写了标签/状态却在草稿处 409 半截失败）
        if (request.draft != null && currentDraft.state == MailReplyDraftState.ACTIVE) {
            val untouchedAiDraft = previousTriage != null &&
                previousTriage.draftId != null &&
                previousTriage.draftId == currentDraft.id &&
                previousTriage.draftVersion == currentDraft.version
            if (!untouchedAiDraft) {
                throw AiInboundTriageConflictException(
                    "HUMAN_DRAFT_EXISTS",
                    "当前来信已存在人工撰写或人工微调过的草稿（version=${currentDraft.version}），AI 拒绝覆盖"
                )
            }
        }

        // 2. 捕获变更前快照
        val progressBefore = readCurrentProgressStatus(owner, contactId)
        val locationBeforeView = runCatching { locationService.get(contactId) }.getOrNull()?.takeIf { it.configured }
        val locationBeforeLabel = locationBeforeView?.let(::formatLocation)

        // 3. 所在地时区校验与写入（若传入非法国家/时区，在写标签前就抛 400）
        var locationAfterLabel = locationBeforeLabel
        if (request.location != null) {
            val savedLoc = try {
                locationService.save(
                    owner,
                    contactId,
                    SaveContactLocationRequest(
                        countryCode = request.location.countryCode,
                        zoneId = request.location.zoneId
                    )
                )
            } catch (e: IllegalArgumentException) {
                throw AiInboundTriageBadRequestException("INVALID_LOCATION", e.message ?: "所在地或时区配置无效")
            }
            locationAfterLabel = formatLocation(savedLoc)
        }

        // 4. 在专家当前层级打标签（绝不晋升 APPLICATION 有效层级）
        val snapshotExtraTags = buildList {
            if (request.profileSnapshot?.overseasChinese == true) add("海外华人")
            if (request.profileSnapshot?.fullTimeIntent?.trim()?.equals("FULL_TIME", ignoreCase = true) == true) add("愿意全职")
        }
        val (addedTags, skippedTagReason) = applyTagsAtCurrentLevel(contact, request.addTags + snapshotExtraTags)

        // 4.5 可选：非覆盖补全人工档案（职位/科研能力/国家/国籍/中国联系/行业/专长）
        val backfilledFields = applyProfileSnapshotBackfill(owner, contact, request.profileSnapshot)

        // 5. 收发件箱跟进状态变更（不符合要求时强制不标跟进中；已标记 PROVIDED 等不倒退）
        var progressAfter = progressBefore
        if (request.markFollowing && !request.aiReport.qualificationVerdict.unsuitable) {
            if (progressBefore == MailboxProgressStatus.NONE) {
                val res = followService.setProgressStatus(owner, contactId, MailboxProgressStatus.FOLLOWING)
                progressAfter = res.progressStatus
            }
        }

        // 6. 可选写入回复草稿（含内置启明 PDF、日历邀请、推荐发送时间）
        var draftAction = "NONE"
        var savedDraftId: Long? = previousTriage?.draftId
        var savedDraftVersion: Long? = previousTriage?.draftVersion
        var attachedFiles: List<String> = emptyList()
        var calendarFilename: String? = null
        var savedRecTime: MailReplyDraftRecommendedSendTime? = null

        if (request.draft != null) {
            val saved = saveDraftForTriage(owner, contactId, target, currentDraft, request.draft)
            draftAction = if (currentDraft.state == MailReplyDraftState.ACTIVE) "UPDATED" else "CREATED"
            savedDraftId = saved.id
            savedDraftVersion = saved.version
            val ctx = saved.content?.context
            attachedFiles = ctx?.outboundAttachmentDraft?.items.orEmpty().map { it.filename }
            calendarFilename = ctx?.meeting?.takeIf { it.state == "ready" }?.preview?.attachment?.filename
            savedRecTime = ctx?.recommendedSendTime
        }

        val changes = AiTriageChangesSnapshot(
            addedTags = addedTags,
            skippedTagReason = skippedTagReason,
            progressStatusBefore = progressBefore.name,
            progressStatusAfter = progressAfter.name,
            locationBefore = locationBeforeLabel,
            locationAfter = locationAfterLabel,
            draftAction = draftAction,
            attachedFiles = attachedFiles,
            calendarFilename = calendarFilename,
            recommendedSendTime = savedRecTime,
            backfilledProfileFields = backfilledFields
        )

        val computedScore = runCatching {
            priorityScoreService?.recalculateByContactId(
                contactId = contactId,
                source = "AI_TRIAGE",
                actor = owner,
                backfillResearchAbility = true
            )?.summary
        }.getOrNull()

        val row = repository.upsert(
            AiInboundTriageUpsert(
                expertContactId = contactId,
                inboundProcessingId = request.processingId,
                source = source,
                qualificationVerdict = request.aiReport.qualificationVerdict,
                qualificationSummary = request.aiReport.qualificationSummary.trim(),
                profileEvidenceText = request.aiReport.profileEvidenceText?.trim()?.takeIf { it.isNotEmpty() },
                inboundIntentSummary = request.aiReport.inboundIntentSummary.trim(),
                unconfirmedGaps = request.aiReport.unconfirmedGaps.map { it.trim() }.filter { it.isNotEmpty() },
                replyChineseTranslation = request.aiReport.replyChineseTranslation?.trim()?.takeIf { it.isNotEmpty() },
                replyStrategyNote = request.aiReport.replyStrategyNote?.trim()?.takeIf { it.isNotEmpty() },
                changes = changes,
                draftId = savedDraftId,
                draftVersion = savedDraftVersion,
                createdBy = owner
            )
        )
        return toView(
            owner,
            row,
            preloadedDraft = if (request.draft != null) MailReplyDraftDetail(id = savedDraftId, version = savedDraftVersion ?: 0L, state = MailReplyDraftState.ACTIVE, target = target) else currentDraft,
            preloadedScore = computedScore
        )
    }

    private fun applyProfileSnapshotBackfill(
        owner: String,
        contact: ExpertContact,
        snapshot: AiTriageProfileSnapshotInput?
    ): List<String> {
        if (snapshot == null || contact.currentIndexLevel == "EXTERNAL" || contact.orcidId.isBlank() || contact.orcidId.startsWith("EXT-")) {
            return emptyList()
        }
        val svc = manualProfileService ?: return emptyList()
        val rawAbility = snapshot.researchAbility?.trim()?.takeIf { it.isNotEmpty() }
        if (rawAbility != null && ResearchAbility.values().none { it.name.equals(rawAbility, ignoreCase = true) }) {
            throw AiInboundTriageBadRequestException("INVALID_RESEARCH_ABILITY", "科研能力枚举无效：$rawAbility")
        }
        val updates = linkedMapOf<com.weibo.talentintroduction.expert.domain.ExpertManualProfileField, String>()
        snapshot.sourceCountry?.trim()?.takeIf { it.isNotEmpty() }?.let { updates[ExpertManualProfileFields.SOURCE_COUNTRY] = it }
        snapshot.nationality?.trim()?.takeIf { it.isNotEmpty() }?.let { updates[ExpertManualProfileFields.NATIONALITY] = it }
        snapshot.professionalTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { updates[ExpertManualProfileFields.PROFESSIONAL_TITLE] = it }
        rawAbility?.let { updates[ExpertManualProfileFields.RESEARCH_ABILITY] = it.uppercase() }
        snapshot.chinaConnections?.trim()?.takeIf { it.isNotEmpty() }?.let { updates[ExpertManualProfileFields.CHINA_CONNECTIONS] = it }
        snapshot.industry?.trim()?.takeIf { it.isNotEmpty() }?.let { updates[ExpertManualProfileFields.INDUSTRY] = it }
        snapshot.technicalExpertise?.trim()?.takeIf { it.isNotEmpty() }?.let { updates[ExpertManualProfileFields.TECHNICAL_EXPERTISE] = it }
        if (updates.isEmpty()) return emptyList()
        return runCatching {
            svc.backfillEmptyFields(ExpertIdNormalizer.normalize(contact.orcidId), updates, owner)
        }.getOrDefault(emptyList())
    }

    private fun applyTagsAtCurrentLevel(contact: ExpertContact, rawTags: List<String>): Pair<List<String>, String?> {
        val cleaned = rawTags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return emptyList<String>() to null
        if (cleaned.size > 12 || cleaned.any { it.length > 64 || it.any(Char::isISOControl) }) {
            throw AiInboundTriageBadRequestException("INVALID_TAGS", "标签最多 12 个且单个不超过 64 字符")
        }
        if (contact.currentIndexLevel == "EXTERNAL" || contact.orcidId.isBlank() || contact.orcidId.startsWith("EXT-")) {
            return emptyList<String>() to "外部联系人无 ES 画像，已跳过打标签"
        }
        val level = ExpertIndexLevel.values().firstOrNull { it.name == contact.currentIndexLevel }
            ?: return emptyList<String>() to "专家当前层级 ${contact.currentIndexLevel} 不支持 ES 打标签"
        val profile = runCatching { expertSearchService.findByOrcidId(contact.orcidId, level) }.getOrNull()
            ?: return emptyList<String>() to "在 ${level.name} 层未查到专家 ES 文档，已跳过打标签"
        val existing = profile.tags.orEmpty().map { it.trim() }.toSet()
        val docId = profile.esDocId ?: contact.orcidId
        val added = mutableListOf<String>()
        for (tag in cleaned) {
            if (tag in existing) continue
            if (expertIndexWriterService.addTag(docId, tag, level)) {
                added += tag
            }
        }
        return added to null
    }

    private fun saveDraftForTriage(
        owner: String,
        contactId: Long,
        target: MailReplyDraftTarget,
        currentDraft: MailReplyDraftDetail,
        draftInput: AiTriageDraftInput
    ): MailReplyDraftDetail {
        val cleanSubject = draftInput.subject.trim()
        val normalizedBody = mailContent.normalizeManualTextLineBreaks(draftInput.body.trim())
        if (cleanSubject.isEmpty() || cleanSubject.codePointCount(0, cleanSubject.length) > 255 || cleanSubject.any(Char::isISOControl)) {
            throw AiInboundTriageBadRequestException("INVALID_SUBJECT", "草稿主题不能为空且最多 255 字符")
        }
        if (normalizedBody.isEmpty() || normalizedBody.length > 50_000) {
            throw AiInboundTriageBadRequestException("INVALID_BODY", "草稿正文不能为空且不超过 50000 字符")
        }

        val existingCtx = currentDraft.content?.context?.takeIf { currentDraft.state == MailReplyDraftState.ACTIVE }
            ?: MailReplyDraftContext()
        val existingAttachments = existingCtx.outboundAttachmentDraft?.items.orEmpty()
        val wantQiming = draftInput.attachQiming
            ?: QIMING_PDF_REGEX.containsMatchIn(normalizedBody)
        val newAttachmentItems = buildList {
            addAll(existingAttachments)
            if (wantQiming && existingAttachments.none { it.filename.equals(QIMING_PDF_NAME, ignoreCase = true) }) {
                val uploaded = builtins.add(contactId, QIMING_BUILTIN_ID, owner)
                add(
                    MailReplyDraftAttachmentItem(
                        key = uploaded.id,
                        state = "ready",
                        id = uploaded.id,
                        filename = uploaded.filename,
                        contentType = uploaded.contentType,
                        byteLength = uploaded.byteLength,
                        sha256 = uploaded.sha256
                    )
                )
            }
        }
        val attachmentDraft = MailReplyDraftAttachments(
            revision = (existingCtx.outboundAttachmentDraft?.revision ?: 0L) + if (newAttachmentItems.size != existingAttachments.size) 1L else 0L,
            items = newAttachmentItems
        )

        val content = if (draftInput.meeting != null) {
            val mode = draftInput.meeting.mode.trim().ifEmpty { "replace" }
            if (mode != "replace" && mode != "append") {
                throw AiInboundTriageBadRequestException("INVALID_MEETING", "会议模式仅支持 replace 或 append")
            }
            val preview = try {
                meetings.preview(
                    target.processingId,
                    MeetingPreviewRequest(
                        contactId = contactId,
                        senderAccountCode = target.accountScope.ifBlank { null },
                        meeting = MeetingInput(
                            zoneId = draftInput.meeting.zoneId.trim(),
                            startLocal = draftInput.meeting.startLocal.trim(),
                            endLocal = draftInput.meeting.endLocal.trim(),
                            zoomUrl = draftInput.meeting.zoomUrl.trim(),
                            generatedAt = ""
                        )
                    )
                )
            } catch (e: IllegalArgumentException) {
                throw AiInboundTriageBadRequestException("INVALID_MEETING", e.message ?: "会议参数无效")
            }
            val blockHtml = """<div class="meeting-body-block" data-meeting-block="true">${preview.htmlBody}</div>"""
            val meetingObj = MailReplyDraftMeeting(
                input = MailReplyDraftMeetingInput(
                    zoneId = preview.meeting.zoneId,
                    startLocal = preview.meeting.startLocal,
                    endLocal = preview.meeting.endLocal,
                    zoomUrl = preview.meeting.zoomUrl,
                    generatedAt = preview.meeting.generatedAt
                ),
                preview = MailReplyDraftMeetingPreview(
                    htmlBody = preview.htmlBody,
                    textBody = preview.textBody,
                    attachment = MailReplyDraftCalendarAttachment(
                        filename = preview.attachment.filename,
                        contentType = preview.attachment.contentType,
                        icsText = preview.attachment.icsText,
                        byteLength = preview.attachment.byteLength.toLong(),
                        sha256 = preview.attachment.sha256,
                        semanticSha256 = preview.attachment.semanticSha256
                    ),
                    startUtc = preview.startUtc,
                    endUtc = preview.endUtc,
                    meetingTime = preview.meetingTime,
                    chinaTime = preview.chinaTime,
                    durationMinutes = preview.durationMinutes
                ),
                blockHtml = blockHtml,
                blockText = normalizeMeetingText(preview.textBody),
                state = "ready",
                revision = (existingCtx.meeting?.revision ?: 0L) + 1L
            )
            val finalText = if (mode == "append") "$normalizedBody\n\n${preview.textBody.trim()}" else preview.textBody
            val finalHtml = if (mode == "append") "${plainTextToMailboxHtml(normalizedBody)}<br>$blockHtml" else blockHtml
            MailReplyDraftContent(
                subject = cleanSubject,
                html = finalHtml,
                text = finalText,
                context = existingCtx.copy(
                    qa = null,
                    followUpAnchorMailRecordId = null,
                    meeting = meetingObj,
                    meetingAccountCode = preview.resolvedAccountCode,
                    recommendedSendTime = draftInput.recommendedSendTime,
                    outboundAttachmentDraft = attachmentDraft
                )
            )
        } else {
            MailReplyDraftContent(
                subject = cleanSubject,
                html = plainTextToMailboxHtml(normalizedBody),
                text = normalizedBody,
                context = existingCtx.copy(
                    qa = null,
                    recommendedSendTime = draftInput.recommendedSendTime,
                    outboundAttachmentDraft = attachmentDraft
                )
            )
        }

        val reopen = currentDraft.state != null && currentDraft.state != MailReplyDraftState.ACTIVE
        val saveReq = MailReplyDraftSaveRequest(
            expectedVersion = currentDraft.version,
            content = content,
            reopen = reopen
        )
        return drafts.save(owner, target, saveReq)
    }

    private fun readCurrentProgressStatus(owner: String, contactId: Long): MailboxProgressStatus =
        repository.readProgressStatus(owner, contactId)

    private fun toView(
        owner: String,
        row: AiInboundTriageRow,
        preloadedDraft: MailReplyDraftDetail? = null,
        preloadedScore: ExpertPriorityScoreSummary? = null
    ): AiInboundTriageView {
        val modifiedByHuman = if (row.draftId == null || row.draftVersion == null) {
            false
        } else {
            val current = preloadedDraft ?: runCatching {
                val inbound = inboundRepository.findById(row.inboundProcessingId).orElse(null)
                if (inbound != null) {
                    drafts.getTarget(
                        owner,
                        MailReplyDraftTarget(
                            contactId = row.expertContactId,
                            kind = MailReplyDraftKind.INBOUND,
                            processingId = row.inboundProcessingId,
                            accountScope = inbound.senderAccountCode
                        )
                    )
                } else null
            }.getOrNull()
            current != null && (current.id != row.draftId || current.version > row.draftVersion)
        }
        val scoreSummary = preloadedScore ?: runCatching {
            priorityScoreService?.getDetailByContactId(row.expertContactId)?.summary
        }.getOrNull()
        return AiInboundTriageView(
            id = row.id,
            contactId = row.expertContactId,
            processingId = row.inboundProcessingId,
            source = row.source,
            qualificationVerdict = row.qualificationVerdict,
            qualificationSummary = row.qualificationSummary,
            profileEvidenceText = row.profileEvidenceText,
            inboundIntentSummary = row.inboundIntentSummary,
            unconfirmedGaps = row.unconfirmedGaps,
            replyChineseTranslation = row.replyChineseTranslation,
            replyStrategyNote = row.replyStrategyNote,
            changes = row.changes,
            draftId = row.draftId,
            draftVersion = row.draftVersion,
            draftModifiedByHuman = modifiedByHuman,
            createdBy = row.createdBy,
            createdAt = row.createdAt.format(ISO),
            updatedAt = row.updatedAt.format(ISO),
            priorityScore = scoreSummary
        )
    }

    private fun validateRequest(contactId: Long, request: ApplyAiInboundTriageRequest) {
        if (contactId <= 0 || request.processingId <= 0) {
            throw AiInboundTriageBadRequestException("INVALID_ID", "contactId 与 processingId 必须为正整数")
        }
        val summary = request.aiReport.qualificationSummary.trim()
        if (summary.isEmpty() || summary.length > 1000) {
            throw AiInboundTriageBadRequestException("INVALID_REPORT", "qualificationSummary 不能为空且不超过 1000 字符")
        }
        val intent = request.aiReport.inboundIntentSummary.trim()
        if (intent.isEmpty() || intent.length > 20_000) {
            throw AiInboundTriageBadRequestException("INVALID_REPORT", "inboundIntentSummary 不能为空")
        }
        request.aiReport.replyStrategyNote?.let {
            if (it.trim().length > 1000) {
                throw AiInboundTriageBadRequestException("INVALID_REPORT", "replyStrategyNote 不超过 1000 字符")
            }
        }
    }

    private fun requireAdmin(owner: String?) {
        if (owner != MailReadOnlyPolicy.ADMIN_USERNAME) {
            throw AiInboundTriageException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN", "仅管理员可执行 AI 预审操作")
        }
    }

    private fun formatLocation(view: ContactLocationView): String {
        val zone = view.effectiveZoneId ?: view.zoneId
        return if (!zone.isNullOrBlank()) "${view.countryLabel ?: view.countryCode} ($zone)"
        else (view.countryLabel ?: view.countryCode ?: "")
    }

    companion object {
        const val DEFAULT_BATCH_LIMIT = 10
        const val MAX_BATCH_LIMIT = 20
        private const val SCAN_PAGE_SIZE = 50
        private const val MAX_SCAN_PAGES = 10
        private const val QIMING_BUILTIN_ID = "qiming-program-information-v1"
        private const val QIMING_PDF_NAME = "Qiming_Program_Information.pdf"
        private val QIMING_PDF_REGEX = Regex("(?i)\\bQiming_Program_Information\\.pdf\\b")
        private val BARE_URL_REGEX = Regex("https?://[^\\s<>\"']+")
        private val PARAGRAPH_SPLIT_REGEX = Regex("\\n\\s*\\n")
        private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME

        fun plainTextToMailboxHtml(normalizedPlain: String): String {
            val trimmed = normalizedPlain.trim()
            if (trimmed.isEmpty()) return ""
            val paragraphs = PARAGRAPH_SPLIT_REGEX.split(trimmed)
            val rendered = paragraphs.map { paragraph ->
                var escaped = HtmlUtils.htmlEscape(paragraph.trim(), "UTF-8").replace("\n", "<br>")
                val urls = BARE_URL_REGEX.findAll(paragraph).map { it.value }.distinct().sortedByDescending { it.length }
                for (url in urls) {
                    val escapedUrl = HtmlUtils.htmlEscape(url, "UTF-8")
                    escaped = escaped.replace(escapedUrl, """<a href="$escapedUrl">$escapedUrl</a>""")
                }
                escaped
            }
            return "<div>${rendered.joinToString("<br><br>")}</div>"
        }

        private fun normalizeMeetingText(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFKC)
                .replace('\u00a0', ' ')
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .split('\n')
                .map { it.replace(Regex("[ \t\u000c\u000b]+"), " ").trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
    }
}
