package com.weibo.talentintroduction.discovery.service

import com.weibo.talentintroduction.config.DeferredReason
import com.weibo.talentintroduction.config.OpenAlexBudgetDeferredException
import com.weibo.talentintroduction.discovery.domain.INSTITUTION_SOURCE_OPENALEX
import com.weibo.talentintroduction.discovery.domain.PaperAuthor
import com.weibo.talentintroduction.discovery.domain.PaperMetadata
import com.weibo.talentintroduction.expert.domain.IdentityVerification
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import java.time.Instant

class ArxivOpenAlexResolverTest {
    private val rules = DiscoveryVerificationRules(ruleClock)

    private fun resolver(openAlex: OpenAlexDataSource? = null): ArxivOpenAlexResolver {
        val factory = DefaultListableBeanFactory()
        if (openAlex != null) factory.registerSingleton("openAlexDataSource", openAlex)
        return ArxivOpenAlexResolver(factory.getBeanProvider(OpenAlexDataSource::class.java), rules, ruleClock)
    }

    @Test
    fun `canonicalArxivDoi normalizes supported formats and rejects non-arxiv DOIs`() {
        assertEquals("10.48550/arXiv.2611.09522", ArxivOpenAlexResolver.canonicalArxivDoi("arXiv:2611.09522v1"))
        assertEquals("10.48550/arXiv.2610.05726", ArxivOpenAlexResolver.canonicalArxivDoi("arXiv:2610.05726"))
        assertEquals("10.48550/arXiv.2611.09522", ArxivOpenAlexResolver.canonicalArxivDoi("10.48550/arXiv.2611.09522"))
        assertEquals("10.48550/arXiv.2611.09522", ArxivOpenAlexResolver.canonicalArxivDoi("https://doi.org/10.48550/arXiv.2611.09522"))
        assertNull(ArxivOpenAlexResolver.canonicalArxivDoi("10.1038/s41586-026-00001-1"))
        assertNull(ArxivOpenAlexResolver.canonicalArxivDoi("  "))
        assertNull(ArxivOpenAlexResolver.canonicalArxivDoi(null))
    }

    @Test
    fun `enrichPaperAuthors enriches sole full-name match and stays conservative on ambiguity or failure`() {
        val oa = Mockito.mock(OpenAlexDataSource::class.java)
        val ada = PaperAuthor(
            givenNames = "Ada", familyNames = "Lee", orcidId = "https://orcid.org/0000-0002-1825-0097",
            affiliation = null, openAlexAuthorId = "https://openalex.org/A5001", institutionName = "Example University",
            institutionCountry = "GB", institutionType = "education", institutionSource = INSTITUTION_SOURCE_OPENALEX
        )
        val dupOrcid1 = PaperAuthor("Grace", "Hopper", "0000-0001-5000-0007", null)
        val dupOrcid2 = PaperAuthor("Linus", "Torvalds", "0000-0001-5000-0007", null)
        val ambig1 = PaperAuthor("Wei", "Zhang", "0000-0002-1694-233X", null)
        val ambig2 = PaperAuthor("Wei", "Zhang", "0000-0003-1111-2222", null)
        val initialOnly = PaperAuthor("John", "Smith", "0000-0002-9999-0001", null)
        val oaPaper = PaperMetadata(
            pmcId = null, pmid = null, doi = "10.48550/arXiv.2611.09522", title = "Sample",
            pubYear = 2026, journal = null,
            authors = listOf(ada, dupOrcid1, dupOrcid2, ambig1, ambig2, initialOnly), source = "OPENALEX"
        )
        Mockito.`when`(oa.fetchWorkByDoi("10.48550/arXiv.2611.09522")).thenReturn(oaPaper)

        val localPaper = PaperMetadata(
            pmcId = null, pmid = null, doi = "arXiv:2611.09522v1", title = "Sample",
            pubYear = 2026, journal = null, source = "ARXIV",
            authors = listOf(
                PaperAuthor("Ada", "Lee", null, null),
                PaperAuthor("Grace", "Hopper", null, null),
                PaperAuthor("Wei", "Zhang", null, null),
                PaperAuthor("J.", "Smith", null, null)
            )
        )
        val enriched = resolver(oa).enrichPaperAuthors(localPaper)
        assertEquals("0000-0002-1825-0097", enriched[0].orcidId)
        assertEquals("https://openalex.org/A5001", enriched[0].openAlexAuthorId)
        assertEquals("Example University", enriched[0].institutionName)
        assertEquals("GB", enriched[0].institutionCountry)
        assertEquals(INSTITUTION_SOURCE_OPENALEX, enriched[0].institutionSource)
        // Duplicated ORCID in OpenAlex work is dropped, not misbound.
        assertNull(enriched[1].orcidId)
        // Ambiguous co-authors on OpenAlex side remain untouched.
        assertNull(enriched[2].orcidId)
        assertNull(enriched[2].openAlexAuthorId)
        // Initial-only local author never binds.
        assertNull(enriched[3].orcidId)

        // OpenAlex exception stays fail-open and leaves original authors intact.
        Mockito.`when`(oa.fetchWorkByDoi("10.48550/arXiv.9999.00001")).thenThrow(RuntimeException("timeout"))
        val failing = localPaper.copy(doi = "arXiv:9999.00001", authors = listOf(PaperAuthor("Ada", "Lee", null, null)))
        assertEquals(failing.authors, resolver(oa).enrichPaperAuthors(failing))
    }

