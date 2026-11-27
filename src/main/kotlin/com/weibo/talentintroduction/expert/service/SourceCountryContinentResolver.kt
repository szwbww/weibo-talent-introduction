package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.expert.domain.CountryContinentMapping
import com.weibo.talentintroduction.mail.service.ExpertContactLocationCatalog
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Service
import java.util.Locale

sealed class ContinentResolution {
    data class Resolved(val prefix: Char) : ContinentResolution()
    data class Missing(val reason: String) : ContinentResolution()
    data class Ambiguous(val reason: String) : ContinentResolution()
}

/**
 * 将 `expert_manual_profile.source_country`（来源国家）映射为序号大洲字母（A/E/N/S/F/O）。
 *
 * 规则：
 * - 先拦截跨亚欧的「土耳其 / Turkey / Türkiye / TR」：带亚洲/亚侧线索 → `A`，带欧洲/欧侧线索 → `E`，未注明 → [ContinentResolution.Ambiguous]；
 * - 剥离括号备注（如 `意大利（最近任职地）` → `意大利`）后查中英文映射表、`ExpertContactLocationCatalog` 中文国名目录及 `CountryContinentMapping`；
 * - 无法识别时返回 [ContinentResolution.Missing]，绝不猜测发号。
 */
@Service
class SourceCountryContinentResolver(
    private val locationCatalog: ExpertContactLocationCatalog? = null
) {
    private val catalogLabelToCode: Map<String, String> by lazy {
        val result = linkedMapOf<String, String>()
        // Directly parse code/labelZh from JSON as fallback so unit tests do not fail on older JDK tzdb lacking newer IANA zones.
        runCatching {
            ClassPathResource("contact-country-timezones.json").inputStream.use { input ->
                val root = ObjectMapper().readTree(input)
                root.path("countries").forEach { node ->
                    val code = node.path("code").asText("").trim()
                    val labelZh = node.path("labelZh").asText("").trim().lowercase(Locale.ROOT)
                    if (code.isNotEmpty() && labelZh.isNotEmpty()) {
                        result[labelZh] = code
                    }
                }
            }
        }
        locationCatalog?.all()?.countries.orEmpty().forEach { entry ->
            val code = entry.code.trim()
            val labelZh = entry.labelZh.trim().lowercase(Locale.ROOT)
            if (code.isNotEmpty() && labelZh.isNotEmpty()) {
                result[labelZh] = code
            }
        }
        result
    }

    fun resolve(sourceCountry: String?): ContinentResolution {
        val raw = sourceCountry?.trim().orEmpty()
        if (raw.isEmpty()) {
            return ContinentResolution.Missing("来源国家未填写")
        }
        val rawLower = raw.lowercase(Locale.ROOT)
        if (isTurkeyMention(rawLower)) {
            val hasAsia = rawLower.contains("亚洲") || rawLower.contains("亚侧") ||
                rawLower.contains("asia") || rawLower.contains("anatolia")
            val hasEurope = rawLower.contains("欧洲") || rawLower.contains("欧侧") ||
                rawLower.contains("europe")
            return when {
                hasAsia && !hasEurope -> ContinentResolution.Resolved('A')
                hasEurope && !hasAsia -> ContinentResolution.Resolved('E')
                else -> ContinentResolution.Ambiguous("土耳其跨亚欧两洲，请注明亚洲侧/欧洲侧或手动填写序号")
            }
        }

        val stripped = PARENTHETICAL_REMARK.replace(raw, "").trim()
        if (stripped.isEmpty()) {
            return ContinentResolution.Missing("来源国家「$raw」缺少有效国家名称")
        }

        resolveSingleToken(stripped)?.let { return ContinentResolution.Resolved(it) }
        resolveSingleToken(raw)?.let { return ContinentResolution.Resolved(it) }

        return ContinentResolution.Missing("无法从来源国家「$raw」识别大洲，请规范填写国家或手动填写序号")
    }

    private fun resolveSingleToken(token: String): Char? {
        val key = token.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return null
        CHINESE_AND_ALIAS_PREFIX[key]?.let { return it }

        catalogLabelToCode[key]?.let { isoCode ->
            regionToPrefix(CountryContinentMapping.toRegion(isoCode))?.let { return it }
        }
        if (key.startsWith("中国") && key.length > 2) {
            val sub = key.removePrefix("中国").trim()
            CHINESE_AND_ALIAS_PREFIX[sub]?.let { return it }
        }

        return regionToPrefix(CountryContinentMapping.toRegion(key))
    }

    private fun isTurkeyMention(lower: String): Boolean =
        lower == "tr" || lower.contains("土耳其") || lower.contains("turkey") || lower.contains("türkiye")

    private fun regionToPrefix(region: String): Char? = when (region) {
        CountryContinentMapping.REGION_CHINA,
        CountryContinentMapping.REGION_ASIA_JK,
        CountryContinentMapping.REGION_ASIA_OTHER -> 'A'
        CountryContinentMapping.REGION_EUROPE -> 'E'
        CountryContinentMapping.REGION_NORTH_AMERICA -> 'N'
        CountryContinentMapping.REGION_SOUTH_AMERICA -> 'S'
        CountryContinentMapping.REGION_AFRICA -> 'F'
        CountryContinentMapping.REGION_OCEANIA -> 'O'
        else -> null
    }

    companion object {
        private val PARENTHETICAL_REMARK = Regex("\\s*[（(][^）)]*[）)]")

        private val CHINESE_AND_ALIAS_PREFIX: Map<String, Char> = buildMap {
            fun putAll(prefix: Char, vararg names: String) {
                names.forEach { put(it.lowercase(Locale.ROOT), prefix) }
            }

            // A - 亚洲 (Asia)
            putAll(
                'A',
                "中国", "中国大陆", "香港", "中国香港", "香港特别行政区", "中国香港特别行政区",
                "澳门", "中国澳门", "澳门特别行政区", "中国澳门特别行政区",
                "台湾", "中国台湾", "日本", "韩国", "朝鲜",
                "以色列", "印度", "巴基斯坦", "印度尼西亚", "印尼", "沙特阿拉伯", "沙特", "伊朗",
                "马来西亚", "大马", "也门", "新加坡", "泰国", "越南", "菲律宾", "阿联酋",
                "阿拉伯联合酋长国", "卡塔尔", "科威特", "阿曼", "巴林", "约旦", "黎巴嫩", "伊拉克",
                "叙利亚", "巴勒斯坦", "巴勒斯坦领土", "孟加拉国", "孟加拉", "斯里兰卡", "尼泊尔",
                "不丹", "马尔代夫", "缅甸", "柬埔寨", "老挝", "文莱", "东帝汶", "蒙古", "蒙古国",
                "哈萨克斯坦", "乌兹别克斯坦", "土库曼斯坦", "吉尔吉斯斯坦", "塔吉克斯坦",
                "阿富汗", "格鲁吉亚", "亚美尼亚", "阿塞拜疆", "塞浦路斯"
            )

            // E - 欧洲 (Europe)
            putAll(
                'E',
                "英国", "法国", "德国", "意大利", "西班牙", "葡萄牙", "荷兰", "比利时", "卢森堡",
                "瑞士", "奥地利", "匈牙利", "波兰", "捷克", "捷克共和国", "斯洛伐克", "罗马尼亚",
                "保加利亚", "希腊", "塞尔维亚", "克罗地亚", "斯洛文尼亚", "波黑",
                "波斯尼亚和黑塞哥维那", "黑山", "北马其顿", "马其顿", "阿尔巴尼亚", "摩尔多瓦",
                "乌克兰", "白俄罗斯", "俄罗斯", "爱尔兰", "冰岛", "丹麦", "挪威", "瑞典", "芬兰",
                "爱沙尼亚", "拉脱维亚", "立陶宛", "马耳他", "摩纳哥", "安道尔", "圣马力诺",
                "列支敦士登", "梵蒂冈"
            )

            // N - 北美 (North America)
            putAll(
                'N',
                "美国", "加拿大", "墨西哥", "危地马拉", "伯利兹", "洪都拉斯", "萨尔瓦多",
                "尼加拉瓜", "哥斯达黎加", "巴拿马", "古巴", "牙买加", "海地", "多米尼加",
                "多米尼加共和国", "巴哈马", "巴巴多斯", "特立尼达和多巴哥", "格林纳达", "格陵兰",
                "波多黎各"
            )

            // S - 南美 (South America)
            putAll(
                'S',
                "巴西", "阿根廷", "智利", "哥伦比亚", "秘鲁", "委内瑞拉", "厄瓜多尔",
                "玻利维亚", "巴拉圭", "乌拉圭", "圭亚那", "苏里南", "法属圭亚那"
            )

            // F - 非洲 (Africa)
            putAll(
                'F',
                "尼日利亚", "埃及", "南非", "摩洛哥", "阿尔及利亚", "突尼斯", "利比亚", "苏丹",
                "南苏丹", "埃塞俄比亚", "肯尼亚", "坦桑尼亚", "乌干达", "卢旺达", "布隆迪",
                "加纳", "科特迪瓦", "塞内加尔", "喀麦隆", "刚果", "刚果（布）", "刚果（金）",
                "刚果民主共和国", "刚果共和国", "安哥拉", "赞比亚", "津巴布韦", "莫桑比克",
                "纳米比亚", "博茨瓦纳", "马达加斯加", "毛里求斯", "塞舌尔", "马里", "尼日尔",
                "乍得", "布基纳法索", "多哥", "贝宁", "几内亚", "塞拉利昂", "利比里亚",
                "索马里", "吉布提", "厄立特里亚", "加蓬", "赤道几内亚", "马拉维", "莱索托",
                "斯威士兰", "冈比亚", "毛里塔尼亚", "佛得角", "中非", "中非共和国"
            )

            // O - 大洋洲 (Oceania)
            putAll(
                'O',
                "澳大利亚", "澳洲", "新西兰", "斐济", "巴布亚新几内亚", "萨摩亚", "汤加",
                "瓦努阿图", "所罗门群岛", "密克罗尼西亚", "帕劳", "马绍尔群岛", "基里巴斯",
                "瑙鲁", "图瓦卢"
            )
        }
    }
}
