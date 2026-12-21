"use strict";

// 子计划 08 行为测试：真实 DOM 能力足够的最小树（真正的 querySelector /
// closest / 事件冒泡 / dataset），绝不是“getElementById 恒返回元素”的空 stub。
// 覆盖 I-1..I-4 / S-1 / S-5 的跨 host 共享 store、跨专家陈旧响应、10 行窗口、
// 跨页选择、筛选保留选择、跨专家提交隔离、500 上限、请求 epoch、unmount 停轮询、
// 无 contactId 空态（app.js 宿主）。

const fs = require("fs");
const path = require("path");
const vm = require("vm");
const assert = require("assert");
const { describe, it } = require("node:test");

const ROOT = path.join(__dirname, "..", "..", "main", "resources", "static");
const componentSource = fs.readFileSync(path.join(ROOT, "expert-materials.js"), "utf-8");
const appSource = fs.readFileSync(path.join(ROOT, "app.js"), "utf-8");

// ════════════════════════════════════════════════════════════════════════
// 最小真实 DOM（test-only；覆盖组件用到的全部能力）
// ════════════════════════════════════════════════════════════════════════

class MiniEvent {
    constructor(type, opts) {
        this.type = type;
        this.target = null;
        this.bubbles = !!(opts && opts.bubbles);
        this.defaultPrevented = false;
        this.propagationStopped = false;
    }
    preventDefault() {
        this.defaultPrevented = true;
    }
    stopPropagation() {
        this.propagationStopped = true;
    }
}

/** 手动上传的 FormData stub：只记录 append 的字段名与值，供断言“一请求一文件”。 */
class MiniFormData {
    constructor() {
        this.entries = [];
    }
    append(name, value) {
        this.entries.push({ name, value });
    }
}

class MiniText {
    constructor(data) {
        this.nodeType = 3;
        this.parentNode = null;
        this.data = String(data);
    }
    get textContent() {
        return this.data;
    }
}

function parseToken(token) {
    // 支持: tag | .class | #id | [attr] | [attr=value] | tag.class | tag[attr=value]
    const tagMatch = token.match(/^[a-zA-Z][a-zA-Z0-9-]*/);
    const rest = token.slice(tagMatch ? tagMatch[0].length : 0);
    const out = { tag: tagMatch ? tagMatch[0].toLowerCase() : null, classes: [], attrs: [] };
    let i = 0;
    while (i < rest.length) {
        if (rest[i] === ".") {
            let j = i + 1;
            while (j < rest.length && /[\w-]/.test(rest[j])) j += 1;
            out.classes.push(rest.slice(i + 1, j));
            i = j;
        } else if (rest[i] === "#") {
            let j = i + 1;
            while (j < rest.length && /[\w-]/.test(rest[j])) j += 1;
            out.id = rest.slice(i + 1, j);
            i = j;
        } else if (rest[i] === "[") {
            let j = rest.indexOf("]", i);
            if (j === -1) j = rest.length;
            const raw = rest.slice(i + 1, j);
            const eq = raw.indexOf("=");
            if (eq === -1) {
                out.attrs.push({ name: raw.trim(), value: null });
            } else {
                let name = raw.slice(0, eq).trim();
                let value = raw.slice(eq + 1).trim();
                if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith("'") && value.endsWith("'"))) {
                    value = value.slice(1, -1);
                }
                out.attrs.push({ name, value });
            }
            i = j + 1;
        } else {
            i += 1;
        }
    }
    return out;
}

function parseSelector(selector) {
    return String(selector).trim().split(/\s+/)
        .filter((part) => part && part !== ">") // 子代组合符按后代处理（本组件查询无需严格子代）
        .map(parseToken);
}

function tokenMatches(el, token) {
    if (token.tag && el.tagName.toLowerCase() !== token.tag) return false;
    if (token.id && el.getAttribute("id") !== token.id) return false;
    for (const cls of token.classes) {
        if (!el.classList.contains(cls)) return false;
    }
    for (const { name, value } of token.attrs) {
        const actual = el.getAttribute(name);
        if (value === null) {
            if (actual === null) return false;
        } else if (actual !== value) {
            return false;
        }
    }
    return true;
}

function selectorMatches(el, tokens) {
    if (tokens.length === 1) return tokenMatches(el, tokens[0]);
    // 后代组合：最后一段必须命中 el，前面各段按祖先链匹配
    const target = tokens[tokens.length - 1];
    if (!tokenMatches(el, target)) return false;
    let ancestor = el.parentNode;
    for (let idx = tokens.length - 2; idx >= 0; idx -= 1) {
        while (ancestor && ancestor.nodeType === 1 && !tokenMatches(ancestor, tokens[idx])) {
            ancestor = ancestor.parentNode;
        }
        if (!ancestor || ancestor.nodeType !== 1) return false;
        ancestor = ancestor.parentNode;
    }
    return true;
}

class MiniElement {
    constructor(tagName, ownerDocument) {
        this.ownerDocument = ownerDocument;
        this.tagName = String(tagName).toUpperCase();
        this.nodeType = 1;
        this.parentNode = null;
        this.childNodes = [];
        this.attributes = new Map();
        this.listeners = new Map();
        this._classes = new Set();
        this._dataset = null;
        this._textContentCache = null;
        this._value = "";
        this.checked = false;
        this.indeterminate = false;
        this.disabled = false;
        this.hidden = false;
        this._selectedIndex = 0;
        this._dialogOpen = false;
    }

    get children() {
        return this.childNodes.filter((node) => node.nodeType === 1);
    }
    get firstChild() {
        return this.childNodes[0] || null;
    }
    get lastChild() {
        return this.childNodes[this.childNodes.length - 1] || null;
    }
    get isConnected() {
        let node = this;
        while (node && node.parentNode) node = node.parentNode;
        return !!node && node.nodeType === 9;
    }

    get classList() {
        const self = this;
        return {
            add(...names) { names.forEach((n) => self._classes.add(String(n))); },
            remove(...names) { names.forEach((n) => self._classes.delete(String(n))); },
            contains(name) { return self._classes.has(String(name)); },
            toggle(name, force) {
                const want = force === undefined ? !self._classes.has(String(name)) : !!force;
                if (want) self._classes.add(String(name));
                else self._classes.delete(String(name));
                return want;
            }
        };
    }
    get className() {
        return [...this._classes].join(" ");
    }
    set className(value) {
        this._classes = new Set(String(value).split(/\s+/).filter(Boolean));
    }

    get dataset() {
        if (!this._dataset) {
            const self = this;
            const toAttr = (key) => "data-" + String(key).replace(/([A-Z])/g, (m) => "-" + m.toLowerCase());
            const toKey = (attr) => attr.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
            this._dataset = new Proxy({}, {
                get(_t, key) {
                    const attr = toAttr(key);
                    return self.attributes.has(attr) ? self.attributes.get(attr) : undefined;
                },
                set(_t, key, value) {
                    const attr = toAttr(key);
                    if (value === undefined || value === null) {
                        self.attributes.delete(attr);
                    } else {
                        self.attributes.set(attr, String(value));
                    }
                    return true;
                },
                deleteProperty(_t, key) {
                    self.attributes.delete(toAttr(key));
                    return true;
                }
            });
        }
        return this._dataset;
    }

    setAttribute(name, value) {
        if (name.startsWith("data-") && this._dataset) {
            const key = name.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
            this._dataset[key] = String(value);
        }
        this.attributes.set(name, String(value));
        if (name === "value") this._value = String(value);
        if (name === "disabled") this.disabled = true;
        if (name === "hidden") this.hidden = true;
        if (name === "open") this._dialogOpen = true;
        if (name === "checked") this.checked = true;
    }
    getAttribute(name) {
        return this.attributes.has(name) ? this.attributes.get(name) : null;
    }
    hasAttribute(name) {
        return this.attributes.has(name);
    }
    removeAttribute(name) {
        this.attributes.delete(name);
        if (name === "value") this._value = "";
        if (name === "disabled") this.disabled = false;
        if (name === "hidden") this.hidden = false;
        if (name === "open") this._dialogOpen = false;
        if (name === "checked") this.checked = false;
    }

    set value(value) {
        this._value = String(value);
        this.attributes.set("value", String(value));
        for (const child of this.children) {
            if (child.tagName === "OPTION" && child.getAttribute("value") === String(value)) {
                child._selected = true;
            } else if (child.tagName === "OPTION") {
                child._selected = false;
            }
        }
    }
    get value() {
        return this._value;
    }
    set type(value) {
        this.attributes.set("type", String(value));
    }
    get type() {
        return this.getAttribute("type") || "";
    }

    appendChild(child) {
        if (child.parentNode) child.parentNode.removeChild(child);
        child.parentNode = this;
        this.childNodes.push(child);
        return child;
    }
    removeChild(child) {
        const idx = this.childNodes.indexOf(child);
        if (idx === -1) return child;
        this.childNodes.splice(idx, 1);
        child.parentNode = null;
        return child;
    }
    replaceChild(next, prev) {
        const idx = this.childNodes.indexOf(prev);
        if (idx === -1) throw new Error("replaceChild: node not found");
        if (next.parentNode) next.parentNode.removeChild(next);
        this.childNodes[idx] = next;
        next.parentNode = this;
        prev.parentNode = null;
        return prev;
    }
    remove() {
        if (this.parentNode) this.parentNode.removeChild(this);
    }
    contains(node) {
        let cur = node;
        while (cur) {
            if (cur === this) return true;
            cur = cur.parentNode;
        }
        return false;
    }

    set textContent(value) {
        this.childNodes = [];
        if (value !== "" && value !== null && value !== undefined) {
            this.childNodes.push(new MiniText(String(value)));
        }
        this._textContentCache = null;
    }
    get textContent() {
        if (this._textContentCache === null) {
            this._textContentCache = collectText(this);
        }
        return this._textContentCache;
    }

    matches(selector) {
        return selectorMatches(this, parseSelector(selector));
    }
    closest(selector) {
        const tokens = parseSelector(selector);
        let node = this;
        while (node && node.nodeType === 1) {
            if (selectorMatches(node, tokens)) return node;
            node = node.parentNode;
        }
        return null;
    }
    querySelector(selector) {
        return this.querySelectorAll(selector)[0] || null;
    }
    querySelectorAll(selector) {
        const tokens = parseSelector(selector);
        const out = [];
        const walk = (node) => {
            for (const child of node.childNodes) {
                if (child.nodeType !== 1) continue;
                if (selectorMatches(child, tokens)) out.push(child);
                walk(child);
            }
        };
        walk(this);
        return out;
    }

    addEventListener(type, fn) {
        const list = this.listeners.get(type) || [];
        list.push(fn);
        this.listeners.set(type, list);
    }
    removeEventListener(type, fn) {
        const list = this.listeners.get(type) || [];
        this.listeners.set(type, list.filter((item) => item !== fn));
    }
    listenerCount(type) {
        if (type) return (this.listeners.get(type) || []).length;
        let count = 0;
        for (const list of this.listeners.values()) count += list.length;
        return count;
    }
    dispatchEvent(event) {
        event.target = this;
        let node = this;
        while (node && node.nodeType === 1) {
            event.currentTarget = node;
            for (const fn of node.listeners.get(event.type) || []) fn(event);
            if (event.propagationStopped) break;
            node = event.bubbles === false ? null : node.parentNode;
        }
        return true;
    }

    // dialog 模拟：真实浏览器中 Esc/关闭的焦点恢复由原生 dialog 负责
    showModal() {
        this._dialogOpen = true;
        this.attributes.set("open", "");
    }
    close() {
        this._dialogOpen = false;
        this.removeAttribute("open");
        this.dispatchEvent(new MiniEvent("close", { bubbles: false }));
    }

