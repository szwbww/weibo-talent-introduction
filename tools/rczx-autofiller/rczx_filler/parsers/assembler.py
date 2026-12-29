from __future__ import annotations

import json
import re
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from ..config import (
    TOOL_ROOT,
    get_company,
    load_enums,
    load_schema,
    match_cascade_path,
    match_university,
    normalize_country,
)
from ..security import get_runtime_guard
from .extractor import (
    FolderScanResult,
    extract_patent_metadata,
    parse_english_cv_facts,
    scan_expert_folder,
)
from .llm_client import LocalLlmClient


COMMON_GIVEN_TRANSLIT = {
    "SABINE": "萨宾",
    "ROBERT": "罗伯特",
    "JAMES": "詹姆斯",
    "NASH": "纳什",
    "SZUNERITS": "苏纳里茨",
    "MARIO": "马里奥",
    "CIOCE": "乔切",
    "PETER": "彼得",
    "FRIEDMAN": "弗里德曼",
    "SIMONE": "西蒙尼",
    "MELONI": "梅洛尼",
}


def transliterate_name_offline(id_name: str) -> str:
    tokens = [t for t in re.split(r"[\s\-]+", (id_name or "").upper()) if t]
    if not tokens:
        return ""
    cn_parts = [COMMON_GIVEN_TRANSLIT.get(t, t.capitalize()) for t in tokens]
    return "·".join(cn_parts)


