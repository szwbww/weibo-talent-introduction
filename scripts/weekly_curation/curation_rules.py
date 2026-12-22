#!/usr/bin/env python3
"""Pure rules, global holiday calendar, and config builders for weekly curated outreach."""

from __future__ import annotations

import datetime as dt
import re
import unicodedata
from typing import Any, Dict, Iterable, List, Optional, Sequence, Set, Tuple

WEEKLY_TAG_RE = re.compile(r"^20\d{2}(0[1-9]|1[0-2])W[1-5]$")
EXCLUDED_TAG = "curated_excluded"
LEGACY_EXCLUDE_TAG = "微软系邮箱"

TASK_NAME_EURASIA_AFRICA_OCEANIA = "周精选介绍信-欧亚非澳场"
TASK_NAME_AMERICAS = "周精选介绍信-美洲场"

GROUP_EURASIA_AFRICA_OCEANIA = "EURASIA_AFRICA_OCEANIA"
GROUP_AMERICAS = "AMERICAS"
GROUP_UNKNOWN = "UNKNOWN"

REGIONS_EURASIA_AFRICA_OCEANIA = [
    "Europe",
    "Africa",
    "Asia (Japan & Korea)",
    "Asia (Other)",
    "Oceania",
]
REGIONS_AMERICAS = [
    "North America",
    "South America",
]

DEFAULT_SENDER_ACCOUNTS = ["LuKai_QF", "WuWei_QF", "LiLei_QF"]
DEFAULT_EXPERT_TYPES = ["PRODUCTION_RND", "ACADEMIC_RND", "HYBRID_RND"]
DEFAULT_ALLOWED_STATES = ["deliverable", "unknown"]

MAINLAND_EMAIL_DOMAINS = {
    "163.com", "126.com", "qq.com", "foxmail.com", "sina.com", "sina.cn",
    "yeah.net", "sohu.com", "139.com", "189.cn", "aliyun.com", "sustech.edu",
}

HK_MO_TW_TERMS = (
    "hong kong", "macau", "macao", "taiwan", "taipei", "hsinchu",
    "kaohsiung", "tainan", "taichung", "香港", "澳门", "台湾", "臺灣",
)

MAINLAND_INSTITUTIONS = (
    "chinese academy of sciences",
    "chinese academy of engineering",
    "tsinghua university",
    "peking university",
    "zhejiang university",
    "fudan university",
    "shanghai jiao tong",
    "nanjing university",
    "university of science and technology of china",
    "harbin institute of technology",
    "xi'an jiaotong",
    "xian jiaotong",
    "wuhan university",
    "huazhong university",
    "sun yat-sen university",
    "sun yat sen university",
    "sichuan university",
    "beihang university",
    "tongji university",
    "nankai university",
    "tianjin university",
    "shandong university",
    "jilin university",
    "xiamen university",
    "southeast university",
    "central south university",
    "dalian university of technology",
    "northwestern polytechnical university",
    "beijing institute of technology",
    "south china university",
    "chongqing university",
    "electronic science and technology of china",
    "hefei university of technology",
    "ocean university of china",
    "soochow university",
    "shenzhen university",
    "southern university of science and technology",
    "westlake university",
    "中国科学院",
)

STUDENT_DOMAIN_LABELS = {
    "student", "students", "stu", "mails", "alumni", "alum", "postgrad", "grad",
}
STUDENT_SPECIFIC_DOMAINS = {
    "e.ntu.edu.sg", "u.nus.edu", "connect.ust.hk", "connect.hku.hk",
    "link.cuhk.edu.hk", "g.ucla.edu", "buckeyemail.osu.edu",
    "terpmail.umd.edu", "mymail.unisa.edu.au", "aggienetwork.com",
}
SENSITIVE_ORG_DOMAINS = {
    "anthropic.com", "openai.com", "deepmind.com", "x.ai", "palantir.com",
    "anduril.com", "scale.com", "lockheedmartin.com", "raytheon.com",
    "rtx.com", "northropgrumman.com", "boeing.com", "baesystems.com",
}
SANCTIONED_COUNTRIES = {"IR", "KP", "SY", "CU", "SD"}
SANCTIONED_DOMAINS = {"sharif.edu"}
FREE_WEBMAIL_DOMAINS = {
    "gmail.com", "googlemail.com", "yahoo.com", "ymail.com", "hotmail.com",
    "outlook.com", "live.com", "icloud.com", "me.com", "aol.com",
    "proton.me", "protonmail.com", "msn.com", "mac.com", "mail.ru", "inbox.ru",
    "gmx.com", "gmx.de", "web.de", "yandex.ru", "naver.com", "hanmail.net",
    "daum.net", "rediffmail.com", "mynet.com",
}
PUBLIC_OR_PLACEHOLDER_SEGMENTS = {
    "info", "admin", "office", "contact", "support", "team", "group", "lab", "labs",
    "dept", "department", "research", "faculty", "prof", "professor", "doctor",
    "chair", "dean", "director", "secretary", "mail", "email", "service", "user",
    "test", "sample", "synthetic", "example", "author", "expert", "member",
    "press", "media", "hr", "jobs", "career", "inquiry", "project", "center",
    "centre", "institute", "studio",
}
EMERITUS_TERMS = (
    "emeritus", "emerita", "professor emeritus", "professor emerita",
    "retired professor", "荣休", "退休",
)
PURE_THEORY_OR_HUMANITIES_TERMS = (
    "black hole", "cosmology and gravitation", "quantum chromodynamics",
    "galaxy formation", "string theory", "quantum gravity", "nuclear astrophysics",
    "variational analysis", "mathematical logic", "biological anthropology",
    "anthropology", "semiotics", "jurisprudence", "legal process",
    "criminology", "sociology", "archaeology", "theology",
    "ancient history", "literary criticism",
)