    click() {
        this.dispatchEvent(new MiniEvent("click", { bubbles: true }));
    }
    fire(type, bubbles = true) {
        this.dispatchEvent(new MiniEvent(type, { bubbles }));
    }
}

function collectText(node) {
    if (node.nodeType === 3) return node.data;
    return node.childNodes.map((child) => collectText(child)).join("");
}

class MiniDocument {
    constructor() {
        this.root = new MiniElement("#document", this);
        this.root.nodeType = 9;
    }
    createElement(tag) {
        return new MiniElement(tag, this);
    }
    createTextNode(data) {
        return new MiniText(String(data));
    }
}

function createHost() {
    const doc = new MiniDocument();
    const host = doc.createElement("div");
    doc.root.appendChild(host);
    return { doc, host };
}

function click(el) {
    el.dispatchEvent(new MiniEvent("click", { bubbles: true }));
}
function change(el) {
    el.dispatchEvent(new MiniEvent("change", { bubbles: true }));
}
function input(el) {
    el.dispatchEvent(new MiniEvent("input", { bubbles: true }));
}
function prevBtn(host) {
    return host.querySelectorAll(".em-pager .button")[0] || null;
}
function nextBtn(host) {
    return host.querySelectorAll(".em-pager .button")[1] || null;
}

function flush() {
    return new Promise((resolve) => setImmediate(() => setImmediate(() => setImmediate(() => setImmediate(resolve)))));
}
function wait(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

// ════════════════════════════════════════════════════════════════════════
// 伪后端：真实分页/筛选语义（q=文件名包含、state、source+sourceId、summary 全集）
// ════════════════════════════════════════════════════════════════════════

function makeCatalog(count, opts) {
    const options = opts || {};
    const items = [];
    for (let i = 1; i <= count; i += 1) {
        const state = options.stateOf ? options.stateOf(i) : (i === 1 ? "STORED" : "METADATA_ONLY");
        const fileName = options.fileName ? options.fileName(i) : `附件-${String(i).padStart(4, "0")}.pdf`;
        items.push({
            attachmentId: i,
            documentId: 1000 + i,
            source: options.noSource
                ? null
                : { type: "INBOUND_PROCESSING", id: 2000 + (i % 3), subject: `来信主题 ${i % 3}`, receivedAt: "2026-09-07T14:42:00", accountCode: "test" },
            fileName,
            contentType: "application/pdf",
            documentType: i % 5 === 0 ? "CV" : "OTHER",
            documentStatus: "PENDING_REVIEW",
            actualSize: state === "STORED" ? 182500 : null,
            encodedSize: state === "STORED" ? 182500 : 183000,
            storageState: state,
            bytesDownloaded: state === "DOWNLOADING" ? 64000 : 0,
            error: state === "FAILED"
                ? { code: "TIMEOUT", message: "连接超时" }
                : (options.errorFor && options.errorFor(i)) || null,
            canFetch: state === "METADATA_ONLY" || state === "FAILED",
            canDownload: state === "STORED",
            canPreview: state === "STORED",
            analysisSupported: true,
            canAnalyze: state === "STORED",
            downloadUrl: state === "STORED" ? `/api/expert-contacts/${opts.contactId || 1}/attachments/${i}/download` : null,
            previewUrl: state === "STORED" ? `/api/expert-contacts/${opts.contactId || 1}/attachments/${i}/preview` : null
        });
    }
    return items;
}

function summarize(catalog) {
    const summary = { total: catalog.length, stored: 0, metadataOnly: 0, active: 0, failed: 0, sourceUnavailable: 0, defaultAnalysisAttachmentIds: [] };
    catalog.forEach((item) => {
        if (item.storageState === "STORED") summary.stored += 1;
        else if (item.storageState === "METADATA_ONLY") summary.metadataOnly += 1;
        else if (item.storageState === "QUEUED" || item.storageState === "DOWNLOADING") summary.active += 1;
        else if (item.storageState === "FAILED") summary.failed += 1;
        else summary.sourceUnavailable += 1;
    });
    return summary;
}

class FakeServer {
    constructor(catalogOpts, hooks) {
        const options = typeof catalogOpts === "function" ? catalogOpts() : catalogOpts;
        this.catalog = options && Array.isArray(options) ? options.slice() : makeCatalog(options.count || 40, options);
        this.hooks = hooks || {};
        this.gets = [];
        this.posts = [];
        this.deferred = []; // 未 resolve 的 GET（用于竞态测试）
        this.holdGets = false;
        // 手动上传：逐请求记录（字段名/文件/headers）、在途计数与 POST 顺序。
        this.uploads = [];
        this.uploadOrder = [];
        this.inFlightUploads = 0;
        this.maxConcurrentUploads = 0;
        this.uploadDelayMs = 5;
        this.contactId = (options && !Array.isArray(options) && Number(options.contactId)) || 1;
    }

    apiAdapter() {
        const server = this;
        return async function api(pathArg, options) {
            const opts = options || {};
            const url = String(pathArg);
            if (opts.method === "POST") {
                if (url.includes("/materials/uploads")) {
                    return server.handleUpload(url, opts);
                }
                server.posts.push({ url, body: JSON.parse(opts.body || "{}"), options: opts });
                return server.handlePost(url, JSON.parse(opts.body || "{}"));
            }
            const record = { url, options: opts };
            server.gets.push(record);
            const data = server.handleGet(url);
            if (server.holdGets) {
                return new Promise((resolve) => server.deferred.push({ record, resolve, data }));
            }
            return data;
        };
    }

    /** 一请求一文件：断言每次 body 只含一个 file 字段、headers 深等于 {}、顺序即选择顺序。 */
    handleUpload(url, opts) {
        const form = opts.body;
        const parts = form && Array.isArray(form.entries) ? form.entries : [];
        const file = parts.length === 1 ? parts[0].value : null;
        const name = file ? file.name : null;
        this.uploads.push({ url, partNames: parts.map((part) => part.name), file, headers: opts.headers });
        this.uploadOrder.push(name);
        this.inFlightUploads += 1;
        this.maxConcurrentUploads = Math.max(this.maxConcurrentUploads, this.inFlightUploads);
        return new Promise((resolve, reject) => {
            setTimeout(() => {
                this.inFlightUploads -= 1;
                const failure = this.hooks.failUpload ? this.hooks.failUpload(name, this.uploadOrder.length) : null;
                if (failure) {
                    const error = new Error(failure.message || "上传失败，请重试");
                    error.status = failure.status || 500;
                    reject(error);
                    return;
                }
                const uploaded = this.makeManualItem(name, file);
                this.catalog.unshift(uploaded);
                resolve({
                    attachmentId: uploaded.attachmentId,
                    documentId: uploaded.documentId,
                    fileName: name,
                    contentType: uploaded.contentType,
                    fileSize: uploaded.actualSize,
                    documentType: uploaded.documentType,
                    documentStatus: uploaded.documentStatus,
                    storageState: uploaded.storageState
                });
            }, this.uploadDelayMs);
        });
    }

    /** 上传成功后的 GET 必须由服务器读模型提供该行（前端不得自行拼行）。 */
    makeManualItem(name, file) {
        const id = this.catalog.reduce((max, item) => Math.max(max, Number(item.attachmentId) || 0), 0) + 1;
        return {
            attachmentId: id,
            documentId: 5000 + id,
            source: {
                type: "MANUAL_UPLOAD",
                id: this.contactId,
                subject: "手动上传",
                receivedAt: "2026-09-20T14:17:40",
                accountCode: null,
                uploadedBy: "op1"
            },
            fileName: name,
            contentType: "application/pdf",
            documentType: "CV",
            documentStatus: "PENDING_REVIEW",
            actualSize: file ? Number(file.size) || 0 : 0,
            encodedSize: null,
            storageState: "STORED",
            bytesDownloaded: 0,
            error: null,
            canFetch: false,
            canDownload: true,
            canPreview: true,
            analysisSupported: true,
            canAnalyze: true,
            downloadUrl: `/api/expert-contacts/${this.contactId}/attachments/${id}/download`,
            previewUrl: `/api/expert-contacts/${this.contactId}/attachments/${id}/preview`
        };
    }

    handleGet(url) {
        const queryIndex = url.indexOf("?");
        const raw = queryIndex === -1 ? "" : url.slice(queryIndex + 1);
        const params = new URLSearchParams(raw);
        const page = Number(params.get("page") || "0");
        const size = Number(params.get("size") || "10");
        const q = (params.get("q") || "").trim().toLowerCase();
        const state = params.get("state") || "";
        const source = params.get("source") || "";
        const sourceId = params.get("sourceId") || "";
        let filtered = this.catalog.filter((item) => {
            if (q && !item.fileName.toLowerCase().includes(q)) return false;
            if (state && item.storageState !== state) return false;
            if (source) {
                if (!item.source || item.source.type !== source || String(item.source.id) !== String(sourceId)) return false;
            }
            return true;
        });
        if (this.hooks.onFilter) filtered = this.hooks.onFilter(filtered, { page, size, q, state, source, sourceId });
        const total = filtered.length;
        const pageItems = filtered.slice(page * size, page * size + size);
        return { items: pageItems, total, page, size, summary: this.hooks.onSummary ? this.hooks.onSummary(this.catalog) : summarize(this.catalog) };
    }

    handlePost(url, body) {
        if (this.hooks.beforePost) this.hooks.beforePost(url, body);
        if (this.hooks.failPost) {
            const failure = this.hooks.failPost(url, body);
            if (failure) {
                const err = new Error(failure.message || "提交失败，请重试");
                err.status = failure.status || 500;
                throw err;
            }
        }
        const ids = (body && Array.isArray(body.attachmentIds) ? body.attachmentIds : []).map(Number);
        let acceptedCount = 0;
        let alreadyReadyCount = 0;
        const items = ids.map((id) => {
            const item = this.catalog.find((entry) => entry.attachmentId === id);
            if (!item) return { attachmentId: id, transferId: null, state: null };
            if (item.storageState === "STORED") {
                alreadyReadyCount += 1;
                return { attachmentId: id, transferId: 9000 + id, state: "STORED" };
            }
            if (item.storageState === "QUEUED" || item.storageState === "DOWNLOADING") {
                return { attachmentId: id, transferId: 9000 + id, state: item.storageState };
            }
            if (item.storageState === "SOURCE_UNAVAILABLE") {
                return { attachmentId: id, transferId: null, state: null };
            }
            item.storageState = "QUEUED";
            item.canFetch = false;
            acceptedCount += 1;
            return { attachmentId: id, transferId: 9000 + id, state: "QUEUED" };
        });
        const response = { items, acceptedCount, alreadyReadyCount };
        if (this.hooks.afterPost) this.hooks.afterPost(url, body, response);
        return response;
    }

    getCounts() {
        return { gets: this.gets.length, posts: this.posts.length };
    }
    lastGet() {
        return this.gets[this.gets.length - 1] || null;
    }
    getUrls() {
        return this.gets.map((record) => record.url);
    }
}

// ════════════════════════════════════════════════════════════════════════
// 组件 vm 沙箱
// ════════════════════════════════════════════════════════════════════════

function loadComponent(server) {
    const doc = new MiniDocument();
    const sandbox = {
        document: doc,
        URLSearchParams,
        AbortController,
        FormData: MiniFormData,
        setTimeout,
        clearTimeout,
        console
    };
    sandbox.window = sandbox;
    sandbox.globalThis = sandbox;
    vm.createContext(sandbox);
    vm.runInContext(componentSource, sandbox, { filename: "expert-materials.js" });
    assert.strictEqual(typeof sandbox.ExpertMaterials, "object", "window.ExpertMaterials must be exported");
    sandbox.ExpertMaterials.configure({ api: server.apiAdapter(), contextPath: "", pollMs: 2000 });
    return sandbox;
}

function query(view, selector) {
    return view.root.querySelector(selector);
}

// ── 手动上传 helper ───────────────────────────────────────────────────────

function fileOf(name, size) {
    return { name, size };
}

function openUploadDialog(host) {
    const trigger = host.querySelector('[data-action="manual-upload"]');
    assert.ok(trigger, "材料 header 必须有手动上传入口");
    click(trigger);
    const dialog = host.querySelector(".em-upload-dialog");
    assert.ok(dialog, "点击入口必须创建 .em-upload-dialog");
    return dialog;
}

function chooseFiles(dialog, files) {
    const input = dialog.querySelector('.em-upload-picker input[type="file"]');
    input.files = files;
    input.fire("change");
    return input;
}

function uploadRows(dialog) {
    return dialog.querySelectorAll(".em-upload-row");
}

function uploadStates(dialog) {
    return uploadRows(dialog).map((row) => row.getAttribute("data-upload-state"));
}

function uploadRowTexts(dialog) {
    return uploadRows(dialog).map((row) => row.querySelector(".em-upload-state").textContent);
}

function startUpload(dialog) {
    click(dialog.querySelector('[data-upload-action="start"]'));
}

function uploadButton(dialog, action) {
    return dialog.querySelector(`[data-upload-action="${action}"]`);
}

// ════════════════════════════════════════════════════════════════════════
// 提取 app.js 顶层函数（大括号感知；复用既有测试的模式）
// ════════════════════════════════════════════════════════════════════════

function extractFunction(name) {
    const pattern = new RegExp("(?:async\\s+)?function\\s+" + name + "\\s*\\(");
    const match = pattern.exec(appSource);
    if (!match) throw new Error(`Could not find function ${name} in app.js`);
    const openBrace = appSource.indexOf("{", match.index);
    if (openBrace === -1) throw new Error(`Could not extract function ${name}`);
    // 上下文栈：code（数自身花括号）/ tpl（模板文本）。模板 ${...} 内的代码
    // 进入独立 code 上下文，其结束花括号只弹回模板，不影响函数体计数。
    const fnCtx = { kind: "code", n: 0, fn: true };
    const stack = [fnCtx];
    let inString = null;
    let inComment = null;
    let i = openBrace;
    for (; i < appSource.length; i += 1) {
        const top = stack[stack.length - 1];
        const ch = appSource[i];
        const next = appSource[i + 1];
        if (top.kind === "tpl") {
            if (ch === "\\") { i += 1; continue; }
            if (ch === "`") { stack.pop(); continue; }
            if (ch === "$" && next === "{") {
                stack.push({ kind: "code", n: 0, fn: false });
                i += 1;
                continue;
            }
            continue;
        }
        // top.kind === "code"
        if (inComment === "line") {
            if (ch === "\n") inComment = null;
            continue;
        }
        if (inComment === "block") {
            if (ch === "*" && next === "/") { inComment = null; i += 1; }
            continue;
        }
        if (inString) {
            if (ch === "\\") { i += 1; continue; }
            if (ch === inString) inString = null;
            continue;
        }
        if (ch === "/" && next === "/") { inComment = "line"; i += 1; continue; }
        if (ch === "/" && next === "*") { inComment = "block"; i += 1; continue; }
        if (ch === '"' || ch === "'") { inString = ch; continue; }
        if (ch === "`") { stack.push({ kind: "tpl" }); continue; }
        if (ch === "{") { top.n += 1; continue; }
        if (ch === "}") {
            if (top.n === 0) {
                if (top.fn) {
                    return appSource.slice(match.index, i + 1);
                }
                stack.pop();
            } else {
                top.n -= 1;
                if (top.fn && top.n === 0) {
                    return appSource.slice(match.index, i + 1);
                }
            }
        }
    }
    throw new Error(`Could not extract function ${name}`);
}

// ════════════════════════════════════════════════════════════════════════
// 套件
// ════════════════════════════════════════════════════════════════════════

describe("expert-materials: I-1 同一 store 跨 inline/drawer host（无第二 fetch 队列）", () => {
    it("两 host 同一 contactId：一次初始 GET、同一行数据、提交只产生一次 POST", async () => {
        const server = new FakeServer({ count: 40, contactId: 7 });
        const sandbox = loadComponent(server);
        const { doc, host: inlineHost } = createHost();
        const drawerHost = doc.createElement("div");
        doc.root.appendChild(drawerHost);

        const inline = sandbox.ExpertMaterials.mount({ host: inlineHost, contactId: 7, mode: "inline" });
        await flush();
        const getsAfterInline = server.gets.length;
        assert.strictEqual(getsAfterInline, 1, "首次挂载应恰好一次 GET");
        assert.ok(server.gets[0].url.includes("/api/expert-contacts/7/materials?page=0&size=10"), "GET 必须是分页 materials 列表");

        const drawer = sandbox.ExpertMaterials.mount({ host: drawerHost, contactId: 7, mode: "drawer" });
        assert.ok(drawerHost.querySelector("dialog.em-drawer"), "drawer host 必须包含原生 dialog");
        await flush();
        assert.ok(server.gets.length <= 2, "第二 host 不得发起第二套列表加载（最多一次静默刷新）");

        const inlineRows = inlineHost.querySelectorAll(".em-row").length;
        const drawerRows = drawerHost.querySelectorAll(".em-row").length;
        assert.strictEqual(inlineRows, 10, "inline 每页 10 行");
        assert.strictEqual(drawerRows, 10, "drawer 与 inline 同一渲染");

        // 行勾选共享同一 selection store
        const inlineFirst = inlineHost.querySelectorAll(".em-row")[0].querySelector("input[type=checkbox]");
        inlineFirst.checked = true;
        change(inlineFirst);
        const drawerFirst = drawerHost.querySelectorAll(".em-row")[0].querySelector("input[type=checkbox]");
        assert.strictEqual(drawerFirst.checked, true, "drawer 的行勾选状态与 inline 共享");

        // 从 inline 提交 → 只一条 POST 且 payload 为该 expert 的所选 id
        const submitBtn = () => inlineHost.querySelector('[data-action="transfer"]');
        assert.strictEqual(submitBtn().disabled, false, "已选 1 份时主按钮可用");
        const drawerSubmit = drawerHost.querySelector('[data-action="transfer"]');
        click(submitBtn());
        // 提交在途：两个 host 的提交/清空按钮同步禁用（共享 store，单队列）
        assert.strictEqual(submitBtn().disabled, true, "提交中 inline 按钮禁用");
        assert.strictEqual(drawerSubmit.disabled, true, "提交中另一 host 按钮同步禁用");
        assert.ok(submitBtn().textContent.includes("正在提交"), "提交中文案为“正在提交…”");
        await flush();
        assert.strictEqual(server.posts.length, 1, "共享 store 只产生一次 POST");
        assert.deepStrictEqual(server.posts[0].body.attachmentIds, [1]);
        assert.strictEqual(drawerSubmit.disabled, false, "提交完成后按钮恢复");
        assert.strictEqual(submitBtn().disabled, false, "提交完成后 inline 按钮恢复");

        inline.unmount();
        drawer.unmount();
    });

    it("selectionOnly 与 inline 共享同一 store 与行渲染，只隐藏传输 footer", async () => {
        const server = new FakeServer({ count: 40, contactId: 9 });
        const sandbox = loadComponent(server);
        const { host: inlineHost } = createHost();
        const { host: pickerHost } = createHost();
        sandbox.ExpertMaterials.mount({ host: inlineHost, contactId: 9, mode: "inline" });
        await flush();
        sandbox.ExpertMaterials.mount({ host: pickerHost, contactId: 9, mode: "selectionOnly" });
        await flush();

        assert.strictEqual(inlineHost.querySelectorAll(".em-row").length, 10);
        assert.strictEqual(pickerHost.querySelectorAll(".em-row").length, 10, "selectionOnly 使用同一行渲染器");
        assert.ok(pickerHost.querySelector(".em-row input[type=checkbox]"), "selectionOnly 保留行勾选");
        assert.strictEqual(pickerHost.querySelector(".em-selection"), null, "selectionOnly 不渲染传输 footer 的选择框");
        assert.strictEqual(pickerHost.querySelector('[data-action="transfer"]'), null, "selectionOnly 无获取所选按钮");
        assert.strictEqual(pickerHost.querySelector('[data-action="clear"]'), null, "selectionOnly 无清空选择按钮");
        assert.ok(inlineHost.querySelector(".em-selection"), "inline 保留传输 footer");
    });
});

describe("expert-materials: I-2 请求 epoch / 陈旧响应 / 防抖 / GET 只读", () => {
    it("请求 epoch：先发搜索 q1 挂起，再发 q2 完成，迟到的 q1 响应被丢弃", async () => {
        const server = new FakeServer({ count: 40, contactId: 3 });
        const sandbox = loadComponent(server);
        sandbox.ExpertMaterials.configure({ debounceMs: 60 });
        const { host } = createHost();
        const instance = sandbox.ExpertMaterials.mount({ host, contactId: 3, mode: "inline" });
        await flush();
        assert.strictEqual(server.gets.length, 1, "初始 GET 完成");
        server.holdGets = true;
        const search = host.querySelector('.em-filters input[type="search"]');
        search.value = "附件-0";
        input(search);
        await wait(120); // 防抖后发出 q1 并挂起
        await flush();
        assert.strictEqual(server.gets.length, 2, "q1 搜索请求在途");
        search.value = "附件-0002";
        input(search);
        await wait(120); // 防抖后发出 q2（epoch 推进，q1 过期）
        await flush();
        assert.strictEqual(server.gets.length, 3, "q2 搜索请求在途");
        server.deferred[1].resolve(server.deferred[1].data);  // q2 先完成
        await flush();
        let rows = host.querySelectorAll(".em-row");
        assert.strictEqual(rows.length, 1, "q2 只命中 附件-0002");
        assert.strictEqual(rows[0].querySelector(".em-file strong").textContent, "附件-0002.pdf");
        assert.ok(host.querySelector(".em-pager span").textContent.includes("共 1 份"), "pager 显示 q2 的总数");
        server.deferred[0].resolve(server.deferred[0].data);  // q1 迟到
        await flush();
        rows = host.querySelectorAll(".em-row");
        assert.strictEqual(rows.length, 1, "迟到的 q1 响应被丢弃");
        assert.strictEqual(rows[0].querySelector(".em-file strong").textContent, "附件-0002.pdf", "DOM 保持 q2 结果");
        assert.ok(host.querySelector(".em-pager span").textContent.includes("共 1 份"), "总数仍为 q2 的 1 份");
        instance.unmount();
    });

    it("跨专家切换：A 的迟到响应绝不写入 B 的 DOM", async () => {
        const serverA = new FakeServer({ count: 12, contactId: 5 });
        const serverB = new FakeServer({ count: 12, contactId: 6 });
        serverA.holdGets = true;
        const sandboxA = loadComponent(serverA);
        const { host: hostA } = createHost();
        const viewA = sandboxA.ExpertMaterials.mount({ host: hostA, contactId: 5, mode: "inline" });
        await flush();
        assert.strictEqual(serverA.gets.length, 1);
        viewA.unmount(); // 切走专家：unmount 释放
        const sandboxB = loadComponent(serverB);
        const { host: hostB } = createHost();
        sandboxB.ExpertMaterials.mount({ host: hostB, contactId: 6, mode: "inline" });
        await flush();
        // A 的迟到响应此时才完成
        serverA.deferred[0].resolve(serverA.deferred[0].data);
        await flush();
        const bRows = hostB.querySelectorAll(".em-row");
        assert.strictEqual(bRows.length, 10, "B 面板已渲染自己的数据");
        const bNames = Array.from(bRows).map((row) => row.querySelector(".em-file strong").textContent);
        assert.ok(bNames.every((name) => name.startsWith("附件-00")), "B 只显示专家 B 的文件");
        assert.strictEqual(hostA.isConnected, true, "host 元素仍在，但其内容不应再变化");
    });

    it("搜索 300ms 防抖：连续输入只产生一次最终 q 的请求", async () => {
        const server = new FakeServer({ count: 40, contactId: 11 });
        const sandbox = loadComponent(server);
        sandbox.ExpertMaterials.configure({ debounceMs: 60 });
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 11, mode: "inline" });
        await flush();
        const getsBefore = server.gets.length;
        const search = host.querySelector('.em-filters input[type="search"]');
        search.value = "附件-0";
        input(search);
        await wait(20);
        search.value = "附件-00";
        input(search);
        await wait(20);
        search.value = "附件-001";
        input(search);
        await wait(140); // 超过防抖窗口
        const getsAfter = server.gets.length;
        assert.strictEqual(getsAfter - getsBefore, 1, "防抖后只发一次搜索请求");
        assert.ok(server.lastGet().url.includes("q=%E9%99%84%E4%BB%B6-001"), "请求携带最终搜索词（URL 编码）");
        await flush();
        const rows = host.querySelectorAll(".em-row");
        assert.strictEqual(rows.length, 10);
        assert.ok(rows.every((row) => row.querySelector(".em-file strong").textContent.includes("附件-001")));
    });

    it("打开清单只 GET：无任何 POST/文件请求", async () => {
        const server = new FakeServer({ count: 10, contactId: 4 });
        const sandbox = loadComponent(server);
        const { host } = createHost();
        const instance = sandbox.ExpertMaterials.mount({ host, contactId: 4, mode: "inline" });
        await flush();
        assert.strictEqual(server.posts.length, 0, "仅打开/渲染不得 POST");
        assert.ok(server.gets.length >= 1);
        const bad = server.gets.some((record) => /download|preview|transfers|reconcile/i.test(record.url));
        assert.strictEqual(bad, false, "列表请求 URL 不含 download/preview/transfers/reconcile");
        instance.unmount();
    });
});

