package com.weibo.talentintroduction.settlement.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.campaign.service.MaterialCoverage
import com.weibo.talentintroduction.campaign.service.MaterialCoverageService
import com.weibo.talentintroduction.expert.domain.ExpertRoleOption
import com.weibo.talentintroduction.expert.service.ExpertRoleBindingService
import com.weibo.talentintroduction.settlement.domain.UpdateSettlementMaterialRequest
import com.weibo.talentintroduction.settlement.domain.UpdateSettlementMeetingRequest
import com.weibo.talentintroduction.settlement.repository.SettlementRepository
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.transaction.support.TransactionTemplate
import java.io.ByteArrayInputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class SettlementServiceTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var repository: SettlementRepository
    private lateinit var materialCoverageService: MaterialCoverageService
    private lateinit var roleBindingService: ExpertRoleBindingService
    private lateinit var service: SettlementService
    private val excelExporter = SettlementExcelExporter()
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-23T04:00:00Z"), ZoneOffset.UTC)

    @BeforeEach
    fun setUp() {
        val ds = DriverManagerDataSource("jdbc:h2:mem:settlement_${UUID.randomUUID()};MODE=MySQL;DB_CLOSE_DELAY=-1")
        jdbc = NamedParameterJdbcTemplate(ds)
        jdbc.jdbcOperations.execute(
            """
            CREATE TABLE expert_contact (
                id BIGINT PRIMARY KEY,
                orcid_id VARCHAR(64) NOT NULL,
                expert_name VARCHAR(255) NULL,
                expert_email VARCHAR(255) NOT NULL,
                archived_at DATETIME(3) NULL
            );
            CREATE TABLE expert_role (
                role_code VARCHAR(64) PRIMARY KEY,
                display_name VARCHAR(64) NOT NULL,
                enabled TINYINT(1) NOT NULL DEFAULT 1,
                sort_order INT NOT NULL DEFAULT 0
            );
            CREATE TABLE expert_role_binding (
                expert_key VARCHAR(64) PRIMARY KEY,
                role_code VARCHAR(64) NOT NULL
            );
            CREATE TABLE meeting_calendar_event (
                id BIGINT PRIMARY KEY,
                expert_contact_id BIGINT NOT NULL,
                starts_at_utc DATETIME(3) NOT NULL,
                ends_at_utc DATETIME(3) NOT NULL,
                status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
            );
            CREATE TABLE expert_meeting_record (
                id VARCHAR(64) PRIMARY KEY,
                expert_key VARCHAR(64) NOT NULL
            );
            """.trimIndent()
        )
        ResourceDatabasePopulator(ClassPathResource("db/migration/V189__create_settlement_reconciliation.sql")).execute(ds)

        jdbc.jdbcOperations.execute(
            """
            INSERT INTO expert_role (role_code, display_name, enabled, sort_order) VALUES ('fyl', 'fyl', 1, 10);
            -- Bound to fyl:
            INSERT INTO expert_contact (id, orcid_id, expert_name, expert_email, archived_at) VALUES
                (1, '0000-0001-0000-0001', 'Dr. Alice', 'alice@uni.edu', NULL),
                (2, '0000-0001-0000-0002', 'Dr. Bob', 'bob@uni.edu', NULL),
                (3, '0000-0001-0000-0003', 'Dr. Carol', 'carol@uni.edu', NULL),
                (4, '0000-0001-0000-0004', 'Dr. Unbound', 'unbound@uni.edu', NULL);
            INSERT INTO expert_role_binding (expert_key, role_code) VALUES
                ('0000-0001-0000-0001', 'fyl'),
                ('0000-0001-0000-0002', 'fyl'),
                ('0000-0001-0000-0003', 'fyl');
            -- 2026-W51 is 2026-12-14 ~ 2026-12-20 (Beijing)
            INSERT INTO meeting_calendar_event (id, expert_contact_id, starts_at_utc, ends_at_utc, status) VALUES
                (101, 1, '2026-12-15 06:00:00.000', '2026-12-15 07:00:00.000', 'ACTIVE'),
                (102, 3, '2026-12-16 06:00:00.000', '2026-12-16 07:00:00.000', 'ACTIVE'),
                (103, 3, '2026-12-17 06:00:00.000', '2026-12-17 07:00:00.000', 'ACTIVE'),
                (104, 4, '2026-12-15 08:00:00.000', '2026-12-15 09:00:00.000', 'ACTIVE');
            INSERT INTO expert_meeting_record (id, expert_key) VALUES ('rec-1', '0000-0001-0000-0001');
            """.trimIndent()
        )

        repository = SettlementRepository(jdbc, ObjectMapper())
        materialCoverageService = Mockito.mock(MaterialCoverageService::class.java)
        roleBindingService = Mockito.mock(ExpertRoleBindingService::class.java)
        Mockito.`when`(roleBindingService.listEnabledRoles()).thenReturn(listOf(ExpertRoleOption("fyl", "fyl")))
        val txTemplate = TransactionTemplate(DataSourceTransactionManager(ds))
        service = SettlementService(repository, materialCoverageService, roleBindingService, txTemplate, fixedClock)
    }

    @Test
    fun `only bound experts included, no-meeting materials allowed, diff settlement and rollover work`() {
        // W51 materials:
        // Expert 1 (Alice, has meeting): PASSPORT only -> 300
        // Expert 2 (Bob, NO meeting): CV + DEGREE -> OTHER_ONLY 100
        // Expert 4 (Unbound): PASSPORT + CV -> must NOT appear
        Mockito.`when`(materialCoverageService.read("ANY")).thenReturn(
            MaterialCoverage(
                mapOf(
                    1L to setOf("PASSPORT"),
                    2L to setOf("CV", "DEGREE"),
                    4L to setOf("PASSPORT", "CV")
                ),
                "ANY"
            )
        )

        val w51 = service.getOrSyncStatement("fyl", "WEEKLY", "2026-W51", "admin")
        // Unbound expert 4 excluded from both meetings (event 104) and materials
        assertEquals(listOf(101L, 102L, 103L), w51.meetings.map { it.meetingCalendarEventId })
        assertTrue(w51.meetings.first { it.meetingCalendarEventId == 101L }.hasMeetingMinutes)
        assertEquals(listOf(1L, 2L), w51.materials.map { it.expertContactId })

        // Material commission must NOT be auto-selected by default
        assertEquals(0, w51.materialCount)
        assertEquals(0, w51.materialTotal)
        val aliceInitial = w51.materials.first { it.expertContactId == 1L }
        assertEquals("NONE", aliceInitial.confirmedTier)
        assertEquals(0, aliceInitial.payableAmount)

        val bob = w51.materials.first { it.expertContactId == 2L }
        assertFalse(bob.hasMeeting)
        assertEquals("NONE", bob.confirmedTier)
        assertEquals(0, bob.payableAmount)

        // Defer meeting 102 (rollover to next period), permanently exclude meeting 103 (no-show)
        service.updateMeetingItem(w51.id, 102L, UpdateSettlementMeetingRequest("DEFERRED", "顺延下周"), "admin")
        service.updateMeetingItem(w51.id, 103L, UpdateSettlementMeetingRequest("EXCLUDED", "专家爽约"), "admin")

        // Operator explicitly selects Alice as PASSPORT_ONLY (300)
        service.updateMaterialItem(
            w51.id,
            1L,
            UpdateSettlementMaterialRequest("PASSPORT_ONLY", included = true, note = "护照清晰"),
            "admin"
        )
        // Exclude Bob's material in W51 so it rolls over to W52, with a note
        val w51AfterEdit = service.updateMaterialItem(
            w51.id,
            2L,
            UpdateSettlementMaterialRequest("NONE", included = false, note = "下周再结"),
            "admin"
        )
        assertEquals(1, w51AfterEdit.meetingCount)
        assertEquals(100, w51AfterEdit.meetingTotal)
        assertEquals(1, w51AfterEdit.materialCount)
        assertEquals(300, w51AfterEdit.materialTotal)
        assertEquals(400, w51AfterEdit.grandTotal)

        // Confirm W51
        val w51Confirmed = service.confirmStatement(w51.id, "admin")
        assertEquals("CONFIRMED", w51Confirmed.status)

        // Editing confirmed statement must fail
        assertThrows(IllegalStateException::class.java) {
            service.updateMeetingItem(w51.id, 101L, UpdateSettlementMeetingRequest("EXCLUDED", null), "admin")
        }

        // Now in W52: Alice adds CV, starts unselected (NONE, payable=0), then operator selects FULL_SET (500) -> diff=200
        // Bob (excluded in W51) automatically rolls over to W52 with rolledOverFromPeriod=2026-W51, starts unselected (NONE)
        // Meeting 102 (DEFERRED in W51) automatically rolls over to W52; Meeting 103 (EXCLUDED) does NOT
        Mockito.`when`(materialCoverageService.read("ANY")).thenReturn(
            MaterialCoverage(
                mapOf(
                    1L to setOf("PASSPORT", "CV"),
                    2L to setOf("CV", "DEGREE")
                ),
                "ANY"
            )
        )

        val w52Initial = service.getOrSyncStatement("fyl", "WEEKLY", "2026-W52", "admin")
        assertEquals(listOf(102L), w52Initial.meetings.map { it.meetingCalendarEventId })
        assertEquals("2026-W51", w52Initial.meetings.single().rolledOverFromPeriod)
        assertEquals(100, w52Initial.meetingTotal)
        assertEquals(0, w52Initial.materialTotal)

        // Operator selects tiers in W52
        service.updateMaterialItem(w52Initial.id, 1L, UpdateSettlementMaterialRequest("FULL_SET", true, null), "admin")
        val w52 = service.updateMaterialItem(w52Initial.id, 2L, UpdateSettlementMaterialRequest("OTHER_ONLY", true, null), "admin")

        val aliceW52 = w52.materials.first { it.expertContactId == 1L }
        assertEquals("FULL_SET", aliceW52.confirmedTier)
        assertEquals(300, aliceW52.previouslySettledAmount)
        assertEquals(200, aliceW52.payableAmount)
        assertNull(aliceW52.rolledOverFromPeriod)

        val bobW52 = w52.materials.first { it.expertContactId == 2L }
        assertEquals("2026-W51", bobW52.rolledOverFromPeriod)
        assertEquals(0, bobW52.previouslySettledAmount)
        assertEquals(100, bobW52.payableAmount)
        assertTrue(bobW52.included)

        assertEquals(100 + 200 + 100, w52.grandTotal)
        assertEquals(2, w52.rolloverCount)

        // Confirm W52 and mark paid
        service.confirmStatement(w52.id, "admin")
        val w52Paid = service.markPaid(w52.id, "admin")
        assertEquals("PAID", w52Paid.status)
        assertThrows(IllegalStateException::class.java) { service.reopenStatement(w52.id) }

        // In W53: Alice is already fully settled at 500 -> should not appear in W53 materials
        val w53 = service.getOrSyncStatement("fyl", "WEEKLY", "2026-W53", "admin")
        assertTrue(w53.materials.none { it.expertContactId == 1L })
        // Bob only got 100 so far (< 500), so Bob still appears in W53 with previouslySettled=100, payable=0
        val bobW53 = w53.materials.single { it.expertContactId == 2L }
        assertEquals(100, bobW53.previouslySettledAmount)
        assertEquals(0, bobW53.payableAmount)

        // Export Excel from W52 and verify 3 sheets and totals
        val xlsxBytes = excelExporter.export(w52Paid, Instant.parse("2026-12-28T02:00:00Z"))
        XSSFWorkbook(ByteArrayInputStream(xlsxBytes)).use { wb ->
            assertEquals(3, wb.numberOfSheets)
            assertEquals("结算汇总", wb.getSheetName(0))
            assertEquals("会议费明细", wb.getSheetName(1))
            assertEquals("材料提成明细", wb.getSheetName(2))

            val summary = wb.getSheetAt(0)
            // Row 10 is 应付总额 (元)
            assertEquals("应付总额 (元)", summary.getRow(10).getCell(0).stringCellValue)
            assertEquals(400.0, summary.getRow(10).getCell(1).numericCellValue)

            val meetingsSheet = wb.getSheetAt(1)
            assertEquals("Dr. Carol", meetingsSheet.getRow(1).getCell(1).stringCellValue)
            assertEquals("2026-W51", meetingsSheet.getRow(1).getCell(5).stringCellValue)
            assertEquals(100.0, meetingsSheet.getRow(1).getCell(8).numericCellValue)

            val materialsSheet = wb.getSheetAt(2)
            assertEquals("Dr. Alice", materialsSheet.getRow(1).getCell(1).stringCellValue)
            assertEquals(200.0, materialsSheet.getRow(1).getCell(11).numericCellValue)
        }
    }

    @Test
    fun `reopen allows editing confirmed statement again`() {
        Mockito.`when`(materialCoverageService.read("ANY")).thenReturn(MaterialCoverage(emptyMap(), "ANY"))
        val stmt = service.getOrSyncStatement("fyl", "MONTHLY", "2026-12", "admin")
        assertEquals(300, stmt.meetingTotal)

        service.confirmStatement(stmt.id, "admin")
        val reopened = service.reopenStatement(stmt.id)
        assertEquals("DRAFT", reopened.status)

        val updated = service.updateMeetingItem(stmt.id, 101L, UpdateSettlementMeetingRequest("EXCLUDED", "测试"), "admin")
        assertEquals(200, updated.meetingTotal)
    }
}
