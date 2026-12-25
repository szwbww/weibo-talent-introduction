#!/usr/bin/env python3
"""Unit tests for weekly curation rules, global holiday calendar, xlsx round-trip, and dry-run safety."""

from __future__ import annotations

import datetime as dt
import pathlib
import sys
import tempfile
import unittest

from openpyxl import load_workbook

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))

import apply_weekly_shortlist as applier  # noqa: E402
import curation_rules as rules  # noqa: E402
import export_weekly_shortlist as exporter  # noqa: E402


class RecordingClient:
    def __init__(self) -> None:
        self.calls = []

    def request_json(self, method, path, body=None):
        self.calls.append((method, path, body))
        if method == "GET" and path.startswith("/api/experts/template-overrides"):
            return {"version": 2, "values": {}, "original": {
                "researchFields": "Intermetallics and Advanced Alloy Properties, Additive Manufacturing"
            }}
        if method == "GET" and path == "/api/mail/batch-send/configs":
            return []
        if method == "POST" and path == "/api/mail/batch-send/configs":
            return {"id": 99}
        return {"success": True}


class WeeklyCurationTest(unittest.TestCase):
    def test_math_primary_excluded_even_on_approved_backup_import(self) -> None:
        fields = "Fractional Differential Equations Solutions, Nanofluid Flow and Heat Transfer"
        reasons = rules.evaluate_candidate_safety({
            "researchFields": fields, "citationCount": 334, "expertProductionScore": 95,
        })
        self.assertIn("MATH_PRIMARY_FIELD", reasons)
        for topic in ("Graph Theory and Algorithms", "Mathematics Education", "计算数学", "Dynamical Systems"):
            self.assertTrue(rules.has_math_primary_field(topic))
        self.assertFalse(rules.has_math_primary_field("Heat Transfer, Computational Mathematics"))
        snapshot = {"weeklyTag": "202612W4", "tierB": [{
            "seq": 1, "decision": "APPROVE", "originalResearchFields": fields,
            "overridePrimaryResearchField": "Heat Transfer",
        }]}
        plan = applier.resolve_execution_plan(snapshot)
        self.assertEqual([], plan["approved"])
        self.assertEqual(["MATH_PRIMARY_FIELD"], plan["rejected"][0]["reasonCodes"])

    def test_non_stem_and_non_target_disciplines_blocked_even_with_production_score(self) -> None:
        blocked_cases = [
            ({"disciplineCategory": "HUMANITIES", "researchFields": "Supply Chain"}, "NON_STEM_DISCIPLINE"),
            ({"researchFields": "Dental Implant Techniques and Outcomes", "expertProductionScore": 35}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Veterinary Medicine and Surgery", "expertProductionScore": 60}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Legal and Regulatory Analysis, Linguistic Studies", "expertProductionScore": 20}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Astrophysics and Star Formation Studies", "expertProductionScore": 0}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Probiotics and Fermented Foods, Polysaccharides Composition", "expertProductionScore": 0}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Edible Oils Quality and Analysis, Lipid Oxidation", "expertProductionScore": 0}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Microbial Metabolic Engineering and Bioproduction, Biofuel production and bioconversion", "expertProductionScore": 35}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Anaerobic Digestion and Biogas Production, Biomass Conversion", "expertProductionScore": 20}, "NON_TARGET_DISCIPLINE"),
            ({"researchFields": "Machine Learning and Computer Vision", "tags": ["202612W4", "专业不合适"]}, "MANUAL_NEGATIVE_TAG"),
            ({"researchFields": "Machine Learning and Computer Vision", "tags": ["202612W4", "职称不合适"]}, "MANUAL_NEGATIVE_TAG"),
            ({"researchFields": "Machine Learning and Computer Vision", "tags": ["拒绝合作"]}, "MANUAL_NEGATIVE_TAG"),
            ({"researchFields": "Developmental Biology and Gene Regulation, Cell Fate", "expertProductionScore": 20}, "OUTSIDE_TARGET_WHITELIST"),
            ({"researchFields": "Machine Learning in Materials Science", "institution": "The Institute of Statistical Mathematics", "expertProductionScore": 15}, "MATH_PRIMARY_FIELD"),
        ]
        for exp, code in blocked_cases:
            self.assertIn(code, rules.evaluate_candidate_safety(exp), exp)

        # Positive whitelist passes core industrial R&D fields
        for valid_rf in (
            "Machine Learning and Computer Vision, Deep Neural Networks",
            "Semiconductor Materials and Devices, CMOS Integrated Circuits",
            "Additive Manufacturing, Intermetallics and Advanced Alloy Properties",
            "Lithium-Ion Batteries, Solid-State Electrolytes",
            "Catalysis and Chemical Engineering, Membrane Separation",
        ):
            self.assertTrue(rules.matches_target_industrial_discipline(valid_rf), valid_rf)

        # Positive whitelist rejects vague/non-industrial biology/geology/food topics
        for non_target_rf in (
            "Probiotics and Fermented Foods, Polysaccharides Composition",
            "Developmental Biology and Gene Regulation, Marine Physiology",
            "Genomics and Phylogenetic Studies, Chromosomal Variations",
            "Geology and Paleoclimatology Research, Stratigraphy",
        ):
            self.assertFalse(rules.matches_target_industrial_discipline(non_target_rf), non_target_rf)

        # Engineering primary field should NOT be blocked by a secondary topic mentioning dental/epidemiology
        self.assertIsNone(rules.detect_non_target_discipline(
            "Mechanical Behavior of Composites, Composite Structure Analysis, Dental materials",
            "TED University",
        ))
        self.assertIsNone(rules.detect_non_target_discipline(
            "Distributed Control Multi-Agent Systems, Neural Networks, Epidemiology",
            "School of Electrical and Electronic Engineering",
        ))

        snapshot = {"weeklyTag": "202612W4", "tierB": [{
            "seq": 2, "decision": "APPROVE",
            "originalResearchFields": "Dental Implant Techniques and Outcomes, Biomaterials",
            "institutionClue": "College of Dentistry",
        }]}
        plan = applier.resolve_execution_plan(snapshot)
        self.assertEqual([], plan["approved"])
        self.assertEqual(["NON_TARGET_DISCIPLINE"], plan["rejected"][0]["reasonCodes"])

    def test_degree_and_senior_title_exemption(self) -> None:
        # Confirmed completed PhD passes
        ok, code, _ = rules.evaluate_degree_and_title([("Ph.D.", "2018", "KAIST")], [], current_year=2026)
        self.assertTrue(ok)
        self.assertEqual("CONFIRMED_PHD", code)

        # Missing education exempted for Associate Professor or Full Professor
        for title in ("Associate Professor", "Professor", "Assoc. Prof. of Robotics", "准教授", "Doç. Dr."):
            ok, code, _ = rules.evaluate_degree_and_title([], [(title, "EE", "2020", None, "Univ")], current_year=2026)
            self.assertTrue(ok, title)
            self.assertEqual("SENIOR_TITLE_EXEMPT", code)

        # Missing education NOT exempted for Assistant Professor / Lecturer / empty
        for title in ("Assistant Professor", "Lecturer", "Postdoctoral Fellow", "PhD Student"):
            ok, code, _ = rules.evaluate_degree_and_title([], [(title, "EE", "2022", None, "Univ")], current_year=2026)
            self.assertFalse(ok, title)
            self.assertEqual("NO_DEGREE_AND_NO_SENIOR_TITLE", code)

        # Explicit Master/Bachelor/Clinical only rejected even with subject suffix
        for deg in ("MSc Petroleum Engineering", "ME applied electronics", "M.Agr", "M.Pd", "ST", "MB, BCh, BAO", "M.D."):
            ok, code, _ = rules.evaluate_degree_and_title([(deg, "2017", "Univ")], [], current_year=2026)
            self.assertFalse(ok, deg)
            self.assertEqual("NON_PHD_ONLY", code)

        # In-progress PhD / 2026 graduation / recent Master + undated PhD rejected
        for edus in (
            [("PhD", "2026", "Univ")],
            [("Ph.D. Student", "2025", "KAIST")],
            [("Ph.D.", None, "KAIST"), ("MS", "2022", "KAIST")],
        ):
            ok, _, _ = rules.evaluate_degree_and_title(edus, [], current_year=2026)
            self.assertFalse(ok, edus)

        # Current Emeritus rejected
        ok, code, _ = rules.evaluate_degree_and_title(
            [("Ph.D.", "1985", "Univ")],
            [("Professor Emeritus", "ME", "2020", None, "Univ")],
            current_year=2026,
        )
        self.assertFalse(ok)
        self.assertEqual("EMERITUS_IN_ORCID", code)

        # Confirmed PhD with Lecturer / Postdoc / Teaching Assistant rejected unconditionally
        for role in ("Lecturer", "Postdoctoral Researcher", "Post Doctoral Research Fellow", "Teaching Assistant", "Instructor"):
            ok, code, _ = rules.evaluate_degree_and_title(
                [("Ph.D.", "2019", "Univ")],
                [(role, "CS", "2022", None, "Univ")],
                current_year=2026,
            )
            self.assertFalse(ok, role)
            self.assertEqual("JUNIOR_ACADEMIC_TITLE", code)

        # Erkan DUMAN regression: PhD 2010 + Bachelor 1997-2001 + current Asst. Prof. rejected (over 10y / over 40)
        ok, code, _ = rules.evaluate_degree_and_title(
            [("phd", "2010", "Firat Univ", "2003"), ("master", "2003", "Firat Univ", "2001"), ("undergraduate", "2001", "Firat Univ", "1997")],
            [("Asst. Prof.", "CE", "2001", None, "Firat Univ")],
            current_year=2026,
        )
        self.assertFalse(ok)
        self.assertEqual("ASST_PROF_OVER_AGE_OR_TENURE", code)

        # Assistant Professor with PhD < 3 years ago rejected (Q16 requires 3y post-PhD)
        ok, code, _ = rules.evaluate_degree_and_title(
            [("Ph.D.", "2024", "Univ"), ("B.Sc.", "2019", "Univ")],
            [("Assistant Professor", "EE", "2024", None, "Univ")],
            current_year=2026,
        )
        self.assertFalse(ok)
        self.assertEqual("ASST_PROF_PHD_TOO_RECENT", code)

        # Assistant Professor with delayed PhD (PhD 2020, but Bachelor 2005 -> est age 43 >= 40) rejected
        ok, code, _ = rules.evaluate_degree_and_title(
            [("Ph.D.", "2020", "Univ"), ("B.Sc.", "2005", "Univ")],
            [("Assistant Professor", "EE", "2020", None, "Univ")],
            current_year=2026,
        )
        self.assertFalse(ok)
        self.assertEqual("ASST_PROF_OVER_AGE_OR_TENURE", code)

        # Young Assistant Professor (PhD 2020 = 6y ago, Bachelor 2014 -> est age 34 < 40) passes
        ok, code, _ = rules.evaluate_degree_and_title(
            [("Ph.D.", "2020", "Univ"), ("B.Sc.", "2014", "Univ")],
            [("Assistant Professor", "EE", "2020", None, "Univ")],
            current_year=2026,
        )
        self.assertTrue(ok)
        self.assertEqual("CONFIRMED_PHD_YOUNG_ASST_PROF", code)

        # Former Postdoc/Asst Prof who is now Associate Professor passes
        ok, code, _ = rules.evaluate_degree_and_title(
            [("Ph.D.", "2012", "Univ"), ("B.Sc.", "2007", "Univ")],
            [("Associate Professor", "EE", "2021", None, "Univ"), ("Assistant Professor", "EE", "2015", "2021", "Univ"), ("Postdoctoral Fellow", "EE", "2012", "2015", "Univ")],
            current_year=2026,
        )
        self.assertTrue(ok)
        self.assertEqual("CONFIRMED_PHD", code)

    def test_regional_webmail(self) -> None:
        for domain in ("yahoo.co.id", "yahoo.com.sg", "yahoo.co.jp", "NAVER.COM", "mail.ru"):
            self.assertTrue(rules.is_free_webmail("user@" + domain))
        self.assertFalse(rules.is_free_webmail("user@navercorp.com"))

    def test_validate_weekly_tag(self) -> None:
        self.assertEqual("202606W1", rules.validate_weekly_tag("202606W1"))
        self.assertEqual("202612W4", rules.validate_weekly_tag(" 202612W4 "))
        self.assertEqual("202701W5", rules.validate_weekly_tag("202701W5"))
        for bad in ("202600W1", "202613W1", "202606W0", "202606W6", "weekly_2026W06", ""):
            with self.assertRaises(ValueError):
                rules.validate_weekly_tag(bad)

    def test_schedule_group_places_africa_in_eurasia_africa_oceania(self) -> None:
        for country in ("DE", "ZA", "EG", "South Africa", "Africa", "JP", "AU", "KR"):
            self.assertEqual(rules.GROUP_EURASIA_AFRICA_OCEANIA, rules.classify_schedule_group(country))
        for country in ("US", "CA", "BR", "North America", "South America"):
            self.assertEqual(rules.GROUP_AMERICAS, rules.classify_schedule_group(country))
        configs = rules.build_dual_timezone_task_configs("202612W4", eurasia_cron="0 0 15-18 ? * TUE-THU")
        self.assertEqual(2, len(configs))
        self.assertIn("Africa", configs[0]["regions"])
        self.assertEqual(["202612W4"], configs[0]["tags"])
        self.assertEqual(["微软系邮箱", "curated_excluded"], configs[0]["excludeTags"])
        self.assertEqual("STEM", configs[0]["discipline"])
        self.assertFalse(configs[0]["autoEnabled"])
        self.assertEqual("0 0 15-18 ? * TUE-THU", configs[0]["cron"])
        self.assertEqual("0 0 21-23 ? * TUE-FRI", configs[1]["cron"])

    def test_global_holiday_calendar_and_cross_region_email_domain(self) -> None:
        tue_thu = (dt.date(2026, 12, 22), dt.date(2026, 12, 24))
        tue_fri = (dt.date(2026, 12, 22), dt.date(2026, 12, 25))

        # Christmas closure defers US, Europe, AU, ZA, and cross-region ethz.ch / nyu.edu
        for exp in (
            {"country": "US", "email": "a@mit.edu"},
            {"country": "DE", "email": "a@tum.de"},
            {"country": "AU", "email": "a@anu.edu.au"},
            {"country": "ZA", "email": "a@uj.ac.za"},
            {"country": "KR", "email": "minkim@ethz.ch"},
            {"country": "AE", "email": "ksa3@nyu.edu"},
        ):
            self.assertIsNotNone(rules.evaluate_holiday_conflict(exp, *tue_thu), exp)

        # Dec 22-24 allows JP, KR, SG, MY, IL, TR, SA, AE, EG
        for exp in (
            {"country": "JP", "email": "ykoizumi@mat.eng.osaka-u.ac.jp"},
            {"country": "KR", "email": "bskim@chungbuk.ac.kr"},
            {"country": "SG", "email": "gzlum@ntu.edu.sg"},
            {"country": "MY", "email": "kalam@um.edu.my"},
            {"country": "IL", "email": "yahave@cs.technion.ac.il"},
            {"country": "TR", "email": "mkuntoglu@selcuk.edu.tr"},
            {"country": "SA", "email": "sultanas@kfupm.edu.sa"},
            {"country": "AE", "email": "ainayat@sharjah.ac.ae"},
            {"country": "EG", "email": "prof@tanta.edu.eg"},
        ):
            self.assertIsNone(rules.evaluate_holiday_conflict(exp, *tue_thu), exp)

        # Dec 25 blocks KR/SG/MY 1-day Christmas holiday
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "KR", "email": "a@kaist.ac.kr"}, *tue_fri))
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "SG", "email": "a@ntu.edu.sg"}, *tue_fri))
        self.assertIsNone(rules.evaluate_holiday_conflict({"country": "JP", "email": "a@tohoku.ac.jp"}, *tue_fri))

        # Dec 30 blocks Japan Nenmatsu-Nenshi
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "JP", "email": "a@tohoku.ac.jp"}, dt.date(2026, 12, 29), dt.date(2026, 12, 30)))

        # Major floating holidays
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "SG", "email": "a@ntu.edu.sg"}, dt.date(2027, 2, 5), dt.date(2027, 2, 8)))
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "SA", "email": "a@kfupm.edu.sa"}, dt.date(2027, 3, 9), dt.date(2027, 3, 11)))
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "IL", "email": "a@technion.ac.il"}, dt.date(2026, 9, 20), dt.date(2026, 9, 22)))
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "US", "email": "a@mit.edu"}, dt.date(2026, 11, 25), dt.date(2026, 11, 27)))
        self.assertIsNotNone(rules.evaluate_holiday_conflict({"country": "SA", "email": "a@kfupm.edu.sa"}, dt.date(2026, 12, 25), dt.date(2026, 12, 25)))

    def test_safety_rules_catch_all_poison_pills_and_allow_valid(self) -> None:
        samples = [
            ({"displayName": "Zhao Zhang", "email": "cszzhang@gmail.com", "institution": "Hefei University of Technology"}, "MAINLAND_CHINA_TARGET"),
            ({"displayName": "Aamir Dean", "email": "a.dean@sustech.edu"}, "MAINLAND_CHINA_TARGET"),
            ({"displayName": "Ateeq Ur Rehman", "email": "202411144@gachon.ac.kr", "institution": "Gachon University", "institutionType": "education"}, "STUDENT_OR_ALUMNI_EMAIL"),
            ({"displayName": "Bowen Xu", "email": "bowenxu.2017@smu.edu.sg", "institution": "SMU", "institutionType": "education"}, "STUDENT_OR_ALUMNI_EMAIL"),
            ({"displayName": "Omar Mahmoud", "email": "omar@aggienetwork.com"}, "STUDENT_OR_ALUMNI_EMAIL"),
            ({"displayName": "Samuel R. Bowman", "email": "sambowman@anthropic.com", "institution": "Anthropic"}, "SENSITIVE_ORG_EMAIL"),
            ({"displayName": "Nasser Khalili", "email": "nasser_khalili@gsme.sharif.edu", "country": "IR"}, "SANCTIONED_JURISDICTION"),
            ({"displayName": "Rajesh Kumar", "email": "rkumar@iitd.ac.in", "country": "India"}, "INDIA_LOCATION_EXCLUDED"),
            ({"displayName": "Fahad Shahbaz Khan", "email": "muzammal.naseer@anu.edu.au", "institution": "ANU"}, "COAUTHOR_EMAIL_NAME_CONFLICT"),
            ({"displayName": "Terrence W. Deacon", "email": "deacon@berkeley.edu", "employment": "Professor Emeritus"}, "EMERITUS_OR_RETIRED_ROLE"),
            ({"displayName": "John Theory", "email": "john.theory@example.org", "researchFields": "Black Holes and Theoretical Physics", "expertProductionScore": 0}, "RND_LEGACY_THEORY_OR_HUMANITIES"),
        ]
        for expert, expected_code in samples:
            self.assertIn(expected_code, rules.evaluate_candidate_safety(expert), expert)

        self.assertEqual("JP", rules.canonical_country({"country": "Japan"}))
        self.assertEqual("KR", rules.canonical_country({"country": "South Korea"}))
        self.assertEqual("EG", rules.canonical_country({"country": "Egypt"}))
        polished = rules.polish_primary_research_field("Logic, programming, and type systems")
        self.assertNotIn("and and", polished.lower())
        self.assertEqual("Logic, programming, and type systems", polished)

    def test_person_admission_accepts_legacy_not_discovery_unknown_only(self) -> None:
        class StubClient:
            def __init__(self, member):
                self.member = member

            def request_json(self, method, path, body=None):
                return {"conflicts": [], "members": [self.member]}

        legacy_member = {
            "docId": "0000-0001", "contactId": None, "stale": False,
            "admissionStatus": "UNKNOWN", "evidenceSource": None,
        }
        self.assertEqual((True, "NOT_DISCOVERY"), exporter._check_person_admitted(StubClient(legacy_member), "0000-0001", is_discovery=False))
        self.assertEqual((False, "admissionStatus=UNKNOWN"), exporter._check_person_admitted(StubClient(legacy_member), "0000-0001", is_discovery=True))
        disc_member = {
            "docId": "EMAIL-1", "contactId": None, "stale": False,
            "admissionStatus": "UNKNOWN", "evidenceSource": "PAPER_FULLTEXT",
        }
        self.assertEqual((False, "admissionStatus=UNKNOWN"), exporter._check_person_admitted(StubClient(disc_member), "EMAIL-1", is_discovery=False))

        valid = {
            "displayName": "Matthias Wählisch",
            "email": "m.waehlisch@tu-dresden.de",
            "institution": "TU Dresden",
            "institutionType": "education",
            "employment": "Professor",
            "researchFields": "Power Electronics, HVDC Systems",
            "expertProductionScore": 15,
        }
        self.assertEqual([], rules.evaluate_candidate_safety(valid))

    def test_xlsx_export_roundtrip_never_excludes_holiday_deferred(self) -> None:
        candidates = [
            {
                "orcidId": "O1", "esDocId": "D1", "displayName": "Yuichiro Koizumi", "email": "ykoizumi@mat.eng.osaka-u.ac.jp",
                "country": "JP", "institution": "Osaka University", "citationCount": 11022, "expertProductionScore": 20,
                "expertType": "ACADEMIC_RND", "researchFields": "Intermetallics and Advanced Alloy Properties, Additive Manufacturing",
            },
            {
                "orcidId": "O2", "esDocId": "D2", "displayName": "Zian Qin", "email": "z.qin-2@tudelft.nl",
                "country": "NL", "institution": "TU Delft", "citationCount": 5590, "expertProductionScore": 20,
                "expertType": "ACADEMIC_RND", "researchFields": "Advanced DC-DC Converters, HVDC Systems",
            },
            {
                "orcidId": "O3", "esDocId": "D3", "displayName": "Free Mail Expert", "email": "free.expert@yahoo.com",
                "country": "KR", "institution": "Test Univ", "citationCount": 3000, "expertProductionScore": 20,
                "expertType": "ACADEMIC_RND", "researchFields": "Control Systems",
            },
            {
                "orcidId": "O4", "esDocId": "D4", "displayName": "Samuel R. Bowman", "email": "sambowman@anthropic.com",
                "country": "US", "institution": "Anthropic", "citationCount": 82786, "expertProductionScore": 0,
                "expertType": "ACADEMIC_RND", "researchFields": "Topic Modeling",
            },
        ]
        snapshot = exporter.build_shortlist_snapshot(
            "202612W4",
            candidates,
            diagnostics={},
            send_start=dt.date(2026, 12, 22),
            send_end=dt.date(2026, 12, 24),
            target_a=10,
            target_b=10,
            min_citations_a=1000,
        )
        self.assertEqual(1, snapshot["summary"]["tierA"])
        self.assertEqual(1, snapshot["summary"]["tierB"])
        self.assertEqual(1, snapshot["summary"]["tierH"])
        self.assertEqual(1, snapshot["summary"]["tierX"])
        self.assertEqual(["D2"], [x["docId"] for x in snapshot["holidayDeferred"]])

        with tempfile.TemporaryDirectory() as tmp:
            xlsx = pathlib.Path(tmp) / "202612W4_review.xlsx"
            exporter.write_review_workbook(snapshot, xlsx)

            wb = load_workbook(xlsx)
            self.assertEqual(["Tier_A_本周必发", "Tier_B_备选递补", "Tier_H_节假日顺延", "Tier_X_拦截名单"], wb.sheetnames)
            wb["Tier_A_本周必发"].cell(row=2, column=12, value="additive manufacturing and high-temperature alloys")
            wb.save(xlsx)

            plan = applier.resolve_execution_plan(snapshot, xlsx_path=xlsx)
            self.assertEqual(["D1"], [x["docId"] for x in plan["approved"]])
            self.assertEqual(["D2"], [x["docId"] for x in plan["holidayDeferred"]])
            self.assertEqual(["D4"], [x["docId"] for x in plan["rejected"]])
            self.assertEqual("additive manufacturing and high-temperature alloys", plan["overrides"][0]["primaryResearchField"])

            dry_client = RecordingClient()
            dry_report = applier.apply_plan(dry_client, plan, apply=False, sync_configs=True, disable_config_id=7)
            self.assertEqual("DRY_RUN", dry_report["mode"])
            self.assertEqual([], dry_client.calls)

            apply_client = RecordingClient()
            report = applier.apply_plan(apply_client, plan, apply=True, sync_configs=True, enable_schedule=False, disable_config_id=7)
            self.assertEqual("APPLY", report["mode"])
            self.assertEqual(1, report["weeklyTagged"])
            self.assertEqual(1, report["holidayDeferredCount"])
            self.assertEqual(0, report["excludedTagged"])
            configs = [body for method, path, body in apply_client.calls
                       if method == "POST" and path == "/api/mail/batch-send/configs"]
            self.assertEqual(1, len(configs))
            self.assertEqual("0 0 13-20 ? * TUE-THU", configs[0]["cron"])
            self.assertEqual(65, configs[0]["roundSize"])
            self.assertFalse(configs[0]["autoEnabled"])
            # Crucial: D2 (holiday deferred) MUST NOT receive curated_excluded tag
            tagged_excluded_ids = [
                body["orcidId"]
                for method, path, body in apply_client.calls
                if method == "POST" and path == "/api/experts/tags/add" and body["tag"] == "curated_excluded"
            ]
            self.assertEqual([], tagged_excluded_ids)
            self.assertEqual(rules.RECOMMENDED_POOL_BUFFER_MULTIPLIER, snapshot["sizingGuidance"]["recommendedPoolMultiplier"])

    def test_pool_readiness_and_prune_cached_rejected(self) -> None:
        self.assertEqual(468, rules.recommended_eligible_pool_size(260, ["deliverable", "unknown"]))
        self.assertEqual(312, rules.recommended_eligible_pool_size(260, ["deliverable", "unknown", "risky"]))

        class DiagnosticsStubClient:
            def __init__(self) -> None:
                self.calls = []
                self.diag_calls = 0

            def request_json(self, method, path, body=None):
                self.calls.append((method, path, body))
                if method == "GET" and path.startswith("/api/experts/template-overrides"):
                    return {"version": 1, "values": {}, "original": {"researchFields": "Robotics"}}
                if method == "POST" and path == "/api/mail/batch-send/recipient-diagnostics":
                    self.diag_calls += 1
                    if self.diag_calls == 1:
                        return {
                            "baseline": 100,
                            "excludedUnique": 99,
                            "eligibleBeforeLiveVerification": 1,
                            "awaitingVerification": 1,
                            "reasonHits": [{"reasonKey": "EMAIL_VERIFICATION_REJECTED", "count": 50}],
                            "recipients": [
                                {"docId": "D1", "status": "OK", "eligible": True, "verificationPhase": "AWAITING_VERIFICATION"},
                                {"docId": "D2", "status": "OK", "eligible": False, "verificationPhase": "CACHED_REJECTED"},
                            ],
                        }
                    return {
                        "baseline": 99,
                        "excludedUnique": 98,
                        "eligibleBeforeLiveVerification": 1,
                        "awaitingVerification": 1,
                        "reasonHits": [{"reasonKey": "EMAIL_VERIFICATION_REJECTED", "count": 49}],
                        "recipients": [
                            {"docId": "D1", "status": "OK", "eligible": True, "verificationPhase": "AWAITING_VERIFICATION"},
                        ],
                    }
                return {"success": True}

        plan = {
            "weeklyTag": "202612W4",
            "approved": [
                {"seq": 1, "docId": "D1", "orcidId": "O1"},
                {"seq": 2, "docId": "D2", "orcidId": "O2"},
            ],
            "holidayDeferred": [],
            "rejected": [],
            "overrides": [],
            "configs": rules.build_dual_timezone_task_configs("202612W4")[:1],
        }
        client = DiagnosticsStubClient()
        report = applier.apply_plan(
            client,
            plan,
            apply=True,
            prune_cached_rejected=True,
            target_sends=100,
        )
        self.assertEqual(1, report["prunedIneligibleCount"])
        self.assertEqual(1, report["poolReadiness"]["eligibleBeforeLiveVerification"])
        self.assertEqual(49, report["poolReadiness"]["cachedRejectedCount"])
        self.assertEqual(179, report["poolReadiness"]["shortfall"])
        removed = [
            body["orcidId"]
            for method, path, body in client.calls
            if method == "POST" and path == "/api/experts/tags/remove"
        ]
        self.assertEqual(["O2"], removed)


if __name__ == "__main__":
    unittest.main()
