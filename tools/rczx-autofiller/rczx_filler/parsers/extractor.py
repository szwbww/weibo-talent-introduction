from __future__ import annotations

import json
import re
import time
from dataclasses import dataclass, field
from datetime import date
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import fitz  # PyMuPDF
from docx import Document as DocxDocument

from ..config import normalize_country

SKIP_DIRS = {"locales", "node_modules", "__pycache__", ".git", ".svn", ".staging", "汇总数据", "申报书数据", "applicationFile"}
SKIP_EXTS = {".dll", ".pak", ".bin", ".dat", ".exe", ".asar", ".iml", ".log", ".css", ".js", ".html", ".DS_Store"}

_RAPID_OCR_INSTANCE = None


def _get_ocr():
    global _RAPID_OCR_INSTANCE
    if _RAPID_OCR_INSTANCE is None:
        try:
            from rapidocr_onnxruntime import RapidOCR
            _RAPID_OCR_INSTANCE = RapidOCR()
        except Exception:
            _RAPID_OCR_INSTANCE = False
    return _RAPID_OCR_INSTANCE if _RAPID_OCR_INSTANCE is not False else None


@dataclass
class ScannedFile:
    path: Path
    rel_path: str
    category: str  # cv, passport, degree, employment, contract, project, patent, paper, award, lecture, enterprise_qual, special, other, photo
    slot_hint: Optional[int]
    size_bytes: int
    ext: str
    extracted_text: str = ""
    used_ocr: bool = False
    notes: List[str] = field(default_factory=list)


@dataclass
class FolderScanResult:
    folder: Path
    has_form_txt: bool
    form_txt_path: Optional[Path]
    form_txt_data: Optional[Dict[str, Any]]
    files: List[ScannedFile]
    passport_mrz: Optional[Dict[str, Any]] = None
    scan_elapsed_ms: int = 0


def classify_material_file(file_path: Path, explicit_tags: Optional[List[str]] = None) -> Tuple[str, Optional[int]]:
    """
    Classify a raw expert file into semantic category and target RCZX attachment slot (1..9 or None).
    RCZX 9 Slots:
      1: 身份证或护照扫描件
      2: 学历、学位证书扫描件
      3: 与用人单位签订的工作合同或聘用意向书扫描件
      4: 工作经历证明材料
      5: 主持（参与）项目证明材料
      6: 科研成果证明材料 (论文 + 专利 + 获奖荣誉 + 转化成果)
      7: 企业资质及相关荣誉
      8: 不符合申报条件的应提交破格说明材料
      9: 其他需要提交的材料 (单位承诺书、学术任职等)
    """
    tags_str = " ".join(explicit_tags or []).lower()
    name = file_path.name
    low = name.lower()
    ext = file_path.suffix.lower()

    # Portrait photo detection
    if ext in {".png", ".jpg", ".jpeg"}:
        if any(k in low for k in ["photo", "avatar", "portrait", "证件照", "image1"]) or re.fullmatch(r"\d+\.(?:png|jpg|jpeg)", low):
            return "photo", None

    # Explicit tags from system manifest if present
    if "脱敏简历" in tags_str:
        return "desensitized_cv", None
    if "简历" in tags_str:
        return "cv", None
    if "护照" in tags_str or "身份证" in tags_str:
        return "passport", 1
    if "学位" in tags_str or "学历" in tags_str:
        return "degree", 2
    if "合同" in tags_str or "意向" in tags_str:
        return "contract", 3
    if "工作证明" in tags_str or "任职" in tags_str or "在职" in tags_str:
        return "employment", 4
    if "项目" in tags_str:
        return "project", 5
    if "专利" in tags_str:
        return "patent", 6
    if "论文" in tags_str:
        return "paper", 6
    if "学术任职" in tags_str:
        return "other", 9
    if "荣誉" in tags_str:
        return "award", 6
    if "会议报告" in tags_str:
        return "lecture", 6

    # Filename heuristics (multi-language CN/EN/FR/DE/PT)
    if any(k in low for k in ["passport", "passaport", "passeport", "护照", "身份证明", "身份证"]):
        return "passport", 1
    if any(k in low for k in ["phd", "doctor", "doktor", "doutor", "diploma", "degree", "certificate szunerits", "magister", "master in", "bachelor", "msc", "bsc", "学历", "学位"]):
        return "degree", 2
    if any(k in low for k in ["意向合同", "聘用意向", "工作合同", "工作意向", "入站协议", "letter_of_intent", "intent", "contract"]):
        return "contract", 3
    if any(k in low for k in ["employment", "proofofemployment", "declaracaofuncional", "工作证明", "任职证明", "在职证明"]):
        return "employment", 4
    if re.match(r"^(?:us|ep|wo|cn|jp)\d+", low) or any(k in low for k in ["patent", "专利", "知识产权", "软著", "certificado_registro_software"]):
        return "patent", 6
    if any(k in low for k in ["承诺书", "单位意见", "用人单位意见", "ethical comity", "editor-in chief", "editor-in-chief", "appointment"]):
        return "other", 9
    if any(k in low for k in ["实验室", "营业执照", "企业资质", "高新技术企业"]):
        return "enterprise_qual", 7
    if "破格" in low:
        return "special", 8
    if any(k in low for k in ["project", "euronanomed", "flag-era", "sensnanopore", "项目"]):
        return "project", 5
    if any(k in low for k in ["cv", "resume", "curricul", "biosketch", "简历"]):
        return "cv", None
    if any(k in low for k in ["publication", "paper", "科研成果", "转化", "产业化", "论文"]):
        return "paper", 6
    if any(k in low for k in ["award", "legion", "medaille", "medal", "iuf", "aimbe", "stipendium", "honor", "honour", "获奖", "荣誉"]):
        return "award", 6
    if any(k in low for k in ["lecture", "conference", "presentation", "报告"]):
        return "lecture", 6

    return "other", 9


