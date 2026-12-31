package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.enterprise.domain.WordCloudCategory
import com.weibo.talentintroduction.enterprise.domain.WordCloudItem
import com.weibo.talentintroduction.expert.domain.ChinaConnectionLevel
import com.weibo.talentintroduction.expert.domain.ExpertPriorityGrade
import com.weibo.talentintroduction.expert.domain.ExpertPriorityGroup
import com.weibo.talentintroduction.expert.domain.ExpertPriorityManualOverrides
import com.weibo.talentintroduction.expert.domain.ExpertPriorityScoreSummary
import com.weibo.talentintroduction.expert.domain.FullTimeIntentLevel
import com.weibo.talentintroduction.expert.domain.HighTechFieldLevel
import com.weibo.talentintroduction.expert.domain.MatchedEnterpriseItem
import com.weibo.talentintroduction.expert.domain.ResearchAbility
import com.weibo.talentintroduction.expert.domain.ScoreDimensionDetail
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class WillingEnterpriseSnapshot(
    val id: Long,
    val name: String,
    val rdSummary: String = "",
    val profile: String = "",
    val wordCloud: List<WordCloudItem> = emptyList()
)

data class ExpertPriorityScoringInput(
    val expertKey: String,
    val sourceCountry: String? = null,
    val nationality: String? = null,
    val graduatedSchool: String? = null,
    val chinaConnections: String? = null,
    val professionalTitle: String? = null,
    val employment: String? = null,
    val industry: String? = null,
    val technicalExpertise: String? = null,
    val keyword: String? = null,
    val researchFields: String? = null,
    val tags: List<String> = emptyList(),
    val researchAbility: String? = null,
    val hIndex: Int? = null,
    val citationCount: Int? = null,
    val worksCount: Int? = null,
    val expertType: String? = null,
    val inboundBodies: List<String> = emptyList(),
    val willingEnterprises: List<WillingEnterpriseSnapshot> = emptyList(),
    val manualOverrides: ExpertPriorityManualOverrides? = null,
    val scoreSource: String = "AUTO",
    val computedAt: LocalDateTime = LocalDateTime.now()
)

data class ExpertPriorityScoringResult(
    val summary: ExpertPriorityScoreSummary,
    val breakdown: List<ScoreDimensionDetail>,
    val inferredResearchAbility: ResearchAbility
)

/**
 * 纯函数式 V4 专家优先评分引擎（100 分制 = 58 分梯队主锚 + 42 分业务素质）。
 *
 * 硬规则：
 * - P1（欧美日韩以澳加等一档国家海外中国人/华人）= 58 分；P2（其他海外国家中国人/华人）= 48 分；
 * - 欧洲全体（含东欧、俄罗斯、亚美尼亚、格鲁吉亚、阿塞拜疆）+ 美加澳新 + 日韩以新归第一档（38–40）；
 * - 土耳其全境（含伊斯坦布尔欧洲侧与亚洲侧）归第二档（18–20）；
 * - 非洲、巴基斯坦、印度、也门等归第三档（4–5）；
 * - 仅当前全职任职地在中国大陆境内触发 P_WARN（anchor=0，封顶 ≤30）；
 * - 人工微调锁定项优先于一切自动推断。
 */
object ExpertPriorityScoringEngine {
    const val RULE_VERSION = "v4"

    private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME

    private val TIER1_CHINESE_NAMES = listOf(
        "美国", "加拿大", "澳大利亚", "澳洲", "新西兰", "日本", "韩国", "以色列", "新加坡",
        "英国", "德国", "法国", "意大利", "西班牙", "葡萄牙", "荷兰", "比利时", "卢森堡",
        "瑞士", "奥地利", "瑞典", "挪威", "丹麦", "芬兰", "冰岛", "爱尔兰", "马耳他", "塞浦路斯",
        "俄罗斯", "波兰", "捷克", "匈牙利", "罗马尼亚", "保加利亚", "希腊", "塞尔维亚", "克罗地亚", "斯洛文尼亚",
        "斯洛伐克", "北马其顿", "马其顿", "乌克兰", "白俄罗斯", "爱沙尼亚", "拉脱维亚", "立陶宛", "波黑",
        "阿尔巴尼亚", "黑山", "摩尔多瓦", "亚美尼亚", "格鲁吉亚", "阿塞拜疆", "圣马力诺", "安道尔", "摩纳哥", "列支敦士登"
    )
    private val TIER1_EN_TOKENS = listOf(
        "united states", "usa", "canada", "australia", "new zealand", "japan", "south korea", "korea",
        "israel", "singapore", "united kingdom", "uk", "england", "scotland", "wales",
        "germany", "france", "italy", "spain", "portugal", "netherlands", "holland", "belgium", "luxembourg",
        "switzerland", "austria", "sweden", "norway", "denmark", "finland", "iceland", "ireland", "malta", "cyprus",
        "russia", "russian federation", "poland", "czech", "czechia", "hungary", "romania", "bulgaria", "greece",
        "serbia", "croatia", "slovenia", "slovakia", "north macedonia", "macedonia", "ukraine", "belarus",
        "estonia", "latvia", "lithuania", "bosnia", "albania", "montenegro", "moldova",
        "armenia", "georgia", "azerbaijan"
    )
    private val TIER1_ISO_CODES = setOf(
        "US", "CA", "AU", "NZ", "JP", "KR", "IL", "SG",
        "GB", "UK", "DE", "FR", "IT", "ES", "PT", "NL", "BE", "LU",
        "CH", "AT", "SE", "NO", "DK", "FI", "IS", "IE", "MT", "CY",
        "RU", "PL", "CZ", "HU", "RO", "BG", "GR", "RS", "HR", "SI",
        "SK", "MK", "UA", "BY", "EE", "LV", "LT", "BA", "AL", "ME", "MD",
        "AM", "GE", "AZ"
    )

    // 土耳其全境（含伊斯坦布尔欧洲侧/亚洲侧）明确归入第二档
    private val TIER2_CHINESE_NAMES = listOf(
        "土耳其", "巴西", "智利", "阿根廷", "哥伦比亚", "秘鲁", "乌拉圭", "厄瓜多尔", "委内瑞拉", "墨西哥",
        "古巴", "哥斯达黎加", "巴拿马", "玻利维亚", "巴拉圭",
        "沙特", "卡塔尔", "阿联酋", "科威特", "阿曼", "巴林", "约旦", "黎巴嫩",
        "马来西亚", "印度尼西亚", "印尼", "泰国", "越南", "菲律宾", "文莱",
        "伊朗", "伊拉克", "哈萨克斯坦", "乌兹别克斯坦", "吉尔吉斯斯坦", "塔吉克斯坦", "土库曼斯坦", "蒙古"
    )
    private val TIER2_EN_TOKENS = listOf(
        "turkey", "türkiye", "turkiye", "istanbul",
        "brazil", "brasil", "chile", "argentina", "colombia", "peru", "uruguay", "ecuador", "venezuela", "mexico",
        "cuba", "costa rica", "panama", "bolivia", "paraguay",
        "saudi", "qatar", "uae", "united arab emirates", "kuwait", "oman", "bahrain", "jordan", "lebanon",
        "malaysia", "indonesia", "thailand", "vietnam", "philippines", "brunei",
        "iran", "iraq", "kazakhstan", "uzbekistan", "kyrgyzstan", "tajikistan", "turkmenistan", "mongolia"
    )
    private val TIER2_ISO_CODES = setOf(
        "TR", "BR", "CL", "AR", "CO", "PE", "UY", "EC", "VE", "MX", "CU", "CR", "PA", "BO", "PY",
        "SA", "QA", "AE", "KW", "OM", "BH", "JO", "LB", "MY", "ID", "TH", "VN", "PH", "BN",
        "IR", "IQ", "KZ", "UZ", "KG", "TJ", "TM", "MN"
    )