REASON_LABELS = {
    "MATH_PRIMARY_FIELD": "数学主方向（含应用数学、数学教育）",
    "MAINLAND_CHINA_TARGET": "中国大陆邮箱/机构（不符合海外申报）",
    "STUDENT_OR_ALUMNI_EMAIL": "学生/校友/学号或入学年份邮箱（资历不符或失效）",
    "SENSITIVE_ORG_EMAIL": "高敏感商业实验室或政府军工邮箱",
    "SANCTIONED_JURISDICTION": "受制裁/高退信合规风险国家或域名",
    "COAUTHOR_EMAIL_NAME_CONFLICT": "邮箱姓名与专家零对应（疑似合著者错绑）",
    "EMERITUS_OR_RETIRED_ROLE": "荣休/退休头衔",
    "RND_LEGACY_THEORY_OR_HUMANITIES": "纯理论/人文社科方向（难匹配企业课题）",
    "INDIA_LOCATION_EXCLUDED": "印度所在地/机构（后端准入规则排除范围）",
    "MISSING_RESEARCH_FIELD": "缺少研究方向（易致 0 回复）",
    "NOT_ADMITTED_OR_CONTACTED": "后端准入非 ADMITTED 或已建联/存在冲突",
    "DIAGNOSTIC_NOT_ELIGIBLE": "后端准入/发信预检未通过",
    "NON_RND_TYPE": "研发类型不在 RND 目标范围内",
}

