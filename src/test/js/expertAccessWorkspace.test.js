"use strict";

const fs = require("fs");
const path = require("path");
const vm = require("vm");
const assert = require("node:assert/strict");
const { test } = require("node:test");
const ROOT = path.join(__dirname, "../../main/resources/static");
const fixtureSource = fs.readFileSync(path.join(__dirname, "mailboxChatBehavior.test.js"), "utf8");
const fixture = { require, __dirname, console, setImmediate, URL, URLSearchParams };
vm.createContext(fixture);
vm.runInContext(fixtureSource.slice(0, fixtureSource.indexOf('describe("mailbox chat mount')) + `
MiniElement.prototype.replaceChildren = function(...nodes) {
    [...this.childNodes].forEach(node => this.removeChild(node));
    nodes.forEach(node => this.appendChild(node));
};
MiniElement.prototype.replaceChild = function(node, old) {
    this.insertBefore(node, old); this.removeChild(old); return old;
};
globalThis.tools = { createChatSandbox, createDom, expertA, expertB, messagesA, contactA,
    MiniEvent, click, inputEvent, changeEvent, flush, extractFn };
`, fixture);
const tools = fixture.tools;
const readerSource = fs.readFileSync(path.join(ROOT, "mailbox-readonly.js"), "utf8");
const appSource = fs.readFileSync(path.join(ROOT, "app.js"), "utf8");

async function workspace(options = {}) {
    const levels = { 1: "FULL", 2: "READ" };
    const rows = [tools.expertA(), tools.expertB()];
    const review = { id: 41, contactId: 1, ownerUsername: "user1", state: "APPROVED", version: 2,
        subject: "Approved immutable review", html: "<p>Approved review body</p>", text: "Approved review body", commentCount: 0,
        sendStatus: "NOT_SENT", deleted: false };
    const ctx = tools.createChatSandbox({
        clock: options.clock, performance: options.performance,
        authMe: { authenticated: true, username: "user1" }, contact: tools.contactA(),
        route: (url, method, body, entry, next) => {
            if (options.route) {
                const result = options.route(url, method, body);
                if (result !== undefined) return result;
            }
            if (url.startsWith("/api/mail/mailbox/conversations?")) {
                const q = new URLSearchParams(url.split("?")[1]);
                const pending = q.get("pendingOnly") === "true";
                return { items: (pending ? rows.slice(0, 1) : rows).map(row => ({ ...row, accessLevel: levels[row.contactId] })),
                    total: pending ? 1 : 2 };
            }
            const access = url.match(/conversations\/([12])\/access$/);
            if (access) return { accessLevel: levels[access[1]] };
            const messages = url.match(/conversations\/([12])\/messages/);
            if (messages) return { ...tools.messagesA(), accessLevel: levels[messages[1]] };
            if (url.startsWith("/api/mail/mailbox/review-drafts?")) return { items: [review], total: 1 };
            if (url === "/api/mail/mailbox/review-drafts/41") return review;
            if (url.startsWith("/api/mail/mailbox/review-drafts/41/events")) return [];
            return next(url, method, body);
        }
    });
    const dom = tools.createDom();
    ctx.sandbox.document = dom.doc;
    ctx.sandbox.AbortController = AbortController;
    vm.runInContext(tools.extractFn("isMailReadOnlyRequestAllowed", appSource), ctx.sandbox);
    const transport = ctx.sandbox.api;
    const rejected = [];
    ctx.sandbox.api = (url, opts) => {
        if (!ctx.sandbox.isMailReadOnlyRequestAllowed(url, opts)) {
            rejected.push(url);
            return Promise.reject(Object.assign(new Error("frontend forbidden"), { status: 403 }));
        }
        return transport(url, opts);
    };
    vm.runInContext(readerSource, ctx.sandbox);
    const handle = ctx.sandbox.MailboxReadOnly.mount(dom.host, { api: ctx.sandbox.api, sessionUser: { username: "user1" } });
    await tools.flush();
    const choose = async id => {
        tools.click(dom.host.querySelector(`[data-action="select-expert"][data-contact-id="${id}"]`));
        await tools.flush();
    };
    return { ...ctx, ...dom, handle, levels, rejected, choose };
}

const writable = h => h.host.querySelector('[data-role="mc-editor"][contenteditable="true"]');