    private val TIER3_CHINESE_NAMES = listOf(
        "巴基斯坦", "印度", "孟加拉", "斯里兰卡", "尼泊尔", "也门", "阿富汗", "不丹", "缅甸", "柬埔寨", "老挝",
        "埃及", "南非", "尼日利亚", "阿尔及利亚", "摩洛哥", "突尼斯", "肯尼亚", "埃塞俄比亚", "加纳", "喀麦隆",
        "坦桑尼亚", "乌干达", "利比亚", "苏丹", "津巴布韦", "赞比亚", "安哥拉", "塞内加尔", "卢旺达", "非洲"
    )
    private val TIER3_EN_TOKENS = listOf(
        "pakistan", "india", "bangladesh", "sri lanka", "nepal", "yemen", "afghanistan", "myanmar", "cambodia", "laos",
        "egypt", "south africa", "nigeria", "algeria", "morocco", "tunisia", "kenya", "ethiopia", "ghana",
        "cameroon", "tanzania", "uganda", "libya", "sudan", "zimbabwe", "zambia", "angola", "senegal", "rwanda", "africa"
    )
    private val TIER3_ISO_CODES = setOf(
        "PK", "IN", "BD", "LK", "NP", "YE", "AF", "MM", "KH", "LA",
        "EG", "ZA", "NG", "DZ", "MA", "TN", "KE", "ET", "GH", "CM", "TZ", "UG", "LY", "SD", "ZW", "ZM", "AO", "SN", "RW"
    )

    private val CHINA_EXACT_REGEX = Regex("^(中国|中国籍|中国大陆|中国内地|china|chinese|prc|cn)$", RegexOption.IGNORE_CASE)
    private val GREATER_CHINA_TOKENS = listOf("中国香港", "中国澳门", "中国台湾", "香港", "澳门", "台湾", "hong kong", "macau", "macao", "taiwan")
    private val UNKNOWN_GEO_SET = setOf("未公开", "未知", "未查明", "none", "null", "unknown", "-", "n/a")

    private val OVERSEAS_CHINESE_TAGS = setOf("海外华人", "华人", "华裔", "华侨", "中国籍", "国人")
    private val TAG_NAT_EXCLUDED = setOf("机器人", "小巨人", "数字人", "人机交互", "海外华人", "华人", "华裔", "华侨", "国人", "数字孪生人")
    private val CN_UNDERGRAD_REGEX = Regex(
        "(本科毕业于(中国|\\d{4}年)?|学士[（(]?[^)）]{0,30}(清华大学|北京大学|中国科学技术大学|浙江大学|上海交通大学|复旦大学|南京大学|哈尔滨工业大学|西安交通大学|华中科技大学|武汉大学|中山大学|同济大学|山东大学|吉林大学|四川大学|中南大学|北京航空航天大学|北京理工大学|东南大学|天津大学|南开大学|大连理工大学|西北工业大学|华南理工大学|电子科技大学|重庆大学|兰州大学|东北大学|湖南大学|厦门大学))" +
            "|((清华大学|北京大学|中国科学技术大学|浙江大学|上海交通大学|复旦大学|南京大学|哈尔滨工业大学|西安交通大学|华中科技大学|武汉大学|中山大学|同济大学|山东大学|吉林大学|四川大学|中南大学|北京航空航天大学|北京理工大学|东南大学|天津大学|南开大学|大连理工大学|西北工业大学|华南理工大学|电子科技大学|重庆大学|厦门大学)[^；。]{0,24}(本科|学士))"
    )
    private val FLUENT_CJK_REGEX = Regex("[\\u4e00-\\u9fff]{4,}")

    private val FULLTIME_INBOUND_REGEX = Regex(
        "(looking for a full[- ]?time|seeking a full[- ]?time|open to .{0,50}full[- ]?time .{0,30}in china|interested in .{0,30}full[- ]?time .{0,30}in china|willing to relocate to china)",
        RegexOption.IGNORE_CASE
    )
    private val VISIT_INBOUND_REGEX = Regex(
        "(in-person visits|short visits|periodic visits|visit china)",
        RegexOption.IGNORE_CASE
    )
    private val QUOTE_HEADER_REGEX = Regex("^(On .+ wrote:|From:\\s)", RegexOption.IGNORE_CASE)

    private val DEEP_CHINA_REGEX = Regex(
        "(毕业于|获.{0,12}(博士|硕士|学士)学位|本科毕业|在站|博士后|客座教授|特聘|讲席教授|访问教授|担任.{0,20}讲师|教授.{0,35}课程|长城汽车|华为|字节跳动|PICO|北京企业|在华任职|杰出科学家|联合主编)"
    )
    private val COAUTHOR_COUNT_REGEX = Regex("合著(?:论文|多篇论文)?\\s*(\\d+)\\s*篇")
    private val MEDIUM_CHINA_REGEX = Regex(
        "(赴中国|赴北京|赴上海|赴广州|赴深圳|赴武汉|赴长春|赴郑州|赴天津|赴黄山|赴南京|来华|访问交流|访问讲学|学术访问|联合项目|指导中国|培养.{0,8}中国博士|学术委员会委员)"
    )

    private val EXCLUDED_FIELD_REGEX = Regex(
        "(高能物理|核物理|粒子探测器|理论物理|相对论天体物理|纯数学|应用数学|离散数学|图论|网络科学与生物统计|应用统计学|作物遗传|农业生物技术|公共卫生|内分泌与代谢疾病|教育科技)",
        RegexOption.IGNORE_CASE
    )
    private val SECONDARY_FIELD_REGEX = Regex(
        "(大地测量|测绘|矿物加工|水处理|环境科学与污染修复|环境化学|农业物联网|智慧设施农业|船舶与海洋工程|天然产物药物|生药学|工程管理|绿色供应链|信息检索与数字营销|凝聚态物理与量子输运)",
        RegexOption.IGNORE_CASE
    )
    private val HARDTECH_OVERRIDE_REGEX = Regex("(半导体|电池|材料|传感器|机器人|光学|激光|人工智能|药物|高分子)")