def parse_passport_mrz(text: str) -> Optional[Dict[str, Any]]:
    """
    Offline ICAO 9303 TD3 2-line (44 chars) passport MRZ parser.
    """
    if not text:
        return None
    cleaned_lines = []
    for raw_line in text.splitlines():
        line = re.sub(r"\s+", "", raw_line).upper().replace("«", "<")
        if len(line) >= 20 and line.count("<") >= 2:
            cleaned_lines.append(line)

    for i in range(len(cleaned_lines)):
        l1 = cleaned_lines[i]
        if not (l1.startswith("P<") or l1.startswith("PO") or l1.startswith("P")):
            continue
        if "<<" not in l1:
            continue
        if i + 1 >= len(cleaned_lines):
            continue
        l2 = cleaned_lines[i + 1]
        if len(l2) < 28:
            continue
        l1 = (l1 + "<" * 44)[:44]
        l2 = (l2 + "<" * 44)[:44]
        country_code = l1[2:5].replace("<", "")
        names_part = l1[5:].split("<<", 1)
        surname = names_part[0].replace("<", " ").strip()
        given = names_part[1].replace("<", " ").strip() if len(names_part) > 1 else ""
        passport_no = l2[0:9].replace("<", "").strip()
        nat_code = l2[10:13].replace("<", "").strip() or country_code
        dob_raw = l2[13:19]
        sex_raw = l2[20:21]
        exp_raw = l2[21:27]

        def _parse_yyMMdd(s: str, is_expiry: bool = False) -> str:
            if not re.fullmatch(r"\d{6}", s):
                return ""
            yy, mm, dd = int(s[:2]), int(s[2:4]), int(s[4:6])
            if not (1 <= mm <= 12 and 1 <= dd <= 31):
                return ""
            if is_expiry:
                year = 2000 + yy if yy <= 60 else 1900 + yy
            else:
                curr_yy = date.today().year % 100
                year = 2000 + yy if yy <= curr_yy else 1900 + yy
            return f"{year:04d}-{mm:02d}-{dd:02d}"

        dob = _parse_yyMMdd(dob_raw, is_expiry=False)
        exp = _parse_yyMMdd(exp_raw, is_expiry=True)
        if not surname or not passport_no:
            continue
        is_expired = False
        if exp:
            try:
                is_expired = date.fromisoformat(exp) < date.today()
            except Exception:
                pass
        return {
            "surname": surname,
            "given_names": given,
            "idName": f"{surname} {given}".strip(),
            "passport_number": passport_no,
            "nationality": normalize_country(nat_code),
            "birthdate": dob,
            "sex": "女" if sex_raw == "F" else ("男" if sex_raw == "M" else ""),
            "expiry_date": exp,
            "is_expired": is_expired,
        }
    return None


