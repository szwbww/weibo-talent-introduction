#!/usr/bin/env python3
"""Apply a confirmed weekly curated shortlist (dry-run by default)."""

from __future__ import annotations

import argparse
import json
import pathlib
import sys
import urllib.parse
from typing import Any, Dict, List, Optional, Set, Tuple

from openpyxl import load_workbook

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
sys.path.insert(0, str(SCRIPT_DIR))
sys.path.insert(0, str(REPO_ROOT / ".agents/skills/qingfei-expert-reply/scripts"))

import curation_rules as rules  # noqa: E402


def _load_client(env_file: Optional[str]):
    import mailbox_bot

    path = env_file or str(REPO_ROOT / ".agents/skills/qingfei-expert-reply/scripts/.env.mailbot")
    client = mailbox_bot._require_client(path)
    if hasattr(client, "timeout"):
        client.timeout = max(int(getattr(client, "timeout") or 30), 90)
    return client


def _read_xlsx_sheet_decisions(xlsx_path: pathlib.Path, sheet_name: str) -> Dict[int, Dict[str, Any]]:
    wb = load_workbook(xlsx_path, data_only=True)
    try:
        if sheet_name not in wb.sheetnames:
            return {}
        ws = wb[sheet_name]
        rows = list(ws.iter_rows(values_only=True))
        if not rows:
            return {}
        headers = [str(h or "").strip() for h in rows[0]]
        index = {name: i for i, name in enumerate(headers)}
        seq_col = index.get("序号(seq)", 0)
        dec_col = index.get("审核决定(APPROVE/SKIP/DEFER_HOLIDAY)", index.get("审核决定(APPROVE/SKIP)", 1))
        ovr_col = index.get("入信方向覆写(overridePrimaryResearchField)", 11)
        parsed: Dict[int, Dict[str, Any]] = {}
        for row in rows[1:]:
            if not row or row[seq_col] is None:
                continue
            seq = int(row[seq_col])
            decision = str(row[dec_col] or "").strip().upper()
            override = str(row[ovr_col] or "").strip()
            parsed[seq] = {"decision": decision, "overridePrimaryResearchField": override}
        return parsed
    finally:
        wb.close()


