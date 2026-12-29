package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import java.text.Normalizer
import java.util.Locale

/**
 * 外联源头安全硬拦截规则（纯函数，无外部状态）。
 *
 * - [evaluateDiscoveryOutreachSafety] 仅对 [DiscoveryIdentity.isDiscovery] 为 true 的档案生效；
 * - [evaluateAllOutreachSafety] 对全部档案（含存量非发现）生效。
 * 不读取 `expert.country`（所在地排除由 `DiscoveryAdmissionPolicy.excludedLocation` 独立负责），
 * 也不侵入 `RecipientScope.mismatchKeys`（避免隐式条件覆盖显式筛选或人工批准）。
 */
object OutreachTargetSafetyRules {
    const val MAINLAND_CHINA_TARGET = "MAINLAND_CHINA_TARGET"
    const val HK_MO_TW_TARGET = "HK_MO_TW_TARGET"
    const val SANCTIONED_JURISDICTION = "SANCTIONED_JURISDICTION"
    const val STUDENT_OR_ALUMNI_EMAIL = "STUDENT_OR_ALUMNI_EMAIL"
    const val SENSITIVE_ORG_EMAIL = "SENSITIVE_ORG_EMAIL"
    const val COAUTHOR_EMAIL_NAME_CONFLICT = "COAUTHOR_EMAIL_NAME_CONFLICT"
    const val MANUAL_NEGATIVE_TAG = "MANUAL_NEGATIVE_TAG"

    private val SANCTIONED_DOMAINS = setOf("sharif.edu")
    private val SANCTIONED_TLD_SUFFIXES = listOf(".ir", ".kp", ".sy", ".cu", ".sd")
    private val HK_MO_TW_TLD_SUFFIXES = listOf(".hk", ".mo", ".tw")
    private val MANUAL_NEGATIVE_TAG_SUBSTRINGS = listOf(
        "专业不合适", "职称不合适", "学历不合适", "年龄不合适", "国籍不合适",
        "不合适", "不符合", "不匹配", "邮箱异常", "拒绝合作", "拒绝申报",
        "黑名单", "已退休", "非博士"
    )

    private val MAINLAND_EMAIL_DOMAINS = setOf(
        "163.com", "126.com", "qq.com", "foxmail.com", "sina.com", "sina.cn",
        "yeah.net", "sohu.com", "139.com", "189.cn", "aliyun.com", "sustech.edu"
    )

    private val HK_MO_TW_TERMS = listOf(
        "hong kong", "macau", "macao", "taiwan", "taipei", "hsinchu",
        "kaohsiung", "tainan", "taichung", "香港", "澳门", "台湾", "臺灣"
    )

    private val MAINLAND_INSTITUTIONS = listOf(
        "chinese academy of sciences",
        "chinese academy of engineering",
        "tsinghua university",
        "peking university",
        "zhejiang university",
        "fudan university",
        "shanghai jiao tong",
        "nanjing university",
        "university of science and technology of china",
        "harbin institute of technology",
        "xi'an jiaotong",
        "xian jiaotong",
        "wuhan university",
        "huazhong university",
        "sun yat-sen university",
        "sun yat sen university",
        "sichuan university",
        "beihang university",
        "tongji university",
        "nankai university",
        "tianjin university",
        "shandong university",
        "jilin university",
        "xiamen university",
        "southeast university",
        "central south university",
        "dalian university of technology",
        "northwestern polytechnical university",
        "beijing institute of technology",
        "south china university",
        "chongqing university",
        "electronic science and technology of china",
        "hefei university of technology",
        "ocean university of china",
        "soochow university",
        "shenzhen university",
        "southern university of science and technology",
        "westlake university",
        "中国科学院"
    )

    private val STUDENT_DOMAIN_LABELS = setOf(
        "student", "students", "stu", "mails", "alumni", "alum", "postgrad", "grad"
    )

    private val STUDENT_SPECIFIC_DOMAINS = setOf(
        "e.ntu.edu.sg", "u.nus.edu", "connect.ust.hk", "connect.hku.hk",
        "link.cuhk.edu.hk", "g.ucla.edu", "buckeyemail.osu.edu",
        "terpmail.umd.edu", "mymail.unisa.edu.au", "aggienetwork.com"
    )