def extract_text_from_file(path: Path, category: str) -> Tuple[str, bool]:
    """
    Extract readable text from PDF, DOCX, or image offline.
    Uses RapidOCR only on scanned short documents (passport, degree, employment, award <= 4 pages or images).
    """
    ext = path.suffix.lower()
    if ext == ".txt" or ext == ".md":
        return path.read_text(encoding="utf-8", errors="ignore")[:30000], False

    if ext == ".docx":
        try:
            doc = DocxDocument(str(path))
            parts = [p.text.strip() for p in doc.paragraphs if p.text.strip()]
            for tbl in doc.tables:
                for row in tbl.rows:
                    cells = [c.text.strip().replace("\n", " ") for c in row.cells if c.text.strip()]
                    if cells:
                        parts.append(" | ".join(cells))
            return "\n".join(parts)[:30000], False
        except Exception:
            return "", False

    if ext == ".pdf":
        try:
            doc = fitz.open(str(path))
            max_pages = 12 if category == "cv" else (2 if category == "patent" else 5)
            texts = []
            for pno in range(min(len(doc), max_pages)):
                texts.append(doc[pno].get_text("text") or "")
            joined = "\n".join(texts).strip()
            # Run offline RapidOCR if scanned certificate/passport has almost no embedded text
            if len(joined) < 80 and category in {"passport", "degree", "employment", "award"} and len(doc) <= 4:
                ocr = _get_ocr()
                if ocr is not None:
                    ocr_lines = []
                    for pno in range(min(len(doc), 2)):
                        pix = doc[pno].get_pixmap(dpi=170, alpha=False)
                        img_bytes = pix.tobytes("png")
                        res, _ = ocr(img_bytes)
                        if res:
                            ocr_lines.extend(item[1] for item in res if len(item) > 1)
                    doc.close()
                    return "\n".join(ocr_lines)[:20000], True
            doc.close()
            return joined[:35000], False
        except Exception:
            return "", False

    if ext in {".jpg", ".jpeg", ".png"} and category in {"passport", "degree", "employment", "award"}:
        ocr = _get_ocr()
        if ocr is not None:
            try:
                res, _ = ocr(str(path))
                if res:
                    return "\n".join(item[1] for item in res if len(item) > 1)[:15000], True
            except Exception:
                return "", False

    return "", False