def resolve_execution_plan(
    snapshot: Dict[str, Any],
    xlsx_path: Optional[pathlib.Path] = None,
    exclude_seqs: Optional[Set[int]] = None,
) -> Dict[str, Any]:
    """Merge snapshot with optional user-edited Excel workbook and --exclude-seq."""
    tag = rules.validate_weekly_tag(snapshot["weeklyTag"])
    excluded_ids = set(exclude_seqs or set())

    all_a = list(snapshot.get("tierA") or [])
    all_b = list(snapshot.get("tierB") or [])
    all_h = list(snapshot.get("holidayDeferred") or [])
    all_x = list(snapshot.get("tierX") or [])

    if xlsx_path is not None:
        edits_a = _read_xlsx_sheet_decisions(xlsx_path, "Tier_A_本周必发")
        edits_b = _read_xlsx_sheet_decisions(xlsx_path, "Tier_B_备选递补")
        edits_h = _read_xlsx_sheet_decisions(xlsx_path, "Tier_H_节假日顺延")
        edits_x = _read_xlsx_sheet_decisions(xlsx_path, "Tier_X_拦截名单")
    else:
        edits_a = None
        edits_b = None
        edits_h = None
        edits_x = None

    approved: List[Dict[str, Any]] = []
    holiday_deferred: List[Dict[str, Any]] = []
    rejected: List[Dict[str, Any]] = []

    def handle_tier(
        items: List[Dict[str, Any]],
        edits: Optional[Dict[int, Dict[str, Any]]],
        default_approve: bool,
        default_reject_on_skip: bool,
        is_holiday_tier: bool = False,
    ) -> None:
        for orig in items:
            seq = int(orig["seq"])
            item = dict(orig)
            if seq in excluded_ids:
                if is_holiday_tier:
                    holiday_deferred.append(item)
                else:
                    rejected.append(item)
                continue
            if edits is not None:
                # If the user deleted the row from Excel, treat as skipped/excluded for Tier A only
                if seq not in edits:
                    if default_approve:
                        rejected.append(item)
                    elif is_holiday_tier:
                        holiday_deferred.append(item)
                    continue
                edit = edits[seq]
                if edit["overridePrimaryResearchField"]:
                    item["overridePrimaryResearchField"] = edit["overridePrimaryResearchField"]
                default_dec = "APPROVE" if default_approve else ("DEFER_HOLIDAY" if is_holiday_tier else "SKIP")
                decision = edit["decision"] or default_dec
            else:
                default_dec = "APPROVE" if default_approve else ("DEFER_HOLIDAY" if is_holiday_tier else "SKIP")
                decision = str(item.get("decision") or default_dec).upper()

            if decision == "APPROVE" and rules.has_manual_negative_tag(item.get("tags")):
                item["decision"] = "SKIP"
                item["reasonCodes"] = ["MANUAL_NEGATIVE_TAG"]
                rejected.append(item)
            elif decision == "APPROVE" and (
                rules.has_math_primary_field(item.get("originalResearchFields"))
                or rules.has_math_department(item.get("institutionClue"))
            ):
                item["decision"] = "SKIP"
                item["reasonCodes"] = ["MATH_PRIMARY_FIELD"]
                rejected.append(item)
            elif decision == "APPROVE" and rules.detect_non_target_discipline(
                item.get("originalResearchFields"), item.get("institutionClue")
            ):
                item["decision"] = "SKIP"
                item["reasonCodes"] = ["NON_TARGET_DISCIPLINE"]
                rejected.append(item)
            elif decision == "APPROVE" and not rules.matches_target_industrial_discipline(
                item.get("originalResearchFields")
            ):
                item["decision"] = "SKIP"
                item["reasonCodes"] = ["OUTSIDE_TARGET_WHITELIST"]
                rejected.append(item)
            elif decision == "APPROVE":
                approved.append(item)
            elif is_holiday_tier or decision == "DEFER_HOLIDAY":
                holiday_deferred.append(item)
            elif decision == "SKIP" and default_reject_on_skip:
                rejected.append(item)

    handle_tier(all_a, edits_a, default_approve=True, default_reject_on_skip=True)
    handle_tier(all_b, edits_b, default_approve=False, default_reject_on_skip=False)
    # Tier_H MUST NEVER be tagged curated_excluded unless manually moved out
    handle_tier(all_h, edits_h, default_approve=False, default_reject_on_skip=False, is_holiday_tier=True)
    handle_tier(all_x, edits_x, default_approve=False, default_reject_on_skip=True)

    overrides = [
        {
            "orcidId": item["orcidId"],
            "docId": item["docId"],
            "displayName": item.get("displayName", ""),
            "originalResearchFields": item["originalResearchFields"].strip(),
            "primaryResearchField": item["overridePrimaryResearchField"].strip(),
        }
        for item in approved
        if (item.get("overridePrimaryResearchField") or "").strip()
        and (item.get("overridePrimaryResearchField") or "").strip() != (item.get("originalResearchFields") or "").strip()
    ]

    window = snapshot.get("sendWindow") or {}
    schedule = {}
    if window.get("recommendedEurasiaCron"):
        schedule["eurasia_cron"] = window["recommendedEurasiaCron"]
    if window.get("recommendedEurasiaRoundSize"):
        schedule["eurasia_round_size"] = window["recommendedEurasiaRoundSize"]
    configs = rules.build_dual_timezone_task_configs(
        tag, template_id=int(snapshot.get("templateId") or 13), **schedule
    )
    if not any(item.get("scheduleGroup") == rules.GROUP_AMERICAS for item in approved):
        configs = configs[:1]
    return {
        "configs": configs,
        "weeklyTag": tag,
        "excludeTag": rules.EXCLUDED_TAG,
        "approved": approved,
        "holidayDeferred": holiday_deferred,
        "rejected": rejected,
        "overrides": overrides,
        "templateId": int(snapshot.get("templateId") or 13),
    }


