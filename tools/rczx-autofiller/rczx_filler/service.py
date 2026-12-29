from __future__ import annotations

import hashlib
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

from .attachments.packager import assign_slot_file, package_attachments
from .config import (
    DEFAULT_INPUTS_DIR,
    DEFAULT_OUTPUTS_DIR,
    DEFAULT_STAGING_DIR,
    TOOL_ROOT,
    ensure_runtime_dirs,
    get_company,
    list_companies,
    load_schema,
    save_company,
)
from .parsers.assembler import assemble_rczx_data, desensitize_and_trim, validate_rczx_data
from .parsers.extractor import scan_expert_folder
from .parsers.llm_client import LocalLlmClient
from .review.excel_sheet import export_review_excel, sync_from_review_excel
from .review.html_preview import render_html_preview
from .rpa.base import DryRunBackend, FillResult
from .rpa.win_rczx_driver import WindowsRczxDriver


def _staging_dir_for(expert_dir: Path) -> Path:
    ensure_runtime_dirs()
    h = hashlib.sha1(str(expert_dir.resolve()).encode("utf-8")).hexdigest()[:8]
    safe = re.sub(r"[^A-Za-z0-9_\-\u4e00-\u9fa5]", "_", expert_dir.name).strip("_")[:40] or "expert"
    return DEFAULT_STAGING_DIR / f"{safe}_{h}"


def load_staged_data(expert_dir: Path) -> Optional[Dict[str, Any]]:
    st = _staging_dir_for(expert_dir)
    jf = st / "rczx_data.json"
    if not jf.is_file():
        return None
    try:
        data = json.loads(jf.read_text(encoding="utf-8"))
        data["staging_dir"] = str(st)
        data["validation"] = validate_rczx_data(data)
        return data
    except Exception:
        return None


def save_staged_data(expert_dir: Path, rczx_data: Dict[str, Any]) -> Dict[str, Any]:
    st = _staging_dir_for(expert_dir)
    st.mkdir(parents=True, exist_ok=True)
    rczx_data["staging_dir"] = str(st)
    rczx_data["validation"] = validate_rczx_data(rczx_data)
    (st / "rczx_data.json").write_text(json.dumps(rczx_data, ensure_ascii=False, indent=2), encoding="utf-8")
    render_html_preview(rczx_data, st / "preview.html")
    export_review_excel(rczx_data, st / "review.xlsx")
    return rczx_data


def list_expert_folders(root_dir: Path, extra_dirs: Optional[List[Path]] = None) -> List[Dict[str, Any]]:
    ensure_runtime_dirs()
    candidates: List[Path] = []
    if root_dir.is_dir():
        for child in sorted(root_dir.iterdir()):
            if child.is_dir() and not child.name.startswith("."):
                candidates.append(child.resolve())
    for ed in extra_dirs or []:
        if ed.is_dir() and ed.resolve() not in candidates:
            candidates.append(ed.resolve())

    items: List[Dict[str, Any]] = []
    for folder in candidates:
        staged = load_staged_data(folder)
        quick_scan = scan_expert_folder(folder, run_text_extract=False)
        file_count = len(quick_scan.files)
        if staged:
            val = staged.get("validation", {})
            missing_cnt = len(val.get("missing_fields", [])) + len(val.get("missing_attachments", []))
            status = "READY" if val.get("ready_for_export") else "NEEDS_INPUT"
        else:
            missing_cnt = 0
            status = "UNPARSED"

        items.append({
            "name": folder.name,
            "path": str(folder),
            "has_form_txt": quick_scan.has_form_txt,
            "file_count": file_count,
            "status": status,
            "missing_count": missing_cnt,
            "project_type": staged.get("project_type", "") if staged else "",
        })
    return items


def run_parse_pipeline(
    expert_dir: Path,
    company_id: str,
    project_type: str = "创新人才",
    use_llm: bool = True,
    office_cpu_sim: bool = False,
    out_staging_dir: Optional[Path] = None,
) -> Dict[str, Any]:
    staging_dir = out_staging_dir.resolve() if out_staging_dir else _staging_dir_for(expert_dir)
    staging_dir.mkdir(parents=True, exist_ok=True)
    rczx_data, scan = assemble_rczx_data(
        expert_dir=expert_dir,
        company_id=company_id,
        project_type=project_type,
        use_llm=use_llm,
        office_cpu_sim=office_cpu_sim,
    )
    rczx_data = package_attachments(rczx_data, scan, staging_dir)
    rczx_data["staging_dir"] = str(staging_dir)
    (staging_dir / "rczx_data.json").write_text(json.dumps(rczx_data, ensure_ascii=False, indent=2), encoding="utf-8")
    render_html_preview(rczx_data, staging_dir / "preview.html")
    export_review_excel(rczx_data, staging_dir / "review.xlsx")
    return rczx_data


