from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Optional

from .config import DEFAULT_INPUTS_DIR, DEFAULT_OUTPUTS_DIR, ensure_runtime_dirs
from .rpa.win_inspector import dump_rczx_ui_tree
from .service import load_staged_data, run_export_pipeline, run_parse_pipeline, save_staged_data
from .review.excel_sheet import sync_from_review_excel
from .ui.app_ui import launch_gui


def main(argv: Optional[list[str]] = None) -> int:
    ensure_runtime_dirs()
    parser = argparse.ArgumentParser(description="RCZX2025 离线申报智能助手 (Mac/Windows)")
    sub = parser.add_subparsers(dest="cmd")

    # Default / gui
    p_gui = sub.add_parser("gui", help="启动可视化桌面客户端（默认）")
    p_gui.add_argument("--inputs-dir", type=Path, default=DEFAULT_INPUTS_DIR)
    p_gui.add_argument("--browser", action="store_true", help="使用本地浏览器打开界面")

    # parse
    p_parse = sub.add_parser("parse", help="离线解析单个专家目录并打包9槽位PDF附件")
    p_parse.add_argument("--expert-dir", type=Path, required=True)
    p_parse.add_argument("--company", type=str, default="wuzhong_pharma")
    p_parse.add_argument("--project-type", type=str, default="创新人才", choices=["创新人才", "青年人才"])
    p_parse.add_argument("--office-cpu-sim", action="store_true", help="模拟6核纯CPU普通办公电脑推理速度")
    p_parse.add_argument("--out", type=Path, default=None)

    # sync-excel
    p_sync = sub.add_parser("sync-excel", help="将 review.xlsx 的人工修改同步回填报数据并重新校验")
    p_sync.add_argument("--expert-dir", type=Path, required=True)

    # export / fill
    p_exp = sub.add_parser("export", help="执行自动填报/模拟终检并输出到导出目录")
    p_exp.add_argument("--expert-dir", type=Path, required=True)
    p_exp.add_argument("--rczx-clean", type=Path, default=None)
    p_exp.add_argument("--out-root", type=Path, default=DEFAULT_OUTPUTS_DIR)
    p_exp.add_argument("--dry-run", action="store_true")

    # inspect-win
    p_ins = sub.add_parser("inspect-win", help="Windows真机导出 RCZX2025.exe 的 UIA 控件树快照")
    p_ins.add_argument("--rczx-exe", type=Path, required=True)
    p_ins.add_argument("--out", type=Path, default=Path("ui_tree_dump.json"))

    args = parser.parse_args(argv)
    if not args.cmd or args.cmd == "gui":
        inputs_dir = getattr(args, "inputs_dir", DEFAULT_INPUTS_DIR)
        browser = getattr(args, "browser", False)
        launch_gui(inputs_root=inputs_dir, browser_only=browser)
        return 0

    if args.cmd == "parse":
        data = run_parse_pipeline(
            expert_dir=args.expert_dir,
            company_id=args.company,
            project_type=args.project_type,
            office_cpu_sim=args.office_cpu_sim,
            out_staging_dir=args.out,
        )
        val = data["validation"]
        print(json.dumps({
            "staging_dir": data["staging_dir"],
            "idName": data["main_fields"].get("idName"),
            "chineseName": data["main_fields"].get("chineseName"),
            "ready_for_export": val["ready_for_export"],
            "missing_fields_count": len(val["missing_fields"]),
            "missing_attachments_count": len(val["missing_attachments"]),
            "timings": data["timings"],
        }, ensure_ascii=False, indent=2))
        return 0

    if args.cmd == "sync-excel":
        data = load_staged_data(args.expert_dir)
        if not data:
            raise SystemExit("尚未解析该目录")
        xlsx = Path(data["staging_dir"]) / "review.xlsx"
        updated = sync_from_review_excel(data, xlsx)
        save_staged_data(args.expert_dir, updated)
        print(json.dumps(updated["validation"], ensure_ascii=False, indent=2))
        return 0

    if args.cmd == "export":
        res = run_export_pipeline(
            expert_dir=args.expert_dir,
            clean_client_dir=args.rczx_clean,
            outputs_root=args.out_root,
            force_dry_run=args.dry_run,
        )
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0 if res["ok"] else 2

    if args.cmd == "inspect-win":
        out_p = dump_rczx_ui_tree(args.rczx_exe, args.out)
        print(f"已导出 Windows UIA 控件树至：{out_p}")
        return 0

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
