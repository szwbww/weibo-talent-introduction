package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.enterprise.domain.WordCloudCategory
import com.weibo.talentintroduction.enterprise.domain.WordCloudItem
import com.weibo.talentintroduction.expert.domain.ChinaConnectionLevel
import com.weibo.talentintroduction.expert.domain.ExpertPriorityManualOverrides
import com.weibo.talentintroduction.expert.domain.FullTimeIntentLevel
import com.weibo.talentintroduction.expert.domain.HighTechFieldLevel
import com.weibo.talentintroduction.expert.domain.ResearchAbility
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExpertPriorityScoringEngineTest {

    private val willingEnterprises = listOf(
        WillingEnterpriseSnapshot(
            id = 1L,
            name = "晶瑞电子材料股份有限公司",
            rdSummary = "电子化学品/半导体材料、化学合成、高分子材料",
            wordCloud = listOf(
                WordCloudItem("光刻胶", WordCloudCategory.RD, 5),
                WordCloudItem("高分子材料", WordCloudCategory.RD, 4)
            )
        ),
        WillingEnterpriseSnapshot(
            id = 2L,
            name = "核数聚",
            rdSummary = "大模型智能体（Agent）评测与开发研究",
            wordCloud = listOf(
                WordCloudItem("大语言模型", WordCloudCategory.RD, 5),
                WordCloudItem("智能体", WordCloudCategory.RD, 5)
            )
        ),
        WillingEnterpriseSnapshot(
            id = 3L,
            name = "苏州协同创新智能制造科技有限公司",
            rdSummary = "工业互联网、AI大模型、智改数转",
            wordCloud = listOf(
                WordCloudItem("工业互联网", WordCloudCategory.RD, 5),
                WordCloudItem("云计算", WordCloudCategory.RD, 4)
            )
        ),
        WillingEnterpriseSnapshot(
            id = 4L,
            name = "江苏半导体新材料测试公司",
            rdSummary = "超纯碳纳米管阵列",
            wordCloud = listOf(
                WordCloudItem("碳纳米管阵列", WordCloudCategory.RD, 5)
            )
        )
    )

    @Test
    fun `geo tiers follow confirmed rules for Europe Armenia Turkey and Indonesia`() {
        assertEquals("1", ExpertPriorityScoringEngine.classifyGeoTier("意大利"))
        assertEquals("1", ExpertPriorityScoringEngine.classifyGeoTier("亚美尼亚"))
        assertEquals("1", ExpertPriorityScoringEngine.classifyGeoTier("塞尔维亚"))
        assertEquals("1", ExpertPriorityScoringEngine.classifyGeoTier("俄罗斯"))
        assertEquals("1", ExpertPriorityScoringEngine.classifyGeoTier("AM"))
        // 土耳其全境（含伊斯坦布尔欧洲侧）按第二档计分
        assertEquals("2", ExpertPriorityScoringEngine.classifyGeoTier("土耳其（伊斯坦布尔欧洲侧）"))
        assertEquals("2", ExpertPriorityScoringEngine.classifyGeoTier("土耳其（亚洲侧）"))
        assertEquals("2", ExpertPriorityScoringEngine.classifyGeoTier("TR"))
        // 印度尼西亚不得误命中印度
        assertEquals("2", ExpertPriorityScoringEngine.classifyGeoTier("印度尼西亚"))
        assertEquals("3", ExpertPriorityScoringEngine.classifyGeoTier("印度"))
        assertEquals("3", ExpertPriorityScoringEngine.classifyGeoTier("巴基斯坦"))
        assertEquals("3", ExpertPriorityScoringEngine.classifyGeoTier("埃及"))
        assertEquals("CHINA", ExpertPriorityScoringEngine.classifyGeoTier("中国"))
    }

    @Test
    fun `overseas Chinese ranking P1 over P2 over foreign experts`() {
        val p1Chinese = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "N2001",
                sourceCountry = "美国",
                nationality = "美国",
                graduatedSchool = "美国西北大学（运筹学博士）",
                chinaConnections = "2008年本科毕业于中国科学技术大学近代物理系",
                professionalTitle = "机器学习工程师",
                industry = "大模型智能体与推荐系统",
                technicalExpertise = "深度排序、推荐特征工程",
                citationCount = 545,
                worksCount = 23,
                willingEnterprises = willingEnterprises
            )
        )
        val p1ChineseCitizenAbroad = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "O2000",
                sourceCountry = "澳大利亚",
                nationality = "中国",
                professionalTitle = "博士后研究员",
                industry = "矿物加工、冶金与资源循环",
                technicalExpertise = "废旧电池材料回收",
                citationCount = 1023,
                hIndex = 17,
                willingEnterprises = willingEnterprises
            )
        )
        val p2Chinese = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "M2001",
                sourceCountry = "马来西亚",
                nationality = "中国",
                professionalTitle = "副教授",
                industry = "高分子材料与电子化学品",
                citationCount = 1200,
                willingEnterprises = willingEnterprises
            )
        )
        val foreignEurope = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "E2028",
                sourceCountry = "意大利",
                nationality = "意大利",
                professionalTitle = "正教授",
                industry = "大语言模型与知识图谱",
                citationCount = 4379,
                hIndex = 23,
                willingEnterprises = willingEnterprises
            )
        )

        assertTrue(p1Chinese.summary.isOverseasChinese)
        assertEquals("P1_OC_T1", p1Chinese.summary.priorityGroup)
        assertEquals(58, p1Chinese.summary.anchorScore)
        assertEquals("S", p1Chinese.summary.grade)

        assertTrue(p1ChineseCitizenAbroad.summary.isOverseasChinese)
        assertEquals("P1_OC_T1", p1ChineseCitizenAbroad.summary.priorityGroup)
        assertFalse(p1ChineseCitizenAbroad.summary.capped)

        assertTrue(p2Chinese.summary.isOverseasChinese)
        assertEquals("P2_OC_OTHER", p2Chinese.summary.priorityGroup)
        assertEquals(48, p2Chinese.summary.anchorScore)

        assertFalse(foreignEurope.summary.isOverseasChinese)
        assertEquals("P3_T1", foreignEurope.summary.priorityGroup)

        assertTrue(p1Chinese.summary.totalScore > p2Chinese.summary.totalScore)
        assertTrue(p2Chinese.summary.totalScore > foreignEurope.summary.totalScore)
    }

    @Test
    fun `Korean name and foreign China-trained PhD are not misclassified as overseas Chinese`() {
        val korean = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "A2021",
                sourceCountry = "韩国",
                nationality = "韩国",
                chinaConnections = "2002–2005年任上海交通大学特聘教授；合著论文35篇",
                professionalTitle = "正教授",
                industry = "机械工程",
                citationCount = 3349,
                hIndex = 32,
                willingEnterprises = willingEnterprises
            )
        )
        val foreignPhdInChina = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "A2010",
                sourceCountry = "巴基斯坦",
                nationality = "巴基斯坦",
                graduatedSchool = "北京科技大学（工程博士）",
                chinaConnections = "毕业于北京科技大学获博士学位；中文流利；合著51篇",
                professionalTitle = "副教授",
                industry = "材料工程",
                citationCount = 2480,
                willingEnterprises = willingEnterprises
            )
        )
        assertFalse(korean.summary.isOverseasChinese)
        assertEquals(7, korean.summary.chinaScore)
        assertFalse(foreignPhdInChina.summary.isOverseasChinese)
        assertEquals("P3_T3", foreignPhdInChina.summary.priorityGroup)
    }

    @Test
    fun `Armenia and Italy stay above Turkey and ordinary Tier2 even with strong research`() {
        val armenia = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "A2024",
                sourceCountry = "亚美尼亚",
                nationality = "亚美尼亚",
                professionalTitle = "正教授",
                industry = "高性能计算与云计算",
                citationCount = 639,
                hIndex = 14,
                willingEnterprises = willingEnterprises
            )
        )
        val italy = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "E2021",
                sourceCountry = "意大利",
                nationality = "意大利",
                professionalTitle = "长聘轨助理教授",
                industry = "生物材料化学",
                technicalExpertise = "生物聚合物绿色合成",
                citationCount = 528,
                hIndex = 14,
                willingEnterprises = willingEnterprises
            )
        )
        val turkey = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "E2000",
                sourceCountry = "土耳其（伊斯坦布尔欧洲侧）",
                nationality = "土耳其",
                professionalTitle = "教授",
                industry = "人工智能与机器人",
                citationCount = 7208,
                hIndex = 42,
                willingEnterprises = willingEnterprises
            )
        )

        assertEquals("P3_T1", armenia.summary.priorityGroup)
        assertEquals("P3_T1", italy.summary.priorityGroup)
        assertEquals("P3_T2", turkey.summary.priorityGroup)
        assertTrue(armenia.summary.totalScore > turkey.summary.totalScore)
        assertTrue(italy.summary.totalScore > turkey.summary.totalScore)
        assertTrue(italy.summary.matchedEnterprises.any { it.name.contains("晶瑞") })
    }

    @Test
    fun `caps apply for domestic China, excluded field, and rejected tag`() {
        val domestic = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "CN1",
                sourceCountry = "中国",
                nationality = "中国",
                industry = "半导体",
                willingEnterprises = willingEnterprises
            )
        )
        assertEquals("P_WARN", domestic.summary.priorityGroup)
        assertTrue(domestic.summary.capped)
        assertTrue(domestic.summary.totalScore <= 30)
        assertEquals("D", domestic.summary.grade)

        val pureMath = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "M1",
                sourceCountry = "德国",
                nationality = "德国",
                industry = "应用数学与图论",
                citationCount = 15000,
                willingEnterprises = willingEnterprises
            )
        )
        assertEquals(0, pureMath.summary.hightechScore)
        assertTrue(pureMath.summary.totalScore <= 35)
        assertEquals("D", pureMath.summary.grade)

        val rejected = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "R1",
                sourceCountry = "美国",
                nationality = "美国",
                tags = listOf("拒绝申报"),
                industry = "大模型",
                willingEnterprises = willingEnterprises
            )
        )
        assertTrue(rejected.summary.capped)
        assertTrue(rejected.summary.totalScore <= 30)
        assertEquals("D", rejected.summary.grade)
    }

    @Test
    fun `research ability curve rewards VERY_STRONG and quotes are stripped from full-time detection`() {
        val quotedOnly = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "Q1",
                sourceCountry = "法国",
                inboundBodies = listOf("Thanks, I will review.\n> We also consider full-time roles in China if preferred.")
            )
        )
        assertEquals(FullTimeIntentLevel.FLEXIBLE.score, quotedOnly.summary.fulltimeScore)

        val inferredStrong = ExpertPriorityScoringEngine.inferResearchAbility(citationCount = 12000, hIndex = 48)
        assertEquals(ResearchAbility.VERY_STRONG, inferredStrong)
        assertEquals(9, ExpertPriorityScoringEngine.researchAbilityPoints(ResearchAbility.VERY_STRONG))
        assertEquals(5, ExpertPriorityScoringEngine.researchAbilityPoints(ResearchAbility.STRONG))
        assertEquals(2, ExpertPriorityScoringEngine.researchAbilityPoints(ResearchAbility.AVERAGE))
    }

    @Test
    fun `dynamic wordCloud term matches new willing enterprise without hardcoding`() {
        val result = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "NEW1",
                sourceCountry = "德国",
                industry = "新材料",
                technicalExpertise = "超纯碳纳米管阵列生长与表征",
                willingEnterprises = willingEnterprises
            )
        )
        assertTrue(result.summary.matchedEnterprises.any { it.name == "江苏半导体新材料测试公司" })
        assertTrue(result.summary.enterpriseScore >= 7)
    }

    @Test
    fun `manual overrides take precedence over automatic detection`() {
        val result = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "OV1",
                sourceCountry = "巴西",
                nationality = "巴西",
                industry = "应用数学",
                manualOverrides = ExpertPriorityManualOverrides(
                    overseasChinese = true,
                    geoTierOverride = "1",
                    fullTimeIntent = FullTimeIntentLevel.FULL_TIME,
                    chinaConnection = ChinaConnectionLevel.DEEP,
                    highTechField = HighTechFieldLevel.CORE,
                    enterpriseScoreOverride = 8,
                    pinnedEnterprises = listOf("核数聚"),
                    note = "会议确认系华裔专家且愿全职"
                ),
                willingEnterprises = willingEnterprises
            )
        )
        assertTrue(result.summary.isOverseasChinese)
        assertEquals("P1_OC_T1", result.summary.priorityGroup)
        assertEquals(58, result.summary.anchorScore)
        assertEquals(8, result.summary.fulltimeScore)
        assertEquals(7, result.summary.chinaScore)
        assertEquals(10, result.summary.hightechScore)
        assertEquals(8, result.summary.enterpriseScore)
        assertEquals("S", result.summary.grade)
        assertTrue(result.breakdown.all { it.key == "research" || it.overridden })
    }

    @Test
    fun `guoren tag classifies overseas expert in Tier1 as P1 overseas Chinese`() {
        val result = ExpertPriorityScoringEngine.score(
            ExpertPriorityScoringInput(
                expertKey = "JP-GR-1",
                sourceCountry = "日本",
                tags = listOf("日本", "国人", "人工智能"),
                willingEnterprises = willingEnterprises
            )
        )
        assertTrue(result.summary.isOverseasChinese)
        assertEquals("P1_OC_T1", result.summary.priorityGroup)
        assertEquals(58, result.summary.anchorScore)
        assertEquals(7, result.summary.chinaScore)
        assertEquals("S", result.summary.grade)
    }
}