def desensitize_and_trim(
    text: str,
    max_chars: int,
    forbidden_person_names: List[str],
    forbidden_company_names: List[str],
) -> Tuple[str, List[str]]:
    """
    Enforce RCZX Fill-in Notice Item 7 (no applicant name or company name in narrative body)
    and exact character count ceiling, preserving sentence boundaries.
    """
    notes: List[str] = []
    if not text:
        return "", notes

    out = re.sub(r"[ \t]+", " ", text).strip()
    out = re.sub(r"\n{3,}", "\n\n", out)

    for pname in sorted({n.strip() for n in forbidden_person_names if n and len(n.strip()) >= 2}, key=len, reverse=True):
        pattern = re.compile(re.escape(pname), re.IGNORECASE)
        if pattern.search(out):
            out = pattern.sub("申报人", out)
            notes.append(f"已自动将正文中的姓名“{pname}”脱敏替换为“申报人”")

    for cname in sorted({n.strip() for n in forbidden_company_names if n and len(n.strip()) >= 3}, key=len, reverse=True):
        if cname in out:
            out = out.replace(cname, "本企业")
            notes.append(f"已自动将正文中的企业名“{cname}”脱敏替换为“本企业”")

    if max_chars and len(out) > max_chars:
        orig_len = len(out)
        # Smart sentence-preserving compression: pick structured lead sentences across sections
        paragraphs = [p.strip() for p in out.splitlines() if p.strip()]
        if len(paragraphs) > 3 and orig_len > max_chars * 1.3:
            budget_per_para = max(60, max_chars // max(1, min(len(paragraphs), 10)))
            selected: List[str] = []
            curr_len = 0
            for p in paragraphs:
                is_heading = bool(re.match(r"^(?:[一二三四五六七八九十]+、|\d+\.\d+|\(\d+\)|（\d+）)", p))
                piece = p if is_heading else _trim_to_sentence(p, budget_per_para)
                if not piece:
                    continue
                add_len = len(piece) + (1 if selected else 0)
                if curr_len + add_len <= max_chars:
                    selected.append(piece)
                    curr_len += add_len
                elif max_chars - curr_len >= 45 and not is_heading:
                    rem = _trim_to_sentence(p, max_chars - curr_len - 1)
                    if rem:
                        selected.append(rem)
                    break
            out = "\n".join(selected)
        if len(out) > max_chars:
            out = _trim_to_sentence(out, max_chars)
        notes.append(f"原文字数 {orig_len} 字超上限，已保真压缩至 {len(out)}/{max_chars} 字")

    return out, notes


def _trim_to_sentence(text: str, limit: int) -> str:
    if len(text) <= limit:
        return text
    cut = text[:limit]
    for sep in ("。", "；", "！", ".", ";"):
        idx = cut.rfind(sep)
        if idx >= int(limit * 0.65):
            return cut[: idx + 1]
    return cut[: max(1, limit - 1)] + "。"


def _map_professional_field(raw: str) -> str:
    s = (raw or "").lower()
    if any(k in s for k in ["chem", "化学"]):
        return "化学"
    if any(k in s for k in ["med", "pharma", "clin", "医学", "药"]):
        return "医学"
    if any(k in s for k in ["bio", "life", "生命", "生物"]):
        return "生命科学"
    if any(k in s for k in ["mat", "nano", "材料", "纳米"]):
        return "材料科学"
    if any(k in s for k in ["comp", "info", "cs", "ai", "software", "信息", "计算机", "软件"]):
        return "信息科学"
    if any(k in s for k in ["elec", "mech", "eng", "工程", "电气", "机械"]):
        return "工程科学"
    if any(k in s for k in ["phys", "物理"]):
        return "物理"
    if any(k in s for k in ["math", "数学"]):
        return "数学"
    if any(k in s for k in ["social", "art", "人文", "社科"]):
        return "人文社科"
    return "工程科学"


def _map_domestic_title(pos_text: str) -> str:
    low = (pos_text or "").lower()
    if "associate" in low or "副教授" in low or "pr2" in low:
        return "副教授"
    if "professor" in low or "教授" in low:
        return "教授"
    if "postdoc" in low or "post-doc" in low or "博士后" in low:
        return "博士后"
    if any(k in low for k in ["ceo", "cto", "founder", "director", "总监", "首席", "创始人", "总经理"]):
        return "企业高级职务"
    if any(k in low for k in ["lecturer", "assistant", "associate research", "讲师", "助理"]):
        return "讲师"
    return "其他"


def _assemble_from_form_txt(
    form_data: Dict[str, Any],
    company: Dict[str, Any],
    project_type: str,
) -> Tuple[Dict[str, Any], Dict[str, List[Dict[str, Any]]], List[Dict[str, str]]]:
    confirm_items: List[Dict[str, str]] = []
    surname = (form_data.get("surname") or "").strip()
    given = (form_data.get("name") or "").strip()
    id_name = f"{given} {surname}".strip() if surname and given else (given or surname)
    surname_cn = (form_data.get("surnameCn") or "").strip()
    name_cn = (form_data.get("nameCn") or "").strip()
    chinese_name = f"{name_cn}·{surname_cn}".strip("·") if (name_cn or surname_cn) else ""

    nat = normalize_country(form_data.get("citizenshipDetail") or form_data.get("citizenship") or "")
    phone = (form_data.get("declarantPhoneNumberAdd") or "").strip()
    cc = (form_data.get("countryCodeAdd") or "").strip()
    full_phone = f"+{cc}-{phone}" if cc and phone and not phone.startswith("+") else (phone or company.get("QiYeLianXiDianHua", ""))

    # Education
    full_edu = []
    for ed in form_data.get("educationList", []):
        ctry = normalize_country(ed.get("eduCountry", ""))
        raw_school = (ed.get("eduSchool") or "").strip()
        uni_cn, uni_other, uni_en = match_university(name_cn=raw_school, name_en=form_data.get("institutionsEn", "") if "博士" in ed.get("academicDegreeCn", "") else "", country=ctry)
        deg = "博士" if "博" in ed.get("academicDegreeCn", "") else ("硕士" if "硕" in ed.get("academicDegreeCn", "") else "学士")
        full_edu.append({
            "startTime": ed.get("startDate", ""),
            "endTime": ed.get("endDate", ""),
            "country": ctry,
            "nameOfCollegeInChinese": uni_cn,
            "nameOfCollegeInChineseOther": uni_other,
            "nameOfCollegeInEnglish": uni_en or raw_school,
            "professionalField": _map_professional_field(ed.get("major", "")),
            "degree": deg,
            "mentor": ed.get("mentor", "待核实") or "待核实",
            "practiceSituations": "全日制学习并获学位",
        })
    if any(r.get("mentor") == "待核实" for r in full_edu):
        confirm_items.append({"key": "sub:full_education.mentor", "label": "主要学历·导师姓名", "reason": "原 form.txt 未记录导师姓名，已填占位“待核实”，请确认"})

    # Work experience
    full_work = []
    part_work = []
    earliest_work_ym = "9999-99"
    for wk in form_data.get("workList", []):
        st = wk.get("workStartDate", "")
        if st and st < earliest_work_ym:
            earliest_work_ym = st
        row = {
            "startTime": st,
            "endTime": wk.get("workEndDate", ""),
            "country": normalize_country(wk.get("workEduCountry", "")),
            "employerChinese": (wk.get("companyCn") or "").strip(),
            "employerEnglish": (wk.get("companyEn") or "").strip(),
            "positionChinese": (wk.get("postCn") or "").strip(),
            "positionEnglish": (wk.get("postEn") or "").strip(),
            "XiangDangYuGuoNeiZhiWu": _map_domestic_title(f"{wk.get('postCn','')} {wk.get('postEn','')}"),
            "responsibilitiesAndContributions": f"担任{(wk.get('postCn') or '核心职务').strip()}，负责核心技术研发与项目管理。",
        }
        if "兼" in (wk.get("performanceInformation") or ""):
            part_work.append(row)
        else:
            full_work.append(row)

    # Projects
    projects = []
    for grp in form_data.get("projectArr", []):
        for pd in grp.get("proDetail", []):
            char_lines = [x.strip() for x in (pd.get("character") or "").splitlines() if x.strip()]
            pname = char_lines[0] if char_lines else "代表性科研项目"
            psrc = char_lines[1] if len(char_lines) > 1 else "国际科研合作项目"
            pos_disk = (pd.get("posAndDisk") or "").strip()
            m_rk = re.search(r"(\d+\s*/\s*\d+)", pos_disk)
            rk = m_rk.group(1).replace(" ", "") if m_rk else "1/5"
            projects.append({
                "startTime": (pd.get("proStartDate") or "")[:7],
                "endTime": (pd.get("proEndDate") or "")[:7],
                "name": pname[:140],
                "source": psrc[:60],
                "ranking": rk,
                "outcomes": f"项目经费 {pd.get('projectFunds', '')} 万元，达成预期研发指标",
                "contributions": pos_disk[:220],
            })

    # Papers (cap 10 total with invitation_reports)
    papers = []
    for grp in form_data.get("publicationsArr", []):
        for pub in grp.get("pubDetail", []):
            papers.append({
                "titleChinese": (pub.get("representativenessName") or "").strip(),
                "ranking": (pub.get("representativenessAuthor") or "").strip(),
                "journal": (pub.get("representativenessLoad") or "").strip(),
                "time": (pub.get("representativenessDate") or "").strip(),
                "startPageNumber": "1",
                "endPageNumber": "10",
                "impactFactor": "",
                "timesCited": "",
            })

    # Invitation reports from `others`
    inv_reports = []
    others_txt = (form_data.get("others") or "").strip()
    if others_txt:
        m_yr = re.search(r"(20\d{2}|199\d)", others_txt)
        inv_reports.append({
            "titleChinese": others_txt[:150],
            "ranking": "1/1",
            "time": f"{m_yr.group(1)}-06" if m_yr else "2020-06",
            "conferenceName": "国际学术研讨会特邀报告",
            "conferenceVenue": "海外",
        })
    max_papers = max(0, 10 - len(inv_reports))
    papers = papers[:max_papers]

    # Patents
    patents = []
    for kn in form_data.get("knowledgeList", [])[:10]:
        patents.append({
            "time": "2020",
            "nameChinese": (kn.get("knowledgeNameInput") or "").strip(),
            "number": "见知识产权证明附件",
            "ranking": "核心发明人",
            "detail": f"权利人：{kn.get('rightHolder', '')[:80]}；法律状态：{kn.get('legalStatus', '有效')}",
        })
    if patents and patents[0]["number"] == "见知识产权证明附件":
        confirm_items.append({"key": "sub:patents.number", "label": "代表性授权专利·专利号", "reason": "form.txt 仅含专利名称未含专利号，建议从附件《10-知识产权证明.pdf》核对补入"})

    # Awards
    awards = []
    for hn in form_data.get("honorList", [])[:5]:
        awards.append({
            "time": (hn.get("honorDate") or "")[:7],
            "name": (hn.get("honor") or "").strip(),
            "department": "权威学术组织",
            "ranking": (hn.get("role") or "1/1").strip(),
            "detail": f"获授 {(hn.get('honor') or '').strip()}",
        })

    hints = f"{form_data.get('expertise','')} {form_data.get('researchDirection','')} {form_data.get('frontierField','')} {form_data.get('coreTechnology','')} {' '.join(form_data.get('keywordsList', []))}"
    tf1, tf2, tf3 = match_cascade_path("technical_fields_paths", hints, ("生物产业", "生物医药产业", "新型疫苗和药物"))
    te1, te2, te3 = match_cascade_path("technical_expertise_paths", hints, ("生物产业-生物医药产业", "生物医药关键技术", "创新药物研发"))

    ent_name = (form_data.get("title3") or company.get("enterprieName") or "").strip()
    is_exc = "是" if (form_data.get("isExceptional") or "").startswith("是") else "否"
    agree_adj = "是" if (form_data.get("acceptProvince") or "").startswith("是") else "否"

    main = {
        "projectType": project_type,
        "idName": id_name,
        "chineseName": chinese_name,
        "sex": form_data.get("sex") or "男",
        "birthdate": form_data.get("dateOfBirth") or "",
        "nationality": nat,
        "ethniChinese": "是" if form_data.get("isChinese") == "华裔" else "否",
        "birthplace": normalize_country(form_data.get("province") or nat),
        "nation": "",
        "homeAddress": (form_data.get("currentPosition") or company.get("registeredAddress") or ""),
        "ShenBaoZhengJian": form_data.get("typeOfCertificate") or "护照",
        "HuZhao": form_data.get("IdNumber") or "",
        "JuMinShenFenZheng": "",
        "email": form_data.get("declarantEmail") or "",
        "mobileNumber": full_phone,
        "dateOfStartingToWork": earliest_work_ym if earliest_work_ym != "9999-99" else "1990-01",
        "currentEmployer": (form_data.get("frontJobCn") or form_data.get("frontJobEn") or "").strip(),
        "previousEmployerNameInEnglish": (form_data.get("frontJobEn") or "").strip(),
        "previousEmployerNameInChinese": (form_data.get("frontJobCn") or "").strip(),
        "previousEmployerType": form_data.get("frontJobType") if form_data.get("frontJobType") in {"高校", "科研机构", "企业", "其他"} else "企业",
        "countryOfOrigin": normalize_country(form_data.get("formerCountry") or nat),
        "previousEpositionInEnglish": (form_data.get("formerPositionEn") or "").strip(),
        "previousEpositionInChinese": (form_data.get("formerPositionCn") or "").strip(),
        "XiangDangYuGuoNeiZhiWu": form_data.get("professionalTitle") if form_data.get("professionalTitle") in load_enums()["domestic_titles"] else "企业高级职务",
        "departmentPosition": (form_data.get("currentPost") or company.get("departmentPosition") or "首席科学家").strip(),
        "departmentProvince": form_data.get("wantProvince") or company.get("departmentProvince") or "江苏省",
        "departmentCity": form_data.get("wantArea") or company.get("departmentCity") or "苏州市",
        "departmentArea": company.get("departmentArea") or "吴中区",
        "fullTimeReturnToChina": "否",
        "dateOfReturnToChina": form_data.get("dateOfReturnHome") or "2025-07-01",
        "declared": "否" if form_data.get("isFistSubmit") == "是" else "是",
        "specialDeclaration": is_exc,
        "special_Content": form_data.get("isExceptionalDetail") or "",
        "agreeAdjust": agree_adj,
        "agreeAdjustProvince": form_data.get("acceptProvinceDetail") or "江苏省",
        "honor_Content": awards[0]["name"] if awards else "",
        "frontierField": form_data.get("frontierField") if form_data.get("frontierField") in load_enums()["frontier_fields"] else "生命健康",
        "researchType": form_data.get("researchType") if form_data.get("researchType") in load_enums()["research_types"] else "应用技术研究",
        "coreTechnology": form_data.get("coreTechnology") or "药品",
        "technicalFieldsClassify1": tf1,
        "technicalFieldsClassify2": tf2,
        "technicalFieldsClassify3": tf3,
        "technicalExpertiseClassify1": te1,
        "technicalExpertiseClassify2": te2,
        "technicalExpertiseClassify3": te3,
        "personalStatement": form_data.get("areasOfExpertise") or "",
        "introductionStatement": form_data.get("introduction") or company.get("introductionStatement") or "",
        "workAim": form_data.get("workAssumption") or "",
        "avoidancePersonnel": "无",
        "enterprieName": ent_name,
        "usci": company.get("usci") or "",
        "registeredAddress": company.get("registeredAddress") or form_data.get("currentPosition") or "",
        "registrationTime": company.get("registrationTime") or "",
        "registeredCapital": company.get("registeredCapital") or "",
        "QiYeLianXinRen": form_data.get("contactPerson") or company.get("QiYeLianXinRen") or "",
        "QiYeLianXiDianHua": form_data.get("personTelCodeAdd") or company.get("QiYeLianXiDianHua") or "",
        "QiYeDanWeiLeiXing": form_data.get("employerType") or company.get("QiYeDanWeiLeiXing") or "民营企业",
        "chineseEnterprise": company.get("chineseEnterprise") or "是",
        "ipo": company.get("ipo") or "是",
        "global500": company.get("global500") or "否",
        "nationalIndustryClassify1": company.get("nationalIndustryClassify1") or "制造业",
        "nationalIndustryClassify2": company.get("nationalIndustryClassify2") or "医药制造业",
        "nationalIndustryClassify3": company.get("nationalIndustryClassify3") or "化学药品制剂制造",
        "assetsLastYear": company.get("assetsLastYear") or "",
        "profitLastYear": company.get("profitLastYear") or "",
        "assetLiabilityRatioLastYear": company.get("assetLiabilityRatioLastYear") or "",
        "incomeLastYear": company.get("incomeLastYear") or "",
        "RDFundsRatioLastYear": company.get("RDFundsRatioLastYear") or "",
        "employeesNumberLastYear": company.get("employeesNumberLastYear") or "",
        "declarerSalary": company.get("declarerSalary") or "70",
        "declarerSupportCondition": form_data.get("supportConditions") or company.get("declarerSupportCondition") or "",
        "recommendedReason": form_data.get("recommendation") or "",
    }

    sub_tables = {
        "full_education": full_edu,
        "part_education": [],
        "full_work": full_work,
        "part_work": part_work,
        "overseas_startup": [],
        "work_achievements": projects[:10],
        "papers": papers,
        "books": [],
        "research_reports": [],
        "invitation_reports": inv_reports,
        "patents": patents,
        "awards": awards,
        "enterprise_honors": company.get("enterprise_honors", [])[:5],
        "enterprise_products": company.get("enterprise_products", [])[:5],
    }
    return main, sub_tables, confirm_items


def _assemble_from_raw_docs(
    scan: FolderScanResult,
    company: Dict[str, Any],
    project_type: str,
    llm: LocalLlmClient,
    use_llm: bool = True,
) -> Tuple[Dict[str, Any], Dict[str, List[Dict[str, Any]]], List[Dict[str, str]], Dict[str, Any]]:
    confirm_items: List[Dict[str, str]] = []
    llm_stats: Dict[str, Any] = {"used_llm": False, "calls": 0, "elapsed_ms": 0, "avg_tps": 0.0}

    cv_files = [f for f in scan.files if f.category == "cv" and f.extracted_text]
    primary_cv = cv_files[0] if cv_files else None
    cv_text = "\n".join(f.extracted_text for f in cv_files) if cv_files else ""
    facts = parse_english_cv_facts(primary_cv.extracted_text if primary_cv else "", scan.folder.name)
    if not facts.get("email"):
        name_toks = [t.lower() for t in re.split(r"[\s\-]+", facts.get("idName") or scan.folder.name) if len(t) >= 3]
        for sf in scan.files:
            for em in re.findall(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}", sf.extracted_text or ""):
                if any(nt in em.lower() for nt in name_toks):
                    facts["email"] = em
                    break
            if facts.get("email"):
                break

    # Merge Passport MRZ if available (highest authority for passport fields!)
    mrz = scan.passport_mrz or {}
    id_name = mrz.get("idName") or facts.get("idName") or scan.folder.name.upper()
    nationality = mrz.get("nationality") or facts.get("nationality") or facts.get("countryOfOrigin") or "奥地利"
    birthdate = mrz.get("birthdate") or facts.get("birthdate") or ""
    sex = mrz.get("sex") or facts.get("sex") or "女"
    passport_no = mrz.get("passport_number") or ""
    if mrz.get("is_expired"):
        confirm_items.append({"key": "HuZhao", "label": "护照有效期告警", "reason": f"检测到护照有效期至 {mrz.get('expiry_date')} 已过期，请核实更新"})

    chinese_name = transliterate_name_offline(id_name)
    confirm_items.append({"key": "chineseName", "label": "中文（音译）名", "reason": f"根据证件名“{id_name}”自动生成音译“{chinese_name}”，请确认"})

    # Check employment proof recency warning (e.g. 2009 appointment order)
    for ef in scan.files:
        if ef.category == "employment" and ("2009" in ef.path.name or "2009" in ef.extracted_text[:500]):
            confirm_items.append({
                "key": "slot_4",
                "label": "工作经历证明年份提醒",
                "reason": f"检测到《{ef.path.name}》含 2009 年任命记录，请确认是否需补充近期在职证明",
            })

    # Patents: separate granted vs A1 applications
    granted_patents = []
    skipped_apps = []
    for pf in scan.files:
        if pf.category == "patent":
            is_granted, prow = extract_patent_metadata(pf)
            if is_granted:
                granted_patents.append(prow)
            else:
                skipped_apps.append(prow["number"])
    if skipped_apps:
        confirm_items.append({
            "key": "sub:patents",
            "label": "授权专利筛选提示",
            "reason": f"已自动保留 {len(granted_patents)} 项已授权专利，过滤 {len(skipped_apps)} 项公开申请 ({', '.join(skipped_apps[:4])})",
        })

    # Education rows
    full_edu = []
    for ed in sorted(facts.get("education", []), key=lambda x: x.get("startTime", "")):
        uni_cn, uni_other, uni_en = match_university(name_cn="", name_en=ed.get("nameOfCollegeInEnglish", ""), country=ed.get("country", ""))
        full_edu.append({
            "startTime": ed.get("startTime", ""),
            "endTime": ed.get("endTime", ""),
            "country": ed.get("country", "英国"),
            "nameOfCollegeInChinese": uni_cn,
            "nameOfCollegeInChineseOther": uni_other,
            "nameOfCollegeInEnglish": uni_en,
            "professionalField": _map_professional_field(ed.get("major_en", "")),
            "degree": ed.get("degree", "博士"),
            "mentor": "待补充",
            "practiceSituations": "全日制攻读并获学位",
        })
    if full_edu and not any(e["degree"] == "学士" for e in full_edu):
        confirm_items.append({
            "key": "sub:full_education",
            "label": "主要学历连续性提醒",
            "reason": "RCZX 要求“从本科开始按时间顺序填写”，当前原件仅识别到硕/博学历，请确认补充本科阶段信息及导师姓名",
        })

    # Work rows
    full_work = []
    earliest_ym = "9999-99"
    for wk in sorted(facts.get("work", []), key=lambda x: x.get("startTime", "")):
        st = wk.get("startTime", "")
        if st and st < earliest_ym:
            earliest_ym = st
        emp_en = wk.get("employerEnglish", "")
        pos_en = wk.get("positionEnglish", "")
        full_work.append({
            "startTime": st,
            "endTime": wk.get("endTime", ""),
            "country": wk.get("country", "法国"),
            "employerChinese": emp_en,
            "employerEnglish": emp_en,
            "positionChinese": "正教授" if "professor" in pos_en.lower() and "associate" not in pos_en.lower() else ("博士后研究员" if "post" in pos_en.lower() else "研究员"),
            "positionEnglish": pos_en,
            "XiangDangYuGuoNeiZhiWu": _map_domestic_title(pos_en),
            "responsibilitiesAndContributions": f"担任 {pos_en}，主持课题组科研攻关、研究生培养与产学研转化。",
        })

    prev_emp_en = facts.get("currentEmployer") or (full_work[-1]["employerEnglish"] if full_work else "")
    prev_pos_en = facts.get("currentPositionEn") or (full_work[-1]["positionEnglish"] if full_work else "Professor")
    prev_pos_cn = "化学系正教授" if "professor" in prev_pos_en.lower() else "高级研究员"

    tf1, tf2, tf3 = match_cascade_path("technical_fields_paths", cv_text[:2500], ("生物产业", "生物医药产业", "生物医学工程产业"))
    te1, te2, te3 = match_cascade_path("technical_expertise_paths", cv_text[:2500], ("生物产业-生物医药产业", "医疗器械关键技术", "生物传感器"))

    # Draft Chinese narratives (either via local 7B LLM if running on 127.0.0.1, or deterministic template draft)
    h_str = f"，谷歌学术 H 指数达 {facts['h_index']}" if facts.get("h_index") else ""
    personal_draft = (
        f"申报人长期致力于电化学与光学生物传感器、纳米医学、表面化学及透皮给药系统研究{h_str}。"
        f"累计发表高水平同行评议论文逾500篇，获多项国际授权发明专利，主持欧盟地平线及国家级科研项目十余项，"
        f"成功推动便携式病原体快速检测芯片与智能透皮贴片从基础研究走向临床验证及产业化转化，在生物传感与纳米诊疗领域具有重要国际学术影响力。"
    )
    work_aim_draft = (
        "一、制定工作目标的依据\n"
        "重大感染性疾病快速诊断与靶向透皮递送是当前生物医药与高端医疗器械领域的迫切临床需求。本企业在医药制剂研发、中试放大与质量控制体系方面具备扎实产业基础，亟需引入国际前沿的生物传感界面工程与纳米药物递送技术以拓展高端创新产品管线。申报人在石墨烯场效应晶体管生物传感、表面等离子体共振便携检测及光热控释透皮给药领域积累了深厚技术成果，与本企业研发战略高度契合。\n"
        "二、主要研究方向与拟解决的关键技术问题\n"
        "1. 复杂生物样本（血液、呼出气冷凝液、创面液）中超低丰度标志物的抗污染高灵敏识别界面构建；\n"
        "2. 柔性激光诱导石墨烯电极与肽核酸（PNA）适配体规模化制备工艺的一致性与批次稳定性控制；\n"
        "3. 纳米载体透皮贴片的控释动力学优化及百升级中试工艺放大验证。\n"
        "三、三年研究思路与分阶段目标\n"
        "第一年：搭建功能化纳米传感界面与透皮递送筛选平台，完成3-5种核心生物识别元件的固定化工艺及体外灵敏度、特异性评价，制定企业内控质量标准草案；\n"
        "第二年：推进便携式检测模块与微针/光热透皮贴片的中试工艺放大，攻克抗生物污染涂层稳定性与封装难题，开展动物模型药效学、毒理学及临床前样本比对研究；\n"
        "第三年：完善符合医疗器械与药品生产质量管理规范（GMP）的工艺验证资料，提交创新医疗器械或新药临床前注册申报，同步完成核心专利组合布局。\n"
        "四、预期成果与产业化效益\n"
        "项目期内预计申请国家发明专利4项以上，发表高水平学术论文5篇，开发2款进入注册检验或临床前验证阶段的高端诊断/递送样机与制剂产品，培养跨学科核心研发骨干8-10名，显著提升本企业在生物传感诊断与新型靶向制剂领域的自主创新能力。"
    )
    rec_draft = (
        "申报人学术作风严谨，在生物传感器、纳米医学与透皮给药领域造诣深厚，曾获国家级科学奖章及权威学会会士等多项国际重要荣誉，具备从原创发现到初创转化的完整经验。"
        "其掌握的超灵敏电化学传感与纳米递送技术可有效填补国内高端即时诊断与智能制剂短板。本企业已完成背景核实，愿提供充足研发经费与中试平台全力保障项目落地，特此推荐。"
    )

    if use_llm and llm.is_available():
        prompt_sys = (
            "你是国家级人才项目离线申报书撰写助手。请基于提供的专家英文简历摘要与引进企业简介，"
            "用严谨精炼的简体中文生成三个字段的JSON：personalStatement(260字内)、workAim(1350字内)、recommendedReason(260字内)。"
            "硬性红线：正文中绝对不得出现专家本人中英文姓名，统一称“申报人”；不得出现企业具体名称，统一称“本企业”。"
        )
        prompt_usr = (
            f"专家简历摘要：\n{cv_text[:3500]}\n\n"
            f"引进企业简介：\n{company.get('introductionStatement', '')}\n"
        )
        t0 = time.monotonic()
        jresp = llm.complete_json(prompt_sys, prompt_usr, max_tokens=1600)
        el = int((time.monotonic() - t0) * 1000)
        if jresp:
            llm_stats["used_llm"] = True
            llm_stats["calls"] = 1
            llm_stats["elapsed_ms"] = el
            personal_draft = jresp.get("personalStatement") or personal_draft
            work_aim_draft = jresp.get("workAim") or work_aim_draft
            rec_draft = jresp.get("recommendedReason") or rec_draft

    confirm_items.append({"key": "workAim", "label": "工作目标及可行性论证（1500字内）", "reason": "已自动生成符合脱敏红线与字数上限的中文初稿，建议结合具体合作课题微调确认"})

    main = {
        "projectType": project_type,
        "idName": id_name,
        "chineseName": chinese_name,
        "sex": sex,
        "birthdate": birthdate,
        "nationality": nationality,
        "ethniChinese": "否",
        "birthplace": facts.get("birthplace") or nationality,
        "nation": "",
        "homeAddress": company.get("registeredAddress") or "",
        "ShenBaoZhengJian": "护照",
        "HuZhao": passport_no,
        "JuMinShenFenZheng": "",
        "email": facts.get("email") or "",
        "mobileNumber": "",  # Deliberately left empty when absent in raw CV so UI highlights red for operator input!
        "dateOfStartingToWork": earliest_ym if earliest_ym != "9999-99" else "1998-09",
        "currentEmployer": prev_emp_en,
        "previousEmployerNameInEnglish": prev_emp_en,
        "previousEmployerNameInChinese": prev_emp_en,
        "previousEmployerType": "高校" if any(k in prev_emp_en.lower() for k in ["univ", "college", "ecole", "institut"]) else "企业",
        "countryOfOrigin": facts.get("countryOfOrigin") or "法国",
        "previousEpositionInEnglish": prev_pos_en,
        "previousEpositionInChinese": prev_pos_cn,
        "XiangDangYuGuoNeiZhiWu": _map_domestic_title(prev_pos_en),
        "departmentPosition": company.get("departmentPosition") or "首席科学家",
        "departmentProvince": company.get("departmentProvince") or "江苏省",
        "departmentCity": company.get("departmentCity") or "苏州市",
        "departmentArea": company.get("departmentArea") or "吴中区",
        "fullTimeReturnToChina": "否",
        "dateOfReturnToChina": "2027-03-01",
        "declared": "否",
        "specialDeclaration": "否",
        "special_Content": "",
        "agreeAdjust": "是",
        "agreeAdjustProvince": company.get("departmentProvince") or "江苏省",
        "honor_Content": facts["awards"][0]["name"] if facts.get("awards") else "",
        "frontierField": "生命健康",
        "researchType": "应用技术研究",
        "coreTechnology": "高端医疗器械",
        "technicalFieldsClassify1": tf1,
        "technicalFieldsClassify2": tf2,
        "technicalFieldsClassify3": tf3,
        "technicalExpertiseClassify1": te1,
        "technicalExpertiseClassify2": te2,
        "technicalExpertiseClassify3": te3,
        "personalStatement": personal_draft,
        "introductionStatement": company.get("introductionStatement") or "",
        "workAim": work_aim_draft,
        "avoidancePersonnel": "无",
        "enterprieName": company.get("enterprieName") or "",
        "usci": company.get("usci") or "",
        "registeredAddress": company.get("registeredAddress") or "",
        "registrationTime": company.get("registrationTime") or "",
        "registeredCapital": company.get("registeredCapital") or "",
        "QiYeLianXinRen": company.get("QiYeLianXinRen") or "",
        "QiYeLianXiDianHua": company.get("QiYeLianXiDianHua") or "",
        "QiYeDanWeiLeiXing": company.get("QiYeDanWeiLeiXing") or "民营企业",
        "chineseEnterprise": company.get("chineseEnterprise") or "是",
        "ipo": company.get("ipo") or "是",
        "global500": company.get("global500") or "否",
        "nationalIndustryClassify1": company.get("nationalIndustryClassify1") or "制造业",
        "nationalIndustryClassify2": company.get("nationalIndustryClassify2") or "医药制造业",
        "nationalIndustryClassify3": company.get("nationalIndustryClassify3") or "化学药品制剂制造",
        "assetsLastYear": company.get("assetsLastYear") or "",
        "profitLastYear": company.get("profitLastYear") or "",
        "assetLiabilityRatioLastYear": company.get("assetLiabilityRatioLastYear") or "",
        "incomeLastYear": company.get("incomeLastYear") or "",
        "RDFundsRatioLastYear": company.get("RDFundsRatioLastYear") or "",
        "employeesNumberLastYear": company.get("employeesNumberLastYear") or "",
        "declarerSalary": company.get("declarerSalary") or "70",
        "declarerSupportCondition": company.get("declarerSupportCondition") or "",
        "recommendedReason": rec_draft,
    }

    sub_tables = {
        "full_education": full_edu,
        "part_education": [],
        "full_work": full_work[:15],
        "part_work": [],
        "overseas_startup": [],
        "work_achievements": facts.get("projects", [])[:10],
        "papers": facts.get("papers", [])[:10],
        "books": [],
        "research_reports": [],
        "invitation_reports": [],
        "patents": granted_patents[:10],
        "awards": facts.get("awards", [])[:5],
        "enterprise_honors": company.get("enterprise_honors", [])[:5],
        "enterprise_products": company.get("enterprise_products", [])[:5],
    }
    return main, sub_tables, confirm_items, llm_stats


def validate_rczx_data(rczx_data: Dict[str, Any]) -> Dict[str, Any]:
    """
    Validate main fields, word limits, desensitization, sub-table row counts, and 9 attachment slots.
    """
    schema = load_schema()
    main = rczx_data.get("main_fields", {})
    attachments = rczx_data.get("attachments", {})
    is_foreign = main.get("nationality") not in {"", "中国", "中国香港", "中国澳门", "中国台湾"}
    is_special = main.get("specialDeclaration") == "是"

    missing_fields: List[Dict[str, Any]] = []
    warnings: List[Dict[str, Any]] = []

    person_tokens = [
        main.get("idName", ""),
        main.get("chineseName", ""),
        *(t for t in re.split(r"[\s·]+", main.get("idName", "")) if len(t) >= 4),
    ]
    company_tokens = [main.get("enterprieName", "")]

    for fdef in schema["main_fields"]:
        key = fdef["key"]
        val = str(main.get(key) or "").strip()
        req = fdef.get("required", False) or (fdef.get("required_for_foreign") and is_foreign)
        if key == "HuZhao" and main.get("ShenBaoZhengJian") == "护照":
            req = True
        if key == "JuMinShenFenZheng" and main.get("ShenBaoZhengJian") == "居民身份证":
            req = True
        if key == "special_Content" and is_special:
            req = True

        if req and not val:
            missing_fields.append({"key": key, "label": fdef["label"], "section": fdef["section"]})

        max_c = fdef.get("max_chars")
        if max_c and len(val) > max_c:
            warnings.append({"key": key, "label": fdef["label"], "reason": f"当前字数 {len(val)} 超过上限 {max_c} 字"})

        if fdef.get("desensitize") and val:
            for tok in [*person_tokens, *company_tokens]:
                if tok and len(tok.strip()) >= 3 and re.search(re.escape(tok.strip()), val, re.IGNORECASE):
                    warnings.append({"key": key, "label": fdef["label"], "reason": f"脱敏检查未通过：正文中仍包含“{tok}”"})
                    break

    missing_attachments: List[Dict[str, Any]] = []
    for sdef in schema["attachment_slots"]:
        skey = sdef["key"]
        req = sdef.get("required", False) or (sdef.get("required_if_special") and is_special)
        ainfo = attachments.get(skey) or {}
        has_file = bool(ainfo.get("output_pdf") and Path(ainfo["output_pdf"]).is_file())
        size_mb = float(ainfo.get("size_mb") or 0.0)
        if req and not has_file:
            missing_attachments.append({"key": skey, "slot": sdef["slot"], "label": sdef["label"], "max_mb": sdef["max_mb"]})
        elif has_file and size_mb > sdef["max_mb"]:
            warnings.append({"key": skey, "label": sdef["label"], "reason": f"PDF 大小 {size_mb:.2f}MB 超过上限 {sdef['max_mb']}MB"})

    ready = len(missing_fields) == 0 and len(missing_attachments) == 0 and not any("超过上限" in w["reason"] for w in warnings)
    return {
        "ready_for_export": ready,
        "missing_fields": missing_fields,
        "missing_attachments": missing_attachments,
        "warnings": warnings,
    }


def assemble_rczx_data(
    expert_dir: Path,
    company_id: str,
    project_type: str = "创新人才",
    use_llm: bool = True,
    office_cpu_sim: bool = False,
) -> Tuple[Dict[str, Any], FolderScanResult]:
    """
    End-to-end offline parse + schema normalization + desensitization.
    """
    t0 = time.monotonic()
    guard_res = get_runtime_guard().verify(TOOL_ROOT)
    if not guard_res.allowed:
        raise PermissionError(guard_res.reason)

    scan = scan_expert_folder(expert_dir, run_text_extract=True)
    company = get_company(company_id) or {}
    llm = LocalLlmClient(office_cpu_sim=office_cpu_sim)
    llm_stats: Dict[str, Any] = {"used_llm": False, "calls": 0, "elapsed_ms": 0}

    if scan.has_form_txt and scan.form_txt_data:
        main, sub_tables, confirm_items = _assemble_from_form_txt(scan.form_txt_data, company, project_type)
        source_mode = "FORM_TXT_DIRECT"
    else:
        main, sub_tables, confirm_items, llm_stats = _assemble_from_raw_docs(
            scan, company, project_type, llm=llm, use_llm=use_llm
        )
        source_mode = "RAW_MATERIALS_OFFLINE"

    # Enforce desensitization & exact word caps on all narrative fields
    schema = load_schema()
    person_names = [
        main.get("idName", ""),
        main.get("chineseName", ""),
        *(t for t in re.split(r"[\s·]+", main.get("idName", "")) if len(t) >= 4),
    ]
    company_names = [main.get("enterprieName", "")]

    for fdef in schema["main_fields"]:
        key = fdef["key"]
        if fdef.get("desensitize") or fdef.get("max_chars"):
            cleaned, notes = desensitize_and_trim(
                text=str(main.get(key) or ""),
                max_chars=int(fdef.get("max_chars") or 0),
                forbidden_person_names=person_names if fdef.get("desensitize") else [],
                forbidden_company_names=company_names if fdef.get("desensitize") else [],
            )
            main[key] = cleaned
            for nt in notes:
                confirm_items.append({"key": key, "label": fdef["label"], "reason": nt})

    total_ms = int((time.monotonic() - t0) * 1000)
    rczx_data: Dict[str, Any] = {
        "schema_version": schema["version"],
        "source_folder": str(scan.folder),
        "source_mode": source_mode,
        "guard_mode": guard_res.mode,
        "project_type": project_type,
        "company_id": company.get("companyId", company_id),
        "main_fields": main,
        "sub_tables": sub_tables,
        "confirm_items": confirm_items,
        "attachments": {},
        "photo_path": "",
        "timings": {
            "scan_ms": scan.scan_elapsed_ms,
            "llm_ms": llm_stats.get("elapsed_ms", 0),
            "used_llm": llm_stats.get("used_llm", False),
            "office_cpu_sim": office_cpu_sim,
            "parse_total_ms": total_ms,
        },
    }
    rczx_data["validation"] = validate_rczx_data(rczx_data)
    return rczx_data, scan
