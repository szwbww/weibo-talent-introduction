package com.weibo.talentintroduction.enterprise.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadAccessDeniedException
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.enterprise.controller.EnterpriseController
import com.weibo.talentintroduction.enterprise.domain.Enterprise
import com.weibo.talentintroduction.enterprise.domain.EnterpriseBatchTagsRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseCooperationStatus
import com.weibo.talentintroduction.enterprise.domain.EnterpriseUpsertRequest
import com.weibo.talentintroduction.enterprise.domain.EnterpriseWordCloudGenerateRequest
import com.weibo.talentintroduction.enterprise.domain.WordCloudCategory
import com.weibo.talentintroduction.enterprise.domain.WordCloudItem
import com.weibo.talentintroduction.enterprise.repository.EnterpriseRepository
import com.weibo.talentintroduction.llm.service.LlmChatMessage
import com.weibo.talentintroduction.llm.service.LlmDraftClient
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.ObjectProvider
import org.springframework.mock.web.MockHttpServletRequest
import java.io.ByteArrayInputStream
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong

class EnterpriseServiceTest {

    private val objectMapper = jacksonObjectMapper()

    private class InMemoryEnterpriseRepository : EnterpriseRepository {
        private val seq = AtomicLong(1)
        private val store = linkedMapOf<Long, Enterprise>()

        override fun findByName(name: String): Enterprise? = store.values.firstOrNull { it.name == name }
        override fun findAllByOrderByIdAsc(): List<Enterprise> = store.values.sortedBy { it.id ?: 0L }
        override fun <S : Enterprise> save(entity: S): S {
            val id = entity.id ?: seq.getAndIncrement()
            @Suppress("UNCHECKED_CAST")
            val copy = entity.copy(id = id) as S
            store[id] = copy
            return copy
        }
        override fun <S : Enterprise> saveAll(entities: MutableIterable<S>): MutableIterable<S> =
            entities.map { save(it) }.toMutableList()
        override fun findById(id: Long): Optional<Enterprise> = Optional.ofNullable(store[id])
        override fun existsById(id: Long): Boolean = store.containsKey(id)
        override fun findAll(): MutableIterable<Enterprise> = store.values.toMutableList()
        override fun findAllById(ids: MutableIterable<Long>): MutableIterable<Enterprise> =
            ids.mapNotNull { store[it] }.toMutableList()
        override fun count(): Long = store.size.toLong()
        override fun deleteById(id: Long) { store.remove(id) }
        override fun delete(entity: Enterprise) { entity.id?.let { store.remove(it) } }
        override fun deleteAllById(ids: MutableIterable<Long>) { ids.forEach { store.remove(it) } }
        override fun deleteAll(entities: MutableIterable<Enterprise>) { entities.forEach { delete(it) } }
        override fun deleteAll() { store.clear() }
    }

    private fun providerOf(client: LlmDraftClient?): ObjectProvider<LlmDraftClient> {
        @Suppress("UNCHECKED_CAST")
        val provider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<LlmDraftClient>
        Mockito.`when`(provider.ifAvailable).thenReturn(client)
        return provider
    }

    private fun createStack(llmClient: LlmDraftClient? = null): Triple<InMemoryEnterpriseRepository, EnterpriseService, EnterpriseSeeder> {
        val repo = InMemoryEnterpriseRepository()
        val generator = EnterpriseWordCloudGenerator(providerOf(llmClient), objectMapper)
        val excel = EnterpriseExcelService()
        val service = EnterpriseService(repo, objectMapper, generator, excel)
        val seeder = EnterpriseSeeder(repo, objectMapper)
        return Triple(repo, service, seeder)
    }