describe("expert-materials: I-3 1000 附件窗口 / 跨页选择 / 筛选保留 / 提交隔离 / 500 上限", () => {
    it("1000 条目录只渲染当前页 10 行，长文件名 title 可查看全文", async () => {
        const longName = "非常长的文件名-" + "X".repeat(300) + "-最终版本-final-final.pdf";
        const server = new FakeServer({
            count: 1000,
            fileName: (i) => (i === 1000 ? longName : `材料${String(i).padStart(4, "0")}-科研论文.pdf`)
        });
        const sandbox = loadComponent(server);
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 2, mode: "inline" });
        await flush();
        assert.strictEqual(host.querySelectorAll(".em-row").length, 10, "1000 条也只渲染 10 行（窗口化）");
        const pagerInfo = host.querySelector(".em-pager > span").textContent;
        assert.ok(pagerInfo.includes("共 1000 份"), "pager 显示完整总数");
        assert.ok(pagerInfo.includes("第 1/100 页"), "pager 显示 100 页");
        // 翻到第 100 页（最后一页只含 id=1000）
        let next = nextBtn(host);
        let guard = 0;
        while (next && !next.disabled && guard < 100) {
            click(next);
            await flush();
            next = nextBtn(host);
            guard += 1;
        }
        const rows = host.querySelectorAll(".em-row");
        assert.ok(host.querySelector(".em-pager span").textContent.includes("第 100/100 页"), `停在第 100 页（循环 ${guard} 次）`);
        assert.strictEqual(rows.length, 10, "第 100 页仍只渲染 10 行");
        const longRow = Array.from(rows).find((row) => row.querySelector(".em-file strong").getAttribute("title") === longName);
        assert.ok(longRow, "1000 号长文件名文件出现在末页");
        const strong = longRow.querySelector(".em-file strong");
        assert.strictEqual(strong.getAttribute("title"), longName, "长文件名 title 保留全文");
        assert.strictEqual(strong.textContent.length, longName.length, "文本内容完整（可见省略仅由 CSS 完成）");
        sandbox.ExpertMaterials.unmountHostsIn(host);
    });

    it("翻两页勾 20 份，POST 恰好 20 个去重 id；筛选清空后仍显示已选 20", async () => {
        const server = new FakeServer({ count: 40, contactId: 13 });
        const sandbox = loadComponent(server);
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 13, mode: "inline" });
        await flush();

        const headerCheck = () => host.querySelector(".em-table-head input[type=checkbox]");
        const selectPage = async () => {
            const check = headerCheck();
            check.checked = true;
            change(check);
            await flush();
        };
        await selectPage(); // page0: id 1..10
        click(nextBtn(host));
        await flush();
        await selectPage(); // page1: id 11..20
        assert.ok(host.querySelector(".em-selection strong").textContent.includes("已选 20 份"), "跨页已选 20 份");

        // 筛选（搜索）只改变可见行；选择计数保持 20，不被过滤隐藏/丢弃
        const search = host.querySelector('.em-filters input[type="search"]');
        search.value = "附件-00";
        input(search);
        await wait(400);
        await flush();
        assert.ok(host.querySelector(".em-selection strong").textContent.includes("已选 20 份"), "筛选后选择计数不变");
        assert.strictEqual(host.querySelectorAll(".em-row").length, 10, "筛选结果仍只渲染 10 行");

        // 清空筛选：恢复全量并提交
        search.value = "";
        input(search);
        await wait(400);
        await flush();
        assert.ok(host.querySelector(".em-selection strong").textContent.includes("已选 20 份"), "清空筛选后仍 20 份");
        const submit = host.querySelector('[data-action="transfer"]');
        assert.strictEqual(submit.disabled, false);
        click(submit);
        await flush();
        assert.strictEqual(server.posts.length, 1);
        const sent = server.posts[0].body.attachmentIds.slice().sort((a, b) => a - b);
        assert.deepStrictEqual(sent, Array.from({ length: 20 }, (_, i) => i + 1), "POST 恰好 20 个所选 id，无隐式全选");
        assert.strictEqual(server.posts[0].url.includes("/13/materials/transfers"), true, "POST 目标是该专家的 transfers");
        sandbox.ExpertMaterials.unmountHostsIn(host);
    });

    it("专家 B 永不收到专家 A 的提交；清空选择只清当前联系人", async () => {
        const serverA = new FakeServer({ count: 40, contactId: 21 });
        const serverB = new FakeServer({ count: 40, contactId: 22 });
        const sandboxA = loadComponent(serverA);
        const sandboxB = loadComponent(serverB);
        const { host: hostA } = createHost();
        const { host: hostB } = createHost();
        sandboxA.ExpertMaterials.mount({ host: hostA, contactId: 21, mode: "inline" });
        await flush();
        sandboxB.ExpertMaterials.mount({ host: hostB, contactId: 22, mode: "inline" });
        await flush();

        const aRow = hostA.querySelectorAll(".em-row")[0].querySelector("input[type=checkbox]");
        aRow.checked = true;
        change(aRow);
        click(hostA.querySelector('[data-action="transfer"]'));
        await flush();
        assert.strictEqual(serverA.posts.length, 1);
        assert.strictEqual(serverB.posts.length, 0, "B 不接收 A 的提交");
        assert.deepStrictEqual(serverA.posts[0].body.attachmentIds, [1]);

        // B 选择自己的文件后提交
        const bRow = hostB.querySelectorAll(".em-row")[0].querySelector("input[type=checkbox]");
        bRow.checked = true;
        change(bRow);
        click(hostB.querySelector('[data-action="transfer"]'));
        await flush();
        assert.strictEqual(serverB.posts.length, 1);
        assert.deepStrictEqual(serverB.posts[0].body.attachmentIds, [1], "B 提交的是 B 的 id 集合");
        // 清空只影响 A
        click(hostA.querySelector('[data-action="clear"]'));
        await flush();
        assert.ok(hostA.querySelector(".em-selection strong").textContent.includes("已选 0 份"));
        assert.ok(hostB.querySelector(".em-selection strong").textContent.includes("已选 1 份"), "B 的选择不受 A 清空影响");
        sandboxA.ExpertMaterials.unmountHostsIn(hostA);
        sandboxB.ExpertMaterials.unmountHostsIn(hostB);
    });

    it("超过 500 份上限：不发出 POST，错误区给出明确原因，选择保留", async () => {
        const server = new FakeServer({ count: 1000, contactId: 31 });
        const sandbox = loadComponent(server);
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 31, mode: "inline" });
        await flush();
        const headerCheck = () => host.querySelector(".em-table-head input[type=checkbox]");
        const selectPage = async () => {
            const check = headerCheck();
            if (check.disabled) return false;
            check.checked = true;
            change(check);
            await flush();
            return true;
        };
        let guard = 0;
        while (guard < 60) {
            const next = nextBtn(host);
            if (next.disabled) break;
            await selectPage();
            click(next);
            await flush();
            guard += 1;
        }
        // 已选应远超 500（循环至少勾了 60 页），再补选当前页确保 >500
        await selectPage();
        const countText = host.querySelector(".em-selection strong").textContent;
        const selected = Number(countText.match(/已选 (\d+) 份/)[1]);
        assert.ok(selected >= 501, `已选应超过 500（实际 ${selected}）`);
        const postsBefore = server.posts.length;
        click(host.querySelector('[data-action="transfer"]'));
        await flush();
        assert.strictEqual(server.posts.length, postsBefore, "超过上限不得发出 POST");
        const errorBox = host.querySelector(".em-error");
        assert.strictEqual(errorBox.hidden, false, "超过上限必须显示原因");
        assert.ok(errorBox.textContent.includes("500"), "错误文案说明 500 份上限");
        assert.ok(host.querySelector(".em-selection strong").textContent.includes(`已选 ${selected} 份`), "失败保留选择");
        sandbox.ExpertMaterials.unmountHostsIn(host);
    });
});