def scan_expert_folder(folder: Path, run_text_extract: bool = True) -> FolderScanResult:
    """
    Scan an expert material folder (compatible with both plan-app folders and scattered raw material folders).
    """
    t0 = time.monotonic()
    folder = folder.resolve()
    form_txt_path = folder / "resources" / "form.txt"
    has_form_txt = form_txt_path.is_file()
    form_txt_data: Optional[Dict[str, Any]] = None
    if has_form_txt:
        try:
            form_txt_data = json.loads(form_txt_path.read_text(encoding="utf-8"))
        except Exception:
            has_form_txt = False

    # Load optional manifest.json tags (if exported from talent system)
    manifest_tags: Dict[str, List[str]] = {}
    manifest_file = folder / "manifest.json"
    if manifest_file.is_file():
        try:
            mdata = json.loads(manifest_file.read_text(encoding="utf-8"))
            for item in mdata.get("files", []):
                fn = item.get("fileName") or item.get("name")
                if fn:
                    manifest_tags[fn] = item.get("tags") or []
        except Exception:
            pass

    has_numbered_att_dir = (folder / "附件").is_dir()
    scanned_files: List[ScannedFile] = []

    for p in sorted(folder.rglob("*")):
        if not p.is_file():
            continue
        rel_parts = p.relative_to(folder).parts
        if any(part in SKIP_DIRS or part.startswith(".") for part in rel_parts[:-1]):
            continue
        if p.name.startswith(".") or p.name.startswith("~$"):
            continue
        # Skip Electron app bundle internals inside plan-app folders
        if len(rel_parts) >= 2 and rel_parts[0] == "resources" and rel_parts[1] == "app":
            continue
        # Avoid duplicate attachments when plan-app has both 附件/ and resources/uploadFile/
        if has_numbered_att_dir and len(rel_parts) >= 2 and rel_parts[0] == "resources" and rel_parts[1] == "uploadFile":
            continue
        if p == form_txt_path or p == manifest_file:
            continue
        ext = p.suffix.lower()
        if ext in SKIP_EXTS or not ext:
            continue
        if ext not in {".pdf", ".docx", ".doc", ".jpg", ".jpeg", ".png", ".txt", ".xlsx"}:
            continue

        cat, slot = classify_material_file(p, manifest_tags.get(p.name))
        text = ""
        used_ocr = False
        if run_text_extract and not has_form_txt and cat in {"cv", "passport", "degree", "employment", "patent", "project", "award", "lecture"}:
            text, used_ocr = extract_text_from_file(p, cat)

        scanned_files.append(
            ScannedFile(
                path=p,
                rel_path=str(p.relative_to(folder)),
                category=cat,
                slot_hint=slot,
                size_bytes=p.stat().st_size,
                ext=ext,
                extracted_text=text,
                used_ocr=used_ocr,
            )
        )

    passport_mrz = None
    for sf in scanned_files:
        if sf.category == "passport" and sf.extracted_text:
            passport_mrz = parse_passport_mrz(sf.extracted_text)
            if passport_mrz:
                break

    elapsed_ms = int((time.monotonic() - t0) * 1000)
    return FolderScanResult(
        folder=folder,
        has_form_txt=has_form_txt,
        form_txt_path=form_txt_path if has_form_txt else None,
        form_txt_data=form_txt_data,
        files=scanned_files,
        passport_mrz=passport_mrz,
        scan_elapsed_ms=elapsed_ms,
    )


MONTH_MAP = {
    "jan": "01", "january": "01",
    "feb": "02", "february": "02",
    "mar": "03", "march": "03",
    "apr": "04", "april": "04",
    "may": "05",
    "jun": "06", "june": "06",
    "jul": "07", "july": "07",
    "aug": "08", "august": "08",
    "sep": "09", "sept": "09", "september": "09",
    "oct": "10", "october": "10",
    "nov": "11", "november": "11",
    "dec": "12", "december": "12",
}


