from __future__ import annotations

from pathlib import Path
import urllib.request
import json

import fitz
import pytest
from docx import Document as DocxDocument
from PIL import Image

from rczx_filler.config import match_university, normalize_country
from rczx_filler.parsers.extractor import parse_passport_mrz
from rczx_filler.parsers.llm_client import LocalLlmClient
from rczx_filler.security import get_runtime_guard
from rczx_filler.service import (
    replace_slot_attachment,
    run_export_pipeline,
    run_parse_pipeline,
    update_single_field,
)
from rczx_filler.ui.app_ui import UiState, create_http_server
import threading


NASH_DIR = Path("/Users/lukai/（附件已编号）213-ROBERT JAMES NASH-苏州吴中-江苏吴中医药集团有限公司-终版(4)")
SABINE_CV = Path("/Users/lukai/Downloads/CV SZUNERITS 2026.pdf")


def test_security_guard_and_offline_loopback_enforced(tmp_path: Path) -> None:
    guard = get_runtime_guard()
    res = guard.verify(tmp_path)
    assert res.allowed is True
    assert res.mode == "TEST_NOOP"

    # Must reject any external internet LLM URL
    with pytest.raises(ValueError, match="127.0.0.1"):
        LocalLlmClient(base_url="https://api.openai.com/v1")


def test_official_dictionary_and_mrz_parser() -> None:
    assert normalize_country("英国 United Kingdom") == "英国"
    assert normalize_country("Vienne, Austria") == "奥地利"

    uni_cn, uni_other, _ = match_university(name_en="King's College London")
    assert "伦敦国王学院" in uni_cn or uni_other != ""

    sample_mrz = (
        "P<AUTSZUNERITS<<SABINE<<<<<<<<<<<<<<<<<<<<<<\n"
        "P1234567<0AUT7108048F3202105<<<<<<<<<<<<<<02"
    )
    parsed = parse_passport_mrz(sample_mrz)
    assert parsed is not None
    assert parsed["idName"] == "SZUNERITS SABINE"
    assert parsed["passport_number"] == "P1234567"
    assert parsed["nationality"] == "奥地利"
    assert parsed["birthdate"] == "1971-08-04"
    assert parsed["sex"] == "女"
    assert parsed["is_expired"] is False


@pytest.mark.skipif(not NASH_DIR.is_dir(), reason="Nash real sample folder not present")
def test_real_sample_robert_james_nash_end_to_end(tmp_path: Path) -> None:
    staging = tmp_path / "staging_nash"
    data = run_parse_pipeline(
        expert_dir=NASH_DIR,
        company_id="wuzhong_pharma",
        project_type="创新人才",
        out_staging_dir=staging,
    )
    m = data["main_fields"]
    assert m["idName"] == "ROBERT JAMES NASH"
    assert m["nationality"] == "英国"
    # Word limits strictly enforced
    assert 0 < len(m["workAim"]) <= 1500
    assert 0 < len(m["personalStatement"]) <= 300
    assert 0 < len(m["recommendedReason"]) <= 300
    assert 0 < len(m["declarerSupportCondition"]) <= 300
    # Desensitization enforced
    assert "江苏吴中医药集团有限公司" not in m["workAim"]
    assert "ROBERT" not in m["workAim"].upper()

    # Oversize 6.59MB attachment merged with patents/honors and compressed strictly <= 5.0MB
    slot6 = data["attachments"]["slot_6"]
    assert slot6["status"] == "READY"
    assert 0.1 < slot6["size_mb"] <= 5.0
    assert Path(slot6["output_pdf"]).is_file()

    assert data["validation"]["ready_for_export"] is True

    exp_res = run_export_pipeline(NASH_DIR, outputs_root=tmp_path / "exports", force_dry_run=True, staging_dir=staging)
    assert exp_res["ok"] is True
    assert Path(exp_res["exported_pdf"]).is_file()