    @Test
    fun `seed file contains 149 unique enterprises with initial willing tags and is idempotent`() {
        val (repo, service, seeder) = createStack()
        val (inserted1, skipped1) = seeder.seedMissing()
        assertEquals(149, inserted1)
        assertEquals(0, skipped1)

        val willingRes = service.list(province = "江苏省", tag = "愿意配合", page = 1, size = 50)
        assertEquals(15, willingRes.total)
        assertTrue(willingRes.items.any { it.name == "江苏艾森半导体材料股份有限公司" && it.district == "昆山市" })
        assertTrue(willingRes.items.any { it.name == "苏州瑞可达连接系统股份有限公司" && it.district == "吴中区" })
        assertTrue(willingRes.items.any { it.name == "追觅科技（苏州）有限公司" && it.district == "吴中区" })

        // Verify admin edits are preserved across repeated seeding
        val aisen = willingRes.items.first { it.name == "江苏艾森半导体材料股份有限公司" }
        service.update(aisen.id, EnterpriseUpsertRequest(name = aisen.name, tags = listOf("愿意配合", "核心半导体")))
        val (inserted2, skipped2) = seeder.seedMissing()
        assertEquals(0, inserted2)
        assertEquals(149, skipped2)
        assertEquals(listOf("愿意配合", "核心半导体"), service.getById(aisen.id).tags)
    }

    @Test
    fun `filters by province city district tag term and hideNonCooperative with cascading options`() {
        val (_, service, seeder) = createStack()
        seeder.seedMissing()

        val allJs = service.list(province = "江苏省", page = 1, size = 200)
        assertEquals(149, allJs.total)
        assertEquals(listOf("江苏省"), allJs.filterOptions.provinces)
        assertEquals(listOf("苏州市"), allJs.filterOptions.cities)
        assertEquals(listOf("吴中区", "常熟市", "昆山市"), allJs.filterOptions.districts)

        val changshuAll = service.list(province = "江苏省", city = "苏州市", district = "常熟市", page = 1, size = 200)
        assertEquals(118, changshuAll.total)
        val changshuActive = service.list(
            province = "江苏省",
            city = "苏州市",
            district = "常熟市",
            hideNonCooperative = true,
            page = 1,
            size = 200
        )
        assertEquals(115, changshuActive.total)

        val byTerm = service.list(province = "江苏省", term = "光刻胶", page = 1, size = 50)
        assertTrue(byTerm.items.any { it.name == "江苏艾森半导体材料股份有限公司" })
    }

    @Test
    fun `batch tag update supports ADD REPLACE and REMOVE`() {
        val (_, service, _) = createStack()
        val e1 = service.create(EnterpriseUpsertRequest(name = "测试企业A", province = "江苏省", city = "苏州市", district = "吴中区", tags = listOf("旧标签")))
        val e2 = service.create(EnterpriseUpsertRequest(name = "测试企业B", province = "江苏省", city = "苏州市", district = "昆山市"))

        service.batchUpdateTags(EnterpriseBatchTagsRequest(ids = listOf(e1.id, e2.id), mode = "ADD", tags = listOf("愿意配合", "半导体")))
        assertEquals(listOf("旧标签", "愿意配合", "半导体"), service.getById(e1.id).tags)
        assertEquals(listOf("愿意配合", "半导体"), service.getById(e2.id).tags)

        service.batchUpdateTags(EnterpriseBatchTagsRequest(ids = listOf(e1.id), mode = "REMOVE", tags = listOf("旧标签")))
        assertEquals(listOf("愿意配合", "半导体"), service.getById(e1.id).tags)

        service.batchUpdateTags(EnterpriseBatchTagsRequest(ids = listOf(e2.id), mode = "REPLACE", tags = listOf("A类")))
        assertEquals(listOf("A类"), service.getById(e2.id).tags)
    }

    @Test
    fun `word cloud generator uses LLM when available and falls back to rules when absent`() {
        val fakeLlm = object : LlmDraftClient {
            override fun stitchDraft(inboundQuestion: String, ruleSegments: String, freeText: String): String? = null
            override fun chat(messages: List<LlmChatMessage>, temperature: Double?): String =
                """[{"term":"碳化硅电驱","category":"RD","weight":5},{"term":"科创板上市","category":"HIGHLIGHT","weight":5}]"""
        }
        val (_, llmService, _) = createStack(fakeLlm)
        val llmRes = llmService.generateWordCloud(
            null,
            EnterpriseWordCloudGenerateRequest(name = "某科技", rdSummary = "碳化硅电驱", profile = "科创板上市")
        )
        assertTrue(llmRes.usedLlm)
        assertEquals(2, llmRes.wordCloud.size)
        assertEquals("碳化硅电驱", llmRes.wordCloud[0].term)
        assertEquals(WordCloudCategory.HIGHLIGHT, llmRes.wordCloud[1].category)

        val (_, ruleService, _) = createStack(null)
        val ruleRes = ruleService.generateWordCloud(
            null,
            EnterpriseWordCloudGenerateRequest(
                name = "测试光刻企业",
                rdSummary = "半导体电镀液、光刻胶",
                profile = "科创板上市企业，国家级专精特新小巨人"
            )
        )
        assertFalse(ruleRes.usedLlm)
        assertTrue(ruleRes.wordCloud.any { it.category == WordCloudCategory.RD && it.term == "光刻胶" })
        assertTrue(ruleRes.wordCloud.any { it.category == WordCloudCategory.HIGHLIGHT && it.term == "科创板上市" })
    }

