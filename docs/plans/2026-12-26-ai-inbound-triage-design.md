# 待处理专家批量 AI 预审与改动说明（MCP + Orca 定时 Agent 共用）设计方案

**日期**：2026-12-26  
**分支**：`main`  
**单批默认处理上限**：`10` 位待处理专家

---

## 1. 目标与边界

在不将大模型推理与联网检索重写进 Spring Boot 后端的前提下，复用现有 Agent（Orca Bot `专家简介` + `专家邮件回复`，以及接入 `/talent/mcp` 的 Gemini / MCP 客户端），实现**一句指令或定时任务批量预审待处理专家**，并在后台收发件箱透明展示 **AI 自动改了哪些内容、核验依据是什么、来信中文来意及回信中英文对照**。

### 硬性业务护栏（服务端强制校验）
1. **绝不自动发信**：任何 MCP 工具或脚本接口均不触发 SMTP 外发，最终外发必须由人工在收发件箱核对后点击发送。
2. **绝不自动将层级晋升为 `有效 (APPLICATION)`**：新来信核验阶段保持专家原有层级（`CANDIDATE` 等），层级晋升为 `有效` 严格只发生在专家发送简历材料之后。
3. **标签与跟进状态规范（对齐线上历史数据）**：
   - 新来信核验统一补充 **`[国家中文标签, 中文一级专业标签]`**（如 `波兰` + `人工智能`）；
   - **符合申报要求（含主体达标、单项待收简历复核）**：收发件箱状态设为 **`跟进中 (FOLLOWING)`**，按需补充所在地与 IANA 时区，并自动填入英文回复草稿（首回按需自动挂载 `Qiming_Program_Information.pdf` 及写入 `recommendedSendTime`）；
   - **不符合申报要求**：按原因打上 **`专业不合适`** 或 **`职称不合适`** 标签，**不设为跟进中**（保持 `NONE`）、**不生成推进回复草稿**，保留在待处理列表中显示 `AI判不符` 角标与详细依据，供人工确认后点击「标记已处理」。
4. **绝不覆盖人工已编辑草稿**：若目标来信已存在人工创建或人工修改过的 `ACTIVE` 草稿（`draft.id/version` 与上次 AI 保存快照不一致），拒绝覆盖草稿。

---

## 2. 数据模型与后端架构

### 2.1 Flyway 迁移 `V188__create_ai_inbound_triage_record.sql`
新增表 `ai_inbound_triage_record`，以 `(expert_contact_id, inbound_processing_id)` 为唯一键：
- 既持久化保存 AI 预审快照（即使未生成草稿、或草稿后续已发送/放弃，核验依据与改动记录依然保留）；
- 又天然作为批量轮询/定时任务的**防重跑幂等标记**（同一 `inbound_processing_id` 已存在记录时，`unprocessedOnly=true` 自动跳过，直至该专家发来下一封新邮件产生新的 `processingId`）。

核心字段：
- `expert_contact_id`、`inbound_processing_id`（唯一键）
- `source`（`MCP` / `MAILBOT`）
- `qualification_verdict`（`QUALIFIED` / `PENDING_VERIFICATION` / `UNSUITABLE_MAJOR` / `UNSUITABLE_TITLE` / `FOLLOW_UP_ROUND`）
- `qualification_summary`（一句话资格判定摘要）
- `profile_evidence_text`（七项档案核验详情与证据 URL，支持折叠展开）
- `inbound_intent_summary`（专家最新未回复来信的中文来意与诉求编号拆解）
- `unconfirmed_gaps_json`（QA 未覆盖的待确认口径缺口列表 JSON）
- `reply_chinese_translation`（英文回复草稿对应的完整中文对照翻译）
- `reply_strategy_note`（本次回复策略/采用的 QA 说明）
- `changes_json`（**服务端实测前后 Diff** JSON：`addedTags`、`skippedTagReason`、`progressStatusBefore`、`progressStatusAfter`、`locationBefore`、`locationAfter`、`draftAction`、`attachedFiles`、`recommendedSendTime`）
- `draft_id`、`draft_version`（AI 写入草稿时的版本快照，用于前端动态识别 `draftModifiedByHuman`）
- `created_by`、`created_at`、`updated_at`