    private val FULL_PROF_REGEX = Regex("(正教授|讲席教授|Full Professor|首席科学家|Principal Scientist|一级研究员)", RegexOption.IGNORE_CASE)
    private val GENERIC_PROF_REGEX = Regex("(^|[、；/ ])(化学正教授|机械工程教授|计算机科学教授|物理学教授|应用物理学教授|遗传学与分子生物技术教授|教授)")
    private val ASSOC_PROF_REGEX = Regex("(副教授|Associate Professor|高级讲师|高级研究员|Senior Researcher|Principal Research|国际研究教授)", RegexOption.IGNORE_CASE)
    private val CORP_EXEC_REGEX = Regex("(副总裁|总裁|首席执行官|首席技术官|总监|Vice President|CEO|CTO|Director)", RegexOption.IGNORE_CASE)
    private val MID_TITLE_REGEX = Regex("(高级科学家|高级研究工程师|机器学习工程师|讲师兼首席研究员)")

    // 中英工业研发同义词桥：用于把企业中文 rdSummary/wordCloud 与专家中英文行业/技术/researchFields 对齐。
    private data class DomainConcept(
        val conceptName: String,
        val enterpriseTriggers: List<String>,
        val expertStrongRegexes: List<Regex>,
        val expertMediumRegexes: List<Regex> = emptyList()
    )

