package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.audit.domain.OperatorActionLog
import com.weibo.talentintroduction.audit.domain.OperatorActionType
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.namedparam.SqlParameterSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.LocalDateTime

class ExpertSerialNumberServiceTest {
    private val jdbc = Mockito.mock(NamedParameterJdbcTemplate::class.java)
    private val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
    private val auditService = Mockito.mock(OperatorActionLogService::class.java)
    private val tx = TransactionTemplate(Mockito.mock(PlatformTransactionManager::class.java))
    private val service = ExpertSerialNumberService(jdbc, tx, contactRepo, auditService)

    private fun invitedContact(orcidId: String = "0000-0001", level: String = "APPLICATION", opStatus: String = "INVITED") =
        ExpertContact(
            id = 10L,
            campaignId = 1L,
            orcidId = orcidId,
            expertEmail = "expert@example.com",
            expertName = "Dr. Expert",
            currentIndexLevel = level,
            operatorStatus = opStatus
        )

    @Test
    fun `rejects non-eligible experts on initial manual serial creation`() {
        Mockito.`when`(contactRepo.findByOrcidIdIn(listOf("0000-0001"))).thenReturn(
            listOf(invitedContact(level = "CANDIDATE", opStatus = "INVITED"))
        )
        stubSerialStore(serialRows = mutableMapOf())

        val ex = assertThrows(SerialInvalidRequestException::class.java) {
            service.saveManualSerial("0000-0001", "A2050", "admin")
        }
        assertTrue(ex.message!!.contains("有效 · 已邀约"))
    }

    @Test
    fun `rejects invalid filename characters and whitespace in manual serial code`() {
        listOf("A/2000", "A\\2000", "A:2000", "A 2000", "..", "A2000.", "A".repeat(33)).forEach { bad ->
            assertThrows(SerialInvalidRequestException::class.java, {
                service.saveManualSerial("0000-0001", bad, "admin")
            }, "Expected failure for '$bad'")
        }
    }

    @Test
    fun `saves manual serial, rejects duplicate serial code, and audits edit`() {
        val store = linkedMapOf<String, String>()
        Mockito.`when`(contactRepo.findByOrcidIdIn(listOf("0000-0001"))).thenReturn(listOf(invitedContact("0000-0001")))
        Mockito.`when`(contactRepo.findByOrcidIdIn(listOf("0000-0002"))).thenReturn(listOf(invitedContact("0000-0002")))
        stubSerialStore(serialRows = store)

        val saved = service.saveManualSerial("0000-0001", " a2099 ", "admin")
        assertEquals("A2099", saved.serialCode)
        assertEquals("A", saved.continentPrefix)
        assertEquals(2099, saved.seqNum)
        assertEquals("A2099", store["0000-0001"])

        val conflict = assertThrows(SerialConflictException::class.java) {
            service.saveManualSerial("0000-0002", "A2099", "admin")
        }
        assertTrue(conflict.message!!.contains("A2099"))

        val cleared = service.saveManualSerial("0000-0001", "", "admin")
        assertTrue(cleared.cleared)
        assertNull(cleared.serialCode)
        assertTrue("0000-0001" !in store)
        assertEquals(2, Mockito.mockingDetails(auditService).invocations.count { it.method.name == "record" })
    }

    @Test
    fun `auto allocation skips manually claimed serial codes and advances sequence`() {
        val store = linkedMapOf("0000-0099" to "A2012", "0000-0100" to "A2013")
        val seqs = linkedMapOf("A" to 2012)
        stubSerialStore(serialRows = store, sequences = seqs)

        val allocated = service.allocateAutoSerialInTx("email-New@Example.com", 'A', "admin")
        assertEquals("A2014", allocated)
        assertEquals("A2014", store["EMAIL-new@example.com"])
        assertEquals(2015, seqs["A"])
    }

