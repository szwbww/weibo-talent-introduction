const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const staticDir = path.join(__dirname, "../../main/resources/static");
const epsSource = fs.readFileSync(path.join(staticDir, "expert-priority-score.js"), "utf8");
const epsCss = fs.readFileSync(path.join(staticDir, "expert-priority-score.css"), "utf8");
const indexHtml = fs.readFileSync(path.join(staticDir, "index.html"), "utf8");
const contactDetailsJs = fs.readFileSync(path.join(staticDir, "contact-details.js"), "utf8");
const mailboxChatJs = fs.readFileSync(path.join(staticDir, "mailbox-chat.js"), "utf8");
const mailboxChatCss = fs.readFileSync(path.join(staticDir, "mailbox-chat.css"), "utf8");
const appJs = fs.readFileSync(path.join(staticDir, "app.js"), "utf8");

function loadEpsModule() {
    const sandbox = { window: {} };
    sandbox.globalThis = sandbox;
    vm.runInNewContext(epsSource, sandbox);
    return sandbox.window.ExpertPriorityScore;
}

test("ExpertPriorityScore.renderBadge stays minimal with color+score only (no S/A/B/C/D letters, no 华人/封顶)", () => {
    const eps = loadEpsModule();
    assert.equal(eps.renderBadge(null), "");
    const html = eps.renderBadge({
        grade: "S",
        totalScore: 89,
        priorityGroup: "P1_OC_T1",
        isOverseasChinese: true,
        capped: false,
        matchedEnterprises: [{ shortName: "核数聚", name: "核数聚" }]
    });
    assert.ok(html.includes("eps-grade-S"));
    assert.ok(html.includes("></span>89</span>"), "badge should render numeric score without S/A/B/C/D letter");
    assert.ok(!html.includes("S 89"), "badge must omit S/A/B/C/D letter");
    assert.ok(!html.includes("华人"), "badge must stay minimal without 华人 text");
    assert.ok(html.includes("核数聚"), "matched enterprise should remain in title tooltip");

    const cappedHtml = eps.renderBadge({
        grade: "D",
        totalScore: 30,
        priorityGroup: "P_WARN",
        capped: true,
        capReasons: ["任职地在中国大陆"]
    });
    assert.ok(cappedHtml.includes("eps-grade-D"));
    assert.ok(cappedHtml.includes("eps-capped"));
    assert.ok(cappedHtml.includes("></span>30</span>"));
    assert.ok(!cappedHtml.includes("D 30"));
    assert.ok(!cappedHtml.includes(">封顶<"));

    const triggerHtml = eps.renderInlineTrigger({
        grade: "S",
        totalScore: 77,
        priorityGroup: "P1_OC_T1",
        isOverseasChinese: true
    });
    assert.ok(triggerHtml.includes("eps-trigger"));
    assert.ok(triggerHtml.includes("<span>77</span>"));
    assert.ok(!triggerHtml.includes("S 77"));
    assert.ok(!triggerHtml.includes("华人"));
});

test("ExpertPriorityScore popover and dialog use opaque white surface (never translucent --panel-bg)", () => {
    const dialogBlock = epsCss.match(/dialog\.eps-dialog\s*\{[\s\S]*?\}/);
    assert.ok(dialogBlock, "dialog.eps-dialog CSS rule must exist");
    assert.ok(!dialogBlock[0].includes("--panel-bg"), "dialog must not use translucent --panel-bg");
    assert.ok(dialogBlock[0].includes("#ffffff"), "dialog must define opaque white background");

    const popBlock = epsCss.match(/\.eps-popover\s*\{[\s\S]*?\}/);
    assert.ok(popBlock, ".eps-popover CSS rule must exist");
    assert.ok(!popBlock[0].includes("--panel-bg"), "popover must not use translucent --panel-bg");
    assert.ok(popBlock[0].includes("#ffffff"), "popover must define opaque white background");
});

test("index.html registers priority score assets with matching cache key and contact filters", () => {
    const stylesMatch = indexHtml.match(/href="styles\.css\?v=([^"]+)"/);
    assert.ok(stylesMatch, "styles.css cache key missing");
    const key = stylesMatch[1];
    assert.ok(indexHtml.includes(`href="expert-priority-score.css?v=${key}"`));
    assert.ok(indexHtml.includes(`src="expert-priority-score.js?v=${key}"`));
    assert.ok(indexHtml.indexOf("expert-priority-score.js") < indexHtml.indexOf("mailbox-chat.js"));
    assert.ok(indexHtml.indexOf("expert-priority-score.js") < indexHtml.indexOf("contact-details.js"));
    assert.ok(indexHtml.includes('<option value="priorityScore">按优先评分降序</option>'));
    assert.ok(indexHtml.includes('id="expertScoreGradeFilter"'));
});

test("contact-details.js restores default list title row, inline zero-row score trigger, and recalc action", () => {
    assert.ok(contactDetailsJs.includes("fp-list-title"));
    assert.ok(contactDetailsJs.includes("data-list-title"));
    assert.ok(contactDetailsJs.includes("ed.professionalTitle||contact?.employment"));
    assert.ok(contactDetailsJs.includes("fpRecalcScoresBtn"));
    assert.ok(contactDetailsJs.includes("/api/experts/priority-scores/recalculate-all"));
    assert.ok(contactDetailsJs.includes("mountInlineTrigger"));
    assert.ok(contactDetailsJs.includes("fp-eps-inline"));
});

test("mailbox-chat.js uses default score sort, left-aligned badges, draft badges, and zero extra header row", () => {
    assert.ok(mailboxChatJs.includes('<option value="DEFAULT">按优先评分降序（默认）</option>'));
    assert.ok(mailboxChatJs.includes('<option value="RECENT_REPLY">按最近来信时间</option>'));
    assert.ok(mailboxChatJs.includes("mailboxFilterScoreGrade"));
    assert.ok(mailboxChatJs.includes('params.set("scoreGrade", filters.scoreGrade)'));
    assert.ok(mailboxChatJs.includes("ExpertPriorityScore.renderBadge(item.priorityScore)"));
    assert.ok(mailboxChatJs.includes("eps-inline-slot"), "detail score should sit inline in header h2");
    assert.ok(!mailboxChatJs.includes("mc-eps-slot"), "detail header must not render extra mc-eps-slot row");
    assert.ok(mailboxChatCss.includes(".mail-chat .mc-eps-inline"));
    assert.ok(!mailboxChatCss.includes("mc-eps-slot"));

    assert.ok(appJs.includes('params.set("scoreGrade", scoreGrade)'));
    assert.ok(appJs.includes('<div class="list-item-title expert-title">${typeof ExpertPriorityScore !== "undefined" ? ExpertPriorityScore.renderBadge(contact.priorityScore) : ""}<span class="expert-name-text" title="${escapeHtml(contact.displayName || contact.email || contact.orcidId)}">${escapeHtml(contact.displayName || contact.email || contact.orcidId)}</span></div>'));
    assert.ok(appJs.includes("expertScoreGradeFilter"));
    assert.ok(contactDetailsJs.includes("默认排序（按优先评分降序）"));
    assert.ok(contactDetailsJs.includes("fp-sub-identity"), "Chinese name and email should live on dedicated sub-identity line");
    assert.ok(contactDetailsJs.includes("fp-list-attrs"), "research/match/title attributes should share compact row");
    assert.ok(contactDetailsJs.includes("scoreBadge.after(badge)"), "serial badge must sit after score badge");
});
