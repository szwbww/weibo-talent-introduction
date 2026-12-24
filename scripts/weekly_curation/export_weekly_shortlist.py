#!/usr/bin/env python3
"""Read-only exporter for weekly curated outreach shortlist with global holiday deferral."""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import datetime as dt
import json
import pathlib
import sys
import time
import urllib.parse
from typing import Any, Dict, List, Optional, Set, Tuple

from openpyxl import Workbook
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
sys.path.insert(0, str(SCRIPT_DIR))
sys.path.insert(0, str(REPO_ROOT / ".agents/skills/qingfei-expert-reply/scripts"))

import curation_rules as rules  # noqa: E402

REVIEW_HEADERS = [
    "序号(seq)",
    "审核决定(APPROVE/SKIP/DEFER_HOLIDAY)",
    "专家姓名",
    "收件邮箱",
    "国家/地区",
    "发送场次",
    "机构与职称线索",
    "引用量",
    "工程分",
    "研发类型",
    "原研究方向",
    "入信方向覆写(overridePrimaryResearchField)",
    "核验说明/节假日原因",
    "docId",
    "orcidId",
]

ALL_TARGET_REGIONS = [
    "Europe",
    "Africa",
    "Asia (Japan & Korea)",
    "Asia (Other)",
    "Oceania",
    "North America",
    "South America",
]

_REGION_FETCH_WEIGHTS = {
    "Asia (Japan & Korea)": 3000,
    "Asia (Other)": 6500,
    "Africa": 2000,
    "Europe": 4000,
    "North America": 3000,
    "South America": 2000,
    "Oceania": 1500,
}


def _load_client(env_file: Optional[str]):
    import mailbox_bot

    path = env_file or str(REPO_ROOT / ".agents/skills/qingfei-expert-reply/scripts/.env.mailbot")
    client = mailbox_bot._require_client(path)
    if hasattr(client, "timeout"):
        client.timeout = max(int(getattr(client, "timeout") or 30), 90)
    return client


def _get_json_with_retry(client: Any, url: str, retries: int = 3, base_delay: float = 2.0) -> Any:
    last_exc: Optional[Exception] = None
    for attempt in range(retries):
        try:
            return client.request_json("GET", url) or {}
        except Exception as exc:
            last_exc = exc
            if attempt + 1 < retries:
                time.sleep(base_delay * (2 ** attempt))
    if last_exc is not None:
        raise last_exc
    return {}


def _fetch_region_candidates(
    client: Any,
    region: str,
    target_size: int,
    page_delay: float = 1.5,
) -> List[Dict[str, Any]]:
    collected: List[Dict[str, Any]] = []
    offset = 0
    page_size = min(500, max(1, target_size))
    while len(collected) < target_size:
        batch_size = min(page_size, target_size - len(collected))
        params = urllib.parse.urlencode({
            "level": "CANDIDATE",
            "operatorStatus": "NOT_CONTACTED",
            "region": region,
            "discipline": "STEM",
            "sortBy": "quality",
            "size": batch_size,
            "from": offset,
        })
        resp = _get_json_with_retry(client, f"/api/experts?{params}")
        experts = resp.get("experts") or []
        if not experts:
            break
        collected.extend(experts)
        print(
            f"[fetch] region={region} offset={offset} got={len(experts)} totalHits={resp.get('totalHits')}",
            file=sys.stderr,
            flush=True,
        )
        if len(experts) < batch_size:
            break
        offset += len(experts)
        if len(collected) < target_size:
            time.sleep(page_delay)
    return collected


def _allocate_region_quotas(active_regions: List[str], fetch_size: int) -> Dict[str, int]:
    if not active_regions:
        return {}
    total_weight = sum(_REGION_FETCH_WEIGHTS.get(r, 2000) for r in active_regions)
    quotas: Dict[str, int] = {}
    for r in active_regions:
        raw = int(round(fetch_size * (_REGION_FETCH_WEIGHTS.get(r, 2000) / total_weight)))
        quotas[r] = max(500, raw)
    return quotas


