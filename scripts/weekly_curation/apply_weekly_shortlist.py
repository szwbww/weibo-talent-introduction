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
    return mailbox_bot._require_client(path)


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

            if decision == "APPROVE" and (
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


def apply_plan(
    client: Any,
    plan: Dict[str, Any],
    *,
    apply: bool = False,
    sync_configs: bool = False,
    enable_schedule: bool = False,
    disable_config_id: Optional[int] = None,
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

    return report


def _parse_exclude_seq(raw: str) -> Set[int]:
    if not raw.strip():
        return set()
    return {int(part.strip()) for part in raw.split(",") if part.strip()}


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Apply confirmed weekly shortlist (dry-run by default).")
    parser.add_argument("--snapshot", required=True, help="Path to <YYYYMMWn>_snapshot.json")
    parser.add_argument("--from-xlsx", default=None, help="Optional user-edited <YYYYMMWn>_review.xlsx")
    parser.add_argument("--exclude-seq", default="", help="Comma-separated seq numbers to exclude")
    parser.add_argument("--apply", action="store_true", help="Actually perform writes; default is dry-run")
    parser.add_argument("--sync-configs", action="store_true", help="Create/update dual-timezone batch configs")
    parser.add_argument("--enable-schedule", action="store_true", help="Set autoEnabled=true when syncing configs")
    parser.add_argument("--disable-config-id", type=int, default=None, help="Optional legacy config id to disable")
    parser.add_argument("--env-file", default=None)
    return parser.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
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
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