describe("expert-materials: 轮询 / unmount 释放 / 抽屉关闭队列继续", () => {
    it("活动任务可见时按 2s 轮询（测试注入短周期），unmount 停止轮询并释放全部监听", async () => {
        const server = new FakeServer({ count: 10, contactId: 41 });
        const sandbox = loadComponent(server);
        sandbox.ExpertMaterials.configure({ pollMs: 30 });
        const { host } = createHost();
        const instance = sandbox.ExpertMaterials.mount({ host, contactId: 41, mode: "inline" });
        await flush();
        // 勾选一行 METADATA_ONLY（id=2）提交制造 QUEUED 活动任务
        const rowCheck = host.querySelectorAll(".em-row")[1].querySelector("input[type=checkbox]");
        rowCheck.checked = true;
        change(rowCheck);
        click(host.querySelector('[data-action="transfer"]'));
        await flush();
        const getsAtSubmit = server.gets.length;
        await wait(150); // 多个轮询周期
        const getsPolling = server.gets.length;
        assert.ok(getsPolling > getsAtSubmit, "活动任务期间轮询刷新（GET 数增长）");
        // 提交后的行显示 QUEUED + progress
        const stateCell = host.querySelectorAll(".em-row")[1].querySelector(".em-state");
        assert.strictEqual(stateCell.getAttribute("data-state"), "QUEUED");
        assert.ok(stateCell.querySelector("progress"), "QUEUED 行含 progress 元素");

        const rootBefore = host.querySelector(".expert-materials");
        instance.unmount();
        await wait(120);
        const getsAfterUnmount = server.gets.length;
        assert.strictEqual(getsAfterUnmount, getsPolling, "unmount 后轮询停止，GET 不再增长");
        assert.strictEqual(host.querySelector(".expert-materials"), null, "组件 DOM 已释放");
        assert.strictEqual(countTreeListeners(rootBefore), 0, "unmount 释放该视图全部监听");
        assert.strictEqual(host.listenerCount(), 0, "host 自身无遗留监听");
    });

    it("drawer 关闭（Esc/关闭按钮同路径）只释放 UI：另一 host 轮询继续、重开状态一致", async () => {
        const server = new FakeServer({ count: 20, contactId: 42 });
        const sandbox = loadComponent(server);
        sandbox.ExpertMaterials.configure({ pollMs: 40 });
        const { doc, host: inlineHost } = createHost();
        const drawerHost = doc.createElement("div");
        doc.root.appendChild(drawerHost);
        sandbox.ExpertMaterials.mount({ host: inlineHost, contactId: 42, mode: "inline" });
        await flush();
        const drawer = sandbox.ExpertMaterials.mount({ host: drawerHost, contactId: 42, mode: "drawer" });
        await flush();
        // 通过 drawer 提交一行 METADATA_ONLY（id=2）→ QUEUED
        const dCheck = drawerHost.querySelectorAll(".em-row")[1].querySelector("input[type=checkbox]");
        dCheck.checked = true;
        change(dCheck);
        click(drawerHost.querySelector('[data-action="transfer"]'));
        await flush();
        const getsAfterSubmit = server.gets.length;
        // 关闭 drawer（关闭按钮 → dialog.close → close 事件 → 视图释放）
        click(drawerHost.querySelector('[data-action="close"]'));
        await flush();
        assert.strictEqual(drawerHost.querySelector("dialog.em-drawer"), null, "关闭后 drawer UI 已释放");
        await wait(160);
        assert.ok(server.gets.length > getsAfterSubmit, "inline host 仍在 → 服务器队列任务继续轮询");
        const drawer2 = sandbox.ExpertMaterials.mount({ host: drawerHost, contactId: 42, mode: "drawer" });
        await flush();
        const stateCell = drawerHost.querySelectorAll(".em-row")[1].querySelector(".em-state");
        assert.ok(["QUEUED", "STORED", "DOWNLOADING"].includes(stateCell.getAttribute("data-state")), "重开 drawer 看到服务器任务真实状态");
        // 显式清理（关闭 drawer 后只剩 inline 视图）
        drawer2.unmount();
        sandbox.ExpertMaterials.unmountHostsIn(inlineHost);
        await flush();
    });
});

