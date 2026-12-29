# 深度发现与候选池质量闸门加固 + 存量候选安全清洗计划

- **日期**：2026-12-29
- **分支**：`main`
- **范围**：线上 Mihomo 代理热加固（独立零停机）+ 后端分类/安全/准入/核验闸门统一收紧（Step 1）+ 存量 `CANDIDATE` 只读 Dry-Run 预演与后续安全降级流程（Step 2）
- **数据库迁移**：0 条（无 SQL / Flyway 变更）

## 1. 需求描述

- 可观察结果：
  1. 线上 Mihomo 代理端口 `7890` 锁定 `127.0.0.1`、`url-test`/`fallback` 探测间隔缩短为 `60s`、`max-failed-times: 2`、`tolerance: 50`、`lazy: false`、测速探针切换为 `https://www.gstatic.com/generate_204`，`1x/1.5x` 节点优先、`2x` 节点兜底，过滤伪节点；Tomcat `setenv.sh` 预置 `-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7890`（暂不重启）。
  2. 后端 `ExpertClassificationService` 升至 `rnd-v5-20261229`，统一新发现与存量非发现档案口径：拦截 `HUMANITIES`、数学主方向/院系、细分非目标学科黑名单（工业生物/发酵/生物燃料、口腔、食品/精油、临床/护理/兽医/医学院、人文社科/教育技术/流程建模/交通规划/建筑管理、纯天文粒子/纯量子力学、纯农林生态水文），并对多主题 OpenAlex 研究方向应用正向产业研发白名单。
  3. 后端 `OutreachTargetSafetyRules` 扩展 `HK_MO_TW_TARGET`、`SANCTIONED_JURISDICTION`、`MANUAL_NEGATIVE_TAG`（不匹配 `微软系邮箱`）及学生子域（`g.<univ>.edu`、`my.<univ>.(edu|ac)(.<cc>)?`，保留 `u.tsukuba.ac.jp` 放行），提供 `evaluateAllOutreachSafety(profile)` 覆盖存量档案。
  4. 新增 `CandidateQualityGateProperties`（代码默认 `false` 保兼容老单测夹具，`application.yml` 默认 `true` 开启生产闸门）：
     - `excludedLocation()` 统一排除中国大陆、`HK/MO/TW`、印度、制裁国（`IR/KP/SY/CU/SD`，含多国/省市复合字符串，豁免印尼/南苏丹）；
     - 缺机构（`INSTITUTION_MISSING`，含 `ror.org` URL 脏值拦截；存量非发现档案兼容回退至非脏 `employment`）、缺国家/未映射（`COUNTRY_MISSING` / `COUNTRY_UNMAPPED`）、研发范围未确认/证据不足（`RND_SCOPE_UNCONFIRMED` / `RND_EVIDENCE_INSUFFICIENT`）移回阻断项；
     - 无已核验博士/副教授以上证据且非 `PRODUCTION_RND` 的档案，须满足近 5 年有发表且 `hIndex >= 10 || citationCount >= 200`，否则阻断（`ACADEMIC_BASELINE_UNMET`）；
     - `DiscoveryVerificationAdmissionGate` 对核验表已落库记录（含历史 `ruleVersion 0..4`）做非破坏性后置 Q16 职称/回国/学术底线复核，不破坏 `factFingerprint` 与重放一致性。
  5. `ExpertRevalidationService.revalidateCandidates()` 对非发现存量档案补齐 `isContactProtected` 与 `APPLICATION` 存在性保护，确保已建联/申请层零误删。
  6. 线上 `CANDIDATE` 全量只读 Dry-Run 预演，输出留存数、淘汰原因分布与抽样名单供人工确认后再部署并执行 `EXECUTE` 清洗。
- 必须保持不变：
  - `AdmissionConfigSnapshot` 字段集与 `DiscoveryVerificationAdmissionGate.POLICY_VERSION` 不变；
  - `DiscoveryVerificationRules.kt` 的 `ruleVersion in 0..4` 纯规则逻辑不变；
  - `DiscoveryAdmissionPolicy.SOFT_REASON_CODES` 与 `POLICY_VERSION` 常量值不变；
  - `OperatorStatusWriteSeamGuardTest` 与 `ExpertClassificationVersionGateGuardTest` 守卫约束不被触犯；
  - 本轮不部署 WAR、不重启 Tomcat、不改动线上 ES/MySQL 专家记录。

