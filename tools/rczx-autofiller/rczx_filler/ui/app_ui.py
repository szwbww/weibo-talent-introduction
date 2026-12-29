from __future__ import annotations

import json
import sys
import threading
import urllib.parse
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional

from ..config import DEFAULT_INPUTS_DIR, DEFAULT_OUTPUTS_DIR, ensure_runtime_dirs, load_enums, load_schema
from ..service import (
    check_local_llm_status,
    list_companies,
    list_expert_folders,
    load_staged_data,
    open_in_os,
    replace_slot_attachment,
    run_export_pipeline,
    run_parse_pipeline,
    save_company,
    update_single_field,
)


class UiState:
    def __init__(self, inputs_root: Optional[Path] = None) -> None:
        ensure_runtime_dirs()
        self.inputs_root: Path = (inputs_root or DEFAULT_INPUTS_DIR).resolve()
        self.extra_dirs: List[Path] = []
        self.webview_window: Any = None


UI_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>RCZX2025 离线申报智能助手（可视化测试版）</title>
<style>
  * { box-sizing: border-box; }
  body {
    margin: 0; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif;
    background: #f3f5f9; color: #1e293b; font-size: 13.5px; height: 100vh; display: flex; flex-direction: column;
  }
  .topbar {
    background: #0f172a; color: #fff; padding: 10px 18px; display: flex; align-items: center; justify-content: space-between;
  }
  .topbar-title { font-size: 15px; font-weight: 700; display: flex; align-items: center; gap: 10px; }
  .badge { font-size: 11.5px; padding: 2px 9px; border-radius: 999px; font-weight: 500; }
  .badge-green { background: rgba(16,185,129,0.2); color: #34d399; }
  .badge-blue { background: rgba(59,130,246,0.25); color: #93c5fd; }
  .subbar {
    background: #fff; border-bottom: 1px solid #e2e8f0; padding: 10px 18px;
    display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 10px;
  }
  .group { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
  select, input[type="text"], textarea {
    font-family: inherit; font-size: 13px; border: 1px solid #cbd5e1; border-radius: 6px; padding: 6px 10px; background: #fff; color: #0f172a;
  }
  select:focus, input[type="text"]:focus, textarea:focus { outline: none; border-color: #2563eb; box-shadow: 0 0 0 2px rgba(37,99,235,0.12); }
  .btn {
    cursor: pointer; font-family: inherit; font-size: 12.5px; font-weight: 500; padding: 6px 12px;
    border-radius: 6px; border: 1px solid #cbd5e1; background: #f8fafc; color: #1e293b; transition: all .12s;
  }
  .btn:hover { background: #e2e8f0; }
  .btn:disabled { opacity: 0.55; cursor: not-allowed; }
  .btn-primary { background: #2563eb; border-color: #2563eb; color: #fff; font-weight: 600; }
  .btn-primary:hover { background: #1d4ed8; }
  .btn-export { background: #059669; border-color: #059669; color: #fff; font-size: 14px; font-weight: 700; padding: 9px 20px; }
  .btn-export:hover { background: #047857; }
  .workspace { flex: 1; display: grid; grid-template-columns: 280px 1fr; min-height: 0; }
  .sidebar {
    background: #f8fafc; border-right: 1px solid #e2e8f0; padding: 12px; overflow-y: auto; display: flex; flex-direction: column; gap: 8px;
  }
  .side-head { font-size: 12px; font-weight: 600; color: #64748b; display: flex; justify-content: space-between; padding: 0 4px 4px; }
  .dir-card {
    background: #fff; border: 1px solid #e2e8f0; border-radius: 8px; padding: 10px 12px; cursor: pointer; transition: all .12s;
  }
  .dir-card:hover { border-color: #3b82f6; }
  .dir-card.active { border-color: #2563eb; box-shadow: 0 0 0 2px rgba(37,99,235,0.16); background: #eff6ff; }
  .dir-name { font-weight: 600; font-size: 13px; margin-bottom: 5px; word-break: break-all; }
  .dir-meta { display: flex; justify-content: space-between; align-items: center; font-size: 11.5px; color: #64748b; }
  .pill { padding: 1px 8px; border-radius: 999px; font-size: 11px; font-weight: 600; }
  .pill-idle { background: #e2e8f0; color: #475569; }
  .pill-warn { background: #fef3c7; color: #b45309; }
  .pill-ok { background: #d1fae5; color: #065f46; }
  .main { display: flex; flex-direction: column; min-height: 0; background: #fff; }
  .content { flex: 1; overflow-y: auto; padding: 18px 22px; }
  .footer {
    border-top: 1px solid #e2e8f0; background: #f8fafc; padding: 12px 22px;
    display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  }
  .banner-head {
    display: flex; justify-content: space-between; align-items: center; gap: 12px;
    padding-bottom: 14px; border-bottom: 1px solid #e2e8f0; margin-bottom: 14px; flex-wrap: wrap;
  }
  .tabs { display: flex; gap: 8px; margin-bottom: 16px; flex-wrap: wrap; }
  .tab {
    padding: 7px 14px; border-radius: 6px; border: 1px solid #e2e8f0; background: #f1f5f9;
    color: #475569; font-weight: 600; font-size: 12.5px; cursor: pointer;
  }
  .tab.active { background: #2563eb; border-color: #2563eb; color: #fff; }
  .card { border: 1px solid #e2e8f0; border-radius: 8px; padding: 12px 14px; margin-bottom: 10px; background: #fff; }
  .card-red { border-left: 4px solid #ef4444; background: #fef2f2; }
  .card-amber { border-left: 4px solid #f59e0b; background: #fffbeb; }
  .card-green { border-left: 4px solid #10b981; background: #ecfdf5; }
  .f-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px; gap: 8px; }
  .f-title { font-weight: 600; font-size: 13px; }
  .f-tag-red { color: #dc2626; font-size: 11.5px; font-weight: 700; }
  .f-tag-amber { color: #b45309; font-size: 11.5px; font-weight: 600; }
  .full { width: 100%; }
  .slot-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(265px, 1fr)); gap: 10px; }
  .field-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(280px, 1fr)); gap: 10px; }
  .toast {
    position: fixed; bottom: 72px; right: 24px; max-width: 440px; padding: 12px 16px; border-radius: 8px;
    background: #0f172a; color: #fff; font-size: 13px; box-shadow: 0 8px 24px rgba(0,0,0,0.18); display: none; z-index: 99;
  }
  .modal-mask {
    position: fixed; inset: 0; background: rgba(15,23,42,0.5); display: none; align-items: center; justify-content: center; z-index: 90;
  }
  .modal {
    background: #fff; border-radius: 10px; width: 640px; max-width: 94vw; max-height: 86vh; overflow-y: auto; padding: 20px;
  }
</style>
</head>
<body>
<div class="topbar">
  <div class="topbar-title">
    <span>RCZX2025 离线申报智能助手</span>
    <span class="badge badge-green">100% 本地离线 · 测试版(已预留U盘接口)</span>
  </div>
  <div class="group">
    <span class="badge badge-blue" id="llmBadge">正在检测本地引擎...</span>
  </div>
</div>

<div class="subbar">
  <div class="group">
    <button class="btn" onclick="pickRootFolder()">📂 切换材料总目录</button>
    <button class="btn" onclick="addSingleExpertFolder()">➕ 添加单个专家目录</button>
    <button class="btn" onclick="refreshFolders()">🔄 刷新列表</button>
  </div>
  <div class="group">
    <span>申报类型：</span>
    <select id="projectTypeSel">
      <option value="创新人才">人才计划 · 创新人才</option>
      <option value="青年人才">人才计划 · 青年人才</option>
    </select>
    <span>匹配企业：</span>
    <select id="companySel"></select>
    <button class="btn" onclick="openCompanyModal()">🏢 管理企业库</button>
    <label style="font-size:12px;color:#475569;display:flex;align-items:center;gap:4px;cursor:pointer;" title="在Mac上测试时限制6线程纯CPU推理，模拟普通办公Windows速度">
      <input type="checkbox" id="cpuSimChk"> 模拟办公机速度
    </label>
  </div>
</div>

<div class="workspace">
  <div class="sidebar">
    <div class="side-head">
      <span id="dirCountLbl">专家材料目录 (0)</span>
      <span>点击选择</span>
    </div>
    <div id="folderListBox"></div>
  </div>

  <div class="main">
    <div class="content" id="mainContent">
      <div style="text-align:center;color:#64748b;padding:80px 20px;">
        请在左侧点击一个专家目录，或点击左上角 <b>【➕ 添加单个专家目录】</b> 开始解析。
      </div>
    </div>
    <div class="footer">
      <div id="footStatus" style="font-size:12.5px;color:#475569;">就绪</div>
      <div class="group">
        <button class="btn" id="btnPreview" onclick="openPreview()" disabled>👁️ 预览《申报书》排版</button>
        <button class="btn" id="btnOpenOut" onclick="openExportDir()">📂 打开导出结果目录</button>
        <button class="btn btn-export" id="btnExport" onclick="runAutoExport()" disabled>🚀 一键自动填报并导出 PDF</button>
      </div>
    </div>
  </div>
</div>

<div class="toast" id="toast"></div>

<div class="modal-mask" id="companyModal">
  <div class="modal">
    <h3 style="margin:0 0 12px;">🏢 编辑/新增引进企业档案（保存一次，所有专家共享复用）</h3>
    <div class="field-grid" id="companyFormGrid"></div>
    <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:16px;">
      <button class="btn" onclick="document.getElementById('companyModal').style.display='none'">取消</button>
      <button class="btn btn-primary" onclick="saveCompanyProfile()">💾 保存企业档案</button>
    </div>
  </div>
</div>

<script>
let SCHEMA = null;
let COMPANIES = [];
let FOLDERS = [];
let CURRENT_PATH = "";
let CURRENT_DATA = null;
let ACTIVE_TAB = "todo";

function toast(msg, ms=4200) {
  const t = document.getElementById('toast');
  t.textContent = msg;
  t.style.display = 'block';
  clearTimeout(window._toastTimer);
  window._toastTimer = setTimeout(() => { t.style.display = 'none'; }, ms);
}

async function api(path, method="GET", body=null) {
  const opts = { method, headers: {"Content-Type": "application/json"} };
  if (body !== null) opts.body = JSON.stringify(body);
  const res = await fetch(path, opts);
  const data = await res.json();
  if (!res.ok) throw new Error(data.error || "请求失败");
  return data;
}

async function initApp() {
  const boot = await api("/api/bootstrap");
  SCHEMA = boot.schema;
  COMPANIES = boot.companies;
  document.getElementById("llmBadge").textContent = boot.llm.mode_label;
  renderCompanySelect();
  await refreshFolders();
}

function renderCompanySelect() {
  const sel = document.getElementById("companySel");
  sel.innerHTML = COMPANIES.map(c => `<option value="${c.companyId}">${c.enterprieName}</option>`).join("");
}

async function refreshFolders() {
  const res = await api("/api/folders");
  FOLDERS = res.folders;
  document.getElementById("dirCountLbl").textContent = `专家材料目录 (${FOLDERS.length})`;
  const box = document.getElementById("folderListBox");
  if (!FOLDERS.length) {
    box.innerHTML = `<div style="font-size:12px;color:#64748b;padding:16px 8px;text-align:center;">
      目录为空。<br>请将专家文件夹放入 <code>1_放入专家材料</code>，或点击上方【➕ 添加单个专家目录】。
    </div>`;
    return;
  }
  if (!CURRENT_PATH || !FOLDERS.some(f => f.path === CURRENT_PATH)) {
    CURRENT_PATH = FOLDERS[0].path;
  }
  box.innerHTML = FOLDERS.map(f => {
    let pill = `<span class="pill pill-idle">未解析</span>`;
    if (f.status === "READY") pill = `<span class="pill pill-ok">已就绪</span>`;
    else if (f.status === "NEEDS_INPUT") pill = `<span class="pill pill-warn">待补 ${f.missing_count} 项</span>`;
    return `<div class="dir-card ${f.path===CURRENT_PATH?'active':''}" onclick="selectFolder(${JSON.stringify(f.path).replace(/"/g,'&quot;')})">
      <div class="dir-name">📁 ${escapeHtml(f.name)}</div>
      <div class="dir-meta">
        <span>${f.has_form_txt ? '含form.txt' : '散装原件'} · ${f.file_count}份文件</span>
        ${pill}
      </div>
    </div>`;
  }).join("");
  await loadExpertDetail(CURRENT_PATH);
}

function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

async function selectFolder(p) {
  CURRENT_PATH = p;
  ACTIVE_TAB = "todo";
  await refreshFolders();
}

async function loadExpertDetail(p) {
  const res = await api("/api/expert?path=" + encodeURIComponent(p));
  CURRENT_DATA = res.data;
  renderMain(res.folder);
}

function renderMain(folderInfo) {
  const box = document.getElementById("mainContent");
  const btnPrev = document.getElementById("btnPreview");
  const btnExp = document.getElementById("btnExport");
  const foot = document.getElementById("footStatus");

  if (!CURRENT_DATA) {
    btnPrev.disabled = true;
    btnExp.disabled = true;
    foot.textContent = "该目录尚未解析，点击【⚡ 一键离线解析此目录】即可自动提取字段并打包 PDF 附件";
    box.innerHTML = `
      <div class="banner-head">
        <div>
          <div style="font-size:17px;font-weight:700;">📁 ${escapeHtml(folderInfo.name)}</div>
          <div style="font-size:12.5px;color:#64748b;margin-top:4px;">路径：${escapeHtml(folderInfo.path)}（共检测到 ${folderInfo.file_count} 份材料文件）</div>
        </div>
        <button class="btn btn-primary" style="font-size:14px;padding:9px 18px;" id="btnParseNow" onclick="parseCurrent()">⚡ 一键离线解析此目录</button>
      </div>
      <div style="padding:48px 20px;text-align:center;color:#64748b;">
        点击右上角蓝色按钮，软件将在本地自动读取简历/护照/证书/专利，并将散装 Word/图片附件合并压缩为符合官方要求的 9 份 PDF。
      </div>
    `;
    return;
  }

  btnPrev.disabled = false;
  btnExp.disabled = false;
  const m = CURRENT_DATA.main_fields || {};
  const val = CURRENT_DATA.validation || {};
  const missFields = val.missing_fields || [];
  const missAtts = val.missing_attachments || [];
  const confirms = CURRENT_DATA.confirm_items || [];
  const timings = CURRENT_DATA.timings || {};

  const todoTotal = missFields.length + missAtts.length;
  foot.textContent = val.ready_for_export
    ? `✅ 全部必填项与 9 槽位附件已达标（解析耗时 ${((timings.parse_total_ms||0)+(timings.attachments_ms||0))/1000}s）`
    : `⚠️ 还有 ${todoTotal} 项红色必填/必传项需补齐（补齐后即可一键导出正式 PDF）`;

  const fdefMap = {};
  (SCHEMA.main_fields || []).forEach(f => { fdefMap[f.key] = f; });

  let tabBody = "";
  if (ACTIVE_TAB === "todo") {
    let cards = [];
    if (val.ready_for_export) {
      cards.push(`<div class="card card-green">
        <div class="f-title" style="color:#065f46;">✅ 所有必填项、脱敏红线、字数上限及必传 PDF 附件均已合规就绪！</div>
        <div style="font-size:12.5px;color:#047857;margin-top:4px;">您可以直接点击右下角绿色按钮【🚀 一键自动填报并导出 PDF】，或浏览下方黄色提示项做微调。</div>
      </div>`);
    }
    missFields.forEach(mf => {
      const fd = fdefMap[mf.key] || {};
      cards.push(`<div class="card card-red">
        <div class="f-head">
          <span class="f-title">【必填缺失】${escapeHtml(mf.label)} <span style="color:#64748b;font-weight:normal;">(${escapeHtml(mf.section)})</span></span>
          <span class="f-tag-red">未在原件中检出 · 请直接输入</span>
        </div>
        <input class="full" type="text" value="${escapeHtml(m[mf.key]||'')}" placeholder="在此输入后自动保存..." onchange="saveField('${mf.key}', this.value)">
      </div>`);
    });
    missAtts.forEach(ma => {
      cards.push(`<div class="card card-red">
        <div class="f-head">
          <span class="f-title">【必传附件缺失】槽位 ${ma.slot}：${escapeHtml(ma.label)}</span>
          <span class="f-tag-red">支持选 PDF/Word/图片 · 自动转PDF并压至 ≤${ma.max_mb}MB</span>
        </div>
        <button class="btn btn-primary" onclick="pickSlotAttachment(${ma.slot})">📎 选择文件补传至槽位 ${ma.slot}</button>
      </div>`);
    });

    // Deduplicate editable confirm keys
    const seenConfirmKeys = new Set();
    confirms.forEach(ci => {
      if (seenConfirmKeys.has(ci.key)) return;
      seenConfirmKeys.add(ci.key);
      const fd = fdefMap[ci.key];
      if (fd) {
        const curVal = m[ci.key] || "";
        const maxC = fd.max_chars ? `（当前 ${curVal.length} / ${fd.max_chars} 字）` : "";
        const editor = fd.type === "textarea"
          ? `<textarea class="full" rows="4" onchange="saveField('${ci.key}', this.value)">${escapeHtml(curVal)}</textarea>`
          : `<input class="full" type="text" value="${escapeHtml(curVal)}" onchange="saveField('${ci.key}', this.value)">`;
        cards.push(`<div class="card card-amber">
          <div class="f-head">
            <span class="f-title">${escapeHtml(fd.label)} ${maxC}</span>
            <span class="f-tag-amber">⚠️ ${escapeHtml(ci.reason)}</span>
          </div>
          ${editor}
        </div>`);
      } else {
        cards.push(`<div class="card card-amber">
          <div class="f-head">
            <span class="f-title">${escapeHtml(ci.label)}</span>
            <span class="f-tag-amber">提醒核对</span>
          </div>
          <div style="font-size:12.5px;color:#78350f;">${escapeHtml(ci.reason)}</div>
        </div>`);
      }
    });
    tabBody = cards.join("");
  } else if (ACTIVE_TAB === "att") {
    const atts = CURRENT_DATA.attachments || {};
    const boxes = (SCHEMA.attachment_slots || []).map(sd => {
      const ai = atts[sd.key] || {};
      const st = ai.status || "MISSING";
      const border = st === "READY" ? "#10b981" : (st === "MISSING" ? "#ef4444" : "#cbd5e1");
      const badge = st === "READY" ? `<span class="pill pill-ok">✅ ${ai.size_mb}MB / ${ai.pages}页</span>`
        : (st === "MISSING" ? `<span class="pill pill-warn" style="background:#fee2e2;color:#b91c1c;">❌ 必传缺失</span>` : `<span class="pill pill-idle">选填未传</span>`);
      const srcs = (ai.source_files || []).join(", ") || "暂无文件";
      return `<div class="card" style="border-left:4px solid ${border};margin-bottom:0;">
        <div class="f-head"><span class="f-title">${escapeHtml(sd.label)}</span>${badge}</div>
        <div style="font-size:11.5px;color:#64748b;margin:6px 0 10px;min-height:32px;">来源：${escapeHtml(srcs)}</div>
        <div class="group">
          <button class="btn" onclick="pickSlotAttachment(${sd.slot})">📎 选择/替换文件</button>
          ${ai.output_pdf ? `<button class="btn" onclick="openFile(${JSON.stringify(ai.output_pdf).replace(/"/g,'&quot;')})">📄 打开PDF</button>` : ''}
        </div>
      </div>`;
    });
    tabBody = `<div class="slot-grid">${boxes.join("")}</div>`;
  } else {
    const inputs = (SCHEMA.main_fields || []).map(fd => {
      const v = m[fd.key] || "";
      const isArea = fd.type === "textarea";
      return `<div class="card" style="${isArea ? 'grid-column: 1 / -1;' : ''}margin-bottom:0;">
        <div class="f-head">
          <span class="f-title">${escapeHtml(fd.label)}</span>
          <span style="font-size:11px;color:#64748b;">${escapeHtml(fd.section)} ${fd.max_chars ? `(${v.length}/${fd.max_chars}字)` : ''}</span>
        </div>
        ${isArea
          ? `<textarea class="full" rows="4" onchange="saveField('${fd.key}', this.value)">${escapeHtml(v)}</textarea>`
          : `<input class="full" type="text" value="${escapeHtml(v)}" onchange="saveField('${fd.key}', this.value)">`}
      </div>`;
    });
    tabBody = `<div class="field-grid">${inputs.join("")}</div>`;
  }

  box.innerHTML = `
    <div class="banner-head">
      <div>
        <div style="font-size:17px;font-weight:700;">${escapeHtml(m.idName || folderInfo.name)} ${m.chineseName ? `（${escapeHtml(m.chineseName)}）` : ''}</div>
        <div style="font-size:12.5px;color:#64748b;margin-top:3px;">
          申报类型：<b>${escapeHtml(m.projectType)}</b> · 国籍：${escapeHtml(m.nationality||'—')} · 引进企业：${escapeHtml(m.enterprieName||'—')}
        </div>
      </div>
      <div class="group">
        <button class="btn" onclick="openExcel()">📊 打开 Excel 核对表</button>
        <button class="btn btn-primary" id="btnParseNow" onclick="parseCurrent()">🔄 重新离线解析</button>
      </div>
    </div>
    <div class="tabs">
      <div class="tab ${ACTIVE_TAB==='todo'?'active':''}" onclick="ACTIVE_TAB='todo';renderMain(${JSON.stringify(folderInfo).replace(/"/g,'&quot;')})">
        🎯 仅看需补填/确认 (${todoTotal} 必填缺失)
      </div>
      <div class="tab ${ACTIVE_TAB==='att'?'active':''}" onclick="ACTIVE_TAB='att';renderMain(${JSON.stringify(folderInfo).replace(/"/g,'&quot;')})">
        📎 9项PDF附件状态
      </div>
      <div class="tab ${ACTIVE_TAB==='all'?'active':''}" onclick="ACTIVE_TAB='all';renderMain(${JSON.stringify(folderInfo).replace(/"/g,'&quot;')})">
        📋 全部主表字段 (${(SCHEMA.main_fields||[]).length}项)
      </div>
    </div>
    ${tabBody}
  `;
}

async function parseCurrent() {
  if (!CURRENT_PATH) return;
  const btn = document.getElementById("btnParseNow");
  if (btn) { btn.disabled = true; btn.textContent = "⏳ 正在离线解析与压缩PDF..."; }
  try {
    const res = await api("/api/parse", "POST", {
      path: CURRENT_PATH,
      project_type: document.getElementById("projectTypeSel").value,
      company_id: document.getElementById("companySel").value,
      office_cpu_sim: document.getElementById("cpuSimChk").checked
    });
    CURRENT_DATA = res.data;
    toast("✅ 离线解析与 9 槽位 PDF 合并压缩完成！");
    await refreshFolders();
  } catch (e) {
    toast("❌ 解析出错：" + e.message);
    if (btn) { btn.disabled = false; btn.textContent = "⚡ 一键离线解析此目录"; }
  }
}

async function saveField(key, val) {
  try {
    const res = await api("/api/update-field", "POST", { path: CURRENT_PATH, key, value: val });
    CURRENT_DATA = res.data;
    toast("💾 已保存修改并更新校验状态", 2000);
    await refreshFolders();
  } catch (e) {
    toast("❌ 保存失败：" + e.message);
  }
}

async function pickRootFolder() {
  const res = await api("/api/pick-folder", "POST", { mode: "root" });
  if (res.picked) {
    CURRENT_PATH = "";
    toast("📂 已切换材料总目录：" + res.picked);
    await refreshFolders();
  }
}

async function addSingleExpertFolder() {
  const res = await api("/api/pick-folder", "POST", { mode: "single" });
  if (res.picked) {
    CURRENT_PATH = res.picked;
    toast("➕ 已加入专家目录：" + res.picked);
    await refreshFolders();
  }
}

async function pickSlotAttachment(slotNo) {
  const res = await api("/api/pick-slot-file", "POST", { path: CURRENT_PATH, slot: slotNo });
  if (res.updated) {
    CURRENT_DATA = res.data;
    toast(`✅ 槽位 ${slotNo} 文件已自动转成 PDF 并压缩达标！`);
    await refreshFolders();
  }
}

async function openPreview() {
  if (!CURRENT_DATA) return;
  await api("/api/open-staged-file", "POST", { path: CURRENT_PATH, kind: "preview" });
}

async function openExcel() {
  if (!CURRENT_DATA) return;
  await api("/api/open-staged-file", "POST", { path: CURRENT_PATH, kind: "excel" });
}

async function openFile(filePath) {
  await api("/api/open-path", "POST", { target: filePath });
}

async function openExportDir() {
  await api("/api/open-export-root", "POST", {});
}

async function runAutoExport() {
  if (!CURRENT_PATH) return;
  const btn = document.getElementById("btnExport");
  btn.disabled = true;
  btn.textContent = "⏳ 正在执行填报校验与导出...";
  try {
    const res = await api("/api/export", "POST", { path: CURRENT_PATH });
    toast((res.ok ? "🎉 " : "⚠️ ") + res.message, 6000);
  } catch (e) {
    toast("❌ 导出失败：" + e.message);
  } finally {
    btn.disabled = false;
    btn.textContent = "🚀 一键自动填报并导出 PDF";
  }
}

const COMP_FIELDS = [
  ["enterprieName", "企业名称"], ["usci", "统一社会信用代码"], ["registeredAddress", "注册地址"],
  ["registrationTime", "注册时间(YYYY-MM-DD)"], ["registeredCapital", "注册资本(万元)"],
  ["QiYeLianXinRen", "企业联系人"], ["QiYeLianXiDianHua", "企业联系电话"],
  ["departmentProvince", "引进省"], ["departmentCity", "引进市"], ["departmentArea", "引进区县"],
  ["departmentPosition", "默认引进职务"], ["declarerSalary", "拟提供年薪(万元)"],
  ["assetsLastYear", "上年末资产总额(万元)"], ["incomeLastYear", "上年末营业收入(万元)"],
  ["profitLastYear", "上年末利润总额(万元)"], ["assetLiabilityRatioLastYear", "资产负债率(%)"],
  ["RDFundsRatioLastYear", "研发投入比例(%)"], ["employeesNumberLastYear", "上年末职工人数"]
];

function openCompanyModal() {
  const cid = document.getElementById("companySel").value;
  const c = COMPANIES.find(x => x.companyId === cid) || {};
  const grid = document.getElementById("companyFormGrid");
  grid.innerHTML = COMP_FIELDS.map(([k, lbl]) => `
    <div>
      <div style="font-size:12px;font-weight:600;margin-bottom:4px;">${lbl}</div>
      <input class="full" id="cf_${k}" type="text" value="${escapeHtml(c[k]||'')}">
    </div>
  `).join("");
  document.getElementById("companyModal").style.display = "flex";
}

async function saveCompanyProfile() {
  const cid = document.getElementById("companySel").value;
  const base = Object.assign({}, COMPANIES.find(x => x.companyId === cid) || {});
  COMP_FIELDS.forEach(([k]) => { base[k] = document.getElementById("cf_" + k).value.trim(); });
  const res = await api("/api/save-company", "POST", base);
  COMPANIES = res.companies;
  renderCompanySelect();
  document.getElementById("companySel").value = res.saved.companyId;
  document.getElementById("companyModal").style.display = "none";
  toast("✅ 企业档案已保存！");
}

initApp();
</script>
</body>
</html>
"""


def _pick_directory_dialog(state: UiState, title: str) -> str:
    if state.webview_window is not None:
        try:
            import webview  # type: ignore
            res = state.webview_window.create_file_dialog(webview.FOLDER_DIALOG)
            if res:
                return str(res[0])
        except Exception:
            pass
    if sys.platform == "darwin":
        import subprocess
        script = f'POSIX path of (choose folder with prompt "{title}")'
        proc = subprocess.run(["osascript", "-e", script], capture_output=True, text=True)
        if proc.returncode == 0 and proc.stdout.strip():
            return proc.stdout.strip()
    return ""


def _pick_files_dialog(state: UiState, title: str) -> List[str]:
    if state.webview_window is not None:
        try:
            import webview  # type: ignore
            res = state.webview_window.create_file_dialog(
                webview.OPEN_DIALOG,
                allow_multiple=True,
                file_types=("材料文件 (*.pdf;*.docx;*.jpg;*.jpeg;*.png)", "All files (*.*)"),
            )
            if res:
                return [str(x) for x in res]
        except Exception:
            pass
    if sys.platform == "darwin":
        import subprocess
        script = f'POSIX path of (choose file with prompt "{title}")'
        proc = subprocess.run(["osascript", "-e", script], capture_output=True, text=True)
        if proc.returncode == 0 and proc.stdout.strip():
            return [proc.stdout.strip()]
    return []


def create_http_server(state: UiState) -> ThreadingHTTPServer:
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *args: Any) -> None:
            return  # quiet loopback UI server

        def _send_json(self, obj: Any, status: int = 200) -> None:
            raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _read_json(self) -> Dict[str, Any]:
            ln = int(self.headers.get("Content-Length") or 0)
            if ln <= 0:
                return {}
            return json.loads(self.rfile.read(ln).decode("utf-8"))

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            if parsed.path == "/":
                raw = UI_HTML.encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return
            if parsed.path == "/api/bootstrap":
                self._send_json({
                    "schema": load_schema(),
                    "enums": load_enums(),
                    "companies": list_companies(),
                    "llm": check_local_llm_status(),
                    "platform": sys.platform,
                })
                return
            if parsed.path == "/api/folders":
                self._send_json({"folders": list_expert_folders(state.inputs_root, state.extra_dirs)})
                return
            if parsed.path == "/api/expert":
                qs = urllib.parse.parse_qs(parsed.query)
                p = Path(qs.get("path", [""])[0])
                folders = list_expert_folders(state.inputs_root, [*state.extra_dirs, p])
                finfo = next((f for f in folders if f["path"] == str(p.resolve())), {"name": p.name, "path": str(p), "file_count": 0})
                self._send_json({"folder": finfo, "data": load_staged_data(p)})
                return
            self._send_json({"error": "Not found"}, status=404)

        def do_POST(self) -> None:
            try:
                body = self._read_json()
                if self.path == "/api/parse":
                    data = run_parse_pipeline(
                        expert_dir=Path(body["path"]),
                        company_id=body.get("company_id", "wuzhong_pharma"),
                        project_type=body.get("project_type", "创新人才"),
                        office_cpu_sim=bool(body.get("office_cpu_sim", False)),
                    )
                    self._send_json({"data": data})
                    return
                if self.path == "/api/update-field":
                    data = update_single_field(Path(body["path"]), body["key"], str(body.get("value", "")))
                    self._send_json({"data": data})
                    return
                if self.path == "/api/pick-folder":
                    picked = _pick_directory_dialog(state, "请选择专家材料文件夹")
                    if picked:
                        pp = Path(picked).resolve()
                        if body.get("mode") == "root":
                            state.inputs_root = pp
                        else:
                            if pp not in state.extra_dirs:
                                state.extra_dirs.append(pp)
                    self._send_json({"picked": picked})
                    return
                if self.path == "/api/pick-slot-file":
                    files = _pick_files_dialog(state, f"请选择槽位 {body['slot']} 的证明文件（PDF/Word/图片）")
                    if not files:
                        self._send_json({"updated": False})
                        return
                    data = replace_slot_attachment(Path(body["path"]), int(body["slot"]), [Path(x) for x in files])
                    self._send_json({"updated": True, "data": data})
                    return
                if self.path == "/api/open-staged-file":
                    st_data = load_staged_data(Path(body["path"]))
                    if st_data:
                        st_dir = Path(st_data["staging_dir"])
                        target = st_dir / ("preview.html" if body.get("kind") == "preview" else "review.xlsx")
                        open_in_os(target)
                    self._send_json({"ok": True})
                    return
                if self.path == "/api/open-path":
                    open_in_os(Path(body["target"]))
                    self._send_json({"ok": True})
                    return
                if self.path == "/api/open-export-root":
                    open_in_os(DEFAULT_OUTPUTS_DIR)
                    self._send_json({"ok": True})
                    return
                if self.path == "/api/export":
                    res = run_export_pipeline(Path(body["path"]))
                    if res.get("exported_pdf"):
                        open_in_os(Path(res["exported_pdf"]))
                    self._send_json(res)
                    return
                if self.path == "/api/save-company":
                    saved = save_company(body)
                    self._send_json({"saved": saved, "companies": list_companies()})
                    return
                self._send_json({"error": "Unknown endpoint"}, status=404)
            except Exception as exc:
                self._send_json({"error": str(exc)}, status=400)

    return ThreadingHTTPServer(("127.0.0.1", 0), Handler)


def launch_gui(inputs_root: Optional[Path] = None, browser_only: bool = False) -> None:
    state = UiState(inputs_root=inputs_root)
    server = create_http_server(state)
    port = server.server_address[1]
    url = f"http://127.0.0.1:{port}/"
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()

    if not browser_only:
        try:
            import webview  # type: ignore
            win = webview.create_window(
                "RCZX2025 离线申报智能助手（测试版）",
                url=url,
                width=1220,
                height=800,
                min_size=(940, 620),
            )
            state.webview_window = win
            webview.start()
            server.shutdown()
            return
        except Exception as exc:
            print(f"[提示] 原生窗口加载回退至本地浏览器 ({exc})：{url}")

    print(f"已在本地回环启动可视化界面：{url} （按 Ctrl+C 退出）")
    webbrowser.open(url)
    try:
        t.join()
    except KeyboardInterrupt:
        server.shutdown()
