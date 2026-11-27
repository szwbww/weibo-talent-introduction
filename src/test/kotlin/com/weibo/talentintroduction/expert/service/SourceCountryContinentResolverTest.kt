package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.expert.domain.InitialInvitedSerialBackfillCatalog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SourceCountryContinentResolverTest {
    private val resolver = SourceCountryContinentResolver(null)

    @Test
    fun `resolves Chinese and English countries across all six continents`() {
        val cases = listOf(
            "中国" to 'A',
            "中国香港" to 'A',
            "以色列" to 'A',
            "印度尼西亚" to 'A',
            "Saudi Arabia" to 'A',
            "英国" to 'E',
            "西班牙" to 'E',
            "Germany" to 'E',
            "意大利（最近任职地）" to 'E',
            "美国" to 'N',
            "Canada" to 'N',
            "巴西" to 'S',
            "Brazil" to 'S',
            "尼日利亚" to 'F',
            "South Africa" to 'F',
            "澳大利亚" to 'O',
            "Australia" to 'O',
            "新西兰" to 'O'
        )
        cases.forEach { (country, expectedPrefix) ->
            assertEquals(
                ContinentResolution.Resolved(expectedPrefix),
                resolver.resolve(country),
                "sourceCountry=$country"
            )
        }
    }

    @Test
    fun `handles transcontinental Turkey explicitly and rejects bare Turkey as ambiguous`() {
        assertEquals(ContinentResolution.Resolved('A'), resolver.resolve("土耳其（伊斯坦布尔亚洲侧）"))
        assertEquals(ContinentResolution.Resolved('E'), resolver.resolve("土耳其（伊斯坦布尔欧洲侧）"))
        assertEquals(ContinentResolution.Resolved('E'), resolver.resolve("Turkey (European side)"))
        assertTrue(resolver.resolve("土耳其") is ContinentResolution.Ambiguous)
        assertTrue(resolver.resolve("Turkey") is ContinentResolution.Ambiguous)
        assertTrue(resolver.resolve("TR") is ContinentResolution.Ambiguous)
    }

    @Test
    fun `returns Missing on blank or unrecognized source country`() {
        assertTrue(resolver.resolve(null) is ContinentResolution.Missing)
        assertTrue(resolver.resolve("   ") is ContinentResolution.Missing)
        assertTrue(resolver.resolve("火星基地") is ContinentResolution.Missing)
    }

    @Test
    fun `resolves every source country in the 44 historical invited experts catalog`() {
        InitialInvitedSerialBackfillCatalog.ENTRIES.forEach { entry ->
            assertEquals(
                ContinentResolution.Resolved(entry.continentPrefix),
                resolver.resolve(entry.sourceCountry),
                "Failed to resolve ${entry.serialCode} (${entry.sourceCountry})"
            )
        }
    }
}