## 2. 关键不变量

- **I-1（核验快照兼容）**：绝不修改 `AdmissionConfigSnapshot` 与 `DiscoveryVerificationRules`（`0..4`），保证所有既有 `discovery_verification_item` 的 `factFingerprint` 与 `require(it.outcome == item.outcome && ...)` 重放断言 100% 稳定。
- **I-2（单主构造 Spring 注入）**：`CandidateEligibilityService`、`DiscoveryAdmissionPolicy`、`DiscoveryVerificationAdmissionGate`、`ExpertRevalidationService` 保持唯一主构造函数并将 `qualityGate: CandidateQualityGateProperties = CandidateQualityGateProperties()`（与 `clock: Clock = Clock.systemUTC()`）置尾，避免无 `Clock` Bean 导致 Spring 装配失败。
- **I-3（新发现与存量统一标准）**：`qualityGate.enabled == true` 时，存量与新发现均经过学科双闸门、安全/地区/负向标签拦截、机构国家完整度与学术底线校验；仅 `微软系邮箱` 不被视为 `MANUAL_NEGATIVE_TAG`。
- **I-4（已建联硬保护）**：`revalidateCandidates()` 执行时，任何命中 `expert_contact`、`expert_email_alias` 或 `APPLICATION` 索引的档案（无论发现或存量）一律跳过降级删除。
- **I-5（筑波教师邮箱豁免）**：学生子域规则只阻断 `^g\.[a-z0-9-]+\.edu$` 和 `^my\.[a-z0-9-]+\.(?:edu|ac)(?:\.[a-z]{2})?$`，不得泛化拦截 `u.<univ>.*`。

## 3. 变更文件清单

1. `docs/plans/2026-12-29-discovery-candidate-quality-gate-plan.md`（新增）
2. `src/main/kotlin/com/weibo/talentintroduction/config/CandidateQualityGateProperties.kt`（新增）
3. `src/main/resources/application.yml`（修改：开启 `promotion-gate-enabled` 与 `candidate-quality-gate`）
4. `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertClassificationService.kt`（升版 `rnd-v5-20261229`）
5. `src/main/kotlin/com/weibo/talentintroduction/expert/service/OutreachTargetSafetyRules.kt`（扩展规则与 `evaluateAllOutreachSafety`）
6. `src/main/kotlin/com/weibo/talentintroduction/discovery/domain/DiscoveryAdmissionModels.kt`（补齐原因码）
7. `src/main/kotlin/com/weibo/talentintroduction/expert/service/CandidateEligibilityService.kt`（接入 `qualityGate` 与学术底线/完整度校验）
8. `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryAdmissionPolicy.kt`（扩展 `excludedLocation`、`effectiveSoftReasonCodes`、`CANDIDATE_FACTS`）
9. `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryVerificationAdmissionGate.kt`（后置 Q16 职称/回国/学术底线复核）
10. `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertRevalidationService.kt`（存量已建联保护与 `effectiveSoftReasonCodes` 对齐）
11. 测试文件：`ExpertClassificationServiceTest.kt`、`OutreachTargetSafetyRulesTest.kt`、新增 `CandidateQualityGateTest.kt`

## 4. 验收与后续上线步骤

1. 使用 `JAVA_HOME=/Users/lukai/Library/Java/JavaVirtualMachines/zulu-11.0.32.jdk/Contents/Home mvn test` 验证全部 Kotlin 单测、守卫测试与 JS 测试通过。
2. 对线上 `CANDIDATE` 全量执行只读 Dry-Run 模拟脚本，向用户汇报留存量、原因分布与抽样名单。
3. 获用户确认后，再执行生产 WAR 发布（同时使 `setenv.sh` HTTP 代理参数生效）、`POST /api/expert-classification/backfill`（`EXECUTE`, `onlyPending=false`）及 `POST /api/experts/revalidate-candidates`。