def _fetch_holiday_aware_candidates(
    client: Any,
    fetch_size: int,
    send_start: dt.date,
    send_end: dt.date,
    page_delay: float = 1.5,
) -> Tuple[List[Dict[str, Any]], List[str]]:
    active_regions = [r for r in ALL_TARGET_REGIONS if not rules.region_fully_on_holiday(r, send_start, send_end)]
    holiday_regions = [r for r in ALL_TARGET_REGIONS if r not in active_regions]

    seen_doc_ids: Set[str] = set()
    pool: List[Dict[str, Any]] = []

    def add_items(items: List[Dict[str, Any]]) -> None:
        for e in items:
            key = e.get("esDocId") or e.get("orcidId") or ""
            if key and key not in seen_doc_ids:
                seen_doc_ids.add(key)
                pool.append(e)

    quotas = _allocate_region_quotas(active_regions, fetch_size)
    for reg in active_regions:
        add_items(_fetch_region_candidates(client, reg, quotas[reg], page_delay=page_delay))
        time.sleep(page_delay)

    # Pull one global top page so Tier_H visibly records deferred Western/holiday leaders
    params = urllib.parse.urlencode({
        "level": "CANDIDATE",
        "operatorStatus": "NOT_CONTACTED",
        "discipline": "STEM",
        "sortBy": "quality",
        "size": 80,
        "from": 0,
    })
    add_items((_get_json_with_retry(client, f"/api/experts?{params}")).get("experts") or [])
    return pool, holiday_regions


def _check_person_admitted(client: Any, doc_id: str, is_discovery: bool = True) -> Tuple[bool, str]:
    qs = urllib.parse.urlencode({"docId": doc_id, "level": "CANDIDATE"})
    resp = _get_json_with_retry(client, f"/api/experts/person?{qs}", retries=3, base_delay=0.8)
    conflicts = resp.get("conflicts") or []
    if conflicts:
        return False, f"人物冲突: {conflicts}"
    members = resp.get("members") or []
    target = next((m for m in members if m.get("docId") == doc_id), None)
    if not target:
        return False, "人物记录为空"
    if target.get("contactId") is not None:
        return False, f"已存在联系人(contactId={target.get('contactId')})"
    if target.get("stale") is True:
        return False, "人物指纹失效(stale)"
    status = target.get("admissionStatus")
    evidence_source = target.get("evidenceSource")
    if status == "ADMITTED":
        return True, "ADMITTED"
    # Non-discovery legacy archives (verified/auto_promoted, no evidenceSource/discovered tag)
    # are projected as admissionStatus=UNKNOWN by /api/experts/person, yet BatchRecipientSelectionService
    # treats them as NOT_DISCOVERY and allows sending.
    if not is_discovery and not evidence_source and status == "UNKNOWN":
        return True, "NOT_DISCOVERY"
    return False, f"admissionStatus={status}"


def _dedupe_key(expert: Dict[str, Any]) -> Tuple[str, str]:
    name = " ".join((expert.get("displayName") or "").lower().split())
    inst = " ".join((expert.get("institution") or "").lower().split())
    country = rules.canonical_country(expert).lower()
    return (name, inst or country)


def _default_send_window(today: Optional[dt.date] = None) -> Tuple[dt.date, dt.date]:
    ref = today or dt.date.today()
    monday = ref - dt.timedelta(days=ref.weekday())
    tuesday = monday + dt.timedelta(days=1)
    friday = monday + dt.timedelta(days=4)
    start = max(ref, tuesday) if ref <= friday else tuesday
    return start, friday


def _recommended_schedule_params(send_start: dt.date, send_end: dt.date) -> Tuple[str, int]:
    # Compressed Tue-Thu window (e.g. skipping Friday 12/25) -> 8 rounds/day * 65 = 520/day (1,560 over 3 days)
    if send_end.weekday() == 3:
        return "0 0 13-20 ? * TUE-THU", 65
    return "0 0 15-18 ? * TUE-FRI", 45