test("READ/FULL switches use the real shared editor and exact request gate without admin bootstrap", async () => {
    const h = await workspace();
    await h.choose(1);
    assert.ok(writable(h));
    assert.equal(h.host.querySelectorAll('[data-role="manual-compose"]').length, 1);
    assert.equal(h.host.querySelector('[data-role="review-compose"]'), null);
    assert.ok(h.host.querySelector('[data-role="delegated-conversation"] .mc-identity').textContent.includes("a@example.edu"));
    writable(h).innerText = "Only A manual content";
    tools.inputEvent(writable(h));
    const countsBefore = h.calls.api.filter(call => call.url.includes("draftsOnly=true")).length;
    await h.handle.flushDrafts();
    await tools.flush();
    assert.ok(h.calls.api.some(call => call.method === "PUT" && call.url.includes("/drafts/target?contactId=1")));
    assert.ok(h.calls.api.filter(call => call.url.includes("draftsOnly=true")).length > countsBefore,
        "saved ordinary draft refreshes the outer draft tab count");
    await h.choose(2);
    assert.equal(writable(h), null);
    assert.equal(h.host.querySelector('[data-role="delegated-conversation"]'), null);
    assert.ok(h.host.querySelector('[data-role="review-compose"]'));
    assert.ok(!h.host.textContent.includes("Only A manual content"));
    assert.deepEqual(h.rejected, []);
    assert.ok(!h.calls.api.some(call => /sender-accounts|task-executions|compose-templates|operator-action-logs|read-access|drafts\/summaries/.test(call.url)));
    h.handle.unmount();
});

test("focus and visibility downgrade before restoring controls, logout clears memory", async () => {
    const h = await workspace();
    await h.choose(1);
    assert.ok(writable(h));
    h.levels[1] = "READ";
    h.dispatchGlobal("focus", {});
    assert.ok(writable(h), "focus preserves editor until authority response arrives");
    await tools.flush();
    assert.equal(writable(h), null);
    h.doc.root.dispatchEvent(new tools.MiniEvent("visibilitychange"));
    await tools.flush();
    assert.equal(writable(h), null);
    assert.deepEqual(h.rejected, []);
    h.handle.unmount();
    assert.equal(h.host.textContent, "");
});

test("delayed A FULL authority after selecting B cannot mount a writable conversation", async () => {
    let resolveA;
    const slow = new Promise(resolve => { resolveA = resolve; });
    const h = await workspace({ route: url => url.includes("/conversations/1/messages?") ? slow : undefined });
    await h.choose(1);
    await h.choose(2);
    resolveA({ ...tools.messagesA(), accessLevel: "FULL" });
    await tools.flush();
    assert.equal(writable(h), null);
    assert.equal(h.host.querySelector('[data-role="delegated-conversation"]'), null);
    assert.equal(h.host.querySelector(".mc-identity h2").textContent, "专家B");
    h.handle.unmount();
});

test("FULL uses ordinary drafts and the three original sections, manual open by default", async () => {
    const h = await workspace();
    await h.choose(1);
    assert.equal(h.host.querySelector('[data-role="review-selection"]'), null);
    assert.equal(h.calls.api.filter(call => call.url.includes("review-drafts")).length, 0);
    assert.deepEqual(Array.from(h.host.querySelectorAll('details.mc-section'), node => node.dataset.section), ["workbench", "manual", "logs"]);
    assert.equal(h.host.querySelector('[data-section="manual"]').hasAttribute("open"), true);
    assert.equal(h.host.querySelector('[data-section="workbench"]').hasAttribute("open"), false);
    assert.equal(h.host.querySelector('[data-section="logs"]').hasAttribute("open"), false);
    assert.equal(h.host.querySelector('.mc-subject').hasAttribute("open"), false);
    assert.ok(writable(h));
    assert.ok(h.host.querySelector('[data-action="mc-send-manual"]'));
    assert.ok(h.host.querySelector('.mc-delegated-host'));
    assert.ok(h.host.querySelector('.mc-identity').textContent.includes("可写"));
    tools.click(h.host.querySelector('[data-action="mc-manage-expert"]')); await tools.flush();
    assert.ok(h.doc.root.querySelector('[data-role="status-select"]'));
    assert.ok(h.doc.root.querySelector('[data-role="level-select"]'));
    assert.ok(h.doc.root.querySelector('[data-role="expert-tags"]'));
    assert.equal(h.doc.root.querySelector('[data-role="expert-manual-profile"]'), null);
    h.handle.unmount();
});

test("FULL does not open first mail composition or load sender options without a reply thread", async () => {
    const h = await workspace({ route: url => {
        if (url.startsWith("/api/mail/mailbox/conversations?")) {
            return { items: [tools.expertA({ latestInbound: null, sentCount: 0, accessLevel: "FULL" })], total: 1 };
        }
        if (url.includes("/conversations/1/messages?")) {
            return { items: [], hasMore: false, hasSentOutbound: false, hasInbound: false, accessLevel: "FULL" };
        }
    } });
    await h.choose(1);
    assert.ok(h.host.querySelector('[data-section="manual"]'));
    assert.equal(writable(h), null);
    assert.ok(h.host.textContent.includes("暂无可回复的真实邮件线程"));
    assert.ok(!h.rejected.some(url => url.includes("/initial-")));
    assert.ok(!h.calls.api.some(call => call.url.includes("/initial-")));
    h.handle.unmount();
});

