package com.weibo.talentintroduction.mail.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import java.util.Locale

/**
 * 出站抄送地址规范化与 JSON 编解码单源。
 * - 空列表持久为 NULL（唯一 absence 形态，不写 []）；
 * - 校验格式、长度与数量上限，去重保序，并剔除与主送相同的地址。
 */
object CcRecipientsCodec {
    const val MAX_CC_RECIPIENTS = 10
    const val MAX_EMAIL_LENGTH = 254

    private val EMAIL_REGEX = Regex("^[^@\\s<>\"',;]+@[^@\\s<>\"',;]+\\.[^@\\s<>\"',;]+$")
    private val mapper = ObjectMapper().registerModule(KotlinModule.Builder().build())

    fun normalizeAndValidate(raw: List<String>?, primaryTo: String? = null): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        val normalizedTo = primaryTo?.trim()?.lowercase(Locale.ROOT)
        val result = LinkedHashSet<String>()
        raw.forEach { item ->
            val trimmed = item.trim().lowercase(Locale.ROOT)
            if (trimmed.isEmpty()) return@forEach
            require(trimmed.length <= MAX_EMAIL_LENGTH && trimmed.none { it.isISOControl() } && EMAIL_REGEX.matches(trimmed)) {
                "抄送邮箱格式无效：$item"
            }
            if (normalizedTo == null || trimmed != normalizedTo) {
                result.add(trimmed)
            }
        }
        require(result.size <= MAX_CC_RECIPIENTS) {
            "抄送邮箱最多 $MAX_CC_RECIPIENTS 个"
        }
        return result.toList()
    }

    fun serialize(cc: List<String>): String? {
        if (cc.isEmpty()) return null
        return mapper.writeValueAsString(cc)
    }

    fun parseOrEmpty(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            mapper.readValue<List<String>>(json)
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }
}