def build_shortlist_snapshot(
    weekly_tag: str,
    candidates: List[Dict[str, Any]],
    diagnostics: Dict[str, Dict[str, Any]],
    send_start: Optional[dt.date] = None,
    send_end: Optional[dt.date] = None,
    target_a: int = 1350,
    target_b: int = 350,
    min_citations_a: int = 300,
    template_id: int = 13,
    person_client: Any = None,
    holiday_regions: Optional[List[str]] = None,
    person_workers: int = 6,
) -> Dict[str, Any]:
    tag = rules.validate_weekly_tag(weekly_tag)
    if send_start is None or send_end is None:
        default_s, default_e = _default_send_window()
        send_start = send_start or default_s
        send_end = send_end or default_e

    tier_a: List[Dict[str, Any]] = []
    tier_b: List[Dict[str, Any]] = []
    tier_h: List[Dict[str, Any]] = []
    tier_x: List[Dict[str, Any]] = []
    pending_verify: List[Tuple[bool, Dict[str, Any]]] = []
    seen_scholars: Set[Tuple[str, str]] = set()
    seq = 1

    # Institutional email first, then (productionScore, citationCount, worksCount) DESC
    def sort_priority(e: Dict[str, Any]) -> Tuple[int, int, int, int]:
        webmail_penalty = 0 if rules.is_free_webmail(e.get("email")) else 1
        prod, cits, works = rules.rank_key(e)
        return (webmail_penalty, prod, cits, works)

    for expert in sorted(candidates, key=sort_priority, reverse=True):
        doc_id = expert.get("esDocId") or expert.get("orcidId") or ""
        orcid_id = expert.get("orcidId") or doc_id
        tags = set(expert.get("tags") or [])
        if rules.EXCLUDED_TAG in tags or rules.LEGACY_EXCLUDE_TAG in tags:
            continue

        dk = _dedupe_key(expert)
        if dk[0] and dk in seen_scholars:
            continue
        if dk[0]:
            seen_scholars.add(dk)

        safety_reasons = rules.evaluate_candidate_safety(expert)
        raw_fields = (expert.get("researchFields") or "").strip()
        if not raw_fields:
            safety_reasons.append("MISSING_RESEARCH_FIELD")
        expert_type = expert.get("expertType") or ""
        if expert_type and expert_type not in rules.DEFAULT_EXPERT_TYPES:
            safety_reasons.append("NON_RND_TYPE")

        diag = diagnostics.get(doc_id) or diagnostics.get(orcid_id)
        diag_note = ""
        if diag is not None and diag.get("eligible") is False:
            diag_reasons = (
                list(diag.get("admissionReasonKeys") or [])
                + list(diag.get("conditionReasonKeys") or [])
                + list(diag.get("protectionReasonKeys") or [])
            )
            safety_reasons.append("DIAGNOSTIC_NOT_ELIGIBLE")
            diag_note = f"预检原因: {', '.join(diag_reasons)}" if diag_reasons else "预检未通过"

        country = rules.canonical_country(expert)
        group = rules.classify_schedule_group(country)
        polished = rules.polish_primary_research_field(raw_fields)
        inst = expert.get("institution") or ""
        emp = expert.get("employment") or ""
        inst_clue = " | ".join(x for x in (inst, emp) if x)
        citations = int(expert.get("citationCount") or 0)
        prod_score = int(expert.get("expertProductionScore") or 0)
        webmail = rules.is_free_webmail(expert.get("email"))

        record: Dict[str, Any] = {
            "seq": seq,
            "decision": "SKIP",
            "docId": doc_id,
            "orcidId": orcid_id,
            "displayName": expert.get("displayName") or "",
            "email": expert.get("email") or "",
            "country": country,
            "scheduleGroup": group,
            "scheduleGroupLabel": rules.schedule_group_label(group),
            "institutionClue": inst_clue,
            "citationCount": citations,
            "expertProductionScore": prod_score,
            "expertType": expert_type,
            "originalResearchFields": raw_fields,
            "overridePrimaryResearchField": polished,
            "reasonCodes": list(dict.fromkeys(safety_reasons)),
            "note": "",
            "weeklyTag": tag,
            "isFreeWebmail": webmail,
            "isDiscovery": (
                "discovered" in tags or "待确认" in tags
                or expert.get("identityVerification") is not None
                or expert.get("emailSource") in ("PAPER_FULLTEXT", "ORCID_PUBLIC")
            ),
            "admissionVerified": False,
        }
        seq += 1

        if safety_reasons:
            desc = rules.format_reasons_zh(safety_reasons)
            record["decision"] = "SKIP"
            record["note"] = f"{desc}（{diag_note}）" if diag_note else desc
            tier_x.append(record)
            continue

        holiday_reason = rules.evaluate_holiday_conflict(expert, send_start, send_end)
        if holiday_reason:
            record["decision"] = "DEFER_HOLIDAY"
            record["reasonCodes"] = ["HOLIDAY_DEFERRED"]
            record["note"] = f"节假日保护顺延：{holiday_reason}（不打 curated_excluded）"
            tier_h.append(record)
            continue

        if group == rules.GROUP_UNKNOWN:
            continue
        qualifies_a = (not webmail) and (citations >= min_citations_a or prod_score >= 50)
        pending_verify.append((qualifies_a, record))

    # Admit Tier A first, then Tier B — concurrently checking /api/experts/person in chunks
    if person_client is None:
        for qualifies_a, record in pending_verify:
            if qualifies_a and len(tier_a) < target_a:
                record["decision"] = "APPROVE"
                record["note"] = "建议本周主选（未核查人物）"
                tier_a.append(record)
            elif len(tier_b) < target_b:
                record["decision"] = "SKIP"
                sub = "个人免费邮箱降级备选" if record["isFreeWebmail"] else "非免费域名备选"
                record["note"] = f"备选递补（{sub}；如需纳入请改为 APPROVE）"
                tier_b.append(record)
    else:
        ordered_a = [r for q, r in pending_verify if q]
        ordered_b = [r for q, r in pending_verify if not q]

        def verify_chunk(chunk: List[Dict[str, Any]]) -> List[Tuple[Dict[str, Any], bool, str]]:
            def _one(rec: Dict[str, Any]) -> Tuple[Dict[str, Any], bool, str]:
                try:
                    ok, detail = _check_person_admitted(
                        person_client, rec["docId"], is_discovery=bool(rec.get("isDiscovery"))
                    )
                except Exception as exc:
                    ok, detail = False, f"准入查询异常: {exc}"
                return rec, ok, detail

            with ThreadPoolExecutor(max_workers=max(1, person_workers)) as pool:
                return list(pool.map(_one, chunk))

        chunk_size = 96
        idx = 0
        while idx < len(ordered_a) and len(tier_a) < target_a:
            chunk = ordered_a[idx : idx + chunk_size]
            idx += chunk_size
            for rec, ok, detail in verify_chunk(chunk):
                if not ok:
                    rec["decision"] = "SKIP"
                    rec["reasonCodes"] = ["NOT_ADMITTED_OR_CONTACTED"]
                    rec["note"] = f"后端准入校验未过：{detail}"
                    tier_x.append(rec)
                elif len(tier_a) < target_a:
                    rec["admissionVerified"] = True
                    rec["decision"] = "APPROVE"
                    rec["note"] = f"建议本周主选（人物核查：{detail}）"
                    tier_a.append(rec)
                elif len(tier_b) < target_b:
                    rec["admissionVerified"] = True
                    rec["decision"] = "SKIP"
                    rec["note"] = "备选递补（高优溢出；如需纳入请改为 APPROVE）"
                    tier_b.append(rec)
            print(
                f"[verify-A] checked={idx}/{len(ordered_a)} tierA={len(tier_a)}/{target_a} tierX={len(tier_x)}",
                file=sys.stderr,
                flush=True,
            )

        ordered_b = ordered_a[idx:] + ordered_b
        idx_b = 0
        while idx_b < len(ordered_b) and len(tier_b) < target_b:
            chunk = ordered_b[idx_b : idx_b + chunk_size]
            idx_b += chunk_size
            for rec, ok, detail in verify_chunk(chunk):
                if not ok:
                    rec["decision"] = "SKIP"
                    rec["reasonCodes"] = ["NOT_ADMITTED_OR_CONTACTED"]
                    rec["note"] = f"后端准入校验未过：{detail}"
                    tier_x.append(rec)
                elif len(tier_b) < target_b:
                    rec["admissionVerified"] = True
                    rec["decision"] = "SKIP"
                    sub = "个人免费邮箱降级备选" if rec["isFreeWebmail"] else "非免费域名备选"
                    rec["note"] = f"备选递补（{sub}；如需纳入请改为 APPROVE）"
                    tier_b.append(rec)
            print(
                f"[verify-B] checked={idx_b}/{len(ordered_b)} tierB={len(tier_b)}/{target_b}",
                file=sys.stderr,
                flush=True,
            )

    eurasia_cron, eurasia_round_size = _recommended_schedule_params(send_start, send_end)
    configs = rules.build_dual_timezone_task_configs(
        tag,
        template_id=template_id,
        auto_enabled=False,
        eurasia_cron=eurasia_cron,
        eurasia_round_size=eurasia_round_size,
        americas_round_size=45,
    )
    return {
        "schemaVersion": 2,
        "weeklyTag": tag,
        "excludeTag": rules.EXCLUDED_TAG,
        "templateId": int(template_id),
        "sendWindow": {
            "start": send_start.isoformat(),
            "end": send_end.isoformat(),
            "holidayRegionsSkipped": holiday_regions or [],
            "recommendedEurasiaCron": eurasia_cron,
            "recommendedEurasiaRoundSize": eurasia_round_size,
            "americasActiveThisWeek": any(x["scheduleGroup"] == rules.GROUP_AMERICAS for x in tier_a),
        },
        "sizingGuidance": {
            "allowedStates": list(rules.DEFAULT_ALLOWED_STATES),
            "empiricalLiveVerificationPassRate": rules.EMPIRICAL_LIVE_VERIFICATION_PASS_RATE,
            "recommendedPoolMultiplier": rules.RECOMMENDED_POOL_BUFFER_MULTIPLIER,
            "estimatedSendsFromTierA": int(round(len(tier_a) * rules.EMPIRICAL_LIVE_VERIFICATION_PASS_RATE)),
            "note": (
                "严禁以 NOT_CONTACTED 估算剩余可发人数；打标/清洗/补量后必须调用 "
                "POST /api/mail/batch-send/recipient-diagnostics 核对 eligibleBeforeLiveVerification，"
                "在 deliverable+unknown 策略下按目标发送量 × 1.8–2.0 倍备货。"
            ),
        },
        "generatedAt": dt.datetime.now().isoformat(timespec="seconds"),
        "summary": {
            "fetched": len(candidates),
            "tierA": len(tier_a),
            "tierB": len(tier_b),
            "tierH": len(tier_h),
            "tierX": len(tier_x),
        },
        "tierA": tier_a,
        "tierB": tier_b,
        "holidayDeferred": tier_h,
        "tierX": tier_x,
        "taskConfigsPreview": configs,
    }