@pytest.mark.skipif(not SABINE_CV.is_file(), reason="Sabine CV not present")
def test_real_sample_sabine_szunerits_and_gui_api(tmp_path: Path) -> None:
    # Build a realistic scattered raw folder for Sabine (PDF CV + DOCX award/project + JPEG degree + granted & A1 patent PDFs)
    sabine_dir = tmp_path / "inputs" / "Sabine_Szunerits"
    sabine_dir.mkdir(parents=True)
    (sabine_dir / "CV SZUNERITS 2026.pdf").write_bytes(SABINE_CV.read_bytes())

    # Create sample DOCX project & JPEG degree & passport PDF with MRZ & granted/A1 patent PDFs
    doc = DocxDocument()
    doc.add_heading("List of Research Projects", level=1)
    doc.add_paragraph("HORIZON LungCARE - Nanomedicine for lung disease diagnostics (1.1M EUR)")
    doc.save(str(sabine_dir / "List of Research projects.docx"))

    img = Image.new("RGB", (600, 400), color=(245, 245, 240))
    img.save(str(sabine_dir / "Magister in Chemistry Vienna.jpeg"))

    for fn, body_txt in [
        ("Passport Sabine SZUNERITS double sided.pdf", "PASSPORT\nP<AUTSZUNERITS<<SABINE<<<<<<<<<<<<<<<<<<<<<<\nU9876543<1AUT7108048F3202105<<<<<<<<<<<<<<04"),
        ("Lille employment from Sep 2009 until now.pdf", "Arrêté 2009-08-31 University of Lille Full Professor"),
        ("US11712484.pdf", "United States Patent\nPatent No.: US 11,712,484 B2\n(54) GRAPHENE BIOSENSOR ELECTRODE\n2023"),
        ("US20230258637A1.pdf", "Patent Application Publication US 2023/0258637 A1\n(54) VIRAL SENSING PATCH\n2023"),
        ("Publications SZUNERITS DEc 2026.pdf", "Selected Representative Paper Full Text"),
    ]:
        pdoc = fitz.open()
        pg = pdoc.new_page()
        pg.insert_text((50, 80), body_txt)
        pdoc.save(str(sabine_dir / fn))
        pdoc.close()

    # Exercise via the actual GUI HTTP server endpoints!
    state = UiState(inputs_root=tmp_path / "inputs")
    server = create_http_server(state)
    port = server.server_address[1]
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()
    base = f"http://127.0.0.1:{port}"

    try:
        folders = json.loads(urllib.request.urlopen(f"{base}/api/folders").read().decode("utf-8"))["folders"]
        assert len(folders) == 1
        assert folders[0]["status"] == "UNPARSED"

        req = urllib.request.Request(
            f"{base}/api/parse",
            data=json.dumps({"path": str(sabine_dir), "project_type": "创新人才", "company_id": "wuzhong_pharma"}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        parsed = json.loads(urllib.request.urlopen(req).read().decode("utf-8"))["data"]
        m = parsed["main_fields"]
        assert "SZUNERITS" in m["idName"]
        assert m["nationality"] == "奥地利"
        assert m["birthdate"] == "1971-08-04"
        assert m["HuZhao"] == "U9876543"
        # Granted patent kept, A1 filtered!
        pat_nums = [p["number"] for p in parsed["sub_tables"]["patents"]]
        assert "US11712484" in pat_nums
        assert "US20230258637A1" not in pat_nums
        # DOCX & JPEG converted to PDF slots!
        assert parsed["attachments"]["slot_2"]["status"] == "READY"
        assert parsed["attachments"]["slot_5"]["status"] == "READY"

        # Fill missing email + phone + slot_3 contract + slot_7 enterprise qualification -> ready_for_export becomes True!
        update_single_field(sabine_dir, "email", "sabine.szunerits@univ-lille.fr")
        update_single_field(sabine_dir, "mobileNumber", "18013505651")
        dummy_pdf = tmp_path / "signed_intent.pdf"
        dp = fitz.open()
        dp.new_page().insert_text((50, 80), "Signed Employment Intent Contract")
        dp.save(str(dummy_pdf))
        dp.close()
        replace_slot_attachment(sabine_dir, 3, [dummy_pdf])
        final_data = replace_slot_attachment(sabine_dir, 7, [dummy_pdf])
        assert final_data["validation"]["ready_for_export"] is True, final_data["validation"]
    finally:
        server.shutdown()
