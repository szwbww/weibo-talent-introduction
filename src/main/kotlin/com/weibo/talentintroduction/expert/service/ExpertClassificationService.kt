package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.discovery.domain.SubjectScopeCatalog
import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.weibo.talentintroduction.expert.domain.ExpertClassification
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.ExpertType
import org.springframework.stereotype.Service
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Clock
import java.time.LocalDateTime
import java.util.Locale

/**
 * rnd-v5-20261229 专家研发类型分类策略（统一新发现与存量口径 + 正向产业白名单 + 细分黑名单）。
 *
 * 确定性的纯函数：同一输入 + 同一 [clock] 产出逐字一致的结果；只有
 * [ExpertClassification.classifiedAt] 来自注入的 [clock]。
 *
 * 归一化、证据、分数、优先级、类型与 `sendable` 只在这里计算；词表和计分规则
 * 以子计划 01 的规范清单为准（临床词、医学域词、制药/器械白名单均为逐字规范，
 * 不做语义改写）。本服务不读取 email、国籍、性别等字段，degree 不作为临床判据。
 */
@Service
class ExpertClassificationService(
    private val clock: Clock = Clock.systemUTC()
) {

    /**
     * 对 [profile] 产出版本化分类。纯函数：不写库、不写 ES、不依赖外部状态。
     */
    fun classify(profile: ExpertProfile): ExpertClassification = classify(profile, emptyList())

    /**
     * 对 [profile] 结合只读补充职称/头衔（如核验表 ORCID/Apollo 职称）产出版本化分类。
     * 纯函数：绝不修改 [profile]，不写库、不写 ES。
     */
    fun classify(profile: ExpertProfile, supplementalRoles: List<String>): ExpertClassification {
        val normalized = normalizeInputs(profile, supplementalRoles)
        val production = productionScore(normalized)
        val research = researchScore(normalized)
        val positiveEvidence = (production.evidence + research.evidence).distinct()

        val clinical = CLINICAL_OCCUPATION_TERMS.any {
            containsTerm(normalized.employment, it) ||
                containsTerm(normalized.keyword, it) ||
                containsTerm(normalized.supplementalRoles, it)
        }
        val medicalAffiliation = MEDICAL_DOMAIN_TERMS.any { term ->
            containsMedicalTerm(normalized.employment, term) ||
                containsMedicalTerm(normalized.institution, term) ||
                containsMedicalTerm(normalized.supplementalRoles, term)
        }
        val medicalDomain = MEDICAL_DOMAIN_TERMS.any { term ->
            normalized.allText.any { containsMedicalTerm(it, term) }
        }
        val whitelist = WHITELIST_TERMS.any { term ->
            normalized.allText.any { containsTerm(it, term) }
        }
        val serviceRole = SERVICE_ROLE_TERMS.any { containsTerm(normalized.employment, it) }
        val targetShare = normalized.targetFieldShare
        val medicineShare = normalized.medicineShare
        val isRetainedTargetPrimaryDiscipline = normalized.primaryFieldId != null && (
            normalized.primaryFieldId in SubjectScopeCatalog.coreTargetOpenAlexFieldIds() ||
                (normalized.primaryFieldId == "31" &&
                    normalized.primarySubfieldId != null &&
                    normalized.primarySubfieldId in SubjectScopeCatalog.retainedPhysicsOpenAlexSubfieldIds())
            )
        val strongEngineeringMedicalTextExempt = isRetainedTargetPrimaryDiscipline &&
            normalized.institutionType != "healthcare" &&
            !medicalAffiliation &&
            (targetShare ?: 0.0) >= STRONG_ENGINEERING_SHARE_THRESHOLD &&
            (medicineShare ?: 0.0) < MEDICAL_TEXT_EXEMPT_MAX_MEDICINE_SHARE
        val nonStemDiscipline = normalized.disciplineCategory == "HUMANITIES"
        val clinicalPrimaryField = normalized.primaryFieldId != null &&
            normalized.primaryFieldId in CLINICAL_OPENALEX_FIELD_IDS &&
            (targetShare ?: 0.0) < TARGET_FIELD_SHARE_THRESHOLD
        val healthcareClinical = normalized.institutionType == "healthcare" &&
            ((medicineShare ?: 0.0) >= HEALTHCARE_MEDICINE_SHARE_THRESHOLD || medicalDomain) &&
            (targetShare == null || targetShare < STRONG_ENGINEERING_SHARE_THRESHOLD)
        val excludedPhysicsSubfield = normalized.primaryFieldId == "31" &&
            normalized.primarySubfieldId != null &&
            normalized.primarySubfieldId in SubjectScopeCatalog.excludedPhysicsOpenAlexSubfieldIds() &&
            (targetShare ?: 0.0) < TARGET_FIELD_SHARE_THRESHOLD
        val primaryFieldOutsideTarget = normalized.primaryFieldId != null &&
            normalized.primaryFieldId != "31" &&
            normalized.primaryFieldId !in SubjectScopeCatalog.coreTargetOpenAlexFieldIds() &&
            (targetShare ?: 0.0) < TARGET_FIELD_SHARE_THRESHOLD
        val excludedArxivCategory = normalized.primaryFieldId == null &&
            normalized.arxivPrimaryCategory != null &&
            SubjectScopeCatalog.isExcludedArxivPrimaryCategory(SubjectScopeCatalog.RND_TARGET, normalized.arxivPrimaryCategory)
        val emeritusOrRetired = EMERITUS_OR_RETIRED_TERMS.any {
            containsTerm(normalized.employment, it) || containsTerm(normalized.supplementalRoles, it)
        }
        val legacyScopeFallback = normalized.discovery &&
            normalized.primaryFieldId == null &&
            normalized.arxivPrimaryCategory == null
        val topics = normalized.rawResearchFields
            .split(TOPIC_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val primaryTopic = topics.firstOrNull() ?: normalized.rawKeyword
        val primaryTwoTopics = if (topics.isNotEmpty()) topics.take(2).joinToString(", ") else normalized.rawKeyword
        val mathPrimaryOrDept = production.score < PRODUCTION_THRESHOLD && (
            MATH_PRIMARY_FIELD_RE.containsMatchIn(primaryTopic) ||
                MATH_DEPARTMENT_RE.containsMatchIn("${normalized.rawInstitution} ${normalized.rawEmployment}")
            )
        val nonTargetDiscipline = production.score < PRODUCTION_THRESHOLD &&
            NON_TARGET_DISCIPLINE_RE.containsMatchIn(
                "$primaryTwoTopics | ${normalized.rawInstitution} | ${normalized.rawEmployment}"
            )
        val outsideTargetWhitelist = production.score < PRODUCTION_THRESHOLD &&
            topics.size >= 2 &&
            !whitelist &&
            !TARGET_RND_WHITELIST_RE.containsMatchIn(topics.take(2).joinToString(", "))

        // 判定优先级逐字固定（Plan 04 I-2 + rnd-v5 统一口径）。
        val (type, negativeEvidence) = when {
            clinical -> ExpertType.SERVICE_ONLY to listOf(E_CLINICAL_ROLE)
            emeritusOrRetired -> ExpertType.OUT_OF_SCOPE to listOf(E_EMERITUS_OR_RETIRED_ROLE)
            nonStemDiscipline -> ExpertType.OUT_OF_SCOPE to listOf(E_NON_STEM_DISCIPLINE)
            clinicalPrimaryField -> ExpertType.OUT_OF_SCOPE to listOf(E_RND_MEDICAL_PRIMARY_FIELD)
            healthcareClinical -> ExpertType.OUT_OF_SCOPE to listOf(E_HEALTHCARE_CLINICAL_INSTITUTION)
            medicalDomain && !whitelist && !strongEngineeringMedicalTextExempt ->
                ExpertType.OUT_OF_SCOPE to listOf(E_MEDICAL_DOMAIN_NO_WHITELIST)
            excludedPhysicsSubfield -> ExpertType.OUT_OF_SCOPE to listOf(E_RND_PHYSICS_SUBFIELD_EXCLUDED)
            primaryFieldOutsideTarget -> ExpertType.OUT_OF_SCOPE to listOf(E_RND_PRIMARY_FIELD_OUTSIDE_TARGET)
            excludedArxivCategory -> ExpertType.OUT_OF_SCOPE to listOf(E_RND_ARXIV_CATEGORY_OUTSIDE_TARGET)
            legacyScopeFallback && normalized.fieldIds.isEmpty() ->
                ExpertType.UNKNOWN to listOf(E_RND_SCOPE_UNCONFIRMED)
            legacyScopeFallback && normalized.fieldIds.none(SubjectScopeCatalog::isTargetOpenAlexFieldId) ->
                ExpertType.OUT_OF_SCOPE to listOf(E_RND_SCOPE_OUTSIDE_TARGET)
            production.score == 0 && matchesLegacyPureTheoryOrHumanities(normalized) ->
                ExpertType.OUT_OF_SCOPE to listOf(E_RND_LEGACY_THEORY_OR_HUMANITIES)
            mathPrimaryOrDept -> ExpertType.OUT_OF_SCOPE to listOf(E_MATH_PRIMARY_FIELD)
            nonTargetDiscipline -> ExpertType.OUT_OF_SCOPE to listOf(E_NON_TARGET_DISCIPLINE)
            outsideTargetWhitelist -> ExpertType.OUT_OF_SCOPE to listOf(E_OUTSIDE_TARGET_WHITELIST)
            production.score >= PRODUCTION_THRESHOLD && research.score >= RESEARCH_THRESHOLD ->
                ExpertType.HYBRID_RND to emptyList()
            production.score >= PRODUCTION_THRESHOLD -> ExpertType.PRODUCTION_RND to emptyList()
            research.score >= RESEARCH_THRESHOLD -> ExpertType.ACADEMIC_RND to emptyList()
            serviceRole -> ExpertType.SERVICE_ONLY to listOf(E_SERVICE_ROLE)
            else -> ExpertType.UNKNOWN to listOf(E_INSUFFICIENT_EVIDENCE)
        }

        return ExpertClassification(
            type = type,
            productionScore = production.score,
            researchScore = research.score,
            positiveEvidence = positiveEvidence,
            negativeEvidence = negativeEvidence,
            version = VERSION,
            sourceFingerprint = fingerprint(normalized),
            classifiedAt = LocalDateTime.now(clock)
        )
    }

    private data class NormalizedInputs(
        val employment: String,
        val keyword: String,
        val researchFields: String,
        val institution: String,
        val recentWorkTitles: String,
        val patentTitles: String,
        val supplementalRoles: String,
        val institutionType: String,
        val lastPublicationYear: Int?,
        val hIndex: Int?,
        val worksCount: Int?,
        val fieldIds: List<String>,
        val primaryFieldId: String?,
        val primarySubfieldId: String?,
        val targetFieldShare: Double?,
        val medicineShare: Double?,
        val arxivPrimaryCategory: String?,
        val discovery: Boolean,
        val disciplineCategory: String,
        val rawResearchFields: String,
        val rawKeyword: String,
        val rawInstitution: String,
        val rawEmployment: String
    ) {
        val allText: List<String> =
            listOf(employment, keyword, researchFields, institution, recentWorkTitles, patentTitles, supplementalRoles)
    }

    private data class ScoreResult(val score: Int, val evidence: List<String>)

    private fun normalizeNumericId(raw: String?): String? =
        raw?.trim()?.takeIf { FIELD_ID.matches(it) }?.trimStart('0')?.ifEmpty { "0" }

    private fun normalizeInputs(profile: ExpertProfile, supplementalRoles: List<String>): NormalizedInputs {
        val dp = profile.disciplineProfile
        return NormalizedInputs(
            employment = normalizeText(profile.employment),
            keyword = normalizeText(profile.keyword),
            researchFields = normalizeText(profile.researchFields),
            institution = normalizeText(profile.institution),
            recentWorkTitles = normalizeList(profile.recentWorkTitles),
            patentTitles = normalizeList(profile.patentTitles),
            supplementalRoles = normalizeList(supplementalRoles),
            institutionType = profile.institutionType?.trim()?.lowercase(Locale.ROOT).orEmpty(),
            lastPublicationYear = profile.lastPublicationYear,
            hIndex = profile.hIndex,
            worksCount = profile.worksCount,
            fieldIds = profile.researchFieldIds.orEmpty().mapNotNull(::normalizeNumericId)
                .distinct().sortedWith(compareBy<String> { it.length }.thenBy { it }),
            primaryFieldId = normalizeNumericId(dp?.primaryFieldId),
            primarySubfieldId = normalizeNumericId(dp?.primarySubfieldId),
            targetFieldShare = dp?.targetFieldShare?.takeIf { it.isFinite() && it in 0.0..1.0 },
            medicineShare = dp?.medicineShare?.takeIf { it.isFinite() && it in 0.0..1.0 },
            arxivPrimaryCategory = dp?.arxivPrimaryCategory?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            discovery = DiscoveryIdentity.isDiscovery(profile),
            disciplineCategory = profile.disciplineCategory?.trim()?.uppercase(Locale.ROOT).orEmpty(),
            rawResearchFields = profile.researchFields?.trim().orEmpty(),
            rawKeyword = profile.keyword?.trim().orEmpty(),
            rawInstitution = profile.institution?.trim().orEmpty(),
            rawEmployment = profile.employment?.trim().orEmpty()
        )
    }

    /** 生产分：五类证据各最多计一次，封顶 100（计划 Task 2 第 7 条）。 */
    private fun productionScore(n: NormalizedInputs): ScoreResult {
        val evidence = mutableListOf<String>()
        var score = 0

        if (n.patentTitles.isNotEmpty()) {
            score += 45
            evidence += E_PROD_PATENTS
        }
        if (PRODUCTION_ROLE_TERMS.any { containsTerm(n.employment, it) }) {
            score += 35
            evidence += E_PROD_ROLE
        }
        if (PRODUCTION_THEME_TERMS.any { containsTerm(n.keyword, it) || containsTerm(n.researchFields, it) }) {
            score += 20
            evidence += E_PROD_THEME
        }
        if (COMPANY_TERMS.any { containsTerm(n.employment, it) || containsTerm(n.institution, it) }) {
            score += 15
            evidence += E_PROD_COMPANY
        }
        if (WHITELIST_TERMS.any { term -> n.allText.any { containsTerm(it, term) } }) {
            score += 15
            evidence += E_PROD_WHITELIST
        }

        return ScoreResult(minOf(score, SCORE_CAP), evidence)
    }

    /** 科研分：六类证据各最多计一次，封顶 100（计划 Task 2 第 8 条）。 */
    private fun researchScore(n: NormalizedInputs): ScoreResult {
        val evidence = mutableListOf<String>()
        var score = 0

        if (n.lastPublicationYear != null && n.lastPublicationYear >= RECENT_PAPER_CUTOFF_YEAR) {
            score += 35
            evidence += E_RESEARCH_RECENT_PUBLICATION
        }
        if (n.recentWorkTitles.isNotEmpty()) {
            score += 25
            evidence += E_RESEARCH_TITLES
        }
        if (n.researchFields.isNotEmpty()) {
            score += 15
            evidence += E_RESEARCH_FIELDS
        }
        if (n.hIndex != null && n.hIndex >= 20) {
            score += 20
            evidence += E_RESEARCH_HINDEX
        } else if (n.hIndex != null && n.hIndex >= 5) {
            score += 10
            evidence += E_RESEARCH_HINDEX
        }
        if (n.worksCount != null && n.worksCount >= 20) {
            score += 15
            evidence += E_RESEARCH_WORKS
        } else if (n.worksCount != null && n.worksCount >= 5) {
            score += 10
            evidence += E_RESEARCH_WORKS
        }
        if (RESEARCH_INSTITUTION_TERMS.any {
                containsTerm(n.employment, it) || containsTerm(n.institution, it)
            }
        ) {
            score += 20
            evidence += E_RESEARCH_INSTITUTION
        }

        return ScoreResult(minOf(score, SCORE_CAP), evidence)
    }

    /**
     * sourceFingerprint：对归一化文本、数值、可信专业 ID 和 discovery 标记做 SHA-256。
     * 分隔符使用 NUL，归一化后任何字段都不可能含 NUL，保证一一映射。
     */
    private fun fingerprint(n: NormalizedInputs): String {
        val input = listOf(
            n.employment, n.keyword, n.researchFields, n.institution,
            n.recentWorkTitles, n.patentTitles,
            n.lastPublicationYear?.toString() ?: "",
            n.hIndex?.toString() ?: "",
            n.worksCount?.toString() ?: "",
            n.fieldIds.joinToString(","), n.discovery.toString(),
            n.supplementalRoles, n.institutionType,
            n.primaryFieldId.orEmpty(), n.primarySubfieldId.orEmpty(),
            n.targetFieldShare?.toString() ?: "", n.medicineShare?.toString() ?: "",
            n.arxivPrimaryCategory.orEmpty(), n.disciplineCategory
        ).joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 医学域词匹配：对 `"diagnosis"` 排除明确工业故障诊断短语（`"fault diagnosis"` / `"failure diagnosis"`），
     * 避免机械/电气/控制工程领域的故障诊断被误判为临床医学。
     */
    private fun containsMedicalTerm(normalizedText: String, term: String): Boolean {
        if (term == "diagnosis") {
            return CLINICAL_DIAGNOSIS_REGEX.containsMatchIn(normalizedText)
        }
        return containsTerm(normalizedText, term)
    }

    /**
     * 词边界匹配：英文字母/数字术语要求前后为非 [A-Za-z0-9_] 字符（容忍复数 s）；
     * 含 CJK 的术语（中文没有空格分词）按子串匹配。
     */
    private fun containsTerm(normalizedText: String, term: String): Boolean {
        if (term.isEmpty()) return false
        if (term.any { it.code in CJK_RANGE }) {
            return normalizedText.contains(term)
        }
        val escaped = Regex.escape(term)
        return Regex("(?<![A-Za-z0-9_])$escaped(?:s)?(?![A-Za-z0-9_])")
            .containsMatchIn(normalizedText)
    }

    private fun normalizeList(list: List<String>?): String =
        (list ?: emptyList()).map { normalizeText(it) }.filter { it.isNotEmpty() }.joinToString(" ")

    /** 归一化：NFKC → Locale.ROOT lowercase → 标点转空格 → 连续空白折叠（计划 Task 2 第 1 条）。 */
    private fun normalizeText(text: String?): String {
        if (text.isNullOrBlank()) return ""
        val nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val sb = StringBuilder(nfkc.length)
        for (ch in nfkc) {
            if (Character.isLetterOrDigit(ch)) sb.append(ch) else sb.append(' ')
        }
        return sb.toString().lowercase(Locale.ROOT).replace(WHITESPACE, " ").trim()
    }

    private fun matchesLegacyPureTheoryOrHumanities(n: NormalizedInputs): Boolean =
        PURE_THEORY_OR_HUMANITIES_TERMS.any { term ->
            containsTerm(n.researchFields, term) || containsTerm(n.keyword, term)
        }

    companion object {
        const val VERSION = "rnd-v5-20261229"

        const val RECENT_PAPER_CUTOFF_YEAR = 2021
        const val PRODUCTION_THRESHOLD = 50
        const val RESEARCH_THRESHOLD = 50
        const val SCORE_CAP = 100

        const val TARGET_FIELD_SHARE_THRESHOLD = 0.35
        const val HEALTHCARE_MEDICINE_SHARE_THRESHOLD = 0.20
        const val STRONG_ENGINEERING_SHARE_THRESHOLD = 0.50
        const val MEDICAL_TEXT_EXEMPT_MAX_MEDICINE_SHARE = 0.40

        private val CLINICAL_OPENALEX_FIELD_IDS = setOf("27", "29", "35", "36")
        private val CLINICAL_DIAGNOSIS_REGEX =
            Regex("(?<![A-Za-z0-9_])(?<!fault )(?<!failure )diagnosis(?:s)?(?![A-Za-z0-9_])")
        private val CJK_RANGE = 0x4E00..0x9FFF
        private val WHITESPACE = Regex("\\s+")
        private val FIELD_ID = Regex("[0-9]+")

        // 稳定证据 code（声明顺序即输出顺序）。
        private const val E_PROD_PATENTS = "PROD_PATENTS"
        private const val E_PROD_ROLE = "PROD_ROLE"
        private const val E_PROD_THEME = "PROD_THEME"
        private const val E_PROD_COMPANY = "PROD_COMPANY"
        private const val E_PROD_WHITELIST = "PROD_WHITELIST"
        private const val E_RESEARCH_RECENT_PUBLICATION = "RESEARCH_RECENT_PUBLICATION"
        private const val E_RESEARCH_TITLES = "RESEARCH_TITLES"
        private const val E_RESEARCH_FIELDS = "RESEARCH_FIELDS"
        private const val E_RESEARCH_HINDEX = "RESEARCH_HINDEX"
        private const val E_RESEARCH_WORKS = "RESEARCH_WORKS"
        private const val E_RESEARCH_INSTITUTION = "RESEARCH_INSTITUTION"
        private const val E_CLINICAL_ROLE = "CLINICAL_ROLE"
        private const val E_RND_MEDICAL_PRIMARY_FIELD = "RND_MEDICAL_PRIMARY_FIELD"
        private const val E_HEALTHCARE_CLINICAL_INSTITUTION = "HEALTHCARE_CLINICAL_INSTITUTION"
        private const val E_MEDICAL_DOMAIN_NO_WHITELIST = "MEDICAL_DOMAIN_NO_WHITELIST"
        private const val E_RND_PHYSICS_SUBFIELD_EXCLUDED = "RND_PHYSICS_SUBFIELD_EXCLUDED"
        private const val E_RND_PRIMARY_FIELD_OUTSIDE_TARGET = "RND_PRIMARY_FIELD_OUTSIDE_TARGET"
        private const val E_RND_ARXIV_CATEGORY_OUTSIDE_TARGET = "RND_ARXIV_CATEGORY_OUTSIDE_TARGET"
        private const val E_SERVICE_ROLE = "SERVICE_ROLE"
        private const val E_INSUFFICIENT_EVIDENCE = "INSUFFICIENT_EVIDENCE"
        private const val E_RND_SCOPE_UNCONFIRMED = "RND_SCOPE_UNCONFIRMED"
        private const val E_RND_SCOPE_OUTSIDE_TARGET = "RND_SCOPE_OUTSIDE_TARGET"
        private const val E_EMERITUS_OR_RETIRED_ROLE = "EMERITUS_OR_RETIRED_ROLE"
        private const val E_RND_LEGACY_THEORY_OR_HUMANITIES = "RND_LEGACY_THEORY_OR_HUMANITIES"
        private const val E_NON_STEM_DISCIPLINE = "NON_STEM_DISCIPLINE"
        private const val E_MATH_PRIMARY_FIELD = "MATH_PRIMARY_FIELD"
        private const val E_NON_TARGET_DISCIPLINE = "NON_TARGET_DISCIPLINE"
        private const val E_OUTSIDE_TARGET_WHITELIST = "OUTSIDE_TARGET_WHITELIST"

        private val TOPIC_SPLIT_REGEX = Regex("[,，;；、\\n]+")

        private val MATH_PRIMARY_FIELD_RE = Regex(
            """\b(?:mathematics?|mathematical|algebra\w*|differential equations?|graph theory|""" +
                """number theory|functional analysis|operator theory|fixed points?|banach\w*|""" +
                """combinatori\w*|matrix theory|geometry and topology|probability theory|""" +
                """complex analysis|dynamical systems?|matrices|inequalit\w*|riemann\w*|nonlinear analysis)\b""" +
                """|数学|微分方程|图论|动力系统|代数|数论|泛函分析""",
            RegexOption.IGNORE_CASE
        )

        private val MATH_DEPARTMENT_RE = Regex(
            """\b(?:department|faculty|school|institute|college)\s+of\s+(?:pure\s+|applied\s+|computational\s+)?(?:mathematics?|statistics?)\b""" +
                """|\binstitute\s+of\s+statistical\s+mathematics\b""" +
                """|\bcombinatorial\s+mathematics\b""",
            RegexOption.IGNORE_CASE
        )

        private val NON_TARGET_DISCIPLINE_RE = Regex(
            // 工业生物/微生物/发酵/生物燃料
            """\b(?:microbial\s+metabolic|metabolic\s+engineering|bioproduction|bioprocess\w*|""" +
                """microbiology|microbial\s+ecology|microbial\s+fermentation|industrial\s+microbiology|""" +
                """biofuel\w*|biodiesel|bioethanol|biogas|bioconversion|biomass\s+conversion|""" +
                """anaerobic\s+digestion|lignocellulos\w*|enzymatic\s+hydrolysis|biorefiner\w*|""" +
                """fermentation\s+technology|institute\s+of\s+agricultural\s+technology|""" +
                """department\s+of\s+microbiology|school\s+of\s+biotechnology|faculty\s+of\s+biotechnology|""" +
                // 口腔/牙科
                """dentistry|dental\s+implant|dental\s+materials?|periodontal|periodontitis|""" +
                """oral\s+microbiology|orthodont\w*|endodont\w*|stomatology|prosthodont\w*|""" +
                """college\s+of\s+dentistry|school\s+of\s+dentistry|faculty\s+of\s+dentistry|""" +
                // 食品科学/营养/食用油/精油/农产加工
                """food\s+science|food\s+tech\w*|food\s+quality|food\s+safety|food\s+processing|""" +
                """food\s+microbiology|food\s+chemistry|food\s+engineering|food\s+drying|food\s+packaging|""" +
                """food\s+composition|food\s+and\s+agricultural|""" +
                """probiotics?|fermented\s+foods?|edible\s+oils?|essential\s+oils?|postharvest|""" +
                """phytochemical\w*|phytochemistry|medicinal\s+plant|flavonoids?\s+in\s+medical|""" +
                """vitamin\s+c\s+and\s+antioxidants?|agricultural\s+engineering|""" +
                // 临床医学/护理/兽医/公卫
                """veterinary|nursing|clinical\s+medicine|internal\s+medicine|""" +
                """coronary\s+interventions?|congenital\s+heart|osteoarthritis|cardiac\s+imaging|""" +
                """hiv/aids|hiv\s+research|public\s+health|epidemiology|""" +
                """lung\s+cancer\s+diagnosis|gastric\s+cancer|colorectal\s+cancer|hepatocellular\s+carcinoma|""" +
                """mri\s+in\s+cancer\s+diagnosis|cancer-related\s+molecular|cardiac\s+tumors?|atrial\s+fibrillation|""" +
                """inflammatory\s+bowel\s+disease|pancreatic\s+function\s+and\s+diabetes|retinal\s+diseases?|""" +
                """bone\s+metabolism\s+and\s+diseases?|gut\s+microbiota|sars-cov-2\s+and\s+covid-19|""" +
                """chronic\s+obstructive\s+pulmonary|asthma\s+and\s+respiratory|""" +
                """acute\s+myeloid\s+leukemia|acute\s+lymphoblastic\s+leukemia|hematopoietic\s+stem\s+cell|""" +
                """dermatologic\s+treatments?|acute\s+kidney\s+injury|""" +
                """pediatric\s+surgery|orthop[ae]dic\s+surgery|general\s+surgery|dental\s+surgery|""" +
                """radiotherapy|radiation\s+oncology|spine\s+and\s+interventional|""" +
                """ruminant\s+nutrition|reproductive\s+physiology\s+in\s+livestock|animal\s+nutrition|""" +
                """meat\s+and\s+animal\s+product|""" +
                """college\s+of\s+medicine|school\s+of\s+medicine|faculty\s+of\s+medicine|medical\s+college|""" +
                """children'?s\s+hospital|severance\s+hospital|dongsan\s+hospital|medical\s+center|""" +
                // 人文/社科/经管/法学/教育/心理/体育 + 流程建模/交通规划/建筑管理
                """legal\s+and\s+regulatory|jurisprudence|criminology|law\s+school|faculty\s+of\s+law|""" +
                """linguistic|literary\s+studies|literary\s+criticism|philosophy|theology|islamic\s+studies|religion|""" +
                """sociology|anthropology|archaeology|political\s+science|public\s+policy|public\s+administration|""" +
                """e-government|international\s+relations|psychological\s+science|evolutionary\s+psychology|""" +
                """psychotherapy|mental\s+health|""" +
                """science\s+education|engineering\s+education|higher\s+education|teacher\s+education|""" +
                """educational\s+methods|online\s+and\s+blended\s+learning|innovative\s+teaching|pedagogy|curriculum|""" +
                """online\s+learning|educational\s+strateg\w*|educational\s+technolog\w*|teaching\s+and\s+learning|""" +
                """military\s+technology|military\s+studies|school\s+leadership|""" +
                """business\s+process\s+modeling|transportation\s+planning|construction\s+project|""" +
                """tourism|hospitality|digital\s+marketing|accounting|banking|corporate\s+governance|""" +
                """entrepreneurship|macroeconomics|microeconomics|econometrics|economic\s+growth|""" +
                """climate\s+change\s+policy\s+and\s+economics|pharmaceutical\s+economics|health\s+systems|""" +
                """physical\s+education|sports\s+science|kinesiology|journalism|mass\s+communication|""" +
                """technology\s+adoption\s+and\s+user\s+behaviour|""" +
                // 纯物理/天文/天体/粒子/宇宙学/纯量子力学
                """astrophysics|astrophysical|astronomy|astronomical|cosmology|dark\s+matter|black\s+holes?|""" +
                """galaxy\s+formation|galaxies:|stellar,\s*planetary|exoplanets?|gamma-ray\s+bursts?|supernovae|""" +
                """pulsars|gravitational\s+waves?|solar\s+and\s+space\s+plasma|ionosphere\s+and\s+magnetosphere|""" +
                """particle\s+physics|high\s+energy\s+physics|quantum\s+chromodynamics|quantum\s+field\s+theory|""" +
                """string\s+theory|quantum\s+gravity|neutrino\s+physics|higgs|relativity\s+and\s+gravitation|""" +
                """quantum\s+mechanics\s+and\s+applications|noncommutative|""" +
                // 纯农林/畜牧/生态/水文/古生物
                """agriculture\s+and\s+agroindustry|oil\s+palm|agronomy|plant\s+breeding|horticulture|""" +
                """plant\s+physiology\s+and\s+cultivation|plant\s+stress\s+responses?|plant\s+molecular\s+biology|""" +
                """insect-plant\s+interactions?|climate\s+change\s+impacts\s+on\s+agriculture|""" +
                """climate\s+variability\s+and\s+models|hydrology\s+and\s+watershed|""" +
                """soil\s+and\s+unsaturated\s+flow|soil\s+erosion|soil\s+science|""" +
                """forestry|silviculture|wildlife|zoology|botany|entomology|marine\s+invertebrate|""" +
                """fish\s+ecology|fisheries|aquaculture|livestock|poultry|paleontology|plant-microbe|""" +
                """polar\s+research\s+and\s+ecology|environmental\s+toxicology\s+and\s+ecotoxicology)\b""",
            RegexOption.IGNORE_CASE
        )

        private val TARGET_RND_WHITELIST_RE = Regex(
            """\b(?:""" +
                // Computer Science / AI / Software / Security / Networks / Systems / Vision
                """machine\s+learning|deep\s+learning|neural\s+network\w*|artificial\s+intelligence|""" +
                """computer\s+vision|advanced\s+vision|image\s+processing|image\s+segmentation|image\s+compression|image\s+and\s+signal|""" +
                """remote-sensing\s+image|video\s+coding|data\s+compression|text\s+recognition|pattern\s+recognition|object\s+detection|face\s+recognition|""" +
                """natural\s+language|topic\s+modeling|speech\s+recognition|recommender|data\s+mining|big\s+data|data\s+management|information\s+retrieval|""" +
                """cloud\s+computing|edge\s+computing|fog\s+computing|distributed\s+computing|distributed\s+system\w*|high\s+performance\s+computing|parallel\s+computing|""" +
                """embedded\s+system\w*|real-time\s+system\w*|cyber-physical|formal\s+methods|formal\s+verification|model\s+checking|""" +
                """software\s+engineering|programming\s+language|programming|type\s+system\w*|compiler|operating\s+system|database|""" +
                """cybersecurity|cryptograph\w*|encryption|steganography|watermarking|blockchain|network\s+security|""" +
                """privacy-preserving|intrusion\s+detection|malware|authentication|digital\s+forensics|""" +
                """wireless\s+network\w*|wireless\s+communication\w*|5g|6g|iot|internet\s+of\s+things|vehicular\s+network|ad\s+hoc\s+network|sensor\s+network\w*|""" +
                """network\s+traffic|routing\s+protocol|software-defined\s+network|telecommunication\w*|mobile\s+computing|complex\s+network\s+analysis|""" +
                """algorithm\w*|optimization|stochastic\s+gradient|metaheuristic|evolutionary\s+computation|fuzzy\s+logic|graph\s+neural|""" +
                """human-computer|human-robot|virtual\s+reality|augmented\s+reality|computer\s+graphics|3d\s+reconstruction|""" +
                """reinforcement\s+learning|federated\s+learning|transfer\s+learning|anomaly\s+detection|explainable\s+ai|""" +
                // EE / Semiconductors / Photonics / Optics / Sensors / Signal / Power
                """semiconductor\w*|transistor\w*|mosfet|cmos|vlsi|fpga|asic|integrated\s+circuit\w*|microelectronic\w*|""" +
                """nanoelectronic\w*|optoelectronic\w*|spintronic\w*|memristor\w*|memory\s+device\w*|neuromorphic|""" +
                """antenna\w*|metasurface\w*|metamaterial\w*|microwave|rf\s+|radar|terahertz|electromagnetic\w*|""" +
                """photonic\w*|optical|optics|laser\w*|fiber\s+optic|plasmonic\w*|waveguide\w*|lidar|holograph\w*|""" +
                """sensor\w*|biosensor\w*|actuator\w*|mems|nems|microfluidic\w*|lab-on-a-chip|transducer\w*|""" +
                """signal\s+processing|speech\s+processing|audio\s+processing|acoustic\w*|ultrasonic|ultrasound|""" +
                """power\s+electronics|converter\w*|inverter\w*|hvdc|electric\s+motor|electrical\s+machine|""" +
                """microgrid|smart\s+grid|power\s+system\w*|power\s+generation|high\s+voltage|circuit\s+design|""" +
                // Mechanical / Manufacturing / Robotics / Control / Aerospace / Automotive / Naval / Structural
                """robot\w*|autonomous\s+vehicle\w*|unmanned\s+aerial|uav|drone\w*|mechatronic\w*|""" +
                """control\s+system\w*|adaptive\s+control|predictive\s+control|nonlinear\s+control|fault\s+diagnosis|""" +
                """manufacturing|machining|additive\s+manufacturing|3d\s+printing|welding|casting|forming|molding|""" +
                """tribology|friction|wear|lubrication|vibration|structural\s+health|fatigue|fracture\s+mechanics|""" +
                """fluid\s+dynamics|fluid\s+mechanics|hydrodynamic\w*|aerodynamic\w*|heat\s+transfer|thermal\s+management|thermodynamic\w*|""" +
                """combustion|turbomachinery|propulsion|aerospace|aviation|satellite|spacecraft|automotive|vehicle\s+dynamics|""" +
                """finite\s+element|computational\s+mechanics|topology\s+optimization|numerical\s+methods\s+in\s+engineering|""" +
                """geotechnical|rock\s+mechanics|structural\s+engineering|structural\s+(?:load|behavior|behaviour|analysis|dynamics|design)|seismic\s+performance|concrete\s+and\s+cement|earthquake\s+engineering|""" +
                """building\s+energy|hvac|refrigeration|""" +
                // Materials / Metallurgy / Polymers / Nano / Coatings / Textile
                """material\w*|alloy\w*|intermetallic\w*|steel|titanium|aluminum|aluminium|magnesium|copper|superalloy|""" +
                """composite\w*|ceramic\w*|polymer\w*|elastomer\w*|hydrogel\w*|nanomaterial\w*|nanoparticle\w*|""" +
                """nanotube\w*|nanowire\w*|nanofiber\w*|graphene|2d\s+material|mxene|perovskite|quantum\s+dot|""" +
                """thin\s+film\w*|coating\w*|corrosion|surface\s+engineering|metallurg\w*|crystallograph\w*|crystal\s+structures?|""" +
                """ferroelectric\w*|piezoelectric\w*|magnetic\s+propert|superconduct\w*|thermoelectric\w*|molecular\s+conductors?|""" +
                """dielectric\w*|insulator\w*|elastici\w*|rheology|cellulose|textile\s+fiber\w*|ionic\s+liquid\w*|""" +
                // Chemical Engineering / Catalysis / Separation / Industrial Chemistry / Energy
                """chemical\s+engineering|catalys\w*|electrocatalys\w*|photocatalys\w*|zeolite|mof|metal-organic\s+framework|""" +
                """membrane\s+separation|adsorption|absorption|distillation|extraction|chromatograph\w*|spectroscop\w*|""" +
                """analytical\s+chemistry|electrochem\w*|polymerization|asymmetric\s+synthesis|organic\s+synthesis|organic\s+chemistry\s+synthesis|""" +
                """chemical\s+synthesis|coordination\s+chemistry|supercritical\s+water|""" +
                """wastewater\s+treatment|water\s+treatment|desalination|carbon\s+capture|co2\s+capture|""" +
                """process\s+engineering|process\s+control|process\s+optimization|""" +
                """petroleum\s+engineering|reservoir\s+engineering|oil\s+recovery|mining\s+engineering|mineral\s+processing|coal\s+and\s+coke|""" +
                """battery|batteries|lithium-ion|sodium-ion|solid-state\s+electrolyte|supercapacitor\w*|energy\s+storage|""" +
                """solar\s+cell\w*|photovoltaic\w*|wind\s+turbine\w*|wind\s+energy|renewable\s+energy|geothermal|""" +
                """fuel\s+cell\w*|hydrogen\s+production|hydrogen\s+storage|electrolyzer|water\s+splitting|""" +
                """nuclear\s+reactor|nuclear\s+engineering|fusion\s+energy|plasma\s+physics|plasma\s+diagnostics|plasma\s+engineering|""" +
                // Applied Physics / Quantum Tech / Instrumentation / Biomedical Engineering / Pharma
                """quantum\s+computing|quantum\s+information|quantum\s+communication|quantum\s+optics|quantum\s+sensing|""" +
                """condensed\s+matter|solid\s+state\s+physics|instrumentation|metrology|nondestructive\s+testing|""" +
                """x-ray\s+spectroscopy|electron\s+microscopy|synchrotron|""" +
                """biomedical\s+engineering|tissue\s+engineering|biomaterial\w*|brain-computer\s+interface|neural\s+engineering|""" +
                """computational\s+drug\s+discovery|drug\s+discovery|drug\s+development|drug\s+design|drug\s+delivery|""" +
                """medicinal\s+chemistry|pharmaceutical|pharmacology|biopharma|medical\s+device\w*|surgical\s+robot\w*|in\s+vitro\s+diagnostic|""" +
                """bioinformatics|medical\s+image|advanced\s+mri|prosthetic\w*|wearable\s+device|rehabilitation\s+robot|""" +
                """engineering\b|technology\b)""",
            RegexOption.IGNORE_CASE
        )

        private val EMERITUS_OR_RETIRED_TERMS = listOf(
            "emeritus", "emerita", "professor emeritus", "professor emerita",
            "retired professor", "荣休", "退休"
        )

        private val PURE_THEORY_OR_HUMANITIES_TERMS = listOf(
            "black hole", "cosmology and gravitation", "quantum chromodynamics",
            "galaxy formation", "string theory", "quantum gravity", "nuclear astrophysics",
            "variational analysis", "mathematical logic", "biological anthropology",
            "anthropology", "semiotics", "jurisprudence", "legal process",
            "criminology", "sociology", "archaeology", "theology",
            "ancient history", "literary criticism"
        )

        // 明确临床职业词（I1-2；裸 doctor / MD / PhD / doctorate 明确禁止加入）。
        private val CLINICAL_OCCUPATION_TERMS = listOf(
            "physician", "clinician", "surgeon", "attending surgeon", "general practitioner", "family practitioner",
            "attending physician", "resident physician", "consultant physician", "hospitalist",
            "cardiologist", "oncologist", "neurologist", "psychiatrist", "pediatrician",
            "paediatrician", "dermatologist", "anesthesiologist", "anaesthesiologist", "radiologist",
            "urologist", "gynecologist", "gynaecologist", "obstetrician", "ophthalmologist",
            "otolaryngologist", "gastroenterologist", "nephrologist", "pulmonologist",
            "rheumatologist", "endocrinologist", "hematologist", "haematologist", "pathologist",
            "orthopedist", "orthopaedist", "medical physicist", "head of medical physics",
            "dentist", "nurse practitioner", "clinical fellow", "chief resident",
            "医师", "医生", "主任医师", "副主任医师", "主治医师", "住院医师",
            "临床医生", "外科医生", "内科医生", "牙医"
        )

        // 医学域词（I1-3 + Plan 04 补全临床词形）。
        private val MEDICAL_DOMAIN_TERMS = listOf(
            "medicine", "medical", "medical physics", "clinical", "clinic", "patient", "hospital", "healthcare",
            "therapy", "disease", "oncology", "oncological", "cardiology", "cardiovascular",
            "surgery", "surgical", "diagnosis",
            "dental", "dentistry", "odontology", "oral medicine", "oral surgery",
            "orthodontics", "endodontics", "periodontics", "prosthodontics",
            "orthopedic", "orthopaedic", "orthopedics", "orthopaedics",
            "neurology", "neurological", "neurosurgery", "neuroscience",
            "pediatrics", "paediatrics", "pediatric", "paediatric", "neonatology", "child health",
            "dermatology", "anesthesiology", "anaesthesiology", "radiology", "radiological", "urology",
            "gynecology", "gynaecology", "obstetrics", "ophthalmology", "otolaryngology",
            "gastroenterology", "nephrology", "pulmonology", "rheumatology", "endocrinology",
            "hematology", "haematology", "pathology", "psychiatry", "internal medicine",
            "family medicine", "emergency medicine", "nursing", "public health", "critical care",
            "intensive care", "rehabilitation", "epidemiology", "hepatology", "geriatrics", "palliative",
            "医学", "临床", "患者", "医院", "疾病", "诊疗", "牙科", "口腔", "牙医学",
            "正畸", "牙髓", "牙周", "口腔颌面", "神经科", "神经学", "神经科学", "神经外科",
            "儿科", "小儿科", "儿童医学", "新生儿", "皮肤科", "麻醉科", "放射科", "泌尿科",
            "妇产科", "眼科", "耳鼻喉", "消化科", "肾脏科", "呼吸科", "风湿科", "内分泌科",
            "血液科", "病理科", "精神科", "内科", "急诊", "重症", "护理", "公共卫生"
        )

        // 制药研发白名单（I1-3；计划 Task 2 第 5 条，逐字规范）。
        private val PHARMA_WHITELIST_TERMS = listOf(
            "drug discovery", "drug development", "drug design", "drug delivery",
            "medicinal chemistry", "pharmaceutical", "pharmacology", "pharmacokinetics",
            "pharmacodynamics", "toxicology", "formulation", "preclinical", "biologics",
            "biopharma", "vaccine development", "therapeutic development", "target validation",
            "small molecule", "antibody development",
            "药物研发", "药物发现", "药物设计", "药剂", "制剂", "药代动力学", "毒理", "生物制药", "疫苗研发"
        )

        // 医疗器械研发白名单（I1-3；计划 Task 2 第 6 条，逐字规范）。
        private val DEVICE_WHITELIST_TERMS = listOf(
            "medical device", "biomedical engineering", "biomaterial", "biosensor",
            "in vitro diagnostic", "IVD", "medical imaging", "medical image", "implant", "prosthetic",
            "surgical robot", "medical instrumentation", "diagnostic device", "wearable medical",
            "医疗器械", "生物医学工程", "生物材料", "生物传感器", "体外诊断", "医学影像", "植入物", "假体", "手术机器人"
        )

        private val WHITELIST_TERMS = PHARMA_WHITELIST_TERMS + DEVICE_WHITELIST_TERMS

        // 明确 R&D/产品/工艺/设计/制造岗位（计划 Task 2 第 7 条）。
        private val PRODUCTION_ROLE_TERMS = listOf(
            "r d", "research and development", "rd", "product", "process", "design",
            "manufacturing", "engineer",
            "研发", "产品", "工艺", "设计", "制造", "工程师"
        )

        // 产品/工程/制造主题（计划 Task 2 第 7 条）。
        private val PRODUCTION_THEME_TERMS = listOf(
            "product", "engineering", "manufacturing", "production",
            "产品", "工程", "制造", "生产"
        )

        // 公司形态词（计划 Task 2 第 7 条）。
        private val COMPANY_TERMS = listOf(
            "inc", "incorporated", "ltd", "limited", "gmbh", "corp", "corporation",
            "company", "pharma", "biotech", "medtech",
            "有限公司", "制药", "生物科技", "医疗科技"
        )

        // 大学/研究所/实验室/教授/研究员/科学家语义（计划 Task 2 第 8 条）。
        private val RESEARCH_INSTITUTION_TERMS = listOf(
            "university", "institute", "laboratory", "lab", "professor", "researcher",
            "scientist", "research fellow", "academy", "college", "faculty",
            "大学", "研究所", "研究院", "实验室", "教授", "研究员", "科学家", "学院"
        )

        // 服务岗位（计划 Task 2 第 9 条：存在服务岗位且两分均不足 → SERVICE_ONLY）。
        private val SERVICE_ROLE_TERMS = listOf(
            "service", "services", "support", "sales", "consultant", "coordinator", "administrative",
            "客服", "服务", "销售", "顾问", "专员"
        )
    }
}
