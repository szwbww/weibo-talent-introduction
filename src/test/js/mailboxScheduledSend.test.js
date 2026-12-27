"use strict";

const fs = require("fs");
const path = require("path");
const vm = require("vm");
const assert = require("node:assert/strict");
const { describe, it } = require("node:test");

const harnessPath = path.join(__dirname, "mailboxChatBehavior.test.js");
const harnessSource = fs.readFileSync(harnessPath, "utf8");
const harness = { require, __dirname, console, URL, URLSearchParams, setImmediate };
vm.createContext(harness);
vm.runInContext(
    harnessSource.slice(0, harnessSource.indexOf('describe("mailbox chat mount')) +
    "\nglobalThis.helpers = { createDraftServer, bootChat, flush, click, MiniEvent, expertA, expertB, messagesA, contactA };",
    harness
);
const H = harness.helpers;

describe("mailbox scheduled send from recommended send time", () => {
    it("renders scheduled and intercepted badges on the left conversation list", async () => {
        // 2026-12-28 15:00 Beijing (UTC+8) = 2026-12-28T07:00:00Z
        const dueMs = Date.UTC(2026, 11, 28, 7, 0, 0);
        const expScheduled = Object.assign(H.expertA(), {
            contactId: 1,
            name: "Michael Tribelsky",
            nextScheduledSendAtMs: dueMs
        });
        const expIntercepted = Object.assign(H.expertB(), {
            contactId: 2,
            name: "Saifaldeen Abdalhadi",
            scheduledInterceptedAtMs: Date.UTC(2026, 11, 27, 9, 30, 0)
        });
        const ctx = await H.bootChat({
            conversations: { items: [expScheduled, expIntercepted], total: 2 }
        });
        const schedBadge = ctx.host.querySelector('[data-contact-id="1"] [data-role="scheduled-send-badge"]');
        assert.ok(schedBadge, "should render scheduled badge for expert with nextScheduledSendAtMs");
        assert.match(schedBadge.textContent, /已定时 15:00/);
        const interceptBadge = ctx.host.querySelector('[data-contact-id="2"] [data-role="scheduled-intercepted-badge"]');
        assert.ok(interceptBadge, "should render intercepted badge for expert with scheduledInterceptedAtMs");
        assert.match(interceptBadge.textContent, /定时已拦截/);
    });

    it("opens schedule panel with recommended time, lets user adjust it, and sends scheduledSendAtMs", async () => {
        const futureYear = new Date().getUTCFullYear() + 1;
        const recBj = `${futureYear}-03-18 15:00`;
        const adjustedInput = `${futureYear}-03-18T16:30`;
        const expectedMs = Date.UTC(futureYear, 2, 18, 8, 30, 0);
        const sentRequests = [];

        const draftServer = H.createDraftServer();
        const seeded = draftServer.seed(
            "admin",
            { contactId: 1, kind: "INBOUND", processingId: 101, accountScope: "acc1" },
            {
                subject: "Re: Inquiry",
                html: "<p>Hello Professor</p>",
                text: "Hello Professor",
                context: {
                    schemaVersion: 1,
                    recommendedSendTime: {
                        beijingTime: recBj,
                        localTime: `${futureYear}-03-18 10:00`,
                        reason: "Local morning"
                    }
                }
            }
        );

        const ctx = await H.bootChat({
            draftServer,
            conversations: { items: [H.expertA()], total: 1 },
            messages: H.messagesA(),
            contact: H.contactA()
        });
        ctx.sandbox.mcHostSendRichReply = async (processingId, body, onResult) => {
            sentRequests.push({ processingId, body });
            if (typeof onResult === "function") {
                onResult({
                    sendStatus: "WAITING",
                    delayedReply: {
                        id: 9001,
                        revision: 1,
                        status: "WAITING",
                        createdAtMs: Date.now(),
                        dueAtMs: body.scheduledSendAtMs,
                        serverNowMs: Date.now(),
                        originKind: "DRAFT",
                        originId: seeded.id,
                        originVersion: seeded.version,
                        canCancel: true,
                        canRetry: false,
                        scheduled: true
                    }
                });
            }
            return true;
        };

        H.click(ctx.host.querySelector('[data-action="mc-select-expert"][data-contact-id="1"]'));
        await H.flush();
        await H.flush();

        const openBtn = ctx.host.querySelector('[data-action="mc-schedule-open"]');
        assert.ok(openBtn, "should render schedule send trigger button");
        assert.equal(openBtn.textContent.trim(), "按推荐时间发送");
        H.click(openBtn);
        await H.flush();

        const panel = ctx.host.querySelector('[data-role="schedule-panel"]');
        const input = ctx.host.querySelector('[data-role="schedule-input"]');
        assert.equal(panel.hidden, false, "schedule confirmation panel should open");
        assert.equal(input.value, `${futureYear}-03-18T15:00`, "should prefill recommended Beijing time");

        input.value = adjustedInput;
        input.dispatchEvent(new H.MiniEvent("input", { bubbles: true }));
        await H.flush();

        const confirmBtn = ctx.host.querySelector('[data-action="mc-schedule-confirm"]');
        H.click(confirmBtn);
        await H.flush();
        await H.flush();

        assert.equal(sentRequests.length, 1);
        assert.equal(sentRequests[0].processingId, 101);
        assert.equal(sentRequests[0].body.scheduledSendAtMs, expectedMs);

        const activeBar = ctx.host.querySelector('[data-role="scheduled-active-bar"]');
        assert.equal(activeBar.hidden, false, "scheduled active bar should appear after confirming");
        assert.match(activeBar.textContent, /已定时发送：北京/);
    });

    it("shows intercepted banner when scheduled send was auto-cancelled by new inbound mail and allows dismissing", async () => {
        const dueMs = Date.UTC(2026, 11, 28, 7, 0, 0);
        const msgs = H.messagesA();
        msgs.items.push({
            source: "DELAYED_MANUAL_REPLY",
            id: 777,
            direction: "OUTBOUND",
            accountCode: "acc-1",
            time: "2026-12-27T17:00:00",
            subject: "Re: Inquiry",
            body: "Hello",
            sendStatus: "CANCELLED",
            delayedReply: {
                id: 777,
                revision: 2,
                status: "CANCELLED",
                createdAtMs: Date.UTC(2026, 11, 27, 9, 0, 0),
                dueAtMs: dueMs,
                serverNowMs: Date.UTC(2026, 11, 27, 9, 30, 0),
                originKind: "DRAFT",
                originId: 501,
                originVersion: 1,
                canCancel: false,
                canRetry: false,
                publicErrorCode: "NEW_INBOUND_INTERCEPTED",
                publicErrorMessage: "定时到达前收到专家新来信，已自动取消定时发送，请核对新来信后重新发送",
                scheduled: true
            }
        });
        const ctx = await H.bootChat({
            conversations: { items: [H.expertA()], total: 1 },
            messages: msgs,
            contact: H.contactA()
        });
        H.click(ctx.host.querySelector('[data-action="mc-select-expert"][data-contact-id="1"]'));
        await H.flush();
        await H.flush();

        const banner = ctx.host.querySelector('[data-role="schedule-intercepted-banner"]');
        assert.ok(banner && banner.hidden === false, "intercepted banner should be visible");
        assert.match(banner.textContent, /定时发送已自动拦截取消/);
        assert.match(banner.textContent, /12-28 15:00/);

        const dismissBtn = ctx.host.querySelector('[data-action="mc-schedule-dismiss-intercept"]');
        H.click(dismissBtn);
        await H.flush();
        assert.equal(banner.hidden, true, "intercepted banner should hide after clicking dismiss");
    });

    it("parses yearless recommended Beijing time with weekday parenthetical like '12-28（周一）14:00'", async () => {
        const now = new Date();
        const future = new Date(now.getTime() + 48 * 60 * 60 * 1000);
        const bjFuture = new Date(future.getTime() + 8 * 60 * 60 * 1000);
        const yyyy = bjFuture.getUTCFullYear();
        const mm = String(bjFuture.getUTCMonth() + 1).padStart(2, "0");
        const dd = String(bjFuture.getUTCDate()).padStart(2, "0");

        const draftServer = H.createDraftServer();
        draftServer.seed(
            "admin",
            { contactId: 1, kind: "INBOUND", processingId: 101, accountScope: "acc1" },
            {
                subject: "Re: Inquiry",
                html: "<p>Hello Professor</p>",
                text: "Hello Professor",
                context: {
                    schemaVersion: 1,
                    recommendedSendTime: {
                        beijingTime: `${mm}-${dd}（周一）14:00`,
                        localTime: `${mm}-${dd}（周一）09:00（埃斯基谢希尔）`,
                        reason: "Local morning"
                    }
                }
            }
        );

        const ctx = await H.bootChat({
            draftServer,
            conversations: { items: [H.expertA()], total: 1 },
            messages: H.messagesA(),
            contact: H.contactA()
        });
        H.click(ctx.host.querySelector('[data-action="mc-select-expert"][data-contact-id="1"]'));
        await H.flush();
        await H.flush();

        H.click(ctx.host.querySelector('[data-action="mc-schedule-open"]'));
        await H.flush();

        const input = ctx.host.querySelector('[data-role="schedule-input"]');
        assert.equal(input.value, `${yyyy}-${mm}-${dd}T14:00`);
    });

    it("rolls expired recommended time forward to next matching time and skips weekend unless expert replied on weekend", async () => {
        // Compute a past recommended time at 13:30 Beijing (yesterday)
        const now = Date.now();
        const DAY_MS = 24 * 60 * 60 * 1000;
        const pastBj = new Date(now - DAY_MS + 8 * 60 * 60 * 1000);
        const pastMm = String(pastBj.getUTCMonth() + 1).padStart(2, "0");
        const pastDd = String(pastBj.getUTCDate()).padStart(2, "0");
        const recStr = `${pastMm}-${pastDd}（昨日）13:30`;

        const draftServer = H.createDraftServer();
        draftServer.seed(
            "admin",
            { contactId: 1, kind: "INBOUND", processingId: 101, accountScope: "acc1" },
            {
                subject: "Re: Inquiry",
                html: "<p>Hello Professor</p>",
                text: "Hello Professor",
                context: {
                    schemaVersion: 1,
                    recommendedSendTime: {
                        beijingTime: recStr,
                        localTime: `${pastMm}-${pastDd} 09:00`,
                        reason: "Local morning"
                    }
                }
            }
        );

        // Case 1: Expert has only weekday inbound replies -> rolled-over date must not be Sat/Sun
        const weekdayMsgs = H.messagesA();
        weekdayMsgs.items.forEach((m) => { if (m.direction === "INBOUND") m.time = "2026-12-23T10:00:00"; }); // Wed
        const ctx1 = await H.bootChat({
            draftServer,
            conversations: { items: [H.expertA()], total: 1 },
            messages: weekdayMsgs,
            contact: H.contactA()
        });
        H.click(ctx1.host.querySelector('[data-action="mc-select-expert"][data-contact-id="1"]'));
        await H.flush();
        await H.flush();
        H.click(ctx1.host.querySelector('[data-action="mc-schedule-open"]'));
        await H.flush();

        const input1 = ctx1.host.querySelector('[data-role="schedule-input"]');
        const note1 = ctx1.host.querySelector('[data-role="schedule-rollover-note"]');
        assert.match(input1.value, /T13:30$/, "should preserve 13:30 time-of-day on rollover");
        const [y1, m1, d1] = input1.value.split("T")[0].split("-").map(Number);
        const dow1 = new Date(Date.UTC(y1, m1 - 1, d1)).getUTCDay();
        assert.ok(dow1 !== 0 && dow1 !== 6, `rolled-over day must avoid weekend when expert never replied on weekend (got ${input1.value})`);
        assert.equal(note1.hidden, false, "should show rollover explanation note");
        assert.match(note1.textContent, /原推荐时间已过/);
    });

    it("normal immediate manual send omits scheduledSendAtMs completely (never sends 0)", async () => {
        const sentRequests = [];
        const draftServer = H.createDraftServer();
        draftServer.seed(
            "admin",
            { contactId: 1, kind: "INBOUND", processingId: 101, accountScope: "acc1" },
            {
                subject: "Re: Inquiry",
                html: "<p>Hello Professor</p>",
                text: "Hello Professor",
                context: { schemaVersion: 1 }
            }
        );
        const ctx = await H.bootChat({
            draftServer,
            conversations: { items: [H.expertA()], total: 1 },
            messages: H.messagesA(),
            contact: H.contactA()
        });
        ctx.sandbox.mcHostSendRichReply = async (processingId, body) => {
            sentRequests.push({ processingId, body });
            return true;
        };
        H.click(ctx.host.querySelector('[data-action="mc-select-expert"][data-contact-id="1"]'));
        await H.flush();
        await H.flush();

        H.click(ctx.host.querySelector('[data-action="mc-send-manual"]'));
        await H.flush();
        await H.flush();

        assert.equal(sentRequests.length, 1);
        assert.equal(Object.prototype.hasOwnProperty.call(sentRequests[0].body, "scheduledSendAtMs"), false,
            "normal manual send must not include scheduledSendAtMs");
    });
});
