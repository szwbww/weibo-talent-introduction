const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const assert = require("node:assert/strict");
const SettlementView = require("../../main/resources/static/settlement.js");

test("app.js loadSettlementView passes contextPath instead of undefined apiBasePath", () => {
    const appJs = fs.readFileSync(path.join(__dirname, "../../main/resources/static/app.js"), "utf8");
    const start = appJs.indexOf("async function loadSettlementView()");
    assert.ok(start >= 0);
    const snippet = appJs.slice(start, start + 500);
    assert.ok(snippet.includes("basePath: contextPath"));
    assert.ok(!snippet.includes("apiBasePath"));
});

test("TIER_OPTIONS starts with unselected NONE option and CSS fixes dark theme and row layout", () => {
    assert.deepEqual(SettlementView.TIER_OPTIONS[0], { value: "NONE", label: "未选择 (¥0)" });
    const css = fs.readFileSync(path.join(__dirname, "../../main/resources/static/settlement.css"), "utf8");
    assert.ok(css.includes("flex-direction: row;"));
    assert.ok(css.includes(':root[data-console-theme="dark"] .console-ui .settlement-kpi.accent'));
    assert.ok(!css.includes("rgba(37, 99, 235, 0.06)"));
});

test("shiftPeriodKey shifts weekly and monthly keys accurately", () => {
    assert.equal(SettlementView.shiftPeriodKey("MONTHLY", "2026-12", 1), "2027-01");
    assert.equal(SettlementView.shiftPeriodKey("MONTHLY", "2026-01", -1), "2025-12");
    assert.equal(SettlementView.shiftPeriodKey("WEEKLY", "2026-W52", 1), "2026-W53");
    assert.equal(SettlementView.shiftPeriodKey("WEEKLY", "2026-W52", -1), "2026-W51");
});

test("createController loads statement and updates meeting and material items", async () => {
    const calls = [];
    const sampleStatement = {
        id: 10,
        roleCode: "fyl",
        roleDisplayName: "fyl",
        periodType: "WEEKLY",
        periodKey: "2026-W52",
        periodLabel: "2026-W52 (2026-12-21 ~ 2026-12-27)",
        status: "DRAFT",
        statusLabel: "核对中",
        meetingUnitFee: 100,
        meetingCount: 1,
        meetingExcludedOrDeferredCount: 0,
        meetingTotal: 100,
        materialCount: 1,
        materialExcludedCount: 0,
        materialTotal: 300,
        rolloverCount: 1,
        grandTotal: 400,
        note: "",
        meetings: [
            {
                id: 1,
                meetingCalendarEventId: 101,
                expertContactId: 1,
                expertName: "Dr. Alice",
                expertEmail: "alice@uni.edu",
                meetingStartsAtBeijing: "2026-12-22 14:00",
                meetingEndsAtBeijing: "2026-12-22 15:00",
                hasMeetingMinutes: true,
                decision: "INCLUDED",
                decisionLabel: "计入本期",
                unitFee: 100,
                payableAmount: 100,
                rolledOverFromPeriod: null,
                note: ""
            }
        ],
        materials: [
            {
                id: 2,
                expertContactId: 2,
                expertName: "Dr. Bob",
                expertEmail: "bob@uni.edu",
                hasMeeting: false,
                materials: ["PASSPORT"],
                materialLabels: ["护照"],
                suggestedTier: "PASSPORT_ONLY",
                suggestedTierLabel: "仅完整护照 (¥300)",
                confirmedTier: "PASSPORT_ONLY",
                confirmedTierLabel: "仅完整护照 (¥300)",
                tierAmount: 300,
                previouslySettledAmount: 0,
                included: true,
                payableAmount: 300,
                rolledOverFromPeriod: "2026-W51",
                note: "顺延核对"
            }
        ]
    };

    const api = async (url, opts) => {
        calls.push({ url, method: (opts && opts.method) || "GET", body: opts && opts.body });
        if (url === "/api/expert-roles") return [{ roleCode: "fyl", displayName: "fyl" }];
        if (url.startsWith("/api/settlement/statements?")) return [];
        return sampleStatement;
    };

    let renderedHtml = "";
    const container = {
        set innerHTML(v) { renderedHtml = v; },
        get innerHTML() { return renderedHtml; },
        querySelector: () => null,
        querySelectorAll: () => []
    };

    const ctrl = SettlementView.createController({
        api,
        notify: () => {},
        confirm: () => true,
        getContainer: () => container
    });

    await ctrl.init();
    assert.ok(renderedHtml.includes("¥400"));
    assert.ok(renderedHtml.includes("Dr. Alice"));

    // Switch to materials tab and verify rollover + no-meeting tags render
    ctrl.state.activeTab = "materials";
    ctrl.render();
    assert.ok(renderedHtml.includes("Dr. Bob"));
    assert.ok(renderedHtml.includes("未开会·仅材料"));
    assert.ok(renderedHtml.includes("顺延自 2026-W51"));

    await ctrl.updateMaterial(2, "FULL_SET", false, "延迟到下周");
    const putCall = calls.find((c) => c.method === "PUT" && c.url.includes("/materials/2"));
    assert.ok(putCall);
    assert.deepEqual(JSON.parse(putCall.body), {
        confirmedTier: "FULL_SET",
        included: false,
        note: "延迟到下周"
    });
});