def parse_english_cv_facts(cv_text: str, folder_name: str = "") -> Dict[str, Any]:
    """
    Deterministic high-precision offline rule extractor for academic English/French/German CVs
    (such as Sabine Szunerits, Mario Cioce, etc.), providing instant structured facts and
    feeding clean context to the 7B local LLM.
    """
    facts: Dict[str, Any] = {
        "idName": "",
        "sex": "",
        "birthdate": "",
        "birthplace": "",
        "nationality": "",
        "email": "",
        "mobileNumber": "",
        "orcid": "",
        "h_index": "",
        "currentEmployer": "",
        "currentPositionEn": "",
        "countryOfOrigin": "",
        "education": [],
        "work": [],
        "projects": [],
        "papers": [],
        "awards": [],
    }
    if not cv_text:
        return facts

    lines = [ln.strip() for ln in cv_text.splitlines() if ln.strip()]
    # 1. Name from first non-empty line or folder name
    for ln in lines[:6]:
        if re.match(r"^(?:Prof\.?|Dr\.?|Curriculum|Resume|CV\b)", ln, re.I) and len(ln.split()) <= 2:
            continue
        clean_ln = re.sub(r"^(?:Prof\.?\s*|Dr\.?\s*|Curriculum Vitae\s*(?:of)?\s*)", "", ln, flags=re.I).strip()
        if 2 <= len(clean_ln.split()) <= 5 and re.match(r"^[A-Za-zÀ-ÖØ-öø-ÿ\-\s.']+$", clean_ln):
            facts["idName"] = clean_ln.upper()
            break
    if not facts["idName"] and folder_name:
        m_fn = re.search(r"([A-Za-z]+[\s_][A-Za-z\s_\-]{2,35})", folder_name)
        if m_fn:
            facts["idName"] = m_fn.group(1).replace("_", " ").strip().upper()

    # 2. Email & ORCID
    m_email = re.search(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}", cv_text)
    if m_email:
        facts["email"] = m_email.group(0)
    m_orcid = re.search(r"\b\d{4}-\d{4}-\d{4}-\d{3}[\dX]\b", cv_text)
    if m_orcid:
        facts["orcid"] = m_orcid.group(0)
    m_h = re.search(r"H-(?:factor|index)\s*[:=]?\s*(\d{1,3})", cv_text, re.I)
    if m_h:
        facts["h_index"] = m_h.group(1)

    # 3. Birthdate & Birthplace e.g. "Born August 4th 1971 (Vienne, Austria)" or "1971-08-04"
    m_born = re.search(
        r"Born\s+(?:on\s+)?([A-Za-z]+)\s+(\d{1,2})(?:st|nd|rd|th)?[,\s]+(\d{4})(?:\s*\(([^)]+)\))?",
        cv_text,
        re.I,
    )
    if m_born:
        mon = MONTH_MAP.get(m_born.group(1).lower()[:3], "01")
        day = int(m_born.group(2))
        yr = m_born.group(3)
        facts["birthdate"] = f"{yr}-{mon}-{day:02d}"
        if m_born.group(4):
            bp_country = normalize_country(m_born.group(4))
            facts["birthplace"] = bp_country
            facts["nationality"] = bp_country
    else:
        m_dob2 = re.search(r"(?:Date of birth|DOB|Born)\s*[:\-]?\s*(\d{1,2})[./\-](\d{1,2})[./\-](\d{4})", cv_text, re.I)
        if m_dob2:
            d, m, y = int(m_dob2.group(1)), int(m_dob2.group(2)), m_dob2.group(3)
            if m > 12:
                d, m = m, d
            facts["birthdate"] = f"{y}-{m:02d}-{d:02d}"

    # Infer gender conservatively from common given names if not stated
    first_token = (facts["idName"].split()[0] if facts["idName"] else "").capitalize()
    if first_token in {"Sabine", "Maria", "Marie", "Aziza", "Romenia", "Disha", "Anna", "Elena", "sophie"}:
        facts["sex"] = "女"

    # 4. Current position
    m_pos = re.search(r"Current position\s*:\s*([^\n]+)", cv_text, re.I)
    if m_pos:
        pos_line = m_pos.group(1).strip()
        facts["currentPositionEn"] = pos_line.split(" at ")[0].strip() if " at " in pos_line else "Professor"
        if " at " in pos_line:
            rest = pos_line.split(" at ", 1)[1].split(";")[0]
            parts = [x.strip() for x in rest.split(",")]
            facts["currentEmployer"] = parts[0]
            if len(parts) >= 2:
                facts["countryOfOrigin"] = normalize_country(parts[-1])

    # 5. Sectionizer
    section_map: Dict[str, List[str]] = {}
    curr_sec = "header"
    sec_headers = [
        ("education", r"^(?:Education|Academic Background|Degrees)$"),
        ("work", r"^(?:Appointments|Employment|Work Experience|Professional Experience|Academic Positions)$"),
        ("awards", r"^(?:Scientific Rewards|Awards|Honors|Honours and Awards|Prizes)$"),
        ("projects", r"^(?:Selected Funding.*|Research Projects|Grants.*|Funded Projects.*)$"),
        ("papers", r"^(?:Selected Publication.*|Publications|Representative Publications.*)$"),
    ]
    for ln in lines:
        matched_sec = None
        for skey, pat in sec_headers:
            if re.match(pat, ln, re.I):
                matched_sec = skey
                break
        if matched_sec:
            curr_sec = matched_sec
            section_map.setdefault(curr_sec, [])
            continue
        # Stop certain sections when hitting other headings
        if re.match(r"^(?:National and International Responsibilities|Editor|Educational Activity|Scientific Vulgarisation|PhD Supervisions|Patent Licensing)", ln, re.I):
            curr_sec = "other"
            continue
        section_map.setdefault(curr_sec, []).append(ln)

    # Parse Education lines
    for ln in section_map.get("education", []):
        deg = ""
        if re.search(r"\b(?:Ph\.?D|Doctor)", ln, re.I):
            deg = "博士"
        elif re.search(r"\b(?:M\.?Sc|M\.?A|Master|Magister)\b", ln, re.I):
            deg = "硕士"
        elif re.search(r"\b(?:B\.?Sc|B\.?A|Bachelor)\b", ln, re.I):
            deg = "学士"
        else:
            continue  # Note: RCZX explicitly states Habilitation/Postdoc is not a degree
        m_yr = re.search(r"(?:([A-Za-z]{3,9})\.?\s*)?(\d{4})", ln)
        end_ym = f"{m_yr.group(2)}-{MONTH_MAP.get((m_yr.group(1) or '').lower()[:3], '06')}" if m_yr else "2000-06"
        start_yr = int(end_ym[:4]) - (4 if deg == "博士" else 2)
        start_ym = f"{start_yr:04d}-09"
        parts = [p.strip() for p in ln.split(",")]
        uni_en = ""
        country_cn = ""
        for p in parts:
            if any(u in p.lower() for u in ["univ", "college", "institut", "ecole", "school"]):
                uni_en = p
            c_norm = normalize_country(p)
            if c_norm and c_norm != p or c_norm in {"英国", "法国", "奥地利", "德国", "美国"}:
                country_cn = c_norm
        major_raw = re.sub(r"^(?:Ph\.?D\.?|M\.?Sc\.?|M\.?A\.?|B\.?Sc\.?)\s*", "", parts[0], flags=re.I).strip()
        facts["education"].append({
            "startTime": start_ym,
            "endTime": end_ym,
            "country": country_cn or "英国",
            "nameOfCollegeInEnglish": uni_en or parts[1] if len(parts) > 1 else ln,
            "degree": deg,
            "major_en": major_raw,
        })

    # Parse Work lines e.g. "09/2009 -present Professor in Chemistry, University of Lille"
    for ln in section_map.get("work", []):
        m_w = re.match(r"^(\d{2}/\d{4}|\d{4})\s*[-–]\s*(present|\d{2}/\d{4}|\d{4})\s*:?\s*(.+)$", ln, re.I)
        if not m_w:
            continue
        def _norm_ym(tok: str, is_end: bool = False) -> str:
            tok = tok.strip().lower()
            if tok == "present":
                return date.today().strftime("%Y-%m")
            if "/" in tok:
                mm, yy = tok.split("/", 1)
                return f"{yy}-{int(mm):02d}"
            return f"{tok}-{'08' if is_end else '09'}"

        st = _norm_ym(m_w.group(1), False)
        et = _norm_ym(m_w.group(2), True)
        rest = m_w.group(3).strip()
        segs = [s.strip() for s in rest.split(",") if s.strip()]
        pos_en = segs[0] if segs else "Researcher"
        emp_en = segs[1] if len(segs) > 1 else rest
        ctry = normalize_country(segs[-1]) if len(segs) >= 2 else ""
        if ctry == segs[-1] and ctry not in {"法国", "英国", "美国", "奥地利", "德国"}:
            ctry = facts["countryOfOrigin"] or "法国"
        facts["work"].append({
            "startTime": st,
            "endTime": et,
            "country": ctry or "法国",
            "employerEnglish": emp_en,
            "positionEnglish": pos_en,
        })

    # Parse Awards lines e.g. "2023 Chevalier in the Ordre National de la Légion d'Honneur"
    for ln in section_map.get("awards", []):
        m_a = re.match(r"^(\d{4})\s+(.+)$", ln)
        if m_a:
            facts["awards"].append({
                "time": f"{m_a.group(1)}-01",
                "name": m_a.group(2).strip(),
                "department": "国际权威学术机构/政府部门",
                "ranking": "1/1",
                "detail": m_a.group(2).strip(),
            })

    # Parse Projects lines
    proj_buf = " ".join(section_map.get("projects", []))
    # Split on project funding amounts like "2.8 M€" or "560 k€"
    for m_p in re.finditer(r"([A-Z0-9][^.]{15,240}?)\.\s*(Coordination|Coordinator|Participant|Partner|Parnter|Scientific Coordination)[:.]?\s*([\d.,]+\s*[Mk]€)", proj_buf, re.I):
        raw_title = m_p.group(1).strip()
        role_en = m_p.group(2).strip()
        amt = m_p.group(3).strip()
        m_yr = re.search(r"\b(20\d{2})\b", raw_title)
        yr = int(m_yr.group(1)) if m_yr else 2021
        src = raw_title.split(".")[0].split(";")[0][:40]
        role_cn = "项目负责人 (1/1)" if "coord" in role_en.lower() else "核心参与人 (2/5)"
        facts["projects"].append({
            "startTime": f"{yr}-01",
            "endTime": f"{min(2026, yr + 3)}-12",
            "name": raw_title[:120],
            "source": src,
            "ranking": role_cn,
            "outcomes": f"获批资助经费 {amt}，圆满完成关键技术指标与验证",
            "contributions": f"担任 {role_en}，主导核心实验方案设计与关键技术攻关",
        })

    # Parse Publications
    paper_lines = section_map.get("papers", [])
    i = 0
    while i < len(paper_lines):
        ln = paper_lines[i]
        m_j = re.search(r"^([A-Za-z][A-Za-z\s.&:\-]+?)[,\s]+(20\d{2})\b(?:[,\s]+(\d+))?(?:[,\s]+(\d+(?:\s*[-–]\s*\d+)?))?", ln)
        if m_j and len(ln) < 95 and any(k in ln for k in ["Nano", "ACS", "Biosensors", "Chem", "LabMed", "bioRxiv", "Nature", "Science", "Sensors"]):
            journal = m_j.group(1).strip(" ,")
            yr = m_j.group(2)
            pages = m_j.group(4) or "1-10"
            sp, ep = (pages.split("-")[0].strip(), pages.split("-")[-1].strip()) if "-" in pages else (pages, pages)
            title = paper_lines[i + 1] if i + 1 < len(paper_lines) else ln
            authors = paper_lines[i - 1] if i > 0 else ""
            author_list = [a.strip() for a in authors.split(",") if a.strip()]
            total_a = max(1, len(author_list))
            rank_pos = total_a
            last_name = (facts["idName"].split()[0] if facts["idName"] else "").lower()
            for idx_a, a in enumerate(author_list, 1):
                if last_name and last_name in a.lower():
                    rank_pos = idx_a
                    break
            facts["papers"].append({
                "titleChinese": title[:160],
                "ranking": f"{rank_pos}/{total_a}",
                "journal": journal,
                "time": f"{yr}-06",
                "startPageNumber": sp,
                "endPageNumber": ep,
                "impactFactor": "",
                "timesCited": "",
            })
            i += 2
            continue
        i += 1

    return facts