describe("expert-materials: I-4 app.js 宿主 —— 无 contactId 空态与真实 contactId 挂载", () => {
    it("app.js 的 loadContactDetail 在 DOM 写入前释放旧视图、写入后按真实 contactId 挂载", () => {
        const fn = extractFunction("loadContactDetail");
        const renderFn = extractFunction("renderExpertDocuments");
        const unmountPos = fn.indexOf('typeof unmountExpertMaterialsHosts === "function"');
        const innerHtmlPos = fn.indexOf("contactDetail.innerHTML = `");
        const mountPos = fn.indexOf("mountExpertMaterialsInline(contact.id, contactDetail)");
        assert.ok(unmountPos > -1, "loadContactDetail 必须包含组件卸载守卫");
        assert.ok(mountPos > -1, "loadContactDetail 必须包含 inline 挂载调用");
        assert.ok(unmountPos < innerHtmlPos && innerHtmlPos < mountPos, "顺序：unmount → innerHTML 写入 → mount");
        assert.ok(fn.indexOf("renderExpertDocuments(documents, contactId)") > -1, "loadContactDetail 经 renderExpertDocuments 输出资料区");
        assert.ok(renderFn.indexOf("data-expert-materials-host") > -1, "组件存在时 host 由 renderExpertDocuments 输出");
        assert.ok(!fn.includes("ExpertMaterials.mount({ host, contactId: null"), "不得向 null contactId 挂载");
        assert.ok(renderFn.indexOf("尚未建立联系") === -1, "renderExpertDocuments 不含无联系文案（该文案属于 showExpertDetail 空态）");
    });

    it("showExpertDetail（无 contactId 的 ES 专家）渲染静态空态，零材料请求、零挂载", async () => {
        const serverCalls = [];
        const mountCalls = [];
        const windowStub = {
            ExpertMaterials: {
                configure: () => {},
                mount: (opts) => { mountCalls.push(opts); return { unmount() {} }; },
                unmountHostsIn: () => 0
            }
        };
        const elements = {};
        function makeEl() {
            return {
                hidden: true,
                innerHTML: "",
                scrollTop: 0,
                classList: { add() {}, remove() {}, contains() { return false; } },
                addEventListener() {}, removeEventListener() {},
                querySelector() { return null; }
            };
        }
        function $(sel) {
            if (!elements[sel]) elements[sel] = makeEl();
            return elements[sel];
        }
        const sandbox = {
            window: windowStub,
            console,
            URLSearchParams,
            $,
        // Presentation helpers are exercised by mobileCoreNavigation; this harness isolates rendering.
        beginContactDetailPresentation: () => 1,
        isCurrentContactDetailPresentation: () => true,
        finishContactDetailPresentation() {},
        failContactDetailPresentation(generation, error) { throw error; },
        isMobileCoreViewport: () => false,
            showStatus() {},
            api: async (url) => {
                serverCalls.push(url);
                if (String(url).includes("/api/experts/profile")) throw new Error("es down");
                return { found: true, tags: [] };
            },
            escapeHtml: (v) => String(v == null ? "" : v),
            backToListBtnHtml: () => "",
            fetchExpertTagsFromEs: async () => ({ found: true, tags: [] }),
            renderExpertTagEditor: () => "",
            indexLevelLabels: {},
            renderDetailSubTabs: () => "",
            renderAcademicProfilePanel: () => "",
            badge: () => "",
            labelStatus: () => "",
            renderKeywords: () => "",
            requestAnimationFrame: () => {},
            expertMaterialsAvailable: () => true
        };
        const ctx = vm.createContext(sandbox);
        // 真实 app.js 的 renderNoContactMaterialsEmpty 与 showExpertDetail 注入同一沙箱
        const noContactFn = vm.runInContext(`(${extractFunction("renderNoContactMaterialsEmpty")})`, ctx);
        sandbox.renderNoContactMaterialsEmpty = noContactFn;
        const showFn = vm.runInContext(`(${extractFunction("showExpertDetail")})`, ctx);
        await showFn.call(sandbox, {
            orcidId: "0000-0000-0000-0001",
            displayName: "无联系专家",
            email: "none@example.org",
            indexLevel: "CANDIDATE",
            contactId: null
        });

        const html = elements["#contactDetail"].innerHTML;
        assert.ok(html.includes("尚未建立联系，暂无资料"), "无 contactId 必须显示明确空态");
        assert.ok(html.includes('class="expert-materials"'), "空态使用 S-1 面板样式");
        assert.ok(html.includes("0 份"), "空态计数为 0 份");
        assert.strictEqual(mountCalls.length, 0, "无 contactId 不挂载材料组件");
        const materialRequests = serverCalls.filter((url) => /materials|documents/.test(String(url)));
        assert.strictEqual(materialRequests.length, 0, "无 contactId 不请求 materials/documents");
        assert.ok(!html.includes("document-row"), "ES 空态不输出旧 document-row");
    });

    it("showExpertDetail 不挂载网络组件（入口真实挂载只发生在 loadContactDetail）", () => {
        const fn = extractFunction("showExpertDetail");
        assert.ok(fn.indexOf('typeof unmountExpertMaterialsHosts === "function"') > -1, "showExpertDetail 在写 DOM 前也释放旧组件视图");
        assert.ok(fn.indexOf("mountExpertMaterialsInline(") === -1, "showExpertDetail 本身不挂载网络组件（无 contactId）");
        assert.ok(fn.indexOf("noContactMaterialsHtml") > -1, "空态由 noContactMaterialsHtml 变量注入");
    });

    it("mountExpertMaterialsInline 只对真实正 contactId 挂载并注入 api/contextPath", async () => {
        const server = new FakeServer({ count: 10, contactId: 77 });
        const doc = new MiniDocument();
        const hostEl = doc.createElement("div");
        doc.root.appendChild(hostEl);
        const componentSandbox = {
            document: doc,
            URLSearchParams,
            AbortController,
            setTimeout,
            clearTimeout,
            console
        };
        componentSandbox.window = componentSandbox;
        componentSandbox.globalThis = componentSandbox;
        vm.createContext(componentSandbox);
        vm.runInContext(componentSource, componentSandbox, { filename: "expert-materials.js" });

        const hostDiv = doc.createElement("div");
        hostDiv.setAttribute("data-expert-materials-host", "");
        hostDiv.setAttribute("data-contact-id", "77");
        hostEl.appendChild(hostDiv);

        const sandbox = {
            window: componentSandbox,
            console,
            URLSearchParams,
            api: server.apiAdapter(),
            contextPath: "/talent",
            labelDocumentType: (v) => v || "",
            labelDocumentStatus: (v) => v || "",
            formatFileSize: (v) => String(v),
            expertMaterialsAvailable: () => true
        };
        const ctx = vm.createContext(sandbox);
        const mountFn = vm.runInContext(`(${extractFunction("mountExpertMaterialsInline")})`, ctx);
        const result = await mountFn.call(sandbox, 77, hostEl);
        assert.ok(result && typeof result.unmount === "function", "mount 返回带 unmount 的实例");
        await flush();
        assert.strictEqual(server.gets.length, 1, "挂载即发一次分页 GET");
        assert.ok(server.gets[0].url.includes("/api/expert-contacts/77/materials?page=0&size=500&mode=TARGET"));
        assert.ok(hostDiv.querySelector(".expert-materials"), "组件面板渲染进 data host");
        // 无效/缺失 contactId：不挂载、不发请求
        assert.strictEqual(await mountFn.call(sandbox, null, hostEl), null, "null contactId 返回 null 不挂载");
        assert.strictEqual(await mountFn.call(sandbox, 0, hostEl), null, "0/NaN contactId 返回 null 不挂载");
        result.unmount();
        assert.strictEqual(hostDiv.querySelector(".expert-materials"), null);
        assert.strictEqual(server.gets.length, 1, "无效 id 不发任何请求");
    });

    it("app.js 旧路径（无 window.ExpertMaterials）保持原渲染：renderExpertDocuments 仍输出 document-row", () => {
        // 组件不存在时（资源注册前）renderExpertDocuments 必须维持原行为。
        const sandbox = {
            expertMaterialsAvailable: () => false,
            contextPath: "",
            escapeHtml: (v) => String(v == null ? "" : v),
            labelDocumentType: (v) => v || "",
            labelDocumentStatus: (v) => v || "",
            formatFileSize: () => "1 KB"
        };
        const ctx = vm.createContext(sandbox);
        const legacy = vm.runInContext(`(${extractFunction("renderExpertDocuments")})`, ctx);
        const html = legacy([
            { fileName: "a.pdf", documentType: "CV", documentStatus: "PENDING_REVIEW", fileSize: 1024, downloadUrl: "/x", createdAt: "" }
        ], 1);
        assert.ok(html.includes("document-row"), "无组件时保留 document-row 渲染");
        assert.ok(html.includes("AI 智能分析"), "无组件时保留原 AI 按钮");
        assert.ok(!html.includes("data-expert-materials-host"), "无组件时不输出 data host");
    });
});

function countTreeListeners(root) {
    let count = root.listenerCount();
    root.childNodes.forEach((child) => {
        if (child.nodeType === 1) count += countTreeListeners(child);
    });
    return count;
}

// ════════════════════════════════════════════════════════════════════════
// 手动上传（子计划 2026-09-20 · I-1..I-6 / S-1/S-2/S-3）
// ════════════════════════════════════════════════════════════════════════

const TOO_LARGE_TEXT = "超过 100 MB，未上传";