test("personal pending chip is a server expert count, not per-page mail count", async () => {
    const h = await workspace();
    assert.equal(h.host.querySelector('[data-role="reader-pending-experts"]').textContent, "1");
    tools.click(h.host.querySelector('[data-action="reader-pending"]'));
    await tools.flush();
    assert.equal(h.host.querySelector('[data-action="reader-pending"]').getAttribute("aria-pressed"), "true");
    assert.ok(h.calls.api.some(call => call.url === "/api/mail/mailbox/conversations?page=0&size=20&pendingOnly=true"));
    assert.ok(h.host.textContent.includes("1 条待处理"));
    tools.click(h.host.querySelector('[data-action="reader-all"]'));
    await tools.flush();
    assert.equal(h.host.querySelector('[data-action="reader-all"]').getAttribute("aria-pressed"), "true");
    h.handle.unmount();
});

test("delegated expert tag host uses the real mutation helper without global admin reloads", async () => {
    const h = await workspace({ route: url => {
        if (url === "/api/experts/tags/add") return { success: true };
        if (url.startsWith("/api/experts/profile?")) return { found: true, tags: ["Workspace tag"] };
    } });
    h.sandbox.loadContacts = () => { throw new Error("global contact preload"); };
    h.sandbox.loadExpertTagOptions = () => { throw new Error("global tag preload"); };
    h.sandbox.openExpertTagAddDialog = () => Promise.resolve("Workspace tag");
    for (const name of ["fetchExpertTagsFromEs", "refreshExpertTagsFromEs", "mutateExpertTag"]) {
        vm.runInContext(tools.extractFn(name, appSource), h.sandbox);
    }
    await h.choose(1);
    tools.click(h.host.querySelector('[data-action="mc-manage-expert"]'));
    await tools.flush();
    tools.click(h.doc.root.querySelector('[data-action="expert-add-tag-open"]'));
    await tools.flush();
    assert.ok(h.calls.api.some(call => call.url === "/api/experts/tags/add" && call.method === "POST"));
    assert.ok(h.calls.tagEditorUpdates.some(update => update.tags.includes("Workspace tag")));
    assert.equal(h.calls.tagEditorLoadings.at(-1).loading, false);
    assert.deepEqual(h.rejected, []);
    h.handle.unmount();
});

test("tag dialog completing after delegated unmount never mutates the old expert", async () => {
    const h = await workspace();
    let finish;
    h.sandbox.openExpertTagAddDialog = () => new Promise(resolve => { finish = resolve; });
    await h.choose(1);
    tools.click(h.host.querySelector('[data-action="mc-manage-expert"]'));
    await tools.flush();
    tools.click(h.doc.root.querySelector('[data-action="expert-add-tag-open"]'));
    await tools.flush();
    assert.equal(typeof finish, "function");
    h.handle.unmount();
    finish("Too late");
    await tools.flush();
    assert.equal(h.calls.tagMutations.length, 0);
    assert.equal(h.host.textContent, "");
});

function installActualTagDialog(h) {
    const index = fs.readFileSync(path.join(ROOT, "index.html"), "utf8");
    for (const id of ["actionDialog", "actionDialogForm", "actionDialogTitle", "actionDialogBody"]) {
        assert.ok(index.includes(`id="${id}"`), `${id} exists in the production shell`);
    }
    const dialog = h.doc.createElement("dialog");
    dialog.setAttribute("id", "actionDialog");
    dialog.innerHTML = `<form id="actionDialogForm"><h3 id="actionDialogTitle"></h3>
        <div id="actionDialogBody"></div><button type="button" data-action="action-dialog-cancel">Cancel</button>
        <button type="submit">Confirm</button></form>`;
    h.doc.root.appendChild(dialog);
    Object.defineProperty(dialog, "open", { get: () => dialog.hasAttribute("open") });
    h.sandbox.EXPERT_PRESET_TAGS = ["Preset"];
    h.sandbox.expertTagLabels = {};
    h.sandbox.escapeHtml = value => String(value);
    h.sandbox.unmountExpertMaterialsHosts = () => {};
    h.sandbox.meetingCalendarState = { dialog: {} };
    for (const name of ["openExpertTagAddDialog", "openActionDialog", "mcHostReleaseDelegatedContext"]) {
        vm.runInContext(tools.extractFn(name, appSource), h.sandbox);
    }
    return dialog;
}