    @Suppress("UNCHECKED_CAST")
    private fun stubSerialStore(
        serialRows: MutableMap<String, String>,
        sequences: MutableMap<String, Int> = mutableMapOf("A" to 2000)
    ) {
        Mockito.doAnswer { invocation ->
            val sql = invocation.arguments[0] as String
            val params = invocation.arguments[1] as MapSqlParameterSource
            val mapper = invocation.arguments[2] as RowMapper<Any?>
            val rs = Mockito.mock(ResultSet::class.java)
            when {
                sql.contains("FROM expert_serial_number") && sql.contains("WHERE expert_key = :expertKey") -> {
                    val key = params.getValue("expertKey") as String
                    val code = serialRows[key] ?: return@doAnswer emptyList<Any?>()
                    val parsed = ExpertSerialNumberService.parseContinentAndSeq(code)
                    Mockito.`when`(rs.getString("expert_key")).thenReturn(key)
                    Mockito.`when`(rs.getString("serial_code")).thenReturn(code)
                    Mockito.`when`(rs.getString("continent_prefix")).thenReturn(parsed?.first?.toString())
                    Mockito.`when`(rs.getObject("seq_num")).thenReturn(parsed?.second)
                    Mockito.`when`(rs.getString("assign_source")).thenReturn("MANUAL")
                    Mockito.`when`(rs.getString("updated_by")).thenReturn("admin")
                    Mockito.`when`(rs.getTimestamp("updated_at")).thenReturn(Timestamp.valueOf(LocalDateTime.now()))
                    listOf(mapper.mapRow(rs, 0))
                }
                sql.contains("FROM expert_serial_number") && sql.contains("WHERE serial_code = :serialCode") -> {
                    val code = params.getValue("serialCode") as String
                    val holder = serialRows.entries.firstOrNull { it.value == code }?.key
                        ?: return@doAnswer emptyList<Any?>()
                    Mockito.`when`(rs.getString("expert_key")).thenReturn(holder)
                    listOf(mapper.mapRow(rs, 0))
                }
                sql.contains("FROM expert_serial_sequence") -> {
                    val prefix = params.getValue("prefix") as String
                    val next = sequences[prefix] ?: return@doAnswer emptyList<Any?>()
                    Mockito.`when`(rs.getInt("next_seq")).thenReturn(next)
                    listOf(mapper.mapRow(rs, 0))
                }
                else -> emptyList<Any?>()
            }
        }.`when`(jdbc).query(
            Mockito.anyString(),
            Mockito.any(SqlParameterSource::class.java),
            Mockito.any<RowMapper<Any?>>()
        )

        Mockito.doAnswer { invocation ->
            val sql = invocation.arguments[0] as String
            val params = invocation.arguments[1] as MapSqlParameterSource
            if (sql.contains("COUNT(*) FROM expert_serial_number WHERE serial_code = :serialCode")) {
                val code = params.getValue("serialCode") as String
                if (serialRows.values.contains(code)) 1L else 0L
            } else {
                0L
            }
        }.`when`(jdbc).queryForObject(
            Mockito.anyString(),
            Mockito.any(SqlParameterSource::class.java),
            Mockito.eq(Long::class.java)
        )

        Mockito.doAnswer { invocation ->
            val sql = invocation.arguments[0] as String
            val params = invocation.arguments[1] as MapSqlParameterSource
            when {
                sql.startsWith("INSERT INTO expert_serial_number") || sql.startsWith("UPDATE expert_serial_number") -> {
                    serialRows[params.getValue("expertKey") as String] = params.getValue("serialCode") as String
                    1
                }
                sql.startsWith("DELETE FROM expert_serial_number") -> {
                    serialRows.remove(params.getValue("expertKey") as String)
                    1
                }
                sql.startsWith("UPDATE expert_serial_sequence") -> {
                    sequences[params.getValue("prefix") as String] = params.getValue("nextSeq") as Int
                    1
                }
                else -> 1
            }
        }.`when`(jdbc).update(Mockito.anyString(), Mockito.any(SqlParameterSource::class.java))
    }
}