function manualSourceItem(attachmentId, fileName, uploadedBy) {
    return {
        attachmentId,
        documentId: 6000 + attachmentId,
        source: {
            type: "MANUAL_UPLOAD",
            id: 91,
            subject: "手动上传",
            receivedAt: "2026-09-20T14:17:40",
            accountCode: null,
            uploadedBy
        },
        fileName,
        contentType: "application/pdf",
        documentType: "CV",
        documentStatus: "PENDING_REVIEW",
        actualSize: 6,
        encodedSize: null,
        storageState: "STORED",
        bytesDownloaded: 0,
        error: null,
        canFetch: false,
        canDownload: true,
        canPreview: true,
        analysisSupported: true,
        canAnalyze: true,
        downloadUrl: `/api/expert-contacts/91/attachments/${attachmentId}/download`,
        previewUrl: `/api/expert-contacts/91/attachments/${attachmentId}/preview`
    };
}

function sourceLineOf(row) {
    return row.querySelectorAll(".em-file small")[1].textContent;
}

describe("expert-materials: 手动上传入口（I-6/S-1）", () => {
    it("inline/drawer 各一个入口并保留既有按钮；selectionOnly 无入口；点击由组件消费", async () => {
        const server = new FakeServer({ count: 4, contactId: 55 });
        const sandbox = loadComponent(server);
        const { doc, host: inlineHost } = createHost();
        const drawerHost = doc.createElement("div");
        doc.root.appendChild(drawerHost);
        const pickerHost = doc.createElement("div");
        doc.root.appendChild(pickerHost);
        sandbox.ExpertMaterials.mount({ host: inlineHost, contactId: 55, mode: "inline" });
        await flush();
        sandbox.ExpertMaterials.mount({ host: drawerHost, contactId: 55, mode: "drawer" });
        await flush();
        sandbox.ExpertMaterials.mount({ host: pickerHost, contactId: 55, mode: "selectionOnly" });
        await flush();

        const inlineTrigger = inlineHost.querySelector('[data-action="manual-upload"]');
        assert.ok(inlineTrigger, "inline 必须有手动上传入口");
        assert.strictEqual(inlineTrigger.textContent, "手动上传");
        assert.ok(inlineHost.querySelector('[data-action="open-ai-analysis"]'), "inline 保留 AI 智能分析");
        assert.ok(drawerHost.querySelector('[data-action="manual-upload"]'), "drawer 必须有手动上传入口");
        assert.ok(drawerHost.querySelector('[data-action="close"]'), "drawer 保留关闭按钮");
        assert.strictEqual(pickerHost.querySelector('[data-action="manual-upload"]'), null, "selectionOnly 不显示手动上传入口");

        let hostClicks = 0;
        inlineHost.addEventListener("click", () => { hostClicks += 1; });
        click(inlineHost.querySelector('[data-action="open-ai-analysis"]'));
        assert.strictEqual(hostClicks, 1, "AI 智能分析仍冒泡给宿主（app.js）");
        click(inlineTrigger);
        assert.strictEqual(hostClicks, 1, "手动上传点击由组件消费，不冒泡给宿主");
        assert.ok(inlineHost.querySelector(".em-upload-dialog"), "点击后创建上传 dialog");
        click(inlineTrigger);
        assert.strictEqual(inlineHost.querySelectorAll(".em-upload-dialog").length, 1, "重复点击不得创建第二个 dialog");
        assert.strictEqual(server.uploads.length, 0, "仅打开入口不发送任何上传请求");

        sandbox.ExpertMaterials.unmountHostsIn(inlineHost);
        sandbox.ExpertMaterials.unmountHostsIn(drawerHost);
        sandbox.ExpertMaterials.unmountHostsIn(pickerHost);
        assert.strictEqual(inlineHost.querySelector(".em-upload-dialog"), null, "unmount 释放上传 dialog");
    });
});

describe("expert-materials: 手动上传串行队列与共享刷新（I-1/I-3/I-4）", () => {
    it("多选严格串行、一请求一文件、headers 为 {}；上传中禁用控件且 Esc 不关闭", async () => {
        const server = new FakeServer({ count: 3, contactId: 61 });
        server.uploadDelayMs = 12;
        const sandbox = loadComponent(server);
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 61, mode: "inline" });
        await flush();
        const getsBeforeUpload = server.gets.length;

        const dialog = openUploadDialog(host);
        chooseFiles(dialog, [fileOf("a.pdf", 10), fileOf("b.pdf", 20), fileOf("c.pdf", 30)]);
        assert.strictEqual(uploadRows(dialog).length, 3, "每个文件一列队列行");
        assert.deepStrictEqual(uploadStates(dialog), ["pending", "pending", "pending"]);
        assert.strictEqual(dialog.querySelector(".em-upload-summary").textContent, "已选择 3 个文件");
        assert.strictEqual(uploadButton(dialog, "start").disabled, false, "有可上传项时开始可用");

        startUpload(dialog);
        await flush();
        assert.strictEqual(server.maxConcurrentUploads, 1, "任意时刻最多一个上传请求在途");
        assert.strictEqual(uploadStates(dialog)[0], "uploading", "第一项进入 uploading");
        assert.strictEqual(dialog.querySelector(".em-upload-summary").textContent, "正在上传 0/3");
        assert.strictEqual(uploadButton(dialog, "start").textContent, "正在上传 0/3");
        assert.strictEqual(uploadButton(dialog, "start").disabled, true, "上传中禁用开始");
        assert.strictEqual(uploadButton(dialog, "close").disabled, true, "上传中禁用关闭");
        assert.strictEqual(uploadButton(dialog, "cancel").disabled, true, "上传中禁用取消");
        assert.strictEqual(dialog.querySelector(".em-upload-picker input").disabled, true, "上传中禁用选择");
        assert.strictEqual(uploadRows(dialog)[0].querySelector('[data-upload-action="remove"]').disabled, true, "上传中禁用移除");
        const progress = uploadRows(dialog)[0].querySelector(".em-upload-progress");
        assert.ok(progress && !progress.hasAttribute("hidden"), "上传中显示 progress");
        assert.strictEqual(progress.getAttribute("value"), null, "progress 不带 value（原生不确定进度，不伪造百分比）");
        dialog.fire("cancel");
        assert.strictEqual(dialog.isConnected, true, "上传中 Esc 不关闭 dialog");
        assert.strictEqual(dialog.hasAttribute("open"), true, "上传中 Esc 被阻止");

        await wait(160);
        await flush();
        assert.deepStrictEqual(server.uploadOrder, ["a.pdf", "b.pdf", "c.pdf"], "POST 顺序等于选择顺序");
        assert.strictEqual(server.maxConcurrentUploads, 1, "全程严格串行");
        server.uploads.forEach((upload) => {
            assert.deepStrictEqual(upload.partNames, ["file"], "每次 FormData 只追加 file 字段");
            assert.deepStrictEqual({ ...upload.headers }, {}, "headers 必须整体为 {}（浏览器生成 multipart boundary）");
            assert.ok(upload.url.includes("/api/expert-contacts/61/materials/uploads"), "上传 endpoint");
        });
        assert.deepStrictEqual(uploadStates(dialog), ["success", "success", "success"]);
        assert.deepStrictEqual(uploadRowTexts(dialog), ["上传成功", "上传成功", "上传成功"]);
        assert.strictEqual(dialog.querySelector(".em-upload-summary").textContent, "上传成功，材料列表已刷新");
        assert.strictEqual(uploadButton(dialog, "start").disabled, true, "没有可上传项时开始禁用");
        assert.strictEqual(uploadButton(dialog, "close").disabled, false, "落定后恢复关闭");
        assert.strictEqual(dialog.querySelector(".em-upload-picker input").disabled, false, "落定后恢复选择");

        const refresh = server.gets.slice(getsBeforeUpload);
        assert.strictEqual(refresh.length, 1, "至少一项成功只触发一次共享 GET 刷新");
        assert.ok(refresh[0].url.includes("page=0&size=10"), "刷新回到第 1 页");
        assert.strictEqual(server.posts.length, 0, "手动上传绝不走 /transfers 提交路径");
        assert.strictEqual(host.querySelectorAll(".em-row").length, 6, "新行只来自共享 GET（3 旧 + 3 新）");
        // 成功项已释放 File 引用：再次点击开始不得重发任何请求
        startUpload(dialog);
        await flush();
        assert.strictEqual(server.uploadOrder.length, 3, "成功项不得重复上传");

        click(uploadButton(dialog, "close"));
        assert.strictEqual(host.querySelector(".em-upload-dialog"), null, "关闭移除 dialog DOM");
        const reopened = openUploadDialog(host);
        assert.strictEqual(uploadRows(reopened).length, 0, "重开为全新队列（File 引用已释放）");
        reopened.fire("cancel");
        assert.strictEqual(host.querySelector(".em-upload-dialog"), null, "空闲时 Esc 关闭 dialog");
    });
});

describe("expert-materials: 手动上传 100 MiB 预检与部分失败重试（I-2/I-4）", () => {
    it("104857600 可提交、104857601 直接 blocked 且零请求；后端 413 message 逐字落到行", async () => {
        const server = new FakeServer({ count: 2, contactId: 71 }, {
            failUpload: (name) => (name === "exact.pdf"
                ? { status: 413, message: "单个材料不能超过 104857600 字节" }
                : null)
        });
        const sandbox = loadComponent(server);
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 71, mode: "inline" });
        await flush();
        const getsBeforeUpload = server.gets.length;

        const dialog = openUploadDialog(host);
        chooseFiles(dialog, [fileOf("exact.pdf", 104857600), fileOf("over.pdf", 104857601)]);
        assert.deepStrictEqual(uploadStates(dialog), ["pending", "blocked"], "超限项入队即 blocked");
        assert.strictEqual(uploadRowTexts(dialog)[1], TOO_LARGE_TEXT);
        assert.strictEqual(uploadRows(dialog)[1].querySelector('[data-upload-action="remove"]').disabled, false, "blocked 项可移除");

        startUpload(dialog);
        await flush();
        assert.strictEqual(server.uploadOrder.length, 1, "blocked 项永不发请求");
        await wait(40);
        await flush();
        assert.deepStrictEqual(server.uploadOrder, ["exact.pdf"], "恰好 104857600 字节必须提交（预检通过）");
        assert.deepStrictEqual(uploadStates(dialog), ["failed", "blocked"]);
        assert.strictEqual(uploadRowTexts(dialog)[0], "单个材料不能超过 104857600 字节", "413 显示服务端 message");
        assert.strictEqual(uploadButton(dialog, "start").textContent, "重试失败项");
        assert.strictEqual(uploadButton(dialog, "start").disabled, false, "failed 项可重试");
        assert.strictEqual(server.gets.length, getsBeforeUpload, "全部失败/阻断时不刷新列表");
    });

    it("部分失败：失败项不阻塞后续、重试只重发 failed、成功与 blocked 不重发", async () => {
        const attempts = { "b.pdf": 0 };
        const server = new FakeServer({ count: 2, contactId: 72 }, {
            failUpload: (name) => {
                if (name === "b.pdf" && attempts["b.pdf"] === 0) {
                    attempts["b.pdf"] = 1;
                    return { status: 500, message: "服务器拒绝了该文件" };
                }
                return null;
            }
        });
        const sandbox = loadComponent(server);
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 72, mode: "inline" });
        await flush();
        const dialog = openUploadDialog(host);
        chooseFiles(dialog, [fileOf("a.pdf", 10), fileOf("b.pdf", 20), fileOf("over.pdf", 104857601), fileOf("c.pdf", 30)]);
        startUpload(dialog);
        await wait(80);
        await flush();

        assert.deepStrictEqual(server.uploadOrder, ["a.pdf", "b.pdf", "c.pdf"], "失败不阻塞后续，blocked 零请求");
        assert.deepStrictEqual(uploadStates(dialog), ["success", "failed", "blocked", "success"]);
        assert.strictEqual(uploadRowTexts(dialog)[1], "服务器拒绝了该文件", "失败行显示服务端 message");
        assert.strictEqual(uploadRows(dialog)[0].querySelector('[data-upload-action="remove"]').disabled, true, "成功项不可移除");
        assert.strictEqual(host.querySelectorAll(".em-row").length, 4, "成功两项已由共享 GET 进入列表（2 旧 + 2 新）");

        const uploadsBeforeRetry = server.uploads.length;
        const getsBeforeRetry = server.gets.length;
        startUpload(dialog);
        await wait(80);
        await flush();
        assert.deepStrictEqual(server.uploadOrder, ["a.pdf", "b.pdf", "c.pdf", "b.pdf"], "重试只重发 failed 项");
        assert.strictEqual(server.uploads.length, uploadsBeforeRetry + 1, "success/blocked 不重发");
        assert.deepStrictEqual(uploadStates(dialog), ["success", "success", "blocked", "success"]);
        assert.strictEqual(uploadButton(dialog, "start").disabled, true, "无可上传项时按钮禁用");
        assert.strictEqual(server.gets.length, getsBeforeRetry + 1, "重试成功同样只经一次共享 GET 刷新");
        assert.strictEqual(host.querySelectorAll(".em-row").length, 5, "重试成功的行同样来自服务器读模型");
    });
});