test("actual delegated tag dialog cancels with its conversation and releases promise, listeners and contents", async () => {
    for (const release of ["focus", "visibility", "switch", "unmount"]) {
        const h = await workspace();
        const dialog = installActualTagDialog(h);
        await h.choose(1);
        tools.click(h.host.querySelector('[data-action="mc-manage-expert"]'));
        await tools.flush();
        const open = h.sandbox.openExpertTagAddDialog;
        let settled = false;
        h.sandbox.openExpertTagAddDialog = (...args) => open(...args).then(value => {
            assert.equal(value, null);
            settled = true;
            return value;
        });
        tools.click(h.doc.root.querySelector('[data-action="expert-add-tag-open"]'));
        await tools.flush();
        assert.equal(dialog.hasAttribute("open"), true);
        const form = h.doc.getElementById("actionDialogForm");
        const cancel = form.querySelector("[data-action='action-dialog-cancel']");
        h.doc.getElementById("expertCustomTag").value = "Private unfinished tag";
        h.levels[1] = "READ";
        if (release === "focus") h.dispatchGlobal("focus", {});
        if (release === "visibility") h.doc.root.dispatchEvent(new tools.MiniEvent("visibilitychange"));
        if (release === "switch") await h.choose(2);
        if (release === "unmount") h.handle.unmount();
        await tools.flush();
        assert.equal(dialog.hasAttribute("open"), false, `${release} closes the owned modal after confirmed loss of permission`);
        await tools.flush();
        assert.equal(settled, true, `${release} resolves the pending tag promise`);
        assert.equal(h.doc.getElementById("actionDialogBody").innerHTML, "");
        assert.equal(h.doc.getElementById("actionDialogTitle").textContent, "");
        assert.equal((form.listeners.get("submit") || []).length, 0);
        assert.equal((cancel.listeners.get("click") || []).length, 0);
        assert.equal((dialog.listeners.get("cancel") || []).length, 0);
        assert.equal((dialog.listeners.get("close") || []).length, 0);
        form.dispatchEvent(new tools.MiniEvent("submit"));
        assert.equal(h.calls.tagMutations.length, 0);
        h.handle.unmount();
    }
});

test("actual tag dialog preserves admin submit and isolates other context releases", async () => {
    const h = await workspace();
    const dialog = installActualTagDialog(h);
    const pending = h.sandbox.openExpertTagAddDialog([], { delegatedContactId: 1 });
    h.sandbox.mcHostReleaseDelegatedContext(2);
    assert.equal(dialog.hasAttribute("open"), true);
    tools.click(h.doc.root.querySelector("[data-action='action-dialog-cancel']"));
    assert.equal(await pending, null);
    const admin = h.sandbox.openExpertTagAddDialog([]);
    h.sandbox.mcHostReleaseDelegatedContext(1);
    assert.equal(dialog.hasAttribute("open"), true, "delegated release must not close the admin modal");
    h.doc.getElementById("expertCustomTag").value = "Admin tag";
    h.doc.getElementById("actionDialogForm").dispatchEvent(new tools.MiniEvent("submit"));
    assert.equal(await admin, "Admin tag");
    assert.equal(dialog.hasAttribute("open"), false);
    h.handle.unmount();
});

test("replacement admin action dialog survives old delegated release and queued native close", async () => {
    const h = await workspace();
    const dialog = installActualTagDialog(h);
    h.sandbox.ACTION_DIALOG_SCHEMAS = { admin: { title: "Admin action", fields: [] } };
    const old = h.sandbox.openExpertTagAddDialog([], { delegatedContactId: 1 });
    const replacement = h.sandbox.openActionDialog("admin");
    assert.equal(await old, null);
    h.sandbox.mcHostReleaseDelegatedContext(1);
    dialog.dispatchEvent(new tools.MiniEvent("close"));
    assert.equal(dialog.open, true);
    assert.equal(h.doc.getElementById("actionDialogTitle").textContent, "Admin action");
    assert.equal(dialog.expertTagSession, undefined);
    tools.click(dialog.querySelector("[data-action='action-dialog-cancel']"));
    assert.equal(await replacement, null);
    const native = h.sandbox.openExpertTagAddDialog([], { delegatedContactId: 1 });
    dialog.dispatchEvent(new tools.MiniEvent("cancel"));
    assert.equal(await native, null);
    assert.equal(dialog.open, false);
    assert.equal(h.doc.getElementById("actionDialogBody").innerHTML, "");
    h.handle.unmount();
});

test("admin tag mutation retains the existing global refresh behavior", async () => {
    const calls = [];
    const context = { URLSearchParams, $: selector => ({ value: selector === "#contactStatusFilter" ? "CONTACTED" : "" }),
        api: async url => url.startsWith("/api/experts/profile?") ? { tags: ["Admin tag"] } : { success: true },
        loadContacts: async () => { calls.push("contacts"); },
        loadExpertTagOptions: async (level, options) => { calls.push({ level, filters: options.filters }); } };
    vm.createContext(context);
    for (const name of ["fetchExpertTagsFromEs", "refreshExpertTagsFromEs", "mutateExpertTag"]) {
        vm.runInContext(tools.extractFn(name, appSource), context);
    }
    assert.deepEqual(Array.from(await context.mutateExpertTag("admin-expert", "CANDIDATE", "Admin tag", "add")), ["Admin tag"]);
    assert.equal(calls[0], "contacts");
    assert.deepEqual(JSON.parse(JSON.stringify(calls[1])), { level: "CANDIDATE", filters: { operatorStatus: "CONTACTED", emailDomain: "", region: "" } });
});

