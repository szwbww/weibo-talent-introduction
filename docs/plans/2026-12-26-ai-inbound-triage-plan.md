# AI Inbound Triage & Change Explanation Implementation Plan

> **For Antigravity:** REQUIRED WORKFLOW: Use `.agent/workflows/execute-plan.md` to execute this plan in single-flow mode.

**Goal:** Enable one-command / scheduled batch AI pre-review (default batch size 10) across pending experts via both MCP and `mailbox_bot.py`, persisting server-verified diffs and displaying an AI Change & Evidence card (changes made, qualification basis, inbound Chinese intent, and bilingual reply translation) in the mailbox UI.

**Architecture:** Add a new MySQL table `ai_inbound_triage_record` (`V188`) keyed by `(expert_contact_id, inbound_processing_id)` and a unified `AiInboundTriageService` enforcing hard guardrails (no email sending, no promotion to `APPLICATION`, no overwriting human-edited drafts). Expose the service through `/api/mail/mailbox/...` REST endpoints, `/mcp` tools (`list_pending_experts`, `apply_ai_triage`, `get_knowledge(profile_rules)`), `mailbox-chat.js` list badges & detail card, and `mailbox_bot.py` CLI subcommands.

**Tech Stack:** Kotlin 1.9, Spring Boot 2.7 (JDK 11), Spring JDBC (`NamedParameterJdbcTemplate`), Flyway, Vanilla JS (`mailbox-chat.js` + Node `node:test`), Python 3 stdlib (`mailbox_bot.py` + `unittest`).

---

### Task 1: Flyway Migration V188 & Core `AiInboundTriageService` + REST Controller

**Files:**
- Create: `src/main/resources/db/migration/V188__create_ai_inbound_triage_record.sql`
- Create: `src/main/kotlin/com/weibo/talentintroduction/mail/service/AiInboundTriageModels.kt`
- Create: `src/main/kotlin/com/weibo/talentintroduction/mail/repository/AiInboundTriageRepository.kt`
- Create: `src/main/kotlin/com/weibo/talentintroduction/mail/service/AiInboundTriageService.kt`
- Create: `src/main/kotlin/com/weibo/talentintroduction/mail/controller/AiInboundTriageController.kt`
- Modify: `src/main/kotlin/com/weibo/talentintroduction/mail/controller/MailboxConversationController.kt`
- Modify: `src/main/kotlin/com/weibo/talentintroduction/mail/service/MailboxConversationService.kt`
- Modify: `src/test/kotlin/com/weibo/talentintroduction/campaign/repository/FlywayMigrationIntegrationTest.kt`
- Modify: `src/test/kotlin/com/weibo/talentintroduction/mail/service/ExpertMailReadAccessIT.kt`
- Test: `src/test/kotlin/com/weibo/talentintroduction/mail/service/AiInboundTriageServiceTest.kt`

**Step 1: Write failing unit/integration tests (`AiInboundTriageServiceTest.kt`)**
Cover:
1. `listPendingForTriage` defaults to `limit = 10`, excludes items that already have an `ai_inbound_triage_record` for `latestInbound.processingId` or an existing human-edited `ACTIVE` draft, and computes `unprocessedTotal`.
2. `applyTriage` for a qualified expert: adds `[国家, 专业]` tags on current ES level (never promotes `CANDIDATE` to `APPLICATION`), flips `progressStatus` from `NONE` to `FOLLOWING`, saves location/timezone, creates English draft with `Qiming_Program_Information.pdf` + `recommendedSendTime`, and records exact server-computed `changes` diff.
3. `applyTriage` for an unsuitable expert (`UNSUITABLE_MAJOR` / `UNSUITABLE_TITLE`): adds `[国家, 专业, 专业不合适/职称不合适]` tags, keeps `progressStatus = NONE`, creates no draft (`draftAction = NONE`), and persists rationale.
4. `applyTriage` refuses to overwrite a human-created or human-modified `ACTIVE` draft (`409 HUMAN_DRAFT_EXISTS`), and `getForConversation` reports `draftModifiedByHuman = true` once draft version advances past `record.draftVersion`.

**Step 2: Run test to verify RED**
Run: `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=AiInboundTriageServiceTest -DskipNodeTests=true`

**Step 3: Implement `V188`, repository, service, controller, and conversation list summary projection ( plus update pinned `"187"` → `"188"` in `FlywayMigrationIntegrationTest` and `ExpertMailReadAccessIT`)**

**Step 4: Run tests to verify GREEN**
Run: `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=AiInboundTriageServiceTest,ExpertMailReadAccessIT -DskipNodeTests=true`

---

### Task 2: MCP Extension (`profile_rules`, `list_pending_experts`, `apply_ai_triage`, `aiReport`)

**Files:**
- Create: `.agents/skills/qingfei-expert-reply/references/profile-rules.md`
- Modify: `pom.xml`
- Modify: `src/main/kotlin/com/weibo/talentintroduction/mcp/McpGrants.kt`
- Modify: `src/main/kotlin/com/weibo/talentintroduction/mcp/McpOAuthController.kt`
- Modify: `src/main/kotlin/com/weibo/talentintroduction/mcp/McpController.kt`
- Modify: `src/main/kotlin/com/weibo/talentintroduction/mcp/McpTools.kt`
- Modify: `docs/gemini-mcp.md`
- Test: `src/test/kotlin/com/weibo/talentintroduction/mcp/McpIntegrationTest.kt`