_COUNTRY_TO_ISO: Dict[str, str] = {
    "benin": "BJ", "burkina faso": "BF", "cape verde": "CV", "malawi": "MW",
    "armenia": "AM", "yemen": "YE", "bahrain": "BH",
    # Americas
    "us": "US", "usa": "US", "united states": "US", "united states of america": "US",
    "ca": "CA", "canada": "CA", "mx": "MX", "mexico": "MX",
    "br": "BR", "brazil": "BR", "ar": "AR", "argentina": "AR", "cl": "CL", "chile": "CL",
    "co": "CO", "colombia": "CO", "pe": "PE", "peru": "PE", "uy": "UY", "uruguay": "UY",
    "ec": "EC", "ecuador": "EC", "ve": "VE", "venezuela": "VE", "bo": "BO", "bolivia": "BO",
    "py": "PY", "paraguay": "PY", "cr": "CR", "costa rica": "CR", "pa": "PA", "panama": "PA",
    "cu": "CU", "cuba": "CU", "do": "DO", "dominican republic": "DO", "gt": "GT", "guatemala": "GT",
    "pr": "PR", "puerto rico": "PR",
    # Europe
    "gb": "GB", "uk": "GB", "united kingdom": "GB", "de": "DE", "germany": "DE",
    "fr": "FR", "france": "FR", "it": "IT", "italy": "IT", "es": "ES", "spain": "ES",
    "nl": "NL", "netherlands": "NL", "be": "BE", "belgium": "BE", "ch": "CH", "switzerland": "CH",
    "at": "AT", "austria": "AT", "se": "SE", "sweden": "SE", "no": "NO", "norway": "NO",
    "dk": "DK", "denmark": "DK", "fi": "FI", "finland": "FI", "pl": "PL", "poland": "PL",
    "pt": "PT", "portugal": "PT", "ie": "IE", "ireland": "IE", "cz": "CZ", "czechia": "CZ",
    "czech republic": "CZ", "hu": "HU", "hungary": "HU", "ro": "RO", "romania": "RO",
    "gr": "GR", "greece": "GR", "si": "SI", "slovenia": "SI", "sk": "SK", "slovakia": "SK",
    "hr": "HR", "croatia": "HR", "bg": "BG", "bulgaria": "BG", "rs": "RS", "serbia": "RS",
    "ee": "EE", "estonia": "EE", "lv": "LV", "latvia": "LV", "lt": "LT", "lithuania": "LT",
    "lu": "LU", "luxembourg": "LU", "ua": "UA", "ukraine": "UA", "ru": "RU", "russia": "RU",
    "tr": "TR", "turkey": "TR", "türkiye": "TR", "cy": "CY", "cyprus": "CY",
    "mt": "MT", "malta": "MT", "is": "IS", "iceland": "IS", "xk": "XK", "kosovo": "XK",
    # Oceania
    "au": "AU", "australia": "AU", "nz": "NZ", "new zealand": "NZ",
    # Africa
    "za": "ZA", "south africa": "ZA", "eg": "EG", "egypt": "EG", "ma": "MA", "morocco": "MA",
    "tn": "TN", "tunisia": "TN", "dz": "DZ", "algeria": "DZ", "ng": "NG", "nigeria": "NG",
    "ke": "KE", "kenya": "KE", "et": "ET", "ethiopia": "ET", "gh": "GH", "ghana": "GH",
    "tz": "TZ", "tanzania": "TZ", "ug": "UG", "uganda": "UG", "sn": "SN", "senegal": "SN",
    "cm": "CM", "cameroon": "CM", "ci": "CI", "ivory coast": "CI", "rw": "RW", "rwanda": "RW",
    "zw": "ZW", "zimbabwe": "ZW", "zm": "ZM", "zambia": "ZM", "bw": "BW", "botswana": "BW",
    "na": "NA", "namibia": "NA", "mu": "MU", "mauritius": "MU", "sd": "SD", "sudan": "SD",
    "ly": "LY", "libya": "LY", "ao": "AO", "angola": "AO", "mz": "MZ", "mozambique": "MZ",
    "ss": "SS", "south sudan": "SS", "bi": "BI", "burundi": "BI", "mg": "MG", "madagascar": "MG",
    # Asia & Middle East
    "jp": "JP", "japan": "JP", "kr": "KR", "south korea": "KR", "korea": "KR",
    "sg": "SG", "singapore": "SG", "my": "MY", "malaysia": "MY", "th": "TH", "thailand": "TH",
    "vn": "VN", "vietnam": "VN", "id": "ID", "indonesia": "ID", "ph": "PH", "philippines": "PH",
    "il": "IL", "israel": "IL", "ae": "AE", "uae": "AE", "united arab emirates": "AE",
    "sa": "SA", "saudi arabia": "SA", "qa": "QA", "qatar": "QA", "kw": "KW", "kuwait": "KW",
    "om": "OM", "oman": "OM", "jo": "JO", "jordan": "JO", "lb": "LB", "lebanon": "LB",
    "ir": "IR", "iran": "IR", "iq": "IQ", "iraq": "IQ", "sy": "SY", "syria": "SY",
    "pk": "PK", "pakistan": "PK", "bd": "BD", "bangladesh": "BD", "lk": "LK", "sri lanka": "LK",
    "hk": "HK", "hong kong": "HK", "mo": "MO", "macau": "MO", "macao": "MO",
    "tw": "TW", "taiwan": "TW", "kz": "KZ", "kazakhstan": "KZ", "uz": "UZ", "uzbekistan": "UZ",
    "in": "IN", "india": "IN", "kp": "KP", "north korea": "KP",
}

_CCTLD_TO_ISO: Dict[str, str] = {
    "ch": "CH", "de": "DE", "uk": "GB", "fr": "FR", "it": "IT", "es": "ES",
    "nl": "NL", "be": "BE", "at": "AT", "se": "SE", "no": "NO", "dk": "DK",
    "fi": "FI", "pl": "PL", "pt": "PT", "ie": "IE", "cz": "CZ", "gr": "GR",
    "hu": "HU", "ro": "RO", "si": "SI", "sk": "SK", "hr": "HR", "bg": "BG",
    "rs": "RS", "ee": "EE", "lv": "LV", "lt": "LT", "lu": "LU", "ru": "RU",
    "ua": "UA", "is": "IS", "au": "AU", "nz": "NZ", "ca": "CA", "mx": "MX",
    "br": "BR", "ar": "AR", "cl": "CL", "co": "CO", "pe": "PE", "uy": "UY",
    "za": "ZA", "ng": "NG", "ke": "KE", "gh": "GH", "ug": "UG", "ph": "PH",
    "jp": "JP", "kr": "KR", "sg": "SG", "my": "MY", "hk": "HK", "tw": "TW",
    "mo": "MO", "id": "ID", "th": "TH", "vn": "VN", "in": "IN", "il": "IL",
    "tr": "TR", "sa": "SA", "ae": "AE", "qa": "QA", "kw": "KW", "om": "OM",
    "jo": "JO", "eg": "EG", "dz": "DZ", "ma": "MA", "tn": "TN", "pk": "PK",
    "bd": "BD", "ir": "IR", "cy": "CY", "sd": "SD",
}

NON_US_BARE_EDU = {"skku.edu", "sustech.edu", "sharif.edu"}