def _write_sheet(ws: Any, rows: List[Dict[str, Any]], header_fill_hex: str) -> None:
    ws.append(REVIEW_HEADERS)
    header_fill = PatternFill(start_color=header_fill_hex, end_color=header_fill_hex, fill_type="solid")
    header_font = Font(bold=True, color="FFFFFF")
    for col_idx in range(1, len(REVIEW_HEADERS) + 1):
        cell = ws.cell(row=1, column=col_idx)
        cell.fill = header_fill
        cell.font = header_font
        cell.alignment = Alignment(horizontal="left", vertical="center", wrap_text=True)

    for item in rows:
        ws.append([
            item["seq"],
            item["decision"],
            item["displayName"],
            item["email"],
            item["country"],
            item["scheduleGroupLabel"],
            item["institutionClue"],
            item["citationCount"],
            item["expertProductionScore"],
            item["expertType"],
            item["originalResearchFields"],
            item["overridePrimaryResearchField"],
            item["note"],
            item["docId"],
            item["orcidId"],
        ])

    ws.freeze_panes = "A2"
    ws.auto_filter.ref = f"A1:{get_column_letter(len(REVIEW_HEADERS))}{max(1, len(rows) + 1)}"
    widths = [10, 24, 22, 30, 12, 24, 34, 10, 9, 16, 36, 40, 44, 26, 26]
    for col_idx, width in enumerate(widths, start=1):
        ws.column_dimensions[get_column_letter(col_idx)].width = width


