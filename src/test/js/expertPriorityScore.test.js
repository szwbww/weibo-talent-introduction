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
const appJs = fs.readFileSync(path.join(staticDir, "app.js"), "utf8");

function loadEpsModule() {
    const sandbox = { window: {} };
    sandbox.globalThis = sandbox;
    vm.runInNewContext(epsSource, sandbox);
    return sandbox.window.ExpertPriorityScore;
}

test("ExpertPriorityScore.renderBadge renders grade, score, overseas Chinese and cap markers", () => {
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
    assert.ok(html.includes('eps-grade-S'));
    assert.ok(html.includes("S 89"));
    assert.ok(html.includes("华人"));
    assert.ok(html.includes("核数聚"));

    const cappedHtml = eps.renderBadge({
        grade: "D",
        totalScore: 30,
        priorityGroup: "P_WARN",
        capped: true,
        capReasons: ["任职地在中国大陆"]
    });
    assert.ok(cappedHtml.includes("eps-grade-D"));
    assert.ok(cappedHtml.includes("封顶"));
});

test("ExpertPriorityScore override dialog uses opaque background (never translucent --panel-bg)", () => {
    const dialogBlock = epsCss.match(/dialog\.eps-dialog\s*\{[\s\S]*?\}/);
    assert.ok(dialogBlock, "dialog.eps-dialog CSS rule must exist");
    assert.ok(!dialogBlock[0].includes("--panel-bg"), "dialog must not use translucent --panel-bg");
    assert.ok(dialogBlock[0].includes("#ffffff"), "dialog must define opaque white background");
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

test("contact-details.js restores default list title row and recalculation action", () => {
    assert.ok(contactDetailsJs.includes("fp-list-title"));
    assert.ok(contactDetailsJs.includes("data-list-title"));
    assert.ok(contactDetailsJs.includes("ed.professionalTitle||contact?.employment"));
    assert.ok(contactDetailsJs.includes("fpRecalcScoresBtn"));
    assert.ok(contactDetailsJs.includes("/api/experts/priority-scores/recalculate-all"));
});

test("mailbox-chat.js and app.js wire SCORE_DESC/scoreGrade and badge rendering", () => {
    assert.ok(mailboxChatJs.includes('<option value="SCORE_DESC">按优先评分降序</option>'));
    assert.ok(mailboxChatJs.includes("mailboxFilterScoreGrade"));
    assert.ok(mailboxChatJs.includes('params.set("scoreGrade", filters.scoreGrade)'));
    assert.ok(mailboxChatJs.includes("ExpertPriorityScore.renderBadge(item.priorityScore)"));
    assert.ok(mailboxChatJs.includes("eps-detail-slot"));

    assert.ok(appJs.includes('params.set("scoreGrade", scoreGrade)'));
    assert.ok(appJs.includes("ExpertPriorityScore.renderBadge(contact.priorityScore)"));
    assert.ok(appJs.includes("expertScoreGradeFilter"));
});
