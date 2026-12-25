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
EMPIRICAL_LIVE_VERIFICATION_PASS_RATE = 0.57
RECOMMENDED_POOL_BUFFER_MULTIPLIER = 1.8


def recommended_eligible_pool_size(
    target_sends: int,
    allowed_states: Sequence[str] = DEFAULT_ALLOWED_STATES,
) -> int:
    """Estimate eligible-before-live-verification pool size needed to achieve target_sends."""
    if target_sends <= 0:
        return 0
    states = {str(s or "").strip().lower() for s in allowed_states if str(s or "").strip()}
    multiplier = RECOMMENDED_POOL_BUFFER_MULTIPLIER if "risky" not in states else 1.2
    return int(round(target_sends * multiplier))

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
    "MANUAL_NEGATIVE_TAG": "人工负向标签（专业/职称/学历不合适、邮箱异常或拒绝等）",
    "NON_STEM_DISCIPLINE": "ES 学科分类为非 STEM（人文社科）",
    "NON_TARGET_DISCIPLINE": "非目标产业研发专业（临床/口腔/兽医/食品农林/社科经管法教/纯天文粒子/生态水文）",
    "OUTSIDE_TARGET_WHITELIST": "未命中核心产业研发正向白名单（计算机/AI/电子通信/机械制造/材料化工/能源/应用物理/生医工）",
    "MATH_PRIMARY_FIELD": "数学主方向或数学/统计院系（含应用数学、数学教育）",
    "DEGREE_OR_TITLE_UNQUALIFIED": "学历不符或无明确博士证据且未见副教授及以上职称",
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

MATH_DEPARTMENT_RE = re.compile(
    r"\b(?:department|faculty|school|institute|college)\s+of\s+(?:pure\s+|applied\s+|computational\s+)?(?:mathematics?|statistics?)\b"
    r"|\binstitute\s+of\s+statistical\s+mathematics\b"
    r"|\bcombinatorial\s+mathematics\b",
    re.IGNORECASE,
)

MANUAL_NEGATIVE_TAG_SUBSTRINGS = (
    "专业不合适",
    "职称不合适",
    "学历不合适",
    "年龄不合适",
    "国籍不合适",
    "不合适",
    "不符合",
    "不匹配",
    "邮箱异常",
    "拒绝合作",
    "拒绝申报",
    "黑名单",
    "已退休",
    "非博士",
)


def has_manual_negative_tag(tags: Optional[Iterable[str]]) -> Optional[str]:
    """Return the first manual negative/exclusion tag matched on an expert profile, else None."""
    for raw in tags or ():
        tag = str(raw or "").strip()
        if not tag:
            continue
        if tag in (EXCLUDED_TAG, LEGACY_EXCLUDE_TAG):
            return tag
        if any(term in tag for term in MANUAL_NEGATIVE_TAG_SUBSTRINGS):
            return tag
    return None