**Step 1: Write failing MCP tests in `McpIntegrationTest.kt`**
Cover:
1. `get_knowledge(section="profile_rules")` returns bundled 7-item profile verification & `专业不合适`/`职称不合适` rules.
2. `list_pending_experts` defaults to `limit = 10` (`unprocessedOnly = true`), enforces scope, and returns handles + tags/status/level.
3. `get_reply_context` returns `orcid`, `currentIndexLevel`, `progressStatus`, `expertTags`, and `aiTriage`.
4. `apply_ai_triage` requires `triage.write` scope, delegates to `AiInboundTriageService`, persists tags/status/draft/report, and cannot promote level or send mail; `preview_draft` also optionally persists `aiReport` upon `/mcp/review/{id}` confirmation.

**Step 2: Run `McpIntegrationTest` to verify RED**
Run: `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=McpIntegrationTest -DskipNodeTests=true`

**Step 3: Implement `profile-rules.md`, `pom.xml` resource inclusion, and MCP tools/scopes**

**Step 4: Run `McpIntegrationTest` to verify GREEN**
Run: `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=McpIntegrationTest -DskipNodeTests=true`

---

### Task 3: Mailbox Frontend UI (`mailbox-chat.js`, `mailbox-chat.css`, `index.html`)

**Files:**
- Modify: `src/main/resources/static/mailbox-chat.js`
- Modify: `src/main/resources/static/mailbox-chat.css`
- Modify: `src/main/resources/static/index.html`
- Create: `src/test/js/mailboxAiTriage.test.js`

**Step 1: Write failing JS test (`src/test/js/mailboxAiTriage.test.js`)**
Cover:
1. Left conversation card renders `.mc-ai-triage-badge` (`AI已填草稿` for qualified with draft, `AI判不符：专业不合适` / `AI判不符：职称不合适` for unsuitable).
2. Opening a conversation loads `/api/mail/mailbox/conversations/{contactId}/ai-triage` (isolated by `convEpoch` so late responses never leak across contacts) and renders the collapsible **「AI 自动预审与改动说明」** card with:
   - Actual changes chips (`+波兰`, `+人工智能`, `未标记 → 跟进中`, timezone, draft & attachments, plus `人工已微调` when `draftModifiedByHuman === true`)
   - Qualification verdict, summary & collapsible 7-item evidence links (XSS-safe HTML escaping + safe `http/https` linkification)
   - Inbound Chinese intent summary & highlighted unconfirmed QA gap warning
   - Bilingual Chinese translation & strategy note right above the English editor (and renders cleanly even when no draft exists for an unsuitable expert).

**Step 2: Run JS test to verify RED**
Run: `node --test src/test/js/mailboxAiTriage.test.js`

**Step 3: Implement UI rendering in `mailbox-chat.js`, styles in `mailbox-chat.css`, and bump all cache keys in `index.html` to `20261226-ai-triage`**

**Step 4: Run JS tests & syntax check to verify GREEN**
Run: `node --check src/main/resources/static/mailbox-chat.js && node --test src/test/js/mailboxAiTriage.test.js src/test/js/mailboxServerDrafts.test.js src/test/js/mailboxChatBehavior.test.js`

---

### Task 4: `mailbox_bot.py` Batch Triage CLI & `SKILL.md` Batch SOP

**Files:**
- Modify: `.agents/skills/qingfei-expert-reply/scripts/mailbox_bot.py`
- Modify: `.agents/skills/qingfei-expert-reply/scripts/test_mailbox_bot.py`
- Modify: `.agents/skills/qingfei-expert-reply/SKILL.md`

**Step 1: Write failing Python unit tests in `test_mailbox_bot.py`**
Cover:
1. `list-pending` defaults to `--limit 10`, queries `/api/mail/mailbox/ai-triage/pending`, and `--has-any` exits `0` when `unprocessedTotal > 0` and `1` when `0` (for 0-token Orca Automation `--precheck`).
2. `apply-ai-triage` builds validated payload (tags, `markFollowing`, optional location, optional draft + uploaded/builtin attachments + `recommendedSendTime`, and required `aiReport` fields) and posts to `/api/mail/mailbox/conversations/{contactId}/ai-triage`.
3. `fetch-thread` includes `currentAiTriage` from `/api/mail/mailbox/conversations/{contactId}/ai-triage`.

**Step 2: Run Python test to verify RED**
Run: `python3 -m unittest discover -s .agents/skills/qingfei-expert-reply/scripts -p "test_*.py"`

**Step 3: Implement `mailbox_bot.py` subcommands and update `SKILL.md` with the 10-per-batch SOP**

**Step 4: Run Python test to verify GREEN**
Run: `python3 -m unittest discover -s .agents/skills/qingfei-expert-reply/scripts -p "test_*.py"`

---

### Task 5: Full Regression Verification

**Files:**
- Modify: `docs/plans/task.md`

**Step 1: Run full JS test suite, Python test suite, and Maven test suite**
Run:
- `python3 -m unittest discover -s .agents/skills/qingfei-expert-reply/scripts -p "test_*.py"`
- `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test`
