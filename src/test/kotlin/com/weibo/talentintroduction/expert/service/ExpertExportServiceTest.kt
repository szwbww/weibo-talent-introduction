package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.ExpertContactManagementService
import com.weibo.talentintroduction.config.AiReplyStreamingConfig
import com.weibo.talentintroduction.discovery.service.DiscoveryPersonQueryService
import com.weibo.talentintroduction.document.service.ExpertMaterialService
import com.weibo.talentintroduction.document.service.ReadyFile
import com.weibo.talentintroduction.expert.controller.CreateExportJobRequest
import com.weibo.talentintroduction.expert.controller.ExpertSerialAndExportController
import com.weibo.talentintroduction.expert.controller.ExportExpertsRequest
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.llm.service.AiReplyGenerationCoordinator
import com.weibo.talentintroduction.mail.domain.MailAttachment
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.namedparam.SqlParameterSource
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.ResultSet
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.Supplier
import java.util.zip.ZipInputStream

class ExpertExportServiceTest {
    @TempDir
    lateinit var tempDir: Path

    private val jdbc = Mockito.mock(NamedParameterJdbcTemplate::class.java)
    private val tx = TransactionTemplate(Mockito.mock(PlatformTransactionManager::class.java))
    private val serialService = Mockito.mock(ExpertSerialNumberService::class.java)
    private val continentResolver = SourceCountryContinentResolver(null)
    private val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
    private val searchService = Mockito.mock(ExpertSearchService::class.java)
    private val personQueryService = Mockito.mock(DiscoveryPersonQueryService::class.java)
    private val contactMgmtService = Mockito.mock(ExpertContactManagementService::class.java)
    private val materialService = Mockito.mock(ExpertMaterialService::class.java)
    private val objectMapper = ObjectMapper()

    private val exportService = ExpertExportService(
        jdbcTemplate = jdbc,
        transactionTemplate = tx,
        serialNumberService = serialService,
        continentResolver = continentResolver,
        expertContactRepository = contactRepo,
        expertSearchService = searchService,
        personQueryService = personQueryService,
        expertContactManagementService = contactMgmtService,
        expertMaterialService = materialService,
        objectMapper = objectMapper
    )

    private fun contact(id: Long, orcidId: String, name: String, level: String = "APPLICATION", op: String = "INVITED") =
        ExpertContact(
            id = id,
            campaignId = 1L,
            orcidId = orcidId,
            expertEmail = "$orcidId@example.com",
            expertName = name,
            currentIndexLevel = level,
            operatorStatus = op
        )

    @Test
    fun `excel preflight separates existing, auto-assignable, and missing sourceCountry experts`() {
        val ids = listOf("0000-0001", "0000-0002", "0000-0003")
        Mockito.`when`(contactRepo.findByOrcidIdIn(Mockito.anyList())).thenReturn(
            listOf(
                contact(1L, "0000-0001", "Alice"),
                contact(2L, "0000-0002", "Bob"),
                contact(3L, "0000-0003", "Charlie")
            )
        )
        Mockito.`when`(serialService.findByExpertKeys(Mockito.anyCollection())).thenReturn(
            mapOf("0000-0001" to "E2017")
        )
        stubJdbcExportQueries(
            profiles = mapOf(
                "0000-0001" to mapOf("chinese_name" to "爱丽丝", "source_country" to "德国"),
                "0000-0002" to mapOf("chinese_name" to "鲍勃", "source_country" to "新加坡"),
                "0000-0003" to mapOf("chinese_name" to "查理", "source_country" to null)
            )
        )

        val preflight = exportService.preflightExcel(ids)
        assertEquals(3, preflight.totalSelected)
        assertEquals(1, preflight.existingSerialCount)
        assertEquals(1, preflight.willAutoAssignCount)
        assertEquals(1, preflight.missingSerialExperts.size)
        assertEquals("0000-0003", preflight.missingSerialExperts.single().expertId)
        assertTrue(preflight.missingSerialExperts.single().reason.contains("来源国家"))
    }