### 2.2 后端服务与 REST 接口
- `AiInboundTriageService`：
  - `listPendingForTriage(limit = 10, unprocessedOnly = true)`：默认单批返回最多 **10** 位（上限 20 位）待处理且当前最新来信尚未存在 AI 记录、也无人工草稿的专家；同时返回 `unprocessedTotal` 供 0-Token 预检使用。
  - `getForConversation(contactId, processingId?)`：查询指定来信（缺省取该专家最新记录）的 AI 改动说明，并实时比对当前草稿版本计算 `draftModifiedByHuman`。
  - `summariesByLatestInbound(pairs)`：为 `MailboxConversationService.listConversations` 提供单条 SQL 批量投影，在 `ConversationItemResponse` 尾部附带 `aiTriageSummary`（无 N+1）。
  - `applyTriage(owner, source, request)`：在服务端捕获修改前快照 → 执行允许的标签添加、跟进状态设置、所在地时区保存、草稿与内置附件/日历/推荐发送时间写入 → 计算真实前后 Diff → upsert `ai_inbound_triage_record`。
- `AiInboundTriageController`：
  - `GET /api/mail/mailbox/ai-triage/pending?limit=10&unprocessedOnly=true`
  - `GET /api/mail/mailbox/conversations/{contactId}/ai-triage`
  - `POST /api/mail/mailbox/conversations/{contactId}/ai-triage`

---

## 3. MCP 扩展设计（`/talent/mcp`）

1. **新增 OAuth Scope `triage.write`**：兼容旧只读与 `draft.preview` 令牌；重新授权后可使用批量预审写入。
2. **扩充 `get_knowledge(section)`**：新增 `profile_rules`（读取打包入 WAR `classpath:mcp-knowledge/references/profile-rules.md` 的七项档案核验与 `专业不合适` / `职称不合适` 规则）。
3. **新增 `list_pending_experts(limit=10, unprocessedOnly=true)`**：默认单批返回 **10** 位未预审待处理专家及其 `handle`、当前层级、现有标签、跟进状态、最新来信摘要。
4. **增强 `get_reply_context(handle)`**：补齐 `orcid`、`currentIndexLevel`、`progressStatus`、`expertTags` 与当前来信已有的 `aiTriage` 摘要。
5. **新增 `apply_ai_triage`**：委托 `AiInboundTriageService.applyTriage(OWNER, "MCP", ...)` 一次性落库标签、跟进状态、时区、草稿及 AI 改动说明；同时在 `preview_draft` 中支持可选传入 `aiReport`，人工在 `/mcp/review/{id}` 确认保存时同步落库。

---

## 4. 收发件箱前端展示（`mailbox-chat.js`）

1. **左侧专家卡片角标**：若当前最新待处理来信已有 `aiTriageSummary`，展示 `.mc-ai-triage-badge`：
   - `UNSUITABLE_MAJOR` → `AI判不符：专业不合适`
   - `UNSUITABLE_TITLE` → `AI判不符：职称不合适`
   - `hasDraft == true` → `AI已填草稿`
   - 其他 → `AI已预审`
2. **右侧回复区上方「🤖 AI 自动预审与改动说明」卡片**：
   - **本次 AI 改动清单**：直观展示标签新增、跟进状态变化、时区设置、草稿与附件动作（若人工后续改过草稿正文，显示 `人工已微调` 标记）；
   - **是否符合申报要求 & 核验依据**：结论徽标 + 核心摘要 + 可折叠展开的七项核验档案与安全外链；
   - **专家来信来意**：中文提炼 + 未覆盖口径缺口黄框提醒（如有）；
   - **回信中英文对照**：展示英文草稿对应的完整中文翻译与回复策略说明，下方编辑器保持纯英文正文以便核对后直接发送。

---

## 5. 本地脚本与 Skill 同步

- 新增 `.agents/skills/qingfei-expert-reply/references/profile-rules.md` 并在 `pom.xml` 纳入 `mcp-knowledge` 构建资源，实现本地 Orca Bot 与线上 MCP 的核验标准同源。
- 更新 `.agents/skills/qingfei-expert-reply/SKILL.md`：增加「批量预审待处理专家（单批默认 10 位）」标准工作流。
- 扩展 `.agents/skills/qingfei-expert-reply/scripts/mailbox_bot.py`：新增 `list-pending`（默认 `--limit 10`，支持 `--has-any` 退出码供 Orca 定时任务 `--precheck` 零 Token 预检）与 `apply-ai-triage` 子命令，并补齐 Python 单元测试。
