# 周度精选外联（方案 B）设计归档

- **日期**：2026-12-22
- **分支**：`main`
- **范围**：后端质量排序与源头硬拦截加固 + `scripts/weekly_curation/` 双文件导出与幂等应用工具链（0 数据库迁移、0 修改现网运行配置）

## 1. 标签规范与排除机制

- **周批次白名单标签**：严格遵循 `YYYYMMWn`（匹配 `^20\d{2}(0[1-9]|1[0-2])W[1-5]$`，例如 `202606W1`、`202606W2`、`202701W1`）。
- **淘汰排除标签**：`curated_excluded`（永久打给审阅淘汰、错绑、高危目标）。
- **既有排除标签保留**：`微软系邮箱`。
- **关键约束**：`BatchSendTaskConfig.tags` 为 OR 语义，因此周精选定时任务的 `tags` 必须**仅填当周标签**（禁止混填 `discovered` / `auto_promoted` / `verified`）。

## 2. 双时区定时任务配置模板（形态 2，含非洲）

原现网任务 `#7`（`默认介绍邮件任务-简洁`）在上线切换时停用留档，拆分为两条分时区周精选任务：

| 配置项 | 周精选介绍信-欧亚非澳场 | 周精选介绍信-美洲场 |
| --- | --- | --- |
| `mailType` | `INTRODUCTION` | `INTRODUCTION` |
| `cron`（北京时间） | `0 0 15-18 ? * TUE-FRI` | `0 0 21-23 ? * TUE-FRI` |
| `regions` | `Europe`, `Africa`, `Asia (Japan & Korea)`, `Asia (Other)`, `Oceania` | `North America`, `South America` |
| `tags` | `["<YYYYMMWn>"]` | `["<YYYYMMWn>"]` |
| `excludeTags` | `["微软系邮箱", "curated_excluded"]` | `["微软系邮箱", "curated_excluded"]` |
| `operatorStatuses` | `["NOT_CONTACTED"]` | `["NOT_CONTACTED"]` |
| `expertTypes` | `["PRODUCTION_RND", "ACADEMIC_RND", "HYBRID_RND"]` | `["PRODUCTION_RND", "ACADEMIC_RND", "HYBRID_RND"]` |
| `senderAccountCodes` | `["LuKai_QF", "WuWei_QF", "LiLei_QF"]` | `["LuKai_QF", "WuWei_QF", "LiLei_QF"]` |
| `templateId` | `13` | `13` |
| `roundSize` / `roundsPerRun` | `25` / `1` | `25` / `1` |
| `researchDirectionFilter` | `PRESENT` | `PRESENT` |
| `gateFilterEnabled` | `true` | `true` |
| `emailVerificationEnabled` | `true` | `true` |
| `excludeVerifiedUnavailableEmails` | `true` | `true` |
| `emailVerificationAllowedStates` | `["deliverable", "unknown"]` | `["deliverable", "unknown"]` |

## 3. 后端三项代码加固

1. **ES 候选池质量优先排序（`sortBy = "quality"`）**
   - `ExpertSearchService` 新增 `SORT_BY_QUALITY = "quality"`；`CANDIDATE` 层按 `expertClassification.productionScore DESC`、`citationCount DESC`、`candidateValidatedAt DESC` 排序（`missing: "_last"` + `unmapped_type`）；其他层按 `citationCount DESC` + 原默认排序。
   - `DiscoveryPersonQueryService.compareHits` 同步支持 `quality` 排序与 `null` 恒置底语义。
   - 默认 `sortFields(level)` 与无 `sortBy` 的 `openCandidateCursor` 保持不变，确保既有回归稳定。
2. **四类源头硬拦截（`OutreachTargetSafetyRules`）**
   - 仅针对 `DiscoveryIdentity.isDiscovery(expert)` 生效；接入 `CandidateEligibilityService.evaluateEligibility`（绝不塞入 `RecipientScope.mismatchKeys` 以保护显式筛选与人工批准不变量）。
   - 四类阻断码（同步纳入 `AdmissionReasonCodes.CANDIDATE_RULE_CODES` 与 `DiscoveryAdmissionPolicy.CANDIDATE_FACTS`，保持阻断语义不进 `SOFT_REASON_CODES`）：
     - `MAINLAND_CHINA_TARGET`（`.cn` 及常用大陆域邮箱、排除港澳台后的明确大陆高校/中科院机构名；不读取 `country == "China"`）
     - `STUDENT_OR_ALUMNI_EMAIL`（学生/校友子域或学术场景下纯数字/短字母+长数字学号邮箱）
     - `SENSITIVE_ORG_EMAIL`（前沿敏感商业实验室域名及 `.gov` / `.mil` 域名）
     - `COAUTHOR_EMAIL_NAME_CONFLICT`（明确个人姓名型邮箱与专家归一化姓名零对应时阻断，保守容忍德/北欧变音折叠、连字符与改姓首字母）
3. **荣休头衔与存量纯理论/人文回退收紧（`ExpertClassificationService`）**
   - 版本号更新为 `rnd-v4-20261222`。
   - 发现档案的 `employment` / `supplementalRoles` 命中荣休/退休词 → `OUT_OF_SCOPE`（`EMERITUS_OR_RETIRED_ROLE`）。
   - 缺失 `disciplineProfile` 的存量老文档（`legacyScopeFallback`）在已有 `fieldIds` 校验之后、得分晋升之前，若 `productionScore == 0` 且命中纯理论/人文社科词表 → `OUT_OF_SCOPE`（`RND_LEGACY_THEORY_OR_HUMANITIES`）。

## 4. 周度精选脚本工具链（`scripts/weekly_curation/`）

- `curation_rules.py`：标签校验、大区归场（含非洲归入 `EURASIA_AFRICA_OCEANIA`）、本地风险筛查与分级、`${primaryResearchField}` 自然化短语润色、双时区配置生成器。
- `export_weekly_shortlist.py`：纯只读脚本，拉取 `sortBy=quality` 候选与 `recipient-diagnostics` 预检，输出 `<YYYYMMWn>_review.xlsx`（`Tier_A_本周必发` / `Tier_B_备选递补` / `Tier_X_拦截名单`）和 `<YYYYMMWn>_snapshot.json`。
- `apply_weekly_shortlist.py`：默认 `--dry-run` 只打印变更预览，显式 `--apply` 才执行变量覆写、打标与（可选 `--sync-configs`）定时任务同步；支持 `--from-xlsx` 回读用户删行/`SKIP`/修改的覆写短语与 `--exclude-seq` 快捷剔除。
- `test_weekly_curation.py`：`unittest` 单元测试。