def _snapshot_from_config(cfg: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "mailType": cfg.get("mailType") or "INTRODUCTION",
        "funnelLevel": cfg.get("funnelLevel") or "CANDIDATE",
        "tags": list(cfg.get("tags") or []),
        "excludeTags": list(cfg.get("excludeTags") or []),
        "regions": list(cfg.get("regions") or []),
        "emailDomains": list(cfg.get("emailDomains") or []),
        "discipline": cfg.get("discipline"),
        "operatorStatuses": list(cfg.get("operatorStatuses") or ["NOT_CONTACTED"]),
        "expertTypes": list(cfg.get("expertTypes") or list(rules.DEFAULT_EXPERT_TYPES)),
        "senderAccountCodes": list(cfg.get("senderAccountCodes") or list(rules.DEFAULT_SENDER_ACCOUNTS)),
        "templateId": int(cfg.get("templateId") or 13),
        "gateFilterEnabled": bool(cfg.get("gateFilterEnabled", True)),
        "researchDirectionFilter": cfg.get("researchDirectionFilter") or "PRESENT",
        "emailVerificationEnabled": bool(cfg.get("emailVerificationEnabled", True)),
        "excludeVerifiedUnavailableEmails": bool(cfg.get("excludeVerifiedUnavailableEmails", True)),
        "emailVerificationAllowedStates": list(cfg.get("emailVerificationAllowedStates") or list(rules.DEFAULT_ALLOWED_STATES)),
        "roundSize": int(cfg.get("roundSize") or 65),
        "roundsPerRun": int(cfg.get("roundsPerRun") or 1),
    }


