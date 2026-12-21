package com.weibo.talentintroduction.document.service

import java.util.Locale

/**
 * 专家「目标文件」目录分类单源规则。
 *
 * 供材料列表查询（ExpertMaterialService）、按目录打包下载（ExpertMaterialArchiveService）
 * 以及工作台计数口径共用，确保页面目录与导出 ZIP 目录结构完全一致。
 */
object MaterialCategoryCatalog {
    const val CATEGORY_CV = "简历CV"
    const val CATEGORY_DESENSITIZED_CV = "脱敏简历"
    const val CATEGORY_PASSPORT = "护照"
    const val CATEGORY_DEGREE = "学位证明"
    const val CATEGORY_EMPLOYMENT = "工作证明"
    const val CATEGORY_PUBLICATIONS = "论文"
    const val CATEGORY_PATENTS = "专利"
    const val CATEGORY_AWARDS = "荣誉证明"
    const val CATEGORY_CONFERENCE = "会议报告"
    const val CATEGORY_PROJECTS = "项目经历"
    const val CATEGORY_OTHER = "其他"
    const val CATEGORY_UNKNOWN = "未知"

    val ORDERED_CATEGORIES: List<String> = listOf(
        CATEGORY_CV,
        CATEGORY_DESENSITIZED_CV,
        CATEGORY_PASSPORT,
        CATEGORY_DEGREE,
        CATEGORY_EMPLOYMENT,
        CATEGORY_PUBLICATIONS,
        CATEGORY_PATENTS,
        CATEGORY_AWARDS,
        CATEGORY_CONFERENCE,
        CATEGORY_PROJECTS,
        CATEGORY_OTHER,
        CATEGORY_UNKNOWN
    )

    private val STANDARD_TAG_ALIASES: Map<String, String> = mapOf(
        "简历cv" to CATEGORY_CV,
        "简历" to CATEGORY_CV,
        "cv" to CATEGORY_CV,
        "英文简历" to CATEGORY_CV,
        "个人履历" to CATEGORY_CV,
        "脱敏简历" to CATEGORY_DESENSITIZED_CV,
        "护照" to CATEGORY_PASSPORT,
        "护照已过期" to CATEGORY_PASSPORT,
        "学位证明" to CATEGORY_DEGREE,
        "学历" to CATEGORY_DEGREE,
        "学历学位" to CATEGORY_DEGREE,
        "博士学位" to CATEGORY_DEGREE,
        "工作证明" to CATEGORY_EMPLOYMENT,
        "在职证明" to CATEGORY_EMPLOYMENT,
        "任职证明" to CATEGORY_EMPLOYMENT,
        "论文" to CATEGORY_PUBLICATIONS,
        "代表性成果" to CATEGORY_PUBLICATIONS,
        "论著目录" to CATEGORY_PUBLICATIONS,
        "专利" to CATEGORY_PATENTS,
        "专利材料" to CATEGORY_PATENTS,
        "软件著作权" to CATEGORY_PATENTS,
        "荣誉证明" to CATEGORY_AWARDS,
        "荣誉相关材料" to CATEGORY_AWARDS,
        "国家级荣誉" to CATEGORY_AWARDS,
        "国际行业荣誉" to CATEGORY_AWARDS,
        "高校学术表彰" to CATEGORY_AWARDS,
        "会议报告" to CATEGORY_CONFERENCE,
        "会议材料" to CATEGORY_CONFERENCE,
        "会议手册" to CATEGORY_CONFERENCE,
        "会议摘要集" to CATEGORY_CONFERENCE,
        "国际会议任职" to CATEGORY_CONFERENCE,
        "特邀讲座" to CATEGORY_CONFERENCE,
        "项目经历" to CATEGORY_PROJECTS,
        "科研成果" to CATEGORY_PROJECTS,
        "项目" to CATEGORY_PROJECTS
    )

    private val MERGED_OR_OTHER_TAGS: Set<String> = setOf(
        "其他",
        "合并文件",
        "个人证明合集",
        "合集"
    )

    private val UNKNOWN_OR_PENDING_TAGS: Set<String> = setOf(
        "未知",
        "待核验",
        "无效",
        "无效待核验",
        "签名图片"
    )

    private val ARCHIVE_MIME_TYPES: Set<String> = setOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/vnd.rar",
        "application/x-rar",
        "application/x-rar-compressed",
        "application/x-7z-compressed"
    )

    const val ARCHIVE_SQL = """(
        BINARY LOWER(TRIM(COALESCE(a.file_name, ''))) LIKE '%.zip'
        OR BINARY LOWER(TRIM(COALESCE(a.file_name, ''))) LIKE '%.rar'
        OR BINARY LOWER(TRIM(COALESCE(a.file_name, ''))) LIKE '%.7z'
        OR BINARY LOWER(TRIM(SUBSTRING_INDEX(COALESCE(a.content_type, ''), ';', 1)))
            IN ('application/zip', 'application/x-zip-compressed', 'application/vnd.rar',
                'application/x-rar', 'application/x-rar-compressed', 'application/x-7z-compressed')
    )"""

    fun isArchiveFile(fileName: String, contentType: String?): Boolean {
        val name = fileName.trim().lowercase(Locale.ROOT)
        if (name.endsWith(".zip") || name.endsWith(".rar") || name.endsWith(".7z")) {
            return true
        }
        val mime = contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        return mime in ARCHIVE_MIME_TYPES
    }

    /**
     * 按标签决定目标目录：
     * 1. 无标签 / 显式「未知」「待核验」「无效待核验」「签名图片」且无其他有效分类 → 「未知」；
     * 2. 显式「合并文件」「个人证明合集」或同时命中 ≥2 个不同标准材料分类 → 「其他」；
     * 3. 命中单一标准材料分类（含独立目录「脱敏简历」） → 该标准目录；
     * 4. 带有其他非标准有效标签（如推荐信、技术宣传页、培训证书等） → 「其他」。
     */
    fun resolveCategory(tags: List<String>): String {
        val cleaned = tags.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) {
            return CATEGORY_UNKNOWN
        }
        val lowered = cleaned.map { it.lowercase(Locale.ROOT) }
        if (lowered.any { it == "未知" || it == "无效待核验" || it == "待核验" || it == "无效" }) {
            return CATEGORY_UNKNOWN
        }
        if (lowered.all { it in UNKNOWN_OR_PENDING_TAGS }) {
            return CATEGORY_UNKNOWN
        }
        if (lowered.any { it == "合并文件" || it == "个人证明合集" || it == "合集" }) {
            return CATEGORY_OTHER
        }
        val matchedStandard = linkedSetOf<String>()
        lowered.forEach { tag ->
            STANDARD_TAG_ALIASES[tag]?.let(matchedStandard::add)
        }
        if (matchedStandard.size == 1) {
            return matchedStandard.single()
        }
        if (matchedStandard.size == 2 && matchedStandard.containsAll(setOf(CATEGORY_CV, CATEGORY_DESENSITIZED_CV))) {
            return CATEGORY_DESENSITIZED_CV
        }
        if (matchedStandard.size >= 2) {
            return CATEGORY_OTHER
        }
        if (lowered.any { it in MERGED_OR_OTHER_TAGS }) {
            return CATEGORY_OTHER
        }
        // 非标准但已有明确业务标签（如技术宣传页、推荐信、培训证书等）归入「其他」
        return CATEGORY_OTHER
    }

    fun categoryOrderIndex(category: String): Int {
        val idx = ORDERED_CATEGORIES.indexOf(category)
        return if (idx >= 0) idx else ORDERED_CATEGORIES.size
    }
}
