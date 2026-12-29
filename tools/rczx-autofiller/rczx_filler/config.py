from __future__ import annotations

import json
import re
from functools import lru_cache
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

TOOL_ROOT = Path(__file__).resolve().parent.parent
SCHEMAS_DIR = TOOL_ROOT / "schemas"
COMPANIES_DIR = TOOL_ROOT / "companies"
DEFAULT_INPUTS_DIR = TOOL_ROOT / "1_放入专家材料"
DEFAULT_OUTPUTS_DIR = TOOL_ROOT / "2_导出结果"
DEFAULT_STAGING_DIR = TOOL_ROOT / ".staging"
MODELS_DIR = TOOL_ROOT / "models"


def ensure_runtime_dirs() -> None:
    for d in (COMPANIES_DIR, DEFAULT_INPUTS_DIR, DEFAULT_OUTPUTS_DIR, DEFAULT_STAGING_DIR, MODELS_DIR):
        d.mkdir(parents=True, exist_ok=True)


@lru_cache(maxsize=1)
def load_schema() -> Dict[str, Any]:
    return json.loads((SCHEMAS_DIR / "rczx_cx_qn_schema.json").read_text(encoding="utf-8"))


@lru_cache(maxsize=1)
def load_enums() -> Dict[str, Any]:
    return json.loads((SCHEMAS_DIR / "rczx_enums.json").read_text(encoding="utf-8"))


@lru_cache(maxsize=1)
def load_universities() -> List[Dict[str, str]]:
    p = SCHEMAS_DIR / "universities.json"
    if not p.exists():
        return []
    return json.loads(p.read_text(encoding="utf-8"))


@lru_cache(maxsize=1)
def load_cascades() -> Dict[str, Any]:
    p = SCHEMAS_DIR / "cascades.json"
    if not p.exists():
        return {"regions": {}, "technical_fields_paths": [], "technical_expertise_paths": [], "national_industry_paths": []}
    return json.loads(p.read_text(encoding="utf-8"))


def list_companies() -> List[Dict[str, Any]]:
    ensure_runtime_dirs()
    result = []
    for f in sorted(COMPANIES_DIR.glob("*.json")):
        try:
            data = json.loads(f.read_text(encoding="utf-8"))
            data.setdefault("companyId", f.stem)
            result.append(data)
        except Exception:
            continue
    return result


def get_company(company_id: str) -> Optional[Dict[str, Any]]:
    for c in list_companies():
        if c.get("companyId") == company_id or c.get("enterprieName") == company_id:
            return c
    companies = list_companies()
    return companies[0] if companies else None


def save_company(data: Dict[str, Any]) -> Dict[str, Any]:
    ensure_runtime_dirs()
    cid = re.sub(r"[^A-Za-z0-9_\-\u4e00-\u9fa5]", "_", str(data.get("companyId") or data.get("enterprieName") or "company")).strip("_")
    if not cid:
        cid = "company"
    data["companyId"] = cid
    (COMPANIES_DIR / f"{cid}.json").write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    return data


def normalize_country(raw: str) -> str:
    if not raw:
        return ""
    s = raw.strip()
    enums = load_enums()
    countries = set(enums.get("countries", []))
    if s in countries:
        return s
    # Extract Chinese prefix if bilingual like "英国 United Kingdom"
    m_cn = re.match(r"^([\u4e00-\u9fa5()（）]+)", s)
    if m_cn and m_cn.group(1) in countries:
        return m_cn.group(1)
    mapping = enums.get("country_en_to_cn", {})
    if s in mapping:
        return mapping[s]
    low = s.lower()
    if low in mapping:
        return mapping[low]
    for k, v in mapping.items():
        if re.search(r"\b" + re.escape(k.lower()) + r"\b", low):
            return v
    for c in countries:
        if c in s:
            return c
    return s


def _norm_uni_en(s: str) -> str:
    s = s.lower().replace("univ.", "university").replace("inst.", "institute")
    s = re.sub(r"[^a-z0-9]+", " ", s).strip()
    return s


def match_university(name_cn: str = "", name_en: str = "", country: str = "") -> Tuple[str, str, str]:
    """
    Match against RCZX2025 official 4,567 universities dictionary.
    Returns (official_cn_or_其他, other_cn_detail, official_or_raw_en).
    """
    unis = load_universities()
    cn_clean = (name_cn or "").strip()
    en_clean = (name_en or "").strip()
    norm_en = _norm_uni_en(en_clean)

    # 1. Exact CN match
    if cn_clean:
        for u in unis:
            if u["cn"] == cn_clean:
                return u["cn"], "", en_clean or u["en"]
        # Suffix match (official dictionary often prefixes country, e.g. "英国伦敦国王学院")
        for u in unis:
            if u["cn"].endswith(cn_clean) and len(cn_clean) >= 4:
                return u["cn"], "", en_clean or u["en"]

    # 2. Exact / normalized EN match
    if norm_en:
        for u in unis:
            if _norm_uni_en(u["en"]) == norm_en:
                return u["cn"], "", u["en"]
        for u in unis:
            uen = _norm_uni_en(u["en"])
            if uen and (norm_en in uen or uen in norm_en) and min(len(norm_en), len(uen)) >= 12:
                return u["cn"], "", u["en"]

    fallback_other = cn_clean or en_clean or "未知院校"
    return "其他", fallback_other, en_clean or cn_clean


def match_cascade_path(kind: str, hints_text: str, fallback: Tuple[str, str, str]) -> Tuple[str, str, str]:
    """
    Deterministically pick the closest official 3-level cascade path from cascades.json.
    kind in {'technical_fields_paths', 'technical_expertise_paths', 'national_industry_paths'}
    """
    paths = load_cascades().get(kind, [])
    if not paths:
        return fallback
    text = (hints_text or "").lower()
    best_score = -1
    best_path = None

    # Helpful domain keyword expansions for English CVs
    domain_boosts = []
    if any(w in text for w in ["biosensor", "sensor", "electrochem", "nanomedicine", "drug", "pharma", "hiv", "virus", "medical", "医药", "药", "生物", "传感", "纳米", "临床"]):
        domain_boosts.extend(["生物医药", "医药", "医疗器械", "生物传感", "新药", "化学药", "纳米", "诊断"])
    if any(w in text for w in ["chip", "semiconductor", "ai", "algorithm", "software", "芯片", "集成电路", "人工智能", "软件"]):
        domain_boosts.extend(["新一代信息技术", "集成电路", "人工智能", "软件"])
    if any(w in text for w in ["material", "graphene", "polymer", "chemistry", "材料", "石墨烯", "化学", "高分子"]):
        domain_boosts.extend(["新材料", "纳米材料", "高分子", "化学"])

    augmented = text + " " + " ".join(domain_boosts)

    for p in paths:
        if len(p) < 3:
            continue
        score = 0
        for depth, seg in enumerate(p[:3]):
            weight = depth + 1
            if seg.lower() in augmented:
                score += 6 * weight
            else:
                # 2-char Chinese bigram overlap
                for i in range(len(seg) - 1):
                    bg = seg[i : i + 2]
                    if re.match(r"[\u4e00-\u9fa5]{2}", bg) and bg in augmented:
                        score += 1 * weight
        if score > best_score:
            best_score = score
            best_path = (p[0], p[1], p[2])

    if best_score <= 0 or not best_path:
        # Verify fallback exists or pick first valid
        for p in paths:
            if tuple(p[:3]) == fallback:
                return fallback
        return tuple(paths[0][:3])  # type: ignore[return-value]
    return best_path