    private val SENSITIVE_ORG_DOMAINS = setOf(
        "anthropic.com", "openai.com", "deepmind.com", "x.ai", "palantir.com",
        "anduril.com", "scale.com", "lockheedmartin.com", "raytheon.com",
        "rtx.com", "northropgrumman.com", "boeing.com", "baesystems.com"
    )

    private val PUBLIC_OR_PLACEHOLDER_SEGMENTS = setOf(
        "info", "admin", "office", "contact", "support", "team", "group", "lab", "labs",
        "dept", "department", "research", "faculty", "prof", "professor", "doctor",
        "chair", "dean", "director", "secretary", "mail", "email", "service", "user",
        "test", "sample", "synthetic", "example", "author", "expert", "member",
        "press", "media", "hr", "jobs", "career", "inquiry", "project", "center",
        "centre", "institute", "studio"
    )

    private val COMBINING_MARKS = Regex("\\p{M}+")
    private val ROR_URL_NOISE = Regex("https?://ror\\.org/", RegexOption.IGNORE_CASE)
    private val ASCII_LETTERS_ONLY = Regex("^[a-z]+$")
    private val STUDENT_G_EDU_DOMAIN = Regex("^g\\.[a-z0-9-]+\\.edu$")
    private val STUDENT_MY_ACADEMIC_DOMAIN = Regex("^my\\.[a-z0-9-]+\\.(?:edu|ac)(?:\\.[a-z]{2})?$")
    private val PURE_STUDENT_NUMBER = Regex("^\\d{7,}$")
    private val PREFIX_STUDENT_NUMBER = Regex("^[a-z]{1,2}\\d{7,}$")
    private val COHORT_YEAR_STUDENT = Regex(".*\\.(?:19|20)\\d{2}$")
    private val TRAILING_DIGITS = Regex("\\d+$")
    private val LOCAL_SPLIT = Regex("[._-]+")
    private val WORD_SPLIT = Regex("[^a-z]+")

    fun evaluateDiscoveryOutreachSafety(expert: ExpertProfile): List<String> {
        if (!DiscoveryIdentity.isDiscovery(expert)) return emptyList()
        return evaluateAllOutreachSafety(expert)
    }

    /** 机构/任职文本非空且不是原始 ROR URL 噪声（如 `"1https://ror.org/..."`）。 */
    fun hasValidOrganizationText(text: String?): Boolean =
        !text.isNullOrBlank() && !ROR_URL_NOISE.containsMatchIn(text)

    fun evaluateAllOutreachSafety(expert: ExpertProfile): List<String> {
        val reasons = mutableListOf<String>()
        val email = expert.email?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val atIndex = email.indexOf('@')
        val localPart = if (atIndex > 0) email.substring(0, atIndex).substringBefore('+') else ""
        val domain = if (atIndex >= 0 && atIndex < email.lastIndex) email.substring(atIndex + 1) else ""

        val primaryOrg = expert.institution?.takeIf { hasValidOrganizationText(it) }
            ?: expert.employment
                ?.substringBefore('、')
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { hasValidOrganizationText(it) }

        if (isMainlandChinaTarget(domain, primaryOrg)) {
            reasons += MAINLAND_CHINA_TARGET
        }
        if (isHkMoTwTarget(domain, primaryOrg)) {
            reasons += HK_MO_TW_TARGET
        }
        if (isSanctionedJurisdiction(domain)) {
            reasons += SANCTIONED_JURISDICTION
        }
        if (isStudentOrAlumniEmail(localPart, domain, expert.institutionType)) {
            reasons += STUDENT_OR_ALUMNI_EMAIL
        }
        if (isSensitiveOrgEmail(domain)) {
            reasons += SENSITIVE_ORG_EMAIL
        }
        if (hasCoauthorEmailNameConflict(localPart, expert.givenNames, expert.familyNames)) {
            reasons += COAUTHOR_EMAIL_NAME_CONFLICT
        }
        if (hasManualNegativeTag(expert.tags)) {
            reasons += MANUAL_NEGATIVE_TAG
        }
        return reasons
    }

    /** 供核验 Gate 等处复用的机构/域名排除判断：返回命中的原因码，或 null。 */
    fun excludedInstitutionReason(institution: String?, emailDomain: String? = null): String? {
        val domain = emailDomain?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (isMainlandChinaTarget(domain, institution)) return MAINLAND_CHINA_TARGET
        if (isHkMoTwTarget(domain, institution)) return HK_MO_TW_TARGET
        if (isSanctionedJurisdiction(domain)) return SANCTIONED_JURISDICTION
        return null
    }