describe("expert-materials: 手动上传经共享 GET 进入列表（I-3）", () => {
    it("上传成功前列表不增加；成功后只经一次 page=0 GET 刷新并保留筛选与 selection，三视图同步", async () => {
        const server = new FakeServer({ count: 12, contactId: 81 });
        server.uploadDelayMs = 40;
        const sandbox = loadComponent(server);
        sandbox.ExpertMaterials.configure({ debounceMs: 60 });
        const { doc, host: inlineHost } = createHost();
        const drawerHost = doc.createElement("div");
        doc.root.appendChild(drawerHost);
        const pickerHost = doc.createElement("div");
        doc.root.appendChild(pickerHost);
        sandbox.ExpertMaterials.mount({ host: inlineHost, contactId: 81, mode: "inline" });
        await flush();
        sandbox.ExpertMaterials.mount({ host: drawerHost, contactId: 81, mode: "drawer" });
        await flush();
        sandbox.ExpertMaterials.mount({ host: pickerHost, contactId: 81, mode: "selectionOnly" });
        await flush();

        const rowCheck = inlineHost.querySelectorAll(".em-row")[0].querySelector("input[type=checkbox]");
        rowCheck.checked = true;
        change(rowCheck);
        const search = inlineHost.querySelector('.em-filters input[type="search"]');
        search.value = "附件-00";
        input(search);
        await wait(120);
        await flush();
        const stateSelect = inlineHost.querySelectorAll(".em-filters select")[1];
        stateSelect.value = "STORED";
        change(stateSelect);
        await flush();
        const rowsBefore = inlineHost.querySelectorAll(".em-row").length;
        const getsBeforeUpload = server.gets.length;

        const dialog = openUploadDialog(inlineHost);
        chooseFiles(dialog, [fileOf("手动材料.pdf", 100)]);
        startUpload(dialog);
        await flush();
        assert.strictEqual(server.uploads.length, 1, "上传请求已发出");
        assert.strictEqual(inlineHost.querySelectorAll(".em-row").length, rowsBefore, "上传成功前列表不增加");
        assert.strictEqual(inlineHost.querySelector(".em-selection strong").textContent, "已选 1 份", "上传中 selection 不变");

        await wait(160);
        await flush();
        const refresh = server.gets.slice(getsBeforeUpload);
        assert.strictEqual(refresh.length, 1, "只经一次共享 GET 刷新");
        const refreshUrl = refresh[0].url;
        assert.ok(refreshUrl.startsWith("/api/expert-contacts/81/materials?"), "走同一 materials 读模型");
        assert.ok(refreshUrl.includes("page=0"), "刷新回到第 1 页");
        assert.ok(refreshUrl.includes("q=%E9%99%84%E4%BB%B6-00"), "保留搜索筛选");
        assert.ok(refreshUrl.includes("state=STORED"), "保留状态筛选");
        assert.strictEqual(inlineHost.querySelectorAll(".em-row").length, rowsBefore, "当前筛选不含新材料时列表保持筛选结果");
        assert.strictEqual(inlineHost.querySelector(".expert-materials header h3 span").textContent, "13 份", "summary 已更新");
        assert.strictEqual(inlineHost.querySelector(".em-selection strong").textContent, "已选 1 份", "selection 保留");
        assert.strictEqual(dialog.querySelector(".em-upload-summary").textContent, "上传成功，材料列表已刷新");
        assert.strictEqual(drawerHost.querySelectorAll(".em-row").length, rowsBefore, "drawer 与 inline 同步");
        assert.strictEqual(pickerHost.querySelectorAll(".em-row").length, rowsBefore, "selectionOnly 与 inline 同步");
        assert.strictEqual(drawerHost.querySelector(".expert-materials header h3 span").textContent, "13 份", "同一 store 的 summary 同步");

        search.value = "";
        input(search);
        await wait(120);
        await flush();
        stateSelect.value = "";
        change(stateSelect);
        await flush();
        [inlineHost, drawerHost, pickerHost].forEach((viewHost) => {
            const matches = viewHost.querySelectorAll(".em-file strong").filter((node) => node.textContent === "手动材料.pdf");
            assert.strictEqual(matches.length, 1, "手动材料在共享 GET 结果中恰好一行（无客户端插行/重复）");
        });
        assert.strictEqual(inlineHost.querySelectorAll(".em-row").length, 10, "13 条仍只渲染当前页 10 行");
    });
});

describe("expert-materials: I-5 手动来源与既有来源并存", () => {
    it("行来源固定三段式、筛选只生成一个手动上传选项、query 成对、邮件来源不变", async () => {
        const mailItem = makeCatalog(3, { contactId: 91 })[2];
        const server = new FakeServer([
            manualSourceItem(1, "cv.pdf", "op1"),
            manualSourceItem(2, "cv2.pdf", null),
            mailItem
        ]);
        const sandbox = loadComponent(server);
        const { host } = createHost();
        sandbox.ExpertMaterials.mount({ host, contactId: 91, mode: "inline" });
        await flush();

        const rows = host.querySelectorAll(".em-row");
        assert.strictEqual(sourceLineOf(rows[0]), "手动上传 · op1 · 2026-09-20 14:17");
        assert.strictEqual(sourceLineOf(rows[1]), "手动上传 · 2026-09-20 14:17", "缺 uploadedBy 时省略该段");
        assert.strictEqual(sourceLineOf(rows[2]), `${mailItem.source.subject} · 2026-09-07 14:42`, "邮件来源文案不变");

        const sourceSelect = host.querySelector('.em-filters select[aria-label="材料来源"]');
        assert.ok(sourceSelect, "来源筛选 aria-label 为材料来源");
        const optionTexts = sourceSelect.children.map((option) => option.textContent);
        assert.deepStrictEqual(optionTexts, ["全部来源", "手动上传", mailItem.source.subject]);
        assert.strictEqual(optionTexts.filter((label) => label === "手动上传").length, 1, "同一专家只生成一个手动上传选项");
        assert.deepStrictEqual(
            sourceSelect.children.map((option) => option.getAttribute("value")),
            ["", "MANUAL_UPLOAD:91", `INBOUND_PROCESSING:${mailItem.source.id}`]
        );

        const getsBeforeFilter = server.gets.length;
        sourceSelect.value = "MANUAL_UPLOAD:91";
        change(sourceSelect);
        await flush();
        const filtered = server.gets.slice(getsBeforeFilter);
        assert.strictEqual(filtered.length, 1, "筛选只发一次 GET");
        assert.ok(filtered[0].url.includes("source=MANUAL_UPLOAD&sourceId=91"), "source query 成对发出");
        assert.strictEqual(host.querySelectorAll(".em-row").length, 2, "筛选只剩手动材料");

        sourceSelect.value = "";
        change(sourceSelect);
        await flush();
        assert.strictEqual(host.querySelectorAll(".em-row").length, 3, "切回全部来源后邮件附件恢复");
    });
});

