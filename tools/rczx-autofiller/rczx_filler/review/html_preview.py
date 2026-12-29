from __future__ import annotations

import html
from datetime import date
from pathlib import Path
from typing import Any, Dict, List


def _e(val: Any) -> str:
    return html.escape(str(val if val is not None else "")).replace("\n", "<br>")


def render_html_preview(rczx_data: Dict[str, Any], out_html: Path) -> Path:
    """
    Generate an official-layout A4 HTML preview of the RCZX2025 Application Book (创新人才 / 青年人才),
    so users on macOS or Windows can visually inspect the complete filled application before/without opening RCZX2025.exe.
    """
    m = rczx_data.get("main_fields", {})
    sub = rczx_data.get("sub_tables", {})
    atts = rczx_data.get("attachments", {})
    val = rczx_data.get("validation", {})
    ptype = m.get("projectType") or rczx_data.get("project_type") or "创新人才"
    today = date.today()

    def _rows_html(rows: List[Dict[str, Any]], cols: List[str], empty_msg: str = "无") -> str:
        if not rows:
            return f"<tr><td colspan='{len(cols)+1}' style='text-align:center;color:#666;'>{empty_msg}</td></tr>"
        buf = []
        for idx, r in enumerate(rows, 1):
            tds = "".join(f"<td>{_e(r.get(c, ''))}</td>" for c in cols)
            buf.append(f"<tr><td style='text-align:center;'>{idx}</td>{tds}</tr>")
        return "".join(buf)

    status_banner = (
        "<div class='banner ok'>✅ 预检通过：全部必填字段、字数上限、脱敏规则及必传 PDF 附件均已达标，可直接自动填报导出 PDF。</div>"
        if val.get("ready_for_export")
        else f"<div class='banner warn'>⚠️ 尚有 {len(val.get('missing_fields', []))} 项必填字段、{len(val.get('missing_attachments', []))} 项必传附件待补齐后即可正式导出。</div>"
    )

    att_rows = []
    for i in range(1, 10):
        ai = atts.get(f"slot_{i}", {})
        st = ai.get("status", "MISSING")
        badge = "✅ 已就绪" if st == "READY" else ("❌ 待补传" if st == "MISSING" else "— 选填")
        att_rows.append(
            f"<tr><td style='text-align:center;'>{i}</td><td>{_e(ai.get('label',''))}</td>"
            f"<td>{badge}</td><td>{ai.get('size_mb',0):.2f} / {ai.get('max_mb',5):.0f} MB</td>"
            f"<td>{ai.get('pages',0)} 页</td><td>{_e(', '.join(ai.get('source_files',[])))}</td></tr>"
        )

    doc_html = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>申报书排版预览 - {_e(m.get('idName'))}</title>
