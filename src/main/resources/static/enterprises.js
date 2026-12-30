(function (root, factory) {
    if (typeof module === "object" && module.exports) {
        module.exports = factory();
    } else {
        root.EnterpriseView = factory();
    }
})(typeof self !== "undefined" ? self : this, function () {
    "use strict";

    const DEFAULT_PROVINCE = "江苏省";
    const STATUS_OPTIONS = [
        { value: "ACTIVE", label: "正常配合" },
        { value: "LIMITED", label: "有限配合" },
        { value: "NON_COOPERATIVE", label: "不配合" },
        { value: "UNKNOWN", label: "待确认" }
    ];

    function esc(str) {
        return String(str == null ? "" : str)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;")
            .replace(/'/g, "&#39;");
    }

    function buildQueryParams(filters, extra) {
        const qs = new URLSearchParams();
        if (filters.province) qs.set("province", filters.province);
        if (filters.city) qs.set("city", filters.city);
        if (filters.district) qs.set("district", filters.district);
        if (filters.tag) qs.set("tag", filters.tag);
        if (filters.term) qs.set("term", filters.term);
        if (filters.q && filters.q.trim()) qs.set("q", filters.q.trim());
        if (filters.hideNonCooperative) qs.set("hideNonCooperative", "true");
        if (extra) {
            Object.keys(extra).forEach((k) => {
                const v = extra[k];
                if (v == null || v === "") return;
                if (Array.isArray(v)) {
                    v.forEach((item) => qs.append(k, String(item)));
                } else {
                    qs.set(k, String(v));
                }
            });
        }
        return qs;
    }

    function buildExportUrl(basePath, filters, selectedIds) {
        const prefix = basePath || "";
        const ids = Array.isArray(selectedIds) ? selectedIds : [];
        const qs = ids.length > 0
            ? buildQueryParams({}, { ids })
            : buildQueryParams(filters);
        const queryStr = qs.toString();
        return `${prefix}/api/enterprises/export.xlsx${queryStr ? "?" + queryStr : ""}`;
    }

    function createController(deps) {
        const apiFn = deps.api;
        const notify = deps.notify || function () {};
        const confirmFn = deps.confirm || function (msg) {
            return typeof window !== "undefined" ? window.confirm(msg) : true;
        };
        const basePath = deps.basePath || "";
        const getContainer = deps.getContainer;

        const state = {
            province: DEFAULT_PROVINCE,
            city: "",
            district: "",
            tag: "",
            term: "",
            q: "",
            hideNonCooperative: false,
            page: 1,
            size: 20,
            items: [],
            total: 0,
            allTotal: 0,
            filterOptions: { provinces: [DEFAULT_PROVINCE], cities: [], districts: [], tags: [] },
            selectedIds: new Set(),
            loading: false,
            loadSeq: 0,
            modal: null // null | { kind: 'edit', draft, generating } | { kind: 'batchTag', mode, tags } | { kind: 'import', updateExisting, uploading }
        };

        function reset() {
            state.province = DEFAULT_PROVINCE;
            state.city = "";
            state.district = "";
            state.tag = "";
            state.term = "";
            state.q = "";
            state.hideNonCooperative = false;
            state.page = 1;
            state.items = [];
            state.total = 0;
            state.allTotal = 0;
            state.selectedIds.clear();
            state.modal = null;
            state.loadSeq += 1;
            const container = getContainer && getContainer();
            if (container) container.innerHTML = "";
        }

        async function loadList() {
            const seq = ++state.loadSeq;
            state.loading = true;
            render();
            try {
                const qs = buildQueryParams(state, { page: state.page, size: state.size });
                const res = await apiFn(`/api/enterprises?${qs.toString()}`);
                if (seq !== state.loadSeq) return;
                state.items = Array.isArray(res && res.items) ? res.items : [];
                state.total = Number((res && res.total) || 0);
                state.allTotal = Number((res && res.allTotal) || 0);
                state.page = Number((res && res.page) || 1);
                state.filterOptions = (res && res.filterOptions) || { provinces: [], cities: [], districts: [], tags: [] };
                if (state.city && !state.filterOptions.cities.includes(state.city)) {
                    state.city = "";
                    state.district = "";
                }
                if (state.district && !state.filterOptions.districts.includes(state.district)) {
                    state.district = "";
                }
            } catch (err) {
                if (seq !== state.loadSeq) return;
                notify((err && err.message) || "加载企业列表失败", "error");
            } finally {
                if (seq === state.loadSeq) {
                    state.loading = false;
                    render();
                }
            }
        }

        async function init() {
            await loadList();
        }

        function openEditModal(item) {
            const isNew = !item;
            state.modal = {
                kind: "edit",
                isNew,
                saving: false,
                generating: false,
                draft: isNew ? {
                    id: null,
                    name: "",
                    province: state.province || DEFAULT_PROVINCE,
                    city: state.city || "",
                    district: state.district || "",
                    zone: "",
                    tags: [],
                    wordCloud: [],
                    rdSummary: "",
                    profile: "",
                    cooperationStatus: "ACTIVE",
                    remark: ""
                } : {
                    id: item.id,
                    name: item.name || "",
                    province: item.province || "",
                    city: item.city || "",
                    district: item.district || "",
                    zone: item.zone || "",
                    tags: Array.isArray(item.tags) ? [...item.tags] : [],
                    wordCloud: Array.isArray(item.wordCloud) ? item.wordCloud.map((w) => ({
                        term: w.term,
                        category: w.category || "RD",
                        weight: Number(w.weight || 4)
                    })) : [],
                    rdSummary: item.rdSummary || "",
                    profile: item.profile || "",
                    cooperationStatus: item.cooperationStatus || "ACTIVE",
                    remark: item.remark || ""
                }
            };
            render();
        }

        function openBatchTagModal() {
            if (state.selectedIds.size === 0) return;
            state.modal = {
                kind: "batchTag",
                mode: "ADD",
                tagsText: "",
                saving: false
            };
            render();
        }

        function openImportModal() {
            state.modal = {
                kind: "import",
                updateExisting: false,
                uploading: false,
                result: null
            };
            render();
        }

        function closeModal() {
            state.modal = null;
            render();
        }

        function syncEditFormFromDom(container) {
            if (!state.modal || state.modal.kind !== "edit") return;
            const d = state.modal.draft;
            const val = (sel) => {
                const el = container.querySelector(sel);
                return el ? el.value : null;
            };
            const name = val('[data-ent-field="name"]');
            if (name != null) d.name = name;
            const pv = val('[data-ent-field="province"]');
            if (pv != null) d.province = pv;
            const ct = val('[data-ent-field="city"]');
            if (ct != null) d.city = ct;
            const dt = val('[data-ent-field="district"]');
            if (dt != null) d.district = dt;
            const zn = val('[data-ent-field="zone"]');
            if (zn != null) d.zone = zn;
            const st = val('[data-ent-field="cooperationStatus"]');
            if (st != null) d.cooperationStatus = st;
            const rd = val('[data-ent-field="rdSummary"]');
            if (rd != null) d.rdSummary = rd;
            const rm = val('[data-ent-field="remark"]');
            if (rm != null) d.remark = rm;
            const pf = val('[data-ent-field="profile"]');
            if (pf != null) d.profile = pf;
        }

        async function saveEditModal(container) {
            if (!state.modal || state.modal.kind !== "edit" || state.modal.saving) return;
            syncEditFormFromDom(container);
            const d = state.modal.draft;
            if (!d.name || !d.name.trim()) {
                notify("请填写企业名称", "error");
                return;
            }
            state.modal.saving = true;
            render();
            try {
                const payload = {
                    name: d.name.trim(),
                    province: d.province.trim(),
                    city: d.city.trim(),
                    district: d.district.trim(),
                    zone: d.zone.trim(),
                    tags: d.tags,
                    wordCloud: d.wordCloud,
                    rdSummary: d.rdSummary.trim(),
                    profile: d.profile.trim(),
                    cooperationStatus: d.cooperationStatus,
                    remark: d.remark.trim()
                };
                if (state.modal.isNew) {
                    await apiFn("/api/enterprises", {
                        method: "POST",
                        body: JSON.stringify(payload)
                    });
                    notify(`已新增企业「${payload.name}」`, "success");
                } else {
                    await apiFn(`/api/enterprises/${d.id}`, {
                        method: "PUT",
                        body: JSON.stringify(payload)
                    });
                    notify(`已保存「${payload.name}」`, "success");
                }
                state.modal = null;
                await loadList();
            } catch (err) {
                if (state.modal) state.modal.saving = false;
                notify((err && err.message) || "保存企业失败", "error");
                render();
            }
        }

        async function deleteCurrentEnterprise() {
            if (!state.modal || state.modal.kind !== "edit" || state.modal.isNew) return;
            const d = state.modal.draft;
            if (!confirmFn(`确认删除企业「${d.name}」？删除后不可恢复。`)) return;
            try {
                await apiFn(`/api/enterprises/${d.id}`, { method: "DELETE" });
                state.selectedIds.delete(d.id);
                state.modal = null;
                notify(`已删除企业「${d.name}」`, "success");
                await loadList();
            } catch (err) {
                notify((err && err.message) || "删除失败", "error");
            }
        }

        async function generateWordCloudInModal(container) {
            if (!state.modal || state.modal.kind !== "edit" || state.modal.generating) return;
            syncEditFormFromDom(container);
            const d = state.modal.draft;
            state.modal.generating = true;
            render();
            try {
                const endpoint = d.id != null
                    ? `/api/enterprises/${d.id}/generate-word-cloud`
                    : "/api/enterprises/generate-word-cloud";
                const res = await apiFn(endpoint, {
                    method: "POST",
                    body: JSON.stringify({
                        name: d.name,
                        rdSummary: d.rdSummary,
                        profile: d.profile,
                        remark: d.remark
                    })
                });
                if (state.modal && state.modal.kind === "edit") {
                    state.modal.draft.wordCloud = Array.isArray(res && res.wordCloud) ? res.wordCloud : [];
                    state.modal.generating = false;
                    notify(
                        res && res.usedLlm
                            ? "已通过 AI 重新生成词云预览，请核对后点击保存"
                            : "已通过规则引擎重新提炼词云预览，请核对后点击保存",
                        "success"
                    );
                    render();
                }
            } catch (err) {
                if (state.modal) state.modal.generating = false;
                notify((err && err.message) || "生成词云失败", "error");
                render();
            }
        }

        async function submitBatchTags(container) {
            if (!state.modal || state.modal.kind !== "batchTag" || state.modal.saving) return;
            const modeEl = container.querySelector('[data-ent-batch="mode"]');
            const inputEl = container.querySelector('[data-ent-batch="tags"]');
            const mode = (modeEl && modeEl.value) || state.modal.mode || "ADD";
            const rawText = (inputEl && inputEl.value) || "";
            const tags = rawText.split(/[,，、;\s]+/).map((s) => s.trim()).filter(Boolean);
            if (mode !== "REPLACE" && tags.length === 0) {
                notify("请输入至少一个标签", "error");
                return;
            }
            state.modal.saving = true;
            state.modal.mode = mode;
            state.modal.tagsText = rawText;
            render();
            try {
                const res = await apiFn("/api/enterprises/batch-tags", {
                    method: "POST",
                    body: JSON.stringify({
                        ids: Array.from(state.selectedIds),
                        mode,
                        tags
                    })
                });
                state.modal = null;
                state.selectedIds.clear();
                notify(`已更新 ${(res && res.updatedCount) || 0} 家企业的标签`, "success");
                await loadList();
            } catch (err) {
                if (state.modal) state.modal.saving = false;
                notify((err && err.message) || "批量打标失败", "error");
                render();
            }
        }

        async function submitImportExcel(container) {
            if (!state.modal || state.modal.kind !== "import" || state.modal.uploading) return;
            const fileInput = container.querySelector('[data-ent-import="file"]');
            const updateEl = container.querySelector('[data-ent-import="update"]');
            const file = fileInput && fileInput.files && fileInput.files[0];
            if (!file) {
                notify("请先选择要导入的 Excel 文件（.xlsx）", "error");
                return;
            }
            const updateExisting = !!(updateEl && updateEl.checked);
            state.modal.updateExisting = updateExisting;
            state.modal.uploading = true;
            render();
            try {
                const formData = new FormData();
                formData.append("file", file);
                formData.append("updateExisting", String(updateExisting));
                const url = `${basePath}/api/enterprises/import`;
                const response = await fetch(url, {
                    method: "POST",
                    body: formData,
                    credentials: "same-origin"
                });
                const payload = await response.json().catch(() => ({}));
                if (!response.ok) {
                    throw new Error(payload.message || payload.error || `导入失败 (${response.status})`);
                }
                if (state.modal && state.modal.kind === "import") {
                    state.modal.uploading = false;
                    state.modal.result = payload;
                }
                notify(`导入完成：新增 ${payload.insertedCount || 0} 家，更新 ${payload.updatedCount || 0} 家，跳过 ${payload.skippedCount || 0} 家`, "success");
                await loadList();
            } catch (err) {
                if (state.modal) state.modal.uploading = false;
                notify((err && err.message) || "Excel 导入失败", "error");
                render();
            }
        }

        function triggerExport() {
            const url = buildExportUrl(basePath, state, Array.from(state.selectedIds));
            if (typeof window !== "undefined") {
                window.location.href = url;
            }
        }

        function renderOptions(list, selected, allLabel) {
            const seen = new Set();
            const opts = [`<option value="">${esc(allLabel)}</option>`];
            (list || []).forEach((v) => {
                if (!v || seen.has(v)) return;
                seen.add(v);
                opts.push(`<option value="${esc(v)}"${v === selected ? " selected" : ""}>${esc(v)}</option>`);
            });
            if (selected && !seen.has(selected)) {
                opts.push(`<option value="${esc(selected)}" selected>${esc(selected)}</option>`);
            }
            return opts.join("");
        }

        function renderTagOptions(tags, selected) {
            const opts = [`<option value="">全部标签</option>`];
            (tags || []).forEach((item) => {
                const name = item && item.tag ? item.tag : "";
                if (!name) return;
                const count = item.count != null ? ` (${item.count})` : "";
                opts.push(`<option value="${esc(name)}"${name === selected ? " selected" : ""}>${esc(name)}${esc(count)}</option>`);
            });
            return opts.join("");
        }

        function renderTableRows() {
            if (state.loading && state.items.length === 0) {
                return `<tr><td colspan="7" class="ent-empty">正在加载企业数据…</td></tr>`;
            }
            if (state.items.length === 0) {
                return `<tr><td colspan="7" class="ent-empty">当前筛选条件下暂无企业</td></tr>`;
            }
            return state.items.map((item) => {
                const checked = state.selectedIds.has(item.id) ? " checked" : "";
                const nonCoopClass = item.cooperationStatus === "NON_COOPERATIVE" ? " ent-row-noncoop" : "";
                const statusBadge = item.cooperationStatus && item.cooperationStatus !== "ACTIVE"
                    ? `<span class="ent-status-badge ent-status-${esc(item.cooperationStatus)}">${esc(item.cooperationStatusLabel || item.cooperationStatus)}</span>`
                    : "";
                const locParts = [item.province, item.city, item.district].filter(Boolean).join(" / ");
                const tagsHtml = Array.isArray(item.tags) && item.tags.length > 0
                    ? item.tags.map((t) => `<span class="ent-tag-pill" data-ent-click-tag="${esc(t)}">${esc(t)}</span>`).join("")
                    : `<span class="ent-meta">—</span>`;
                const wc = Array.isArray(item.wordCloud) ? item.wordCloud : [];
                const wcHtml = wc.length > 0
                    ? wc.slice(0, 7).map((w) => `<span class="ent-wc-item ent-wc-${esc(w.category || "RD")}" data-ent-click-term="${esc(w.term)}" title="点击按「${esc(w.term)}」筛选">${esc(w.term)}</span>`).join("")
                        + (wc.length > 7 ? `<span class="ent-meta">+${wc.length - 7}</span>` : "")
                    : `<span class="ent-meta">—</span>`;
                return `<tr class="${nonCoopClass}">
                    <td class="ent-col-chk"><input type="checkbox" data-ent-select="${item.id}"${checked}></td>
                    <td class="ent-col-name">
                        <div class="ent-name-main">${esc(item.name)}</div>
                        ${statusBadge ? `<div class="ent-name-sub">${statusBadge}</div>` : ""}
                    </td>
                    <td class="ent-col-region">
                        <div class="ent-loc-main">${esc(locParts || "—")}</div>
                        ${item.zone ? `<div class="ent-loc-sub">${esc(item.zone)}</div>` : ""}
                    </td>
                    <td class="ent-col-tags">${tagsHtml}</td>
                    <td class="ent-col-wc"><div class="ent-wc-list">${wcHtml}</div></td>
                    <td class="ent-col-remark"><div class="ent-remark-cell" title="${esc(item.remark)}">${esc(item.remark || "—")}</div></td>
                    <td class="ent-col-actions"><button type="button" class="button" data-ent-edit="${item.id}">详情</button></td>
                </tr>`;
            }).join("");
        }

        function renderModal() {
            if (!state.modal) return "";
            if (state.modal.kind === "edit") {
                const d = state.modal.draft;
                const existingTags = (state.filterOptions.tags || []).map((t) => t.tag).filter((t) => !d.tags.includes(t)).slice(0, 12);
                const statusOpts = STATUS_OPTIONS.map((opt) =>
                    `<option value="${opt.value}"${opt.value === d.cooperationStatus ? " selected" : ""}>${esc(opt.label)}</option>`
                ).join("");
                const tagChips = d.tags.length > 0
                    ? d.tags.map((t, idx) => `<span class="ent-chip-removable">${esc(t)}<button type="button" data-ent-rm-tag="${idx}" aria-label="移除标签">×</button></span>`).join("")
                    : `<span class="ent-meta">暂未打标</span>`;
                const wcChips = d.wordCloud.length > 0
                    ? d.wordCloud.map((w, idx) =>
                        `<span class="ent-chip-removable ent-chip-${esc(w.category || "RD")}">${esc(w.category === "HIGHLIGHT" ? "突出" : "研发")}·${esc(w.term)} (${w.weight || 4})<button type="button" data-ent-rm-wc="${idx}" aria-label="移除词条">×</button></span>`
                    ).join("")
                    : `<span class="ent-meta">暂无词云词条</span>`;
                return `<div class="ent-modal-backdrop" data-ent-backdrop="1">
                    <div class="ent-modal" role="dialog" aria-modal="true" aria-label="${state.modal.isNew ? "新增企业" : "编辑企业"}">
                        <div class="ent-modal-head">
                            <h3>${state.modal.isNew ? "新增企业" : "企业详情与编辑"}</h3>
                            <button type="button" class="button" data-ent-close-modal="1">关闭</button>
                        </div>
                        <div class="ent-modal-body">
                            <div class="ent-form-row-2">
                                <label class="ent-form-field">企业名称 *<input type="text" data-ent-field="name" value="${esc(d.name)}" placeholder="输入企业全称"></label>
                                <label class="ent-form-field">配合状态<select data-ent-field="cooperationStatus">${statusOpts}</select></label>
                            </div>
                            <div class="ent-form-row-4">
                                <label class="ent-form-field">省<input type="text" data-ent-field="province" value="${esc(d.province)}" placeholder="江苏省"></label>
                                <label class="ent-form-field">市<input type="text" data-ent-field="city" value="${esc(d.city)}" placeholder="苏州市"></label>
                                <label class="ent-form-field">区/县<input type="text" data-ent-field="district" value="${esc(d.district)}" placeholder="常熟市"></label>
                                <label class="ent-form-field">板块/区镇<input type="text" data-ent-field="zone" value="${esc(d.zone)}" placeholder="经开区"></label>
                            </div>

                            <div class="ent-section-box">
                                <div class="ent-section-head"><span>标签（由你定义，用于顶部筛选与匹配分组）</span></div>
                                <div class="ent-chip-editor">${tagChips}</div>
                                <div class="ent-inline-add">
                                    <input type="text" data-ent-add-tag-input="1" placeholder="输入新标签，如：愿意配合">
                                    <button type="button" class="button" data-ent-add-tag-btn="1">添加标签</button>
                                </div>
                                ${existingTags.length > 0 ? `<div class="ent-quick-tags"><span>快速复用：</span>${existingTags.map((t) => `<button type="button" class="ent-quick-tag-btn" data-ent-quick-tag="${esc(t)}">+ ${esc(t)}</button>`).join("")}</div>` : ""}
                            </div>

                            <div class="ent-section-box">
                                <div class="ent-section-head">
                                    <span>企业词云（研发方向 + 突出点）</span>
                                    <button type="button" class="button secondary" data-ent-gen-wc="1"${state.modal.generating ? " disabled" : ""}>${state.modal.generating ? "生成中…" : "AI 重新生成词云"}</button>
                                </div>
                                <div class="ent-chip-editor">${wcChips}</div>
                                <div class="ent-inline-add">
                                    <select data-ent-add-wc-cat="1">
                                        <option value="RD">研发方向</option>
                                        <option value="HIGHLIGHT">企业突出点</option>
                                    </select>
                                    <input type="text" data-ent-add-wc-term="1" placeholder="输入词条，如：光刻胶 / 科创板上市">
                                    <select data-ent-add-wc-weight="1">
                                        <option value="5">权重 5</option>
                                        <option value="4" selected>权重 4</option>
                                        <option value="3">权重 3</option>
                                        <option value="2">权重 2</option>
                                        <option value="1">权重 1</option>
                                    </select>
                                    <button type="button" class="button" data-ent-add-wc-btn="1">添加词条</button>
                                </div>
                            </div>

                            <label class="ent-form-field">备注<textarea data-ent-field="remark" placeholder="配合度细节、盖章政策、历史匹配人数、联系人等">${esc(d.remark)}</textarea></label>
                            <label class="ent-form-field">研发/产业方向摘要<input type="text" data-ent-field="rdSummary" value="${esc(d.rdSummary)}" placeholder="一句话研发或细分产业方向"></label>
                            <label class="ent-form-field">企业简介原文<textarea data-ent-field="profile" style="min-height:104px;" placeholder="企业简介原文，用于详情参考与 AI 生成词云">${esc(d.profile)}</textarea></label>
                        </div>
                        <div class="ent-modal-foot">
                            ${!state.modal.isNew ? `<button type="button" class="button danger" data-ent-delete="1">删除企业</button>` : `<span></span>`}
                            <div class="ent-modal-foot-right">
                                <button type="button" class="button" data-ent-close-modal="1">取消</button>
                                <button type="button" class="button primary" data-ent-save="1"${state.modal.saving ? " disabled" : ""}>${state.modal.saving ? "保存中…" : "保存"}</button>
                            </div>
                        </div>
                    </div>
                </div>`;
            }

            if (state.modal.kind === "batchTag") {
                const existingTags = (state.filterOptions.tags || []).map((t) => t.tag).slice(0, 12);
                return `<div class="ent-modal-backdrop" data-ent-backdrop="1">
                    <div class="ent-modal ent-modal-sm" role="dialog" aria-modal="true" aria-label="批量打标">
                        <div class="ent-modal-head">
                            <h3>批量打标（已选 ${state.selectedIds.size} 家）</h3>
                            <button type="button" class="button" data-ent-close-modal="1">关闭</button>
                        </div>
                        <div class="ent-modal-body">
                            <label class="ent-form-field">操作方式
                                <select data-ent-batch="mode">
                                    <option value="ADD"${state.modal.mode === "ADD" ? " selected" : ""}>追加标签（保留原有标签）</option>
                                    <option value="REPLACE"${state.modal.mode === "REPLACE" ? " selected" : ""}>覆盖标签（替换为下方标签）</option>
                                    <option value="REMOVE"${state.modal.mode === "REMOVE" ? " selected" : ""}>移除标签（从已选企业删除下方标签）</option>
                                </select>
                            </label>
                            <label class="ent-form-field">标签名称（多个用逗号或顿号分隔）
                                <input type="text" data-ent-batch="tags" value="${esc(state.modal.tagsText || "")}" placeholder="例如：愿意配合、重点半导体">
                            </label>
                            ${existingTags.length > 0 ? `<div class="ent-quick-tags"><span>已有标签：</span>${existingTags.map((t) => `<button type="button" class="ent-quick-tag-btn" data-ent-batch-pick="${esc(t)}">${esc(t)}</button>`).join("")}</div>` : ""}
                        </div>
                        <div class="ent-modal-foot">
                            <span></span>
                            <div class="ent-modal-foot-right">
                                <button type="button" class="button" data-ent-close-modal="1">取消</button>
                                <button type="button" class="button primary" data-ent-batch-submit="1"${state.modal.saving ? " disabled" : ""}>${state.modal.saving ? "提交中…" : "确认应用"}</button>
                            </div>
                        </div>
                    </div>
                </div>`;
            }

            if (state.modal.kind === "import") {
                const res = state.modal.result;
                const resultHtml = res ? `<div class="ent-section-box">
                    <div>解析共 <strong>${res.totalRows}</strong> 行：新增 <strong>${res.insertedCount}</strong> 家，更新 <strong>${res.updatedCount}</strong> 家，跳过 <strong>${res.skippedCount}</strong> 家。</div>
                    ${Array.isArray(res.errors) && res.errors.length > 0 ? `<div style="color:var(--error,#e11d48);font-size:12px;">${res.errors.map(esc).join("<br>")}</div>` : ""}
                </div>` : "";
                return `<div class="ent-modal-backdrop" data-ent-backdrop="1">
                    <div class="ent-modal ent-modal-sm" role="dialog" aria-modal="true" aria-label="导入 Excel">
                        <div class="ent-modal-head">
                            <h3>Excel 批量导入企业</h3>
                            <button type="button" class="button" data-ent-close-modal="1">关闭</button>
                        </div>
                        <div class="ent-modal-body">
                            <div class="ent-meta">请上传 .xlsx 文件（包含「企业名称」列，可选省/市/区/标签/词云/备注/简介；未填词云的新企业将自动提取初稿词云）。</div>
                            <div><a class="button secondary" href="${esc(basePath)}/api/enterprises/import-template.xlsx">下载标准导入模板 (.xlsx)</a></div>
                            <label class="ent-form-field">选择 Excel 文件<input type="file" accept=".xlsx,.xls" data-ent-import="file"></label>
                            <label class="ent-checkbox-inline"><input type="checkbox" data-ent-import="update"${state.modal.updateExisting ? " checked" : ""}><span>遇到同名企业时覆盖更新（默认跳过已有企业）</span></label>
                            ${resultHtml}
                        </div>
                        <div class="ent-modal-foot">
                            <span></span>
                            <div class="ent-modal-foot-right">
                                <button type="button" class="button" data-ent-close-modal="1">关闭</button>
                                <button type="button" class="button primary" data-ent-import-submit="1"${state.modal.uploading ? " disabled" : ""}>${state.modal.uploading ? "导入中…" : "开始导入"}</button>
                            </div>
                        </div>
                    </div>
                </div>`;
            }

            return "";
        }

        function render() {
            const container = getContainer && getContainer();
            if (!container) return;

            const maxPage = Math.max(1, Math.ceil(state.total / state.size));
            const allOnPageChecked = state.items.length > 0 && state.items.every((x) => state.selectedIds.has(x.id));
            const exportLabel = state.selectedIds.size > 0
                ? `导出已选 (${state.selectedIds.size})`
                : "导出 Excel";

            container.innerHTML = `
                <div class="ent-toolbar">
                    <div class="ent-toolbar-filters">
                        <label class="ent-field">省
                            <select data-ent-filter="province">${renderOptions(state.filterOptions.provinces, state.province, "全部省")}</select>
                        </label>
                        <label class="ent-field">市
                            <select data-ent-filter="city">${renderOptions(state.filterOptions.cities, state.city, "全部市")}</select>
                        </label>
                        <label class="ent-field">区
                            <select data-ent-filter="district">${renderOptions(state.filterOptions.districts, state.district, "全部区/县")}</select>
                        </label>
                        <label class="ent-field">标签
                            <select data-ent-filter="tag">${renderTagOptions(state.filterOptions.tags, state.tag)}</select>
                        </label>
                        <label class="ent-field">
                            <input type="search" class="ent-search-input" data-ent-filter="q" value="${esc(state.q)}" placeholder="搜索企业名 / 词云 / 备注…">
                        </label>
                        <label class="ent-checkbox-inline">
                            <input type="checkbox" data-ent-filter="hideNonCooperative"${state.hideNonCooperative ? " checked" : ""}>
                            <span>隐藏不配合</span>
                        </label>
                        <button type="button" class="button" data-ent-action="search">查询</button>
                        <button type="button" class="button" data-ent-action="reset">重置</button>
                    </div>
                    <div class="ent-toolbar-actions">
                        <button type="button" class="button" data-ent-action="batch-tag"${state.selectedIds.size === 0 ? " disabled" : ""}>${state.selectedIds.size > 0 ? `批量打标 (${state.selectedIds.size})` : "批量打标"}</button>
                        <button type="button" class="button" data-ent-action="import">导入 Excel</button>
                        <button type="button" class="button secondary" data-ent-action="export">${exportLabel}</button>
                        <button type="button" class="button primary" data-ent-action="add">+ 新增企业</button>
                    </div>
                </div>

                <section class="ent-panel">
                    <div class="ent-panel-head">
                        <div class="ent-panel-title">
                            <span>企业列表</span>
                            <span class="ent-meta">筛选命中 ${state.total} 家 / 总计 ${state.allTotal} 家${state.selectedIds.size > 0 ? ` · 已选 ${state.selectedIds.size} 家` : ""}</span>
                            ${state.term ? `<button type="button" class="ent-active-term" data-ent-action="clear-term">词云：${esc(state.term)} ×</button>` : ""}
                        </div>
                        <div class="ent-legend">
                            <span>词云图例：</span>
                            <span class="ent-wc-item ent-wc-RD">研发方向</span>
                            <span class="ent-wc-item ent-wc-HIGHLIGHT">企业突出点</span>
                        </div>
                    </div>

                    <div class="ent-table-wrap">
                        <table class="ent-table">
                            <thead>
                                <tr>
                                    <th class="ent-col-chk"><input type="checkbox" data-ent-select-all="1"${allOnPageChecked ? " checked" : ""}></th>
                                    <th class="ent-col-name">企业名称</th>
                                    <th class="ent-col-region">省 / 市 / 区</th>
                                    <th class="ent-col-tags">标签</th>
                                    <th class="ent-col-wc">企业词云（研发方向 + 突出点）</th>
                                    <th class="ent-col-remark">备注</th>
                                    <th class="ent-col-actions">操作</th>
                                </tr>
                            </thead>
                            <tbody>${renderTableRows()}</tbody>
                        </table>
                    </div>

                    <div class="ent-footer">
                        <span>第 ${state.page} / ${maxPage} 页（每页 ${state.size} 条，共 ${state.total} 条）</span>
                        <div class="ent-pager">
                            <button type="button" class="button" data-ent-page="prev"${state.page <= 1 ? " disabled" : ""}>上一页</button>
                            <button type="button" class="button" data-ent-page="next"${state.page >= maxPage ? " disabled" : ""}>下一页</button>
                        </div>
                    </div>
                </section>
                ${renderModal()}
            `;

            bindDomEvents(container);
        }

        function bindDomEvents(container) {
            if (typeof container.querySelector !== "function") return;
            const on = (sel, evt, fn) => {
                const el = container.querySelector(sel);
                if (el) el.addEventListener(evt, fn);
            };
            const onAll = (sel, evt, fn) => {
                (container.querySelectorAll(sel) || []).forEach((el) => el.addEventListener(evt, fn));
            };

            on('[data-ent-filter="province"]', "change", (e) => {
                state.province = e.target.value;
                state.city = "";
                state.district = "";
                state.page = 1;
                loadList();
            });
            on('[data-ent-filter="city"]', "change", (e) => {
                state.city = e.target.value;
                state.district = "";
                state.page = 1;
                loadList();
            });
            on('[data-ent-filter="district"]', "change", (e) => {
                state.district = e.target.value;
                state.page = 1;
                loadList();
            });
            on('[data-ent-filter="tag"]', "change", (e) => {
                state.tag = e.target.value;
                state.page = 1;
                loadList();
            });
            on('[data-ent-filter="hideNonCooperative"]', "change", (e) => {
                state.hideNonCooperative = e.target.checked;
                state.page = 1;
                loadList();
            });
            on('[data-ent-filter="q"]', "keydown", (e) => {
                if (e.key === "Enter") {
                    state.q = e.target.value;
                    state.page = 1;
                    loadList();
                }
            });
            on('[data-ent-action="search"]', "click", () => {
                const qEl = container.querySelector('[data-ent-filter="q"]');
                if (qEl) state.q = qEl.value;
                state.page = 1;
                loadList();
            });
            on('[data-ent-action="reset"]', "click", () => {
                state.province = DEFAULT_PROVINCE;
                state.city = "";
                state.district = "";
                state.tag = "";
                state.term = "";
                state.q = "";
                state.hideNonCooperative = false;
                state.page = 1;
                state.selectedIds.clear();
                loadList();
            });
            on('[data-ent-action="clear-term"]', "click", () => {
                state.term = "";
                state.page = 1;
                loadList();
            });
            on('[data-ent-action="batch-tag"]', "click", openBatchTagModal);
            on('[data-ent-action="import"]', "click", openImportModal);
            on('[data-ent-action="export"]', "click", triggerExport);
            on('[data-ent-action="add"]', "click", () => openEditModal(null));

            on('[data-ent-select-all="1"]', "change", (e) => {
                state.items.forEach((item) => {
                    if (e.target.checked) state.selectedIds.add(item.id);
                    else state.selectedIds.delete(item.id);
                });
                render();
            });
            onAll("[data-ent-select]", "change", (e) => {
                const id = Number(e.target.getAttribute("data-ent-select"));
                if (e.target.checked) state.selectedIds.add(id);
                else state.selectedIds.delete(id);
                render();
            });
            onAll("[data-ent-click-tag]", "click", (e) => {
                state.tag = e.target.getAttribute("data-ent-click-tag") || "";
                state.page = 1;
                loadList();
            });
            onAll("[data-ent-click-term]", "click", (e) => {
                const t = e.target.getAttribute("data-ent-click-term") || "";
                state.term = state.term === t ? "" : t;
                state.page = 1;
                loadList();
            });
            onAll("[data-ent-edit]", "click", (e) => {
                const id = Number(e.target.getAttribute("data-ent-edit"));
                const item = state.items.find((x) => x.id === id);
                if (item) openEditModal(item);
            });
            on('[data-ent-page="prev"]', "click", () => {
                if (state.page > 1) {
                    state.page -= 1;
                    loadList();
                }
            });
            on('[data-ent-page="next"]', "click", () => {
                const maxPage = Math.max(1, Math.ceil(state.total / state.size));
                if (state.page < maxPage) {
                    state.page += 1;
                    loadList();
                }
            });

            // Modal bindings
            on('[data-ent-backdrop="1"]', "click", (e) => {
                if (e.target.getAttribute("data-ent-backdrop") === "1") closeModal();
            });
            onAll('[data-ent-close-modal="1"]', "click", closeModal);
            on('[data-ent-save="1"]', "click", () => saveEditModal(container));
            on('[data-ent-delete="1"]', "click", deleteCurrentEnterprise);
            on('[data-ent-gen-wc="1"]', "click", () => generateWordCloudInModal(container));

            const addTagAction = () => {
                if (!state.modal || state.modal.kind !== "edit") return;
                syncEditFormFromDom(container);
                const inp = container.querySelector('[data-ent-add-tag-input="1"]');
                const val = inp ? inp.value.trim() : "";
                if (!val) return;
                val.split(/[,，、]+/).map((s) => s.trim()).filter(Boolean).forEach((t) => {
                    if (!state.modal.draft.tags.includes(t)) state.modal.draft.tags.push(t);
                });
                render();
            };
            on('[data-ent-add-tag-btn="1"]', "click", addTagAction);
            on('[data-ent-add-tag-input="1"]', "keydown", (e) => {
                if (e.key === "Enter") {
                    e.preventDefault();
                    addTagAction();
                }
            });
            onAll("[data-ent-quick-tag]", "click", (e) => {
                if (!state.modal || state.modal.kind !== "edit") return;
                syncEditFormFromDom(container);
                const t = e.target.getAttribute("data-ent-quick-tag");
                if (t && !state.modal.draft.tags.includes(t)) {
                    state.modal.draft.tags.push(t);
                    render();
                }
            });
            onAll("[data-ent-rm-tag]", "click", (e) => {
                if (!state.modal || state.modal.kind !== "edit") return;
                syncEditFormFromDom(container);
                const idx = Number(e.target.getAttribute("data-ent-rm-tag"));
                state.modal.draft.tags.splice(idx, 1);
                render();
            });

            const addWcAction = () => {
                if (!state.modal || state.modal.kind !== "edit") return;
                syncEditFormFromDom(container);
                const cat = (container.querySelector('[data-ent-add-wc-cat="1"]') || {}).value || "RD";
                const term = ((container.querySelector('[data-ent-add-wc-term="1"]') || {}).value || "").trim();
                const weight = Number((container.querySelector('[data-ent-add-wc-weight="1"]') || {}).value || 4);
                if (!term) return;
                const exists = state.modal.draft.wordCloud.some(
                    (w) => w.category === cat && w.term.toLowerCase() === term.toLowerCase()
                );
                if (!exists) {
                    state.modal.draft.wordCloud.push({ term, category: cat, weight });
                }
                render();
            };
            on('[data-ent-add-wc-btn="1"]', "click", addWcAction);
            on('[data-ent-add-wc-term="1"]', "keydown", (e) => {
                if (e.key === "Enter") {
                    e.preventDefault();
                    addWcAction();
                }
            });
            onAll("[data-ent-rm-wc]", "click", (e) => {
                if (!state.modal || state.modal.kind !== "edit") return;
                syncEditFormFromDom(container);
                const idx = Number(e.target.getAttribute("data-ent-rm-wc"));
                state.modal.draft.wordCloud.splice(idx, 1);
                render();
            });

            onAll("[data-ent-batch-pick]", "click", (e) => {
                const inp = container.querySelector('[data-ent-batch="tags"]');
                if (!inp) return;
                const picked = e.target.getAttribute("data-ent-batch-pick");
                const current = inp.value.split(/[,，、;\s]+/).map((s) => s.trim()).filter(Boolean);
                if (picked && !current.includes(picked)) {
                    current.push(picked);
                    inp.value = current.join("、");
                }
            });
            on('[data-ent-batch-submit="1"]', "click", () => submitBatchTags(container));
            on('[data-ent-import-submit="1"]', "click", () => submitImportExcel(container));
        }

        return {
            state,
            init,
            loadList,
            reset,
            openEditModal,
            triggerExport
        };
    }

    return {
        DEFAULT_PROVINCE,
        STATUS_OPTIONS,
        buildQueryParams,
        buildExportUrl,
        createController
    };
});
