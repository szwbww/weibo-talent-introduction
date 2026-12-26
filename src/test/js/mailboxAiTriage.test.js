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
    "\nglobalThis.helpers = { createDraftServer, bootChat, flush, click, expertA, expertB, messagesA, contactA };",
    harness
);
const H = harness.helpers;

function deferred() {
    let resolve, reject;
    const promise = new Promise((a, b) => { resolve = a; reject = b; });
    return { promise, resolve, reject };
}

describe("mailbox AI inbound triage badge & explanation card", () => {
    it("renders list badges for qualified draft and unsuitable verdicts, and omits badge when untriaged", async () => {
        const expQualified = Object.assign(H.expertA(), {
            contactId: 1,
            name: "Sabine Szunerits",
            aiTriageSummary: {
                processingId: 101,
                qualificationVerdict: "QUALIFIED",
                qualificationSummary: "法国里尔大学正教授，纳米生物传感器方向",
                hasDraft: true,
                addedTags: ["法国", "纳米材料"],
                hasUnconfirmedGaps: true,
                updatedAt: "2026-12-26T10:00:00"
            }
        });
        const expUnsuitable = Object.assign(H.expertB(), {
            contactId: 2,
            name: "Emilio Vilches",
            aiTriageSummary: {
                processingId: 202,
                qualificationVerdict: "UNSUITABLE_MAJOR",
                qualificationSummary: "纯数学与变分分析方向，无工业产线应用场景",
                hasDraft: false,
                addedTags: ["智利", "应用数学", "专业不合适"],
                hasUnconfirmedGaps: false,
                updatedAt: "2026-12-26T10:05:00"
            }
        });
        const expUntriaged = Object.assign(H.expertB(), {
            contactId: 3,
            name: "Plain Expert",
            email: "plain@example.org",
            aiTriageSummary: null
        });

        const ctx = await H.bootChat({
            conversations: { items: [expQualified, expUnsuitable, expUntriaged], total: 3 }
        });

        const card1 = ctx.host.querySelector('.mc-person[data-contact-id="1"]');
        const badge1 = card1.querySelector('[data-role="ai-triage-badge"]');
        assert.ok(badge1, "qualified triaged expert shows AI badge");
        assert.equal(badge1.dataset.verdict, "QUALIFIED");
        assert.match(badge1.textContent, /AI已填草稿/);
        assert.match(badge1.textContent, /待确认/);

        const card2 = ctx.host.querySelector('.mc-person[data-contact-id="2"]');
        const badge2 = card2.querySelector('[data-role="ai-triage-badge"]');
        assert.ok(badge2, "unsuitable expert shows AI unsuitable badge");
        assert.equal(badge2.dataset.verdict, "UNSUITABLE_MAJOR");
        assert.match(badge2.textContent, /AI判不符：专业不合适/);

        const card3 = ctx.host.querySelector('.mc-person[data-contact-id="3"]');
        assert.equal(card3.querySelector('[data-role="ai-triage-badge"]'), null);
    });

    it("renders collapsible AI triage card above manual reply with changes, safe links, gaps, and bilingual translation", async () => {
        const triageRecord = {
            id: 9,
            contactId: 1,
            processingId: 101,
            source: "MCP",
            qualificationVerdict: "QUALIFIED",
            qualificationSummary: "里尔大学正教授，OpenAlex h=68，符合强科研与生物传感产业化要求",
            profileEvidenceText: "校方主页：https://univ-lille.fr/sabine 恶意脚本 <script>alert(1)</script>",
            inboundIntentSummary: "态度积极，询问：1. 合作企业匹配流程；2. 项目经费能否用于本国实验室。",
            unconfirmedGaps: ["项目经费能否直接拨付至法国高校采购设备"],
            replyChineseTranslation: "尊敬的 Szunerits 教授：\n\n感谢您的回复。详情请参阅附件启明计划介绍 PDF。",
            replyStrategyNote: "首次人工回信标准介绍，敏感经费引导查阅附件 PDF",
            changes: {
                addedTags: ["法国", "纳米材料"],
                skippedTagReason: null,
                progressStatusBefore: "NONE",
                progressStatusAfter: "FOLLOWING",
                locationBefore: null,
                locationAfter: "法国 (Europe/Paris)",
                draftAction: "CREATED",
                attachedFiles: ["Qiming_Program_Information.pdf"],
                calendarFilename: null
            },
            draftId: 517,
            draftVersion: 1,
            draftModifiedByHuman: true,
            createdBy: "admin",
            createdAt: "2026-12-26T10:00:00",
            updatedAt: "2026-12-26T10:00:00"
        };

        const ctx = await H.bootChat({
            conversations: { items: [H.expertA()], total: 1 },
            messages: H.messagesA(),
            contact: H.contactA(),
            route: (url, method, body, entry, next) => {
                if (url.startsWith("/api/mail/mailbox/ai-triage/conversations/1")) {
                    return Promise.resolve({ item: triageRecord });
                }
                return next(url, method, body);
            }
        });

        H.click(ctx.host.querySelector('[data-action="mc-select-expert"][data-contact-id="1"]'));
        await H.flush();

        const card = ctx.host.querySelector('[data-role="ai-triage-card"]');
        assert.ok(card, "AI triage card renders in conversation detail");

        // Ensure card is placed above manual reply section inside .mc-scroll
        const scrollHtml = ctx.host.querySelector(".mc-scroll").innerHTML;
        assert.ok(
            scrollHtml.indexOf('data-role="ai-triage-slot"') < scrollHtml.indexOf('data-section="manual"'),
            "AI triage slot sits directly above manual compose section"
        );

        const changesEl = card.querySelector('[data-role="ai-triage-changes"]');
        assert.match(changesEl.textContent, /\+法国/);
        assert.match(changesEl.textContent, /\+纳米材料/);
        assert.match(changesEl.textContent, /未标记 → 跟进中/);
        assert.match(changesEl.textContent, /法国 \(Europe\/Paris\)/);
        assert.match(changesEl.textContent, /Qiming_Program_Information\.pdf/);
        assert.match(changesEl.textContent, /人工已微调/);

        const qualEl = card.querySelector('[data-role="ai-triage-qualification"]');
        assert.match(qualEl.textContent, /符合申报要求/);
        assert.match(qualEl.textContent, /OpenAlex h=68/);
        assert.equal(qualEl.querySelectorAll("script").length, 0, "must escape script tags");
        const link = qualEl.querySelector('a[href="https://univ-lille.fr/sabine"]');
        assert.ok(link, "safe https URL is linkified");

        const gapsEl = card.querySelector('[data-role="ai-triage-gaps"]');
        assert.ok(gapsEl, "renders unconfirmed QA gaps warning");
        assert.match(gapsEl.textContent, /项目经费能否直接拨付至法国高校采购设备/);

        const transEl = card.querySelector('[data-role="ai-triage-translation"]');
        assert.ok(transEl, "renders Chinese translation block");
        assert.match(transEl.textContent, /尊敬的 Szunerits 教授/);
        assert.match(transEl.textContent, /敏感经费引导查阅附件 PDF/);
    });

    it("isolates stale AI triage responses when switching experts quickly", async () => {
        const holdA = deferred();
        const ctx = await H.bootChat({
            conversations: { items: [H.expertA(), H.expertB()], total: 2 },
            messages: H.messagesA(),
            contact: H.contactA(),
            route: (url, method, body, entry, next) => {
                if (url.startsWith("/api/mail/mailbox/ai-triage/conversations/1")) {
                    return holdA.promise;
                }
                if (url.startsWith("/api/mail/mailbox/ai-triage/conversations/2")) {
                    return Promise.resolve({ item: null });
                }
                return next(url, method, body);
            }
        });

        H.click(ctx.host.querySelector('[data-action="mc-select-expert"][data-contact-id="1"]'));
        await H.flush();
        H.click(ctx.host.querySelector('[data-action="mc-select-expert"][data-contact-id="2"]'));
        await H.flush();

        holdA.resolve({
            item: {
                id: 1,
                contactId: 1,
                processingId: 101,
                source: "MCP",
                qualificationVerdict: "UNSUITABLE_TITLE",
                qualificationSummary: "Expert A stale verdict",
                inboundIntentSummary: "Stale intent",
                unconfirmedGaps: [],
                changes: { addedTags: ["职称不合适"], draftAction: "NONE" }
            }
        });
        await H.flush();

        assert.equal(ctx.host.querySelector('[data-role="ai-triage-card"]'), null, "stale response for expert 1 must not leak into expert 2");
    });
});