    @Test
    fun `excel export and import roundtrip preserves province city district tags and word cloud`() {
        val (_, service, _) = createStack()
        val created = service.create(
            EnterpriseUpsertRequest(
                name = "导出测试企业有限公司",
                province = "江苏省",
                city = "苏州市",
                district = "常熟市",
                zone = "经开区",
                tags = listOf("愿意配合", "新能源"),
                wordCloud = listOf(
                    WordCloudItem("钙钛矿光伏", WordCloudCategory.RD, 5),
                    WordCloudItem("国家级专精特新小巨人", WordCloudCategory.HIGHLIGHT, 5)
                ),
                cooperationStatus = EnterpriseCooperationStatus.ACTIVE.name,
                remark = "导出备注测试"
            )
        )

        val bytes = service.exportExcel(ids = listOf(created.id))
        WorkbookFactory.create(ByteArrayInputStream(bytes)).use { wb ->
            val sheet = wb.getSheetAt(0)
            assertEquals("企业名称", sheet.getRow(0).getCell(1).stringCellValue)
            assertEquals("省", sheet.getRow(0).getCell(2).stringCellValue)
            assertEquals("导出测试企业有限公司", sheet.getRow(1).getCell(1).stringCellValue)
            assertEquals("江苏省", sheet.getRow(1).getCell(2).stringCellValue)
            assertEquals("苏州市", sheet.getRow(1).getCell(3).stringCellValue)
            assertEquals("常熟市", sheet.getRow(1).getCell(4).stringCellValue)
            assertEquals("愿意配合、新能源", sheet.getRow(1).getCell(6).stringCellValue)
            assertEquals("钙钛矿光伏", sheet.getRow(1).getCell(7).stringCellValue)
        }

        // Import into a fresh repo from the exported bytes
        val (_, freshService, _) = createStack()
        val importRes = freshService.importExcel(ByteArrayInputStream(bytes), updateExisting = false, sourceLabel = "roundtrip")
        assertEquals(1, importRes.insertedCount)
        assertEquals(0, importRes.skippedCount)
        val imported = freshService.list(province = "江苏省").items.single()
        assertEquals("导出测试企业有限公司", imported.name)
        assertEquals(listOf("愿意配合", "新能源"), imported.tags)
        assertEquals(2, imported.wordCloud.size)

        // Second import with updateExisting=false skips
        val skipRes = freshService.importExcel(ByteArrayInputStream(bytes), updateExisting = false, sourceLabel = "roundtrip")
        assertEquals(0, skipRes.insertedCount)
        assertEquals(1, skipRes.skippedCount)
    }

    @Test
    fun `controller enforces strictly admin-only access and rejects fyl user1 and anonymous`() {
        val (_, service, _) = createStack()
        val controller = EnterpriseController(service)

        fun reqAs(user: String?): MockHttpServletRequest = MockHttpServletRequest().apply {
            if (user != null) {
                getSession(true)!!.setAttribute(AuthSessionKeys.USERNAME, user)
            }
        }

        // admin allowed
        val adminRes = controller.list(reqAs("admin"), null, null, null, null, null, null, null, false, 1, 20)
        assertEquals(0, adminRes.total)

        // fyl, user1, and unauthenticated rejected with ADMIN_REQUIRED
        for (actor in listOf("fyl", "user1", "other", null)) {
            val ex = assertThrows(MailReadAccessDeniedException::class.java) {
                controller.list(reqAs(actor), null, null, null, null, null, null, null, false, 1, 20)
            }
            assertEquals(MailReadOnlyPolicy.ADMIN_REQUIRED, ex.code)
        }
    }
}
