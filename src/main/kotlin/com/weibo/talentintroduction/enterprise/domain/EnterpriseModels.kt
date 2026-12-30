package com.weibo.talentintroduction.enterprise.domain

import org.springframework.data.annotation.Id
import org.springframework.data.relational.core.mapping.Table
import java.time.LocalDateTime

enum class EnterpriseCooperationStatus(val label: String) {
    ACTIVE("正常配合"),
    LIMITED("有限配合"),
    NON_COOPERATIVE("不配合"),
    UNKNOWN("待确认");

    companion object {
        fun fromNullable(value: String?): EnterpriseCooperationStatus {
            val raw = value?.trim().orEmpty()
            if (raw.isBlank()) return ACTIVE
            return when (raw.uppercase()) {
                "ACTIVE", "正常", "正常配合", "配合", "积极配合" -> ACTIVE
                "LIMITED", "有限配合" -> LIMITED
                "NON_COOPERATIVE", "不配合", "暂不配合", "否" -> NON_COOPERATIVE
                "UNKNOWN", "待确认", "未知" -> UNKNOWN
                else -> entries.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.label == raw } ?: ACTIVE
            }
        }
    }
}

enum class WordCloudCategory {
    RD,
    HIGHLIGHT;

    companion object {
        fun fromNullable(value: String?): WordCloudCategory {
            val raw = value?.trim().orEmpty().uppercase()
            return when (raw) {
                "HIGHLIGHT", "突出点", "亮点", "企业突出点", "HONOR" -> HIGHLIGHT
                else -> RD
            }
        }
    }
}

data class WordCloudItem(
    val term: String,
    val category: WordCloudCategory = WordCloudCategory.RD,
    val weight: Int = 4
)

@Table("enterprise")
data class Enterprise(
    @Id
    val id: Long? = null,
    val name: String,
    val province: String = "",
    val city: String = "",
    val district: String = "",
    val zone: String = "",
    val tagsJson: String = "[]",
    val wordCloudJson: String = "[]",
    val rdSummary: String = "",
    val profile: String = "",
    val cooperationStatus: String = EnterpriseCooperationStatus.ACTIVE.name,
    val remark: String = "",
    val sourceBatch: String = "",
    val createdAt: LocalDateTime = LocalDateTime.now(),
    val updatedAt: LocalDateTime = LocalDateTime.now()
)

data class EnterpriseView(
    val id: Long,
    val name: String,
    val province: String,
    val city: String,
    val district: String,
    val zone: String,
    val tags: List<String>,
    val wordCloud: List<WordCloudItem>,
    val rdSummary: String,
    val profile: String,
    val cooperationStatus: String,
    val cooperationStatusLabel: String,
    val remark: String,
    val sourceBatch: String,
    val createdAt: String,
    val updatedAt: String
)

data class TagCountItem(
    val tag: String,
    val count: Int
)

data class EnterpriseFilterOptions(
    val provinces: List<String>,
    val cities: List<String>,
    val districts: List<String>,
    val tags: List<TagCountItem>
)

data class EnterpriseListResponse(
    val items: List<EnterpriseView>,
    val total: Int,
    val page: Int,
    val size: Int,
    val allTotal: Int,
    val filterOptions: EnterpriseFilterOptions
)

data class EnterpriseUpsertRequest(
    val name: String,
    val province: String? = null,
    val city: String? = null,
    val district: String? = null,
    val zone: String? = null,
    val tags: List<String>? = null,
    val wordCloud: List<WordCloudItem>? = null,
    val rdSummary: String? = null,
    val profile: String? = null,
    val cooperationStatus: String? = null,
    val remark: String? = null,
    val sourceBatch: String? = null
)

data class EnterpriseBatchTagsRequest(
    val ids: List<Long>,
    val mode: String = "ADD", // ADD | REPLACE | REMOVE
    val tags: List<String>
)

data class EnterpriseBatchTagsResponse(
    val updatedCount: Int
)

data class EnterpriseWordCloudGenerateRequest(
    val name: String? = null,
    val rdSummary: String? = null,
    val profile: String? = null,
    val remark: String? = null
)

data class EnterpriseWordCloudGenerateResponse(
    val wordCloud: List<WordCloudItem>,
    val usedLlm: Boolean
)

data class EnterpriseImportRow(
    val name: String,
    val province: String,
    val city: String,
    val district: String,
    val zone: String,
    val tags: List<String>,
    val rdTerms: List<String>,
    val highlightTerms: List<String>,
    val cooperationStatus: EnterpriseCooperationStatus,
    val remark: String,
    val rdSummary: String,
    val profile: String
)

data class EnterpriseImportResult(
    val totalRows: Int,
    val insertedCount: Int,
    val updatedCount: Int,
    val skippedCount: Int,
    val errors: List<String>
)
