"use strict";

const { describe, it } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const STATIC_DIR = path.join(__dirname, "..", "..", "main", "resources", "static");
const INDEX_HTML = fs.readFileSync(path.join(STATIC_DIR, "index.html"), "utf-8");
const APP_JS = fs.readFileSync(path.join(STATIC_DIR, "app.js"), "utf-8");
const CONTACT_DETAILS_JS = fs.readFileSync(path.join(STATIC_DIR, "contact-details.js"), "utf-8");
const CONTACT_DETAILS_CSS = fs.readFileSync(path.join(STATIC_DIR, "contact-details.css"), "utf-8");

function makeDomNode(tagName, ownerDoc) {
    const node = {
        tagName: tagName.toUpperCase(),
        ownerDocument: ownerDoc,
        children: [],
        attributes: {},
        dataset: {},
        listeners: {},
        className: "",
        id: "",
        textContent: "",
        value: "",
        checked: false,
        indeterminate: false,
        disabled: false,
        hidden: false,
        open: false,
        classList: {
            toggle() {},
            add() {},
            remove() {},
            contains() { return false; }
        },
        setAttribute(k, v) {
            this.attributes[k] = String(v);
            if (k === "id") this.id = String(v);
            if (k.startsWith("data-")) {
                const key = k.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
                this.dataset[key] = String(v);
            }
        },
        getAttribute(k) { return this.attributes[k] ?? null; },
        addEventListener(type, fn) {
            (this.listeners[type] = this.listeners[type] || []).push(fn);
        },
        dispatchEvent(evt) {
            evt.target = evt.target || this;
            (this.listeners[evt.type] || []).forEach((fn) => fn(evt));
        },
        appendChild(child) {
            child.parentNode = this;
            this.children.push(child);
            return child;
        },
        after(sibling) {
            if (!this.parentNode) return;
            const idx = this.parentNode.children.indexOf(this);
            sibling.parentNode = this.parentNode;
            this.parentNode.children.splice(idx + 1, 0, sibling);
        },
        prepend(child) {
            child.parentNode = this;
            this.children.unshift(child);
        },
        remove() {
            if (!this.parentNode) return;
            this.parentNode.children = this.parentNode.children.filter((c) => c !== this);
        },
        click() {
            this.dispatchEvent({ type: "click", target: this, preventDefault() {} });
        },
        showModal() { this.open = true; },
        close() { this.open = false; },
        closest(sel) {
            let cur = this;
            while (cur) {
                if (sel.startsWith(".") && cur.className.split(/\s+/).includes(sel.slice(1))) return cur;
                if (sel.startsWith("#") && cur.id === sel.slice(1)) return cur;
                cur = cur.parentNode;
            }
            return null;
        },
        querySelector(sel) { return this.querySelectorAll(sel)[0] || null; },
        querySelectorAll(sel) {
            const out = [];
            const visit = (el) => {
                for (const c of el.children) {
                    if (matchesSimple(c, sel)) out.push(c);
                    visit(c);
                }
            };
            visit(this);
            return out;
        }
    };
    Object.defineProperty(node, "isConnected", {
        get() { return true; }
    });
    Object.defineProperty(node, "innerHTML", {
        get() { return node._innerHTML || ""; },
        set(html) {
            node._innerHTML = String(html);
            node.children = [];
            const idMatches = [...node._innerHTML.matchAll(/<([a-z]+)([^>]*)>/gi)];
            for (const m of idMatches) {
                const tag = m[1];
                const attrs = m[2] || "";
                const child = makeDomNode(tag, ownerDoc);
                const idM = attrs.match(/\bid="([^"]+)"/);
                if (idM) child.id = idM[1];
                const clsM = attrs.match(/\bclass="([^"]+)"/);
                if (clsM) child.className = clsM[1];
                const nameM = attrs.match(/\bname="([^"]+)"/);
                if (nameM) child.attributes.name = nameM[1];
                const typeM = attrs.match(/\btype="([^"]+)"/);
                if (typeM) child.attributes.type = typeM[1];
                for (const dm of attrs.matchAll(/\b(data-[a-z0-9-]+)(?:="([^"]*)")?/g)) {
                    child.setAttribute(dm[1], dm[2] || "");
                }
                node.appendChild(child);
            }
        }
    });
    return node;
}