EUROPE_ISOS = {
    "GB", "DE", "FR", "IT", "ES", "NL", "BE", "CH", "AT", "SE", "NO", "DK", "FI",
    "PL", "PT", "IE", "CZ", "HU", "RO", "GR", "SI", "SK", "HR", "BG", "RS", "EE",
    "LV", "LT", "LU", "UA", "MT", "IS", "XK", "CY",
}
AMERICAS_ISOS = {
    "US", "CA", "MX", "BR", "AR", "CL", "CO", "PE", "UY", "EC", "VE", "BO",
    "PY", "CR", "PA", "CU", "DO", "GT", "PR",
}
LATAM_ISOS = {
    "MX", "BR", "AR", "CL", "CO", "PE", "UY", "EC", "VE", "BO", "PY", "CR",
    "PA", "CU", "DO", "GT", "PR",
}
OCEANIA_ISOS = {"AU", "NZ"}
SOUTHERN_SUMMER_CLOSURE_ISOS = {"AU", "NZ", "ZA"}
CHRISTMAS_CLOSURE_ISOS = EUROPE_ISOS | AMERICAS_ISOS | {"NG", "KE", "GH", "UG", "PH"}
EAST_SE_ASIA_XMAS_1DAY_ISOS = {"KR", "SG", "MY", "HK", "TW", "ID", "IN"}
LUNAR_NEW_YEAR_ISOS = {"SG", "MY", "HK", "TW", "KR", "VN"}
ISLAMIC_EID_ISOS = {"SA", "AE", "QA", "KW", "OM", "JO", "EG", "DZ", "MA", "TN", "TR", "MY", "ID", "PK", "BD"}
EASTER_CLOSURE_ISOS = EUROPE_ISOS | {"AU", "NZ", "CA", "ZA", "PH"} | LATAM_ISOS
FRIDAY_WEEKEND_ISOS = {"SA", "AE", "QA", "KW", "OM", "EG", "IL", "DZ"}

# Fixed MM-DD recurring windows: (start_md, end_md, countries_or_None_for_all, label, defer_hint)
_FIXED_HOLIDAYS: List[Tuple[Tuple[int, int], Tuple[int, int], Optional[Set[str]], str, str]] = [
    ((12, 20), (1, 10), SOUTHERN_SUMMER_CLOSURE_ISOS, "圣诞-新年及南半球高校盛夏封校假", "建议顺延至 1 月中旬返校后"),
    ((12, 20), (1, 4), CHRISTMAS_CLOSURE_ISOS, "圣诞节与新年封校假 (Winter Recess)", "建议顺延至节后 202701W2（1 月 5 日后）"),
    ((12, 29), (1, 4), {"JP"}, "日本年末年始休業", "建议顺延至 1 月 5 日后"),
    ((12, 29), (1, 8), {"RU"}, "俄罗斯新年东正教长假", "建议顺延至 1 月 9 日后"),
    ((12, 31), (1, 3), None, "元旦跨年公休", "建议顺延至 1 月 4 日后"),
    ((12, 25), (12, 25), EAST_SE_ASIA_XMAS_1DAY_ISOS, "圣诞节单日公休 (12/25)", "建议避开周五 12/25，仅周二至周四发送"),
    ((4, 29), (5, 6), {"JP"}, "日本黄金周 (Golden Week)", "建议顺延至节后一周"),
    ((8, 11), (8, 16), {"JP"}, "日本盂兰盆节 (Obon)", "建议顺延至节后一周"),
    ((7, 3), (7, 5), {"US"}, "美国独立日假期 (Independence Day)", "建议顺延至节后一周"),
]

# Floating holidays for 2026-2027: (start_date, end_date, countries, label, defer_hint)
_FLOATING_HOLIDAYS: List[Tuple[dt.date, dt.date, Set[str], str, str]] = [
    (dt.date(2026, 2, 14), dt.date(2026, 2, 22), LUNAR_NEW_YEAR_ISOS, "农历春节/韩国 설날/越南 Tết", "建议顺延至节后一周"),
    (dt.date(2027, 2, 4), dt.date(2027, 2, 12), LUNAR_NEW_YEAR_ISOS, "农历春节/韩国 설날/越南 Tết", "建议顺延至节后一周"),
    (dt.date(2026, 3, 18), dt.date(2026, 3, 24), ISLAMIC_EID_ISOS, "伊斯兰开斋节 (Eid al-Fitr)", "建议顺延至节后一周"),
    (dt.date(2027, 3, 7), dt.date(2027, 3, 13), ISLAMIC_EID_ISOS, "伊斯兰开斋节 (Eid al-Fitr)", "建议顺延至节后一周"),
    (dt.date(2026, 4, 2), dt.date(2026, 4, 7), EASTER_CLOSURE_ISOS, "西方复活节周 (Easter)", "建议顺延至节后一周"),
    (dt.date(2027, 3, 25), dt.date(2027, 3, 30), EASTER_CLOSURE_ISOS, "西方复活节周 (Easter)", "建议顺延至节后一周"),
    (dt.date(2026, 5, 25), dt.date(2026, 5, 31), ISLAMIC_EID_ISOS, "伊斯兰宰牲节 (Eid al-Adha)", "建议顺延至节后一周"),
    (dt.date(2027, 5, 14), dt.date(2027, 5, 20), ISLAMIC_EID_ISOS, "伊斯兰宰牲节 (Eid al-Adha)", "建议顺延至节后一周"),
    (dt.date(2026, 9, 11), dt.date(2026, 10, 4), {"IL"}, "以色列犹太新年/赎罪日/住棚节", "建议顺延至 10 月上旬后"),
    (dt.date(2026, 9, 23), dt.date(2026, 9, 27), {"KR"}, "韩国秋夕 (Chuseok)", "建议顺延至节后一周"),
    (dt.date(2027, 9, 13), dt.date(2027, 9, 17), {"KR"}, "韩国秋夕 (Chuseok)", "建议顺延至节后一周"),
    (dt.date(2027, 4, 21), dt.date(2027, 4, 29), {"IL"}, "以色列逾越节 (Passover)", "建议顺延至节后一周"),
    (dt.date(2027, 10, 1), dt.date(2027, 10, 24), {"IL"}, "以色列犹太新年/赎罪日/住棚节", "建议顺延至 10 月下旬后"),
    (dt.date(2026, 11, 25), dt.date(2026, 11, 29), {"US"}, "美国感恩节周 (Thanksgiving)", "建议顺延至节后一周"),
    (dt.date(2027, 11, 24), dt.date(2027, 11, 28), {"US"}, "美国感恩节周 (Thanksgiving)", "建议顺延至节后一周"),
]

