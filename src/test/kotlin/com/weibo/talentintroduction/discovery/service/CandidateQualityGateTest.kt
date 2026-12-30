package com.weibo.talentintroduction.discovery.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.repository.ExpertEmailAliasRepository
import com.weibo.talentintroduction.config.AcademicFilterProperties
import com.weibo.talentintroduction.config.CandidateFilterProperties
import com.weibo.talentintroduction.config.CandidateQualityGateProperties
import com.weibo.talentintroduction.config.ExpertClassificationProperties
import com.weibo.talentintroduction.discovery.domain.AdmissionReasonCodes
import com.weibo.talentintroduction.discovery.domain.AssertionSource
import com.weibo.talentintroduction.discovery.domain.DiscoveryAdmissionStatus
import com.weibo.talentintroduction.discovery.domain.TemporalScope
import com.weibo.talentintroduction.discovery.domain.VerificationEvidence
import com.weibo.talentintroduction.discovery.domain.VerificationItem
import com.weibo.talentintroduction.discovery.domain.VerificationMode
import com.weibo.talentintroduction.discovery.domain.VerificationOutcome
import com.weibo.talentintroduction.discovery.domain.VerificationProjection
import com.weibo.talentintroduction.discovery.domain.VerificationQualification
import com.weibo.talentintroduction.discovery.domain.VerificationRoute
import com.weibo.talentintroduction.discovery.domain.VerificationState
import com.weibo.talentintroduction.discovery.repository.DiscoveryVerificationRepository
import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.weibo.talentintroduction.expert.domain.EmailValidationResult
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.service.CandidateEligibilityService
import com.weibo.talentintroduction.expert.service.EligibilityFilterService
import com.weibo.talentintroduction.expert.service.EmailValidationService
import com.weibo.talentintroduction.expert.service.ExpertClassificationService
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertRevalidationService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.expert.service.ScrollExpertsMockHelper
import com.weibo.talentintroduction.task.service.TaskProgressStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class CandidateQualityGateTest {

    private val clock = Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC)
    private val mapper = jacksonObjectMapper().findAndRegisterModules()
    private val gateProps = CandidateQualityGateProperties(
        enabled = true,
        minRecentYears = 5,
        minHIndexForUnverified = 10,
        minCitationsForUnverified = 200
    )
    private val filterService = mock(EligibilityFilterService::class.java).also {
        `when`(it.getCandidateFilter()).thenReturn(
            CandidateFilterProperties(requireDoctoralDegree = true, requireValidEmail = false)
        )
        `when`(it.getAcademicFilter()).thenReturn(AcademicFilterProperties())
    }
    private val emailValidationService = mock(EmailValidationService::class.java).also {
        `when`(it.validate(org.mockito.ArgumentMatchers.anyString())).thenReturn(EmailValidationResult(2, true))
    }
    private val classifier = ExpertClassificationService(clock)
    private val eligibility = CandidateEligibilityService(filterService, emailValidationService, classifier, gateProps, clock)
    private val rules = DiscoveryVerificationRules(clock)
    private val repo = mock(DiscoveryVerificationRepository::class.java)
    private val verificationGate = DiscoveryVerificationAdmissionGate(repo, rules, classifier, gateProps, clock)
    private val basePolicy = DiscoveryAdmissionPolicy(eligibility, filterService, clock, null, gateProps)
    private val policy = DiscoveryAdmissionPolicy(eligibility, filterService, clock, verificationGate, gateProps)

    private fun discoveryProfile(
        docId: String = "DISC-1",
        email: String = "ada.lee@tu-munich.de",
        country: String? = "DE",
        institution: String? = "Technical University of Munich",
        researchFields: String? = "Machine Learning, Computer Vision",
        degree: String? = null,
        hIndex: Int? = 25,
        citationCount: Int? = 2000,
        lastPublicationYear: Int? = 2026,
        employment: String? = "Professor",
        patentTitles: List<String>? = null
    ): ExpertProfile = ExpertProfile(
        esDocId = docId,
        orcidId = "0000-0002-1825-0097",
        email = email,
        givenNames = "Ada",
        familyNames = "Lee",
        country = country,
        keyword = "machine learning",
        employment = employment,
        degree = degree,
        institution = institution,
        institutionType = "education",
        researchFields = researchFields,
        researchFieldIds = listOf("17"),
        hIndex = hIndex,
        citationCount = citationCount,
        lastPublicationYear = lastPublicationYear,
        patentTitles = patentTitles,
        emailSource = "PAPER_FULLTEXT",
        dataSource = "JATS",
        externalIds = """{"pmcId":"PMC0000001"}""",
        identityVerification = DiscoveryIdentity.verified(
            email, "Ada", "Lee", "JATS_SHA256:" + "a".repeat(64), "0000-0002-1825-0097", null
        )
    ).let {
        if (it.institution != null) {
            it.copy(institutionEvidence = DiscoveryIdentity.institutionEvidence(it, DiscoveryIdentity.EVIDENCE_SOURCE_JATS))
        } else it
    }

    private fun verifiedItem(
        profile: ExpertProfile,
        facts: List<VerificationEvidence> = emptyList(),
        search: ApolloSearchEvidence? = null
    ): VerificationItem {
        val docId = profile.esDocId!!
        val config = basePolicy.evaluate(profile).configSnapshot
        val snapshot = DiscoveryVerificationAdmissionGate.snapshot(docId, profile, config)
        val boundFacts = facts.map { it.copy(identityHash = snapshot.identityHash, factFingerprint = snapshot.factFingerprint) }
        val decision = rules.evaluate(snapshot, boundFacts, search)
        val now = clock.instant()
        return VerificationItem(
            id = 1, ownerExecutionId = 1, expertDocId = docId, identityHash = snapshot.identityHash,
            policyVersion = VerificationMode.ENFORCE.policyVersion, sourceName = "ORCID", sourceItemKey = docId,
            batchNumber = 1, snapshotJson = mapper.writeValueAsString(snapshot), factFingerprint = snapshot.factFingerprint,
            state = VerificationState.COMPLETED, outcome = decision.outcome, qualification = decision.qualification,
            route = decision.route, apolloEnteredAt = null, searchCompletedAt = null, candidateFoundAt = null,
            personMatchedAt = decision.matchedPersonId?.let { now }, apolloPersonId = decision.matchedPersonId,
            evidenceJson = mapper.writeValueAsString(VerificationAdmissionEvidence(boundFacts, search)),
            reasonsJson = mapper.writeValueAsString(decision.reasonCodes),
            requestCount = 0, transientAttempts = 0, generation = 0, leaseToken = null, leaseUntil = null,
            nextAttemptAt = null, admissionRevision = null, projectionState = VerificationProjection.NOT_REQUIRED,
            projectionError = null, activatedAt = now, completedAt = now, createdAt = now, updatedAt = now
        )
    }

    private fun jobFact(role: String, institution: String = "Technical University of Munich", scope: TemporalScope = TemporalScope.CURRENT) =
        VerificationEvidence(
            "b".repeat(64), "c".repeat(64), "ORCID",
            "https://pub.orcid.org/v3.0/0000-0002-1825-0097/employments",
            clock.instant(), "d".repeat(64), "employment",
            mapper.writeValueAsString(mapOf("orcid" to "0000-0002-1825-0097", "role" to role, "institution" to institution)),
            AssertionSource.ORGANIZATION, scope
        )

    private fun eduFact(role: String, startDate: String?, endDate: String?, completed: Boolean = false) =
        VerificationEvidence(
            "b".repeat(64), "c".repeat(64), "ORCID",
            "https://pub.orcid.org/v3.0/0000-0002-1825-0097/educations",
            clock.instant(), "d".repeat(64), "education",
            mapper.writeValueAsString(mapOf("role" to role, "startDate" to startDate, "endDate" to endDate, "completed" to completed)),
            AssertionSource.ORGANIZATION, TemporalScope.HISTORICAL
        )

    @Test
    fun `quality gate blocks missing institution country unmapped location exclusions and unverified low impact`() {
        val noInst = discoveryProfile(institution = null)
        val noInstRes = basePolicy.evaluate(noInst)
        assertEquals(DiscoveryAdmissionStatus.NEEDS_REVIEW, noInstRes.status)
        assertTrue(noInstRes.blockingReasons.any { it.code == AdmissionReasonCodes.INSTITUTION_MISSING })

        val noCountry = discoveryProfile(country = null)
        assertTrue(basePolicy.evaluate(noCountry).blockingReasons.any { it.code == AdmissionReasonCodes.COUNTRY_MISSING })

        val unmappedCountry = discoveryProfile(country = "Atlantis")
        assertTrue(basePolicy.evaluate(unmappedCountry).blockingReasons.any { it.code == AdmissionReasonCodes.COUNTRY_UNMAPPED })

        val missingEvidenceOnly = discoveryProfile().copy(institutionEvidence = null)
        val evRes = basePolicy.evaluate(missingEvidenceOnly)
        assertTrue(evRes.hints.any { it.code == AdmissionReasonCodes.INSTITUTION_EVIDENCE_MISSING })
        assertFalse(evRes.blockingReasons.any { it.code == AdmissionReasonCodes.INSTITUTION_EVIDENCE_MISSING })

        val unconfirmedScope = discoveryProfile(researchFields = "Machine Learning, Computer Vision")
            .copy(researchFieldIds = null)
        assertTrue(basePolicy.evaluate(unconfirmedScope).blockingReasons.any { it.code == "RND_SCOPE_UNCONFIRMED" })

        for (cc in listOf("CN", "HK", "MO", "TW", "IN", "IR", "KP", "SY", "CU", "SD")) {
            val res = basePolicy.evaluate(discoveryProfile(country = cc))
            assertTrue(res.blockingReasons.any { it.code == "LOCATION_EXCLUDED" }, "expected LOCATION_EXCLUDED for $cc")
        }

        val lowImpact = discoveryProfile(degree = null, hIndex = 4, citationCount = 80, lastPublicationYear = 2026)
        assertTrue(basePolicy.evaluate(lowImpact).blockingReasons.any { it.code == "ACADEMIC_BASELINE_UNMET" })

        val highImpact = discoveryProfile(degree = null, hIndex = 76, citationCount = 22261, lastPublicationYear = 2026)
        assertFalse(basePolicy.evaluate(highImpact).blockingReasons.any { it.code == "ACADEMIC_BASELINE_UNMET" })

        val prodRnd = discoveryProfile(
            degree = null, hIndex = null, citationCount = null, lastPublicationYear = null,
            employment = "R&D Engineer, Siemens GmbH",
            patentTitles = listOf("High efficiency inverter patent")
        )
        assertFalse(basePolicy.evaluate(prodRnd).blockingReasons.any { it.code == "ACADEMIC_BASELINE_UNMET" })

        val rorNoise = discoveryProfile(institution = "1https://ror.org/02kstas42gr")
        assertTrue(basePolicy.evaluate(rorNoise).blockingReasons.any { it.code == AdmissionReasonCodes.INSTITUTION_MISSING })

        for (compound in listOf("Guizhou Province China", "Canada、Brazil、India")) {
            val res = basePolicy.evaluate(discoveryProfile(country = compound))
            assertTrue(res.blockingReasons.any { it.code == "LOCATION_EXCLUDED" }, "expected LOCATION_EXCLUDED for $compound")
        }
        for (allowedCountry in listOf("Indonesia", "South Sudan")) {
            val res = basePolicy.evaluate(discoveryProfile(country = allowedCountry))
            assertFalse(res.blockingReasons.any { it.code == "LOCATION_EXCLUDED" }, "unexpected LOCATION_EXCLUDED for $allowedCountry")
        }

        val stockFilters = mock(EligibilityFilterService::class.java).also {
            `when`(it.getCandidateFilter()).thenReturn(CandidateFilterProperties(requireDoctoralDegree = false, requireValidEmail = false))
            `when`(it.getAcademicFilter()).thenReturn(AcademicFilterProperties())
        }
        val stockEligibility = CandidateEligibilityService(stockFilters, emailValidationService, classifier, gateProps, clock)
        val stockEmpFallback = ExpertProfile(
            esDocId = "STOCK-EMP-OK", orcidId = "0000-0001-0000-0010",
            email = "prof@tu-munich.de", givenNames = "Ada", familyNames = "Lee",
            country = "DE", keyword = "machine learning", employment = "Professor, Technical University of Munich",
            institution = null, researchFields = "Machine Learning, Computer Vision",
            hIndex = 20, citationCount = 1000, lastPublicationYear = 2026
        )
        assertTrue(stockEligibility.evaluateEligibility(stockEmpFallback).eligible)

        val stockRorOnly = stockEmpFallback.copy(
            esDocId = "STOCK-ROR-BAD",
            institution = "1https://ror.org/02kstas42gr",
            employment = null
        )
        assertTrue(AdmissionReasonCodes.INSTITUTION_MISSING in stockEligibility.evaluateEligibility(stockRorOnly).rejectReasons)
    }

    @Test
    fun `strict verification gate enforces Q16 titles mainland return and APOLLO_UNCLEAR academic baseline`() {
        // Senior Associate Professor admitted even with low hIndex
        val seniorProfile = discoveryProfile(docId = "D-SENIOR", hIndex = 3, citationCount = 30)
        val seniorItem = verifiedItem(seniorProfile, facts = listOf(jobFact("Associate Professor")))
        `when`(repo.findItemsByDocIds(setOf("D-SENIOR"))).thenReturn(listOf(seniorItem))
        assertTrue(policy.evaluate("D-SENIOR", seniorProfile).eligible)

        // Junior / visiting / adjunct roles blocked
        listOf("Lecturer", "Postdoctoral Fellow", "PhD Student", "Visiting Professor", "Adjunct Professor").forEachIndexed { idx, role ->
            val p = discoveryProfile(docId = "D-JUNIOR-$idx")
            val item = verifiedItem(p, facts = listOf(jobFact(role)))
            `when`(repo.findItemsByDocIds(setOf(p.esDocId!!))).thenReturn(listOf(item))
            val res = policy.evaluate(p.esDocId!!, p)
            assertFalse(res.eligible, "expected blocked for role=$role")
            assertTrue(
                res.blockingReasons.any { it.code in setOf("JUNIOR_OR_INELIGIBLE_ACADEMIC_TITLE", "NO_DOCTORAL_DEGREE") },
                "unexpected reasons for role=$role: ${res.blockingReasons}"
            )
        }

        // Senior Lecturer is NOT treated as excluded Lecturer
        val seniorLecturerProfile = discoveryProfile(docId = "D-SL")
        val seniorLecturerItem = verifiedItem(
            seniorLecturerProfile,
            facts = listOf(
                jobFact("Senior Lecturer"),
                eduFact("PhD awarded", "2016-09-01", "2020-06-01", completed = true),
                VerificationEvidence(
                    "b".repeat(64), "c".repeat(64), "ORCID",
                    "https://pub.orcid.org/v3.0/0000-0002-1825-0097/person",
                    clock.instant(), "d".repeat(64), "birthDate", "1990-01-01",
                    AssertionSource.ORGANIZATION, TemporalScope.UNKNOWN
                )
            )
        )
        assertEquals(VerificationOutcome.DIRECT_CLEAR, seniorLecturerItem.outcome)
        `when`(repo.findItemsByDocIds(setOf("D-SL"))).thenReturn(listOf(seniorLecturerItem))
        assertTrue(policy.evaluate("D-SL", seniorLecturerProfile).eligible)

        // Older Assistant Professor (PhD 2010, bachelor 1997-2001 -> age ~47) blocked
        val oldAsst = discoveryProfile(docId = "D-OLD-ASST")
        val oldAsstItem = verifiedItem(
            oldAsst,
            facts = listOf(
                jobFact("Assistant Professor"),
                eduFact("Bachelor of Science", "1997-09-01", "2001-06-01"),
                eduFact("PhD awarded", "2003-09-01", "2010-06-01", completed = true)
            )
        )
        assertEquals(VerificationOutcome.DIRECT_CLEAR, oldAsstItem.outcome)
        `when`(repo.findItemsByDocIds(setOf("D-OLD-ASST"))).thenReturn(listOf(oldAsstItem))
        assertTrue(policy.evaluate("D-OLD-ASST", oldAsst).blockingReasons.any { it.code == "JUNIOR_OR_INELIGIBLE_ACADEMIC_TITLE" })

        // Young Assistant Professor (PhD 2021, bachelor 2011-2015 -> age ~33, 5y post-PhD) admitted
        val youngAsst = discoveryProfile(docId = "D-YOUNG-ASST")
        val youngAsstItem = verifiedItem(
            youngAsst,
            facts = listOf(
                jobFact("Assistant Professor"),
                eduFact("Bachelor of Science", "2011-09-01", "2015-06-01"),
                eduFact("PhD awarded", "2016-09-01", "2021-06-01", completed = true)
            )
        )
        assertEquals(VerificationOutcome.DIRECT_CLEAR, youngAsstItem.outcome)
        `when`(repo.findItemsByDocIds(setOf("D-YOUNG-ASST"))).thenReturn(listOf(youngAsstItem))
        assertTrue(policy.evaluate("D-YOUNG-ASST", youngAsst).eligible)

        // Current ORCID employment in Mainland China blocked
        val returnedCn = discoveryProfile(docId = "D-CN-RET")
        val returnedCnItem = verifiedItem(
            returnedCn,
            facts = listOf(jobFact("Associate Professor", institution = "Tsinghua University"))
        )
        `when`(repo.findItemsByDocIds(setOf("D-CN-RET"))).thenReturn(listOf(returnedCnItem))
        assertTrue(policy.evaluate("D-CN-RET", returnedCn).blockingReasons.any { it.code == "MAINLAND_CHINA_TARGET" })

        // APOLLO_UNCLEAR with low academic baseline stays blocked
        val apolloSearch = ApolloSearchEvidence(
            candidates = listOf(
                ApolloCandidate("cand-1", "Ada", "Lee", null, "Ada Lee", "Researcher", VerificationInstitution("Technical University of Munich"))
            ),
            broadComplete = true, complete = true, queryNames = setOf("Ada Lee")
        )
        val unclearLow = discoveryProfile(docId = "D-UNC-LOW", hIndex = 4, citationCount = 80)
        val unclearLowItem = verifiedItem(unclearLow, facts = listOf(jobFact("Researcher")), search = apolloSearch)
        assertEquals(VerificationOutcome.APOLLO_UNCLEAR, unclearLowItem.outcome)
        `when`(repo.findItemsByDocIds(setOf("D-UNC-LOW"))).thenReturn(listOf(unclearLowItem))
        val unclearLowRes = policy.evaluate("D-UNC-LOW", unclearLow)
        assertFalse(unclearLowRes.eligible)
        assertTrue(unclearLowRes.blockingReasons.any { it.code == "ACADEMIC_BASELINE_UNMET" })

        // APOLLO_UNCLEAR with strong academic baseline passes
        val unclearHigh = discoveryProfile(docId = "D-UNC-HIGH", hIndex = 28, citationCount = 2176)
        val unclearHighItem = verifiedItem(unclearHigh, facts = listOf(jobFact("Researcher")), search = apolloSearch)
        assertEquals(VerificationOutcome.APOLLO_UNCLEAR, unclearHighItem.outcome)
        `when`(repo.findItemsByDocIds(setOf("D-UNC-HIGH"))).thenReturn(listOf(unclearHighItem))
        assertTrue(policy.evaluate("D-UNC-HIGH", unclearHigh).eligible)
    }

    @Test
    fun `policy-withheld verified professor replays to AUTO_PASSED after academic enrichment while commit-guard blocks stay invalid`() {
        val unenriched = discoveryProfile(
            docId = "D-RACE-PROF",
            researchFields = null,
            hIndex = null,
            citationCount = null,
            lastPublicationYear = 2026
        ).copy(researchFieldIds = null)
        val clearItem = verifiedItem(unenriched, facts = listOf(jobFact("Professor", "University of Missouri")))
        assertEquals(VerificationOutcome.DIRECT_CLEAR, clearItem.outcome)

        // Simulate commit-time HARD_BLOCKED before academic enrichment finishes
        val withheldByPolicy = clearItem.copy(
            outcome = VerificationOutcome.PENDING,
            qualification = VerificationQualification.UNKNOWN,
            route = VerificationRoute.NONE,
            reasonsJson = mapper.writeValueAsString(listOf("RND_SCOPE_UNCONFIRMED")),
            admissionRevision = null
        )
        `when`(repo.findItemsByDocIds(setOf("D-RACE-PROF"))).thenReturn(listOf(withheldByPolicy))

        // Still blocked before enrichment
        val beforeEnrich = policy.evaluate("D-RACE-PROF", unenriched)
        assertFalse(beforeEnrich.eligible)
        assertTrue(beforeEnrich.blockingReasons.any { it.code == "RND_SCOPE_UNCONFIRMED" })
        assertFalse(beforeEnrich.blockingReasons.any { it.code == "VERIFICATION_EVIDENCE_INVALID" })

        // After OpenAlex enrichment populates discipline & impact, gate admits cleanly
        val enriched = unenriched.copy(
            researchFields = "Computer Vision, Machine Learning",
            researchFieldIds = listOf("17"),
            hIndex = 50,
            citationCount = 10931
        )
        val afterEnrich = policy.evaluate("D-RACE-PROF", enriched)
        assertTrue(afterEnrich.eligible, "Expected AUTO_PASSED after enrichment, got: ${afterEnrich.blockingReasons}")

        // Commit-guard withheld reasons (e.g. ADMISSION_CHANGED / STALE_INPUT) must NOT bypass integrity check
        for (guardCode in listOf("ADMISSION_CHANGED", "STALE_INPUT", "QUALIFICATION_EVIDENCE_MISSING")) {
            val guarded = clearItem.copy(
                outcome = VerificationOutcome.PENDING,
                qualification = VerificationQualification.UNKNOWN,
                route = VerificationRoute.NONE,
                reasonsJson = mapper.writeValueAsString(listOf(guardCode)),
                admissionRevision = null
            )
            `when`(repo.findItemsByDocIds(setOf("D-RACE-PROF"))).thenReturn(listOf(guarded))
            val res = policy.evaluate("D-RACE-PROF", enriched)
            assertFalse(res.eligible, "Commit-guard reason $guardCode must stay blocked")
            assertTrue(res.blockingReasons.any { it.code == "VERIFICATION_EVIDENCE_INVALID" })
        }
    }

    @Test
    fun `verified ORCID current institution satisfies INSTITUTION_MISSING and still blocks clinical or mainland orgs`() {
        val noRawInst = discoveryProfile(docId = "D-ORCID-INST", country = "FR", institution = null)
        val clearItem = verifiedItem(noRawInst, facts = listOf(jobFact("Full Professor", "ISAE-SUPAERO")))
        val withheldItem = clearItem.copy(
            outcome = VerificationOutcome.PENDING,
            qualification = VerificationQualification.UNKNOWN,
            route = VerificationRoute.NONE,
            reasonsJson = mapper.writeValueAsString(listOf("RND_SCOPE_UNCONFIRMED", "INSTITUTION_MISSING"))
        )
        `when`(repo.findItemsByDocIds(setOf("D-ORCID-INST"))).thenReturn(listOf(withheldItem))
        val admitted = policy.evaluate("D-ORCID-INST", noRawInst)
        assertTrue(admitted.eligible, "Verified ORCID current institution should satisfy INSTITUTION_MISSING, got: ${admitted.blockingReasons}")

        // Mainland China ORCID institution must still block
        val cnInstItem = verifiedItem(noRawInst, facts = listOf(jobFact("Full Professor", "Tsinghua University")))
        `when`(repo.findItemsByDocIds(setOf("D-ORCID-INST"))).thenReturn(listOf(cnInstItem))
        val cnBlocked = policy.evaluate("D-ORCID-INST", noRawInst)
        assertFalse(cnBlocked.eligible)
        assertTrue(cnBlocked.blockingReasons.any { it.code == "MAINLAND_CHINA_TARGET" })

        // Clinical hospital ORCID institution must still block via discipline check
        val hospitalItem = verifiedItem(noRawInst, facts = listOf(jobFact("Professor", "Children's Hospital")))
        `when`(repo.findItemsByDocIds(setOf("D-ORCID-INST"))).thenReturn(listOf(hospitalItem))
        val hospBlocked = policy.evaluate("D-ORCID-INST", noRawInst)
        assertFalse(hospBlocked.eligible)
        assertTrue(hospBlocked.blockingReasons.any { it.code == "RND_OUT_OF_SCOPE" })
    }

    @Test
    fun `non-assistant completed PhD over 40 passes strictlyVerifiedQualified without requiring high hIndex`() {
        val rpProfile = discoveryProfile(docId = "D-RP-PHD", hIndex = 8, citationCount = 172, lastPublicationYear = 2026)
        val rpItem = verifiedItem(
            rpProfile,
            facts = listOf(
                jobFact("Research Professor", "National University of Asuncion"),
                eduFact("Doctor of Science", "2009-04-01", "2013-03-31", completed = true)
            )
        )
        assertEquals(VerificationOutcome.DIRECT_CLEAR, rpItem.outcome)
        `when`(repo.findItemsByDocIds(setOf("D-RP-PHD"))).thenReturn(listOf(rpItem))
        val res = policy.evaluate("D-RP-PHD", rpProfile)
        assertTrue(res.eligible, "Completed PhD Research Professor should pass strictlyVerifiedQualified, got: ${res.blockingReasons}")
    }

    @Test
    fun `APOLLO_API_INACCESSIBLE auto-admits enriched high-impact RND experts while blocking unqualified or junior roles`() {
        fun apolloUnavailableItem(
            profile: ExpertProfile,
            facts: List<VerificationEvidence> = emptyList(),
            failureCode: String = "APOLLO_API_INACCESSIBLE"
        ): VerificationItem {
            val docId = profile.esDocId!!
            val config = basePolicy.evaluate(profile).configSnapshot
            val snapshot = DiscoveryVerificationAdmissionGate.snapshot(docId, profile, config)
            val boundFacts = facts.map { it.copy(identityHash = snapshot.identityHash, factFingerprint = snapshot.factFingerprint) }
            val decision = rules.evaluate(snapshot, boundFacts, null, apolloAccessFailure = failureCode)
            val now = clock.instant()
            return VerificationItem(
                id = 10, ownerExecutionId = 1, expertDocId = docId, identityHash = snapshot.identityHash,
                policyVersion = VerificationMode.ENFORCE.policyVersion, sourceName = "OPENALEX", sourceItemKey = docId,
                batchNumber = 1, snapshotJson = mapper.writeValueAsString(snapshot), factFingerprint = snapshot.factFingerprint,
                state = VerificationState.COMPLETED, outcome = decision.outcome, qualification = decision.qualification,
                route = decision.route, apolloEnteredAt = now, searchCompletedAt = null, candidateFoundAt = null,
                personMatchedAt = null, apolloPersonId = null,
                evidenceJson = mapper.writeValueAsString(VerificationAdmissionEvidence(boundFacts, null, apolloAccessFailure = failureCode)),
                reasonsJson = mapper.writeValueAsString(decision.reasonCodes),
                requestCount = 1, transientAttempts = 0, generation = 1, leaseToken = null, leaseUntil = null,
                nextAttemptAt = null, admissionRevision = null, projectionState = VerificationProjection.NOT_REQUIRED,
                projectionError = null, activatedAt = now, completedAt = now, createdAt = now, updatedAt = now
            )
        }

        // 1. Enriched high-impact ACADEMIC_RND with valid institution & country -> AUTO_PASSED
        val strongNoOrcid = discoveryProfile(
            docId = "D-AP-OK", email = "ada.lee@berkeley.edu", country = "US",
            institution = "University of California, Berkeley",
            researchFields = "Ferroelectric and Negative Capacitance Devices, Semiconductor Devices",
            hIndex = 19, citationCount = 3626, lastPublicationYear = 2026
        )
        val okItem = apolloUnavailableItem(strongNoOrcid)
        `when`(repo.findItemsByDocIds(setOf("D-AP-OK"))).thenReturn(listOf(okItem))
        val okRes = policy.evaluate("D-AP-OK", strongNoOrcid)
        assertTrue(okRes.eligible, "High-impact ACADEMIC_RND under APOLLO_API_INACCESSIBLE should pass, got: ${okRes.blockingReasons}")

        // 1b. Coauthor email/name conflict still blocks even under APOLLO_API_INACCESSIBLE
        val conflictEmail = discoveryProfile(
            docId = "D-AP-CONFLICT", email = "s.cheema@berkeley.edu", country = "US",
            institution = "University of California, Berkeley",
            researchFields = "Ferroelectric and Negative Capacitance Devices, Semiconductor Devices",
            hIndex = 19, citationCount = 3626, lastPublicationYear = 2026
        )
        val conflictItem = apolloUnavailableItem(conflictEmail)
        `when`(repo.findItemsByDocIds(setOf("D-AP-CONFLICT"))).thenReturn(listOf(conflictItem))
        val conflictRes = policy.evaluate("D-AP-CONFLICT", conflictEmail)
        assertFalse(conflictRes.eligible)
        assertTrue(conflictRes.blockingReasons.any { it.code == "COAUTHOR_EMAIL_NAME_CONFLICT" })

        // 2. PRODUCTION_RND (company R&D + patents) exempted from hIndex -> AUTO_PASSED
        val prodRnd = discoveryProfile(
            docId = "D-AP-PROD", email = "eng@siemens.com", country = "DE",
            institution = "Siemens GmbH", employment = "R&D Engineer, Siemens GmbH",
            researchFields = "Power Electronics, Control Systems",
            hIndex = null, citationCount = null, lastPublicationYear = null,
            patentTitles = listOf("High efficiency inverter patent")
        )
        val prodItem = apolloUnavailableItem(prodRnd)
        `when`(repo.findItemsByDocIds(setOf("D-AP-PROD"))).thenReturn(listOf(prodItem))
        assertTrue(policy.evaluate("D-AP-PROD", prodRnd).eligible)

        // 3. Low academic baseline -> stays blocked
        val lowImpact = strongNoOrcid.copy(esDocId = "D-AP-LOW", hIndex = 4, citationCount = 80)
        val lowItem = apolloUnavailableItem(lowImpact)
        `when`(repo.findItemsByDocIds(setOf("D-AP-LOW"))).thenReturn(listOf(lowItem))
        val lowRes = policy.evaluate("D-AP-LOW", lowImpact)
        assertFalse(lowRes.eligible)
        assertTrue(lowRes.blockingReasons.any { it.code == "ACADEMIC_BASELINE_UNMET" })

        // 4. Unenriched (RND_SCOPE_UNCONFIRMED) -> stays blocked
        val unenriched = strongNoOrcid.copy(esDocId = "D-AP-UNENR", researchFields = null, researchFieldIds = null)
        val unenrichedItem = apolloUnavailableItem(unenriched)
        `when`(repo.findItemsByDocIds(setOf("D-AP-UNENR"))).thenReturn(listOf(unenrichedItem))
        assertFalse(policy.evaluate("D-AP-UNENR", unenriched).eligible)

        // 5. Missing institution -> stays blocked
        val noInst = strongNoOrcid.copy(esDocId = "D-AP-NOINST", institution = null, institutionEvidence = null)
        val noInstItem = apolloUnavailableItem(noInst)
        `when`(repo.findItemsByDocIds(setOf("D-AP-NOINST"))).thenReturn(listOf(noInstItem))
        val noInstRes = policy.evaluate("D-AP-NOINST", noInst)
        assertFalse(noInstRes.eligible)
        assertTrue(noInstRes.blockingReasons.any { it.code == AdmissionReasonCodes.INSTITUTION_MISSING })

        // 6. ORCID shows junior role (Postdoc) even with high hIndex -> stays blocked
        val juniorWithHighH = strongNoOrcid.copy(esDocId = "D-AP-JUNIOR")
        val juniorItem = apolloUnavailableItem(juniorWithHighH, facts = listOf(jobFact("Postdoctoral Fellow", "UC Berkeley")))
        `when`(repo.findItemsByDocIds(setOf("D-AP-JUNIOR"))).thenReturn(listOf(juniorItem))
        val juniorRes = policy.evaluate("D-AP-JUNIOR", juniorWithHighH)
        assertFalse(juniorRes.eligible)
        assertTrue(juniorRes.blockingReasons.any { it.code == "JUNIOR_OR_INELIGIBLE_ACADEMIC_TITLE" })

        // 7. ORCID explicitly proves NOT_MET (PhD + age >= 40, not professor) -> stays blocked
        val notMetProfile = strongNoOrcid.copy(esDocId = "D-AP-NOTMET")
        val notMetItem = apolloUnavailableItem(
            notMetProfile,
            facts = listOf(
                eduFact("PhD awarded", "2005-09-01", "2010-06-01", completed = true),
                VerificationEvidence(
                    "b".repeat(64), "c".repeat(64), "ORCID",
                    "https://pub.orcid.org/v3.0/0000-0002-1825-0097/person",
                    clock.instant(), "d".repeat(64), "birthDate", "1980-01-01",
                    AssertionSource.ORGANIZATION, TemporalScope.UNKNOWN
                )
            )
        )
        assertEquals(VerificationQualification.NOT_MET, notMetItem.qualification)
        `when`(repo.findItemsByDocIds(setOf("D-AP-NOTMET"))).thenReturn(listOf(notMetItem))
        assertFalse(policy.evaluate("D-AP-NOTMET", notMetProfile).eligible)
    }

    @Test
    fun `revalidation protects contacted and application stock candidates while demoting non-compliant uncontacted`() {
        val search = mock(ExpertSearchService::class.java)
        val writer = mock(ExpertIndexWriterService::class.java)
        val progress = mock(TaskProgressStore::class.java)
        val contacts = mock(ExpertContactRepository::class.java)
        val aliases = mock(ExpertEmailAliasRepository::class.java)

        val stockFilters = mock(EligibilityFilterService::class.java).also {
            `when`(it.getCandidateFilter()).thenReturn(CandidateFilterProperties(requireDoctoralDegree = false, requireValidEmail = false))
            `when`(it.getAcademicFilter()).thenReturn(AcademicFilterProperties())
        }
        val stockEligibility = CandidateEligibilityService(stockFilters, emailValidationService, classifier, gateProps, clock)
        val revalidation = ExpertRevalidationService(
            search, stockEligibility, emailValidationService, writer, progress, stockFilters,
            classifier, ExpertClassificationProperties(promotionGateEnabled = true),
            null, null, null, contacts, aliases, gateProps
        )

        val contactedStock = ExpertProfile(
            esDocId = "STOCK-CONTACTED", orcidId = "0000-0001-0000-0001",
            email = "contacted@example.hk", givenNames = "A", familyNames = "B",
            country = "HK", keyword = "dentistry", employment = "Dentist", institution = "HKU"
        )
        val appStock = ExpertProfile(
            esDocId = "STOCK-APP", orcidId = "0000-0001-0000-0002",
            email = "app@example.ir", givenNames = "C", familyNames = "D",
            country = "IR", keyword = "physics", employment = "Lecturer", institution = "PGU"
        )
        val badUncontacted = ExpertProfile(
            esDocId = "STOCK-BAD", orcidId = "0000-0001-0000-0003",
            email = "bad@ust.hk", givenNames = "E", familyNames = "F",
            country = "HK", keyword = "education", employment = "Lecturer", institution = "HKUST",
            researchFields = "Online Learning and Analytics, Educational Strategies",
            hIndex = 2, citationCount = 10, lastPublicationYear = 2020
        )

        `when`(contacts.existsByOrcidId("STOCK-CONTACTED")).thenReturn(true)
        `when`(writer.documentExistsInIndex(ExpertIndexLevel.APPLICATION, "STOCK-APP")).thenReturn(true)
        `when`(writer.documentExistsInIndex(ExpertIndexLevel.APPLICATION, "STOCK-BAD")).thenReturn(false)
        `when`(writer.removeFromCandidateIndex("STOCK-BAD")).thenReturn(true)
        ScrollExpertsMockHelper.stubScrollExperts(search, listOf(listOf(contactedStock, appStock, badUncontacted)))

        val res = revalidation.revalidateCandidates()
        assertEquals(3, res.stats.total)
        assertEquals(2, res.stats.passed)
        assertEquals(1, res.stats.demoted)
        verify(writer, never()).removeFromCandidateIndex("STOCK-CONTACTED")
        verify(writer, never()).removeFromCandidateIndex("STOCK-APP")
        verify(writer).removeFromCandidateIndex("STOCK-BAD")
    }
}