def diagnose_pool_readiness(
    client: Any,
    config_or_snapshot: Dict[str, Any],
    *,
    doc_ids: Optional[List[str]] = None,
    target_sends: Optional[int] = None,
    config_id: Optional[int] = None,
) -> Dict[str, Any]:
    """Read-only readiness check via POST /api/mail/batch-send/recipient-diagnostics.

    NEVER uses ES NOT_CONTACTED counts to estimate remaining sendable capacity.
    """
    snapshot = _snapshot_from_config(config_or_snapshot)
    tags = snapshot.get("tags") or []
    if not tags:
        raise ValueError("diagnose_pool_readiness requires non-empty snapshot.tags to avoid full-index scans")

    probe_ids = [d for d in (doc_ids or []) if d]
    if not probe_ids:
        qs = urllib.parse.urlencode({"level": snapshot["funnelLevel"], "tag": tags[0], "size": 1, "from": 0})
        resp = client.request_json("GET", f"/api/experts?{qs}") or {}
        experts = resp.get("experts") or []
        if experts:
            first_id = experts[0].get("esDocId") or experts[0].get("orcidId")
            if first_id:
                probe_ids = [first_id]
    if not probe_ids:
        return {
            "weeklyTag": tags[0],
            "baseline": 0,
            "excludedUnique": 0,
            "eligibleBeforeLiveVerification": 0,
            "awaitingVerification": 0,
            "cachedRejectedCount": 0,
            "estimatedSends": 0,
            "recommendedEligibleForTarget": rules.recommended_eligible_pool_size(
                target_sends or 0, snapshot["emailVerificationAllowedStates"]
            ),
            "shortfall": rules.recommended_eligible_pool_size(
                target_sends or 0, snapshot["emailVerificationAllowedStates"]
            ),
            "ineligibleDocIds": [],
            "cachedRejectedDocIds": [],
            "reasonHits": [],
            "recentZeroSendRuns": [],
        }

    summary_resp: Dict[str, Any] = {}
    ineligible_doc_ids: List[str] = []
    cached_rejected_doc_ids: List[str] = []
    for start in range(0, len(probe_ids), 200):
        chunk = probe_ids[start : start + 200]
        resp = client.request_json(
            "POST",
            "/api/mail/batch-send/recipient-diagnostics",
            {"snapshot": snapshot, "docIds": chunk},
        ) or {}
        if not summary_resp:
            summary_resp = resp
        for rec in (resp.get("recipients") or []):
            did = rec.get("docId")
            if not did:
                continue
            vp = rec.get("verificationPhase")
            if vp == "CACHED_REJECTED":
                cached_rejected_doc_ids.append(did)
            if not rec.get("eligible") or vp == "CACHED_REJECTED":
                ineligible_doc_ids.append(did)

    reason_hits = summary_resp.get("reasonHits") or []
    cached_rej_total = next(
        (int(h.get("count") or 0) for h in reason_hits if h.get("reasonKey") == "EMAIL_VERIFICATION_REJECTED"),
        0,
    )
    eligible = int(summary_resp.get("eligibleBeforeLiveVerification") or 0)
    awaiting = int(summary_resp.get("awaitingVerification") or 0)
    allowed_states = snapshot["emailVerificationAllowedStates"]
    pass_rate = rules.EMPIRICAL_LIVE_VERIFICATION_PASS_RATE if "risky" not in {s.lower() for s in allowed_states} else 0.85
    est_sends = int(round(eligible * pass_rate))
    rec_pool = rules.recommended_eligible_pool_size(target_sends or 0, allowed_states)

    recent_zero_runs: List[Dict[str, Any]] = []
    if config_id is not None:
        execs = client.request_json("GET", f"/api/mail/batch-send/configs/{int(config_id)}/executions?limit=6") or []
        for ex in execs:
            eid = ex.get("executionId") or ex.get("id")
            if not eid:
                continue
            detail = client.request_json("GET", f"/api/mail/batch-send/configs/{int(config_id)}/executions/{eid}") or {}
            if int(detail.get("success") or 0) == 0:
                recent_zero_runs.append({
                    "executionId": eid,
                    "startedAt": detail.get("startedAt"),
                    "target": detail.get("target"),
                    "skipped": detail.get("skipped"),
                    "skippedReasons": detail.get("skippedReasons") or {},
                })

    return {
        "weeklyTag": tags[0],
        "baseline": int(summary_resp.get("baseline") or 0),
        "excludedUnique": int(summary_resp.get("excludedUnique") or 0),
        "eligibleBeforeLiveVerification": eligible,
        "awaitingVerification": awaiting,
        "cachedRejectedCount": cached_rej_total,
        "estimatedSends": est_sends,
        "recommendedEligibleForTarget": rec_pool,
        "shortfall": max(0, rec_pool - eligible) if target_sends else 0,
        "ineligibleDocIds": ineligible_doc_ids if doc_ids else [],
        "cachedRejectedDocIds": cached_rejected_doc_ids if doc_ids else [],
        "reasonHits": [{"reasonKey": h.get("reasonKey"), "count": h.get("count")} for h in reason_hits],
        "recentZeroSendRuns": recent_zero_runs,
    }