    @Test
    fun `resolveForVerification resolves valid arXiv profile and enforces anti-misbinding and retryable bounds`() {
        val oa = Mockito.mock(OpenAlexDataSource::class.java)
        val r = resolver(oa)
        val base = ruleSnapshot().profile.copy(
            orcidId = "EMAIL-ada-2611",
            dataSource = "ARXIV",
            externalIds = """{"doi":"arXiv:2611.09522v1"}""",
            identityVerification = com.weibo.talentintroduction.expert.domain.DiscoveryIdentity.verified(
                "ada@example.invalid", "Ada", "Lee", "SOURCE_SHA256:" + "a".repeat(64), null, null
            )
        )
        val snap = ruleSnapshot().copy(profile = base)
        val sha = "f".repeat(64)
        val oaPaper = PaperMetadata(
            pmcId = null, pmid = null, doi = "10.48550/arXiv.2611.09522", title = "Sample",
            pubYear = 2026, journal = null, source = "OPENALEX",
            authors = listOf(
                PaperAuthor(
                    "Ada", "Lee", "https://orcid.org/0000-0002-1825-0097", null,
                    openAlexAuthorId = "https://openalex.org/A5001",
                    institutionName = "Example University", institutionCountry = "GB",
                    institutionSource = INSTITUTION_SOURCE_OPENALEX
                )
            )
        )
        Mockito.`when`(oa.fetchWorkByDoiWithHash("10.48550/arXiv.2611.09522"))
            .thenReturn(OpenAlexWorkLookup(oaPaper, sha))

        val ok = r.resolveForVerification(snap)
        assertTrue(ok is ArxivOpenAlexResolver.ArxivResolutionOutcome.Resolved)
        val resolved = (ok as ArxivOpenAlexResolver.ArxivResolutionOutcome.Resolved).author
        assertEquals("10.48550/arXiv.2611.09522", resolved.arxivDoi)
        assertEquals("0000-0002-1825-0097", resolved.orcid)
        assertEquals(sha, resolved.responseSha256)
        assertEquals("Example University", resolved.institution)
        assertEquals("GB", resolved.country)

        // Initial-only name rejected before HTTP.
        val initial = r.resolveForVerification(snap.copy(profile = base.copy(
            givenNames = "A.", familyNames = "Lee",
            identityVerification = com.weibo.talentintroduction.expert.domain.DiscoveryIdentity.verified(
                "ada@example.invalid", "A.", "Lee", "SOURCE_SHA256:" + "a".repeat(64), null, null
            )
        )))
        assertEquals(ArxivOpenAlexResolver.ArxivResolutionOutcome.NotResolved("NAME_TOO_SHORT"), initial)

        // Conflicting externalIds.orcid rejected.
        val conflictOrcid = r.resolveForVerification(snap.copy(profile = base.copy(
            externalIds = """{"doi":"arXiv:2611.09522v1","orcid":"0000-0001-5000-0007"}"""
        )))
        assertEquals(ArxivOpenAlexResolver.ArxivResolutionOutcome.NotResolved("AUTHOR_ID_CONFLICT"), conflictOrcid)

        // Ambiguous OpenAlex co-authors rejected.
        Mockito.`when`(oa.fetchWorkByDoiWithHash("10.48550/arXiv.2611.09522"))
            .thenReturn(OpenAlexWorkLookup(oaPaper.copy(authors = listOf(oaPaper.authors.first(), oaPaper.authors.first())), sha))
        assertEquals(ArxivOpenAlexResolver.ArxivResolutionOutcome.NotResolved("AUTHOR_AMBIGUOUS"), r.resolveForVerification(snap))

        // OpenAlex author without valid ORCID rejected.
        Mockito.`when`(oa.fetchWorkByDoiWithHash("10.48550/arXiv.2611.09522"))
            .thenReturn(OpenAlexWorkLookup(oaPaper.copy(authors = listOf(oaPaper.authors.first().copy(orcidId = null))), sha))
        assertEquals(ArxivOpenAlexResolver.ArxivResolutionOutcome.NotResolved("NO_ORCID"), r.resolveForVerification(snap))

        // HTTP 429 and OpenAlexBudgetDeferredException map to Retryable.
        Mockito.doThrow(HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests",
            org.springframework.http.HttpHeaders.EMPTY, ByteArray(0), null))
            .`when`(oa).fetchWorkByDoiWithHash("10.48550/arXiv.2611.09522")
        assertTrue(r.resolveForVerification(snap) is ArxivOpenAlexResolver.ArxivResolutionOutcome.Retryable)

        val retryAt = Instant.parse("2026-11-27T09:00:00Z")
        Mockito.doThrow(OpenAlexBudgetDeferredException(DeferredReason.RATE_LIMIT, retryAt))
            .`when`(oa).fetchWorkByDoiWithHash("10.48550/arXiv.2611.09522")
        val deferred = r.resolveForVerification(snap)
        assertEquals(ArxivOpenAlexResolver.ArxivResolutionOutcome.Retryable("OPENALEX_BUDGET_DEFERRED", retryAt), deferred)
    }
}