    @Test
    fun `exportExcel auto-completes missing serials, sorts by continent, reuses postdoc as latest org, and falls back ES nationality and keyword`() {
        val ids = listOf("0000-0001", "0000-0002", "0000-0003")
        Mockito.`when`(contactRepo.findByOrcidIdIn(Mockito.anyList())).thenReturn(
            listOf(
                contact(1L, "0000-0001", "Alice"),
                contact(2L, "0000-0002", "Bob"),
                contact(3L, "0000-0003", "Charlie")
            )
        )
        Mockito.`when`(serialService.findByExpertKeys(Mockito.anyCollection())).thenReturn(
            mapOf("0000-0001" to "E2017")
        )
        Mockito.`when`(
            serialService.allocateAutoSerialInTx(
                eqNonNull("0000-0002"),
                eqNonNull('A'),
                eqNonNull("admin"),
                anyNonNull(LocalDateTime.MIN)
            )
        ).thenReturn("A2012")
        Mockito.`when`(searchService.findByOrcidId("0000-0001", ExpertIndexLevel.APPLICATION)).thenReturn(
            ExpertProfile(
                orcidId = "0000-0001", email = "a@example.com", givenNames = "Alice", familyNames = "Smith",
                country = "DE", keyword = "ES-Keyword", employment = null, nationality = "ES-German"
            )
        )
        Mockito.`when`(searchService.findByOrcidId("0000-0002", ExpertIndexLevel.APPLICATION)).thenReturn(
            ExpertProfile(
                orcidId = "0000-0002", email = "b@example.com", givenNames = "Bob", familyNames = "Tan",
                country = "SG", keyword = "ES-Old-Kw", employment = null, nationality = "ES-Old-Nat"
            )
        )
        stubJdbcExportQueries(
            profiles = mapOf(
                "0000-0001" to mapOf(
                    "chinese_name" to "爱丽丝",
                    "source_country" to "德国",
                    "nationality" to null,
                    "keyword" to null,
                    "postdoc_organization" to "慕尼黑工大",
                    "postdoc_period" to "2022年至今",
                    "research_ability" to "VERY_STRONG"
                ),
                "0000-0002" to mapOf(
                    "chinese_name" to "鲍勃",
                    "source_country" to "新加坡",
                    "nationality" to "新加坡籍（人工）",
                    "keyword" to "光电材料（人工）",
                    "postdoc_organization" to "NUS",
                    "postdoc_period" to "2021年至今",
                    "research_ability" to "STRONG",
                    "matched_companies" to "企业A\n企业B",
                    "china_connections" to "曾赴上海交通大学访学；与华为开展研发合作"
                ),
                "0000-0003" to mapOf("chinese_name" to "查理", "source_country" to null)
            )
        )

        assertThrows(ExportIncompleteException::class.java) {
            exportService.exportExcel(ids, ignoreMissingSerial = false, username = "admin")
        }

        val bytes = exportService.exportExcel(ids, ignoreMissingSerial = true, username = "admin")
        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            val sheet = wb.getSheetAt(0)
            val headers = (0..22).map { sheet.getRow(2).getCell(it).stringCellValue }
            assertEquals(ExpertExportService.EXCEL_HEADERS, headers)
            assertEquals("适配配合企业", headers.last())

            // A2012 排在 E2017 之前
            val row1 = sheet.getRow(3)
            assertEquals("A2012", row1.getCell(0).stringCellValue)
            assertEquals("Bob Tan", row1.getCell(1).stringCellValue)
            assertEquals("新加坡籍（人工）", row1.getCell(4).stringCellValue)
            assertEquals("NUS", row1.getCell(9).stringCellValue)
            assertEquals("2021年至今", row1.getCell(10).stringCellValue)
            assertEquals("光电材料（人工）", row1.getCell(16).stringCellValue)
            assertEquals("强", row1.getCell(17).stringCellValue)
            assertEquals("企业A\n企业B", row1.getCell(18).stringCellValue)
            assertEquals("曾赴上海交通大学访学；与华为开展研发合作", row1.getCell(19).stringCellValue)

            val row2 = sheet.getRow(4)
            assertEquals("E2017", row2.getCell(0).stringCellValue)
            assertEquals("Alice Smith", row2.getCell(1).stringCellValue)
            assertEquals("ES-German", row2.getCell(4).stringCellValue)
            assertEquals("慕尼黑工大", row2.getCell(9).stringCellValue)
            assertEquals("2022年至今", row2.getCell(10).stringCellValue)
            assertEquals("ES-Keyword", row2.getCell(16).stringCellValue)
            assertEquals("很强", row2.getCell(17).stringCellValue)
            assertEquals("", row2.getCell(19).stringCellValue)
        }
    }

    @Test
    fun `desensitized CV preflight and zip export name single and multi files by serial code`() {
        val file1 = Files.write(tempDir.resolve("cv1.pdf"), "pdf-1".toByteArray(StandardCharsets.UTF_8))
        val file2 = Files.write(tempDir.resolve("cv2.pdf"), "pdf-2".toByteArray(StandardCharsets.UTF_8))
        val file3 = Files.write(tempDir.resolve("cv3.docx"), "docx-3".toByteArray(StandardCharsets.UTF_8))

        val ids = listOf("0000-0001", "0000-0002", "0000-0003")
        Mockito.`when`(contactRepo.findByOrcidIdIn(Mockito.anyList())).thenReturn(
            listOf(
                contact(1L, "0000-0001", "Single"),
                contact(2L, "0000-0002", "Multi"),
                contact(3L, "0000-0003", "MissingCv")
            )
        )
        Mockito.`when`(serialService.findByExpertKeys(Mockito.anyCollection())).thenReturn(
            mapOf("0000-0001" to "A2000", "0000-0002" to "E2001")
        )
        stubJdbcExportQueries(
            profiles = mapOf(
                "0000-0001" to mapOf("chinese_name" to "专家一", "source_country" to "以色列"),
                "0000-0002" to mapOf("chinese_name" to "专家二", "source_country" to "西班牙"),
                "0000-0003" to mapOf("chinese_name" to "专家三", "source_country" to "法国")
            ),
            materialRows = listOf(
                MaterialStubRow(1L, 101L, 10L, "脱敏简历_1.pdf", "cv1.pdf", """["脱敏简历"]"""),
                MaterialStubRow(2L, 201L, 20L, "脱敏版本A.pdf", "raw.pdf", """["脱敏简历","英文"]"""),
                MaterialStubRow(2L, 202L, null, "脱敏版本B.docx", "cv3.docx", """["脱敏简历"]"""),
                MaterialStubRow(3L, 301L, null, "原件简历.pdf", "orig.pdf", """["原始简历"]""")
            )
        )
        Mockito.`when`(materialService.resolveReadyFile(1L, 101L)).thenReturn(
            ReadyFile(MailAttachment(id = 101L, fileName = "cv1.pdf", contentType = "application/pdf"), file1)
        )
        Mockito.`when`(materialService.resolveReadyFile(2L, 201L)).thenReturn(
            ReadyFile(MailAttachment(id = 201L, fileName = "raw.pdf", contentType = "application/pdf"), file2)
        )
        Mockito.`when`(materialService.resolveReadyFile(2L, 202L)).thenReturn(
            ReadyFile(MailAttachment(id = 202L, fileName = "cv3.docx", contentType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"), file3)
        )

        val preflight = exportService.preflightDesensitizedCv(ids)
        assertEquals(3, preflight.totalSelected)
        assertEquals(2, preflight.readyExpertCount)
        assertEquals(3, preflight.readyFileCount)
        assertEquals(1, preflight.skippedExperts.size)
        assertEquals("0000-0003", preflight.skippedExperts.single().expertId)
        assertTrue(preflight.skippedExperts.single().reason.contains("脱敏简历"))

        val zipOut = ByteArrayOutputStream()
        exportService.writeDesensitizedCvZip(ids, ignoreIncomplete = true, username = "admin", outputStream = zipOut)

        val entries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(zipOut.toByteArray()), StandardCharsets.UTF_8).use { zipIn ->
            while (true) {
                val entry = zipIn.nextEntry ?: break
                entries[entry.name] = String(zipIn.readBytes(), StandardCharsets.UTF_8)
            }
        }
        assertEquals(
            mapOf(
                "A2000.pdf" to "pdf-1",
                "E2001_1.pdf" to "pdf-2",
                "E2001_2.docx" to "docx-3"
            ),
            entries
        )
    }

    @Test
    fun `controller leaves response headers clean when zip export fails preflight`() {
        Mockito.`when`(contactRepo.findByOrcidIdIn(Mockito.anyList())).thenReturn(
            listOf(contact(1L, "0000-0001", "MissingCv"))
        )
        Mockito.`when`(serialService.findByExpertKeys(Mockito.anyCollection())).thenReturn(emptyMap())
        stubJdbcExportQueries(profiles = emptyMap())

        val controller = ExpertSerialAndExportController(serialService, exportService)
        val req = MockHttpServletRequest().apply { getSession(true)!!.setAttribute(AuthSessionKeys.USERNAME, "admin") }
        val resp = MockHttpServletResponse()

        assertThrows(ExportIncompleteException::class.java) {
            controller.exportDesensitizedCv(req, ExportExpertsRequest(listOf("0000-0001")), resp)
        }
        assertEquals(null, resp.getHeader("Content-Disposition"))
    }

    @Test
    fun `publication-patent preflight and zip export match tag 论文专利清单 and report progress`() {
        val file1 = Files.write(tempDir.resolve("pp1.pdf"), "pub-1".toByteArray(StandardCharsets.UTF_8))
        val file2 = Files.write(tempDir.resolve("pp2.pdf"), "pub-2".toByteArray(StandardCharsets.UTF_8))
        val file3 = Files.write(tempDir.resolve("pp3.pdf"), "pub-3".toByteArray(StandardCharsets.UTF_8))

        val ids = listOf("0000-0001", "0000-0002", "0000-0003")
        Mockito.`when`(contactRepo.findByOrcidIdIn(Mockito.anyList())).thenReturn(
            listOf(
                contact(1L, "0000-0001", "SinglePub"),
                contact(2L, "0000-0002", "MultiPub"),
                contact(3L, "0000-0003", "MissingPub")
            )
        )
        Mockito.`when`(serialService.findByExpertKeys(Mockito.anyCollection())).thenReturn(
            mapOf("0000-0001" to "A2007", "0000-0002" to "E2014", "0000-0003" to "N2001")
        )
        stubJdbcExportQueries(
            profiles = mapOf(
                "0000-0001" to mapOf("chinese_name" to "专家一", "source_country" to "以色列"),
                "0000-0002" to mapOf("chinese_name" to "专家二", "source_country" to "德国"),
                "0000-0003" to mapOf("chinese_name" to "专家三", "source_country" to "美国")
            ),
            materialRows = listOf(
                MaterialStubRow(1L, 101L, null, "A2007_近五年论文与专利清单.pdf", "pp1.pdf", """["论文专利清单"]"""),
                MaterialStubRow(2L, 201L, null, "清单1.pdf", "pp2.pdf", """["论文专利清单"]"""),
                MaterialStubRow(2L, 202L, null, "清单2.pdf", "pp3.pdf", """["论文专利清单"]"""),
                MaterialStubRow(3L, 301L, null, "脱敏简历.pdf", "cv.pdf", """["脱敏简历"]""")
            )
        )
        Mockito.`when`(materialService.resolveReadyFile(1L, 101L)).thenReturn(
            ReadyFile(MailAttachment(id = 101L, fileName = "pp1.pdf", contentType = "application/pdf"), file1)
        )
        Mockito.`when`(materialService.resolveReadyFile(2L, 201L)).thenReturn(
            ReadyFile(MailAttachment(id = 201L, fileName = "pp2.pdf", contentType = "application/pdf"), file2)
        )
        Mockito.`when`(materialService.resolveReadyFile(2L, 202L)).thenReturn(
            ReadyFile(MailAttachment(id = 202L, fileName = "pp3.pdf", contentType = "application/pdf"), file3)
        )

        val preflight = exportService.preflightPublicationPatent(ids)
        assertEquals(3, preflight.totalSelected)
        assertEquals(2, preflight.readyExpertCount)
        assertEquals(3, preflight.readyFileCount)
        assertEquals(1, preflight.skippedExperts.size)
        assertEquals("0000-0003", preflight.skippedExperts.single().expertId)
        assertTrue(preflight.skippedExperts.single().reason.contains("论文专利清单"))

        val progressEvents = mutableListOf<Triple<String, Int, Int>>()
        val zipOut = ByteArrayOutputStream()
        exportService.writePublicationPatentZip(
            expertIds = ids,
            ignoreIncomplete = true,
            username = "admin",
            outputStream = zipOut,
            progressListener = { phase, processed, total, _ ->
                progressEvents += Triple(phase, processed, total)
            }
        )

        val entries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(zipOut.toByteArray()), StandardCharsets.UTF_8).use { zipIn ->
            while (true) {
                val entry = zipIn.nextEntry ?: break
                entries[entry.name] = String(zipIn.readBytes(), StandardCharsets.UTF_8)
            }
        }
        assertEquals(
            mapOf(
                "A2007.pdf" to "pub-1",
                "E2014_1.pdf" to "pub-2",
                "E2014_2.pdf" to "pub-3"
            ),
            entries
        )
        assertTrue(progressEvents.any { it == Triple("PROCESSING", 1, 2) })
        assertTrue(progressEvents.any { it == Triple("PROCESSING", 2, 2) })
    }

    @Test
    fun `export job service executes publication-patent job with progress, owner isolation, and controller download`() {
        val file1 = Files.write(tempDir.resolve("job_pp1.pdf"), "job-pub-1".toByteArray(StandardCharsets.UTF_8))
        Mockito.`when`(contactRepo.findByOrcidIdIn(Mockito.anyList())).thenReturn(
            listOf(contact(1L, "0000-0001", "Alice"))
        )
        Mockito.`when`(serialService.findByExpertKeys(Mockito.anyCollection())).thenReturn(
            mapOf("0000-0001" to "A2007")
        )
        stubJdbcExportQueries(
            profiles = mapOf("0000-0001" to mapOf("chinese_name" to "爱丽丝", "source_country" to "以色列")),
            materialRows = listOf(
                MaterialStubRow(1L, 101L, null, "A2007_论文专利清单.pdf", "job_pp1.pdf", """["论文专利清单"]""")
            )
        )
        Mockito.`when`(materialService.resolveReadyFile(1L, 101L)).thenReturn(
            ReadyFile(MailAttachment(id = 101L, fileName = "job_pp1.pdf", contentType = "application/pdf"), file1)
        )

        val syncExec = object : java.util.concurrent.AbstractExecutorService() {
            private var down = false
            override fun shutdown() { down = true }
            override fun shutdownNow(): MutableList<Runnable> { down = true; return mutableListOf() }
            override fun isShutdown() = down
            override fun isTerminated() = down
            override fun awaitTermination(timeout: Long, unit: java.util.concurrent.TimeUnit) = true
            override fun execute(command: Runnable) { command.run() }
        }
        val jobWorkDir = tempDir.resolve("jobs")
        val jobService = ExpertExportJobService(exportService, executor = syncExec, workDir = jobWorkDir)
        try {
            val controller = ExpertSerialAndExportController(serialService, exportService, jobService)
            val adminReq = MockHttpServletRequest().apply { getSession(true)!!.setAttribute(AuthSessionKeys.USERNAME, "admin") }
            val otherReq = MockHttpServletRequest().apply { getSession(true)!!.setAttribute(AuthSessionKeys.USERNAME, "other") }

            val createResp = controller.createExportJob(
                adminReq,
                CreateExportJobRequest(type = "PUBLICATION_PATENT", expertIds = listOf("0000-0001"), ignoreIncomplete = true)
            )
            assertEquals(202, createResp.statusCodeValue)
            val createdView = createResp.body as ExpertExportJobView
            assertEquals("COMPLETED", createdView.status)
            assertEquals(100, createdView.percent)
            assertEquals(1, createdView.processedCount)
            assertEquals(1, createdView.totalCount)
            assertTrue(createdView.fileName!!.startsWith("论文专利清单_"))
            assertTrue(createdView.fileSize!! > 0L)

            // Owner isolation: another user cannot read or download the job
            assertThrows(ExportJobNotFoundException::class.java) {
                controller.getExportJob(otherReq, createdView.jobId)
            }

            // Download streams exact ZIP with Content-Length
            val dlResp = MockHttpServletResponse()
            controller.downloadExportJob(adminReq, createdView.jobId, dlResp)
            assertEquals("application/zip", dlResp.contentType)
            assertEquals(createdView.fileSize!!.toInt(), dlResp.contentLength)
            assertTrue(dlResp.getHeader("Content-Disposition")!!.contains("attachment"))

            val entries = linkedMapOf<String, String>()
            ZipInputStream(ByteArrayInputStream(dlResp.contentAsByteArray), StandardCharsets.UTF_8).use { zipIn ->
                while (true) {
                    val entry = zipIn.nextEntry ?: break
                    entries[entry.name] = String(zipIn.readBytes(), StandardCharsets.UTF_8)
                }
            }
            assertEquals(mapOf("A2007.pdf" to "job-pub-1"), entries)
        } finally {
            jobService.shutdown()
        }
    }

    @Test
    fun `Spring starts export controller with AI executors and keeps a dedicated export pool`() {
        ApplicationContextRunner()
            .withUserConfiguration(
                ExpertSerialAndExportController::class.java,
                ExpertExportJobService::class.java,
                AiReplyStreamingConfig::class.java,
                AiReplyGenerationCoordinator::class.java
            )
            .withBean(ExpertSerialNumberService::class.java, Supplier { serialService })
            .withBean(ExpertExportService::class.java, Supplier { exportService })
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).hasSingleBean(ExpertSerialAndExportController::class.java)
                assertThat(context).hasSingleBean(AiReplyGenerationCoordinator::class.java)
                assertThat(context.getBeansOfType(ExecutorService::class.java))
                    .containsKeys("aiReplyStreamExecutor", "aiReplyStreamScheduler")

                val jobService = context.getBean(ExpertExportJobService::class.java)
                val executor = ReflectionTestUtils.getField(jobService, "executor") as ExecutorService
                val threadName = executor.submit(Callable { Thread.currentThread().name }).get(5, TimeUnit.SECONDS)
                assertThat(threadName).startsWith("expert-export-job-")
            }
    }

    private fun <T> eqNonNull(value: T): T {
        Mockito.eq(value)
        return value
    }

    private fun <T> anyNonNull(fallback: T): T {
        Mockito.any<T>()
        return fallback
    }

    private data class MaterialStubRow(
        val contactId: Long,
        val attachmentId: Long,
        val parentAttachmentId: Long?,
        val displayName: String?,
        val originalFileName: String?,
        val tagsJson: String
    )

    @Suppress("UNCHECKED_CAST")
    private fun stubJdbcExportQueries(
        profiles: Map<String, Map<String, String?>>,
        materialRows: List<MaterialStubRow> = emptyList()
    ) {
        Mockito.doAnswer { invocation ->
            val sql = invocation.arguments[0] as String
            val params = invocation.arguments[1] as MapSqlParameterSource
            val mapper = invocation.arguments[2] as RowMapper<Any?>
            when {
                sql.contains("FROM expert_manual_profile") -> {
                    val keys = params.getValue("keys") as Collection<String>
                    keys.mapNotNull { key ->
                        val row = profiles[key] ?: return@mapNotNull null
                        val rs = Mockito.mock(ResultSet::class.java)
                        Mockito.`when`(rs.getString("expert_key")).thenReturn(key)
                        row.forEach { (col, v) -> Mockito.`when`(rs.getString(col)).thenReturn(v) }
                        mapper.mapRow(rs, 0)
                    }
                }
                sql.contains("FROM expert_document d") -> {
                    val cIds = (params.getValue("contactIds") as Collection<Long>).toSet()
                    materialRows.filter { it.contactId in cIds }.map { row ->
                        val rs = Mockito.mock(ResultSet::class.java)
                        Mockito.`when`(rs.getLong("expert_contact_id")).thenReturn(row.contactId)
                        Mockito.`when`(rs.getLong("attachment_id")).thenReturn(row.attachmentId)
                        Mockito.`when`(rs.getObject("parent_attachment_id")).thenReturn(row.parentAttachmentId)
                        Mockito.`when`(rs.getString("display_name")).thenReturn(row.displayName)
                        Mockito.`when`(rs.getString("tags_json")).thenReturn(row.tagsJson)
                        Mockito.`when`(rs.getString("file_name")).thenReturn(row.originalFileName)
                        mapper.mapRow(rs, 0)
                    }
                }
                else -> emptyList<Any?>()
            }
        }.`when`(jdbc).query(
            Mockito.anyString(),
            Mockito.any(SqlParameterSource::class.java),
            Mockito.any<RowMapper<Any?>>()
        )
    }
}
