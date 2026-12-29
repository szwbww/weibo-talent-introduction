from __future__ import annotations

import json
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, List

from ..parsers.assembler import validate_rczx_data
from ..review.html_preview import render_html_preview


@dataclass
class FillResult:
    ok: bool
    mode: str  # DRY_RUN_MAC or WIN_UIA_RPA
    message: str
    exported_pdf: str = ""
    exported_tms: str = ""
    working_client_dir: str = ""
    action_log_path: str = ""
    issues: List[str] = field(default_factory=list)


class DryRunBackend:
    """
    Cross-platform simulator (used automatically on macOS or when --dry-run is specified).
    Validates every field and attachment against RCZX2025 constraints, generates the exact
    RPA UI action sequence JSON, and outputs the A4 HTML preview to the export folder.
    """

    def execute(self, rczx_data: Dict[str, Any], staging_dir: Path, export_dir: Path) -> FillResult:
        val = validate_rczx_data(rczx_data)
        export_dir.mkdir(parents=True, exist_ok=True)
        m = rczx_data.get("main_fields", {})
        sub = rczx_data.get("sub_tables", {})
        atts = rczx_data.get("attachments", {})

        actions: List[Dict[str, Any]] = [
            {"step": 1, "action": "COPY_CLEAN_CLIENT", "detail": "拷贝干净版 RCZX2025_clean 至独立临时工作区"},
            {
                "step": 2,
                "action": "CREATE_DECLARANT",
                "plan_category": "人才计划",
                "project_type": m.get("projectType", "创新人才"),
                "idName": m.get("idName", ""),
                "enterprieName": m.get("enterprieName", ""),
                "region": [m.get("departmentProvince"), m.get("departmentCity"), m.get("departmentArea")],
            },
            {"step": 3, "action": "CONFIRM_NOTICE_10S", "detail": "等待《填表须知》10秒倒计时结束后勾选确认"},
            {"step": 4, "action": "FILL_TAB_1_BASIC_INFO", "field_count": 46, "save": True},
            {"step": 5, "action": "FILL_TAB_2_EDUCATION", "rows": len(sub.get("full_education", [])), "save": True},
            {"step": 6, "action": "FILL_TAB_3_WORK", "full_rows": len(sub.get("full_work", [])), "part_rows": len(sub.get("part_work", [])), "save": True},
            {"step": 7, "action": "FILL_TAB_4_ACHIEVEMENTS", "rows": len(sub.get("work_achievements", [])), "save": True},
            {
                "step": 8,
                "action": "FILL_TAB_5_EXPERTISE",
                "papers": len(sub.get("papers", [])),
                "invitation_reports": len(sub.get("invitation_reports", [])),
                "patents": len(sub.get("patents", [])),
                "awards": len(sub.get("awards", [])),
                "save": True,
            },
            {"step": 9, "action": "FILL_TAB_6_WORK_PLAN", "workAim_chars": len(m.get("workAim", "")), "save": True},
            {
                "step": 10,
                "action": "FILL_TAB_7_ENTERPRISE",
                "honors": len(sub.get("enterprise_honors", [])),
                "products": len(sub.get("enterprise_products", [])),
                "save": True,
            },
            {"step": 11, "action": "FILL_TAB_8_ADJUST", "agreeAdjust": m.get("agreeAdjust"), "save": True},
            {
                "step": 12,
                "action": "UPLOAD_9_ATTACHMENTS",
                "ready_slots": [k for k, v in atts.items() if v.get("status") == "READY"],
            },
            {"step": 13, "action": "CLICK_VALIDATE_AND_EXPORT_PDF", "printer_fallback": "Microsoft Print to PDF"},
        ]

        plan_file = export_dir / "rpa_action_plan.json"
        plan_file.write_text(json.dumps(actions, ensure_ascii=False, indent=2), encoding="utf-8")
        preview_file = render_html_preview(rczx_data, export_dir / "申报书排版预审.html")

        issues = [f"缺失必填项：{x['label']}" for x in val.get("missing_fields", [])]
        issues += [f"缺失必传附件：{x['label']}" for x in val.get("missing_attachments", [])]
        issues += [f"{x['label']}：{x['reason']}" for x in val.get("warnings", [])]

        if not val.get("ready_for_export"):
            return FillResult(
                ok=False,
                mode="DRY_RUN_SIM",
                message=f"填报前终检拦截：尚有 {len(issues)} 项待补齐/修正（已生成排版预审页供核对）",
                exported_pdf=str(preview_file),
                action_log_path=str(plan_file),
                issues=issues,
            )

        return FillResult(
            ok=True,
            mode="DRY_RUN_SIM",
            message="模拟填报与全部官方规则终检通过！已在导出目录生成《申报书排版预审.html》与 RPA 执行指令单。",
            exported_pdf=str(preview_file),
            action_log_path=str(plan_file),
            issues=[],
        )