    fun hasManualNegativeTag(tags: List<String>?): Boolean =
        tags.orEmpty().any { raw ->
            val tag = raw.trim()
            tag.isNotEmpty() && (tag == "curated_excluded" || MANUAL_NEGATIVE_TAG_SUBSTRINGS.any { tag.contains(it) })
        }

    private fun isHkMoTwTarget(domain: String, institution: String?): Boolean {
        if (domain.isNotEmpty()) {
            if (HK_MO_TW_TLD_SUFFIXES.any { domain == it.removePrefix(".") || domain.endsWith(it) }) return true
        }
        val normalizedInstitution = institution?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return normalizedInstitution.isNotEmpty() && HK_MO_TW_TERMS.any { normalizedInstitution.contains(it) }
    }

    private fun isSanctionedJurisdiction(domain: String): Boolean {
        if (domain.isEmpty()) return false
        if (SANCTIONED_TLD_SUFFIXES.any { domain == it.removePrefix(".") || domain.endsWith(it) }) return true
        return matchesDomainOrSubdomain(domain, SANCTIONED_DOMAINS)
    }

    private fun isMainlandChinaTarget(domain: String, institution: String?): Boolean {
        if (domain.isNotEmpty()) {
            if (domain == "cn" || domain.endsWith(".cn")) return true
            if (matchesDomainOrSubdomain(domain, MAINLAND_EMAIL_DOMAINS)) return true
        }
        val normalizedInstitution = institution?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedInstitution.isEmpty()) return false
        if (HK_MO_TW_TERMS.any { normalizedInstitution.contains(it) }) return false
        return MAINLAND_INSTITUTIONS.any { normalizedInstitution.contains(it) }
    }

    private fun isStudentOrAlumniEmail(localPart: String, domain: String, institutionType: String?): Boolean {
        if (domain.isEmpty()) return false
        val labels = domain.split('.')
        if (labels.any { it in STUDENT_DOMAIN_LABELS }) return true
        if (matchesDomainOrSubdomain(domain, STUDENT_SPECIFIC_DOMAINS)) return true
        if (STUDENT_G_EDU_DOMAIN.matches(domain) || STUDENT_MY_ACADEMIC_DOMAIN.matches(domain)) return true

        val isAcademic = labels.contains("edu") ||
            labels.contains("ac") ||
            domain.contains(".edu.") ||
            domain.contains(".ac.") ||
            domain.contains("uni-") ||
            domain.contains(".uni.") ||
            institutionType?.equals("education", ignoreCase = true) == true
        if (isAcademic && localPart.isNotEmpty()) {
            if (PURE_STUDENT_NUMBER.matches(localPart) ||
                PREFIX_STUDENT_NUMBER.matches(localPart) ||
                COHORT_YEAR_STUDENT.matches(localPart)
            ) {
                return true
            }
        }
        return false
    }

    private fun isSensitiveOrgEmail(domain: String): Boolean {
        if (domain.isEmpty()) return false
        if (matchesDomainOrSubdomain(domain, SENSITIVE_ORG_DOMAINS)) return true
        return domain == "gov" || domain.endsWith(".gov") || domain.contains(".gov.") ||
            domain == "mil" || domain.endsWith(".mil") || domain.contains(".mil.")
    }

    private fun hasCoauthorEmailNameConflict(localPart: String, givenNames: String?, familyNames: String?): Boolean {
        if (localPart.isEmpty() || givenNames.isNullOrBlank() || familyNames.isNullOrBlank()) return false
        val segments = localPart.split(LOCAL_SPLIT)
            .map { it.replace(TRAILING_DIGITS, "") }
            .filter { it.isNotEmpty() }
        if (segments.size < 2) return false
        if (segments.any { !ASCII_LETTERS_ONLY.matches(it) }) return false
        if (segments.any { it in PUBLIC_OR_PLACEHOLDER_SEGMENTS }) return false

        val nameInfo = buildNameTokens(givenNames, familyNames)
        if (nameInfo.words.isEmpty()) return false

        val longSegments = segments.filter { it.length >= 3 }
        val shortSegments = segments.filter { it.length in 1..2 }

        // Form A: 双全名段 (e.g. muzammal.naseer, baghdasar.baghdasaryan)
        if (longSegments.size >= 2) {
            val anyLongMatch = longSegments.any { matchesWord(it, nameInfo) }
            val anyShortMatch = shortSegments.any { matchesInitials(it, nameInfo.initials) }
            return !anyLongMatch && !anyShortMatch
        }

        // Form B: 首字母 + 姓氏 (e.g. m.waehlisch, f.petiziol)
        if (segments.size == 2 && shortSegments.size == 1) {
            val initSeg = shortSegments.single()
            val lastSeg = segments.first { it != initSeg }
            if (lastSeg.length >= 5) {
                return !matchesInitials(initSeg, nameInfo.initials) && !matchesWord(lastSeg, nameInfo)
            }
        }
        return false
    }

    private data class NameTokens(
        val words: Set<String>,
        val initials: Set<Char>,
        val initialStrings: Set<String>
    )

    private fun buildNameTokens(givenNames: String, familyNames: String): NameTokens {
        val givenWords = extractWords(givenNames)
        val familyWords = extractWords(familyNames)
        val words = LinkedHashSet<String>()
        words += givenWords
        words += familyWords
        extractJoinedVariants(givenNames).filter { it.length >= 2 }.let { words += it }
        extractJoinedVariants(familyNames).filter { it.length >= 2 }.let { words += it }

        val allBaseWords = extractBaseWords(givenNames) + extractBaseWords(familyNames)
        val initials = allBaseWords.mapNotNull { it.firstOrNull() }.toSet()
        val initialStrings = buildSet {
            val gInit = extractBaseWords(givenNames).mapNotNull { it.firstOrNull() }.joinToString("")
            val fInit = extractBaseWords(familyNames).mapNotNull { it.firstOrNull() }.joinToString("")
            if (gInit.length >= 2) add(gInit)
            if (fInit.length >= 2) add(fInit)
            if ((gInit + fInit).length >= 2) add(gInit + fInit)
            if ((fInit + gInit).length >= 2) add(fInit + gInit)
        }
        return NameTokens(words, initials, initialStrings)
    }

    private fun extractBaseWords(raw: String): List<String> =
        foldPlainAscii(raw).split(WORD_SPLIT).filter { it.isNotEmpty() }

    private fun extractWords(raw: String): Set<String> {
        val out = LinkedHashSet<String>()
        out += foldPlainAscii(raw).split(WORD_SPLIT).filter { it.length >= 2 }
        out += foldExpandedAscii(raw).split(WORD_SPLIT).filter { it.length >= 2 }
        return out
    }

    private fun extractJoinedVariants(raw: String): Set<String> {
        val plain = foldPlainAscii(raw).split(WORD_SPLIT).filter { it.isNotEmpty() }.joinToString("")
        val expanded = foldExpandedAscii(raw).split(WORD_SPLIT).filter { it.isNotEmpty() }.joinToString("")
        return setOf(plain, expanded).filter { it.isNotEmpty() }.toSet()
    }

    private fun foldPlainAscii(raw: String): String {
        val lowered = raw.lowercase(Locale.ROOT)
            .replace("ß", "ss")
            .replace("ø", "o")
            .replace("ł", "l")
            .replace("æ", "ae")
            .replace("œ", "oe")
        return Normalizer.normalize(lowered, Normalizer.Form.NFKD)
            .replace(COMBINING_MARKS, "")
    }

    private fun foldExpandedAscii(raw: String): String {
        val lowered = raw.lowercase(Locale.ROOT)
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("ß", "ss")
            .replace("ø", "o")
            .replace("ł", "l")
            .replace("æ", "ae")
            .replace("œ", "oe")
        return Normalizer.normalize(lowered, Normalizer.Form.NFKD)
            .replace(COMBINING_MARKS, "")
    }

    private fun matchesWord(seg: String, nameInfo: NameTokens): Boolean {
        if (seg in nameInfo.initialStrings) return true
        return nameInfo.words.any { w ->
            w.length >= 2 && (
                seg == w ||
                    w.startsWith(seg) ||
                    seg.startsWith(w) ||
                    (seg.length >= 4 && w.length >= 4 && seg.take(4) == w.take(4))
                )
        }
    }

    private fun matchesInitials(seg: String, initials: Set<Char>): Boolean =
        seg.isNotEmpty() && seg.all { it in initials }

    private fun matchesDomainOrSubdomain(domain: String, blockedDomains: Set<String>): Boolean =
        blockedDomains.any { blocked -> domain == blocked || domain.endsWith(".$blocked") }
}