    private val DOMAIN_CONCEPTS: List<DomainConcept> = listOf(
        DomainConcept(
            conceptName = "连接器与光电通信",
            enterpriseTriggers = listOf("连接器", "线缆", "微波", "射频", "光电", "光电子", "光纤"),
            expertStrongRegexes = listOf(
                rx("连接器"), rx("微波(?!等离子体)"), rx("光纤传感"), rx("光电子器件"), rx("光电传感"),
                rx("射频"), rx("天线工程"), rx("5G/6G"), rx("无线传能"), rx("线缆"),
                rx("\\b(rf|microwave|connector|fiber optic|optoelectronic|photonic sensor|antenna)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("无线通信"), rx("纳米光子"), rx("高电压绝缘"), rx("局部放电"),
                rx("\\b(wireless communication|nanophotonic|high voltage)\\b")
            )
        ),
        DomainConcept(
            conceptName = "肿瘤类器官与创新药",
            enterpriseTriggers = listOf("肿瘤", "类器官", "ADC", "AOC", "靶向", "重组蛋白", "分子诊断", "抗体偶联"),
            expertStrongRegexes = listOf(
                rx("肿瘤类器官"), rx("类器官建模"), Regex("\\bADC\\b"), Regex("\\bAOC\\b"),
                rx("肿瘤化疗耐药"), rx("靶向治疗"), rx("分子诊断"), rx("重组蛋白"),
                rx("\\b(organoid|oncology|targeted therapy|antibody[- ]drug|molecular diagnostics)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("纳米医药"), rx("药物递送"), rx("纳米医学"), rx("基因治疗"), rx("转化医学"),
                rx("\\b(drug delivery|nanomedicine|gene therapy|translational medicine)\\b")
            )
        ),
        DomainConcept(
            conceptName = "AI制药与药物化学",
            enterpriseTriggers = listOf("AI制药", "AI+药物", "药物化学", "有机化学", "小分子", "计算药物", "合成路线", "LCMS", "HPLC"),
            expertStrongRegexes = listOf(
                rx("AI\\+药物"), rx("AI制药"), rx("计算药物发现"), rx("药物化学"), rx("工艺化学"),
                rx("有机化学"), rx("小分子合成"),
                rx("\\b(computational drug|medicinal chemistry|organic synthesis|process chemistry|ai drug)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("天然产物药物"), rx("药物递送"), rx("生物传感"), rx("\\b(pharmacognosy|biosensor)\\b")
            )
        ),
        DomainConcept(
            conceptName = "电子化学与高分子材料",
            enterpriseTriggers = listOf("电子化学品", "半导体材料", "光刻胶", "高分子", "电镀液", "封装材料", "显示面板", "化学合成", "应用化学"),
            expertStrongRegexes = listOf(
                rx("电子化学品"), rx("半导体材料"), rx("半导体电镀"), rx("光刻胶"), rx("封装材料"),
                rx("高分子材料"), rx("显示面板"), rx("表面化学"), rx("金刚石复合涂层"), rx("金刚石薄膜"),
                rx("化学气相沉积"), rx("表面活性剂"), rx("胶体与界面"),
                rx("\\b(polymer|photoresist|electronic chemical|cvd|diamond film|electroplating|surface chemistry|packaging material)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("生物高分子"), rx("生物聚合物"), rx("生物材料化学"), rx("仿生复合材料"), rx("水凝胶"),
                rx("计算化学与材料模拟"), rx("精细化工"), rx("发光材料"), rx("光电功能材料"),
                rx("湿法冶金"), rx("玻璃陶瓷"), rx("太阳能电池"),
                rx("\\b(biopolymer|hydrogel|perovskite|computational chemistry|fine chemical|luminescent|solar cell)\\b")
            )
        ),
        DomainConcept(
            conceptName = "半导体湿法与微机电设备",
            enterpriseTriggers = listOf("湿法设备", "半导体湿法", "集成电路", "晶圆", "前道"),
            expertStrongRegexes = listOf(
                rx("半导体湿法"), rx("集成电路"), rx("晶圆"), rx("微流控"), Regex("\\bMEMS\\b"), rx("微机电系统"),
                rx("\\b(microfluidic|wafer|integrated circuit|semiconductor wet)\\b")
            ),
            expertMediumRegexes = listOf(rx("半导体/金刚石薄膜"), rx("\\bsemiconductor\\b"))
        ),
        DomainConcept(
            conceptName = "半导体光学量检测",
            enterpriseTriggers = listOf("量检测", "光学成像", "Zemax", "显微光路", "晶圆缺陷", "光学计量"),
            expertStrongRegexes = listOf(
                rx("半导体检测"), rx("半导体光学计量"), rx("光学计量"), rx("多光谱及高光谱光学成像"),
                rx("数字全息显微"), rx("定量相位成像"), rx("晶圆缺陷"),
                rx("\\b(optical metrology|wafer inspection|holograph|hyperspectral|zemax|optical imaging)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("微纳光学器件"), rx("纳米光子学"), rx("光纤布拉格"), rx("显示技术"), rx("光谱学"),
                rx("\\b(nanophotonic|spectroscopy|bragg grating|display)\\b")
            )
        ),
        DomainConcept(
            conceptName = "工业自动化与控制",
            enterpriseTriggers = listOf("工业自动化", "硬件系统集成", "微信号处理", "嵌入式", "FPGA", "控制"),
            expertStrongRegexes = listOf(
                rx("工业自动化"), Regex("\\bFPGA\\b"), rx("硬件在环"), rx("嵌入式硬件"), rx("微信号处理"),
                rx("自动控制"), rx("控制工程师"), rx("实验室自动化"), rx("科研自动化"),
                rx("\\b(industrial automation|embedded|control engineer|hardware[- ]in[- ]the[- ]loop|signal processing)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("统计信号处理"), rx("分布式感知"), rx("电力系统自动化"), rx("过程系统工程"),
                rx("\\b(process control|distributed sensing)\\b")
            )
        ),
        DomainConcept(
            conceptName = "柔性电子与多模态传感",
            enterpriseTriggers = listOf("柔性电子", "多模态传感器", "触觉", "感知算法", "柔电"),
            expertStrongRegexes = listOf(
                rx("触觉交互"), rx("触觉反馈"), rx("表面触觉"), rx("柔性电子"), rx("多模态传感器"),
                rx("生物传感器"), rx("耐高温压力传感器"), rx("高灵敏度光学传感"),
                rx("\\b(haptic|tactile|flexible electronic|multimodal sensor|biosensor|pressure sensor)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("压电作动器"), rx("智能结构健康监测"), rx("纳米生物界面"),
                rx("\\b(piezoelectric|structural health monitoring|nano[- ]?biointerface)\\b")
            )
        ),
        DomainConcept(
            conceptName = "大模型与智能体",
            enterpriseTriggers = listOf("大模型", "智能体", "Agent", "LLM", "评测"),
            expertStrongRegexes = listOf(
                rx("大模型"), rx("大语言模型"), rx("大模型智能体"), Regex("\\bLLMOps\\b"), Regex("\\bMLOps\\b"),
                rx("对话式人工智能"), rx("知识图谱"), rx("神经符号人工智能"), rx("深度排序"), rx("推荐特征工程"),
                rx("\\b(llm|large language model|ai agent|knowledge graph|neuro[- ]symbolic|deep ranking|mlops)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("自然语言处理"), rx("推荐系统"), rx("信息检索"), rx("可信AI"), rx("人工智能安全"),
                rx("\\b(nlp|recommender|information retrieval|trustworthy ai|ai safety|federated learning)\\b")
            )
        ),
        DomainConcept(
            conceptName = "机器视觉与智能制造装备",
            enterpriseTriggers = listOf("机器视觉", "3D点云", "结构光", "智能制造装备", "锂电", "3C", "检测装备"),
            expertStrongRegexes = listOf(
                rx("机器视觉"), rx("工业视觉"), rx("视觉语义分割"), rx("3D点云"), rx("结构光"),
                rx("智能制造装备"), rx("半导体检测"), rx("锂电"), rx("电池退化与安全评估"),
                rx("\\b(machine vision|computer vision|point cloud|structured light|lithium[- ]ion|battery degradation)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("金属塑性成形"), rx("板料冲压"), rx("搅拌摩擦焊"), rx("先进制造"), rx("废旧电池"),
                rx("\\b(sheet metal|friction stir welding|battery recycling|advanced manufacturing)\\b")
            )
        ),
        DomainConcept(
            conceptName = "工业互联网与数字孪生",
            enterpriseTriggers = listOf("工业互联网", "智改数转", "标识解析", "垂类大模型", "农业垂类", "数字孪生"),
            expertStrongRegexes = listOf(
                rx("工业互联网"), rx("工业人工智能"), rx("数字孪生"), rx("工业5\\.0"), rx("智慧设施农业"),
                rx("农业物联网"), rx("工业数字化转型"), rx("企业自动化"),
                rx("\\b(industrial internet|industrial ai|digital twin|industry 5\\.0|smart agriculture)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("云计算"), rx("云原生"), rx("高性能计算"), rx("网络安全"), rx("智能物联网"),
                rx("\\b(cloud native|cloud computing|hpc|high[- ]performance computing|cybersecurity|iot)\\b")
            )
        ),
        DomainConcept(
            conceptName = "新能源车电驱动与传动",
            enterpriseTriggers = listOf("商用车电驱动", "智能传动", "车控", "电驱"),
            expertStrongRegexes = listOf(
                rx("电驱动"), rx("智能传动"), rx("车控系统"), rx("Electric and Hybrid Vehicle"), rx("汽车金属塑性成形"),
                rx("\\b(electric drive|transmission|vehicle control|automotive forming)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("摩擦学与机械动力学"), rx("机械结构仿真"), rx("主动振动"), rx("复合材料与结构健康监测"),
                rx("\\b(tribology|structural simulation|active vibration|composite)\\b")
            )
        ),
        DomainConcept(
            conceptName = "机器人与高速马达",
            enterpriseTriggers = listOf("高速数字马达", "机器人", "具身智能", "清洁", "家用服务"),
            expertStrongRegexes = listOf(
                rx("自主机器人"), rx("具身智能"), rx("Robot Manipulation"), rx("无人机视觉引导"),
                rx("高速数字马达"), rx("主动振动与噪声"), rx("气动声学"),
                rx("\\b(autonomous robot|embodied ai|robot manipulation|high[- ]speed motor|aeroacoustics)\\b")
            ),
            expertMediumRegexes = listOf(rx("机器人"), rx("人机交互"), rx("\\b(robotics|human[- ]robot|hci)\\b"))
        ),
        DomainConcept(
            conceptName = "电力电子与热管理",
            enterpriseTriggers = listOf("功率半导体", "SiC", "碳化硅", "电机控制", "热管理", "电源系统", "电驱/电源"),
            expertStrongRegexes = listOf(
                rx("电力电子"), rx("电池管理"), rx("电池储能"), rx("功率半导体"), Regex("\\bSiC\\b"), rx("碳化硅"),
                rx("电机控制"), rx("热管理"), rx("光伏系统"), rx("微电网控制"), rx("新能源并网"),
                rx("\\b(power electronics|battery management|bms|sic|silicon carbide|motor control|thermal management|microgrid|photovoltaic)\\b")
            ),
            expertMediumRegexes = listOf(
                rx("电力系统"), rx("新能源发电"), rx("传热工程"), rx("热流体"), rx("可再生能源与能源系统"),
                rx("\\b(power system|renewable energy|heat transfer|thermofluid)\\b")
            )
        )
    )

    private val ENTERPRISE_SHORT_SUFFIXES = listOf(
        "股份有限公司", "有限责任公司", "科技有限公司", "有限公司",
        "（苏州）", "(苏州)", "江苏", "苏州"
    )

    fun classifyGeoTier(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower in UNKNOWN_GEO_SET) return null
        if (CHINA_EXACT_REGEX.matches(lower)) return "CHINA"
        if (GREATER_CHINA_TOKENS.any { lower.contains(it) }) return "GREATER_CHINA"

        val upper = trimmed.uppercase(Locale.ROOT)
        if (upper.length == 2) {
            if (upper in TIER1_ISO_CODES) return "1"
            if (upper in TIER2_ISO_CODES) return "2"
            if (upper in TIER3_ISO_CODES) return "3"
        }

        // 先替换印尼，防止“印度尼西亚”子串误命中“印度”。
        val cleaned = lower.replace("印度尼西亚", "indonesia_token")
        val hits = mutableListOf<String>()
        if (TIER1_CHINESE_NAMES.any { cleaned.contains(it) } ||
            TIER1_EN_TOKENS.any { containsToken(cleaned, it) }
        ) {
            hits += "1"
        }
        if (TIER2_CHINESE_NAMES.any { cleaned.contains(it.replace("印度尼西亚", "indonesia_token")) } ||
            TIER2_EN_TOKENS.any { containsToken(cleaned, it) }
        ) {
            hits += "2"
        }
        if (TIER3_CHINESE_NAMES.any { cleaned.contains(it) } ||
            TIER3_EN_TOKENS.any { containsToken(cleaned, it) }
        ) {
            hits += "3"
        }
        return listOf("1", "2", "3").firstOrNull { it in hits }
    }

    fun inferResearchAbility(
        professionalTitle: String? = null,
        employment: String? = null,
        hIndex: Int? = null,
        citationCount: Int? = null,
        worksCount: Int? = null,
        expertType: String? = null,
        tags: List<String> = emptyList()
    ): ResearchAbility {
        if (tags.any { it == "职称不合适" || it == "学历不合适" }) {
            return ResearchAbility.LOW
        }
        val title = (professionalTitle?.takeIf { it.isNotBlank() } ?: employment).orEmpty().trim()
        val cit = citationCount ?: 0
        val h = hIndex ?: 0
        val works = worksCount ?: 0

        val isSeniorLecturer = title.contains("高级讲师") ||
            title.contains("Senior Lecturer", ignoreCase = true) ||
            title.contains("首席研究员")
        val isPlainLecturerOrPostdoc = (title == "讲师" ||
            title.contains("博士后") ||
            title.contains("Postdoc", ignoreCase = true) ||
            title.contains("讲师（助理教授）")) &&
            !isSeniorLecturer &&
            !title.contains("副教授") &&
            !title.contains("正教授")

        val isFullProf = FULL_PROF_REGEX.containsMatchIn(title) ||
            (GENERIC_PROF_REGEX.containsMatchIn(title) &&
                !title.contains("副教授") && !title.contains("助理教授") && !title.contains("研究教授"))
        val isAssocProf = ASSOC_PROF_REGEX.containsMatchIn(title)
        val isCorpExec = CORP_EXEC_REGEX.containsMatchIn(title) || expertType == "PRODUCTION_RND"

        if (isPlainLecturerOrPostdoc) {
            return when {
                cit >= 800 || h >= 15 -> ResearchAbility.AVERAGE
                cit >= 150 -> ResearchAbility.FAIR
                else -> ResearchAbility.LOW
            }
        }
        if (cit >= 10_000 || h >= 45) return ResearchAbility.VERY_STRONG
        if (cit >= 2_500 || h >= 26 || (isFullProf && (cit >= 1_800 || works >= 120))) return ResearchAbility.STRONG
        if (isCorpExec && cit < 800) return ResearchAbility.ABOVE_AVERAGE
        if (isFullProf || (isAssocProf && (cit >= 800 || h >= 16 || works >= 60)) || cit >= 1_200 || h >= 18) {
            return ResearchAbility.ABOVE_AVERAGE
        }
        if (cit >= 250 || works >= 20 || isAssocProf || MID_TITLE_REGEX.containsMatchIn(title)) {
            return ResearchAbility.AVERAGE
        }
        return ResearchAbility.FAIR
    }

    fun score(input: ExpertPriorityScoringInput): ExpertPriorityScoringResult {
        val ov = input.manualOverrides
        val capReasons = mutableListOf<String>()

        val detectedLocTier = classifyGeoTier(input.sourceCountry)
        val effectiveLocTier = ov?.geoTierOverride?.trim()?.uppercase()?.takeIf { it in setOf("1", "2", "3", "CHINA") }
            ?: detectedLocTier
        val locOverridden = ov?.geoTierOverride?.isNotBlank() == true

        val (autoOc, autoDomestic, autoOcReason) = detectOverseasChinese(
            input = input,
            locTier = effectiveLocTier
        )
        val isOverseasChinese = when {
            ov?.overseasChinese != null -> ov.overseasChinese
            effectiveLocTier == "CHINA" -> false
            else -> autoOc
        }
        val isDomestic = ov?.overseasChinese != true && (effectiveLocTier == "CHINA" || autoDomestic)
        val ocOverridden = ov?.overseasChinese != null

        // 1. 梯队主锚 (58分)
        val natTier = resolveNationalityTier(input.nationality, input.tags)
        val priorityGroup: ExpertPriorityGroup
        val anchorScore: Int
        val anchorSummary: String
        when {
            isDomestic -> {
                priorityGroup = ExpertPriorityGroup.P_WARN
                anchorScore = 0
                anchorSummary = "当前任职地在中国大陆（非海外引进口径，需复核）"
                capReasons += "任职地在中国大陆"
            }
            isOverseasChinese -> {
                val reason = if (ocOverridden) "人工锁定：海外中国人/华人" else autoOcReason
                if (effectiveLocTier == "1") {
                    priorityGroup = ExpertPriorityGroup.P1_OC_T1
                    anchorScore = 58
                    anchorSummary = "P1 欧美日韩以澳加华人（${input.sourceCountry ?: "一档"}）：$reason"
                } else {
                    priorityGroup = ExpertPriorityGroup.P2_OC_OTHER
                    anchorScore = 48
                    anchorSummary = "P2 其他海外国家华人（${input.sourceCountry ?: "其他海外"}）：$reason"
                }
            }
            else -> {
                val baseLoc = when (effectiveLocTier) {
                    "1" -> 38
                    "2" -> 18
                    "3" -> 4
                    else -> 12
                }
                val natBonus = when (effectiveLocTier) {
                    "1" -> when (natTier) {
                        "1" -> 2
                        "2", null -> 1
                        else -> 0
                    }
                    "2" -> when (natTier) {
                        "1" -> 2
                        "2", null -> 1
                        else -> 0
                    }
                    "3" -> when (natTier) {
                        "1", "2" -> 1
                        else -> 0
                    }
                    else -> if (natTier == "1") 2 else 1
                }
                anchorScore = baseLoc + natBonus
                priorityGroup = when (effectiveLocTier) {
                    "1" -> ExpertPriorityGroup.P3_T1
                    "2" -> ExpertPriorityGroup.P3_T2
                    else -> ExpertPriorityGroup.P3_T3
                }
                val tierLabel = when (effectiveLocTier) {
                    "1" -> "一档（欧洲全体含亚美尼亚/美加澳新/日韩以新）"
                    "2" -> "二档（南美/亚洲其他，含土耳其全境）"
                    "3" -> "三档（非洲/巴基斯坦/印度/也门等）"
                    else -> "未分类地区"
                }
                val natDesc = when (natTier) {
                    "1" -> "一档籍+$natBonus"
                    "2" -> "二档籍+$natBonus"
                    "3" -> "三档籍+$natBonus"
                    else -> "国籍未明按所在地+$natBonus"
                }
                anchorSummary = "${input.sourceCountry ?: "未填"} · $tierLabel（基础 $baseLoc，$natDesc）"
            }
        }

        // 2. 全职与合作意愿 (8分)
        val (ftLevel, ftSummary, ftCap) = if (ov?.fullTimeIntent != null) {
            Triple(ov.fullTimeIntent, "人工锁定：${ov.fullTimeIntent.label}", ov.fullTimeIntent == FullTimeIntentLevel.REJECTED)
        } else {
            detectFullTimeIntent(input.tags, input.inboundBodies)
        }
        if (ftCap) capReasons += "已拒绝申报/合作"

        // 3. 与中国的关系 (7分)
        val (cnLevel, cnSummary) = if (ov?.chinaConnection != null) {
            ov.chinaConnection to "人工锁定：${ov.chinaConnection.label}"
        } else {
            detectChinaConnection(input.chinaConnections, isOverseasChinese)
        }

        // 4. 高新领域专业 (10分)
        val (htLevel, htSummary, htManualUnsuitable) = if (ov?.highTechField != null) {
            Triple(ov.highTechField, "人工锁定：${ov.highTechField.label}", false)
        } else {
            detectHighTechField(input)
        }
        if (htManualUnsuitable) capReasons += "人工已标「专业不合适」"

        // 5. 科研能力 (9分，绑定系统六档 ResearchAbility)
        val inferredRa = inferResearchAbility(
            professionalTitle = input.professionalTitle,
            employment = input.employment,
            hIndex = input.hIndex,
            citationCount = input.citationCount,
            worksCount = input.worksCount,
            expertType = input.expertType,
            tags = input.tags
        )
        val manualTitleCap = input.tags.any { it == "职称不合适" || it == "学历不合适" }
        if (manualTitleCap) capReasons += "人工已标「职称/学历不合适」"

        val existingRa = input.researchAbility?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            ResearchAbility.values().firstOrNull { it.name.equals(raw, ignoreCase = true) }
        }
        val effectiveRa = existingRa ?: inferredRa
        val raScore = researchAbilityPoints(effectiveRa)
        val raLabel = researchAbilityLabel(effectiveRa)
        val raSourceNote = if (existingRa != null) "系统六档已评定" else "自动推算"
        val raSummary = "$raSourceNote：$raLabel（h=${input.hIndex ?: "-"}，引用 ${input.citationCount ?: 0}，论文 ${input.worksCount ?: 0}）"

        // 6. 「愿意配合」企业适配 (8分)
        val (entScore, matchedEnterprises, entSummary, entOverridden) = scoreWillingEnterprises(
            input = input,
            htLevel = htLevel
        )

        val rawTotal = anchorScore + ftLevel.score + cnLevel.score + htLevel.score + raScore + entScore
        val finalTotal = when {
            capReasons.isNotEmpty() -> minOf(rawTotal, 30)
            htLevel == HighTechFieldLevel.EXCLUDED -> minOf(rawTotal, 35)
            else -> rawTotal.coerceIn(0, 100)
        }

        val grade = when {
            capReasons.isNotEmpty() || htLevel == HighTechFieldLevel.EXCLUDED || finalTotal <= 35 -> ExpertPriorityGrade.D
            finalTotal >= 72 -> ExpertPriorityGrade.S
            finalTotal >= 59 -> ExpertPriorityGrade.A
            finalTotal >= 48 -> ExpertPriorityGrade.B
            else -> ExpertPriorityGrade.C
        }

        val breakdown = listOf(
            ScoreDimensionDetail(
                key = "anchor",
                label = "梯队主锚（身份+所在地+国籍）",
                score = anchorScore,
                maxScore = 58,
                summary = anchorSummary,
                overridden = ocOverridden || locOverridden
            ),
            ScoreDimensionDetail(
                key = "fulltime",
                label = "全职与合作意愿",
                score = ftLevel.score,
                maxScore = 8,
                summary = ftSummary,
                overridden = ov?.fullTimeIntent != null
            ),
            ScoreDimensionDetail(
                key = "china",
                label = "与中国的关系",
                score = cnLevel.score,
                maxScore = 7,
                summary = cnSummary,
                overridden = ov?.chinaConnection != null
            ),
            ScoreDimensionDetail(
                key = "hightech",
                label = "高新领域专业",
                score = htLevel.score,
                maxScore = 10,
                summary = htSummary,
                overridden = ov?.highTechField != null
            ),
            ScoreDimensionDetail(
                key = "research",
                label = "科研能力（系统六档）",
                score = raScore,
                maxScore = 9,
                summary = raSummary,
                overridden = false
            ),
            ScoreDimensionDetail(
                key = "enterprise",
                label = "「愿意配合」企业适配",
                score = entScore,
                maxScore = 8,
                summary = entSummary,
                overridden = entOverridden
            )
        )

        val summary = ExpertPriorityScoreSummary(
            totalScore = finalTotal,
            rawScore = rawTotal,
            grade = grade.name,
            priorityGroup = priorityGroup.name,
            isOverseasChinese = isOverseasChinese,
            anchorScore = anchorScore,
            fulltimeScore = ftLevel.score,
            chinaScore = cnLevel.score,
            hightechScore = htLevel.score,
            researchScore = raScore,
            enterpriseScore = entScore,
            matchedEnterprises = matchedEnterprises,
            capped = capReasons.isNotEmpty() || finalTotal < rawTotal,
            capReasons = capReasons.ifEmpty {
                if (htLevel == HighTechFieldLevel.EXCLUDED) listOf("非目标高新专业封顶 ≤35") else emptyList()
            },
            ruleVersion = RULE_VERSION,
            scoreSource = input.scoreSource,
            computedAt = input.computedAt.format(ISO)
        )

        return ExpertPriorityScoringResult(
            summary = summary,
            breakdown = breakdown,
            inferredResearchAbility = inferredRa
        )
    }

    fun researchAbilityPoints(ability: ResearchAbility): Int = when (ability) {
        ResearchAbility.VERY_STRONG -> 9
        ResearchAbility.STRONG -> 5
        ResearchAbility.ABOVE_AVERAGE -> 3
        ResearchAbility.AVERAGE -> 2
        ResearchAbility.FAIR -> 1
        ResearchAbility.LOW -> 0
    }

    fun researchAbilityLabel(ability: ResearchAbility): String = when (ability) {
        ResearchAbility.VERY_STRONG -> "很强"
        ResearchAbility.STRONG -> "强"
        ResearchAbility.ABOVE_AVERAGE -> "中上"
        ResearchAbility.AVERAGE -> "中等"
        ResearchAbility.FAIR -> "一般"
        ResearchAbility.LOW -> "低"
    }

    private fun detectOverseasChinese(
        input: ExpertPriorityScoringInput,
        locTier: String?
    ): Triple<Boolean, Boolean, String> {
        if (locTier == "CHINA") {
            return Triple(false, true, "任职地在中国大陆")
        }
        val nat = input.nationality?.trim().orEmpty()
        val natTier = classifyGeoTier(nat)
        if (input.tags.any { it in OVERSEAS_CHINESE_TAGS }) {
            return Triple(true, false, "标签确认海外华人/中国籍")
        }
        if (natTier == "CHINA" || natTier == "GREATER_CHINA" ||
            nat.contains("中国") || nat.contains("华裔") || nat.contains("华人")
        ) {
            return Triple(true, false, "海外中国人（现国籍：$nat）")
        }
        val eduText = "${input.graduatedSchool.orEmpty()} ${input.chinaConnections.orEmpty()}"
        if (CN_UNDERGRAD_REGEX.containsMatchIn(eduText)) {
            return Triple(true, false, "国内高校本科毕业赴海外任职（现国籍：${nat.ifEmpty { "未公开" }}）")
        }
        val cleanedMail = input.inboundBodies.joinToString("\n") { stripQuotedLines(it) }
        if (FLUENT_CJK_REGEX.containsMatchIn(cleanedMail) && natTier !in setOf("2", "3")) {
            return Triple(true, false, "来信中文母语沟通（海外华人）")
        }
        return Triple(false, false, "")
    }

    private fun resolveNationalityTier(nationality: String?, tags: List<String>): String? {
        val direct = classifyGeoTier(nationality)
        if (direct in setOf("1", "2", "3")) return direct
        for (tag in tags) {
            val cleaned = tag.trim()
            if (cleaned in TAG_NAT_EXCLUDED) continue
            if (cleaned.endsWith("籍") || cleaned.endsWith("籍疑似") || cleaned.endsWith("人")) {
                val stripped = cleaned
                    .removeSuffix("籍疑似")
                    .removeSuffix("籍")
                    .removeSuffix("人")
                val tier = classifyGeoTier(stripped)
                if (tier in setOf("1", "2", "3")) return tier
            }
        }
        return null
    }

    private fun detectFullTimeIntent(
        tags: List<String>,
        inboundBodies: List<String>
    ): Triple<FullTimeIntentLevel, String, Boolean> {
        if (tags.any { it.contains("拒绝") }) {
            return Triple(FullTimeIntentLevel.REJECTED, "已标拒绝申报/合作", true)
        }
        if (tags.any { it == "愿意全职" }) {
            return Triple(FullTimeIntentLevel.FULL_TIME, "已标「愿意全职」", false)
        }
        val cleaned = inboundBodies.joinToString("\n") { stripQuotedLines(it) }
        if (FULLTIME_INBOUND_REGEX.containsMatchIn(cleaned)) {
            return Triple(FullTimeIntentLevel.FULL_TIME, "来信明确表达全职来华意向", false)
        }
        if (VISIT_INBOUND_REGEX.containsMatchIn(cleaned)) {
            return Triple(FullTimeIntentLevel.PERIODIC_VISITS, "支持兼职合作+定期来华访问", false)
        }
        return Triple(FullTimeIntentLevel.FLEXIBLE, "常规弹性/兼职合作（启明标准模式）", false)
    }

    private fun detectChinaConnection(
        chinaRaw: String?,
        isOverseasChinese: Boolean
    ): Pair<ChinaConnectionLevel, String> {
        if (isOverseasChinese) {
            return ChinaConnectionLevel.DEEP to "海外中国人/华人（天然母国语言文化与在华纽带）"
        }
        val s = chinaRaw?.trim().orEmpty()
        if (s.isEmpty() || s.contains("暂未查明") || s.contains("暂无") || s.contains("未发现")) {
            return ChinaConnectionLevel.NONE to "暂无公开中国联系"
        }
        if (DEEP_CHINA_REGEX.containsMatchIn(s)) {
            return ChinaConnectionLevel.DEEP to "深度联系（在华求学/任职/客座教职或中企合作）"
        }
        val maxPapers = COAUTHOR_COUNT_REGEX.findAll(s)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: 0
        if (maxPapers >= 10 || MEDIUM_CHINA_REGEX.containsMatchIn(s)) {
            return ChinaConnectionLevel.MEDIUM to "中度联系（来华参会/访学/指导中国学者或高频合著≥10篇）"
        }
        return ChinaConnectionLevel.LIGHT to "轻度联系（与中国学者少量合著或任中国期刊审稿人）"
    }

    private fun detectHighTechField(
        input: ExpertPriorityScoringInput
    ): Triple<HighTechFieldLevel, String, Boolean> {
        if (input.tags.any { it == "专业不合适" }) {
            return Triple(HighTechFieldLevel.EXCLUDED, "人工已标「专业不合适」", true)
        }
        val ind = input.industry?.trim().orEmpty()
        val te = input.technicalExpertise?.trim().orEmpty()
        val kw = input.keyword?.trim().orEmpty()
        val combined = listOf(ind, te, kw, input.tags.joinToString(" ")).joinToString(" | ")
        if (EXCLUDED_FIELD_REGEX.containsMatchIn(ind) ||
            input.tags.any { it in setOf("数学", "应用数学", "统计", "理论物理", "核物理") }
        ) {
            return Triple(HighTechFieldLevel.EXCLUDED, "历史排除学科（非产业高新方向）", false)
        }
        if (input.expertType == "OUT_OF_SCOPE" && !HARDTECH_OVERRIDE_REGEX.containsMatchIn(combined)) {
            return Triple(HighTechFieldLevel.EXCLUDED, "系统学科分类判定超出研发范围(OUT_OF_SCOPE)", false)
        }
        if (SECONDARY_FIELD_REGEX.containsMatchIn(ind)) {
            return if (te.contains("电池") || te.contains("锂电")) {
                Triple(HighTechFieldLevel.ENERGY_CROSS, "资源循环与新能源电池材料交叉领域", false)
            } else {
                Triple(HighTechFieldLevel.GENERAL_CROSS, "一般工程/交叉应用领域", false)
            }
        }
        return Triple(HighTechFieldLevel.CORE, "核心高新产业研发领域", false)
    }

    private data class EnterpriseMatchOutcome(
        val score: Int,
        val matched: List<MatchedEnterpriseItem>,
        val summary: String,
        val overridden: Boolean
    )

    private fun scoreWillingEnterprises(
        input: ExpertPriorityScoringInput,
        htLevel: HighTechFieldLevel
    ): EnterpriseMatchOutcome {
        val ov = input.manualOverrides
        val pinned = ov?.pinnedEnterprises.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val scoreOv = ov?.enterpriseScoreOverride?.coerceIn(0, 8)
        if (pinned.isNotEmpty() || scoreOv != null) {
            val matched = pinned.take(3).map { name ->
                val ent = input.willingEnterprises.firstOrNull { it.name == name }
                MatchedEnterpriseItem(
                    enterpriseId = ent?.id,
                    name = name,
                    shortName = shortenEnterpriseName(name),
                    level = "PINNED",
                    matchedTerms = listOf("人工指定")
                )
            }
            val pts = scoreOv ?: if (matched.isNotEmpty()) 8 else 0
            val desc = buildString {
                append("人工锁定：")
                if (matched.isNotEmpty()) append(matched.joinToString("、") { it.shortName })
                else append("分值 $pts/8")
            }
            return EnterpriseMatchOutcome(pts, matched, desc, overridden = true)
        }

        if (htLevel == HighTechFieldLevel.EXCLUDED) {
            return EnterpriseMatchOutcome(0, emptyList(), "专业不在高新产业范围", overridden = false)
        }
        if (input.willingEnterprises.isEmpty()) {
            return EnterpriseMatchOutcome(0, emptyList(), "当前企业库暂无带「愿意配合」标签的活跃企业", overridden = false)
        }

        val expertText = listOf(
            input.industry.orEmpty(),
            input.technicalExpertise.orEmpty(),
            input.keyword.orEmpty(),
            input.researchFields.orEmpty(),
            input.tags.joinToString(" ")
        ).joinToString(" | ")
        val expertLower = expertText.lowercase(Locale.ROOT)

        if (Regex("(水处理吸附|污染修复)").containsMatchIn(expertText) &&
            !Regex("(半导体|芯片|光刻|电子化学|机器人|大模型|电池)").containsMatchIn(expertText)
        ) {
            return EnterpriseMatchOutcome(0, emptyList(), "偏环境治理，当前配合企业暂无直接对口", overridden = false)
        }

        data class CandidateHit(val item: MatchedEnterpriseItem, val weight: Int, val strong: Boolean)
        val strongHits = mutableListOf<CandidateHit>()
        val mediumHits = mutableListOf<CandidateHit>()

        for (ent in input.willingEnterprises) {
            val rdTerms = ent.wordCloud
                .filter { it.category == WordCloudCategory.RD }
                .sortedByDescending { it.weight }
            val entSearchText = buildString {
                append(ent.name).append(' ')
                append(ent.rdSummary).append(' ')
                rdTerms.forEach { append(it.term).append(' ') }
            }.lowercase(Locale.ROOT)

            var strongScore = 0
            var mediumScore = 0
            val hitLabels = LinkedHashSet<String>()

            // 1) 中英研发概念桥匹配
            for (concept in DOMAIN_CONCEPTS) {
                val triggered = concept.enterpriseTriggers.any { entSearchText.contains(it.lowercase(Locale.ROOT)) }
                if (!triggered) continue
                val sMatches = concept.expertStrongRegexes.filter { it.containsMatchIn(expertText) }
                val mMatches = concept.expertMediumRegexes.filter { it.containsMatchIn(expertText) }
                if (sMatches.isNotEmpty()) {
                    strongScore += sMatches.size * 2 + mMatches.size
                    hitLabels += concept.conceptName
                } else if (mMatches.isNotEmpty()) {
                    mediumScore += mMatches.size
                    hitLabels += concept.conceptName
                }
            }

            // 2) 直接词云词条兜底匹配（支持未来新增任意行业的新配合企业）
            for (wc in rdTerms) {
                val term = wc.term.trim()
                if (term.length < 2) continue
                if (term.length >= 2 && expertLower.contains(term.lowercase(Locale.ROOT))) {
                    val w = wc.weight.coerceIn(1, 5)
                    if (w >= 4) strongScore += 2 else mediumScore += 1
                    hitLabels += term
                }
            }

            if (strongScore > 0) {
                strongHits += CandidateHit(
                    item = MatchedEnterpriseItem(
                        enterpriseId = ent.id,
                        name = ent.name,
                        shortName = shortenEnterpriseName(ent.name),
                        level = "STRONG",
                        matchedTerms = hitLabels.take(4).toList()
                    ),
                    weight = strongScore,
                    strong = true
                )
            } else if (mediumScore > 0) {
                mediumHits += CandidateHit(
                    item = MatchedEnterpriseItem(
                        enterpriseId = ent.id,
                        name = ent.name,
                        shortName = shortenEnterpriseName(ent.name),
                        level = "RELATED",
                        matchedTerms = hitLabels.take(4).toList()
                    ),
                    weight = mediumScore,
                    strong = false
                )
            }
        }

        strongHits.sortByDescending { it.weight }
        mediumHits.sortByDescending { it.weight }

        return when {
            strongHits.isNotEmpty() -> {
                val top = strongHits.take(2)
                val pts = if (top[0].weight >= 3 || top.size >= 2) 8 else 7
                val names = top.joinToString("、") { it.item.name }
                EnterpriseMatchOutcome(pts, top.map { it.item }, "强适配：$names", overridden = false)
            }
            mediumHits.isNotEmpty() -> {
                val top = mediumHits.take(2)
                val names = top.joinToString("、") { it.item.name }
                EnterpriseMatchOutcome(4, top.map { it.item }, "方向相关：$names", overridden = false)
            }
            else -> EnterpriseMatchOutcome(0, emptyList(), "当前配合企业暂无直接对口", overridden = false)
        }
    }

    internal fun stripQuotedLines(raw: String): String {
        val out = mutableListOf<String>()
        for (line in raw.replace("\r\n", "\n").split('\n')) {
            val trimmed = line.trim()
            if (trimmed.startsWith(">")) continue
            if (QUOTE_HEADER_REGEX.containsMatchIn(trimmed)) break
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.contains("consider full-time roles in china if preferred") ||
                lower.contains("consider a full-time r&d role in china if preferred") ||
                lower.contains("collaboration can take the form of a full-time r&d position in china")
            ) {
                continue
            }
            out += trimmed
        }
        return out.joinToString(" ")
    }

    internal fun shortenEnterpriseName(name: String): String {
        var result = name.trim()
        for (suffix in ENTERPRISE_SHORT_SUFFIXES) {
            result = result.replace(suffix, "")
        }
        return result.trim().ifEmpty { name.trim() }
    }

    private fun containsToken(text: String, token: String): Boolean {
        val escaped = Regex.escape(token)
        return Regex("(^|[^a-z])$escaped([^a-z]|$)", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    private fun rx(pattern: String): Regex = Regex(pattern, RegexOption.IGNORE_CASE)
}