_REGION_REPRESENTATIVE_ISOS: Dict[str, Set[str]] = {
    "Europe": {"DE", "GB", "FR", "IT", "ES", "NL"},
    "North America": {"US", "CA"},
    "South America": {"BR", "AR", "CL"},
    "Oceania": {"AU", "NZ"},
    "Asia (Japan & Korea)": {"JP", "KR"},
    "Asia (Other)": {"SG", "MY", "IL", "TR", "SA", "AE"},
    "Africa": {"EG", "ZA", "DZ", "MA"},
}


def validate_weekly_tag(tag: str) -> str:
    """Validate YYYYMMWn tag format (e.g. 202606W1, 202612W4)."""
    cleaned = (tag or "").strip()
    if not WEEKLY_TAG_RE.match(cleaned):
        raise ValueError(
            f"Invalid weekly tag '{tag}'. Expected YYYYMMWn such as 202606W1 or 202612W4."
        )
    return cleaned


def _iter_dates(start: dt.date, end: dt.date) -> Iterable[dt.date]:
    cur = start
    while cur <= end:
        yield cur
        cur += dt.timedelta(days=1)


def _in_mmdd_window(d: dt.date, start_md: Tuple[int, int], end_md: Tuple[int, int]) -> bool:
    md = (d.month, d.day)
    if start_md <= end_md:
        return start_md <= md <= end_md
    return md >= start_md or md <= end_md


def _extract_country_codes(expert: Dict[str, Any]) -> Set[str]:
    codes: Set[str] = set()
    raw_country = (expert.get("country") or "").strip().lower()
    if raw_country:
        iso = _COUNTRY_TO_ISO.get(raw_country)
        if iso:
            codes.add(iso)
        elif len(raw_country) == 2 and raw_country.isalpha():
            codes.add(raw_country.upper())

    email = (expert.get("email") or "").strip().lower()
    if "@" in email:
        domain = email.split("@", 1)[1]
        parts = domain.split(".")
        tld = parts[-1]
        if tld in _CCTLD_TO_ISO:
            codes.add(_CCTLD_TO_ISO[tld])
        elif tld == "edu" and domain not in NON_US_BARE_EDU:
            codes.add("US")
    return codes


def canonical_country(expert: Dict[str, Any]) -> str:
    """Normalize country name/code to uppercase ISO-2 when known (e.g. Japan -> JP)."""
    raw = (expert.get("country") or "").strip()
    if raw:
        iso = _COUNTRY_TO_ISO.get(raw.lower())
        if iso:
            return iso
        if len(raw) == 2 and raw.isalpha():
            return raw.upper()
    return raw


def is_free_webmail(email: Optional[str]) -> bool:
    raw = (email or "").strip().lower()
    if "@" not in raw:
        return False
    domain = raw.split("@", 1)[1]
    if re.fullmatch(r"yahoo\.(?:(?:com|co)\.)?[a-z]{2}", domain):
        return True
    return _matches_domain_or_subdomain(domain, FREE_WEBMAIL_DOMAINS)


