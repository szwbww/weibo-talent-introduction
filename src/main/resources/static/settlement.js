(function (root, factory) {
    if (typeof module === "object" && module.exports) {
        module.exports = factory();
    } else {
        root.SettlementView = factory();
    }
})(typeof self !== "undefined" ? self : this, function () {
    "use strict";

    const TIER_OPTIONS = [
        { value: "NONE", label: "未选择 (¥0)" },
        { value: "OTHER_ONLY", label: "除护照外材料 (¥100)" },
        { value: "PASSPORT_ONLY", label: "仅完整护照 (¥300)" },
        { value: "FULL_SET", label: "全套材料齐套 (¥500)" }
    ];

    const MEETING_DECISIONS = [
        { value: "INCLUDED", label: "计入本期 (¥100)" },
        { value: "DEFERRED", label: "排除顺延 (¥0)" },
        { value: "EXCLUDED", label: "不计入/爽约 (¥0)" }
    ];

    function esc(str) {
        return String(str == null ? "" : str)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;")
            .replace(/'/g, "&#39;");
    }

    function formatMoney(n) {
        const val = Number(n || 0);
        return "¥" + val.toLocaleString("zh-CN");
    }

    /** Compute ISO week key YYYY-Www for a Date in UTC/local date components. */
    function toIsoWeekKey(date) {
        const d = new Date(Date.UTC(date.getFullYear(), date.getMonth(), date.getDate()));
        const dayNum = d.getUTCDay() || 7;
        d.setUTCDate(d.getUTCDate() + 4 - dayNum);
        const yearStart = new Date(Date.UTC(d.getUTCFullYear(), 0, 1));
        const weekNo = Math.ceil((((d - yearStart) / 86400000) + 1) / 7);
        return `${d.getUTCFullYear()}-W${String(weekNo).padStart(2, "0")}`;
    }

    function toMonthKey(date) {
        return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}`;
    }

    function shiftPeriodKey(periodType, periodKey, delta) {
        if (periodType === "MONTHLY") {
            const m = /^(\d{4})-(\d{2})$/.exec(String(periodKey || ""));
            const base = m ? new Date(Number(m[1]), Number(m[2]) - 1 + delta, 1) : new Date();
            return toMonthKey(base);
        }
        const m = /^(\d{4})-W(\d{2})$/.exec(String(periodKey || ""));
        if (!m) return toIsoWeekKey(new Date());
        const year = Number(m[1]);
        const week = Number(m[2]);
        // Jan 4 is always in ISO week 1
        const jan4 = new Date(Date.UTC(year, 0, 4));
        const jan4Day = jan4.getUTCDay() || 7;
        const week1Monday = new Date(jan4.getTime() - (jan4Day - 1) * 86400000);
        const target = new Date(week1Monday.getTime() + (week - 1 + delta) * 7 * 86400000);
        return toIsoWeekKey(new Date(target.getUTCFullYear(), target.getUTCMonth(), target.getUTCDate()));
    }

    function createController(deps) {
        const apiFn = deps.api;
        const notify = deps.notify || function () {};
        const confirmFn = deps.confirm || function (msg) { return typeof window !== "undefined" ? window.confirm(msg) : true; };
        const basePath = deps.basePath || "";
        const getContainer = deps.getContainer;

        const state = {
            roleCode: "fyl",
            roles: [{ roleCode: "fyl", displayName: "fyl" }],
            periodType: "WEEKLY",
            periodKey: toIsoWeekKey(new Date()),
            activeTab: "meetings",
            statement: null,
            history: [],
            loading: false,
            saving: false
        };

        async function loadRoles() {
            try {
                const list = await apiFn("/api/expert-roles");
                if (Array.isArray(list) && list.length > 0) {
                    state.roles = list;
                    if (!list.some((r) => r.roleCode === state.roleCode)) {
                        state.roleCode = list[0].roleCode;
                    }
                }
            } catch (_) {
                // Keep default fyl role if endpoint unavailable
            }
        }

        async function loadHistory() {
            try {
                const qs = new URLSearchParams({
                    roleCode: state.roleCode,
                    periodType: state.periodType
                });
                state.history = await apiFn(`/api/settlement/statements?${qs.toString()}`);
            } catch (_) {
                state.history = [];
            }
        }

        async function loadStatement() {
            state.loading = true;
            render();
            try {
                const qs = new URLSearchParams({
                    roleCode: state.roleCode,
                    periodType: state.periodType,
                    periodKey: state.periodKey
                });
                const [stmt] = await Promise.all([
                    apiFn(`/api/settlement/statement?${qs.toString()}`),
                    loadHistory()
                ]);
                state.statement = stmt;
                if (stmt && stmt.periodKey) {
                    state.periodKey = stmt.periodKey;
                }
            } catch (err) {
                notify(err.message || "加载对账单失败", "error");
            } finally {
                state.loading = false;
                render();
            }
        }

        async function init() {
            await loadRoles();
            await loadStatement();
        }

        async function updateMeeting(eventId, decision, note) {
            if (!state.statement || state.saving) return;
            state.saving = true;
            try {
                state.statement = await apiFn(
                    `/api/settlement/statements/${state.statement.id}/meetings/${eventId}`,
                    {
                        method: "PUT",
                        body: JSON.stringify({ decision, note })
                    }
                );
                await loadHistory();
                notify("已更新会议结算状态", "success");
            } catch (err) {
                notify(err.message || "更新失败", "error");
            } finally {
                state.saving = false;
                render();
            }
        }

        async function updateMaterial(contactId, confirmedTier, included, note) {
            if (!state.statement || state.saving) return;
            state.saving = true;
            try {
                state.statement = await apiFn(
                    `/api/settlement/statements/${state.statement.id}/materials/${contactId}`,
                    {
                        method: "PUT",
                        body: JSON.stringify({ confirmedTier, included, note })
                    }
                );
                await loadHistory();
                notify("已更新材料提成明细", "success");
            } catch (err) {
                notify(err.message || "更新失败", "error");
            } finally {
                state.saving = false;
                render();
            }
        }

        async function updateStatementNote(note) {
            if (!state.statement || state.saving) return;
            state.saving = true;
            try {
                state.statement = await apiFn(
                    `/api/settlement/statements/${state.statement.id}/note`,
                    {
                        method: "PUT",
                        body: JSON.stringify({ note })
                    }
                );
                notify("已保存账单备注", "success");
            } catch (err) {
                notify(err.message || "保存备注失败", "error");
            } finally {
                state.saving = false;
                render();
            }
        }

        async function transitionStatus(action, confirmMessage, successMessage) {
            if (!state.statement || state.saving) return;
            if (confirmMessage && !confirmFn(confirmMessage)) return;
            state.saving = true;
            try {
                state.statement = await apiFn(
                    `/api/settlement/statements/${state.statement.id}/${action}`,
                    { method: "POST" }
                );
                await loadHistory();
                notify(successMessage, "success");
            } catch (err) {
                notify(err.message || "操作失败", "error");
            } finally {
                state.saving = false;
                render();
            }
        }

        function exportExcel() {
            if (!state.statement) return;
            const url = `${basePath}/api/settlement/statements/${state.statement.id}/export.xlsx`;
            if (typeof window !== "undefined") {
                window.location.href = url;
            }
        }

        function renderMeetingsTable(stmt, isDraft) {
            const rows = stmt.meetings || [];
            if (rows.length === 0) {
                return `<div class="settlement-empty">本周期暂无绑定该员工的会议记录（仅统计已绑定该员工且未取消的会议，以及从上期顺延过来的会议）。</div>`;
            }
            const body = rows.map((m) => {
                const excludedClass = m.decision !== "INCLUDED" ? "is-excluded" : "";
                const rolloverTag = m.rolledOverFromPeriod
                    ? `<span class="settlement-chip rollover">顺延自 ${esc(m.rolledOverFromPeriod)}</span>`
                    : "";
                const minutesTag = m.hasMeetingMinutes
                    ? `<span class="settlement-chip passport">有纪要</span>`
                    : `<span class="settlement-chip muted">无纪要</span>`;
                const decisionCell = isDraft
                    ? `<select class="settlement-inline-select ${m.decision === "INCLUDED" ? "is-selected" : "is-unselected"}" data-action="meeting-decision" data-event-id="${m.meetingCalendarEventId}">
                        ${MEETING_DECISIONS.map((opt) => `<option value="${opt.value}"${opt.value === m.decision ? " selected" : ""}>${esc(opt.label)}</option>`).join("")}
                       </select>`
                    : `<span class="settlement-chip ${m.decision === "INCLUDED" ? "passport" : "muted"}">${esc(m.decisionLabel)}</span>`;
                const noteCell = isDraft
                    ? `<input type="text" class="settlement-note-input" data-action="meeting-note" data-event-id="${m.meetingCalendarEventId}" value="${esc(m.note || "")}" placeholder="填写备注（回车或失焦保存）" maxlength="500">`
                    : `<span>${esc(m.note || "-")}</span>`;
                return `
                    <tr class="${excludedClass}">
                        <td class="settlement-col-expert">
                            <div class="settlement-expert-name">${esc(m.expertName)}</div>
                            <div class="settlement-expert-email">${esc(m.expertEmail)}</div>
                        </td>
                        <td class="settlement-col-time">
                            <div>${esc(m.meetingStartsAtBeijing)} ~ ${esc((m.meetingEndsAtBeijing || "").slice(-5))}</div>
                            <div class="settlement-tags" style="margin-top:4px;">${minutesTag}${rolloverTag}</div>
                        </td>
                        <td class="settlement-col-tier">${decisionCell}</td>
                        <td class="settlement-col-money settlement-money ${m.payableAmount === 0 ? "zero" : ""}">${formatMoney(m.payableAmount)}</td>
                        <td class="settlement-col-note">${noteCell}</td>
                    </tr>
                `;
            }).join("");

            return `
                <div class="settlement-table-wrap">
                    <table class="settlement-table">
                        <thead>
                            <tr>
                                <th class="settlement-col-expert">专家</th>
                                <th class="settlement-col-time">会议时间（北京时间）</th>
                                <th class="settlement-col-tier">计费状态</th>
                                <th class="settlement-col-money">应付金额</th>
                                <th class="settlement-col-note">备注</th>
                            </tr>
                        </thead>
                        <tbody>${body}</tbody>
                    </table>
                </div>
            `;
        }

        function renderMaterialsTable(stmt, isDraft) {
            const rows = stmt.materials || [];
            if (rows.length === 0) {
                return `<div class="settlement-empty">本周期暂无待结算材料提成的绑定专家（已全套结清 ¥500 的专家不会重复出现）。</div>`;
            }
            const body = rows.map((m) => {
                const excludedClass = !m.included ? "is-excluded" : "";
                const meetingBadge = m.hasMeeting
                    ? `<span class="settlement-chip muted">已开会</span>`
                    : `<span class="settlement-chip no-meeting">未开会·仅材料</span>`;
                const rolloverTag = m.rolledOverFromPeriod
                    ? `<span class="settlement-chip rollover">顺延自 ${esc(m.rolledOverFromPeriod)}</span>`
                    : "";
                const matChips = (m.materialLabels || []).map((lbl) =>
                    `<span class="settlement-chip ${lbl === "护照" ? "passport" : ""}">${esc(lbl)}</span>`
                ).join("");
                const tierStateClass = m.confirmedTier && m.confirmedTier !== "NONE" ? "is-selected" : "is-unselected";
                const tierCell = isDraft
                    ? `<select class="settlement-inline-select ${tierStateClass}" data-action="material-tier" data-contact-id="${m.expertContactId}" ${!m.included ? "disabled" : ""}>
                        ${TIER_OPTIONS.map((opt) => `<option value="${opt.value}"${opt.value === m.confirmedTier ? " selected" : ""}>${esc(opt.label)}</option>`).join("")}
                       </select>`
                    : `<span>${esc(m.confirmedTierLabel)}</span>`;
                const includeCell = isDraft
                    ? `<button type="button" class="button small ${m.included ? "secondary" : "primary"}" data-action="material-toggle" data-contact-id="${m.expertContactId}">
                        ${m.included ? "排除顺延" : "恢复计入"}
                       </button>`
                    : `<span class="settlement-chip ${m.included ? "passport" : "rollover"}">${m.included ? "计入本期" : "已排除顺延"}</span>`;
                const noteCell = isDraft
                    ? `<input type="text" class="settlement-note-input" data-action="material-note" data-contact-id="${m.expertContactId}" value="${esc(m.note || "")}" placeholder="填写材料备注（如护照清晰度、缺项）" maxlength="500">`
                    : `<span>${esc(m.note || "-")}</span>`;
                const diffHint = m.previouslySettledAmount > 0 && m.included && m.payableAmount > 0
                    ? `<div class="settlement-diff-hint">补差计算</div>`
                    : "";
                return `
                    <tr class="${excludedClass}">
                        <td class="settlement-col-expert">
                            <div class="settlement-expert-name">${esc(m.expertName)}</div>
                            <div class="settlement-expert-email">${esc(m.expertEmail)}</div>
                            <div class="settlement-tags" style="margin-top:4px;">${meetingBadge}${rolloverTag}</div>
                        </td>
                        <td class="settlement-col-materials"><div class="settlement-tags">${matChips || "-"}</div></td>
                        <td class="settlement-col-tier">${tierCell}</td>
                        <td class="settlement-col-money settlement-money ${m.previouslySettledAmount === 0 ? "zero" : ""}">${formatMoney(m.previouslySettledAmount)}</td>
                        <td class="settlement-col-money">
                            <div class="settlement-money ${m.payableAmount === 0 ? "zero" : ""}">${formatMoney(m.payableAmount)}</div>
                            ${diffHint}
                        </td>
                        <td class="settlement-col-action">${includeCell}</td>
                        <td class="settlement-col-note">${noteCell}</td>
                    </tr>
                `;
            }).join("");

            return `
                <div class="settlement-table-wrap">
                    <table class="settlement-table">
                        <thead>
                            <tr>
                                <th class="settlement-col-expert">专家</th>
                                <th class="settlement-col-materials">已提交材料</th>
                                <th class="settlement-col-tier">确认档位</th>
                                <th class="settlement-col-money">历史已结</th>
                                <th class="settlement-col-money">本期应付</th>
                                <th class="settlement-col-action">本期处理</th>
                                <th class="settlement-col-note">备注</th>
                            </tr>
                        </thead>
                        <tbody>${body}</tbody>
                    </table>
                </div>
            `;
        }

        function render() {
            const root = getContainer();
            if (!root) return;

            const stmt = state.statement;
            const isDraft = stmt && stmt.status === "DRAFT";
            const isConfirmed = stmt && stmt.status === "CONFIRMED";
            const isPaid = stmt && stmt.status === "PAID";

            const roleOptions = state.roles.map((r) =>
                `<option value="${esc(r.roleCode)}"${r.roleCode === state.roleCode ? " selected" : ""}>${esc(r.displayName || r.roleCode)}</option>`
            ).join("");

            const historyOptions = [
                `<option value="">历史账单 (${state.history.length})</option>`,
                ...state.history.map((h) =>
                    `<option value="${esc(h.periodKey)}"${stmt && h.periodKey === stmt.periodKey ? " selected" : ""}>${esc(h.periodKey)} · ${esc(h.statusLabel)} · ${formatMoney(h.grandTotal)}</option>`
                )
            ].join("");

            let contentHtml = `<div class="settlement-empty">正在加载对账数据…</div>`;
            if (stmt) {
                const tableHtml = state.activeTab === "meetings"
                    ? renderMeetingsTable(stmt, isDraft)
                    : renderMaterialsTable(stmt, isDraft);

                contentHtml = `
                    <div class="settlement-kpis">
                        <div class="settlement-kpi accent">
                            <span class="settlement-kpi-label">本期应付总额</span>
                            <span class="settlement-kpi-value">${formatMoney(stmt.grandTotal)}</span>
                            <span class="settlement-kpi-sub">
                                <span class="settlement-status-pill ${esc(stmt.status)}">${esc(stmt.statusLabel)}</span>
                            </span>
                        </div>
                        <div class="settlement-kpi">
                            <span class="settlement-kpi-label">会议费小计</span>
                            <span class="settlement-kpi-value">${formatMoney(stmt.meetingTotal)}</span>
                            <span class="settlement-kpi-sub">有效 ${stmt.meetingCount} 场 × ¥${stmt.meetingUnitFee}（排除/顺延 ${stmt.meetingExcludedOrDeferredCount} 场）</span>
                        </div>
                        <div class="settlement-kpi">
                            <span class="settlement-kpi-label">材料提成小计</span>
                            <span class="settlement-kpi-value">${formatMoney(stmt.materialTotal)}</span>
                            <span class="settlement-kpi-sub">计费 ${stmt.materialCount} 人（排除顺延 ${stmt.materialExcludedCount} 人，含跨期补差）</span>
                        </div>
                        <div class="settlement-kpi">
                            <span class="settlement-kpi-label">顺延与核对信息</span>
                            <span class="settlement-kpi-value">${stmt.rolloverCount} 条</span>
                            <span class="settlement-kpi-sub">${isPaid ? `已打款：${esc(stmt.paidBy || "-")} ${esc(stmt.paidAt || "")}` : isConfirmed ? `已锁单：${esc(stmt.confirmedBy || "-")} ${esc(stmt.confirmedAt || "")}` : "排除项将自动顺延至最新周期"}</span>
                        </div>
                    </div>

                    <div class="settlement-card">
                        <div class="settlement-tabs-bar">
                            <div class="settlement-subtabs">
                                <button type="button" class="settlement-subtab ${state.activeTab === "meetings" ? "active" : ""}" data-subtab="meetings">
                                    会议费明细 (${(stmt.meetings || []).length})
                                </button>
                                <button type="button" class="settlement-subtab ${state.activeTab === "materials" ? "active" : ""}" data-subtab="materials">
                                    材料提成明细 (${(stmt.materials || []).length})
                                </button>
                            </div>
                            <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
                                <input type="text" class="settlement-note-input settlement-statement-note" data-action="statement-note" value="${esc(stmt.note || "")}" placeholder="账单总备注（回车或失焦保存）" maxlength="1000">
                            </div>
                        </div>
                        ${tableHtml}
                        <div class="settlement-footer-note">
                            <span>统计口径：仅统计已绑定员工 <strong>${esc(stmt.roleDisplayName)}</strong> 的专家；未开会但已交材料的专家同样进入提成明细；手动排除的条目自动顺延至最新周期。</span>
                            <span>档位标准：除护照外材料 ¥100 ｜ 仅完整护照 ¥300 ｜ 全套齐套 ¥500（按历史已结自动补差）</span>
                        </div>
                    </div>
                `;
            }

            root.innerHTML = `
                <div class="settlement-toolbar">
                    <div class="settlement-toolbar-left">
                        <label class="settlement-field">
                            <span>结算员工</span>
                            <select data-action="role-select">${roleOptions}</select>
                        </label>
                        <div class="settlement-seg" role="group" aria-label="结算周期类型">
                            <button type="button" class="${state.periodType === "WEEKLY" ? "active" : ""}" data-period-type="WEEKLY">按周</button>
                            <button type="button" class="${state.periodType === "MONTHLY" ? "active" : ""}" data-period-type="MONTHLY">按月</button>
                        </div>
                        <div class="settlement-period-nav">
                            <button type="button" class="button secondary small" data-action="period-prev">上一周期</button>
                            <span class="settlement-period-label">${esc(stmt ? stmt.periodLabel : state.periodKey)}</span>
                            <button type="button" class="button secondary small" data-action="period-next">下一周期</button>
                            <button type="button" class="button secondary small" data-action="period-current">当前周期</button>
                        </div>
                        <label class="settlement-field">
                            <select data-action="history-select">${historyOptions}</select>
                        </label>
                    </div>
                    <div class="settlement-toolbar-right">
                        <button type="button" class="button secondary small" data-action="refresh" ${state.loading ? "disabled" : ""}>刷新数据</button>
                        ${isDraft ? `<button type="button" class="button primary small" data-action="confirm">确认锁单</button>` : ""}
                        ${isConfirmed ? `<button type="button" class="button secondary small" data-action="reopen">解锁重核</button>` : ""}
                        ${isConfirmed ? `<button type="button" class="button primary small" data-action="mark-paid">标记已打款</button>` : ""}
                        <button type="button" class="button secondary small" data-action="export-excel" ${!stmt ? "disabled" : ""}>导出 Excel</button>
                    </div>
                </div>
                ${contentHtml}
            `;

            bindEvents(root);
        }

        function bindEvents(root) {
            const roleSel = root.querySelector('[data-action="role-select"]');
            if (roleSel) {
                roleSel.addEventListener("change", () => {
                    state.roleCode = roleSel.value;
                    loadStatement();
                });
            }
            root.querySelectorAll("[data-period-type]").forEach((btn) => {
                btn.addEventListener("click", () => {
                    const nextType = btn.dataset.periodType;
                    if (nextType === state.periodType) return;
                    state.periodType = nextType;
                    state.periodKey = nextType === "MONTHLY" ? toMonthKey(new Date()) : toIsoWeekKey(new Date());
                    loadStatement();
                });
            });
            const prevBtn = root.querySelector('[data-action="period-prev"]');
            if (prevBtn) prevBtn.addEventListener("click", () => {
                state.periodKey = shiftPeriodKey(state.periodType, state.periodKey, -1);
                loadStatement();
            });
            const nextBtn = root.querySelector('[data-action="period-next"]');
            if (nextBtn) nextBtn.addEventListener("click", () => {
                state.periodKey = shiftPeriodKey(state.periodType, state.periodKey, 1);
                loadStatement();
            });
            const curBtn = root.querySelector('[data-action="period-current"]');
            if (curBtn) curBtn.addEventListener("click", () => {
                state.periodKey = state.periodType === "MONTHLY" ? toMonthKey(new Date()) : toIsoWeekKey(new Date());
                loadStatement();
            });
            const histSel = root.querySelector('[data-action="history-select"]');
            if (histSel) histSel.addEventListener("change", () => {
                if (histSel.value) {
                    state.periodKey = histSel.value;
                    loadStatement();
                }
            });
            const refreshBtn = root.querySelector('[data-action="refresh"]');
            if (refreshBtn) refreshBtn.addEventListener("click", () => loadStatement());
            const confirmBtn = root.querySelector('[data-action="confirm"]');
            if (confirmBtn) confirmBtn.addEventListener("click", () =>
                transitionStatus("confirm", "确认锁定本期对账单？锁定后金额将作为历史已结基准冻结。", "对账单已确认锁定"));
            const reopenBtn = root.querySelector('[data-action="reopen"]');
            if (reopenBtn) reopenBtn.addEventListener("click", () =>
                transitionStatus("reopen", "确定解锁该对账单并重新核对吗？", "对账单已解锁为核对中"));
            const paidBtn = root.querySelector('[data-action="mark-paid"]');
            if (paidBtn) paidBtn.addEventListener("click", () =>
                transitionStatus("mark-paid", "确认标记本期对账单为已打款？", "已标记为已打款"));
            const exportBtn = root.querySelector('[data-action="export-excel"]');
            if (exportBtn) exportBtn.addEventListener("click", exportExcel);

            root.querySelectorAll("[data-subtab]").forEach((btn) => {
                btn.addEventListener("click", () => {
                    state.activeTab = btn.dataset.subtab;
                    render();
                });
            });

            // Meeting decision & note
            root.querySelectorAll('[data-action="meeting-decision"]').forEach((sel) => {
                sel.addEventListener("change", () => {
                    const eventId = Number(sel.dataset.eventId);
                    const item = (state.statement.meetings || []).find((x) => x.meetingCalendarEventId === eventId);
                    updateMeeting(eventId, sel.value, item ? item.note : null);
                });
            });
            root.querySelectorAll('[data-action="meeting-note"]').forEach((inp) => {
                const save = () => {
                    const eventId = Number(inp.dataset.eventId);
                    const item = (state.statement.meetings || []).find((x) => x.meetingCalendarEventId === eventId);
                    if (!item || (item.note || "") === inp.value.trim()) return;
                    updateMeeting(eventId, item.decision, inp.value.trim());
                };
                inp.addEventListener("blur", save);
                inp.addEventListener("keydown", (e) => { if (e.key === "Enter") { e.preventDefault(); inp.blur(); } });
            });

            // Material tier, toggle & note
            root.querySelectorAll('[data-action="material-tier"]').forEach((sel) => {
                sel.addEventListener("change", () => {
                    const contactId = Number(sel.dataset.contactId);
                    const item = (state.statement.materials || []).find((x) => x.expertContactId === contactId);
                    if (!item) return;
                    updateMaterial(contactId, sel.value, item.included, item.note);
                });
            });
            root.querySelectorAll('[data-action="material-toggle"]').forEach((btn) => {
                btn.addEventListener("click", () => {
                    const contactId = Number(btn.dataset.contactId);
                    const item = (state.statement.materials || []).find((x) => x.expertContactId === contactId);
                    if (!item) return;
                    updateMaterial(contactId, item.confirmedTier, !item.included, item.note);
                });
            });
            root.querySelectorAll('[data-action="material-note"]').forEach((inp) => {
                const save = () => {
                    const contactId = Number(inp.dataset.contactId);
                    const item = (state.statement.materials || []).find((x) => x.expertContactId === contactId);
                    if (!item || (item.note || "") === inp.value.trim()) return;
                    updateMaterial(contactId, item.confirmedTier, item.included, inp.value.trim());
                };
                inp.addEventListener("blur", save);
                inp.addEventListener("keydown", (e) => { if (e.key === "Enter") { e.preventDefault(); inp.blur(); } });
            });

            // Statement note
            const stmtNote = root.querySelector('[data-action="statement-note"]');
            if (stmtNote) {
                const saveStmtNote = () => {
                    if (!state.statement || (state.statement.note || "") === stmtNote.value.trim()) return;
                    updateStatementNote(stmtNote.value.trim());
                };
                stmtNote.addEventListener("blur", saveStmtNote);
                stmtNote.addEventListener("keydown", (e) => { if (e.key === "Enter") { e.preventDefault(); stmtNote.blur(); } });
            }
        }

        return {
            state,
            init,
            loadStatement,
            updateMeeting,
            updateMaterial,
            transitionStatus,
            render
        };
    }

    return {
        TIER_OPTIONS,
        MEETING_DECISIONS,
        toIsoWeekKey,
        toMonthKey,
        shiftPeriodKey,
        createController
    };
});