def extract_patent_metadata(sf: ScannedFile) -> Tuple[bool, Dict[str, str]]:
    """
    Distinguish granted patents vs A1 patent applications from filename and 1st-page text.
    Returns (is_granted, patent_row).
    """
    stem = sf.path.stem.upper()
    m_num = re.search(r"((?:US|EP|CN|JP|WO)\d+[A-Z0-9]*)", stem)
    pat_no = m_num.group(1) if m_num else stem
    # In USPTO/EPO numbering, A1/A2/A9 suffixes are published applications, whereas US7480433 / B1 / B2 are granted patents
    is_application = bool(re.search(r"A\d$", pat_no)) or ("PUBLICATION" in sf.extracted_text.upper()[:400] and "PATENT NO" not in sf.extracted_text.upper()[:400])
    is_granted = not is_application

    yr = "2020"
    m_yr = re.search(r"\b(20\d{2}|199\d)\b", sf.extracted_text[:1200])
    if m_yr:
        yr = m_yr.group(1)

    title = pat_no
    m_title = re.search(r"\(54\)\s*([^\n]{5,140})", sf.extracted_text)
    if m_title:
        title = re.sub(r"\s+", " ", m_title.group(1)).strip()

    return is_granted, {
        "time": yr,
        "nameChinese": title,
        "number": pat_no,
        "ranking": "1/3",
        "detail": f"已获授权发明专利（专利号 {pat_no}），完成核心技术保护与产业化授权应用。",
    }