def write_review_workbook(snapshot: Dict[str, Any], xlsx_path: pathlib.Path) -> None:
    wb = Workbook()
    ws_a = wb.active
    ws_a.title = "Tier_A_本周必发"
    _write_sheet(ws_a, snapshot.get("tierA") or [], "15803D")

    ws_b = wb.create_sheet("Tier_B_备选递补")
    _write_sheet(ws_b, snapshot.get("tierB") or [], "1D4ED8")

    ws_h = wb.create_sheet("Tier_H_节假日顺延")
    _write_sheet(ws_h, snapshot.get("holidayDeferred") or [], "B45309")

    ws_x = wb.create_sheet("Tier_X_拦截名单")
    _write_sheet(ws_x, snapshot.get("tierX") or [], "B91C1C")

    xlsx_path.parent.mkdir(parents=True, exist_ok=True)
    wb.save(xlsx_path)


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Export weekly curated shortlist (read-only).")
    parser.add_argument("--tag", required=True, help="Weekly tag in YYYYMMWn format, e.g. 202612W4")
    parser.add_argument("--send-start", default=None, help="Send window start date YYYY-MM-DD")
    parser.add_argument("--send-end", default=None, help="Send window end date YYYY-MM-DD")
    parser.add_argument("--fetch-size", type=int, default=11000)
    parser.add_argument("--target-a", type=int, default=1350)
    parser.add_argument("--target-b", type=int, default=350)
    parser.add_argument("--min-citations-a", type=int, default=300)
    parser.add_argument("--template-id", type=int, default=13)
    parser.add_argument("--output-dir", default=".")
    parser.add_argument("--env-file", default=None)
    parser.add_argument("--diagnostics-tag", default=None, help="Optional existing tag to query recipient-diagnostics against")
    parser.add_argument("--skip-person-check", action="store_true")
    parser.add_argument("--person-workers", type=int, default=6)
    return parser.parse_args(argv)