test("precise frontend method/path pairs do not permit global, malformed, or approval endpoints", () => {
    const context = {};
    vm.createContext(context);
    vm.runInContext(tools.extractFn("isMailReadOnlyRequestAllowed", appSource), context);
    const allowed = context.isMailReadOnlyRequestAllowed;
    for (const [method, url] of [
        ["PUT", "/api/mail/mailbox/drafts/target?contactId=1"],
        ["POST", "/api/mail/mailbox/conversations/1/manual-rich-reply"],
        ["PATCH", "/api/experts/manual-profile"],
        ["POST", "/api/meeting-calendar/events"],
        ["POST", "/api/expert-contacts/1/materials/uploads"],
        ["GET", "/api/mail/mailbox/attachments/1/download"]
    ]) assert.equal(allowed(url, { method }), true, method + " " + url);
    for (const url of ["/api/mail/sender-accounts", "/api/task-executions", "/api/experts", "/api/expert-contacts",
        "/api/mail/mailbox/conversations/initial-options", "/api/mail/mailbox/conversations/initial-candidates",
        "/api/mail/mailbox/conversations/external-contacts",
        "/api/mail/mailbox/conversations/1/initial-rich-mail",
        "/api/mail/mailbox/reply-drafts/1", "/api/mail/mailbox/conversations/01/manual-rich-reply",
        "/api/mail/mailbox/conversations/1/manual-rich-reply/", "/api/mail/mailbox/conversations/1/read-access/user1",
        "/api/mail/mailbox/review-drafts/41/approve", "/api/mail/mailbox/review-drafts/41/send"]) {
        for (const method of ["GET", "POST", "PUT", "PATCH", "DELETE"]) assert.equal(allowed(url, { method }), false, method + " " + url);
    }
    assert.equal(allowed("/api/mail/mailbox/conversations/1/manual-rich-reply", { method: "GET" }), false);
    assert.equal(allowed("/api/experts/manual-profile", { method: "POST" }), false);
});

function calendarFixture() {
    const calls = { contacts: 0, create: [], cancel: [], changed: [], close: 0, bind: 0 };
    const fields = Object.fromEntries(Object.entries({
        contactId: "999", startBeijing: "2026-11-01T10:00", endBeijing: "2026-11-01T11:00",
        meetingLink: "", note: "", cancelReason: ""
    }).map(([key, value]) => [key, { value, focus() {} }]));
    const dialog = { showModal() {}, close() { calls.close++; } };
    const context = {
        Promise, Number, Object, String, document: { activeElement: null },
        meetingCalendarState: { dialog: {} }, meetingCalendarDialogEl: () => dialog,
        meetingCalendarFormEl: () => ({ elements: fields }), meetingCalendarField: key => fields[key],
        ensureMeetingCalendarBound: () => { calls.bind++; },
        fillMeetingCalendarDialogFields() {}, setMeetingCalendarDialogError() {}, applyMeetingCalendarDialogMode() {},
        loadMeetingCalendarContacts: () => { calls.contacts++; return Promise.resolve([]); },
        renderMeetingCalendarContactOptions() {}, showStatus() {},
        meetingCalendarEventExpertLabel: () => "Expert A", meetingCalendarIsCancelled: () => false,
        meetingCalendarBeijingTextToInstant: value => new Date(value + "+08:00"), meetingCalendarSafeLink: () => true,
        meetingCalendarCreateEvent: body => { calls.create.push(body); return Promise.resolve({ id: 8 }); },
        meetingCalendarUpdateEvent: () => Promise.resolve({}),
        mcHostMeetingScheduleChanged: id => calls.changed.push(id),
        meetingCalendarFetchExpertEvents: () => Promise.resolve([]),
        meetingCalendarFetchEvent: () => Promise.resolve({ updatedAt: "v2" }),
        meetingCalendarCancelEvent: (id, body) => { calls.cancel.push({ id, body }); return Promise.resolve({}); }
    };
    vm.createContext(context);
    for (const name of ["openMeetingCalendarDialog", "closeMeetingCalendarDialog", "meetingCalendarDialogReadPayload",
        "submitMeetingCalendarDialog", "confirmMeetingCalendarCancel", "mcHostOpenMeetingSchedule"]) {
        vm.runInContext(tools.extractFn(name, appSource), context);
    }
    return { context, calls, fields };
}

test("delegated calendar binds the existing form and ignores the global contact picker on submit", async () => {
    const h = calendarFixture();
    await h.context.mcHostOpenMeetingSchedule(1, { delegated: true, isCurrent: () => true });
    assert.equal(h.calls.bind, 1);
    assert.equal(h.calls.contacts, 0);
    h.context.submitMeetingCalendarDialog();
    await tools.flush();
    assert.equal(h.calls.create.length, 1);
    assert.equal(h.calls.create[0].contactId, 1, "hidden stale global select cannot choose another expert");
    assert.deepEqual(h.calls.changed, [1]);
    assert.equal(h.calls.close, 1);
    const html = fs.readFileSync(path.join(ROOT, "index.html"), "utf8");
    assert.ok(html.includes('id="meetingCalendarForm"'));
    assert.ok(html.includes('data-role="expert-picker"'));
});