NON_TARGET_DISCIPLINE_RULES: List[Tuple[str, re.Pattern[str]]] = [
    (
        "工业生物/微生物/发酵/生物燃料",
        re.compile(
            r"\b(?:microbial\s+metabolic|metabolic\s+engineering|bioproduction|bioprocess\w*|"
            r"microbiology|microbial\s+ecology|microbial\s+fermentation|industrial\s+microbiology|"
            r"biofuel\w*|biodiesel|bioethanol|biogas|bioconversion|biomass\s+conversion|"
            r"anaerobic\s+digestion|lignocellulos\w*|enzymatic\s+hydrolysis|biorefiner\w*|"
            r"fermentation\s+technology|institute\s+of\s+agricultural\s+technology|"
            r"department\s+of\s+microbiology|school\s+of\s+biotechnology|faculty\s+of\s+biotechnology)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "口腔/牙科",
        re.compile(
            r"\b(?:dentistry|dental\s+implant|dental\s+materials?|periodontal|periodontitis|"
            r"oral\s+microbiology|orthodont\w*|endodont\w*|stomatology|prosthodont\w*|"
            r"college\s+of\s+dentistry|school\s+of\s+dentistry|faculty\s+of\s+dentistry)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "食品科学/营养/食用油/精油/农产加工",
        re.compile(
            r"\b(?:food\s+science|food\s+tech\w*|food\s+quality|food\s+safety|food\s+processing|"
            r"food\s+microbiology|food\s+chemistry|food\s+engineering|food\s+drying|food\s+packaging|"
            r"food\s+composition|food\s+and\s+agricultural|"
            r"probiotics?|fermented\s+foods?|edible\s+oils?|essential\s+oils?|postharvest|"
            r"phytochemical\w*|phytochemistry|medicinal\s+plant|flavonoids?\s+in\s+medical|"
            r"vitamin\s+c\s+and\s+antioxidants?|agricultural\s+engineering)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "临床医学/护理/兽医/公卫",
        re.compile(
            r"\b(?:veterinary|nursing|clinical\s+medicine|internal\s+medicine|"
            r"coronary\s+interventions?|congenital\s+heart|osteoarthritis|cardiac\s+imaging|"
            r"hiv/aids|hiv\s+research|public\s+health|epidemiology|"
            r"lung\s+cancer\s+diagnosis|gastric\s+cancer|colorectal\s+cancer|hepatocellular\s+carcinoma|"
            r"mri\s+in\s+cancer\s+diagnosis|cancer-related\s+molecular|cardiac\s+tumors?|atrial\s+fibrillation|"
            r"inflammatory\s+bowel\s+disease|pancreatic\s+function\s+and\s+diabetes|retinal\s+diseases?|"
            r"bone\s+metabolism\s+and\s+diseases?|gut\s+microbiota|sars-cov-2\s+and\s+covid-19|"
            r"chronic\s+obstructive\s+pulmonary|asthma\s+and\s+respiratory|"
            r"acute\s+myeloid\s+leukemia|acute\s+lymphoblastic\s+leukemia|hematopoietic\s+stem\s+cell|"
            r"dermatologic\s+treatments?|acute\s+kidney\s+injury|"
            r"pediatric\s+surgery|orthop[ae]dic\s+surgery|general\s+surgery|dental\s+surgery|"
            r"ruminant\s+nutrition|reproductive\s+physiology\s+in\s+livestock|animal\s+nutrition|"
            r"meat\s+and\s+animal\s+product|"
            r"college\s+of\s+medicine|school\s+of\s+medicine|faculty\s+of\s+medicine|medical\s+college|"
            r"children'?s\s+hospital|severance\s+hospital|dongsan\s+hospital|medical\s+center)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "人文/社科/经管/法学/教育/心理/体育",
        re.compile(
            r"\b(?:legal\s+and\s+regulatory|jurisprudence|criminology|law\s+school|faculty\s+of\s+law|"
            r"linguistic|literary\s+studies|literary\s+criticism|philosophy|theology|islamic\s+studies|religion|"
            r"sociology|anthropology|archaeology|political\s+science|public\s+policy|public\s+administration|"
            r"e-government|international\s+relations|psychological\s+science|evolutionary\s+psychology|"
            r"psychotherapy|mental\s+health|"
            r"science\s+education|engineering\s+education|higher\s+education|teacher\s+education|"
            r"educational\s+methods|online\s+and\s+blended\s+learning|innovative\s+teaching|pedagogy|curriculum|"
            r"tourism|hospitality|digital\s+marketing|accounting|banking|corporate\s+governance|"
            r"entrepreneurship|macroeconomics|microeconomics|econometrics|economic\s+growth|"
            r"climate\s+change\s+policy\s+and\s+economics|pharmaceutical\s+economics|health\s+systems|"
            r"physical\s+education|sports\s+science|kinesiology|journalism|mass\s+communication|"
            r"technology\s+adoption\s+and\s+user\s+behaviour)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "纯物理/天文/天体/粒子/宇宙学",
        re.compile(
            r"\b(?:astrophysics|astrophysical|astronomy|astronomical|cosmology|dark\s+matter|black\s+holes?|"
            r"galaxy\s+formation|galaxies:|stellar,\s*planetary|exoplanets?|gamma-ray\s+bursts?|supernovae|"
            r"pulsars|gravitational\s+waves?|solar\s+and\s+space\s+plasma|ionosphere\s+and\s+magnetosphere|"
            r"particle\s+physics|high\s+energy\s+physics|quantum\s+chromodynamics|quantum\s+field\s+theory|"
            r"string\s+theory|quantum\s+gravity|neutrino\s+physics|higgs|relativity\s+and\s+gravitation)\b",
            re.IGNORECASE,
        ),
    ),
    (
        "纯农林/畜牧/生态/水文/古生物",
        re.compile(
            r"\b(?:agriculture\s+and\s+agroindustry|oil\s+palm|agronomy|plant\s+breeding|horticulture|"
            r"plant\s+physiology\s+and\s+cultivation|plant\s+stress\s+responses?|plant\s+molecular\s+biology|"
            r"insect-plant\s+interactions?|climate\s+change\s+impacts\s+on\s+agriculture|"
            r"climate\s+variability\s+and\s+models|hydrology\s+and\s+watershed|"
            r"soil\s+and\s+unsaturated\s+flow|soil\s+erosion|soil\s+science|"
            r"forestry|silviculture|wildlife|zoology|botany|entomology|marine\s+invertebrate|"
            r"fish\s+ecology|fisheries|aquaculture|livestock|poultry|paleontology|plant-microbe|"
            r"polar\s+research\s+and\s+ecology|environmental\s+toxicology\s+and\s+ecotoxicology)\b",
            re.IGNORECASE,
        ),
    ),
]

TARGET_RND_WHITELIST_RE = re.compile(
    r"\b(?:"
    # Computer Science / AI / Software / Security / Networks / Systems / Vision
    r"machine\s+learning|deep\s+learning|neural\s+network\w*|artificial\s+intelligence|"
    r"computer\s+vision|advanced\s+vision|image\s+processing|image\s+segmentation|image\s+compression|image\s+and\s+signal|"
    r"remote-sensing\s+image|video\s+coding|data\s+compression|text\s+recognition|pattern\s+recognition|object\s+detection|face\s+recognition|"
    r"natural\s+language|topic\s+modeling|speech\s+recognition|recommender|data\s+mining|big\s+data|data\s+management|information\s+retrieval|"
    r"cloud\s+computing|edge\s+computing|fog\s+computing|distributed\s+computing|high\s+performance\s+computing|parallel\s+computing|"
    r"embedded\s+system\w*|real-time\s+system\w*|cyber-physical|formal\s+methods|formal\s+verification|model\s+checking|"
    r"software\s+engineering|programming\s+language|programming|type\s+system\w*|compiler|operating\s+system|database|"
    r"cybersecurity|cryptograph\w*|encryption|steganography|watermarking|blockchain|network\s+security|"
    r"privacy-preserving|intrusion\s+detection|malware|authentication|digital\s+forensics|"
    r"wireless\s+network\w*|wireless\s+communication\w*|5g|6g|iot|internet\s+of\s+things|vehicular\s+network|ad\s+hoc\s+network|sensor\s+network\w*|"
    r"network\s+traffic|routing\s+protocol|software-defined\s+network|telecommunication\w*|mobile\s+computing|complex\s+network\s+analysis|"
    r"algorithm\w*|optimization|metaheuristic|evolutionary\s+computation|fuzzy\s+logic|graph\s+neural|"
    r"human-computer|human-robot|virtual\s+reality|augmented\s+reality|computer\s+graphics|3d\s+reconstruction|"
    r"reinforcement\s+learning|federated\s+learning|transfer\s+learning|anomaly\s+detection|explainable\s+ai|"
    # EE / Semiconductors / Photonics / Optics / Sensors / Signal / Power
    r"semiconductor\w*|transistor\w*|mosfet|cmos|vlsi|fpga|asic|integrated\s+circuit\w*|microelectronic\w*|"
    r"nanoelectronic\w*|optoelectronic\w*|spintronic\w*|memristor\w*|memory\s+device\w*|neuromorphic|"
    r"antenna\w*|metasurface\w*|metamaterial\w*|microwave|rf\s+|radar|terahertz|electromagnetic\w*|"
    r"photonic\w*|optical|optics|laser\w*|fiber\s+optic|plasmonic\w*|waveguide\w*|lidar|holograph\w*|"
    r"sensor\w*|biosensor\w*|actuator\w*|mems|nems|microfluidic\w*|lab-on-a-chip|transducer\w*|"
    r"signal\s+processing|speech\s+processing|audio\s+processing|acoustic\w*|ultrasonic|ultrasound|"
    r"power\s+electronics|converter\w*|inverter\w*|hvdc|electric\s+motor|electrical\s+machine|"
    r"microgrid|smart\s+grid|power\s+system\w*|power\s+generation|high\s+voltage|circuit\s+design|"
    # Mechanical / Manufacturing / Robotics / Control / Aerospace / Automotive / Naval / Structural
    r"robot\w*|autonomous\s+vehicle\w*|unmanned\s+aerial|uav|drone\w*|mechatronic\w*|"
    r"control\s+system\w*|adaptive\s+control|predictive\s+control|nonlinear\s+control|fault\s+diagnosis|"
    r"manufacturing|machining|additive\s+manufacturing|3d\s+printing|welding|casting|forming|molding|"
    r"tribology|friction|wear|lubrication|vibration|structural\s+health|fatigue|fracture\s+mechanics|"
    r"fluid\s+dynamics|fluid\s+mechanics|hydrodynamic\w*|aerodynamic\w*|heat\s+transfer|thermal\s+management|thermodynamic\w*|"
    r"combustion|turbomachinery|propulsion|aerospace|aviation|satellite|spacecraft|automotive|vehicle\s+dynamics|"
    r"finite\s+element|computational\s+mechanics|topology\s+optimization|numerical\s+methods\s+in\s+engineering|"
    r"geotechnical|rock\s+mechanics|structural\s+engineering|seismic\s+performance|concrete\s+and\s+cement|earthquake\s+engineering|"
    r"building\s+energy|hvac|refrigeration|"
    # Materials / Metallurgy / Polymers / Nano / Coatings / Textile
    r"material\w*|alloy\w*|intermetallic\w*|steel|titanium|aluminum|aluminium|magnesium|copper|superalloy|"
    r"composite\w*|ceramic\w*|polymer\w*|elastomer\w*|hydrogel\w*|nanomaterial\w*|nanoparticle\w*|"
    r"nanotube\w*|nanowire\w*|nanofiber\w*|graphene|2d\s+material|mxene|perovskite|quantum\s+dot|"
    r"thin\s+film\w*|coating\w*|corrosion|surface\s+engineering|metallurg\w*|crystallograph\w*|crystal\s+structures?|"
    r"ferroelectric\w*|piezoelectric\w*|magnetic\s+propert|superconduct\w*|thermoelectric\w*|molecular\s+conductors?|"
    r"dielectric\w*|insulator\w*|elastici\w*|rheology|cellulose|textile\s+fiber\w*|ionic\s+liquid\w*|"
    # Chemical Engineering / Catalysis / Separation / Industrial Chemistry / Energy
    r"chemical\s+engineering|catalys\w*|electrocatalys\w*|photocatalys\w*|zeolite|mof|metal-organic\s+framework|"
    r"membrane\s+separation|adsorption|absorption|distillation|extraction|chromatograph\w*|spectroscop\w*|"
    r"analytical\s+chemistry|electrochem\w*|polymerization|asymmetric\s+synthesis|organic\s+synthesis|organic\s+chemistry\s+synthesis|"
    r"chemical\s+synthesis|coordination\s+chemistry|supercritical\s+water|"
    r"wastewater\s+treatment|water\s+treatment|desalination|carbon\s+capture|co2\s+capture|"
    r"process\s+engineering|process\s+control|process\s+optimization|"
    r"petroleum\s+engineering|reservoir\s+engineering|oil\s+recovery|mining\s+engineering|mineral\s+processing|coal\s+and\s+coke|"
    r"battery|batteries|lithium-ion|sodium-ion|solid-state\s+electrolyte|supercapacitor\w*|energy\s+storage|"
    r"solar\s+cell\w*|photovoltaic\w*|wind\s+turbine\w*|wind\s+energy|renewable\s+energy|geothermal|"
    r"fuel\s+cell\w*|hydrogen\s+production|hydrogen\s+storage|electrolyzer|water\s+splitting|"
    r"nuclear\s+reactor|nuclear\s+engineering|fusion\s+energy|plasma\s+physics|plasma\s+diagnostics|plasma\s+engineering|"
    # Applied Physics / Quantum Tech / Instrumentation / Biomedical Engineering
    r"quantum\s+computing|quantum\s+information|quantum\s+communication|quantum\s+optics|quantum\s+sensing|"
    r"condensed\s+matter|solid\s+state\s+physics|instrumentation|metrology|nondestructive\s+testing|"
    r"x-ray\s+spectroscopy|electron\s+microscopy|synchrotron|"
    r"biomedical\s+engineering|tissue\s+engineering|biomaterial\w*|brain-computer\s+interface|neural\s+engineering|"
    r"computational\s+drug\s+discovery|drug\s+delivery|bioinformatics|medical\s+image|advanced\s+mri|"
    r"prosthetic\w*|wearable\s+device|rehabilitation\s+robot|"
    r"engineering\b|technology\b"
    r")",
    re.IGNORECASE,
)

SENIOR_ACADEMIC_TITLE_RE = re.compile(
    r"(?:\b(?:associate\s+prof(?:essor|\.)?|assoc\.?\s*prof(?:essor|\.)?|"
    r"full\s+prof(?:essor|\.)?|chair\s+prof(?:essor|\.)?|distinguished\s+prof(?:essor|\.)?|"
    r"endowed\s+prof(?:essor|\.)?|prof\.?\s*dr\.?|do[cç]\.?\s*dr\.?|"
    r"dean|vice\s+dean|associate\s+dean|provost|rector|vice\s+president|"
    r"head\s+of\s+department|department\s+chair)\b|"
    r"(?<!assistant\s)(?<!visiting\s)(?<!adjunct\s)(?<!emeritus\s)(?<!emerita\s)"
    r"(?<!clinical\s)(?<!affiliate\s)(?<!honorary\s)(?<!research\s)\bprofessor\b|"
    r"副教授|教授|准教授|研究员|부교수|정교수)",
    re.IGNORECASE,
)

NON_SENIOR_TITLE_GUARD_RE = re.compile(
    r"\b(?:assistant\s+prof|asst\.?\s*prof|visiting\s+prof|adjunct\s+prof|emeritus|emerita|retired|"
    r"phd\s+student|ph\.d\.?\s+student|doctoral\s+student|research\s+assistant|teaching\s+assistant|"
    r"postdoc|post-doc|post\s+doc|postdoctoral|lecturer|instructor)\b",
    re.IGNORECASE,
)

ASSISTANT_PROFESSOR_RE = re.compile(
    r"(?:\b(?:assistant\s+prof(?:essor|\.)?|asst\.?\s*prof(?:essor|\.)?|"
    r"dr\.?\s*öğr\.?\s*üyesi|dr\.?\s*ogr\.?\s*uyesi|"
    r"yard[ıi]mc[ıi]\s+do[cç](?:ent|\.)?|yrd\.?\s*do[cç]\.?)\b|"
    r"助理教授|조교수)",
    re.IGNORECASE,
)

JUNIOR_ACADEMIC_EXCLUDED_RE = re.compile(
    r"(?:\b(?:postdoc\w*|post-doc\w*|post\s+doc\w*|postdoctoral\w*|"
    r"(?<!senior\s)(?<!principal\s)lecturer|assistant\s+lecturer|"
    r"instructor|teaching\s+assistant|research\s+assistant|graduate\s+assistant|"
    r"lab(?:oratory)?\s+assistant|demonstrator|tutor|"
    r"ph\.?\s*d\.?\s*(?:student|candidate|fellow)|doctoral\s+(?:student|candidate|fellow))\b|"
    r"讲师|助教|博士后|研究助理)",
    re.IGNORECASE,
)

_BACHELOR_DEGREE_RE = re.compile(
    r"(?:\b(?:bachelor(?:'s)?|sarjana|b\.?\s*sc\.?|b\.?\s*s\.?|b\.?\s*eng\.?|b\.?\s*e\.?|"
    r"b\.?\s*a\.?|b\.?\s*tech\.?|st|s1|undergrad\w*)\b|本科|学士)",
    re.IGNORECASE,
)
_MASTER_DEGREE_RE = re.compile(
    r"(?:\b(?:master(?:'s)?|magister|m\.?\s*sc\.?|m\.?\s*s\.?|m\.?\s*eng\.?|m\.?\s*e\.?|"
    r"m\.?\s*a\.?|m\.?\s*tech\.?|m\.?\s*phil\.?|m\.?\s*b\.?\s*a\.?|m\.?\s*ed\.?|"
    r"m\.?\s*agr\.?|m\.?\s*pd\.?|m\.?\s*kom\.?|m\.?\s*or\.?|s2)\b|硕士)",
    re.IGNORECASE,
)

_PHD_DEGREE_RE = re.compile(
    r"(?:\b(?:ph\.?\s*d\.?|d\.?\s*phil\.?|doctor(?:ate|\s+of\s+philosophy|\s+of\s+engineering|\s+of\s+science|\s+in\b|'s\s+degree)?|"
    r"dr\.?\s*-?\s*ing\.?|dr\.?\s+rer\.?\s+nat\.?|d\.?\s*eng\.?|d\.?\s*sc\.?|doktor|s3)\b|博士|工学博士|理学博士)",
    re.IGNORECASE,
)
_PHD_IN_PROGRESS_RE = re.compile(
    r"(?:\b(?:student|candidate|in\s+progress|ongoing|course|program|enrolled|pursuing)\b|在读|課程|课程)",
    re.IGNORECASE,
)
_MASTER_OR_LOWER_RE = re.compile(
    r"(?:\b(?:master(?:'s)?|magister|m\.?\s*sc\.?|m\.?\s*s\.?|m\.?\s*eng\.?|m\.?\s*e\.?|"
    r"m\.?\s*a\.?|m\.?\s*tech\.?|m\.?\s*phil\.?|m\.?\s*b\.?\s*a\.?|m\.?\s*ed\.?|"
    r"m\.?\s*agr\.?|m\.?\s*pd\.?|m\.?\s*kom\.?|m\.?\s*or\.?|s2|"
    r"bachelor(?:'s)?|sarjana|b\.?\s*sc\.?|b\.?\s*s\.?|b\.?\s*eng\.?|b\.?\s*e\.?|b\.?\s*a\.?|b\.?\s*tech\.?|"
    r"mb\s*,?\s*bch|mbbs|st|s1|undergrad\w*|"
    r"m\.?\s*d\.?|d\.?\s*d\.?\s*s\.?|pharm\.?\s*d\.?|d\.?\s*v\.?\s*m\.?|research\s+assistant)\b|"
    r"硕士|本科|学士)",
    re.IGNORECASE,
)


def has_math_primary_field(fields: Optional[str]) -> bool:
    primary = re.split(r"[,，;；、\n]", (fields or "").strip(), maxsplit=1)[0]
    return bool(MATH_PRIMARY_FIELD.search(primary))


def has_math_department(institution: Optional[str], employment: Optional[str] = "") -> bool:
    text = f"{institution or ''} {employment or ''}"
    return bool(MATH_DEPARTMENT_RE.search(text))


def detect_non_target_discipline(
    fields: Optional[str],
    institution: Optional[str] = "",
    employment: Optional[str] = "",
) -> Optional[str]:
    primary = re.split(r"[,，;；、\n]", (fields or "").strip(), maxsplit=1)[0]
    text = f"{primary} | {institution or ''} | {employment or ''}"
    for label, pattern in NON_TARGET_DISCIPLINE_RULES:
        if pattern.search(text):
            return label
    return None


def matches_target_industrial_discipline(fields: Optional[str]) -> bool:
    """Positive whitelist: first 1-2 research fields must match core industrial R&D scope."""
    parts = [p.strip() for p in re.split(r"[,，;；、\n]", (fields or "").strip()) if p.strip()]
    if not parts:
        return False
    primary_two = ", ".join(parts[:2])
    return bool(TARGET_RND_WHITELIST_RE.search(primary_two))


def has_senior_academic_title(employments: Sequence[Sequence[Any]]) -> Optional[str]:
    """Return matched senior title (Associate Professor or above) from ORCID employments, else None."""
    for row in employments or ():
        role = str(row[0] or "").strip() if len(row) > 0 else ""
        if not role:
            continue
        if NON_SENIOR_TITLE_GUARD_RE.search(role):
            continue
        if SENIOR_ACADEMIC_TITLE_RE.search(role):
            return role
    return None


def _parse_year(raw: Any) -> Optional[int]:
    if raw is None:
        return None
    s = str(raw).strip()
    return int(s) if s.isdigit() else None


def _current_employments(employments: Sequence[Sequence[Any]]) -> List[Sequence[Any]]:
    rows = [row for row in (employments or ()) if len(row) > 0 and str(row[0] or "").strip()]
    if not rows:
        return []
    ongoing = [row for row in rows if len(row) <= 3 or not str(row[3] or "").strip()]
    if ongoing:
        return ongoing
    dated = [(row, _parse_year(row[3]) or 0) for row in rows]
    max_end = max(y for _, y in dated)
    return [row for row, y in dated if y == max_end]


def evaluate_degree_and_title(
    educations: Sequence[Sequence[Any]],
    employments: Sequence[Sequence[Any]],
    current_year: int = 2026,
) -> Tuple[bool, str, str]:
    """Verify completed PhD + academic title gate (or Associate Professor+ exemption).

    Academic title gate on confirmed PhDs (per Qiming Q16):
    - Lecturer / Instructor / Postdoc / Teaching Assistant / Research Assistant: always excluded.
    - Assistant Professor: allowed ONLY when PhD graduation is 3..10 years ago AND
      estimated age < 40 (estimated conservatively from Bachelor/Master/PhD years).
    - Associate Professor+ or industry R&D roles pass.
    """
    current_emps = _current_employments(employments)
    current_senior_title = has_senior_academic_title(current_emps)
    senior_title = current_senior_title or has_senior_academic_title(employments)

    # Reject if any current employment explicitly shows emeritus/retired
    for row in current_emps:
        role = str(row[0] or "").strip().lower()
        if role and any(term in role for term in EMERITUS_TERMS):
            return False, "EMERITUS_IN_ORCID", f"ORCID 在职头衔含荣休/退休：{row[0]}"

    has_completed_phd = False
    latest_phd_end_year: Optional[int] = None
    has_phd_no_year = False
    has_phd_in_progress = False
    has_old_phd_student = False
    has_non_phd = False
    latest_master_year = 0
    age_estimates: List[int] = []

    for row in educations or ():
        role = str(row[0] or "").strip() if len(row) > 0 else ""
        year = _parse_year(row[1]) if len(row) > 1 else None
        start_year = _parse_year(row[3]) if len(row) > 3 else None
        if not role:
            continue
        low = role.lower()
        if re.search(r"\b(?:postdoc|post-doc|postdoctoral|honorary|visiting)\b", low):
            continue
        if _PHD_DEGREE_RE.search(role):
            is_prog = bool(_PHD_IN_PROGRESS_RE.search(role))
            if not is_prog and year is not None and year < current_year:
                has_completed_phd = True
                if latest_phd_end_year is None or year > latest_phd_end_year:
                    latest_phd_end_year = year
                age_estimates.append(current_year - year + 28)
            elif is_prog and year is not None and year <= current_year - 3:
                has_old_phd_student = True
            elif is_prog or (year is not None and year >= current_year):
                has_phd_in_progress = True
            else:
                has_phd_no_year = True
        elif _MASTER_OR_LOWER_RE.search(role):
            has_non_phd = True
            if _BACHELOR_DEGREE_RE.search(role):
                if start_year is not None:
                    age_estimates.append(current_year - start_year + 18)
                if year is not None:
                    age_estimates.append(current_year - year + 22)
            elif _MASTER_DEGREE_RE.search(role):
                if year is not None:
                    if year > latest_master_year:
                        latest_master_year = year
                    age_estimates.append(current_year - year + 24)
            elif year is not None and year > latest_master_year:
                latest_master_year = year

    if has_completed_phd:
        if not current_senior_title:
            current_roles = [str(row[0] or "").strip() for row in current_emps]
            junior_role = next((r for r in current_roles if JUNIOR_ACADEMIC_EXCLUDED_RE.search(r)), None)
            if junior_role:
                return False, "JUNIOR_ACADEMIC_TITLE", f"高校初级岗位排除（{junior_role}）"
            asst_role = next((r for r in current_roles if ASSISTANT_PROFESSOR_RE.search(r)), None)
            if asst_role:
                assert latest_phd_end_year is not None
                years_since_phd = current_year - latest_phd_end_year
                est_age = max(age_estimates) if age_estimates else (years_since_phd + 28)
                if years_since_phd < 3:
                    return (
                        False,
                        "ASST_PROF_PHD_TOO_RECENT",
                        f"助理教授博士毕业未满3年（{asst_role}, PhD {latest_phd_end_year}）",
                    )
                if years_since_phd > 10 or est_age >= 40:
                    return (
                        False,
                        "ASST_PROF_OVER_AGE_OR_TENURE",
                        f"助理教授博士毕业超过10年或推算年满40周岁（{asst_role}, PhD {latest_phd_end_year}, 推算约{est_age}岁）",
                    )
                return (
                    True,
                    "CONFIRMED_PHD_YOUNG_ASST_PROF",
                    f"青年助理教授放行（{asst_role}, PhD {latest_phd_end_year}, 推算约{est_age}岁）",
                )
        return True, "CONFIRMED_PHD", "ORCID 博士已毕业"
    if has_phd_in_progress:
        return False, "PHD_IN_PROGRESS", "ORCID 显示博士在读或未毕业"
    if has_old_phd_student:
        if senior_title:
            return True, "SENIOR_TITLE_EXEMPT", f"副教授及以上职称免核（{senior_title}）"
        return False, "PHD_STUDENT_UNCONFIRMED", "ORCID 仅见博士生记录且无副教授及以上职称"
    if has_phd_no_year:
        if latest_master_year >= current_year - 4 and not senior_title:
            return False, "PHD_LIKELY_IN_PROGRESS", f"近期硕士({latest_master_year})且博士无结束年份"
        if senior_title:
            return True, "SENIOR_TITLE_EXEMPT", f"副教授及以上职称免核博士年份（{senior_title}）"
        return False, "PHD_NO_END_YEAR", "博士无结束年份且无副教授及以上职称"
    if has_non_phd:
        return False, "NON_PHD_ONLY", "ORCID 仅见硕/本/临床学位，未见博士"
    if senior_title:
        return True, "SENIOR_TITLE_EXEMPT", f"无博士记录，但为副教授及以上职称（{senior_title}）"
    return False, "NO_DEGREE_AND_NO_SENIOR_TITLE", "无博士学历证据且未见副教授及以上职称"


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

    # 0) Manual negative/exclusion tags on ES profile
    if has_manual_negative_tag(expert.get("tags")):
        reasons.append("MANUAL_NEGATIVE_TAG")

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

    # 7) Discipline & non-target field checks (unconditional — covers legacy non-discovery records too)
    disc_cat = (expert.get("disciplineCategory") or "").strip().upper()
    if disc_cat and disc_cat != "STEM":
        reasons.append("NON_STEM_DISCIPLINE")

    prod_score = expert.get("expertProductionScore") or 0
    raw_fields = (expert.get("researchFields") or "").strip().lower()
    if has_math_primary_field(raw_fields) or has_math_department(institution, employment):
        reasons.append("MATH_PRIMARY_FIELD")
    if detect_non_target_discipline(raw_fields, institution, employment):
        reasons.append("NON_TARGET_DISCIPLINE")
    elif raw_fields and not matches_target_industrial_discipline(raw_fields):
        reasons.append("OUTSIDE_TARGET_WHITELIST")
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
        "discipline": "STEM",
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