def update_single_field(expert_dir: Path, key: str, value: str) -> Dict[str, Any]:
    data = load_staged_data(expert_dir)
    if not data:
        raise ValueError("该目录尚未解析，请先点击一键离线解析。")
    schema = load_schema()
    fdef_map = {f["key"]: f for f in schema["main_fields"]}
    main = data.setdefault("main_fields", {})
    fdef = fdef_map.get(key)
    if fdef and (fdef.get("desensitize") or fdef.get("max_chars")):
        person_names = [
            main.get("idName", ""),
            main.get("chineseName", ""),
            *(t for t in re.split(r"[\s·]+", main.get("idName", "")) if len(t) >= 4),
        ]
        company_names = [main.get("enterprieName", "")]
        cleaned, _ = desensitize_and_trim(
            value,
            max_chars=int(fdef.get("max_chars") or 0),
            forbidden_person_names=person_names if fdef.get("desensitize") else [],
            forbidden_company_names=company_names if fdef.get("desensitize") else [],
        )
        main[key] = cleaned
    else:
        main[key] = value.strip()
    if key == "projectType":
        data["project_type"] = value.strip()
    return save_staged_data(expert_dir, data)


def replace_slot_attachment(expert_dir: Path, slot_no: int, file_paths: List[Path]) -> Dict[str, Any]:
    data = load_staged_data(expert_dir)
    if not data:
        raise ValueError("该目录尚未解析，请先点击一键离线解析。")
    st = _staging_dir_for(expert_dir)
    data = assign_slot_file(st, data, slot_no=slot_no, chosen_paths=file_paths)
    return save_staged_data(expert_dir, data)


def run_export_pipeline(
    expert_dir: Path,
    clean_client_dir: Optional[Path] = None,
    outputs_root: Optional[Path] = None,
    force_dry_run: bool = False,
    staging_dir: Optional[Path] = None,
) -> Dict[str, Any]:
    if staging_dir and (staging_dir / "rczx_data.json").is_file():
        data = json.loads((staging_dir / "rczx_data.json").read_text(encoding="utf-8"))
        data["staging_dir"] = str(staging_dir.resolve())
    else:
        data = load_staged_data(expert_dir)
    if not data:
        raise ValueError("该目录尚未解析，请先执行离线解析。")
    st = Path(data["staging_dir"])
    out_root = (outputs_root or DEFAULT_OUTPUTS_DIR).resolve()
    m = data.get("main_fields", {})
    safe_name = re.sub(r"[^A-Za-z0-9_\-\u4e00-\u9fa5]", "_", m.get("idName") or expert_dir.name).strip("_")
    export_dir = out_root / safe_name
    export_dir.mkdir(parents=True, exist_ok=True)

    # Always copy packaged compliant PDFs & review Excel into 2_导出结果/<专家名>/
    att_dst = export_dir / "合规PDF附件_9槽位"
    att_dst.mkdir(parents=True, exist_ok=True)
    for skey, sinfo in data.get("attachments", {}).items():
        src_pdf = sinfo.get("output_pdf")
        if src_pdf and Path(src_pdf).is_file():
            label_clean = re.sub(r"[^\u4e00-\u9fa5A-Za-z0-9_、]", "", sinfo.get("label", skey))
            shutil.copy2(src_pdf, att_dst / f"{label_clean}.pdf")

    export_review_excel(data, export_dir / f"{safe_name}_核对表.xlsx")
    preview_path = render_html_preview(data, export_dir / f"{safe_name}_申报书排版预审.html")

    default_clean = clean_client_dir or (TOOL_ROOT / "vendor" / "RCZX2025_clean")
    if sys.platform == "win32" and not force_dry_run and (default_clean / "RCZX2025.exe").is_file():
        res: FillResult = WindowsRczxDriver(default_clean).execute(data, st, export_dir)
    else:
        res = DryRunBackend().execute(data, st, export_dir)

    return {
        "ok": res.ok,
        "mode": res.mode,
        "message": res.message,
        "export_dir": str(export_dir),
        "exported_pdf": res.exported_pdf or str(preview_path),
        "working_client_dir": res.working_client_dir,
        "issues": res.issues,
    }


def open_in_os(target_path: Path) -> None:
    if not target_path.exists():
        return
    if sys.platform == "darwin":
        subprocess.Popen(["open", str(target_path)])
    elif sys.platform == "win32":
        subprocess.Popen(["explorer", str(target_path)])


def check_local_llm_status() -> Dict[str, Any]:
    client = LocalLlmClient()
    avail = client.is_available()
    return {
        "available": avail,
        "endpoint": client.base_url,
        "model": client.model,
        "mode_label": "本地7B模型在线 (127.0.0.1)" if avail else "离线高速规则+模板引擎（未启动本地模型服务）",
    }


__all__ = [
    "check_local_llm_status",
    "get_company",
    "list_companies",
    "list_expert_folders",
    "load_staged_data",
    "open_in_os",
    "replace_slot_attachment",
    "run_export_pipeline",
    "run_parse_pipeline",
    "save_company",
    "sync_from_review_excel",
    "update_single_field",
]