// ZIP 下载复用共享选择；服务器负责最终就绪校验。
describe("expert-materials: ZIP 下载", () => {
    it("两宿主共享 busy、跨页筛选精确快照，AI 选件无入口", async () => {
        const server = new FakeServer({ count: 20, contactId: 7 });
        const sandbox = loadComponent(server);
        const { doc, host } = createHost();
        const drawerHost = doc.createElement("div");
        const pickerHost = doc.createElement("div");
        doc.root.appendChild(drawerHost);
        doc.root.appendChild(pickerHost);
        let finish;
        const requests = [];
        sandbox.ExpertMaterials.configure({ downloadZip: (contactId, ids) => {
            requests.push({ contactId, ids: Array.from(ids) });
            return new Promise((resolve) => { finish = resolve; });
        }, debounceMs: 1 });
        const inline = sandbox.ExpertMaterials.mount({ host, contactId: 7, mode: "inline" });
        const drawer = sandbox.ExpertMaterials.mount({ host: drawerHost, contactId: 7, mode: "drawer" });
        const picker = sandbox.ExpertMaterials.mount({ host: pickerHost, contactId: 7, mode: "selectionOnly" });
        await flush();
        const button = host.querySelector('[data-action="download-zip"]');
        assert.ok(button, "两处资料共用 ZIP 按钮");
        assert.strictEqual(button.disabled, true);
        assert.strictEqual(pickerHost.querySelector('[data-action="download-zip"]'), null);
        const first = host.querySelector('.em-row input[type="checkbox"]');
        first.checked = true;
        change(first);
        click(nextBtn(host));
        await flush();
        const second = host.querySelector('.em-row input[type="checkbox"]');
        second.checked = true;
        change(second);
        const search = host.querySelector('.em-filters input[type="search"]');
        search.value = "no matches";
        input(search);
        await wait(10);
        await flush();
        click(button);
        click(drawerHost.querySelector('[data-action="download-zip"]'));
        assert.deepStrictEqual(requests, [{ contactId: 7, ids: [1, 11] }]);
        assert.strictEqual(button.textContent, "正在打包…");
        assert.strictEqual(drawerHost.querySelector('[data-action="download-zip"]').disabled, true);
        click(host.querySelector('[data-action="clear"]'));
        click(host.querySelector('[data-action="transfer"]'));
        assert.strictEqual(server.posts.length, 0, "ZIP 不触发获取");
        assert.ok(host.querySelector('.em-selection strong').textContent.includes('2'));
        sandbox.ExpertMaterials.setSelection(7, [5]);
        assert.deepStrictEqual(requests[0].ids, [1, 11], "提交后改变选择不改变下载快照");
        finish();
        await flush();
        assert.strictEqual(button.textContent, "下载压缩包");
        assert.strictEqual(button.disabled, false);
        inline.unmount(); drawer.unmount(); picker.unmount();
    });

    it("未就绪失败保留选择、可重试，旧 store 完成不污染同专家重挂载", async () => {
        const server = new FakeServer({ count: 10, contactId: 8 });
        const sandbox = loadComponent(server);
        const { host } = createHost();
        let reject;
        sandbox.ExpertMaterials.configure({ downloadZip: () => new Promise((resolve, fail) => { reject = fail; }) });
        let instance = sandbox.ExpertMaterials.mount({ host, contactId: 8, mode: "inline" });
        await flush();
        sandbox.ExpertMaterials.setSelection(8, [1, 2]);
        click(host.querySelector('[data-action="download-zip"]'));
        reject(new Error("资料尚未就绪，请先获取到服务器：简历.pdf"));
        await flush();
        assert.ok(host.querySelector('.em-error').textContent.includes('资料尚未就绪'));
        assert.ok(host.querySelector('.em-selection strong').textContent.includes('已选 2 份'));
        assert.strictEqual(host.querySelector('[data-action="download-zip"]').disabled, false);
        click(host.querySelector('[data-action="download-zip"]'));
        const oldReject = reject;
        instance.unmount();
        instance = sandbox.ExpertMaterials.mount({ host, contactId: 8, mode: "inline" });
        await flush();
        sandbox.ExpertMaterials.setSelection(8, [3]);
        click(host.querySelector('[data-action="download-zip"]'));
        const newReject = reject;
        oldReject(new Error('旧请求失败'));
        await flush();
        assert.strictEqual(host.querySelector('[data-action="download-zip"]').textContent, '正在打包…');
        assert.ok(!collectText(host.querySelector('.em-error')).includes('旧请求失败'));
        newReject(new Error('新请求失败'));
        await flush();
        assert.ok(host.querySelector('.em-selection strong').textContent.includes('已选 1 份'));
        assert.ok(collectText(host.querySelector('.em-error')).includes('新请求失败'));
        instance.unmount();
    });

    it("两个 app 宿主均注入真实二进制适配器", () => {
        for (const name of ['mountExpertMaterialsInline', 'mcHostOpenMaterials']) {
            const configs = [];
            const mounts = [];
            const host = {};
            const adapter = (id, ids) => ({ id, ids });
            const scope = {
                window: { ExpertMaterials: { configure: (value) => configs.push(value), mount: (value) => mounts.push(value) } },
                expertMaterialsAvailable: () => true,
                api: () => {}, contextPath: '/talent', downloadExpertMaterialsZip: adapter,
                labelDocumentType: String, labelDocumentStatus: String, formatFileSize: String,
                $: () => host
            };
            const fn = vm.runInNewContext(`(${extractFunction(name)})`, scope);
            fn(23, { querySelector: () => host });
            assert.deepStrictEqual(configs[0].downloadZip(23, [1]), { id: 23, ids: [1] });
            assert.strictEqual(mounts[0].contactId, 23);
        }
    });

    it("宿主按 contextPath 下载 ZIP、处理鉴权/失败、释放瞬时 URL", async () => {
        const requests = [], nodes = [], timers = [], revoked = [], auth = [];
        let clicked = 0;
        const blob = { zip: true };
        let response = { ok: true, headers: { get: () => 'application/zip' }, blob: async () => blob };
        let authFailure = null;
        const scope = {
            contextPath: '/talent',
            fetch: async (url, options) => { requests.push({ url, options }); return response; },
            handleAuthResponse: async (value) => { auth.push(value); if (authFailure) throw authFailure; },
            URL: { createObjectURL: (value) => { assert.strictEqual(value, blob); return 'blob:zip'; }, revokeObjectURL: (value) => revoked.push(value) },
            document: {
                createElement: () => ({ attrs: {}, setAttribute(key, value) { this.attrs[key] = value; }, click() { clicked++; } }),
                body: { appendChild(node) { nodes.push(node); node.parentNode = this; }, removeChild(node) { nodes.splice(nodes.indexOf(node), 1); node.parentNode = null; } }
            },
            setTimeout: (fn, ms) => { timers.push({ fn, ms }); }
        };
        const download = vm.runInNewContext(`(${extractFunction('downloadExpertMaterialsZip')})`, scope);
        await download(23, [2, 5]);
        assert.strictEqual(requests[0].url, '/talent/api/expert-contacts/23/materials/download-zip');
        assert.strictEqual(requests[0].options.method, 'POST');
        assert.deepStrictEqual(JSON.parse(requests[0].options.body), { attachmentIds: [2, 5] });
        await download(23, [2, 5], { groupedByCategory: true });
        assert.deepStrictEqual(JSON.parse(requests[1].options.body), { attachmentIds: [2, 5], groupedByCategory: true });
        assert.strictEqual(nodes[0].attrs.download, 'materials-23.zip');
        assert.strictEqual(nodes[0].hidden, true);
        assert.strictEqual(timers[0].ms, 1000);
        timers[0].fn();
        timers[1].fn();
        assert.deepStrictEqual(revoked, ['blob:zip', 'blob:zip']);
        assert.strictEqual(nodes.length, 0);
        for (const status of [409, 413]) {
            response = { ok: false, status, statusText: 'Error', json: async () => ({ message: '请先获取或分批下载' }) };
            await assert.rejects(download(23, [2]), /请先获取或分批下载/);
        }
        response = { ok: true, headers: { get: () => 'text/html' }, blob: async () => blob };
        await assert.rejects(download(23, [2]), /压缩包/);
        for (const status of [401, 403]) {
            response = { ok: false, status };
            authFailure = new Error('登录状态已失效');
            await assert.rejects(download(23, [2]), /登录状态已失效/);
        }
        assert.strictEqual(clicked, 2);
        assert.strictEqual(auth.length, 7);
    });
});

// File-management contract: both hosts share modes, tag filters and mutation refresh.
describe("文件标签与双模式", () => {
    it("回收站不能通过全选或行选择进入下载集合", async () => {
        const server = new FakeServer({count:1});
        const originalGet = server.handleGet.bind(server);
        server.handleGet = url => {
            const result = originalGet(url);
            result.items = result.items.map(item => ({...item, deleted:true, canDownload:false, canFetch:false}));
            return result;
        };
        const sandbox = loadComponent(server);
        const host = sandbox.document.createElement("div"); sandbox.document.root.appendChild(host);
        const view = sandbox.ExpertMaterials.mount({host,contactId:1,mode:"inline"});
        try {
            await flush();
            click(host.querySelector('[data-mode="TRASH"]')); await flush();
            const all = host.querySelector('[aria-label="选择本页"]');
            const row = host.querySelector('.em-row input[type="checkbox"]');
            assert.equal(all.disabled,true); assert.equal(row.disabled,true);
            all.checked=true; change(all); row.checked=true; change(row);
            assert.ok(host.textContent.includes('已选 0 份'));
            assert.ok(host.querySelector('[data-action="file-restore"]'));
            assert.equal(host.querySelector('[data-action="file-edit"]'),null);
        } finally { view.unmount(); }
    });

    it("inline 与 drawer 同步模式、标签请求；类型不再渲染", async () => {
        const server = new FakeServer({count:3});
        const originalGet = server.handleGet.bind(server);
        server.handleGet = url => {
            const result = originalGet(url);
            result.availableTags = ["代表作"];
            result.items = result.items.map(item => ({...item, tags:["代表作"], contentNote:"研究内容说明"}));
            return result;
        };
        const sandbox = loadComponent(server);
        const a = sandbox.document.createElement("div"), b = sandbox.document.createElement("div");
        sandbox.document.root.appendChild(a); sandbox.document.root.appendChild(b);
        const inline = sandbox.ExpertMaterials.mount({host:a,contactId:1,mode:"inline"});
        const drawer = sandbox.ExpertMaterials.mount({host:b,contactId:1,mode:"drawer"});
        try {
            await flush();
            click(a.querySelector('[data-mode="TARGET"]')); await flush();
            assert.ok(server.lastGet().url.includes('mode=TARGET'));
            assert.equal(b.querySelector('[data-mode="TARGET"]').getAttribute('aria-pressed'),'true');
            const tags = a.querySelector('[aria-label="文件标签"]'); tags.value='代表作'; tags.fire('change'); await flush();
            assert.equal(new URLSearchParams(server.lastGet().url.split('?')[1]).get('tag'),'代表作');
            assert.ok(a.querySelector('.em-file-tags').textContent.includes('代表作'));
            assert.ok(a.querySelector('.em-file').textContent.includes('研究内容说明'));
            assert.ok(!a.querySelector('.em-file').textContent.includes('OTHER'));
            assert.ok(!a.querySelector('.em-file').textContent.includes('CV'));
            assert.equal(a.querySelector('[data-action="file-parse"]'), null, '不再渲染解析文件按钮');
            click(a.querySelector('[data-mode="TRASH"]')); await flush();
            assert.ok(server.lastGet().url.includes('mode=TRASH'));
        } finally { inline.unmount(); drawer.unmount(); }
    });

    it("目标文件按目录展示、非压缩包也显示来源原件、同目录多选按目录打包下载", async () => {
        const server = new FakeServer({ count: 3 });
        const originalGet = server.handleGet.bind(server);
        server.handleGet = url => {
            const result = originalGet(url);
            result.items = [
                {
                    ...result.items[0],
                    attachmentId: 101,
                    fileName: "已重命名简历.pdf",
                    originalFileName: "raw-cv.pdf",
                    originFileName: "raw-cv.pdf",
                    originType: "ORIGINAL_FILE",
                    category: "简历CV",
                    tags: ["简历CV"],
                    storageState: "STORED",
                    canDownload: true,
                    canPreview: true,
                    previewUrl: "/api/expert-contacts/1/attachments/101/preview"
                },
                {
                    ...result.items[1],
                    attachmentId: 102,
                    fileName: "1.pdf",
                    originalFileName: "1.pdf",
                    originFileName: "bundle.zip",
                    originType: "ARCHIVE_ENTRY",
                    parentAttachmentId: 90,
                    parentFileName: "bundle.zip",
                    entryPath: "papers/1.pdf",
                    category: "论文",
                    tags: ["论文"],
                    storageState: "STORED",
                    canDownload: true,
                    canPreview: true
                },
                {
                    ...result.items[2],
                    attachmentId: 103,
                    fileName: "2.pdf",
                    originalFileName: "2.pdf",
                    originFileName: "bundle.zip",
                    originType: "ARCHIVE_ENTRY",
                    parentAttachmentId: 90,
                    parentFileName: "bundle.zip",
                    entryPath: "papers/2.pdf",
                    category: "论文",
                    tags: ["论文"],
                    storageState: "STORED",
                    canDownload: true,
                    canPreview: true
                }
            ];
            result.total = 3;
            return result;
        };
        const zipCalls = [];
        const sandbox = loadComponent(server);
        sandbox.ExpertMaterials.configure({
            downloadZip: async (contactId, ids, options) => {
                zipCalls.push({ contactId, ids, options });
            }
        });
        const host = sandbox.document.createElement("div");
        sandbox.document.root.appendChild(host);
        const view = sandbox.ExpertMaterials.mount({ host, contactId: 1, mode: "inline", defaultFileMode: "TARGET" });
        try {
            await flush();
            const groups = host.querySelectorAll(".em-dir-group");
            assert.equal(groups.length, 2, "按目录分为简历CV与论文两个目录");
            assert.equal(groups[0].getAttribute("data-dir-key"), "简历CV");
            assert.equal(groups[1].getAttribute("data-dir-key"), "论文");
            const originTexts = host.querySelectorAll(".em-origin").map(n => n.textContent);
            assert.ok(originTexts.includes("来源原件：raw-cv.pdf"), "非压缩包目标文件也显示来源原件");
            assert.ok(originTexts.includes("来源原件：bundle.zip / papers/1.pdf"), "压缩包来源显示压缩包与条目路径");
            assert.equal(host.querySelector('[data-action="file-parse"]'), null, "无解析文件按钮");

            // 勾选「论文」目录复选框（同目录下选定多个文件）
            const paperDirCheck = host.querySelector('.em-dir-checkbox[data-dir-key="论文"]');
            paperDirCheck.checked = true;
            change(paperDirCheck);
            click(host.querySelector('[data-action="download-zip"]'));
            await flush();
            assert.equal(zipCalls.length, 1);
            assert.deepStrictEqual(JSON.parse(JSON.stringify(zipCalls[0])), {
                contactId: 1,
                ids: [102, 103],
                options: { groupedByCategory: true }
            });
        } finally {
            view.unmount();
        }
    });
});
