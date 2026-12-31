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
        style: {
            setProperty(k, v) { this[k] = String(v); },
            getPropertyValue(k) { return this[k] || ""; }
        },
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
        insertBefore(child, ref) {
            if (child.parentNode) {
                child.parentNode.children = child.parentNode.children.filter((c) => c !== child);
            }
            child.parentNode = this;
            const idx = ref ? this.children.indexOf(ref) : -1;
            if (idx >= 0) this.children.splice(idx, 0, child);
            else this.children.push(child);
            return child;
        },
        before(sibling) {
            if (!this.parentNode) return;
            this.parentNode.insertBefore(sibling, this);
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
                if (matchesSimple(cur, sel)) return cur;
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
            "fpExportMenuBtn",
            "fpExportMenu",
            "fpExportExcelBtn",
            "fpExportCvBtn",
            "fpExportPubPatentBtn",
            "/api/experts/export/matching-experts",
            "/api/experts/serial-numbers/batch-query",
            "/api/experts/serial-numbers",
            "/api/experts/export/excel/preflight",
            "/api/experts/export/excel",
            "/api/experts/export/desensitized-cv/preflight",
            "/api/experts/export/desensitized-cv",
            "/api/experts/export/publication-patent/preflight",
            "/api/experts/export/publication-patent",
            "/api/experts/export/jobs",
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

        const viewContacts = makeDomNode("section", doc);
        viewContacts.id = "view-contacts";
        const toolbar = makeDomNode("div", doc);
        toolbar.className = "toolbar contacts-toolbar";
        const clearBtn = makeDomNode("button", doc);
        clearBtn.id = "contactClearFiltersBtn";
        const actionsGroup = makeDomNode("div", doc);
        actionsGroup.className = "toolbar-group toolbar-actions";
        toolbar.appendChild(clearBtn);
        toolbar.appendChild(actionsGroup);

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
        viewContacts.appendChild(toolbar);
        viewContacts.appendChild(filterGroup);
        viewContacts.appendChild(listPanel);
        doc.body.appendChild(viewContacts);
        doc.querySelector = (sel) => doc.body.querySelector(sel);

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
                if (url === "/api/experts/export/publication-patent/preflight") {
                    return {
                        totalSelected: 60,
                        readyExpertCount: 60,
                        readyFileCount: 60,
                        willAutoAssignCount: 0,
                        skippedExperts: []
                    };
                }
                if (url === "/api/experts/export/jobs") {
                    const body = JSON.parse(opts.body);
                    return {
                        jobId: `job-${body.type.toLowerCase()}`,
                        type: body.type,
                        status: "PROCESSING",
                        phaseLabel: body.type === "EXCEL" ? "正在生成专家总表" : "正在打包论文专利清单",
                        processedCount: 30,
                        totalCount: 60,
                        percent: 50,
                        currentItem: "A2000 Expert 1"
                    };
                }
                if (url.startsWith("/api/experts/export/jobs/")) {
                    const isPub = url.includes("publication_patent");
                    return {
                        jobId: url.split("/").pop(),
                        type: isPub ? "PUBLICATION_PATENT" : "EXCEL",
                        status: "COMPLETED",
                        phaseLabel: "打包完成，准备下载",
                        processedCount: 60,
                        totalCount: 60,
                        percent: 100,
                        fileName: isPub ? "论文专利清单_20261230.zip" : "专家总表_20261230.xlsx",
                        fileSize: 2048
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
        assert.strictEqual(doc.getElementById("fpExportBar").parentNode, toolbar, "export bar must mount inside top contacts toolbar");
        assert.strictEqual(doc.getElementById("fpSelectAllMatchingBtn").textContent, "全选全部 (60)");

        const badge = contactList.children[0].querySelector("[data-list-serial]");
        assert.ok(badge && badge.textContent === "A2000", "list row should show A2000 badge");

        doc.getElementById("fpSelectAllMatchingBtn").click();
        await flush();
        assert.deepStrictEqual(statusMessages.filter((s) => s.type === "error"), []);
        assert.strictEqual(doc.getElementById("fpExportSelectedCount").textContent, "已选 60 人");
        assert.strictEqual(contactList.children[0].querySelector(".expert-select-cb").checked, true);

        const menuBtn = doc.getElementById("fpExportMenuBtn");
        const menuEl = doc.getElementById("fpExportMenu");
        assert.ok(menuBtn && menuEl && menuEl.hidden === true, "unified export dropdown must start closed");
        menuBtn.dispatchEvent({ type: "click", stopPropagation() {} });
        assert.strictEqual(menuEl.hidden, false, "clicking export dropdown opens menu");

        doc.getElementById("fpExportExcelBtn").click();
        await flush();
        assert.strictEqual(menuEl.hidden, true, "selecting an export option closes menu");
        const dialog = doc.body.children.find((el) => el.tagName === "DIALOG");
        assert.ok(dialog && dialog.open === true, "preflight dialog must open");
        assert.ok(dialog.innerHTML.includes("忽略未有序号专家，继续导出"));

        dialog.querySelector("form").dispatchEvent({ type: "submit", preventDefault() {} });
        await flush();
        assert.strictEqual(dialog.open, false);
        const jobCreateCall = apiCalls.find((c) => c.url === "/api/experts/export/jobs");
        assert.ok(jobCreateCall, "must create async export job");
        assert.strictEqual(JSON.parse(jobCreateCall.opts.body).type, "EXCEL");
        assert.strictEqual(JSON.parse(jobCreateCall.opts.body).ignoreMissingSerial, true);
        assert.strictEqual(fetchCalls.length, 1);
        assert.strictEqual(fetchCalls[0].url, "/talent/api/experts/export/jobs/job-excel/download");
        assert.strictEqual(fetchCalls[0].opts.method, "GET");

        const progressDialog = doc.body.children.find((el) => el.tagName === "DIALOG" && el.className.includes("fp-export-progress-dialog"));
        assert.ok(progressDialog && progressDialog.open === true, "export progress dialog must remain open showing completion");
        assert.strictEqual(progressDialog.querySelector("[data-exp-pct]").textContent, "100%");
        assert.strictEqual(progressDialog.querySelector("[data-exp-redownload]").hidden, false, "re-download button must appear on completion");
        progressDialog.querySelector("[data-exp-done]").click();

        doc.getElementById("fpExportPubPatentBtn").click();
        await flush();
        assert.ok(apiCalls.some((c) => c.url === "/api/experts/export/publication-patent/preflight"), "must call publication-patent preflight");
        assert.strictEqual(fetchCalls.length, 2);
        assert.strictEqual(fetchCalls[1].url, "/talent/api/experts/export/jobs/job-publication_patent/download");

        filterGroup.dispatchEvent({ type: "change", target: statusEl });
        assert.strictEqual(doc.getElementById("fpExportSelectedCount").textContent, "已选 0 人");
    });

    it("quick search filters by email/serial and opens cross-page CandidateResponse by contactId", async () => {
        assert.ok(APP_JS.includes('data-email="${escapeHtml(contact.email || "")}"'), "list row must carry data-email");
        assert.ok(APP_JS.includes("const cid = item.contactId ?? item.id"), "dropdown must read item.contactId");
        assert.ok(APP_JS.includes("/api/experts/serial-numbers/lookup?serialCode="), "quick search must support cross-page serial lookup");

        const fnStart = APP_JS.indexOf("let contactQuickSearchTimer = null;");
        const fnEnd = APP_JS.indexOf("function renderTagPieChart(");
        const searchSlice = APP_JS.slice(fnStart, fnEnd);

        const doc = makeDomNode("document", null);
        doc.body = makeDomNode("body", doc);
        doc.appendChild(doc.body);
        const wrap = makeDomNode("div", doc);
        wrap.className = "contact-quick-search-wrap";
        const input = makeDomNode("input", doc);
        input.id = "contactQuickSearch";
        const dropdown = makeDomNode("div", doc);
        dropdown.id = "contactQuickSearchDropdown";
        dropdown.hidden = true;
        wrap.appendChild(input);
        wrap.appendChild(dropdown);
        const countInfo = makeDomNode("div", doc);
        countInfo.id = "contactCountInfo";
        const contactList = makeDomNode("div", doc);
        contactList.id = "contactList";

        const row1 = makeDomNode("div", doc);
        row1.className = "list-item expert-list-item";
        row1.setAttribute("data-orcid", "0000-0001");
        row1.setAttribute("data-contact-id", "11");
        row1.setAttribute("data-email", "alice@uni.de");
        row1.setAttribute("data-serial", "E2016");
        row1.textContent = "Alice Smith";
        const row2 = makeDomNode("div", doc);
        row2.className = "list-item expert-list-item";
        row2.setAttribute("data-orcid", "0000-0002");
        row2.setAttribute("data-contact-id", "22");
        row2.setAttribute("data-email", "bob@mit.edu");
        row2.setAttribute("data-serial", "N2000");
        row2.textContent = "Bob Tan";
        contactList.appendChild(row1);
        contactList.appendChild(row2);
        doc.body.appendChild(wrap);
        doc.body.appendChild(countInfo);
        doc.body.appendChild(contactList);

        const openedContacts = [];
        let scheduledFn = null;
        const sandbox = {
            document: doc,
            window: {
                setTimeout: (fn) => { scheduledFn = fn; return 1; },
                clearTimeout: () => {}
            },
            CSS: { escape: (s) => s },
            $: (sel) => {
                if (sel.startsWith("#")) {
                    const target = sel.slice(1);
                    const stack = [...doc.body.children];
                    while (stack.length) {
                        const n = stack.shift();
                        if (n.id === target) return n;
                        stack.push(...n.children);
                    }
                    return null;
                }
                return doc.body.querySelector(sel);
            },
            state: {
                contacts: [
                    { orcidId: "0000-0001", contactId: 11, displayName: "Alice Smith", email: "alice@uni.de" },
                    { orcidId: "0000-0002", contactId: 22, displayName: "Bob Tan", email: "bob@mit.edu" }
                ],
                contactsTotalHits: 2
            },
            escapeHtml: (s) => String(s == null ? "" : s),
            showStatus: () => {},
            loadContacts: async () => {},
            openContactInList: async (cid) => { openedContacts.push(cid); },
            showExpertDetail: () => {},
            beginContactDetailPresentation: () => 1,
            api: async (url) => {
                if (url.includes("/api/mail/unmatched-inbound/search-contacts")) {
                    return [{ contactId: 99, orcidId: "0000-0099", expertName: "Cross Page", expertEmail: "cross@example.org" }];
                }
                return null;
            }
        };

        vm.runInNewContext(searchSlice, sandbox);
        sandbox.bindContactQuickSearch(() => {});

        input.value = "alice@uni.de";
        input.dispatchEvent({ type: "input" });
        assert.strictEqual(row1.hidden, false);
        assert.strictEqual(row2.hidden, true);

        input.value = "N2000";
        input.dispatchEvent({ type: "input" });
        assert.strictEqual(row1.hidden, true);
        assert.strictEqual(row2.hidden, false);

        assert.ok(typeof scheduledFn === "function");
        await scheduledFn();
        assert.strictEqual(dropdown.hidden, false);
        const dropBtn = dropdown.querySelector(".contact-quick-search-item");
        assert.ok(dropBtn, "cross-page dropdown item should render");
        assert.strictEqual(dropBtn.getAttribute("data-quick-contact-id"), "99");
        dropdown.dispatchEvent({ type: "click", target: dropBtn });
        assert.deepStrictEqual(openedContacts, [99]);
    });

    it("attaches searchable country comboboxes for sourceCountry and nationality inside identity editor", async () => {
        const doc = makeDomNode("document", null);
        doc.body = makeDomNode("body", doc);
        doc.appendChild(doc.body);
        doc.createElement = (tag) => makeDomNode(tag, doc);
        doc.getElementById = () => null;
        doc.querySelector = (sel) => doc.body.querySelector(sel);
        doc.querySelectorAll = (sel) => doc.body.querySelectorAll(sel);

        const host = makeDomNode("div", doc);
        const dialog = makeDomNode("dialog", doc);
        dialog.className = "em-upload-dialog ec-editor";
        dialog.setAttribute("data-ec-editor", "identity");
        const scLabel = makeDomNode("label", doc);
        const scInput = makeDomNode("input", doc);
        scInput.setAttribute("name", "sourceCountry");
        scLabel.appendChild(scInput);
        const natLabel = makeDomNode("label", doc);
        const natInput = makeDomNode("input", doc);
        natInput.setAttribute("name", "nationality");
        natLabel.appendChild(natInput);
        dialog.appendChild(scLabel);
        dialog.appendChild(natLabel);
        host.appendChild(dialog);
        doc.body.appendChild(host);

        const sliceStart = CONTACT_DETAILS_JS.indexOf("// 序号徽章");
        const sliceEnd = CONTACT_DETAILS_JS.lastIndexOf("}");
        const exportSlice = CONTACT_DETAILS_JS.slice(sliceStart, sliceEnd);

        const sandbox = {
            document: doc,
            Event: function (type) { this.type = type; },
            URLSearchParams,
            state: { contacts: [], contactsTotalHits: 0 },
            escapeHtml: (s) => String(s == null ? "" : s),
            showStatus: () => {},
            expertTypeActiveValues: () => [],
            renderContactListItems: () => {},
            mountExpertManualProfile: () => ({ host, delegated: true, expertId: "0000-0001", isStale: () => false }),
            loadContactDetail: async () => {},
            showExpertDetail: async () => {},
            beginContactDetailPresentation: () => 1,
            api: async (url) => {
                if (url === "/api/mail/contact-locations/countries") {
                    return { countries: [{ code: "DE", labelZh: "德国" }, { code: "TR", labelZh: "土耳其" }] };
                }
                return {};
            }
        };

        vm.runInNewContext(exportSlice, sandbox);
        sandbox.mountExpertManualProfile(host, {});

        scInput.value = "turkey";
        scInput.dispatchEvent({ type: "input" });
        await new Promise((r) => setImmediate(r));
        const scDropdown = scLabel.querySelector(".fp-country-dropdown");
        assert.ok(scDropdown && scDropdown.hidden === false, "sourceCountry dropdown must open on search");
        assert.ok(scDropdown.innerHTML.includes("土耳其（伊斯坦布尔欧洲侧）"), "sourceCountry must offer Turkish Europe option");

        const optBtn = scDropdown.querySelectorAll(".fp-country-option").find((b) => scDropdown.innerHTML.includes("土耳其（伊斯坦布尔欧洲侧）") && b.getAttribute("data-country-idx") === "1");
        assert.ok(optBtn, "Europe option button must exist");
        scDropdown.dispatchEvent({ type: "click", target: optBtn });
        assert.strictEqual(scInput.value, "土耳其（伊斯坦布尔欧洲侧）");
        assert.strictEqual(scDropdown.hidden, true);

        natInput.value = "DE";
        natInput.dispatchEvent({ type: "input" });
        await new Promise((r) => setImmediate(r));
        const natDropdown = natLabel.querySelector(".fp-country-dropdown");
        assert.ok(natDropdown && natDropdown.hidden === false && natDropdown.innerHTML.includes("德国"), "nationality must filter by ISO code DE -> 德国");
    });

    it("defaults contacts view to full-width list, expands detail on expert click, toggles split/single by icon, and hides width presets", () => {
        assert.ok(CONTACT_DETAILS_CSS.includes("#view-contacts .contacts-list-panel .layout-preset-group{display:none!important}"), "left preset buttons must be hidden");
        assert.ok(CONTACT_DETAILS_CSS.includes("#view-contacts .contacts-layout.is-detail-hidden .fp-wide-summary{display:grid"), "full-width list must show extra summary grid");
        assert.ok(CONTACT_DETAILS_CSS.includes("#view-contacts .contacts-layout.is-detail-hidden .fp-wide-cell-span{grid-column:1 / -1}"), "wide summary china connections cell must span full width");
        assert.ok(CONTACT_DETAILS_JS.includes("data-wide-china") && CONTACT_DETAILS_JS.includes("data-list-china"), "contact list must render chinaConnections in both wide and compact modes");
        assert.ok(CONTACT_DETAILS_CSS.includes("#view-contacts .fp-wide-summary{display:none}"), "split mode must hide wide-only summary");
        assert.ok(CONTACT_DETAILS_CSS.includes(".fp-serial-badge{") && CONTACT_DETAILS_CSS.includes("white-space:nowrap"), "serial badge must never wrap across lines");

        const doc = makeDomNode("document", null);
        doc.body = makeDomNode("body", doc);
        doc.appendChild(doc.body);
        doc.createElement = (tag) => makeDomNode(tag, doc);
        const classes = new Set();
        const layout = makeDomNode("div", doc);
        layout.className = "split-layout contacts-layout";
        layout.classList = {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
            contains: (c) => classes.has(c),
            toggle: (c, force) => {
                const next = force === undefined ? !classes.has(c) : Boolean(force);
                if (next) classes.add(c); else classes.delete(c);
                return next;
            }
        };
        const toggleBtn = makeDomNode("button", doc);
        toggleBtn.id = "toggleContactsListBtn";
        const headActions = makeDomNode("div", doc);
        headActions.id = "contactHeadActions";
        layout.appendChild(toggleBtn);
        layout.appendChild(headActions);
        doc.body.appendChild(layout);
        doc.getElementById = (id) => (id === "toggleContactsListBtn" ? toggleBtn : (id === "contactHeadActions" ? headActions : null));
        doc.querySelector = (sel) => (sel.includes(".contacts-layout") ? layout : null);
        doc.querySelectorAll = () => [];

        const sliceStart = CONTACT_DETAILS_JS.indexOf("// 序号徽章");
        const sliceEnd = CONTACT_DETAILS_JS.lastIndexOf("}");
        const exportSlice = CONTACT_DETAILS_JS.slice(sliceStart, sliceEnd);

        const sandbox = {
            document: doc,
            window: { innerWidth: 1440 },
            URLSearchParams,
            state: { contacts: [], contactsTotalHits: 0, selectedExpertOrcid: null },
            escapeHtml: (s) => String(s == null ? "" : s),
            showStatus: () => {},
            expertTypeActiveValues: () => [],
            renderContactListItems: () => {},
            mountExpertManualProfile: () => null,
            loadContactDetail: async () => {},
            showExpertDetail: async () => {},
            beginContactDetailPresentation: () => 1,
            scrollBackToContactsList: () => {},
            isMobileCoreViewport: () => false,
            api: async () => ({})
        };

        vm.runInNewContext(exportSlice, sandbox);
        // 1. Default startup: list-only full width
        assert.ok(classes.has("is-detail-hidden"), "should start in full-width list-only mode");
        assert.ok(!classes.has("is-list-collapsed"), "should not start collapsed");
        assert.ok(toggleBtn.innerHTML.includes("<svg"), "toggle button should render an SVG icon");

        // 2. Click an expert -> opens expanded detail-only mode
        sandbox.beginContactDetailPresentation();
        assert.ok(!classes.has("is-detail-hidden"), "detail should become visible");
        assert.ok(classes.has("is-list-collapsed"), "opening expert from list-only should expand detail full-width");
        assert.strictEqual(toggleBtn.getAttribute("aria-label"), "切换为分栏展示");

        // 3. Click icon toggle -> switch to split mode (list + detail)
        toggleBtn.click();
        assert.ok(!classes.has("is-detail-hidden"));
        assert.ok(!classes.has("is-list-collapsed"), "icon click should switch to split view");
        assert.strictEqual(toggleBtn.getAttribute("aria-label"), "仅展示右侧详情");

        // 4. Selecting another expert while in split mode stays in split mode
        sandbox.beginContactDetailPresentation();
        assert.ok(!classes.has("is-list-collapsed"), "switching expert while in split mode must stay in split mode");

        // 5. Click icon toggle again -> single detail mode; click back -> full-width list mode
        toggleBtn.click();
        assert.ok(classes.has("is-list-collapsed"));
        sandbox.scrollBackToContactsList();
        assert.ok(classes.has("is-detail-hidden"), "back button should return to full-width list-only mode");
        assert.ok(!classes.has("is-list-collapsed"));
    });

    it("hides unassigned serial pill on CANDIDATE experts, shows it on APPLICATION+INVITED, and supports horizontal push-slide & drag resizer", async () => {
        assert.ok(CONTACT_DETAILS_CSS.includes("margin-left:-100%"), "detail-only state must horizontally push list off-screen left");
        assert.ok(CONTACT_DETAILS_CSS.includes("--fp-split-left"), "split state must bind horizontal flex-basis to --fp-split-left");
        assert.ok(CONTACT_DETAILS_CSS.includes("--fp-slide-dur:560ms"), "horizontal slide duration should be slowed to 560ms");
        assert.ok(!CONTACT_DETAILS_CSS.includes(".contacts-layout.is-list-collapsed) .contacts-toolbar"), "top contacts toolbar must stay visible while sliding horizontally");
        assert.ok(CONTACT_DETAILS_CSS.includes("#view-contacts .fp-export-check{display:inline-flex;flex-direction:row;"), "select-page checkbox label must stay horizontal");
        assert.ok(CONTACT_DETAILS_CSS.includes('#view-contacts .fp-export-check input[type="checkbox"]{width:15px;height:15px;min-width:15px;min-height:15px'), "toolbar checkbox must override .toolbar input 120px/32px sizing");
        assert.ok(CONTACT_DETAILS_CSS.includes("#view-contacts .fp-profile>.ec-section>.ec-heading{display:none}"), "duplicate inner section header must be hidden");
        assert.ok(CONTACT_DETAILS_JS.includes("data-fp-nav-edit"), "unified profile nav must expose proxy edit button");

        const doc = makeDomNode("document", null);
        doc.body = makeDomNode("body", doc);
        doc.appendChild(doc.body);
        doc.createElement = (tag) => makeDomNode(tag, doc);
        const classes = new Set();
        const layout = makeDomNode("div", doc);
        layout.className = "split-layout contacts-layout";
        layout.getBoundingClientRect = () => ({ left: 0, width: 1200 });
        layout.classList = {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
            contains: (c) => classes.has(c),
            toggle: (c, force) => {
                const next = force === undefined ? !classes.has(c) : Boolean(force);
                if (next) classes.add(c); else classes.delete(c);
                return next;
            }
        };
        const resizer = makeDomNode("div", doc);
        resizer.id = "contactsLayoutResizer";
        layout.appendChild(resizer);
        doc.body.appendChild(layout);

        const buildDetailHost = () => {
            const detailRoot = makeDomNode("div", doc);
            const header = makeDomNode("div", doc);
            header.className = "expert-profile-header";
            const info = makeDomNode("div", doc);
            info.className = "expert-header-info";
            const h2 = makeDomNode("h2", doc);
            h2.textContent = "Test Expert";
            info.appendChild(h2);
            header.appendChild(info);
            detailRoot.appendChild(header);
            doc.body.appendChild(detailRoot);
            return detailRoot;
        };

        doc.getElementById = (id) => (id === "contactsLayoutResizer" ? resizer : null);
        doc.querySelector = (sel) => (sel.includes(".contacts-layout") ? layout : doc.body.querySelector(sel));
        doc.querySelectorAll = (sel) => doc.body.querySelectorAll(sel);

        const sliceStart = CONTACT_DETAILS_JS.indexOf("// 序号徽章");
        const sliceEnd = CONTACT_DETAILS_JS.lastIndexOf("}");
        const exportSlice = CONTACT_DETAILS_JS.slice(sliceStart, sliceEnd);

        let currentSession = null;
        const sandbox = {
            document: doc,
            window: { innerWidth: 1440 },
            localStorage: { getItem: () => "440" },
            URLSearchParams,
            state: {
                contacts: [
                    { orcidId: "0000-cand", indexLevel: "CANDIDATE", operatorStatus: "" },
                    { orcidId: "0000-inv", contactId: 77, indexLevel: "APPLICATION", operatorStatus: "INVITED" }
                ],
                contactsTotalHits: 2,
                selectedExpertOrcid: null
            },
            escapeHtml: (s) => String(s == null ? "" : s),
            showStatus: () => {},
            expertTypeActiveValues: () => [],
            renderContactListItems: () => {},
            mountExpertManualProfile: () => currentSession,
            loadContactDetail: async () => {},
            showExpertDetail: async () => {},
            beginContactDetailPresentation: () => 1,
            api: async (url) => {
                if (url === "/api/experts/serial-numbers/batch-query") {
                    return { serialNumbers: {} };
                }
                return {};
            }
        };

        vm.runInNewContext(exportSlice, sandbox);
        assert.strictEqual(layout.style["--fp-split-left"], "440px", "initial --fp-split-left should load saved width");

        // Dragging resizer updates --fp-split-left with .is-resizing class
        resizer.dispatchEvent({ type: "pointerdown" });
        assert.ok(classes.has("is-resizing"), "pointerdown must disable transition lag via is-resizing");
        resizer.dispatchEvent({ type: "pointermove", clientX: 520 });
        assert.strictEqual(layout.style["--fp-split-left"], "520px", "pointermove must update --fp-split-left live");
        resizer.dispatchEvent({ type: "pointerup" });
        assert.ok(!classes.has("is-resizing"), "pointerup must restore smooth transitions");

        // CANDIDATE expert without serial must hide pill
        const candRoot = buildDetailHost();
        currentSession = { host: candRoot, delegated: false, expertId: "0000-cand", level: "CANDIDATE", contactId: "", isStale: () => false };
        sandbox.mountExpertManualProfile(candRoot, {});
        await new Promise((r) => setImmediate(r));
        const candPill = candRoot.querySelector('[data-role="fp-serial-bar"]');
        assert.ok(candPill && candPill.hidden === true, "CANDIDATE expert without serial must hide serial pill");

        // APPLICATION + INVITED expert without serial must show unassigned pill
        const invRoot = buildDetailHost();
        currentSession = { host: invRoot, delegated: false, expertId: "0000-inv", level: "APPLICATION", contactId: "77", isStale: () => false };
        sandbox.mountExpertManualProfile(invRoot, {});
        await new Promise((r) => setImmediate(r));
        const invPill = invRoot.querySelector('[data-role="fp-serial-bar"]');
        assert.ok(invPill && invPill.hidden === false, "APPLICATION+INVITED expert must show editable serial pill");
    });
});
