/* 专家优先评分前端共享模块（V4）：极简 5px 徽章、详情姓名旁零额外行浮层、人工微调弹窗 */
(function (root) {
    "use strict";

    const GROUP_LABELS = {
        P1_OC_T1: "P1 欧美日韩以澳加",
        P2_OC_OTHER: "P2 其他海外国家",
        P3_T1: "P3-一档 欧洲+美日韩以",
        P3_T2: "P3-二档 南美/亚他/土耳其",
        P3_T3: "P3-三档 非洲/印巴",
        P_WARN: "国内任职预警"
    };

    const GRADE_OPTIONS = [
        { value: "S", label: "S级 (≥72)" },
        { value: "A", label: "A级 (59-71)" },
        { value: "B", label: "B级 (48-58)" },
        { value: "C", label: "C级 (36-47)" },
        { value: "D", label: "D级 (≤35/预警)" }
    ];

    function esc(value) {
        return String(value == null ? "" : value)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;")
            .replace(/'/g, "&#39;");
    }

    function callApi(url, options) {
        if (typeof root.api === "function") {
            return root.api(url, options);
        }
        return fetch(url, Object.assign({ credentials: "same-origin" }, options)).then(async (resp) => {
            const text = await resp.text();
            const data = text ? JSON.parse(text) : null;
            if (!resp.ok) {
                throw new Error((data && data.message) || `请求失败 (${resp.status})`);
            }
            return data;
        });
    }

    function groupLabel(code) {
        return GROUP_LABELS[String(code || "")] || String(code || "");
    }

    function gradeLabel(grade) {
        const g = String(grade || "").toUpperCase();
        return g ? `${g}级` : "";
    }

    function buildBadgeTitle(summary) {
        const grade = String(summary.grade || "").toUpperCase();
        const score = Number(summary.totalScore);
        const entNames = Array.isArray(summary.matchedEnterprises)
            ? summary.matchedEnterprises.map((e) => e.shortName || e.name).filter(Boolean).join("、")
            : "";
        return [
            `优先评分 ${grade}级 · ${score}分`,
            groupLabel(summary.priorityGroup),
            entNames ? `适配：${entNames}` : "",
            summary.capped && Array.isArray(summary.capReasons) && summary.capReasons.length
                ? `封顶：${summary.capReasons.join("；")}`
                : ""
        ].filter(Boolean).join(" | ");
    }

    /** 极简列表评分徽章：只显示圆点 + 档位 + 分数，不额外堆砌标签 */
    function renderBadge(summary) {
        if (!summary || summary.totalScore == null || !summary.grade) return "";
        const grade = String(summary.grade).toUpperCase();
        if (!["S", "A", "B", "C", "D"].includes(grade)) return "";
        const score = Number(summary.totalScore);
        const capCls = summary.capped ? " eps-capped" : "";
        return `<span class="eps-badge eps-grade-${esc(grade)}${capCls}" data-role="eps-badge" data-grade="${esc(grade)}" data-score="${esc(score)}" title="${esc(buildBadgeTitle(summary))}"><span class="eps-badge-dot" aria-hidden="true"></span>${esc(grade)} ${esc(score)}</span>`;
    }

    /** 详情姓名旁内联点击徽标（零额外行） */
    function renderInlineTrigger(summary, opts) {
        const expanded = opts && opts.expanded ? "true" : "false";
        if (!summary || summary.totalScore == null || !summary.grade) {
            return `<button type="button" class="eps-trigger eps-trigger-empty" data-role="eps-trigger" aria-haspopup="dialog" aria-expanded="${expanded}" title="点击查看评分状态或重算"><span>未评分</span><span class="eps-trigger-caret" aria-hidden="true">▾</span></button>`;
        }
        const grade = String(summary.grade).toUpperCase();
        if (!["S", "A", "B", "C", "D"].includes(grade)) return "";
        const score = Number(summary.totalScore);
        const capCls = summary.capped ? " eps-capped" : "";
        return `<button type="button" class="eps-trigger eps-grade-${esc(grade)}${capCls}" data-role="eps-trigger" data-grade="${esc(grade)}" data-score="${esc(score)}" aria-haspopup="dialog" aria-expanded="${expanded}" title="${esc(buildBadgeTitle(summary))}（点击展开明细）"><span class="eps-badge-dot" aria-hidden="true"></span><span>${esc(grade)} ${esc(score)}</span><span class="eps-trigger-caret" aria-hidden="true">▾</span></button>`;
    }

    function renderPopoverHtml(detail, canEdit) {
        const s = detail && detail.summary ? detail.summary : null;
        if (!s) {
            const recalcBtn = canEdit && detail && detail.expertKey
                ? '<button type="button" class="eps-pop-btn" data-eps-action="recalc">立即计算</button>'
                : "";
            return `
                <div class="eps-pop-head">
                    <div class="eps-pop-title"><span>优先评分明细</span></div>
                    <div class="eps-pop-actions">${recalcBtn}<button type="button" class="eps-pop-close" data-eps-action="close" aria-label="关闭">×</button></div>
                </div>
                <div class="eps-pop-body"><div class="eps-empty-hint">暂未计算评分（仅跟进池专家自动评分）</div></div>
            `;
        }
        const badge = renderBadge(s);
        const ents = Array.isArray(s.matchedEnterprises) ? s.matchedEnterprises : [];
        const entsHtml = ents.length
            ? `<div class="eps-pop-ents"><span>适配配合企业：</span>${ents.map((e) => `<span class="eps-ent-inline" title="${esc(e.name)}">${esc(e.shortName || e.name)}</span>`).join("")}</div>`
            : "";
        const actionsHtml = canEdit
            ? '<button type="button" class="eps-pop-btn" data-eps-action="recalc">重算</button><button type="button" class="eps-pop-btn" data-eps-action="override">微调</button>'
            : "";
        const dims = Array.isArray(detail.breakdown) ? detail.breakdown : [];
        const dimsHtml = dims.map((d) => {
            const pct = d.maxScore > 0 ? Math.max(0, Math.min(100, Math.round((Number(d.score) / Number(d.maxScore)) * 100))) : 0;
            const ovTag = d.overridden ? '<span class="eps-dim-ov">人工锁定</span>' : "";
            return `
                <div class="eps-dim-row">
                    <div class="eps-dim-head">
                        <span>${esc(d.label)}${ovTag}</span>
                        <span class="eps-dim-score">${esc(d.score)} / ${esc(d.maxScore)}</span>
                    </div>
                    <div class="eps-dim-bar"><span style="width:${pct}%"></span></div>
                    <div class="eps-dim-desc">${esc(d.summary)}</div>
                </div>
            `;
        }).join("");
        const capHtml = s.capped && Array.isArray(s.capReasons) && s.capReasons.length
            ? `<div class="eps-cap-banner">封顶限制：${esc(s.capReasons.join("；"))}（原始 ${esc(s.rawScore)} → 封顶 ${esc(s.totalScore)} 分）</div>`
            : "";
        const noteHtml = detail.manualOverrides && detail.manualOverrides.note
            ? `<div class="eps-dim-desc"><strong>人工微调备注：</strong>${esc(detail.manualOverrides.note)}</div>`
            : "";
        return `
            <div class="eps-pop-head">
                <div class="eps-pop-title">
                    ${badge}
                    <span>优先评分</span>
                    <span class="eps-pop-group">${esc(groupLabel(s.priorityGroup))}</span>
                </div>
                <div class="eps-pop-actions">
                    ${actionsHtml}
                    <button type="button" class="eps-pop-close" data-eps-action="close" aria-label="关闭">×</button>
                </div>
            </div>
            <div class="eps-pop-body">
                <div class="eps-dim-list">${dimsHtml}</div>
                ${entsHtml}
                ${capHtml}
                ${noteHtml}
            </div>
            <div class="eps-pop-foot">
                <span>规则 ${esc(String(s.ruleVersion || "v4").toUpperCase())}</span>
                <span>${canEdit ? "点击「微调」可人工锁定单项" : "只读视图"}</span>
            </div>
        `;
    }

    function syncEnterpriseChips(container, summary) {
        if (!container || typeof container.querySelectorAll !== "function") return;
        container.querySelectorAll('[data-role="eps-ent-chip"]').forEach((node) => node.remove());
        const ents = summary && Array.isArray(summary.matchedEnterprises) ? summary.matchedEnterprises : [];
        if (!ents.length) return;
        const anchor = container.querySelector('[data-action="mc-open-expert"]') || null;
        const doc = container.ownerDocument || root.document;
        if (!doc) return;
        ents.slice(0, 2).forEach((e) => {
            const chip = doc.createElement("span");
            chip.className = "eps-ent-inline";
            chip.setAttribute("data-role", "eps-ent-chip");
            chip.setAttribute("title", `适配配合企业：${e.name || e.shortName || ""}`);
            chip.textContent = `适配:${e.shortName || e.name}`;
            if (anchor && anchor.parentNode === container) {
                container.insertBefore(chip, anchor);
            } else {
                container.appendChild(chip);
            }
        });
    }

    let activePopover = null;
    let activeTrigger = null;
    let docDismissBound = false;

    function closePopover() {
        if (activePopover && typeof activePopover.remove === "function") {
            activePopover.remove();
        }
        activePopover = null;
        if (activeTrigger) {
            activeTrigger.setAttribute("aria-expanded", "false");
        }
        activeTrigger = null;
    }

    function ensureDismissListeners() {
        const doc = root.document;
        if (docDismissBound || !doc || typeof doc.addEventListener !== "function") return;
        docDismissBound = true;
        doc.addEventListener("click", (ev) => {
            if (!activePopover) return;
            const target = ev.target;
            if (activePopover.contains && activePopover.contains(target)) return;
            if (activeTrigger && activeTrigger.contains && activeTrigger.contains(target)) return;
            closePopover();
        });
        doc.addEventListener("keydown", (ev) => {
            if (ev.key === "Escape" && activePopover) closePopover();
        });
    }

    function positionPopover(popover, trigger) {
        if (!popover || !trigger || typeof trigger.getBoundingClientRect !== "function") return;
        const rect = trigger.getBoundingClientRect();
        const vw = root.innerWidth || 1280;
        const vh = root.innerHeight || 800;
        const popW = Math.min(440, vw - 24);
        let left = rect.left;
        if (left + popW > vw - 12) left = Math.max(12, vw - 12 - popW);
        let top = rect.bottom + 6;
        const estH = popover.offsetHeight || 340;
        if (top + estH > vh - 12 && rect.top - estH - 6 > 12) {
            top = rect.top - estH - 6;
        }
        popover.style.left = `${Math.round(Math.max(12, left))}px`;
        popover.style.top = `${Math.round(Math.max(12, top))}px`;
    }

    let willingCache = null;
    function loadWillingEnterprises() {
        if (willingCache) return willingCache;
        willingCache = callApi("/api/experts/priority-scores/willing-enterprises")
            .then((res) => (Array.isArray(res && res.items) ? res.items : []))
            .catch(() => {
                willingCache = null;
                return [];
            });
        return willingCache;
    }

    function openOverrideModal(opts) {
        const detail = opts && opts.detail;
        if (!detail || !detail.expertKey) return;
        const onSaved = opts && typeof opts.onSaved === "function" ? opts.onSaved : function () {};
        const ov = detail.manualOverrides || {};
        const doc = root.document;
        if (!doc) return;

        closePopover();
        const existing = doc.getElementById("epsOverrideDialog");
        if (existing && typeof existing.remove === "function") existing.remove();

        const dialog = doc.createElement("dialog");
        dialog.id = "epsOverrideDialog";
        dialog.className = "eps-dialog";
        const ocVal = ov.overseasChinese === true ? "true" : (ov.overseasChinese === false ? "false" : "");
        const entScoreVal = ov.enterpriseScoreOverride != null ? String(ov.enterpriseScoreOverride) : "";
        const pinnedSet = new Set(Array.isArray(ov.pinnedEnterprises) ? ov.pinnedEnterprises : []);

        dialog.innerHTML = `
            <div class="eps-dialog-head">
                <h3>人工微调评分锁定（${esc(detail.expertKey)}）</h3>
                <button type="button" class="button small" data-eps-close>关闭</button>
            </div>
            <form>
                <div class="eps-dialog-body">
                    <div class="eps-field">
                        <label>海外华人/中国人身份</label>
                        <select name="overseasChinese">
                            <option value="">自动识别</option>
                            <option value="true" ${ocVal === "true" ? "selected" : ""}>锁定：是海外华人/中国人</option>
                            <option value="false" ${ocVal === "false" ? "selected" : ""}>锁定：非华人（外籍）</option>
                        </select>
                    </div>
                    <div class="eps-field">
                        <label>所在地梯队</label>
                        <select name="geoTierOverride">
                            <option value="">自动识别</option>
                            <option value="1" ${ov.geoTierOverride === "1" ? "selected" : ""}>一档（欧洲全体/美加澳新/日韩以）</option>
                            <option value="2" ${ov.geoTierOverride === "2" ? "selected" : ""}>二档（南美/亚洲其他/土耳其）</option>
                            <option value="3" ${ov.geoTierOverride === "3" ? "selected" : ""}>三档（非洲/巴基斯坦/印度/也门）</option>
                            <option value="CHINA" ${ov.geoTierOverride === "CHINA" ? "selected" : ""}>国内任职预警（封顶）</option>
                        </select>
                    </div>
                    <div class="eps-field">
                        <label>全职与合作意愿</label>
                        <select name="fullTimeIntent">
                            <option value="">自动识别</option>
                            <option value="FULL_TIME" ${ov.fullTimeIntent === "FULL_TIME" ? "selected" : ""}>明确愿意全职 (8分)</option>
                            <option value="PERIODIC_VISITS" ${ov.fullTimeIntent === "PERIODIC_VISITS" ? "selected" : ""}>支持定期来华访问 (6分)</option>
                            <option value="FLEXIBLE" ${ov.fullTimeIntent === "FLEXIBLE" ? "selected" : ""}>常规弹性/兼职合作 (4分)</option>
                            <option value="REJECTED" ${ov.fullTimeIntent === "REJECTED" ? "selected" : ""}>拒绝申报/合作 (封顶)</option>
                        </select>
                    </div>
                    <div class="eps-field">
                        <label>与中国的关系</label>
                        <select name="chinaConnection">
                            <option value="">自动识别</option>
                            <option value="DEEP" ${ov.chinaConnection === "DEEP" ? "selected" : ""}>深度联系 (7分)</option>
                            <option value="MEDIUM" ${ov.chinaConnection === "MEDIUM" ? "selected" : ""}>中度联系 (5分)</option>
                            <option value="LIGHT" ${ov.chinaConnection === "LIGHT" ? "selected" : ""}>轻度联系 (2分)</option>
                            <option value="NONE" ${ov.chinaConnection === "NONE" ? "selected" : ""}>暂无联系 (0分)</option>
                        </select>
                    </div>
                    <div class="eps-field">
                        <label>高新领域专业</label>
                        <select name="highTechField">
                            <option value="">自动识别</option>
                            <option value="CORE" ${ov.highTechField === "CORE" ? "selected" : ""}>核心高新产业 (10分)</option>
                            <option value="ENERGY_CROSS" ${ov.highTechField === "ENERGY_CROSS" ? "selected" : ""}>资源与新能源交叉 (8分)</option>
                            <option value="GENERAL_CROSS" ${ov.highTechField === "GENERAL_CROSS" ? "selected" : ""}>一般工程交叉 (6分)</option>
                            <option value="EXCLUDED" ${ov.highTechField === "EXCLUDED" ? "selected" : ""}>非目标/排除学科 (封顶)</option>
                        </select>
                    </div>
                    <div class="eps-field">
                        <label>配合企业适配分（0–8，留空自动）</label>
                        <input type="number" name="enterpriseScoreOverride" min="0" max="8" value="${esc(entScoreVal)}" placeholder="留空自动计算">
                    </div>
                    <div class="eps-field span-all">
                        <label>指定适配「愿意配合」企业（勾选后自动锁定）</label>
                        <div class="eps-ent-checklist" data-role="eps-ent-list">加载中…</div>
                    </div>
                    <div class="eps-field span-all">
                        <label>人工微调备注</label>
                        <textarea name="note" rows="2" maxlength="500" placeholder="可选：记录修正原因">${esc(ov.note || "")}</textarea>
                    </div>
                </div>
                <div class="eps-dialog-foot">
                    <span class="eps-dialog-error" data-role="eps-err"></span>
                    <button type="button" class="button small" data-eps-clear>清空锁定</button>
                    <button type="button" class="button small" data-eps-close>取消</button>
                    <button type="submit" class="button small primary">保存并重算</button>
                </div>
            </form>
        `;
        doc.body.appendChild(dialog);

        const listEl = dialog.querySelector('[data-role="eps-ent-list"]');
        loadWillingEnterprises().then((items) => {
            if (!listEl) return;
            if (!items.length) {
                listEl.textContent = "企业库暂无带「愿意配合」标签的活跃企业";
                return;
            }
            listEl.innerHTML = items.map((ent) => {
                const checked = pinnedSet.has(ent.name) ? "checked" : "";
                return `<label class="eps-ent-option" title="${esc(ent.rdSummary || "")}"><input type="checkbox" name="pinnedEnterprise" value="${esc(ent.name)}" ${checked}><span>${esc(ent.name)}</span></label>`;
            }).join("");
        });

        const errEl = dialog.querySelector('[data-role="eps-err"]');
        const close = () => {
            if (typeof dialog.close === "function" && dialog.open) dialog.close();
            if (typeof dialog.remove === "function") dialog.remove();
        };

        const submitPayload = (payload) => {
            if (errEl) errEl.textContent = "";
            const submitBtn = dialog.querySelector('button[type="submit"]');
            if (submitBtn) submitBtn.disabled = true;
            callApi(`/api/experts/priority-scores/${encodeURIComponent(detail.expertKey)}/overrides`, {
                method: "PUT",
                body: JSON.stringify(payload)
            }).then((res) => {
                if (res && res.detail) onSaved(res.detail);
                close();
            }).catch((err) => {
                if (errEl) errEl.textContent = (err && err.message) || "保存失败";
                if (submitBtn) submitBtn.disabled = false;
            });
        };

        dialog.querySelectorAll("[data-eps-close]").forEach((btn) => btn.addEventListener("click", close));
        dialog.querySelector("[data-eps-clear]").addEventListener("click", () => submitPayload({}));
        dialog.querySelector("form").addEventListener("submit", (event) => {
            event.preventDefault();
            const form = event.currentTarget;
            const ocRaw = form.overseasChinese.value;
            const entRaw = String(form.enterpriseScoreOverride.value || "").trim();
            const pinned = Array.from(form.querySelectorAll('input[name="pinnedEnterprise"]:checked')).map((el) => el.value);
            const payload = {
                overseasChinese: ocRaw === "true" ? true : (ocRaw === "false" ? false : null),
                geoTierOverride: form.geoTierOverride.value || null,
                fullTimeIntent: form.fullTimeIntent.value || null,
                chinaConnection: form.chinaConnection.value || null,
                highTechField: form.highTechField.value || null,
                enterpriseScoreOverride: entRaw !== "" ? Math.max(0, Math.min(8, Number(entRaw))) : null,
                pinnedEnterprises: pinned.length ? pinned : null,
                note: String(form.note.value || "").trim() || null
            };
            submitPayload(payload);
        });
        dialog.addEventListener("cancel", (event) => {
            event.preventDefault();
            close();
        });
        if (typeof dialog.showModal === "function") dialog.showModal();
    }

    let mountSeq = 0;
    function mountInlineTrigger(container, options) {
        if (!container) return;
        const opts = options || {};
        const expertKey = String(opts.expertKey || "").trim();
        const contactId = opts.contactId ? Number(opts.contactId) : 0;
        const canEdit = Boolean(opts.canEdit);
        const onUpdated = typeof opts.onUpdated === "function" ? opts.onUpdated : function () {};
        const enterpriseContainer = opts.enterpriseContainer || null;

        closePopover();
        if (!expertKey && !contactId) {
            container.innerHTML = "";
            return;
        }
        const token = String(++mountSeq);
        if (container.dataset) container.dataset.epsMountToken = token;

        let currentDetail = null;
        let currentSummary = opts.initialSummary || null;

        const isAlive = () => !container.dataset || container.dataset.epsMountToken === token;

        const openPopoverForCurrent = (triggerEl) => {
            const doc = root.document;
            if (!doc || !doc.body) return;
            ensureDismissListeners();
            const alreadySame = activeTrigger === triggerEl && activePopover;
            closePopover();
            if (alreadySame) return;

            const pop = doc.createElement("div");
            pop.className = "eps-popover";
            pop.setAttribute("role", "dialog");
            pop.setAttribute("aria-label", "优先评分明细");
            pop.innerHTML = renderPopoverHtml(
                currentDetail || (expertKey ? { expertKey, contactId, summary: currentSummary } : null),
                canEdit && Boolean((currentDetail && currentDetail.expertKey) || expertKey)
            );
            doc.body.appendChild(pop);
            activePopover = pop;
            activeTrigger = triggerEl;
            triggerEl.setAttribute("aria-expanded", "true");
            positionPopover(pop, triggerEl);

            const closeBtn = pop.querySelector('[data-eps-action="close"]');
            if (closeBtn) closeBtn.addEventListener("click", closePopover);

            const targetKey = (currentDetail && currentDetail.expertKey) || expertKey;
            const targetContactId = (currentDetail && currentDetail.contactId) || contactId;

            const recalcBtn = pop.querySelector('[data-eps-action="recalc"]');
            if (recalcBtn && targetKey) {
                recalcBtn.addEventListener("click", (ev) => {
                    ev.preventDefault();
                    ev.stopPropagation();
                    recalcBtn.disabled = true;
                    const q = targetContactId ? `?contactId=${targetContactId}` : "";
                    callApi(`/api/experts/priority-scores/${encodeURIComponent(targetKey)}/recalculate${q}`, {
                        method: "POST"
                    }).then((res) => {
                        if (!isAlive()) return;
                        if (res && res.detail) {
                            applyDetail(res.detail, true);
                            onUpdated(res.detail);
                        }
                    }).catch(() => {
                        recalcBtn.disabled = false;
                    });
                });
            }

            const overrideBtn = pop.querySelector('[data-eps-action="override"]');
            if (overrideBtn && currentDetail && currentDetail.expertKey) {
                overrideBtn.addEventListener("click", (ev) => {
                    ev.preventDefault();
                    ev.stopPropagation();
                    openOverrideModal({
                        detail: currentDetail,
                        onSaved: (updated) => {
                            if (!isAlive()) return;
                            applyDetail(updated, false);
                            onUpdated(updated);
                        }
                    });
                });
            }
        };

        const renderTrigger = (reopenPopover) => {
            if (!isAlive()) return;
            const wasOpen = reopenPopover && Boolean(activePopover);
            if (!currentSummary && !currentDetail && !canEdit) {
                container.innerHTML = "";
                return;
            }
            container.innerHTML = renderInlineTrigger(currentSummary, { expanded: false });
            syncEnterpriseChips(enterpriseContainer, currentSummary);
            const triggerEl = container.querySelector('[data-role="eps-trigger"]');
            if (triggerEl) {
                triggerEl.addEventListener("click", (ev) => {
                    ev.preventDefault();
                    ev.stopPropagation();
                    openPopoverForCurrent(triggerEl);
                });
                if (wasOpen) openPopoverForCurrent(triggerEl);
            }
        };

        const applyDetail = (detail, reopenPopover) => {
            currentDetail = detail;
            currentSummary = detail && detail.summary ? detail.summary : null;
            renderTrigger(reopenPopover);
        };

        if (currentSummary) {
            renderTrigger(false);
        }

        const url = contactId > 0
            ? `/api/experts/priority-scores/by-contact/${contactId}`
            : `/api/experts/priority-scores/${encodeURIComponent(expertKey)}`;

        callApi(url).then((res) => {
            if (!isAlive()) return;
            const detail = res && res.scored ? res.detail : null;
            if (detail) {
                applyDetail(detail, Boolean(activePopover));
            } else if (!currentSummary) {
                container.innerHTML = "";
            }
        }).catch(() => {
            if (!isAlive() || currentSummary) return;
            container.innerHTML = "";
        });
    }

    root.ExpertPriorityScore = {
        GRADE_OPTIONS,
        GROUP_LABELS,
        groupLabel,
        gradeLabel,
        renderBadge,
        renderInlineTrigger,
        renderPopoverHtml,
        mountInlineTrigger,
        mountDetailCard: mountInlineTrigger,
        closePopover,
        openOverrideModal
    };
})(typeof window !== "undefined" ? window : globalThis);