def apply_plan(
    client: Any,
    plan: Dict[str, Any],
    *,
    apply: bool = False,
    sync_configs: bool = False,
    enable_schedule: bool = False,
    disable_config_id: Optional[int] = None,
    check_readiness: bool = False,
    prune_cached_rejected: bool = False,
    target_sends: Optional[int] = None,
) -> Dict[str, Any]:
    """Execute plan against backend API; strictly read-only when apply=False."""
    tag = plan["weeklyTag"]
    desired_configs = []
    if sync_configs:
        desired_configs = [dict(config, autoEnabled=enable_schedule) for config in plan["configs"]]
    report: Dict[str, Any] = {
        "mode": "APPLY" if apply else "DRY_RUN",
        "weeklyTag": tag,
        "approvedCount": len(plan["approved"]),
        "holidayDeferredCount": len(plan.get("holidayDeferred") or []),
        "rejectedCount": len(plan["rejected"]),
        "overrideCount": len(plan["overrides"]),
        "configsPreview": desired_configs,
        "syncConfigs": bool(sync_configs),
        "enableSchedule": bool(enable_schedule),
        "disableConfigId": disable_config_id,
        "overridesUpdated": 0,
        "weeklyTagged": 0,
        "excludedTagged": 0,
        "configsSynced": [],
        "disabledConfig": None,
    }
    if not apply:
        return report

    # 1) Override primaryResearchField via GET -> PUT with optimistic expectedVersion
    for ov in plan["overrides"]:
        expert_id = ov["orcidId"]
        qs = urllib.parse.urlencode({"expertId": expert_id, "level": "CANDIDATE"})
        current = client.request_json("GET", f"/api/experts/template-overrides?{qs}") or {}
        version = int(current.get("version") or 0)
        values = dict(current.get("values") or {})
        if values.get("primaryResearchField"):
            continue
        original = (current.get("original") or {}).get("researchFields")
        if (original or "").strip() != ov["originalResearchFields"]:
            raise ValueError(f"研究方向已变更，请重新审核 {expert_id}")
        values["primaryResearchField"] = ov["primaryResearchField"]
        client.request_json(
            "PUT",
            "/api/experts/template-overrides",
            {
                "expertId": expert_id,
                "level": "CANDIDATE",
                "expectedVersion": version,
                "values": values,
            },
        )
        report["overridesUpdated"] += 1

    # A weekly skip does not establish permanent ineligibility.
    for item in plan["approved"]:
        result = client.request_json(
            "POST",
            "/api/experts/tags/add",
            {"orcidId": item["orcidId"], "tag": tag, "level": "CANDIDATE"},
        )
        if not result or result.get("success") is not True:
            raise RuntimeError(f"周标签写入失败，序号 {item['seq']}")
        report["weeklyTagged"] += 1

    if sync_configs:
        existing_list = client.request_json("GET", "/api/mail/batch-send/configs") or []
        by_name = {c.get("configName"): c for c in existing_list if c.get("configName")}
        for desired in desired_configs:
            existing = by_name.get(desired["configName"])
            if existing and existing.get("id") is not None:
                cfg_id = existing["id"]
                update_body = {k: v for k, v in desired.items() if k != "mailType"}
                client.request_json("PUT", f"/api/mail/batch-send/configs/{cfg_id}", update_body)
                report["configsSynced"].append({"action": "UPDATED", "id": cfg_id, "configName": desired["configName"]})
            else:
                create_body = {k: v for k, v in desired.items() if k != "mailType"}
                created = client.request_json("POST", "/api/mail/batch-send/configs", create_body) or {}
                report["configsSynced"].append({"action": "CREATED", "id": created.get("id"), "configName": desired["configName"]})

    # 4) Optionally disable legacy scheduled task (e.g. #7)
    if disable_config_id is not None:
        client.request_json(
            "PATCH",
            f"/api/mail/batch-send/configs/{int(disable_config_id)}/enabled",
            {"enabled": False},
        )
        report["disabledConfig"] = int(disable_config_id)

    # 5) Optionally verify real sendable pool via recipient-diagnostics (and prune CACHED_REJECTED)
    if (check_readiness or prune_cached_rejected) and plan.get("configs"):
        tagged_ids = [item.get("docId") or item.get("orcidId") for item in plan["approved"] if item.get("docId") or item.get("orcidId")]
        orcid_by_doc = {
            (item.get("docId") or item.get("orcidId")): item.get("orcidId")
            for item in plan["approved"]
            if item.get("docId") or item.get("orcidId")
        }
        readiness = diagnose_pool_readiness(
            client,
            plan["configs"][0],
            doc_ids=tagged_ids,
            target_sends=target_sends,
        )
        pruned: List[str] = []
        if prune_cached_rejected and readiness.get("ineligibleDocIds"):
            for did in readiness["ineligibleDocIds"]:
                oid = orcid_by_doc.get(did) or did
                client.request_json(
                    "POST",
                    "/api/experts/tags/remove",
                    {"orcidId": oid, "tag": tag, "level": "CANDIDATE"},
                )
                pruned.append(did)
            remaining_ids = [d for d in tagged_ids if d not in set(pruned)]
            if remaining_ids:
                readiness = diagnose_pool_readiness(
                    client,
                    plan["configs"][0],
                    doc_ids=remaining_ids[:1],
                    target_sends=target_sends,
                )
        report["prunedIneligibleCount"] = len(pruned)
        report["poolReadiness"] = readiness

    return report