<style>
  body {{ background: #eef2f6; font-family: "SimSun", "Songti SC", "PingFang SC", serif; margin: 0; padding: 24px; color: #111; }}
  .toolbar {{ max-width: 860px; margin: 0 auto 16px; font-family: -apple-system, "Microsoft YaHei", sans-serif; display: flex; justify-content: space-between; align-items: center; gap: 12px; }}
  .banner {{ padding: 10px 16px; border-radius: 8px; font-size: 13.5px; flex: 1; }}
  .banner.ok {{ background: #d1fae5; color: #065f46; border: 1px solid #34d399; }}
  .banner.warn {{ background: #fef3c7; color: #92400e; border: 1px solid #f59e0b; }}
  .print-btn {{ padding: 9px 16px; border-radius: 6px; border: none; background: #1d4ed8; color: #fff; cursor: pointer; font-size: 13px; font-weight: 600; }}
  .page {{ max-width: 860px; margin: 0 auto 24px; background: #fff; padding: 48px 56px; box-shadow: 0 4px 18px rgba(0,0,0,0.08); }}
  .cover {{ text-align: center; padding: 60px 20px 40px; border-bottom: 2px solid #111; margin-bottom: 28px; }}
  .cover h1 {{ font-size: 34px; letter-spacing: 12px; margin: 0 0 10px; }}
  .cover h2 {{ font-size: 20px; font-weight: normal; margin: 0 0 48px; }}
  .cover-table {{ margin: 0 auto; width: 78%; border-collapse: collapse; font-size: 15px; }}
  .cover-table td {{ padding: 10px 8px; border-bottom: 1px solid #333; text-align: left; }}
  .cover-table td.lbl {{ width: 130px; font-weight: bold; border-bottom: none; text-align: right; }}
  h3.sec {{ font-family: "SimHei", "PingFang SC", sans-serif; font-size: 16.5px; margin: 26px 0 10px; padding-left: 8px; border-left: 4px solid #1e3a8a; }}
  table.grid {{ width: 100%; border-collapse: collapse; font-size: 12.5px; margin-bottom: 16px; table-layout: fixed; word-wrap: break-word; }}
  table.grid th, table.grid td {{ border: 1px solid #333; padding: 6px 8px; vertical-align: top; line-height: 1.5; }}
  table.grid th {{ background: #f3f4f6; font-family: "SimHei", "PingFang SC", sans-serif; font-weight: 600; }}
  .char-badge {{ float: right; font-size: 11.5px; font-weight: normal; color: #2563eb; font-family: sans-serif; }}
  @media print {{
    body {{ background: #fff; padding: 0; }}
    .toolbar {{ display: none; }}
    .page {{ box-shadow: none; margin: 0; max-width: none; padding: 20px; }}
  }}
</style>
</head>
<body>
<div class="toolbar">
  {status_banner}
  <button class="print-btn" onclick="window.print()">🖨️ 浏览器打印 / 另存预览PDF</button>
</div>
<div class="page">
  <div class="cover">
    <h1>申报书</h1>
    <h2>（{_e(ptype)}）</h2>
    <table class="cover-table">
      <tr><td class="lbl">申 报 人：</td><td>{_e(m.get('idName'))}（{_e(m.get('chineseName'))}）</td></tr>
      <tr><td class="lbl">申报企业：</td><td>{_e(m.get('enterprieName'))}</td></tr>
      <tr><td class="lbl">申报省市：</td><td>{_e(m.get('departmentProvince'))}{_e(m.get('departmentCity'))}{_e(m.get('departmentArea'))}</td></tr>
      <tr><td class="lbl">填报日期：</td><td>{today.year} 年 {today.month:02d} 月 {today.day:02d} 日</td></tr>
    </table>
    <p style="margin-top:40px;font-size:14px;">二〇二五年制（离线预审样表）</p>
  </div>

  <h3 class="sec">一、基本信息</h3>
  <table class="grid">
    <tr><th style="width:16%">有效证件姓名</th><td style="width:34%">{_e(m.get('idName'))}</td><th style="width:16%">中文（音译）名</th><td style="width:34%">{_e(m.get('chineseName'))}</td></tr>
    <tr><th>性别</th><td>{_e(m.get('sex'))}</td><th>出生日期</th><td>{_e(m.get('birthdate'))}</td></tr>
    <tr><th>国籍地区</th><td>{_e(m.get('nationality'))}</td><th>出生国家（地区）</th><td>{_e(m.get('birthplace'))}</td></tr>
    <tr><th>是否华裔</th><td>{_e(m.get('ethniChinese'))}</td><th>证件类型及号码</th><td>{_e(m.get('ShenBaoZhengJian'))}：{_e(m.get('HuZhao') or m.get('JuMinShenFenZheng'))}</td></tr>
    <tr><th>电子邮箱</th><td>{_e(m.get('email'))}</td><th>手机号</th><td>{_e(m.get('mobileNumber'))}</td></tr>
    <tr><th>回国前单位</th><td>{_e(m.get('previousEmployerNameInEnglish'))} / {_e(m.get('previousEmployerNameInChinese'))}</td><th>回国前职务</th><td>{_e(m.get('previousEpositionInEnglish'))} / {_e(m.get('previousEpositionInChinese'))}</td></tr>
    <tr><th>单位类型</th><td>{_e(m.get('previousEmployerType'))}（{_e(m.get('countryOfOrigin'))}）</td><th>相当于国内职称</th><td>{_e(m.get('XiangDangYuGuoNeiZhiWu'))}</td></tr>
    <tr><th>引进职务</th><td>{_e(m.get('departmentPosition'))}</td><th>拟回国时间</th><td>{_e(m.get('dateOfReturnToChina'))}（全职已回：{_e(m.get('fullTimeReturnToChina'))}）</td></tr>
    <tr><th>前沿领域 / 研究类型</th><td>{_e(m.get('frontierField'))} / {_e(m.get('researchType'))}</td><th>关键核心技术</th><td>{_e(m.get('coreTechnology'))}</td></tr>
    <tr><th>所属技术领域</th><td colspan="3">{_e(m.get('technicalFieldsClassify1'))} → {_e(m.get('technicalFieldsClassify2'))} → {_e(m.get('technicalFieldsClassify3'))}</td></tr>
    <tr><th>技术专长</th><td colspan="3">{_e(m.get('technicalExpertiseClassify1'))} → {_e(m.get('technicalExpertiseClassify2'))} → {_e(m.get('technicalExpertiseClassify3'))}</td></tr>
    <tr><th colspan="4">申报人基本情况（限300字）<span class="char-badge">{len(m.get('personalStatement',''))} / 300 字</span></th></tr>
    <tr><td colspan="4">{_e(m.get('personalStatement'))}</td></tr>
    <tr><th colspan="4">引进企业基本情况（限800字）<span class="char-badge">{len(m.get('introductionStatement',''))} / 800 字</span></th></tr>
    <tr><td colspan="4">{_e(m.get('introductionStatement'))}</td></tr>
  </table>

  <h3 class="sec">二、主要学历（全日制）</h3>
  <table class="grid">
    <tr><th style="width:6%">序号</th><th style="width:16%">起止时间</th><th style="width:12%">国家</th><th style="width:28%">院校名称（官方词表/英文）</th><th style="width:14%">专业领域</th><th style="width:10%">学位</th><th style="width:14%">导师</th></tr>
    {_rows_html(sub.get('full_education', []), ['startTime', 'country', 'nameOfCollegeInEnglish', 'professionalField', 'degree', 'mentor'])}
  </table>

  <h3 class="sec">三、工作经历（全职）</h3>
  <table class="grid">
    <tr><th style="width:6%">序号</th><th style="width:15%">起止时间</th><th style="width:10%">国家</th><th style="width:23%">工作单位</th><th style="width:16%">担任职务</th><th style="width:30%">职责与主要贡献</th></tr>
    {_rows_html(sub.get('full_work', []), ['startTime', 'country', 'employerEnglish', 'positionEnglish', 'responsibilitiesAndContributions'])}
  </table>

  <h3 class="sec">四、工作成果及业绩（代表性项目）</h3>
  <table class="grid">
    <tr><th style="width:6%">序号</th><th style="width:14%">起止时间</th><th style="width:28%">项目名称</th><th style="width:16%">项目来源</th><th style="width:10%">排序</th><th style="width:26%">成果与个人贡献</th></tr>
    {_rows_html(sub.get('work_achievements', []), ['startTime', 'name', 'source', 'ranking', 'outcomes'])}
  </table>

  <h3 class="sec">五、技术专长（论文 / 授权专利 / 奖励表彰）</h3>
  <table class="grid">
    <tr><th style="width:6%">序号</th><th style="width:42%">代表性论文标题</th><th style="width:24%">发表期刊</th><th style="width:14%">时间</th><th style="width:14%">作者排序</th></tr>
    {_rows_html(sub.get('papers', []), ['titleChinese', 'journal', 'time', 'ranking'])}
  </table>
  <table class="grid">
    <tr><th style="width:6%">序号</th><th style="width:12%">年份</th><th style="width:34%">代表性授权专利名称</th><th style="width:20%">专利号</th><th style="width:28%">专利情况与贡献</th></tr>
    {_rows_html(sub.get('patents', []), ['time', 'nameChinese', 'number', 'detail'])}
  </table>
  <table class="grid">
    <tr><th style="width:6%">序号</th><th style="width:14%">获奖时间</th><th style="width:38%">奖项名称</th><th style="width:22%">颁发机构</th><th style="width:20%">排序</th></tr>
    {_rows_html(sub.get('awards', []), ['time', 'name', 'department', 'ranking'])}
  </table>

  <h3 class="sec">六、工作计划及个人承诺</h3>
  <table class="grid">
    <tr><th>申报人拟实现工作目标及可行性论证（限1500字）<span class="char-badge">{len(m.get('workAim',''))} / 1500 字</span></th></tr>
    <tr><td>{_e(m.get('workAim'))}</td></tr>
  </table>

  <h3 class="sec">七、用人单位情况及承诺</h3>
  <table class="grid">
    <tr><th style="width:20%">企业名称</th><td style="width:30%">{_e(m.get('enterprieName'))}</td><th style="width:20%">统一社会信用代码</th><td style="width:30%">{_e(m.get('usci'))}</td></tr>
    <tr><th>注册资本（万元）</th><td>{_e(m.get('registeredCapital'))}</td><th>企业联系人及电话</th><td>{_e(m.get('QiYeLianXinRen'))} / {_e(m.get('QiYeLianXiDianHua'))}</td></tr>
    <tr><th>上年末资产/营收(万元)</th><td>{_e(m.get('assetsLastYear'))} / {_e(m.get('incomeLastYear'))}</td><th>研发投入比(%) / 员工数</th><td>{_e(m.get('RDFundsRatioLastYear'))}% / {_e(m.get('employeesNumberLastYear'))}人</td></tr>
    <tr><th>国民经济行业</th><td colspan="3">{_e(m.get('nationalIndustryClassify1'))} → {_e(m.get('nationalIndustryClassify2'))} → {_e(m.get('nationalIndustryClassify3'))}</td></tr>
    <tr><th colspan="4">拟提供申报人支持条件（限300字）<span class="char-badge">{len(m.get('declarerSupportCondition',''))} / 300 字</span></th></tr>
    <tr><td colspan="4">{_e(m.get('declarerSupportCondition'))}</td></tr>
    <tr><th colspan="4">申报人推荐理由（限300字）<span class="char-badge">{len(m.get('recommendedReason',''))} / 300 字</span></th></tr>
    <tr><td colspan="4">{_e(m.get('recommendedReason'))}</td></tr>
  </table>

  <h3 class="sec">八、九项合规 PDF 附件打包清单</h3>
  <table class="grid">
    <tr><th style="width:7%">槽位</th><th style="width:29%">附件栏名称</th><th style="width:12%">状态</th><th style="width:14%">体积/上限</th><th style="width:10%">页数</th><th style="width:28%">合并来源文件</th></tr>
    {''.join(att_rows)}
  </table>
</div>
</body>
</html>
"""
    out_html.parent.mkdir(parents=True, exist_ok=True)
    out_html.write_text(doc_html, encoding="utf-8")
    return out_html