def evaluate_holiday_conflict(
    expert: Dict[str, Any],
    send_start: dt.date,
    send_end: dt.date,
) -> Optional[str]:
    """Return a concise Chinese defer reason if any target country/email-domain hits a major holiday."""
    if send_end < send_start:
        raise ValueError("send_end must be >= send_start")
    codes = _extract_country_codes(expert)
    days = list(_iter_dates(send_start, send_end))

    for d in days:
        for start_md, end_md, target_isos, label, defer_hint in _FIXED_HOLIDAYS:
            if not _in_mmdd_window(d, start_md, end_md):
                continue
            if target_isos is None:
                return f"{d.isoformat()} 命中全球「{label}」，{defer_hint}"
            matched = sorted(codes & target_isos)
            if matched:
                return f"{'/'.join(matched)} 命中「{label}」，{defer_hint}"
        for f_start, f_end, target_isos, label, defer_hint in _FLOATING_HOLIDAYS:
            if f_start <= d <= f_end:
                matched = sorted(codes & target_isos)
                if matched:
                    return f"{'/'.join(matched)} 命中「{label}」，{defer_hint}"

    if days and all(d.weekday() == 4 for d in days):
        matched_fri = sorted(codes & FRIDAY_WEEKEND_ISOS)
        if matched_fri:
            return f"{'/'.join(matched_fri)} 周五为当地主麻日/安息日周末，建议改周二至周四发送"
    return None


def region_fully_on_holiday(region_name: str, send_start: dt.date, send_end: dt.date) -> bool:
    """Return True if all representative countries in a region hit holiday conflicts across the window."""
    reps = _REGION_REPRESENTATIVE_ISOS.get(region_name)
    if not reps:
        return False
    return all(
        evaluate_holiday_conflict({"country": iso}, send_start, send_end) is not None
        for iso in reps
    )


def classify_schedule_group(country_or_region: Optional[str]) -> str:
    """Map country code, country name, or region name to schedule group."""
    raw = (country_or_region or "").strip().lower()
    if not raw:
        return GROUP_UNKNOWN
    if raw in ("north america", "south america"):
        return GROUP_AMERICAS
    if raw in ("europe", "africa", "asia", "asia (japan & korea)", "asia (other)", "oceania"):
        return GROUP_EURASIA_AFRICA_OCEANIA
    iso = _COUNTRY_TO_ISO.get(raw) or (raw.upper() if len(raw) == 2 and raw.isalpha() else None)
    if iso in AMERICAS_ISOS:
        return GROUP_AMERICAS
    if iso:
        return GROUP_EURASIA_AFRICA_OCEANIA
    return GROUP_UNKNOWN


def schedule_group_label(group: str) -> str:
    if group == GROUP_EURASIA_AFRICA_OCEANIA:
        return TASK_NAME_EURASIA_AFRICA_OCEANIA
    if group == GROUP_AMERICAS:
        return TASK_NAME_AMERICAS
    return "待确认地区"


def _matches_domain_or_subdomain(domain: str, blocked: Sequence[str] | Set[str]) -> bool:
    return any(domain == b or domain.endswith(f".{b}") for b in blocked)


def _fold_ascii(text: str, expand_umlauts: bool) -> str:
    lowered = text.lower()
    if expand_umlauts:
        lowered = lowered.replace("ä", "ae").replace("ö", "oe").replace("ü", "ue")
    lowered = (
        lowered.replace("ß", "ss")
        .replace("ø", "o")
        .replace("ł", "l")
        .replace("æ", "ae")
        .replace("œ", "oe")
    )
    decomposed = unicodedata.normalize("NFKD", lowered)
    return "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")


def split_display_name(display_name: Optional[str]) -> Tuple[str, str]:
    tokens = [t for t in (display_name or "").strip().split() if t]
    if len(tokens) < 2:
        return (tokens[0] if tokens else ""), ""
    return " ".join(tokens[:-1]), tokens[-1]


def _has_coauthor_conflict(local_part: str, given_names: str, family_names: str) -> bool:
    if not local_part or not given_names or not family_names:
        return False
    raw_segments = re.split(r"[._-]+", local_part)
    segments = [re.sub(r"\d+$", "", seg) for seg in raw_segments]
    segments = [seg for seg in segments if seg]
    if len(segments) < 2:
        return False
    if any(not re.fullmatch(r"[a-z]+", seg) for seg in segments):
        return False
    if any(seg in PUBLIC_OR_PLACEHOLDER_SEGMENTS for seg in segments):
        return False

    words: Set[str] = set()
    for part in (given_names, family_names):
        for expand in (False, True):
            folded = _fold_ascii(part, expand)
            tokens = [t for t in re.split(r"[^a-z]+", folded) if t]
            words.update(t for t in tokens if len(t) >= 2)
            joined = "".join(tokens)
            if len(joined) >= 2:
                words.add(joined)
    if not words:
        return False

    g_base = [t for t in re.split(r"[^a-z]+", _fold_ascii(given_names, False)) if t]
    f_base = [t for t in re.split(r"[^a-z]+", _fold_ascii(family_names, False)) if t]
    initials = {w[0] for w in (g_base + f_base)}
    g_init = "".join(w[0] for w in g_base)
    f_init = "".join(w[0] for w in f_base)
    initial_strings = {s for s in (g_init, f_init, g_init + f_init, f_init + g_init) if len(s) >= 2}

    def match_word(seg: str) -> bool:
        if seg in initial_strings:
            return True
        return any(
            len(w) >= 2 and (
                seg == w
                or w.startswith(seg)
                or seg.startswith(w)
                or (len(seg) >= 4 and len(w) >= 4 and seg[:4] == w[:4])
            )
            for w in words
        )

    def match_init(seg: str) -> bool:
        return bool(seg) and all(ch in initials for ch in seg)

    long_segs = [s for s in segments if len(s) >= 3]
    short_segs = [s for s in segments if 1 <= len(s) <= 2]

    if len(long_segs) >= 2:
        return not any(match_word(s) for s in long_segs) and not any(
            match_init(s) for s in short_segs
        )
    if len(segments) == 2 and len(short_segs) == 1:
        init_seg = short_segs[0]
        last_seg = next(s for s in segments if s != init_seg)
        if len(last_seg) >= 5:
            return not match_init(init_seg) and not match_word(last_seg)
    return False


