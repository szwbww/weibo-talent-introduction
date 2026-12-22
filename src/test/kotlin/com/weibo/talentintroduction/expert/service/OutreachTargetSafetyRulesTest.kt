package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.expert.domain.ExpertProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OutreachTargetSafetyRulesTest {

    private fun discovery(
        givenNames: String = "Zian",
        familyNames: String = "Qin",
        email: String = "z.qin-2@tudelft.nl",
        institution: String? = "Delft University of Technology",
        institutionType: String? = "education",
        country: String? = "Netherlands"
    ): ExpertProfile = ExpertProfile(
        orcidId = "0000-0002-0000-0001",
        email = email,
        givenNames = givenNames,
        familyNames = familyNames,
        country = country,
        keyword = "power electronics",
        employment = "Associate Professor",
        institution = institution,
        institutionType = institutionType,
        emailSource = "PAPER_FULLTEXT"
    )

    @Test
    fun `non-discovery profile is completely exempt from safety rules`() {
        val legacy = ExpertProfile(
            orcidId = "legacy-1",
            email = "202411144@tsinghua.edu.cn",
            givenNames = "Fabian",
            familyNames = "Steinlechner",
            country = "China",
            keyword = "optics",
            employment = "Professor",
            institution = "Tsinghua University"
        )
        assertTrue(OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(legacy).isEmpty())
    }

    @Test
    fun `blocks mainland china emails and institutions while allowing hk mo tw`() {
        val cases = listOf(
            discovery(email = "zouxd@aircas.ac.cn", institution = "Aerospace Information Research Institute"),
            discovery(email = "liht22@mails.tsinghua.edu.cn", institution = "Tsinghua University"),
            discovery(email = "yywu_aust@163.com", institution = "Anhui University of Science and Technology"),
            discovery(email = "user@qq.com", institution = "Other Institute"),
            discovery(givenNames = "Zhao", familyNames = "Zhang", email = "cszzhang@gmail.com", institution = "Hefei University of Technology"),
            discovery(givenNames = "Wei", familyNames = "Li", email = "weili@gmail.com", institution = "中国科学院自动化研究所"),
            discovery(givenNames = "Aamir", familyNames = "Dean", email = "a.dean@sustech.edu", institution = "Other Institute")
        )
        cases.forEach { profile ->
            assertTrue(
                OutreachTargetSafetyRules.MAINLAND_CHINA_TARGET in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(profile),
                "expected MAINLAND_CHINA_TARGET for ${profile.email} / ${profile.institution}"
            )
        }

        // HK / MO / TW must pass
        val hku = discovery(givenNames = "Ming", familyNames = "Chen", email = "mchen@hku.hk", institution = "The University of Hong Kong", country = "Hong Kong")
        val ntu = discovery(givenNames = "Wei", familyNames = "Lin", email = "wlin@ntu.edu.tw", institution = "National Taiwan University", country = "Taiwan")
        val um = discovery(givenNames = "Jun", familyNames = "Ho", email = "jho@um.edu.mo", institution = "University of Macau", country = "Macau")
        assertFalse(OutreachTargetSafetyRules.MAINLAND_CHINA_TARGET in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(hku))
        assertFalse(OutreachTargetSafetyRules.MAINLAND_CHINA_TARGET in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(ntu))
        assertFalse(OutreachTargetSafetyRules.MAINLAND_CHINA_TARGET in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(um))

        // country="China" alone without mainland email/institution must NOT trigger MAINLAND_CHINA_TARGET
        val countryOnly = discovery(email = "expert@example.com", institution = null, country = "China")
        assertFalse(OutreachTargetSafetyRules.MAINLAND_CHINA_TARGET in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(countryOnly))
    }

    @Test
    fun `blocks student alumni and academic numeric id emails while allowing normal staff emails`() {
        val blocked = listOf(
            discovery(givenNames = "Alice", familyNames = "Brown", email = "abrown@student.unimelb.edu.au"),
            discovery(givenNames = "Bob", familyNames = "Smith", email = "bsmith@alumni.princeton.edu"),
            discovery(givenNames = "Subhaskar", familyNames = "Mandal", email = "subhaskar@e.ntu.edu.sg"),
            discovery(givenNames = "Ateeq", familyNames = "Rehman", email = "202411144@gachon.ac.kr"),
            discovery(givenNames = "Rina", familyNames = "Putri", email = "f2171241006@student.untan.ac.id"),
            discovery(givenNames = "Lin", familyNames = "Wang", email = "l20230012@ox.ac.uk"),
            discovery(givenNames = "Bowen", familyNames = "Xu", email = "bowenxu.2017@smu.edu.sg"),
            discovery(givenNames = "Omar", familyNames = "Mahmoud", email = "omar@aggienetwork.com")
        )
        blocked.forEach { profile ->
            assertTrue(
                OutreachTargetSafetyRules.STUDENT_OR_ALUMNI_EMAIL in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(profile),
                "expected STUDENT_OR_ALUMNI_EMAIL for ${profile.email}"
            )
        }

        val allowed = discovery(givenNames = "Zian", familyNames = "Qin", email = "z.qin-2@tudelft.nl")
        assertTrue(OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(allowed).isEmpty())
    }

    @Test
    fun `blocks sensitive commercial ai labs and gov mil domains`() {
        val blocked = listOf(
            discovery(givenNames = "Samuel", familyNames = "Bowman", email = "sambowman@anthropic.com", institution = "Anthropic"),
            discovery(givenNames = "Jane", familyNames = "Doe", email = "jdoe@openai.com", institution = "OpenAI"),
            discovery(givenNames = "Mark", familyNames = "Lee", email = "mlee@sub.deepmind.com", institution = "DeepMind"),
            discovery(givenNames = "Chris", familyNames = "Clark", email = "cclark@darpa.mil", institution = "DARPA"),
            discovery(givenNames = "Pat", familyNames = "Green", email = "pgreen@nist.gov", institution = "NIST"),
            discovery(givenNames = "Alex", familyNames = "White", email = "awhite@defence.gov.au", institution = "Defence")
        )
        blocked.forEach { profile ->
            assertTrue(
                OutreachTargetSafetyRules.SENSITIVE_ORG_EMAIL in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(profile),
                "expected SENSITIVE_ORG_EMAIL for ${profile.email}"
            )
        }
    }

    @Test
    fun `blocks coauthor email name conflicts while allowing diacritics hyphens initials and married surnames`() {
        val conflicts = listOf(
            discovery(givenNames = "Fahad Shahbaz", familyNames = "Khan", email = "muzammal.naseer@anu.edu.au"),
            discovery(givenNames = "Fabian", familyNames = "Steinlechner", email = "baghdasar.baghdasaryan@uni-jena.de"),
            discovery(givenNames = "Thomas C.", familyNames = "Schmidt", email = "m.waehlisch@tu-dresden.de"),
            discovery(givenNames = "André", familyNames = "Eckardt", email = "f.petiziol@tu-berlin.de")
        )
        conflicts.forEach { profile ->
            assertTrue(
                OutreachTargetSafetyRules.COAUTHOR_EMAIL_NAME_CONFLICT in OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(profile),
                "expected COAUTHOR_EMAIL_NAME_CONFLICT for ${profile.givenNames} ${profile.familyNames} <${profile.email}>"
            )
        }

        val valid = listOf(
            discovery(givenNames = "Matthias", familyNames = "Wählisch", email = "m.waehlisch@tu-dresden.de"),
            discovery(givenNames = "Zian", familyNames = "Qin", email = "z.qin-2@tudelft.nl"),
            discovery(givenNames = "Yoshikazu", familyNames = "Ito", email = "ito.yoshikazu.ga@u.tsukuba.ac.jp"),
            discovery(givenNames = "Anna", familyNames = "Miller", email = "a.schmidt@uni-demo.de"),
            discovery(givenNames = "André", familyNames = "Eckardt", email = "a.eckardt@tu-berlin.de"),
            discovery(givenNames = "Shih-Ming", familyNames = "He", email = "shihming.he@example.org"),
            discovery(givenNames = "Boris", familyNames = "Kozinsky", email = "info.lab@harvard.edu")
        )
        valid.forEach { profile ->
            assertEquals(
                emptyList<String>(),
                OutreachTargetSafetyRules.evaluateDiscoveryOutreachSafety(profile),
                "expected no conflict for ${profile.givenNames} ${profile.familyNames} <${profile.email}>"
            )
        }
    }
}
