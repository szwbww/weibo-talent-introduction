# 专家优先评分功能（V4）设计方案

- **日期**：2026-12-31
- **分支**：`main`
- **实施方案**：方案 A — 规则引擎落库 + 动态读取企业库「愿意配合」词云与双语研发词桥 + AI 预审自动喂料与非覆盖回填 + 人工微调锁定 + 收发件箱与专家管理双端打通

## 1. 目标与覆盖范围

- 帮助团队在不断增长的跟进池中优先聚焦高价值专家，并在专家管理默认列表补齐缺失的「职位/职称」展示，同时对系统既有六档 `research_ability` 做非覆盖式自动回填。
- **覆盖范围**：仅计算并持久化沟通跟进池专家（`APPLICATION` 有效层、已回信 `REPLIED/MATERIALS_RECEIVED/INVITED/COMPLETED`、收发件箱已关注/已提供 `expert_follow` 或存在真实入站来信 `inbound_mail_processing`）。未联系的海量候选库（`CANDIDATE`/`RAW`）不主动批量算分落库。
- **红线约束**：
  - 自动重算绝不覆盖人工微调锁定项（`manual_overrides_json`）或人工已填写的 `expert_manual_profile` 字段（如 `research_ability`、`professional_title`）。
  - AI 预审绝不自动发送邮件，绝不将专家晋升为 `APPLICATION`（有效）层级。
  - 既有“排除中国籍”旧表述修正为：**在海外任职的中国籍学者与海外华人均为最高优先级目标；仅当前全职任职地在中国大陆境内者不符合海外引进要求**。

## 2. V4 评分机制（100 分制）

| 维度 | 满分 | 规则口径 |
|---|---|---|
| **梯队主锚（身份 + 所在地 + 国籍）** | **58** | • `P1_OC_T1` 欧美日韩以澳加等一档国家海外中国人/华人：**58**<br>• `P2_OC_OTHER` 其他海外国家中国人/华人：**48**<br>• `P3_T1` 第一档外国专家（**欧洲全体**含东欧/俄罗斯/亚美尼亚/格鲁吉亚/阿塞拜疆 + 美/加/澳/新 + 日/韩/以色列/新加坡）：基础 **38** + 同档籍 `+2` / 二档或未公开 `+1` / 三档籍 `+0`（38–40）<br>• `P3_T2` 第二档外国专家（南美各国 + 亚洲其他，**土耳其全境含伊斯坦布尔欧洲侧与亚洲侧均归第二档**）：基础 **18** + 一档籍 `+2` / 二档或未公开 `+1` / 三档籍 `+0`（18–20）<br>• `P3_T3` 第三档外国专家（非洲各国 + 巴基斯坦/印度/孟加拉/斯里兰卡/尼泊尔/也门/阿富汗）：基础 **4** + 二档籍 `+1` / 三档或未公开 `+0`（4–5）<br>• `P_WARN` 当前任职地在中国大陆：anchor = **0**，总分封顶 **≤30** |
| **全职与合作意愿** | **8** | `FULL_TIME` 愿意全职 **8** / `PERIODIC_VISITS` 支持定期来华访问 **6** / `FLEXIBLE` 常规弹性兼职 **4** / `REJECTED` 拒绝合作 **0**（标签含拒绝封顶 **≤30**） |
| **与中国的关系** | **7** | 海外华人或深度联系（在华学位/任职/客座特聘/中企合作）**7** / 中度联系（来华参会访学/指导中国学者/合著≥10篇）**5** / 轻度联系 **2** / 暂无 **0** |
| **高新领域专业** | **10** | `CORE` 核心高新硬科技 **10** / `ENERGY_CROSS` 新能源与资源交叉 **8** / `GENERAL_CROSS` 一般工程交叉 **6** / `EXCLUDED` 历史排除学科 **0**（非目标封顶 **≤35**；人工标 `专业不合适` 封顶 **≤30**） |
| **科研能力（绑定系统 6 档）** | **9** | `VERY_STRONG` 很强 **9** / `STRONG` 强 **5** / `ABOVE_AVERAGE` 中上 **3** / `AVERAGE` 中等 **2** / `FAIR` 一般 **1** / `LOW` 低 **0**（人工标 `职称不合适`/`学历不合适` 则 `LOW=0` 且封顶 **≤30**） |
| **「愿意配合」企业适配** | **8** | 动态读取 `enterprise` 表中活跃且含 `愿意配合` 标签的企业，结合 `rd_summary`、`word_cloud_json` 与中英研发同义词桥匹配 Top 2 企业：强适配 **7–8** / 方向相关 **4** / 暂无对口 **0** |

### 评级切分

- 存在硬伤封顶原因、`hightech_score == 0` 或 `total_score <= 35` → **`D`**
- `total_score >= 72` → **`S`**
- `total_score >= 59` → **`A`**
- `total_score >= 48` → **`B`**
- `total_score >= 36` → **`C`**

## 3. 数据库设计（Flyway `V193`）

新增 `expert_priority_score` 表：
- 唯一键：`uk_eps_expert_key (expert_key)`（规范化 ORCID / `EMAIL-...`）。
- 排序/筛选索引：`idx_eps_contact_score (expert_contact_id, total_score)`、`idx_eps_grade_score (grade, total_score)`。
- 明细列：`total_score`、`raw_score`、`grade`、`priority_group`、`is_overseas_chinese`、6 维度实得分、`matched_enterprises_json`、`breakdown_json`、`manual_overrides_json`、`rule_version`、`score_source`、`computed_at`、`updated_by`、`updated_at`。

## 4. API 契约

- `GET /api/experts/priority-scores/{expertKey}`（可选 `?contactId=`）
- `GET /api/experts/priority-scores/by-contact/{contactId}`
- `PUT /api/experts/priority-scores/{expertKey}/overrides`（仅管理员）
- `POST /api/experts/priority-scores/{expertKey}/recalculate`（仅管理员）
- `POST /api/experts/priority-scores/recalculate-all?backfillResearchAbility=true`（仅管理员）
- `GET /api/experts/priority-scores/willing-enterprises`

## 5. 联动与双端集成

1. **AI 预审联动**：`ApplyAiInboundTriageRequest` 新增可选 `profileSnapshot`（职位、科研能力、国家、国籍、中国联系、专业方向、细分专长、海外华人、全职意愿），非覆盖写回 `expert_manual_profile` 并自动触发评分；同步扩展 MCP `apply_ai_triage`、`mailbox_bot.py` 与 `qingfei-expert-reply` Skill 文档。
2. **动态企业刷新**：`EnterpriseService` 变更后发布 `WillingEnterprisesChangedEvent`，单线程后台防抖重算已有评分行的企业适配分。
3. **收发件箱**：`GET /api/mail/conversations` 支持 `sortBy=SCORE_DESC` 与 `scoreGrade=S|A|B|C|D`，列表显示评分徽章，详情区挂载评分明细卡与人工微调弹窗，AI 预审卡片同步回显得分。
4. **专家管理列表、详情与导出**：
   - 修复默认分栏卡片缺失「职位/职称」的问题（常驻 `.fp-list-title` 行，优先 `professionalTitle` 回退 `employment`）。
   - `GET /api/experts` 支持 `sortBy=priorityScore` 与 `scoreGrade=S|A|B|C|D`；工具栏（管理员）新增「重算评分」。
   - `ExpertExportService` Excel 末尾追加「优先评级」「综合评分」「适配配合企业」三列。