MATH_PRIMARY_FIELD = re.compile(
    r"\b(?:mathematics?|mathematical|algebra\w*|differential equations?|graph theory|"
    r"number theory|functional analysis|operator theory|fixed points?|banach\w*|"
    r"combinatori\w*|matrix theory|geometry and topology|probability theory|"
    r"complex analysis|dynamical systems?|matrices|inequalit\w*|riemann\w*|nonlinear analysis)\b"
    r"|数学|微分方程|图论|动力系统|代数|数论|泛函分析",
    re.IGNORECASE,
)


def has_math_primary_field(fields: Optional[str]) -> bool:
    primary = re.split(r"[,，;；、\n]", (fields or "").strip(), maxsplit=1)[0]
    return bool(MATH_PRIMARY_FIELD.search(primary))


def evaluate_candidate_safety(expert: Dict[str, Any]) -> List[str]:
    """Local mirror of backend OutreachTargetSafetyRules + sanctioned + emeritus/theory checks."""
    reasons: List[str] = []
    email = (expert.get("email") or "").strip().lower()
    local_part = ""
    domain = ""
    if "@" in email:
        raw_local, domain = email.split("@", 1)
        local_part = raw_local.split("+", 1)[0]

    institution = (expert.get("institution") or "").strip().lower()
    institution_type = (expert.get("institutionType") or "").strip().lower()
    country_codes = _extract_country_codes(expert)

    # 1) Mainland China
    mainland_email = domain == "cn" or domain.endswith(".cn") or _matches_domain_or_subdomain(
        domain, MAINLAND_EMAIL_DOMAINS
    )
    mainland_inst = bool(institution) and not any(t in institution for t in HK_MO_TW_TERMS) and any(
        t in institution for t in MAINLAND_INSTITUTIONS
    )
    if mainland_email or mainland_inst:
        reasons.append("MAINLAND_CHINA_TARGET")

    # 2) Student / alumni / academic numeric ID / cohort year
    if domain:
        labels = domain.split(".")
        is_student_domain = any(lbl in STUDENT_DOMAIN_LABELS for lbl in labels) or _matches_domain_or_subdomain(
            domain, STUDENT_SPECIFIC_DOMAINS
        )
        is_academic = (
            "edu" in labels
            or "ac" in labels
            or ".edu." in domain
            or ".ac." in domain
            or "uni-" in domain
            or ".uni." in domain
            or institution_type == "education"
        )
        is_numeric_or_cohort_student = bool(
            is_academic and local_part and (
                re.fullmatch(r"(?:[a-z]{1,2})?\d{7,}", local_part)
                or re.fullmatch(r".*\.(?:19|20)\d{2}", local_part)
            )
        )
        if is_student_domain or is_numeric_or_cohort_student:
            reasons.append("STUDENT_OR_ALUMNI_EMAIL")

    # 3) Sensitive AI labs & gov/mil
    if domain and (
        _matches_domain_or_subdomain(domain, SENSITIVE_ORG_DOMAINS)
        or domain in ("gov", "mil")
        or domain.endswith((".gov", ".mil"))
        or ".gov." in domain
        or ".mil." in domain
    ):
        reasons.append("SENSITIVE_ORG_EMAIL")

    # 4) Sanctioned jurisdictions / high-compliance-risk domains & backend excluded locations (IN)
    if (country_codes & SANCTIONED_COUNTRIES) or (domain and _matches_domain_or_subdomain(domain, SANCTIONED_DOMAINS)):
        reasons.append("SANCTIONED_JURISDICTION")
    if "IN" in country_codes:
        reasons.append("INDIA_LOCATION_EXCLUDED")

    # 5) Coauthor email name mismatch
    given = (expert.get("givenNames") or "").strip()
    family = (expert.get("familyNames") or "").strip()
    if not (given and family):
        given, family = split_display_name(expert.get("displayName"))
    if _has_coauthor_conflict(local_part, given, family):
        reasons.append("COAUTHOR_EMAIL_NAME_CONFLICT")

    # 6) Emeritus / retired
    employment = (expert.get("employment") or "").strip().lower()
    if any(
        re.search(rf"(?<![a-z0-9_]){re.escape(term)}(?![a-z0-9_])", employment)
        if term.isascii()
        else term in employment
        for term in EMERITUS_TERMS
    ):
        reasons.append("EMERITUS_OR_RETIRED_ROLE")

    # 7) Pure theory / humanities when production score is 0
    prod_score = expert.get("expertProductionScore") or 0
    raw_fields = (expert.get("researchFields") or "").strip().lower()
    if has_math_primary_field(raw_fields):
        reasons.append("MATH_PRIMARY_FIELD")
    keyword = (expert.get("keyword") or "").strip().lower()
    combined_field_text = f"{raw_fields} {keyword}".strip()
    if prod_score == 0 and combined_field_text:
        if any(term in combined_field_text for term in PURE_THEORY_OR_HUMANITIES_TERMS):
            reasons.append("RND_LEGACY_THEORY_OR_HUMANITIES")

    return reasons