test("delegated calendar disables the hidden required contact select and restores it for admin", () => {
    const h = calendarFixture();
    const nodes = new Map();
    const node = selector => {
        if (!nodes.has(selector)) nodes.set(selector, {});
        return nodes.get(selector);
    };
    const dialog = { querySelector: node };
    h.context.meetingCalendarDialogEl = () => dialog;
    h.context.meetingCalendarFormEl = () => ({ querySelector: node });
    h.context.meetingCalendarFieldLabel = node;
    h.context.meetingCalendarSetHidden = (element, hidden) => { element.hidden = hidden; };
    h.context.meetingCalendarDialogTitle = () => "Schedule";
    h.context.refreshMeetingCalendarDialogTimeSummary = () => {};
    h.context.renderMeetingCalendarDialogSourceSummary = () => {};
    vm.runInContext(tools.extractFn("applyMeetingCalendarDialogMode", appSource), h.context);
    h.fields.contactId.value = "";
    h.fields.contactId.required = true;
    h.context.meetingCalendarState.dialog = { mode: "create", delegated: true };
    h.context.applyMeetingCalendarDialogMode();
    assert.equal(h.fields.contactId.disabled, true, "hidden required select must not participate in native form validation");
    assert.equal(node('[data-role="expert-picker"]').hidden, true);
    h.context.meetingCalendarState.dialog.delegated = false;
    h.context.applyMeetingCalendarDialogMode();
    assert.equal(h.fields.contactId.disabled, false);
    assert.equal(node('[data-role="expert-picker"]').hidden, false);
    const html = fs.readFileSync(path.join(ROOT, "index.html"), "utf8");
    assert.match(html, /<select name="contactId" required>/);
});

test("delegated calendar late save cannot close a replacement context or refresh its expert", async () => {
    const h = calendarFixture();
    let finish;
    h.context.meetingCalendarCreateEvent = () => new Promise(resolve => { finish = resolve; });
    let current = true;
    await h.context.mcHostOpenMeetingSchedule(1, { delegated: true, isCurrent: () => current });
    h.context.submitMeetingCalendarDialog();
    current = false;
    h.context.closeMeetingCalendarDialog({ restoreFocus: false });
    await h.context.mcHostOpenMeetingSchedule(2, { delegated: true, isCurrent: () => true });
    finish({});
    await tools.flush();
    assert.equal(h.context.meetingCalendarState.dialog.contactId, 2);
    assert.equal(h.context.meetingCalendarState.dialog.open, true);
    assert.equal(h.calls.close, 1);
    assert.deepEqual(h.calls.changed, []);
});

test("delegated calendar revoke during cancel version fetch prevents the subsequent write", async () => {
    const h = calendarFixture();
    let finish;
    let current = true;
    h.context.meetingCalendarFetchEvent = () => new Promise(resolve => { finish = resolve; });
    h.context.openMeetingCalendarDialog({ mode: "cancel", contactId: 1, delegated: true, isCurrent: () => current,
        event: { id: 8, contactId: 1, updatedAt: "v1" } });
    h.context.confirmMeetingCalendarCancel();
    current = false;
    h.context.closeMeetingCalendarDialog({ restoreFocus: false });
    finish({ updatedAt: "v2" });
    await tools.flush();
    assert.deepEqual(h.calls.cancel, []);
    assert.deepEqual(h.calls.changed, []);
});

test("reader draft and access tabs send server filters, count experts and open an owned review draft", async () => {
    const seen = [];
    const h = await workspace({ route(url) {
        if (url.startsWith("/api/mail/mailbox/conversations?")) {
            const q = new URLSearchParams(url.split("?")[1]); seen.push(q);
            if (q.get("draftsOnly") === "true") return { items: [{ ...tools.expertB(), accessLevel: "READ", ownDrafts: [{id: 42, kind: "REVIEW", state: "DRAFT", subject: "Owned draft"}] }], total: 24 };
        }
        if (url === "/api/mail/mailbox/review-drafts/42") return { id: 42, contactId: 2, ownerUsername: "user1", version: 1, state: "DRAFT", subject: "Owned draft", html: "<p>Saved read draft</p>", text: "Saved read draft" };
    } });
    assert.equal(h.host.querySelector('[data-role="reader-draft-experts"]').textContent, "24");
    for (const access of ["read", "full"]) {
        tools.click(h.host.querySelector(`[data-action="reader-${access}"]`)); await tools.flush();
        assert.ok(seen.some(q => q.get("accessLevel") === access.toUpperCase()));
    }
    tools.click(h.host.querySelector('[data-action="reader-drafts"]')); await tools.flush();
    assert.ok(h.host.textContent.includes("24 位专家"));
    tools.click(h.host.querySelector('[data-action="reader-open-draft"]')); await tools.flush();
    assert.equal(h.host.querySelector('[data-role="review-subject"]').value, "Owned draft");
    assert.ok(h.calls.api.some(call => call.url.endsWith("review-drafts/42")));
    h.handle.unmount();
});

