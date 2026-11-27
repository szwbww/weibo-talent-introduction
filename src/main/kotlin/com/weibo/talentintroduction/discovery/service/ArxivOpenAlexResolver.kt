package com.weibo.talentintroduction.discovery.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.config.OpenAlexBudgetDeferredException
import com.weibo.talentintroduction.discovery.domain.INSTITUTION_SOURCE_OPENALEX
import com.weibo.talentintroduction.discovery.domain.PaperAuthor
import com.weibo.talentintroduction.discovery.domain.PaperMetadata
import com.weibo.talentintroduction.discovery.domain.ResolvedWorkAuthor
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpStatusCodeException
import java.time.Clock
import java.time.Instant

/**
 * Deterministic arXiv DOI (`10.48550/arXiv.<id>`) -> OpenAlex -> unique ORCID & institution resolver.
 * Strict full-name and unique-author anti-misbinding guards ensure initials or ambiguous names are never bound.
 */
@Service
class ArxivOpenAlexResolver(
    private val openAlexProvider: ObjectProvider<OpenAlexDataSource>,
    private val rules: DiscoveryVerificationRules,
    private val clock: Clock = Clock.systemUTC()
) {
    private val mapper = jacksonObjectMapper()

    sealed class ArxivResolutionOutcome {
        data class Resolved(val author: ResolvedWorkAuthor) : ArxivResolutionOutcome()
        data class NotResolved(val reason: String) : ArxivResolutionOutcome()
        data class Retryable(val reason: String, val retryAt: Instant) : ArxivResolutionOutcome()
    }

    private fun isSubstantiveFullName(given: String?, family: String?): Boolean {
        val givenTokens = rules.normalizeName(given.orEmpty()).split(' ').filter { it.isNotEmpty() }
        val familyTokens = rules.normalizeName(family.orEmpty()).split(' ').filter { it.isNotEmpty() }
        return givenTokens.any { it.length >= 2 } && familyTokens.any { it.length >= 2 }
    }

    /** Enrich new arXiv paper authors fail-open when OpenAlex uniquely identifies both sides by full name. */
    fun enrichPaperAuthors(paper: PaperMetadata): List<PaperAuthor> {
        val canonicalDoi = canonicalArxivDoi(paper.doi) ?: return paper.authors
        val work = runCatching { openAlexProvider.getIfAvailable()?.fetchWorkByDoi(canonicalDoi) }
            .getOrNull() ?: return paper.authors
        return paper.authors.map { author ->
            if (!isSubstantiveFullName(author.givenNames, author.familyNames)) return@map author
            val authorFullName = "${author.givenNames} ${author.familyNames}"
            val localMatches = paper.authors.count {
                isSubstantiveFullName(it.givenNames, it.familyNames) &&
                    rules.sameName("${it.givenNames} ${it.familyNames}", authorFullName, ruleVersion = 4)
            }
            if (localMatches != 1) return@map author
            val matchedOa = work.authors.filter {
                isSubstantiveFullName(it.givenNames, it.familyNames) &&
                    rules.sameName("${it.givenNames} ${it.familyNames}", authorFullName, ruleVersion = 4)
            }.singleOrNull() ?: return@map author
            val validOrcid = normalizeOrcid(matchedOa.orcidId)?.takeIf { orcid ->
                work.authors.count { normalizeOrcid(it.orcidId) == orcid } == 1
            }
            val existingOrcid = normalizeOrcid(author.orcidId)
            if (existingOrcid != null && validOrcid != null && existingOrcid != validOrcid) return@map author
            if (author.openAlexAuthorId != null && matchedOa.openAlexAuthorId != null &&
                author.openAlexAuthorId != matchedOa.openAlexAuthorId) return@map author
            val copyInstitution = author.institutionName.isNullOrBlank() &&
                matchedOa.institutionSource == INSTITUTION_SOURCE_OPENALEX &&
                !matchedOa.institutionName.isNullOrBlank()
            author.copy(
                orcidId = author.orcidId ?: validOrcid,
                openAlexAuthorId = author.openAlexAuthorId ?: matchedOa.openAlexAuthorId,
                institutionName = if (copyInstitution) matchedOa.institutionName else author.institutionName,
                institutionCountry = if (copyInstitution) matchedOa.institutionCountry else author.institutionCountry,
                institutionType = if (copyInstitution) matchedOa.institutionType else author.institutionType,
                institutionSource = if (copyInstitution) matchedOa.institutionSource else author.institutionSource
            )
        }
    }

    /** Resolve ORCID deterministically for historical/recheck verification items backed by an arXiv DOI. */
    fun resolveForVerification(snapshot: VerificationSnapshot): ArxivResolutionOutcome {
        if (!snapshot.identityValid) return ArxivResolutionOutcome.NotResolved("IDENTITY_INVALID")
        if (snapshot.boundOrcid != null) return ArxivResolutionOutcome.NotResolved("ALREADY_BOUND")
        val canonicalDoi = extractArxivDoiFromExternalIds(snapshot.profile.externalIds, mapper)
            ?: return ArxivResolutionOutcome.NotResolved("NOT_ARXIV_DOI")
        if (!isSubstantiveFullName(snapshot.profile.givenNames, snapshot.profile.familyNames)) {
            return ArxivResolutionOutcome.NotResolved("NAME_TOO_SHORT")
        }
        val openAlex = openAlexProvider.getIfAvailable()
            ?: return ArxivResolutionOutcome.NotResolved("OPENALEX_UNAVAILABLE")
        val lookup = try {
            openAlex.fetchWorkByDoiWithHash(canonicalDoi)
        } catch (e: OpenAlexBudgetDeferredException) {
            return ArxivResolutionOutcome.Retryable(
                "OPENALEX_BUDGET_DEFERRED",
                e.retryAt ?: clock.instant().plusSeconds(60)
            )
        } catch (e: HttpStatusCodeException) {
            val code = e.statusCode.value()
            return if (code == 429 || code == 503) {
                ArxivResolutionOutcome.Retryable("RATE_LIMITED", clock.instant().plusSeconds(60))
            } else {
                ArxivResolutionOutcome.NotResolved("OPENALEX_HTTP_$code")
            }
        } catch (_: Exception) {
            return ArxivResolutionOutcome.NotResolved("OPENALEX_ERROR")
        } ?: return ArxivResolutionOutcome.NotResolved("WORK_NOT_FOUND")

        val matched = run {
            val candidates = lookup.paper.authors.filter {
                isSubstantiveFullName(it.givenNames, it.familyNames) &&
                    rules.sameName("${it.givenNames} ${it.familyNames}", snapshot.fullName, ruleVersion = 4)
            }
            when {
                candidates.isEmpty() -> return ArxivResolutionOutcome.NotResolved("AUTHOR_NOT_FOUND")
                candidates.size > 1 -> return ArxivResolutionOutcome.NotResolved("AUTHOR_AMBIGUOUS")
                else -> candidates.single()
            }
        }

        val validOrcid = normalizeOrcid(matched.orcidId)
            ?: return ArxivResolutionOutcome.NotResolved("NO_ORCID")
        if (lookup.paper.authors.count { normalizeOrcid(it.orcidId) == validOrcid } != 1) {
            return ArxivResolutionOutcome.NotResolved("ORCID_DUPLICATED_IN_WORK")
        }

        val realProfileOrcid = normalizeOrcid(snapshot.profile.orcidId)
        if (realProfileOrcid != null && realProfileOrcid != validOrcid) {
            return ArxivResolutionOutcome.NotResolved("AUTHOR_ID_CONFLICT")
        }
        val externalNode = snapshot.profile.externalIds?.let {
            runCatching { mapper.readTree(it) }.getOrNull()
        }
        val externalOrcidText = externalNode?.path("orcid")?.takeIf { !it.isMissingNode && !it.isNull && it.isTextual }
            ?.asText()?.trim()?.takeIf { it.isNotEmpty() }
        if (externalOrcidText != null && normalizeOrcid(externalOrcidText) != validOrcid) {
            return ArxivResolutionOutcome.NotResolved("AUTHOR_ID_CONFLICT")
        }
        val externalOpenAlexAuthor = externalNode?.path("openAlexAuthorId")
            ?.takeIf { !it.isMissingNode && !it.isNull && it.isTextual }
            ?.asText()?.trim()?.takeIf { it.isNotEmpty() }
        if (externalOpenAlexAuthor != null && matched.openAlexAuthorId != null &&
            externalOpenAlexAuthor != matched.openAlexAuthorId) {
            return ArxivResolutionOutcome.NotResolved("AUTHOR_ID_CONFLICT")
        }

        return ArxivResolutionOutcome.Resolved(
            ResolvedWorkAuthor(
                identityHash = snapshot.identityHash,
                factFingerprint = snapshot.factFingerprint,
                arxivDoi = canonicalDoi,
                orcid = validOrcid,
                openAlexAuthorId = matched.openAlexAuthorId,
                institution = matched.institutionName,
                country = matched.institutionCountry,
                responseSha256 = lookup.responseSha256,
                fetchedAt = clock.instant()
            )
        )
    }

    companion object {
        private val ARXIV_DOI_PATTERN = Regex(
            "^(?:https?://doi\\.org/)?(?:10\\.48550/)?arxiv[:.](\\d{4}\\.\\d{4,5})(?:v\\d+)?$",
            RegexOption.IGNORE_CASE
        )

        fun canonicalArxivDoi(rawDoi: String?): String? {
            val trimmed = rawDoi?.trim() ?: return null
            val match = ARXIV_DOI_PATTERN.matchEntire(trimmed) ?: return null
            return "10.48550/arXiv.${match.groupValues[1]}"
        }

        fun extractArxivDoiFromExternalIds(externalIds: String?, mapper: ObjectMapper): String? {
            if (externalIds.isNullOrBlank()) return null
            val node = runCatching { mapper.readTree(externalIds) }.getOrNull() ?: return null
            val doiNode = node.path("doi")
            if (doiNode.isMissingNode || doiNode.isNull || !doiNode.isTextual) return null
            return canonicalArxivDoi(doiNode.asText(null))
        }
    }
}
