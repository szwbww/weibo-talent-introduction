package com.weibo.talentintroduction.enterprise.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.enterprise.domain.WordCloudCategory
import com.weibo.talentintroduction.enterprise.domain.WordCloudItem
import com.weibo.talentintroduction.llm.service.LlmChatMessage
import com.weibo.talentintroduction.llm.service.LlmDraftClient
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

@Component
class EnterpriseWordCloudGenerator(
    private val llmDraftClientProvider: ObjectProvider<LlmDraftClient>,
    private val objectMapper: ObjectMapper
) {
    private val logger = LoggerFactory.getLogger(EnterpriseWordCloudGenerator::class.java)

    data class GenerationResult(
        val items: List<WordCloudItem>,
        val usedLlm: Boolean
    )

    fun generate(
        name: String,
        rdSummary: String,
        profile: String,
        remark: String = ""
    ): GenerationResult {
        val client = llmDraftClientProvider.ifAvailable
        if (client != null) {
            try {
                val llmItems = generateViaLlm(client, name, rdSummary, profile, remark)
                if (llmItems.isNotEmpty()) {
                    return GenerationResult(llmItems, usedLlm = true)
                }
            } catch (ex: Exception) {
                logger.warn("Enterprise word-cloud LLM generation failed for '{}': {}", name, ex.message)
            }
        }
        return GenerationResult(
            items = extractRuleBased(name, rdSummary, profile, remark),
            usedLlm = false
        )
    }

    private fun generateViaLlm(
        client: LlmDraftClient,
        name: String,
        rdSummary: String,
        profile: String,
        remark: String
    ): List<WordCloudItem> {
        val systemPrompt = """
            你是高层次人才匹配分析师。请基于给定的企业信息，提炼用于专家-企业匹配的双类企业词云，只返回严格的 JSON 数组，不要输出 Markdown 代码块或任何解释文字。
            每个数组元素格式为：{"term":"词条","category":"RD或HIGHLIGHT","weight":1到5的整数}
            规则：
            1. category="RD"（研发方向词，3~6个）：提炼核心技术、细分产品、材料、工艺或应用场景（每个词2~12字），去掉“制造业/其他/产品/技术”等空泛词。
            2. category="HIGHLIGHT"（企业突出点词，0~4个）：提炼上市地位、专精特新小巨人、博后站、独角兽、细分市占率排名、国产替代、头部客户/战投等客观亮点；若材料中无明确亮点则可不生成，严禁编造。
            3. weight 为 1~5 整数，核心方向和核心亮点给 5，次重点给 4 或 3。
        """.trimIndent()
        val userPrompt = buildString {
            appendLine("企业名称：$name")
            if (rdSummary.isNotBlank()) appendLine("研发/产业方向：$rdSummary")
            if (profile.isNotBlank()) appendLine("企业简介：${profile.take(1800)}")
            if (remark.isNotBlank()) appendLine("备注：${remark.take(400)}")
        }
        val raw = client.chat(
            listOf(
                LlmChatMessage("system", systemPrompt),
                LlmChatMessage("user", userPrompt)
            ),
            temperature = 0.2
        ) ?: return emptyList()
        return parseLlmJson(raw)
    }

    internal fun parseLlmJson(raw: String): List<WordCloudItem> {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('[')
        val end = trimmed.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val jsonSlice = trimmed.substring(start, end + 1)
        val node: JsonNode = objectMapper.readTree(jsonSlice)
        if (!node.isArray) return emptyList()
        val dedup = linkedMapOf<String, WordCloudItem>()
        for (el in node) {
            val term = el.path("term").asText("").trim()
            if (term.length < 2 || term.length > 20) continue
            val category = WordCloudCategory.fromNullable(el.path("category").asText("RD"))
            val weight = el.path("weight").asInt(4).coerceIn(1, 5)
            val key = "${category.name}:${term.lowercase()}"
            dedup.putIfAbsent(key, WordCloudItem(term = term, category = category, weight = weight))
            if (dedup.size >= 12) break
        }
        return dedup.values.toList()
    }

    fun extractRuleBased(
        name: String,
        rdSummary: String,
        profile: String,
        remark: String = ""
    ): List<WordCloudItem> {
        val rdItems = mutableListOf<WordCloudItem>()
        val rdSeen = mutableSetOf<String>()

        fun addRd(raw: String, weight: Int) {
            val cleaned = cleanRdTerm(raw)
            if (cleaned.length < 2 || cleaned.length > 16) return
            if (cleaned in STOP_TERMS) return
            if (rdSeen.add(cleaned.lowercase())) {
                rdItems.add(WordCloudItem(cleaned, WordCloudCategory.RD, weight.coerceIn(1, 5)))
            }
        }

        val expanded = PAREN_REGEX.replace(rdSummary) { m ->
            val inner = m.groupValues[1]
            if (inner.any { it in charArrayOf('/', '、', '，', ',') }) {
                "、" + inner.replace(Regex("[/,，]"), "、") + "、"
            } else if (inner.length in 2..10) {
                "、$inner、"
            } else {
                ""
            }
        }
        expanded.split(SPLIT_REGEX).forEachIndexed { idx, part ->
            if (rdItems.size >= 6) return@forEachIndexed
            val p = part.trim()
            if (p.isEmpty()) return@forEachIndexed
            if (p.length > 15) {
                p.split(Regex("[和与及]")).forEach { sub ->
                    if (rdItems.size < 6) addRd(sub, if (idx < 3) 4 else 3)
                }
            } else {
                addRd(p, if (idx == 0) 5 else if (idx < 3) 4 else 3)
            }
        }

        if (rdItems.size < 2 && profile.isNotBlank()) {
            TECH_KEYWORD_REGEX.findAll(profile).forEach { m ->
                if (rdItems.size < 4) addRd(m.value, 4)
            }
        }

        val highlightItems = mutableListOf<WordCloudItem>()
        val hlSeen = mutableSetOf<String>()
        val combined = "$name $profile $remark"
        for ((label, regex, weight) in HIGHLIGHT_RULES) {
            if (highlightItems.size >= 4) break
            if (!regex.containsMatchIn(combined)) continue
            if (label == "A股上市企业" && "科创板上市" in hlSeen) continue
            if (label == "国家级专精特新小巨人" && "国家级重点小巨人" in hlSeen) continue
            if (label == "省级专精特新" && ("国家级专精特新小巨人" in hlSeen || "国家级重点小巨人" in hlSeen)) continue
            if (label == "国家高新技术企业" && highlightItems.size >= 3) continue
            if (hlSeen.add(label)) {
                highlightItems.add(WordCloudItem(label, WordCloudCategory.HIGHLIGHT, weight))
            }
        }
        return rdItems + highlightItems
    }

    private fun cleanRdTerm(raw: String): String {
        var t = raw.trim().trim(*TRIM_CHARS)
        t = LEADING_CODE_REGEX.replace(t, "")
        t = LEADING_VERB_REGEX.replace(t, "")
        if (('（' in t && '）' !in t) || ('(' in t && ')' !in t)) {
            t = t.replace(Regex("[（(].*$"), "")
        }
        if (('）' in t && '（' !in t) || (')' in t && '(' !in t)) {
            t = t.replace(Regex("^.*[）)]"), "")
        }
        if (t.length > 6) {
            t = TRAILING_GENERIC_REGEX.replace(t, "")
        }
        return t.trim().trim(*TRIM_CHARS)
    }

    companion object {
        private val TRIM_CHARS = charArrayOf(' ', '，', '。', '、', '；', ';', '：', ':', '（', '）', '(', ')', '「', '」', '"', '\'', '·', '/', '\\', '-', '—', '等')
        private val PAREN_REGEX = Regex("[（(]([^（）()]+)[）)]")
        private val SPLIT_REGEX = Regex("[、，,；;。/|\\n]|->|—|--")
        private val LEADING_CODE_REGEX = Regex("^[A-Z]\\d{3,4}\\s*")
        private val LEADING_VERB_REGEX = Regex("^(?:主要从事|专注于|聚焦于|致力于|涉及|覆盖|包括|应用于|从事|相关)\\s*")
        private val TRAILING_GENERIC_REGEX = Regex("(?:的研发与制造|研发与制造|研发组装|等相关领域|等领域|等产品|等方向|制造|生产|加工|相关设备)$")
        private val TECH_KEYWORD_REGEX = Regex(
            "(?:半导体|芯片|光刻胶|电镀液|晶圆|碳化硅|SiC|钙钛矿|光伏|储能|氢能|燃料电池|锂电|固态电池|电驱动|线控底盘|涡轮增压器|航空航天|3D打印|微晶玻璃|球形硅微粉|碳纤维|高分子|聚氨酯|钛合金|生物医药|创新药|ADC|类器官|医疗器械|机器视觉|工业互联网|大模型|AI算法|传感器|机器人|连接器|特种电缆|高压海缆|海洋装备|精密模具|压缩机|热能管理|粉末冶金|减速器|数控机床|激光|光学|覆铜板|减隔震|汽车零部件)"
        )
        private val STOP_TERMS = setOf(
            "制造业", "其他", "通用设备", "专用设备", "金属制品业", "电气机械和器材",
            "化学原料和化学制品", "通信和其他电子设备", "其他电子元件", "其他智能装备",
            "高端装备", "新材料", "前沿新材料", "产品", "技术", "系统", "设备", "材料",
            "数字", "汽车制造业", "通用设备制造业", "专用设备制造业", "加工", "开发", "工艺开发", "应用"
        )
        private val HIGHLIGHT_RULES = listOf(
            Triple("科创板上市", Regex("科创板上市|科创板光刻胶|688\\d{3}"), 5),
            Triple("A股上市企业", Regex("主板上市|创业板上市|深交所|上交所|股票代码|SZ300|SH60|上市公司|上市企业"), 5),
            Triple("筹备上市/IPO", Regex("筹备上市|IPO|北交所辅导|股改"), 4),
            Triple("国家级重点小巨人", Regex("国家级?专精特新重点.{0,3}小巨人|重点.{0,2}小巨人"), 5),
            Triple("国家级专精特新小巨人", Regex("国家级?专精特新.{0,4}小巨人|专精特新.{0,3}小巨人"), 5),
            Triple("省级专精特新", Regex("省级?专精特新|江苏省专精特新|专精特新中小企业|专精特新企业"), 4),
            Triple("单项冠军", Regex("单项冠军|隐形冠军"), 5),
            Triple("国家级博后站", Regex("国家级博(?:士)?后|博士后科研工作站"), 5),
            Triple("独角兽/培育", Regex("独角兽"), 5),
            Triple("瞪羚企业", Regex("瞪羚"), 4),
            Triple("全球细分前三", Regex("全球(?:市占率|市场占有率|排名|领先).{0,10}(?:第一|第二|第三|前三|领先)|世界排名第[一二三]"), 5),
            Triple("国内细分领先", Regex("国内(?:市占率|市场占有率|排名).{0,10}(?:第一|第二|第三|前三)|中国排名第[一二三]|行业第一|行业第二|国内第一"), 4),
            Triple("国产替代/首创", Regex("进口替代|打破.{0,8}(?:垄断|封锁)|填补.{0,6}空白|国际首创|自主可控|国产替代"), 4),
            Triple("500强背景", Regex("中国企业500强|世界500强"), 4),
            Triple("省/市工程技术中心", Regex("工程技术研究中心|企业技术中心|重点实验室|博士后创新实践基地"), 3),
            Triple("国家高新技术企业", Regex("国家(?:级)?高新技术企业|高新技术企业"), 3)
        )
    }
}
