from __future__ import annotations

from pathlib import Path
from typing import Any, Dict

import openpyxl
from openpyxl.styles import Alignment, Font, PatternFill

from ..config import load_schema
from ..parsers.assembler import validate_rczx_data

FILL_HEADER = PatternFill("solid", fgColor="1E3A8A")
FILL_RED = PatternFill("solid", fgColor="FEE2E2")
FILL_AMBER = PatternFill("solid", fgColor="FEF3C7")
FILL_OK = PatternFill("solid", fgColor="ECFDF5")
FONT_HEADER = Font(color="FFFFFF", bold=True, size=11)
FONT_BOLD = Font(bold=True, size=10)


def export_review_excel(rczx_data: Dict[str, Any], out_xlsx: Path) -> Path:
    schema = load_schema()
    wb = openpyxl.Workbook()

    # Sheet 1: 主表单字段
    ws_main = wb.active
    ws_main.title = "1_主表单核对"
    headers = ["字段Key(勿改)", "所属分节", "申报项名称", "当前填报值(可直接修改)", "状态提示", "字数/规则说明"]
    ws_main.append(headers)
    for col_idx in range(1, len(headers) + 1):
        c = ws_main.cell(row=1, column=col_idx)
        c.fill = FILL_HEADER
        c.font = FONT_HEADER

    main = rczx_data.get("main_fields", {})
    val = rczx_data.get("validation", {})
    missing_keys = {m["key"] for m in val.get("missing_fields", [])}
    confirm_map = {}
    for ci in rczx_data.get("confirm_items", []):
        confirm_map.setdefault(ci["key"], []).append(ci["reason"])
    for wi in val.get("warnings", []):
        confirm_map.setdefault(wi["key"], []).append(wi["reason"])

    for r_idx, fdef in enumerate(schema["main_fields"], start=2):
        key = fdef["key"]
        v = str(main.get(key) or "")
        if key in missing_keys:
            status = "❌ 必填缺失(请补填)"
            row_fill = FILL_RED
        elif key in confirm_map:
            status = "⚠️ 待确认：" + "；".join(confirm_map[key])
            row_fill = FILL_AMBER
        else:
            status = "✅ 已就绪"
            row_fill = None

        note_parts = []
        if fdef.get("max_chars"):
            note_parts.append(f"当前{len(v)}/{fdef['max_chars']}字")
        if fdef.get("note"):
            note_parts.append(fdef["note"])

        ws_main.append([key, fdef["section"], fdef["label"], v, status, "；".join(note_parts)])
        for c_idx in range(1, 7):
            cell = ws_main.cell(row=r_idx, column=c_idx)
            cell.alignment = Alignment(vertical="top", wrap_text=(c_idx in (4, 5, 6)))
            if row_fill and c_idx in (3, 4, 5):
                cell.fill = row_fill

    ws_main.column_dimensions["A"].width = 28
    ws_main.column_dimensions["B"].width = 20
    ws_main.column_dimensions["C"].width = 30
    ws_main.column_dimensions["D"].width = 55
    ws_main.column_dimensions["E"].width = 38
    ws_main.column_dimensions["F"].width = 26

    # Sheet 2: 9项附件状态
    ws_att = wb.create_sheet("2_九项PDF附件状态")
    att_headers = ["槽位号", "官方附件栏名称", "状态", "合并后PDF大小(MB)", "上限(MB)", "页数", "包含原件列表", "输出路径"]
    ws_att.append(att_headers)
    for col_idx in range(1, len(att_headers) + 1):
        c = ws_att.cell(row=1, column=col_idx)
        c.fill = FILL_HEADER
        c.font = FONT_HEADER

    atts = rczx_data.get("attachments", {})
    for s_idx, sdef in enumerate(schema["attachment_slots"], start=2):
        ai = atts.get(sdef["key"], {})
        st = ai.get("status", "MISSING")
        ws_att.append([
            sdef["slot"],
            sdef["label"],
            "✅ 已就绪" if st == "READY" else ("❌ 必传缺失" if st == "MISSING" else "— 选填未传"),
            ai.get("size_mb", 0.0),
            sdef["max_mb"],
            ai.get("pages", 0),
            ", ".join(ai.get("source_files", [])),
            ai.get("output_pdf", ""),
        ])
        fill = FILL_OK if st == "READY" else (FILL_RED if st == "MISSING" else None)
        if fill:
            ws_att.cell(row=s_idx, column=3).fill = fill

    for col_letter, w in [("A", 10), ("B", 38), ("C", 16), ("D", 18), ("E", 12), ("F", 10), ("G", 45), ("H", 45)]:
        ws_att.column_dimensions[col_letter].width = w

    # Sub-table sheets (education, work, projects, papers, patents, awards)
    sub_tables = rczx_data.get("sub_tables", {})
    key_sheets = [
        ("full_education", "3_主要学历"),
        ("full_work", "4_全职工作经历"),
        ("work_achievements", "5_代表性项目"),
        ("papers", "6_代表性论文"),
        ("patents", "7_授权专利"),
        ("awards", "8_奖励表彰"),
    ]
    sub_defs = {sd["key"]: sd for sd in schema["sub_tables"]}
    for skey, stitle in key_sheets:
        sdef = sub_defs[skey]
        ws = wb.create_sheet(stitle)
        cols = sdef["columns"]
        ws.append(cols)
        for col_idx in range(1, len(cols) + 1):
            c = ws.cell(row=1, column=col_idx)
            c.fill = FILL_HEADER
            c.font = FONT_HEADER
            ws.column_dimensions[openpyxl.utils.get_column_letter(col_idx)].width = 22
        for row_obj in sub_tables.get(skey, []):
            ws.append([str(row_obj.get(col) or "") for col in cols])

    out_xlsx.parent.mkdir(parents=True, exist_ok=True)
    wb.save(str(out_xlsx))
    return out_xlsx