test("body-only delegated autosave preserves the list, scroll and editor without list GETs", async () => {
    const h = await workspace();
    await h.choose(1);
    const editor = writable(h);
    editor.innerText = "First saved reply"; tools.inputEvent(editor);
    await h.handle.flushDrafts(); await tools.flush();
    const list = h.host.querySelector('.mc-expert-list');
    const card = h.host.querySelector('[data-action="select-expert"][data-contact-id="1"]');
    list.scrollTop = 120;
    const listCalls = () => h.calls.api.filter(c => c.url.startsWith('/api/mail/mailbox/conversations?')).length;
    const before = listCalls();
    editor.innerText = "Second body edit"; tools.inputEvent(editor);
    await h.handle.flushDrafts(); await tools.flush();
    assert.equal(listCalls(), before, "body edits must not reload list or counters");
    assert.equal(h.host.querySelector('[data-action="select-expert"][data-contact-id="1"]'), card);
    assert.equal(list.scrollTop, 120);
    assert.equal(writable(h), editor);
    assert.equal(editor.innerText, "Second body edit");
    h.handle.unmount();
});

test("new draft refresh is silent while pending; discard still refreshes membership", async () => {
    let hold = false, release;
    const h = await workspace({route: url => {
        if (hold && url === '/api/mail/mailbox/conversations?page=0&size=20') {
            hold = false; return new Promise(resolve => { release = resolve; });
        }
    }});
    await h.choose(1);
    const card = h.host.querySelector('[data-action="select-expert"][data-contact-id="1"]');
    const list = h.host.querySelector('.mc-expert-list'); list.scrollTop = 80;
    hold = true;
    writable(h).innerText = 'New draft'; tools.inputEvent(writable(h));
    await h.handle.flushDrafts(); await tools.flush();
    assert.ok(release, 'new draft causes a background membership refresh');
    assert.equal(h.host.querySelector('[data-action="select-expert"][data-contact-id="1"]'), card);
    assert.ok(!list.textContent.includes('加载中'));
    const saved = [...h.draftServer.rows.values()][0];
    release({items:[{...tools.expertA(),accessLevel:'FULL',ownDrafts:[{id:saved.id,kind:'MANUAL',state:'ACTIVE',subject:'reply'}]}],total:1});
    await tools.flush();
    assert.equal(list.scrollTop,80);
    assert.ok(list.textContent.includes('草稿 1'));
    const before=h.calls.api.filter(c=>c.url.startsWith('/api/mail/mailbox/conversations?')).length;
    tools.click(h.host.querySelector('[data-action="mc-discard-draft"]')); await tools.flush();
    assert.ok(h.calls.api.some(c=>c.method==='DELETE' && c.url.includes('/drafts/')));
    assert.ok(h.calls.api.filter(c=>c.url.startsWith('/api/mail/mailbox/conversations?')).length>before);
    assert.ok(!list.textContent.includes('草稿 1'));
    h.handle.unmount();
});

for (const outcome of ["deadline", "READ", "NONE", "401", "403", "unmount"]) {
    test(`delegated FULL admitted confirmation crosses deadline but respects ${outcome}`, async () => {
        let now = 0, access = "FULL";
        const requests = [];
        let delayed = { id: 77, revision: 4, status: "WAITING", originKind: "DRAFT", originId: 8,
            dueAtMs: 60000, canCancel: true, canRetry: false };
        const h = await workspace({ performance: { now: () => now }, route(url, method, body) {
            const projection = () => ({ ...delayed, serverNowMs: now });
            if (url.endsWith("/conversations/1/access")) return { accessLevel: access };
            if (url.includes("/conversations/1/messages")) return { ...tools.messagesA(), accessLevel: access,
                items: [...tools.messagesA().items, { source: "DELAYED_MANUAL_REPLY", id: 77, direction: "OUTBOUND",
                    subject: "Ordinary frozen draft", body: "Original ordinary body", delayedReply: projection() }] };
            if (url.includes("/delayed-replies?")) return [];
            if (url.includes("/delayed-replies/77")) {
                requests.push({ method, body: body ? JSON.parse(body) : null });
                if (method === "POST") {
                    if (outcome === "401" || outcome === "403") return Promise.reject(Object.assign(Error("denied"), { status: Number(outcome) }));
                    delayed = { ...delayed, status: "SENT", canCancel: false };
                    return Promise.reject(Object.assign(Error("已超过撤回期限"), { status: 409 }));
                }
                return projection();
            }
        } });
        await h.choose(1);
        now = 59000;
        tools.click(h.host.querySelector('[data-action="mc-delay-cancel-open"]')); await tools.flush();
        now = 61000; delayed.canCancel = false;
        h.runTimers(); await tools.flush();
        const submit = h.host.querySelector('[data-action="mc-delay-confirm-submit"]');
        assert.ok(submit);
        if (outcome === "READ" || outcome === "NONE") {
            access = outcome; h.levels[1] = outcome; h.dispatchGlobal("focus", {}); await tools.flush();
        }
        if (outcome === "unmount") h.handle.unmount();
        tools.click(submit); await tools.flush();
        const posts = requests.filter(x => x.method === "POST");
        if (["READ", "NONE", "unmount"].includes(outcome)) {
            assert.equal(posts.length, 0);
        } else {
            assert.deepEqual(posts, [{ method: "POST", body: { expectedRevision: 4 } }]);
            if (outcome === "deadline") {
                assert.deepEqual(requests.map(x => x.method), ["POST", "GET"]);
                assert.match(h.host.textContent, /已超过撤回期限/);
                assert.match(h.host.textContent, /Original ordinary body/);
            }
        }
        assert.equal(h.host.querySelector('[data-action="mc-delay-confirm-submit"]'), null);
        assert.doesNotMatch(h.host.textContent, /已撤回/);
        assert.deepEqual(h.rejected, []);
        h.handle.unmount();
    });
}