def _fetch_tag_diagnostics(
    client: Any,
    diag_tag: str,
    candidates: List[Dict[str, Any]],
    template_id: int,
) -> Dict[str, Dict[str, Any]]:
    """Query recipient-diagnostics scoped to diag_tag (chunks of 200) to avoid full-index scans."""
    matching_ids = [
        (e.get("esDocId") or e.get("orcidId") or "")
        for e in candidates
        if diag_tag in (e.get("tags") or []) and (e.get("esDocId") or e.get("orcidId"))
    ]
    if not matching_ids:
        return {}
    cfg = rules.build_dual_timezone_task_configs(diag_tag, template_id=template_id)[0]
    snapshot = {
        "mailType": cfg["mailType"],
        "funnelLevel": cfg["funnelLevel"],
        "tags": [diag_tag],
        "excludeTags": cfg["excludeTags"],
        "regions": cfg["regions"],
        "emailDomains": cfg["emailDomains"],
        "discipline": cfg["discipline"],
        "operatorStatuses": cfg["operatorStatuses"],
        "expertTypes": cfg["expertTypes"],
        "senderAccountCodes": cfg["senderAccountCodes"],
        "templateId": cfg["templateId"],
        "gateFilterEnabled": cfg["gateFilterEnabled"],
        "researchDirectionFilter": cfg["researchDirectionFilter"],
        "emailVerificationEnabled": cfg["emailVerificationEnabled"],
        "excludeVerifiedUnavailableEmails": cfg["excludeVerifiedUnavailableEmails"],
        "emailVerificationAllowedStates": cfg["emailVerificationAllowedStates"],
        "roundSize": cfg["roundSize"],
        "roundsPerRun": cfg["roundsPerRun"],
    }
    by_doc: Dict[str, Dict[str, Any]] = {}
    for start in range(0, len(matching_ids), 200):
        chunk = matching_ids[start : start + 200]
        resp = client.request_json(
            "POST",
            "/api/mail/batch-send/recipient-diagnostics",
            {"snapshot": snapshot, "docIds": chunk},
        ) or {}
        for rec in (resp.get("recipients") or []):
            if rec.get("status") == "OK" and rec.get("docId"):
                by_doc[rec["docId"]] = rec
    return by_doc


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    tag = rules.validate_weekly_tag(args.tag)
    default_s, default_e = _default_send_window()
    send_start = dt.date.fromisoformat(args.send_start) if args.send_start else default_s
    send_end = dt.date.fromisoformat(args.send_end) if args.send_end else default_e

    client = _load_client(args.env_file)
    candidates, holiday_regions = _fetch_holiday_aware_candidates(
        client, args.fetch_size, send_start, send_end
    )
    diagnostics = (
        _fetch_tag_diagnostics(client, args.diagnostics_tag, candidates, args.template_id)
        if args.diagnostics_tag
        else {}
    )
    snapshot = build_shortlist_snapshot(
        weekly_tag=tag,
        candidates=candidates,
        diagnostics=diagnostics,
        send_start=send_start,
        send_end=send_end,
        target_a=args.target_a,
        target_b=args.target_b,
        min_citations_a=args.min_citations_a,
        template_id=args.template_id,
        person_client=None if args.skip_person_check else client,
        holiday_regions=holiday_regions,
        person_workers=args.person_workers,
    )
    out_dir = pathlib.Path(args.output_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    xlsx_path = out_dir / f"{tag}_review.xlsx"
    json_path = out_dir / f"{tag}_snapshot.json"
    write_review_workbook(snapshot, xlsx_path)
    json_path.write_text(json.dumps(snapshot, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({
        "weeklyTag": tag,
        "sendWindow": snapshot["sendWindow"],
        "summary": snapshot["summary"],
        "xlsx": str(xlsx_path),
        "json": str(json_path),
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