function matchesSimple(el, sel) {
    if (!sel) return false;
    const parts = sel.trim().split(/\s+/);
    let last = parts[parts.length - 1];
    if (last.includes(":not(:disabled)")) {
        if (el.disabled) return false;
        last = last.replace(":not(:disabled)", "");
    }
    const tagMatch = last.match(/^[a-zA-Z0-9-]+/);
    if (tagMatch && el.tagName !== tagMatch[0].toUpperCase()) return false;
    for (const idM of last.matchAll(/#([\w-]+)/g)) {
        if (el.id !== idM[1]) return false;
    }
    for (const clsM of last.matchAll(/\.([\w-]+)/g)) {
        if (!el.className.split(/\s+/).includes(clsM[1])) return false;
    }
    for (const attrM of last.matchAll(/\[([^=\]]+)(?:="([^"]*)")?\]/g)) {
        if (attrM[2] === undefined) {
            if (el.getAttribute(attrM[1]) === null) return false;
        } else if (el.getAttribute(attrM[1]) !== attrM[2]) {
            return false;
        }
    }
    return true;
}

describe("expert serial number, cross-page select-all & batch export UI", () => {
    it("all index.html asset query strings match in lockstep and task-modal-runtime stays unkeyed", () => {
        const keys = [...INDEX_HTML.matchAll(/\?v=([0-9a-z-]+)/g)].map((m) => m[1]);
        assert.ok(keys.length >= 20);
        const cacheKey = (INDEX_HTML.match(/styles\.css\?v=([^"'&<>]+)/) || [])[1];
        assert.match(cacheKey, /^\d{8}-[a-z0-9-]+$/);
        assert.deepStrictEqual([...new Set(keys)], [cacheKey]);
        assert.ok(INDEX_HTML.includes('<script src="task-modal-runtime.js"></script>'));
    });

    it("app.js checkboxes expose data-orcid for non-contact and contact experts alike", () => {
        assert.ok(
            APP_JS.includes('class="expert-select-cb" data-orcid="${escapeHtml(contact.orcidId || "")}"'),
            "checkbox must carry data-orcid"
        );
        assert.ok(
            APP_JS.includes('${!contact.orcidId ? \'disabled\' : \'\'}'),
            "checkbox enablement must depend on orcidId so ES experts can also be exported"
        );
    });

    it("contact-details.js binds export controls to real index.html hosts and uses opaque modal backgrounds", () => {
        assert.ok(INDEX_HTML.includes('id="contactsListPanel"'), "index.html must contain #contactsListPanel");
        assert.ok(INDEX_HTML.includes('id="contactCountInfo"'), "index.html must contain #contactCountInfo");
        assert.ok(INDEX_HTML.includes('id="contactsFilterGroup"'), "index.html must contain #contactsFilterGroup");

        [
            "fpExportBar",
            "fpSelectPageCb",
            "fpSelectAllMatchingBtn",
            "fpExportExcelBtn",
            "fpExportCvBtn",
            "/api/experts/export/matching-experts",
            "/api/experts/serial-numbers/batch-query",
            "/api/experts/serial-numbers",
            "/api/experts/export/excel/preflight",
            "/api/experts/export/excel",
            "/api/experts/export/desensitized-cv/preflight",
            "/api/experts/export/desensitized-cv",
            "忽略未有序号专家，继续导出",
            "忽略未就绪专家，继续导出",
            "先去补全"
        ].forEach((token) => {
            assert.ok(CONTACT_DETAILS_JS.includes(token), `contact-details.js must contain ${token}`);
        });

        assert.ok(
            CONTACT_DETAILS_CSS.includes(".fp-serial-dialog,.fp-export-dialog{background:#fff"),
            "serial and export dialogs must define opaque #fff background"
        );
        assert.ok(!CONTACT_DETAILS_CSS.includes("--panel-bg"), "must not use translucent --panel-bg for overlays");
    });

    it("executes cross-page select-all, filter clearing, serial badges, and preflight dialog in sandbox", async () => {
        const doc = makeDomNode("document", null);
        doc.body = makeDomNode("body", doc);
        doc.appendChild(doc.body);
        doc.createElement = (tag) => makeDomNode(tag, doc);
        doc.getElementById = (id) => {
            const stack = [...doc.body.children];
            while (stack.length) {
                const n = stack.shift();
                if (n.id === id) return n;
                stack.push(...n.children);
            }
            return null;
        };
        doc.querySelectorAll = (sel) => doc.body.querySelectorAll(sel);

        const listPanel = makeDomNode("section", doc);
        listPanel.id = "contactsListPanel";
        const countInfo = makeDomNode("div", doc);
        countInfo.id = "contactCountInfo";
        const contactList = makeDomNode("div", doc);
        contactList.id = "contactList";
        const filterGroup = makeDomNode("div", doc);
        filterGroup.id = "contactsFilterGroup";
        const levelEl = makeDomNode("select", doc);
        levelEl.id = "expertIndexLevel";
        levelEl.value = "APPLICATION";
        const statusEl = makeDomNode("select", doc);
        statusEl.id = "contactStatusFilter";
        statusEl.value = "INVITED";
        filterGroup.appendChild(levelEl);
        filterGroup.appendChild(statusEl);
        listPanel.appendChild(countInfo);
        listPanel.appendChild(contactList);
        doc.body.appendChild(filterGroup);
        doc.body.appendChild(listPanel);

        const apiCalls = [];
        const statusMessages = [];
        const fetchCalls = [];
        const state = {
            contacts: [
                { orcidId: "0000-0001", contactId: 1, displayName: "Expert One" },
                { orcidId: "0000-0002", contactId: 2, displayName: "Expert Two" }
            ],
            contactsTotalHits: 60
        };

        const sliceStart = CONTACT_DETAILS_JS.indexOf("// 序号徽章");
        const sliceEnd = CONTACT_DETAILS_JS.lastIndexOf("}");
        const exportSlice = CONTACT_DETAILS_JS.slice(sliceStart, sliceEnd);

        const sandbox = {
            document: doc,
            contextPath: "/talent",
            URLSearchParams,
            state,
            escapeHtml: (s) => String(s == null ? "" : s),
            showStatus: (msg, type) => statusMessages.push({ msg, type }),
            expertTypeActiveValues: () => [],
            renderContactListItems: () => {
                contactList.children = state.contacts.map((c) => {
                    const row = makeDomNode("div", doc);
                    row.className = "list-item expert-list-item";
                    row.setAttribute("data-orcid", c.orcidId);
                    const cb = makeDomNode("input", doc);
                    cb.className = "expert-select-cb";
                    cb.setAttribute("data-orcid", c.orcidId);
                    const title = makeDomNode("div", doc);
                    title.className = "list-item-title expert-title";
                    title.textContent = c.displayName;
                    row.appendChild(cb);
                    row.appendChild(title);
                    return row;
                });
            },
            mountExpertManualProfile: () => null,
            loadContactDetail: async () => {},
            showExpertDetail: async () => {},
            beginContactDetailPresentation: () => 1,
            URL: { createObjectURL: () => "blob:test", revokeObjectURL() {} },
            fetch: async (url, opts) => {
                fetchCalls.push({ url, opts });
                return {
                    ok: true,
                    headers: { get: () => 'attachment; filename="test.xlsx"' },
                    blob: async () => ({})
                };
            },
            api: async (url, opts) => {
                apiCalls.push({ url, opts });
                if (url.startsWith("/api/experts/export/matching-experts")) {
                    const items = Array.from({ length: 60 }, (_, i) => ({
                        expertId: `0000-${String(i + 1).padStart(4, "0")}`,
                        contactId: i + 1,
                        displayName: `Expert ${i + 1}`
                    }));
                    return { totalCount: 60, items };
                }
                if (url === "/api/experts/serial-numbers/batch-query") {
                    return { serialNumbers: { "0000-0001": "A2000" } };
                }
                if (url === "/api/experts/export/excel/preflight") {
                    return {
                        totalSelected: 60,
                        existingSerialCount: 59,
                        willAutoAssignCount: 0,
                        missingSerialExperts: [
                            { expertId: "0000-0060", contactId: 60, displayName: "No Country", reason: "来源国家未填写" }
                        ]
                    };
                }
                return {};
            }
        };

        const flush = async () => {
            for (let i = 0; i < 6; i += 1) {
                await new Promise((r) => setImmediate(r));
            }
        };

        vm.runInNewContext(exportSlice, sandbox);
        sandbox.renderContactListItems();
        await flush();

        assert.ok(doc.getElementById("fpExportBar"), "export bar must mount");
        assert.strictEqual(doc.getElementById("fpSelectAllMatchingBtn").textContent, "全选全部 (60)");

        const badge = contactList.children[0].querySelector("[data-list-serial]");
        assert.ok(badge && badge.textContent === "A2000", "list row should show A2000 badge");

        doc.getElementById("fpSelectAllMatchingBtn").click();
        await flush();
        assert.deepStrictEqual(statusMessages.filter((s) => s.type === "error"), []);
        assert.strictEqual(doc.getElementById("fpExportSelectedCount").textContent, "已选 60 人");
        assert.strictEqual(contactList.children[0].querySelector(".expert-select-cb").checked, true);

        doc.getElementById("fpExportExcelBtn").click();
        await flush();
        const dialog = doc.body.children.find((el) => el.tagName === "DIALOG");
        assert.ok(dialog && dialog.open === true, "preflight dialog must open");
        assert.ok(dialog.innerHTML.includes("忽略未有序号专家，继续导出"));

        dialog.querySelector("form").dispatchEvent({ type: "submit", preventDefault() {} });
        await flush();
        assert.strictEqual(fetchCalls.length, 1);
        assert.strictEqual(fetchCalls[0].url, "/talent/api/experts/export/excel");
        assert.strictEqual(JSON.parse(fetchCalls[0].opts.body).ignoreMissingSerial, true);
        assert.strictEqual(dialog.open, false);

        filterGroup.dispatchEvent({ type: "change", target: statusEl });
        assert.strictEqual(doc.getElementById("fpExportSelectedCount").textContent, "已选 0 人");
    });
});
