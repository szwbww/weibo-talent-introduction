package com.weibo.talentintroduction.expert.domain

enum class ExpertPriorityGrade(val label: String) {
    S("S级"),
    A("A级"),
    B("B级"),
    C("C级"),
    D("D级");

    companion object {
        fun fromNullable(raw: String?): ExpertPriorityGrade? {
            val cleaned = raw?.trim()?.uppercase().orEmpty()
            if (cleaned.isEmpty()) return null
            return values().firstOrNull { it.name == cleaned }
        }
    }
}

enum class ExpertPriorityGroup(val label: String) {
    P1_OC_T1("P1 欧美日韩华人"),
    P2_OC_OTHER("P2 其他国家华人"),
    P3_T1("P3-一档 欧洲+美日韩以"),
    P3_T2("P3-二档 南美/亚他"),
    P3_T3("P3-三档 非洲/印巴"),
    P_WARN("国内任职预警")
}

enum class FullTimeIntentLevel(val label: String, val score: Int) {
    FULL_TIME("明确愿意全职", 8),
    PERIODIC_VISITS("支持定期来华访问", 6),
    FLEXIBLE("常规弹性/兼职合作", 4),
    REJECTED("拒绝申报/合作", 0);

    companion object {
        fun fromNullable(raw: String?): FullTimeIntentLevel? {
            val cleaned = raw?.trim()?.uppercase().orEmpty()
            if (cleaned.isEmpty()) return null
            return values().firstOrNull { it.name == cleaned }
        }
    }
}

enum class ChinaConnectionLevel(val label: String, val score: Int) {
    DEEP("深度联系", 7),
    MEDIUM("中度联系", 5),
    LIGHT("轻度联系", 2),
    NONE("暂无公开联系", 0);

    companion object {
        fun fromNullable(raw: String?): ChinaConnectionLevel? {
            val cleaned = raw?.trim()?.uppercase().orEmpty()
            if (cleaned.isEmpty()) return null
            return values().firstOrNull { it.name == cleaned }
        }
    }
}

enum class HighTechFieldLevel(val label: String, val score: Int) {
    CORE("核心高新产业", 10),
    ENERGY_CROSS("资源与新能源交叉", 8),
    GENERAL_CROSS("一般工程交叉", 6),
    EXCLUDED("非目标/排除学科", 0);

    companion object {
        fun fromNullable(raw: String?): HighTechFieldLevel? {
            val cleaned = raw?.trim()?.uppercase().orEmpty()
            if (cleaned.isEmpty()) return null
            return values().firstOrNull { it.name == cleaned }
        }
    }
}

data class MatchedEnterpriseItem(
    val enterpriseId: Long? = null,
    val name: String,
    val shortName: String,
    val level: String = "STRONG",
    val matchedTerms: List<String> = emptyList()
)

data class ScoreDimensionDetail(
    val key: String,
    val label: String,
    val score: Int,
    val maxScore: Int,
    val summary: String,
    val overridden: Boolean = false
)

data class ExpertPriorityManualOverrides(
    val overseasChinese: Boolean? = null,
    val geoTierOverride: String? = null,
    val fullTimeIntent: FullTimeIntentLevel? = null,
    val chinaConnection: ChinaConnectionLevel? = null,
    val highTechField: HighTechFieldLevel? = null,
    val enterpriseScoreOverride: Int? = null,
    val pinnedEnterprises: List<String>? = null,
    val note: String? = null
) {
    fun hasAnyOverride(): Boolean =
        overseasChinese != null ||
            !geoTierOverride.isNullOrBlank() ||
            fullTimeIntent != null ||
            chinaConnection != null ||
            highTechField != null ||
            enterpriseScoreOverride != null ||
            !pinnedEnterprises.isNullOrEmpty() ||
            !note.isNullOrBlank()
}

data class ExpertPriorityScoreSummary(
    val totalScore: Int,
    val rawScore: Int,
    val grade: String,
    val priorityGroup: String,
    val isOverseasChinese: Boolean,
    val anchorScore: Int,
    val fulltimeScore: Int,
    val chinaScore: Int,
    val hightechScore: Int,
    val researchScore: Int,
    val enterpriseScore: Int,
    val matchedEnterprises: List<MatchedEnterpriseItem> = emptyList(),
    val capped: Boolean = false,
    val capReasons: List<String> = emptyList(),
    val ruleVersion: String = "v4",
    val scoreSource: String = "AUTO",
    val computedAt: String
)

data class ExpertPriorityScoreDetail(
    val expertKey: String,
    val contactId: Long?,
    val summary: ExpertPriorityScoreSummary,
    val breakdown: List<ScoreDimensionDetail>,
    val manualOverrides: ExpertPriorityManualOverrides? = null,
    val inferredResearchAbility: String? = null,
    val updatedBy: String,
    val updatedAt: String
)

data class RecalculateAllScoresResponse(
    val totalEligible: Int,
    val scoredCount: Int,
    val backfilledResearchAbilityCount: Int,
    val skippedCount: Int
)

data class WillingEnterpriseOption(
    val id: Long,
    val name: String,
    val rdSummary: String
)

/** 领域事件：专家资料/标签/来信/状态变更后请求增量重算评分（仅跟进池或已有评分行）。 */
data class ExpertPriorityScoreDirtyEvent(
    val expertKey: String? = null,
    val contactId: Long? = null,
    val source: String = "AUTO",
    val actor: String = "system"
)

/** 领域事件：企业库新增/修改/删除/标签或导入变更后异步重算已有评分行的企业适配分。 */
data class WillingEnterprisesChangedEvent(
    val reason: String
)
