package com.weibo.talentintroduction.discovery.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.weibo.talentintroduction.config.CandidateQualityGateProperties
import com.weibo.talentintroduction.discovery.domain.*
import com.weibo.talentintroduction.discovery.repository.DiscoveryVerificationRepository
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.service.OutreachTargetSafetyRules
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.LocalDate
import java.time.Period
import java.time.ZoneOffset

/** Loaded absence is a value; null at the policy boundary means not loaded. No network or writes.
 * Explicit contexts also carry commit's authoritative staged row; business reads use findContexts.
 */
data class VerificationAdmissionContext(
    val docId: String,
    val profile: ExpertProfile,
    val items: List<VerificationItem>
) {
    val managed: Boolean get() = items.any { it.policyVersion == VerificationMode.ENFORCE.policyVersion }
}

/** Persisted input to the pure rules, separate from worker pagination progress. */
data class VerificationAdmissionEvidence(
    val evidence: List<VerificationEvidence>,
    val search: ApolloSearchEvidence? = null,
    val schemaVersion: Int = 1,
    val institutionNormalization: InstitutionNormalization? = null,
    val ruleVersion: Int = 0,
    val executionContext: VerificationExecutionContext? = null,
    val apolloAccessFailure: String? = null,
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val resolvedAuthor: ResolvedWorkAuthor? = null
) {
    init { require(schemaVersion == 1) }
}