test("user1 template and attachment buttons preserve the real workspace through its request whitelist", async () => {
    const h = await workspace({ route(url, method) {
        if (url === '/api/mail/conversations/1/reply-templates') return [{ id: 9, templateName: 'Example', enabled: true, subject: 'Hello', blocks: [] }];
        if (url === '/api/mail/conversations/1/reply-templates/preview') return { subject: 'Hello', body: 'Template reply', blocks: [], fallbackKeys: [], variables: [], toEmail: 'a@example.edu' };
        if (url === '/api/mail/conversations/1/builtin-attachments') return [{ id: 'qiming-program-information-v1', filename: 'Qiming.pdf', contentType: 'application/pdf', byteLength: 100 }];
        if (url.endsWith('/builtin-attachments/qiming-program-information-v1') && method === 'POST') return {
            id: 'builtin-copy-1', filename: 'Qiming.pdf', byteLength: 100, contentType: 'application/pdf', sha256: 'test-sha',
            downloadUrl: '/api/mail/conversations/1/outbound-attachments/builtin-copy-1/download'
        };
    }});
    await h.choose(1);
    const editor = writable(h);
    editor.innerText = 'Keep my draft'; tools.inputEvent(editor);
    const detailReads = () => h.calls.api.filter(c => /conversations\/1\/messages/.test(c.url)).length;
    const before = detailReads();
    tools.click(h.host.querySelector('[data-action="mc-open-template-reference"]')); await tools.flush();
    const apply = h.doc.body.querySelector('[data-action="mc-apply-template-reference"]');
    assert.ok(apply && !apply.disabled, 'scoped list and preview complete');
    assert.equal(writable(h), editor);
    assert.equal(editor.innerText, 'Keep my draft');
    tools.click(h.doc.body.querySelector('[data-action="mc-close-template-reference"]')); await tools.flush();
    tools.click(h.host.querySelector('[data-action="mc-upload-attachment"]')); await tools.flush();
    const picker = h.doc.body.querySelector('.outbound-picker');
    const checkbox = picker.querySelector('[data-builtin-id="qiming-program-information-v1"]');
    assert.ok(checkbox, 'builtin catalog loaded');
    checkbox.checked = true; tools.changeEvent(checkbox);
    tools.click(picker.querySelector('[data-role="attachment-add"]')); await tools.flush();
    await h.handle.flushDrafts(); await tools.flush();
    assert.ok(h.calls.api.some(c => c.method === 'POST' && c.url.endsWith('/builtin-attachments/qiming-program-information-v1')));
    assert.equal(writable(h), editor, 'editor is never unmounted');
    assert.equal(editor.innerText, 'Keep my draft');
    assert.equal(detailReads(), before, 'buttons must not reload the selected conversation');
    assert.deepEqual(h.rejected, []);
    h.handle.unmount();
});

test("template and builtin whitelist permits only exact scoped method/path pairs", () => {
    const ctx = {}; vm.createContext(ctx);
    vm.runInContext(tools.extractFn('isMailReadOnlyRequestAllowed', appSource), ctx);
    for (const [method, suffix] of [['GET', 'reply-templates'], ['POST', 'reply-templates/preview'],
        ['GET', 'builtin-attachments'], ['POST', 'builtin-attachments/qiming-program-information-v1']]) {
        const url = '/api/mail/conversations/123/' + suffix;
        assert.equal(ctx.isMailReadOnlyRequestAllowed(url, { method }), true);
        for (const wrong of ['GET', 'POST', 'PUT', 'PATCH', 'DELETE'].filter(v => v !== method)) {
            assert.equal(ctx.isMailReadOnlyRequestAllowed(url, { method: wrong }), false);
        }
        for (const invalid of [url.replace('/123/', '/0123/'), url + '/extra', url + '/', url.replace('/123/', '/0/')]) {
            assert.equal(ctx.isMailReadOnlyRequestAllowed(invalid, { method }), false);
        }
    }
    assert.equal(ctx.isMailReadOnlyRequestAllowed('/api/compose-templates', { method: 'GET' }), false);
});
