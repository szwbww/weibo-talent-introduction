"use strict";
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const assert = require("node:assert/strict");
const EnterpriseView = require("../../main/resources/static/enterprises.js");

const staticDir = path.join(__dirname, "../../main/resources/static");
const indexHtml = fs.readFileSync(path.join(staticDir, "index.html"), "utf8");
const appJs = fs.readFileSync(path.join(staticDir, "app.js"), "utf8");
const enterprisesCss = fs.readFileSync(path.join(staticDir, "enterprises.css"), "utf8");

test("index.html registers enterprises view hidden by default with unified cache key", () => {
    const keyMatch = indexHtml.match(/styles\.css\?v=([^"'&<>]+)/);
    assert.ok(keyMatch, "index.html must define styles.css ?v= key");
    const key = keyMatch[1];
    assert.ok(indexHtml.includes(`href="enterprises.css?v=${key}"`));
    assert.ok(indexHtml.includes(`src="enterprises.js?v=${key}"`));
    assert.match(indexHtml, /<button class="nav-tab" data-view="enterprises" hidden>/);
    const contactsAt = indexHtml.indexOf('data-view="contacts"');
    const enterprisesAt = indexHtml.indexOf('data-view="enterprises"');
    const mailboxAt = indexHtml.indexOf('data-view="mailbox"');
    assert.ok(contactsAt > -1 && enterprisesAt > contactsAt && enterprisesAt < mailboxAt, "enterprises tab must sit directly under contacts");
    assert.ok(indexHtml.includes('<section class="view" id="view-enterprises"><div id="enterprisesRoot" class="enterprises-root"></div></section>'));
});

test("app.js enforces strictly admin-only visibility and navigation for enterprises tab", () => {
    assert.ok(appJs.includes('enterprises: ["企业库"'));
    assert.ok(appJs.includes('if (view === "enterprises" && state.authIdentity && state.authIdentity !== "admin:admin") return;'));
    assert.ok(appJs.includes("const isSuperAdmin = identity === \"admin:admin\";"));
    assert.ok(appJs.includes("if (enterprisesNavTab) enterprisesNavTab.hidden = !isSuperAdmin;"));
    assert.ok(appJs.includes("async function loadEnterprisesView()"));
    const loadFn = appJs.slice(appJs.indexOf("async function loadEnterprisesView()"), appJs.indexOf("async function loadEnterprisesView()") + 550);
    assert.ok(loadFn.includes("basePath: contextPath"));
});

test("enterprises.css uses opaque modal surface and console light-grey dark theme parity", () => {
    assert.ok(enterprisesCss.includes(".ent-modal {"));
    assert.ok(enterprisesCss.includes("background: #ffffff;"));
    assert.ok(enterprisesCss.includes(':root[data-console-theme="dark"] .console-ui .ent-toolbar'));
    assert.ok(enterprisesCss.includes("background: #e9ebee;"));
    assert.ok(enterprisesCss.includes("background: #eceef1;"));
    assert.ok(!enterprisesCss.includes("#161d2b"), "dark theme must follow console light-grey panels, not dark navy");
});

test("EnterpriseView defaults province to 江苏省 and builds filter/export URLs accurately", async () => {
    assert.equal(EnterpriseView.DEFAULT_PROVINCE, "江苏省");
    const calls = [];
    const api = async (url, opts) => {
        calls.push({ url, method: (opts && opts.method) || "GET", body: opts && opts.body });
        return {
            items: [
                {
                    id: 1,
                    name: "江苏艾森半导体材料股份有限公司",
                    province: "江苏省",
                    city: "苏州市",
                    district: "昆山市",
                    zone: "千灯镇",
                    tags: ["愿意配合"],
                    wordCloud: [
                        { term: "光刻胶", category: "RD", weight: 5 },
                        { term: "科创板上市", category: "HIGHLIGHT", weight: 5 }
                    ],
                    rdSummary: "半导体电镀液、光刻胶",
                    profile: "专注半导体材料",
                    cooperationStatus: "ACTIVE",
                    cooperationStatusLabel: "正常配合",
                    remark: "QM匹配企业"
                }
            ],
            total: 1,
            page: 1,
            size: 20,
            allTotal: 149,
            filterOptions: {
                provinces: ["江苏省"],
                cities: ["苏州市"],
                districts: ["吴中区", "常熟市", "昆山市"],
                tags: [{ tag: "愿意配合", count: 15 }]
            }
        };
    };

    let html = "";
    const container = {
        set innerHTML(v) { html = v; },
        get innerHTML() { return html; },
        querySelector: () => null,
        querySelectorAll: () => []
    };

    const ctrl = EnterpriseView.createController({
        api,
        notify: () => {},
        basePath: "/talent",
        getContainer: () => container
    });

    await ctrl.init();
    assert.equal(calls.length, 1);
    assert.ok(calls[0].url.includes("province=%E6%B1%9F%E8%8B%8F%E7%9C%81"), "initial query must default to province=江苏省");
    assert.ok(html.includes("江苏艾森半导体材料股份有限公司"));
    assert.ok(html.includes("愿意配合"));
    assert.ok(html.includes("光刻胶"));
    assert.ok(html.includes("导出 Excel"));

    const filteredExport = EnterpriseView.buildExportUrl("/talent", {
        province: "江苏省",
        city: "苏州市",
        district: "昆山市",
        tag: "愿意配合"
    }, []);
    assert.ok(filteredExport.startsWith("/talent/api/enterprises/export.xlsx?"));
    assert.ok(filteredExport.includes("province=%E6%B1%9F%E8%8B%8F%E7%9C%81"));
    assert.ok(filteredExport.includes("district=%E6%98%86%E5%B1%B1%E5%B8%82"));
    assert.ok(filteredExport.includes("tag=%E6%84%BF%E6%84%8F%E9%85%8D%E5%90%88"));

    const selectedExport = EnterpriseView.buildExportUrl("/talent", { province: "江苏省" }, [1, 2]);
    assert.equal(selectedExport, "/talent/api/enterprises/export.xlsx?ids=1&ids=2");
});