@Service
class DiscoveryVerificationAdmissionGate(
    private val repository: DiscoveryVerificationRepository,
    private val rules: DiscoveryVerificationRules,
    private val classificationService: com.weibo.talentintroduction.expert.service.ExpertClassificationService =
        com.weibo.talentintroduction.expert.service.ExpertClassificationService(),
    private val qualityGate: CandidateQualityGateProperties = CandidateQualityGateProperties(),
    private val clock: Clock = Clock.systemUTC()
) {
    fun findContext(docId: String, profile: ExpertProfile): VerificationAdmissionContext =
        findContexts(mapOf(docId to profile)).getValue(docId)

    fun findContexts(keys: Map<String, ExpertProfile>): Map<String, VerificationAdmissionContext> {
        require(keys.size <= 500)
        val items = repository.findItemsByDocIds(keys.keys).filter {
            it.reviewEpoch == 0L || it.policyVersion == VerificationMode.ENFORCE.policyVersion && it.admissionRevision != null
        }.groupBy { it.expertDocId }
        return keys.mapValues { (docId, profile) -> VerificationAdmissionContext(docId, profile, items[docId].orEmpty()) }
    }

    fun evaluateManaged(baseAutomatic: AutomaticAdmissionResult, context: VerificationAdmissionContext): AutomaticAdmissionResult {
        if (!context.managed || baseAutomatic.status == DiscoveryAdmissionStatus.LEGACY_APPROVED) return baseAutomatic
        fun buildResult(codes: List<String>, replaced: Set<String> = REPLACED_CODES): AutomaticAdmissionResult {
            val blockers = baseAutomatic.blockingReasons.filterNot { it.code in replaced }.toMutableList()
            blockers += codes.map { code ->
                val label = when (code) {
                    "RND_SERVICE_ONLY" -> "仅有服务性工作"
                    "RND_OUT_OF_SCOPE" -> "不在研发范围内"
                    "JUNIOR_OR_INELIGIBLE_ACADEMIC_TITLE" -> "初级或不符合要求的高校职称"
                    "MAINLAND_CHINA_TARGET" -> "现任单位位于中国大陆"
                    "LOCATION_EXCLUDED" -> "现任单位位于排除地区"
                    "NO_DOCTORAL_DEGREE" -> "学历未达博士"
                    else -> code
                }
                AdmissionReason(code, label, "verification", null, "有效身份与资格证据", "discovery_verification_item")
            }
            return baseAutomatic.copy(
                status = if (blockers.isEmpty()) DiscoveryAdmissionStatus.AUTO_PASSED else DiscoveryAdmissionStatus.NEEDS_REVIEW,
                blockingReasons = blockers.distinctBy { it.code }, policyVersion = POLICY_VERSION
            )
        }
        fun result(codes: List<String>): AutomaticAdmissionResult = buildResult(codes, REPLACED_CODES)
        val snapshot = snapshot(context.docId, context.profile, baseAutomatic.configSnapshot)
        val item = context.items.filter { it.policyVersion == VerificationMode.ENFORCE.policyVersion && it.identityHash == snapshot.identityHash }
            .maxByOrNull { it.id } ?: return result(listOf("IDENTITY_CHANGED"))
        val effectiveSnapshot = if (item.factFingerprint == snapshot.factFingerprint) snapshot
            else countryCompatibleSnapshot(item, context.profile, baseAutomatic.configSnapshot)
                ?: return result(listOf("FACT_CHANGED"))
        if (item.state != VerificationState.COMPLETED) return result(listOf("VERIFICATION_PENDING"))
        var verifiedRoles: List<String> = emptyList()
        var loadedPayload: VerificationAdmissionEvidence? = null
        val decision = try {
            val frozen = mapper.readValue<VerificationSnapshot>(item.snapshotJson)
            require(frozen.identityHash == item.identityHash && frozen.factFingerprint == item.factFingerprint)
            require(snapshot(context.docId, frozen.profile, baseAutomatic.configSnapshot).factFingerprint == item.factFingerprint)
            val payload = mapper.readValue<VerificationAdmissionEvidence>(requireNotNull(item.evidenceJson))
            loadedPayload = payload
            verifiedRoles = extractVerifiedRoles(item, payload)
            rules.evaluate(effectiveSnapshot, payload.evidence, payload.search,
                institutionNormalization = payload.institutionNormalization, ruleVersion = payload.ruleVersion,
                evaluatedAt = payload.executionContext?.evaluationAt, apolloAccessFailure = payload.apolloAccessFailure,
                resolvedAuthor = payload.resolvedAuthor).also {
                val exactMatch = it.outcome == item.outcome && it.qualification == item.qualification && it.route == item.route
                val policyWithheldReplay = qualityGate.enabled &&
                    item.outcome == VerificationOutcome.PENDING &&
                    item.qualification == VerificationQualification.UNKNOWN &&
                    item.route == VerificationRoute.NONE &&
                    item.admissionRevision == null &&
                    it.outcome in ADMITTED_OUTCOMES &&
                    isPolicyWithheldReasons(item.reasonsJson)
                require(exactMatch || policyWithheldReplay)
                require(it.matchedPersonId == item.apolloPersonId)
            }
        } catch (_: Exception) {
            return result(listOf("VERIFICATION_EVIDENCE_INVALID"))
        }
        if (!qualityGate.enabled || loadedPayload == null) {
            val baseCodes = if (decision.outcome in ADMITTED_OUTCOMES) emptyList()
                else decision.reasonCodes.ifEmpty { listOf("VERIFICATION_PENDING") }
            val roleDisciplineCodes = if (verifiedRoles.isEmpty()) emptyList() else {
                when (classificationService.classify(effectiveSnapshot.profile, verifiedRoles).type) {
                    com.weibo.talentintroduction.expert.domain.ExpertType.SERVICE_ONLY -> listOf("RND_SERVICE_ONLY")
                    com.weibo.talentintroduction.expert.domain.ExpertType.OUT_OF_SCOPE -> listOf("RND_OUT_OF_SCOPE")
                    else -> emptyList()
                }
            }
            return result(baseCodes + roleDisciplineCodes)
        }
        val strict = evaluateStrictVerificationGate(item, loadedPayload, decision, baseAutomatic.configSnapshot)
        val profileForDiscipline = if (!OutreachTargetSafetyRules.hasValidOrganizationText(effectiveSnapshot.profile.institution) &&
            strict.verifiedCurrentInstitutionText != null
        ) {
            effectiveSnapshot.profile.copy(institution = strict.verifiedCurrentInstitutionText)
        } else {
            effectiveSnapshot.profile
        }
        val roleDisciplineCodes = if (verifiedRoles.isEmpty() && profileForDiscipline === effectiveSnapshot.profile) emptyList() else {
            when (classificationService.classify(profileForDiscipline, verifiedRoles).type) {
                com.weibo.talentintroduction.expert.domain.ExpertType.SERVICE_ONLY -> listOf("RND_SERVICE_ONLY")
                com.weibo.talentintroduction.expert.domain.ExpertType.OUT_OF_SCOPE -> listOf("RND_OUT_OF_SCOPE")
                else -> emptyList()
            }
        }
        val hasBaselineUnmet = baseAutomatic.blockingReasons.any { it.code == "ACADEMIC_BASELINE_UNMET" }
        val apolloUnavailableFallback = decision.outcome == VerificationOutcome.PENDING &&
            decision.qualification == VerificationQualification.UNKNOWN &&
            loadedPayload.apolloAccessFailure in APOLLO_UNAVAILABLE_CODES &&
            decision.reasonCodes == listOf(loadedPayload.apolloAccessFailure) &&
            strict.blockingCodes.isEmpty() &&
            !hasBaselineUnmet
        val baseCodes = if (decision.outcome in ADMITTED_OUTCOMES || apolloUnavailableFallback) emptyList()
            else decision.reasonCodes.ifEmpty { listOf("VERIFICATION_PENDING") }
        val institutionReplaced = if (strict.hasVerifiedCurrentInstitution) {
            setOf(AdmissionReasonCodes.INSTITUTION_MISSING)
        } else emptySet()
        val effectiveReplaced = when {
            decision.outcome in ADMITTED_OUTCOMES -> when {
                strict.strictlyVerifiedQualified -> REPLACED_CODES + "ACADEMIC_BASELINE_UNMET" + institutionReplaced
                strict.blockingCodes.isEmpty() && !hasBaselineUnmet -> REPLACED_CODES + institutionReplaced
                else -> institutionReplaced
            }
            apolloUnavailableFallback -> REPLACED_CODES + institutionReplaced
            else -> REPLACED_CODES + institutionReplaced
        }
        return buildResult(baseCodes + roleDisciplineCodes + strict.blockingCodes, effectiveReplaced)
    }

    private fun isPolicyWithheldReasons(reasonsJson: String?): Boolean {
        if (reasonsJson.isNullOrBlank()) return false
        val codes = runCatching { mapper.readValue<List<String>>(reasonsJson) }.getOrNull().orEmpty()
        return codes.isNotEmpty() && codes.all { it in POLICY_WITHHELD_REASON_CODES }
    }

    private data class StrictGateOutcome(
        val blockingCodes: List<String>,
        val strictlyVerifiedQualified: Boolean,
        val hasVerifiedCurrentInstitution: Boolean,
        val verifiedCurrentInstitutionText: String?
    )

    private data class ParsedEdu(
        val role: String,
        val startYear: Int?,
        val endYear: Int?,
        val completed: Boolean
    )

    /**
     * Q16 后置严格复核：在不修改 `ruleVersion 0..4` 与 `factFingerprint` 的前提下，
     * 复核现任单位是否位于排除地区、高校职称/学历是否达标，以及是否允许覆盖博士/学术底线/机构缺失门槛。
     */
    private fun evaluateStrictVerificationGate(
        item: VerificationItem,
        payload: VerificationAdmissionEvidence,
        decision: VerificationDecision,
        configSnapshot: AdmissionConfigSnapshot
    ): StrictGateOutcome {
        val blocking = LinkedHashSet<String>()
        val evalInstant = payload.executionContext?.evaluationAt ?: item.completedAt ?: clock.instant()
        val evalDate = evalInstant.atZone(ZoneOffset.UTC).toLocalDate()
        val evalYear = evalDate.year

        // 1) 现任单位地区排除（回国/港澳台/制裁国/印度）及有效现任机构确认
        val currentInstitutions = mutableListOf<String>()
        val currentRoles = mutableListOf<String>()
        payload.evidence.forEach { ev ->
            if (ev.field == "employment" && ev.temporalScope == TemporalScope.CURRENT) {
                runCatching { mapper.readTree(ev.value) }.getOrNull()?.let { node ->
                    node.path("institution").takeIf { it.isTextual }?.asText()?.trim()
                        ?.takeIf { it.isNotEmpty() }?.let { currentInstitutions += it }
                    node.path("role").takeIf { it.isTextual }?.asText()?.trim()
                        ?.takeIf { it.isNotEmpty() }?.let { currentRoles += it }
                }
            }
        }
        val matchedCandidate = item.apolloPersonId?.takeIf { it.isNotBlank() }?.let { id ->
            payload.search?.candidates?.firstOrNull { it.id == id }
        }
        matchedCandidate?.let { cand ->
            cand.institution?.name?.trim()?.takeIf { it.isNotEmpty() }?.let { currentInstitutions += it }
            cand.title?.trim()?.takeIf { it.isNotEmpty() }?.let { currentRoles += it }
            cand.headline?.trim()?.takeIf { it.isNotEmpty() }?.let { currentRoles += it }
        }
        var hasExcludedCurrentInstitution = false
        for (inst in currentInstitutions) {
            val excludedReason = OutreachTargetSafetyRules.excludedInstitutionReason(inst)
            if (excludedReason == OutreachTargetSafetyRules.MAINLAND_CHINA_TARGET) {
                blocking += "MAINLAND_CHINA_TARGET"
                hasExcludedCurrentInstitution = true
            } else if (excludedReason != null || INDIA_INSTITUTION_RE.containsMatchIn(inst)) {
                blocking += "LOCATION_EXCLUDED"
                hasExcludedCurrentInstitution = true
            }
        }
        val validCurrentInstitutions = currentInstitutions.filter { OutreachTargetSafetyRules.hasValidOrganizationText(it) }
        val hasVerifiedCurrentInstitution = !hasExcludedCurrentInstitution && validCurrentInstitutions.isNotEmpty()
        val verifiedCurrentInstitutionText = validCurrentInstitutions.takeIf { it.isNotEmpty() }?.joinToString("; ")

        // 2) 解析教育记录与年龄估算
        val educations = payload.evidence.filter { it.field == "education" }.mapNotNull { ev ->
            runCatching { mapper.readTree(ev.value) }.getOrNull()?.let { node ->
                val role = node.path("role").asText("").trim()
                if (role.isEmpty()) null else ParsedEdu(
                    role = role,
                    startYear = parseYear(node.path("startDate").asText(null)),
                    endYear = parseYear(node.path("endDate").asText(null)),
                    completed = node.path("completed").asBoolean(false)
                )
            }
        }
        var hasAnyPhd = false
        var hasCompletedPhd = false
        var hasInProgressPhd = false
        val completedPhdYears = mutableListOf<Int>()
        val ageEstimates = mutableListOf<Int>()

        payload.evidence.filter { it.field == "birthDate" }.forEach { ev ->
            runCatching { LocalDate.parse(ev.value) }.getOrNull()
                ?.takeIf { !it.isAfter(evalDate) }
                ?.let { ageEstimates += Period.between(it, evalDate).years }
        }

        for (edu in educations) {
            val isPhd = PHD_DEGREE_RE.containsMatchIn(edu.role)
            val isInProgress = PHD_IN_PROGRESS_RE.containsMatchIn(edu.role)
            val isMaster = MASTER_DEGREE_RE.containsMatchIn(edu.role)
            val isBachelor = BACHELOR_DEGREE_RE.containsMatchIn(edu.role)
            if (isPhd) {
                hasAnyPhd = true
                when {
                    isInProgress || (edu.endYear != null && edu.endYear >= evalYear) -> hasInProgressPhd = true
                    (edu.endYear != null && edu.endYear < evalYear) || edu.completed -> {
                        hasCompletedPhd = true
                        edu.endYear?.let { completedPhdYears += it }
                    }
                    else -> hasInProgressPhd = false
                }
                edu.startYear?.let { ageEstimates += (evalYear - it + 24) }
                edu.endYear?.let { ageEstimates += (evalYear - it + 28) }
            } else if (isMaster) {
                edu.startYear?.let { ageEstimates += (evalYear - it + 22) }
                edu.endYear?.let { ageEstimates += (evalYear - it + 24) }
            } else if (isBachelor) {
                edu.startYear?.let { ageEstimates += (evalYear - it + 18) }
                edu.endYear?.let { ageEstimates += (evalYear - it + 22) }
            }
        }
        val estimatedAge = ageEstimates.maxOrNull()
        val masterOrLowerOnly = educations.isNotEmpty() && !hasAnyPhd &&
            educations.any { MASTER_OR_LOWER_RE.containsMatchIn(it.role) }

        // 3) 职称识别（严格对齐 Q16）
        val hasSeniorAcademicTitle = currentRoles.any { isSeniorAcademicTitle(it) }
        val hasJuniorExcludedRole = currentRoles.any { JUNIOR_ACADEMIC_EXCLUDED_RE.containsMatchIn(it) }
        val isAssistantProfessor = currentRoles.any { ASSISTANT_PROFESSOR_RE.containsMatchIn(it) }
        val latestPhdYear = completedPhdYears.maxOrNull()
        val assistantProfessorQualified = hasCompletedPhd &&
            latestPhdYear != null &&
            (evalYear - latestPhdYear) in 3..10 &&
            (estimatedAge == null || estimatedAge < 40)

        if (!hasSeniorAcademicTitle) {
            if (hasJuniorExcludedRole) {
                blocking += "JUNIOR_OR_INELIGIBLE_ACADEMIC_TITLE"
            }
            if (masterOrLowerOnly || hasInProgressPhd) {
                blocking += "NO_DOCTORAL_DEGREE"
            }
            if (isAssistantProfessor && !assistantProfessorQualified) {
                blocking += "JUNIOR_OR_INELIGIBLE_ACADEMIC_TITLE"
            }
        }

        val nonAssistantMaxAge = configSnapshot.maxAgeExclusive
        val strictlyVerifiedQualified = blocking.isEmpty() &&
            decision.outcome in ADMITTED_OUTCOMES && (
                hasSeniorAcademicTitle ||
                    (hasCompletedPhd && !isAssistantProfessor && (estimatedAge == null || estimatedAge < nonAssistantMaxAge)) ||
                    (isAssistantProfessor && assistantProfessorQualified)
                )
        return StrictGateOutcome(
            blockingCodes = blocking.toList(),
            strictlyVerifiedQualified = strictlyVerifiedQualified,
            hasVerifiedCurrentInstitution = hasVerifiedCurrentInstitution,
            verifiedCurrentInstitutionText = verifiedCurrentInstitutionText
        )
    }

    private fun isSeniorAcademicTitle(role: String): Boolean {
        val trimmed = role.trim()
        if (trimmed.isEmpty()) return false
        if (NON_SENIOR_TITLE_GUARD_RE.containsMatchIn(trimmed)) return false
        return SENIOR_ACADEMIC_TITLE_RE.containsMatchIn(trimmed)
    }

    private fun parseYear(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        return YEAR_PREFIX_RE.find(raw.trim())?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * 只读提取核验表中已确认的 ORCID 任职/教育 role 与已匹配 Apollo 候选人 title/headline，
     * 供分类器复核临床/非研发岗位；绝不回写 RAW `employment` 或影响 `factFingerprint`。
     */
    internal fun extractVerifiedRoles(item: VerificationItem, payload: VerificationAdmissionEvidence): List<String> {
        val roles = LinkedHashSet<String>()
        payload.evidence.forEach { ev ->
            if (ev.field == "employment" || ev.field == "education") {
                runCatching { mapper.readTree(ev.value) }.getOrNull()
                    ?.path("role")?.takeIf { it.isTextual }?.asText()?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { roles += it }
            }
        }
        val matchedId = item.apolloPersonId
        if (!matchedId.isNullOrBlank()) {
            payload.search?.candidates?.firstOrNull { it.id == matchedId }?.let { cand ->
                cand.title?.trim()?.takeIf { it.isNotEmpty() }?.let { roles += it }
                cand.headline?.trim()?.takeIf { it.isNotEmpty() }?.let { roles += it }
            }
        }
        return roles.toList()
    }

    companion object {
        const val POLICY_VERSION = "APV_20261111_V1"
        val REPLACED_CODES = setOf("NO_DOCTORAL_DEGREE", "AGE_EXCEEDED")
        private val ADMITTED_OUTCOMES = setOf(VerificationOutcome.DIRECT_CLEAR, VerificationOutcome.APOLLO_CLEAR, VerificationOutcome.APOLLO_UNCLEAR)
        private val APOLLO_UNAVAILABLE_CODES = setOf("APOLLO_API_INACCESSIBLE", "APOLLO_AUTH_DENIED", "APOLLO_API_KEY_MISSING")
        private val POLICY_WITHHELD_REASON_CODES: Set<String> = AdmissionReasonCodes.CANDIDATE_RULE_CODES + setOf(
            AdmissionReasonCodes.INSTITUTION_MISSING,
            AdmissionReasonCodes.COUNTRY_MISSING,
            AdmissionReasonCodes.COUNTRY_UNMAPPED,
            AdmissionReasonCodes.INSTITUTION_EVIDENCE_MISSING,
            AdmissionReasonCodes.INSTITUTION_EVIDENCE_INVALID,
            "LOCATION_EXCLUDED",
            "JUNIOR_OR_INELIGIBLE_ACADEMIC_TITLE"
        )
        private val YEAR_PREFIX_RE = Regex("^(\\d{4})")
        private val INDIA_INSTITUTION_RE = Regex(
            """\b(?:indian\s+institute\s+of\s+technology|indian\s+institute\s+of\s+science|iisc|iit\s+\w+|nit\s+\w+|india)\b""",
            RegexOption.IGNORE_CASE
        )
        private val SENIOR_ACADEMIC_TITLE_RE = Regex(
            """(?:\b(?:associate\s+prof(?:essor|\.)?|assoc\.?\s*prof(?:essor|\.)?|""" +
                """full\s+prof(?:essor|\.)?|chair\s+prof(?:essor|\.)?|distinguished\s+prof(?:essor|\.)?|""" +
                """endowed\s+prof(?:essor|\.)?|prof\.?\s*dr\.?|do[cç]\.?\s*dr\.?|""" +
                """dean|vice\s+dean|associate\s+dean|provost|rector|vice\s+president|""" +
                """head\s+of\s+department|department\s+chair)\b|""" +
                """(?<!assistant\s)(?<!asst\s)(?<!asst\.\s)(?<!visiting\s)(?<!adjunct\s)(?<!teaching\s)""" +
                """(?<!emeritus\s)(?<!emerita\s)(?<!retired\s)(?<!former\s)""" +
                """(?<!clinical\s)(?<!affiliate\s)(?<!honorary\s)(?<!research\s)\bprof(?:essor|\.)?\b|""" +
                """副教授|教授|准教授|研究员|부교수|정교수)""",
            RegexOption.IGNORE_CASE
        )
        private val NON_SENIOR_TITLE_GUARD_RE = Regex(
            """\b(?:assistant\s+prof|asst\.?\s*prof|visiting\s+prof|adjunct\s+prof|teaching\s+prof|""" +
                """clinical\s+prof|affiliate\s+prof|honorary\s+prof|research\s+prof|emeritus|emerita|""" +
                """retired|former\s+prof|phd\s+student|ph\.d\.?\s+student|doctoral\s+student|""" +
                """research\s+assistant|teaching\s+assistant|postdoc|post-doc|post\s+doc|postdoctoral|""" +
                """(?<!senior\s)(?<!principal\s)lecturer|instructor)\b""",
            RegexOption.IGNORE_CASE
        )
        private val ASSISTANT_PROFESSOR_RE = Regex(
            """(?:\b(?:assistant\s+prof(?:essor|\.)?|asst\.?\s*prof(?:essor|\.)?|""" +
                """dr\.?\s*öğr\.?\s*üyesi|dr\.?\s*ogr\.?\s*uyesi|""" +
                """yard[ıi]mc[ıi]\s+do[cç](?:ent|\.)?|yrd\.?\s*do[cç]\.?)\b|""" +
                """助理教授|조교수)""",
            RegexOption.IGNORE_CASE
        )
        private val JUNIOR_ACADEMIC_EXCLUDED_RE = Regex(
            """(?:\b(?:postdoc\w*|post-doc\w*|post\s+doc\w*|postdoctoral\w*|""" +
                """(?<!senior\s)(?<!principal\s)lecturer|assistant\s+lecturer|""" +
                """instructor|teaching\s+assistant|research\s+assistant|graduate\s+assistant|""" +
                """lab(?:oratory)?\s+assistant|demonstrator|tutor|""" +
                """ph\.?\s*d\.?\s*(?:student|candidate|fellow)|doctoral\s+(?:student|candidate|fellow)|""" +
                """(?:visiting|adjunct|teaching|clinical|affiliate|honorary)\s+(?:assoc(?:iate)?\.?\s+|full\s+|asst\.?\s+|assistant\s+)?prof(?:essor|\.)?)\b|""" +
                """讲师|助教|博士后|研究助理)""",
            RegexOption.IGNORE_CASE
        )
        private val BACHELOR_DEGREE_RE = Regex(
            """(?:\b(?:bachelor(?:'s)?|sarjana|b\.?\s*sc\.?|b\.?\s*s\.?|b\.?\s*eng\.?|b\.?\s*e\.?|""" +
                """b\.?\s*a\.?|b\.?\s*tech\.?|st|s1|undergrad\w*)\b|本科|学士)""",
            RegexOption.IGNORE_CASE
        )
        private val MASTER_DEGREE_RE = Regex(
            """(?:\b(?:master(?:'s)?|magister|m\.?\s*sc\.?|m\.?\s*s\.?|m\.?\s*eng\.?|m\.?\s*e\.?|""" +
                """m\.?\s*a\.?|m\.?\s*tech\.?|m\.?\s*phil\.?|m\.?\s*b\.?\s*a\.?|m\.?\s*ed\.?|""" +
                """m\.?\s*agr\.?|m\.?\s*pd\.?|m\.?\s*kom\.?|m\.?\s*or\.?|s2)\b|硕士)""",
            RegexOption.IGNORE_CASE
        )
        private val PHD_DEGREE_RE = Regex(
            """(?:\b(?:ph\.?\s*d\.?|d\.?\s*phil\.?|doctor(?:ate|\s+of\s+philosophy|\s+of\s+engineering|\s+of\s+science|\s+in\b|'s\s+degree)?|""" +
                """dr\.?\s*-?\s*ing\.?|dr\.?\s+rer\.?\s+nat\.?|d\.?\s*eng\.?|d\.?\s*sc\.?|doktor|s3)\b|博士|工学博士|理学博士)""",
            RegexOption.IGNORE_CASE
        )
        private val PHD_IN_PROGRESS_RE = Regex(
            """(?:\b(?:student|candidate|in\s+progress|ongoing|course|program|enrolled|pursuing)\b|在读|課程|课程)""",
            RegexOption.IGNORE_CASE
        )
        private val MASTER_OR_LOWER_RE = Regex(
            """(?:\b(?:master(?:'s)?|magister|m\.?\s*sc\.?|m\.?\s*s\.?|m\.?\s*eng\.?|m\.?\s*e\.?|""" +
                """m\.?\s*a\.?|m\.?\s*tech\.?|m\.?\s*phil\.?|m\.?\s*b\.?\s*a\.?|m\.?\s*ed\.?|""" +
                """m\.?\s*agr\.?|m\.?\s*pd\.?|m\.?\s*kom\.?|m\.?\s*or\.?|s2|""" +
                """bachelor(?:'s)?|sarjana|b\.?\s*sc\.?|b\.?\s*s\.?|b\.?\s*eng\.?|b\.?\s*e\.?|b\.?\s*a\.?|b\.?\s*tech\.?|""" +
                """mb\s*,?\s*bch|mbbs|st|s1|undergrad\w*|""" +
                """m\.?\s*d\.?|d\.?\s*d\.?\s*s\.?|pharm\.?\s*d\.?|d\.?\s*v\.?\s*m\.?|research\s+assistant)\b|""" +
                """硕士|本科|学士)""",
            RegexOption.IGNORE_CASE
        )
        private val mapper = jacksonObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)

        /** A verified empty-country fill must not invalidate unchanged identity/qualification evidence.
         * Both institution tokens must validate; any other fingerprinted change remains FACT_CHANGED.
         * Historical snapshots and provider facts are never rewritten.
         */
        internal fun countryCompatibleSnapshot(item: VerificationItem, profile: ExpertProfile,
                                               config: AdmissionConfigSnapshot): VerificationSnapshot? = runCatching {
            val frozen = mapper.readValue<VerificationSnapshot>(item.snapshotJson)
            val identity = com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
            if (!frozen.profile.country.isNullOrBlank() || profile.country.isNullOrBlank() ||
                !identity.validInstitutionEvidence(frozen.profile) || !identity.validInstitutionEvidence(profile) ||
                frozen.profile.institutionEvidence?.substringBefore(':') != profile.institutionEvidence?.substringBefore(':')) return null
            val restored = profile.copy(country = frozen.profile.country, institutionEvidence = frozen.profile.institutionEvidence)
            val old = snapshot(item.expertDocId, restored, config)
            if (old.identityHash != item.identityHash || old.factFingerprint != item.factFingerprint ||
                frozen.factFingerprint != item.factFingerprint ||
                snapshot(item.expertDocId, frozen.profile, config).factFingerprint != item.factFingerprint) return null
            old.copy(profile = profile)
        }.getOrNull()

        /** Shared with registration/commit: acquired provider facts never enter this RAW fingerprint. */
        fun snapshot(docId: String, profile: ExpertProfile, config: AdmissionConfigSnapshot): VerificationSnapshot {
            val identity = DiscoveryReviewIdentity.hash(docId, profile.email, profile.givenNames, profile.familyNames)
            val external = profile.externalIds?.let { mapper.readTree(it) }
            val facts = sortedMapOf<String, Any?>(
                "identityHash" to identity,
                "externalIds" to sortedMapOf("orcid" to external?.get("orcid"), "openAlexAuthorId" to external?.get("openAlexAuthorId")),
                "orcidId" to profile.orcidId, "institution" to profile.institution, "employment" to profile.employment,
                "degree" to profile.degree, "age" to profile.age,
                "identityVerification" to profile.identityVerification, "institutionEvidence" to profile.institutionEvidence,
                "config" to config
            )
            return VerificationSnapshot(identity, com.weibo.talentintroduction.expert.domain.DiscoveryIdentity.hash(mapper.writeValueAsString(facts)), profile)
        }
    }
}