def polish_primary_research_field(raw_fields: Optional[str]) -> str:
    """Turn comma-separated OpenAlex topics into a concise natural English phrase."""
    if not raw_fields:
        return ""
    parts = [re.sub(r"\s+", " ", p.strip()) for p in raw_fields.split(",")]
    parts = [p for p in parts if p]
    if not parts:
        return ""
    cleaned: List[str] = []
    for p in parts[:3]:
        p = re.sub(r"^and\s+", "", p, flags=re.IGNORECASE).strip()
        p = re.sub(
            r"\b(Techniques|Applications|Methods|Research|Studies|Analysis)\b$",
            "",
            p,
            flags=re.IGNORECASE,
        ).strip()
        p = re.sub(r"\s+and\s*$", "", p, flags=re.IGNORECASE).strip()
        if p and p.lower() not in {c.lower() for c in cleaned}:
            cleaned.append(p)
    if not cleaned:
        result = parts[0]
    elif len(cleaned) == 1:
        result = cleaned[0]
    elif len(cleaned) == 2:
        result = f"{cleaned[0]} and {cleaned[1]}"
    else:
        result = f"{cleaned[0]}, {cleaned[1]}, and {cleaned[2]}"
    return re.sub(r"\band\s+and\b", "and", result, flags=re.IGNORECASE)


def format_reasons_zh(codes: Iterable[str]) -> str:
    items = [REASON_LABELS.get(c, c) for c in codes]
    return "；".join(dict.fromkeys(items))


def rank_key(expert: Dict[str, Any]) -> Tuple[int, int, int]:
    """Local quality sort fallback: productionScore DESC, citationCount DESC, worksCount DESC."""
    prod = int(expert.get("expertProductionScore") or 0)
    cits = int(expert.get("citationCount") or 0)
    works = int(expert.get("worksCount") or 0)
    return (prod, cits, works)


def build_dual_timezone_task_configs(
    weekly_tag: str,
    template_id: int = 13,
    round_size: int = 45,
    auto_enabled: bool = False,
    eurasia_cron: str = "0 0 15-18 ? * TUE-FRI",
    eurasia_round_size: Optional[int] = None,
    americas_round_size: Optional[int] = None,
) -> List[Dict[str, Any]]:
    """Build Option 2 dual-timezone configs (Eurasia/Africa/Oceania + Americas)."""
    tag = validate_weekly_tag(weekly_tag)
    exclude_tags = [LEGACY_EXCLUDE_TAG, EXCLUDED_TAG]
    common: Dict[str, Any] = {
        "mailType": "INTRODUCTION",
        "autoEnabled": bool(auto_enabled),
        "roundsPerRun": 1,
        "perMailIntervalMs": 10000,
        "perRoundIntervalMs": 60000,
        "selfCheckTtlMinutes": 30,
        "funnelLevel": "CANDIDATE",
        "tags": [tag],
        "excludeTags": exclude_tags,
        "emailDomains": [],
        "discipline": None,
        "operatorStatuses": ["NOT_CONTACTED"],
        "expertTypes": list(DEFAULT_EXPERT_TYPES),
        "senderAccountCodes": list(DEFAULT_SENDER_ACCOUNTS),
        "templateId": int(template_id),
        "gateFilterEnabled": True,
        "researchDirectionFilter": "PRESENT",
        "emailVerificationEnabled": True,
        "excludeVerifiedUnavailableEmails": True,
        "emailVerificationAllowedStates": list(DEFAULT_ALLOWED_STATES),
    }
    return [
        {
            **common,
            "configName": TASK_NAME_EURASIA_AFRICA_OCEANIA,
            "cron": eurasia_cron,
            "roundSize": int(eurasia_round_size if eurasia_round_size is not None else round_size),
            "regions": list(REGIONS_EURASIA_AFRICA_OCEANIA),
        },
        {
            **common,
            "configName": TASK_NAME_AMERICAS,
            "cron": "0 0 21-23 ? * TUE-FRI",
            "roundSize": int(americas_round_size if americas_round_size is not None else round_size),
            "regions": list(REGIONS_AMERICAS),
        },
    ]