def _parse_exclude_seq(raw: str) -> Set[int]:
    if not raw.strip():
        return set()
    return {int(part.strip()) for part in raw.split(",") if part.strip()}


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Apply confirmed weekly shortlist (dry-run by default).")
    parser.add_argument("--snapshot", default=None, help="Path to <YYYYMMWn>_snapshot.json")
    parser.add_argument("--from-xlsx", default=None, help="Optional user-edited <YYYYMMWn>_review.xlsx")
    parser.add_argument("--exclude-seq", default="", help="Comma-separated seq numbers to exclude")
    parser.add_argument("--apply", action="store_true", help="Actually perform writes; default is dry-run")
    parser.add_argument("--sync-configs", action="store_true", help="Create/update dual-timezone batch configs")
    parser.add_argument("--enable-schedule", action="store_true", help="Set autoEnabled=true when syncing configs")
    parser.add_argument("--disable-config-id", type=int, default=None, help="Optional legacy config id to disable")
    parser.add_argument("--check-readiness", action="store_true", help="Run recipient-diagnostics readiness check")
    parser.add_argument("--prune-cached-rejected", action="store_true", help="After tagging, untag newly added CACHED_REJECTED/ineligible docs")
    parser.add_argument("--config-id", type=int, default=None, help="Config id for standalone --check-readiness")
    parser.add_argument("--weekly-tag", default=None, help="Weekly tag for standalone --check-readiness without --config-id")
    parser.add_argument("--target-sends", type=int, default=None, help="Target send count to compare against 1.8x pool guidance")
    parser.add_argument("--env-file", default=None)
    return parser.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    if args.check_readiness and not args.snapshot:
        client = _load_client(args.env_file)
        if args.config_id is not None:
            cfg = client.request_json("GET", f"/api/mail/batch-send/configs/{int(args.config_id)}") or {}
            report = diagnose_pool_readiness(
                client,
                cfg,
                target_sends=args.target_sends,
                config_id=args.config_id,
            )
        elif args.weekly_tag:
            cfg = rules.build_dual_timezone_task_configs(args.weekly_tag)[0]
            report = diagnose_pool_readiness(client, cfg, target_sends=args.target_sends)
        else:
            raise SystemExit("--check-readiness without --snapshot requires --config-id or --weekly-tag")
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0

    if not args.snapshot:
        raise SystemExit("--snapshot is required unless using standalone --check-readiness")

    snapshot = json.loads(pathlib.Path(args.snapshot).read_text(encoding="utf-8"))
    xlsx_path = pathlib.Path(args.from_xlsx) if args.from_xlsx else None
    plan = resolve_execution_plan(snapshot, xlsx_path=xlsx_path, exclude_seqs=_parse_exclude_seq(args.exclude_seq))
    client = _load_client(args.env_file) if args.apply else None
    report = apply_plan(
        client,
        plan,
        apply=args.apply,
        sync_configs=args.sync_configs,
        enable_schedule=args.enable_schedule,
        disable_config_id=args.disable_config_id,
        check_readiness=args.check_readiness,
        prune_cached_rejected=args.prune_cached_rejected,
        target_sends=args.target_sends,
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