def sync_from_review_excel(rczx_data: Dict[str, Any], xlsx_path: Path) -> Dict[str, Any]:
    """
    Sync operator edits from review.xlsx back into rczx_data and re-run validation.
    """
    schema = load_schema()
    wb = openpyxl.load_workbook(str(xlsx_path), data_only=True)
    if "1_主表单核对" in wb.sheetnames:
        ws = wb["1_主表单核对"]
        main = rczx_data.setdefault("main_fields", {})
        valid_keys = {f["key"] for f in schema["main_fields"]}
        for row in ws.iter_rows(min_row=2, values_only=True):
            if not row or not row[0]:
                continue
            k = str(row[0]).strip()
            if k in valid_keys:
                main[k] = "" if row[3] is None else str(row[3]).strip()

    key_sheets = [
        ("full_education", "3_主要学历"),
        ("full_work", "4_全职工作经历"),
        ("work_achievements", "5_代表性项目"),
        ("papers", "6_代表性论文"),
        ("patents", "7_授权专利"),
        ("awards", "8_奖励表彰"),
    ]
    sub_defs = {sd["key"]: sd for sd in schema["sub_tables"]}
    sub_tables = rczx_data.setdefault("sub_tables", {})
    for skey, stitle in key_sheets:
        if stitle not in wb.sheetnames:
            continue
        ws = wb[stitle]
        cols = sub_defs[skey]["columns"]
        new_rows = []
        for row in ws.iter_rows(min_row=2, values_only=True):
            if not row or all(cell is None or str(cell).strip() == "" for cell in row):
                continue
            obj = {col: ("" if idx >= len(row) or row[idx] is None else str(row[idx]).strip()) for idx, col in enumerate(cols)}
            new_rows.append(obj)
        sub_tables[skey] = new_rows

    rczx_data["validation"] = validate_rczx_data(rczx_data)
    return rczx_data
