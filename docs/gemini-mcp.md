# Gemini 网页版接入青飞邮件

使用项目的 Spring Boot WAR。现有域名下的同一应用提供网页、授权和 MCP，无需单独的 Python 服务、OAuth 服务或 Gemini API Key。此实现面向单个受信任的 Gemini 客户端和后台 admin 账号。请先核实 [Google 自定义应用准入要求](https://support.google.com/gemini/answer/17209137)。授权后，Gemini 可以读取 admin 可见范围内的专家邮件、草稿和内部业务知识。只为允许处理这些数据的账号授权。

## 启用

1. 在 Gemini 网页版 Settings → Connected Apps → Custom apps 中开始连接。初始表单未必显示回调地址，需核对 Google 授权请求中的完整 redirect_uri。按 [Google 授权文档](https://developers.google.com/connected-apps/mcp/oauth) 核实来源，生产环境使用 Google 提供的确切地址。拒绝使用通配符、请求中任意传来的地址或示例值。若需要先完成服务发现，可临时将回调配置为自有域名下不可授权的占位路径，取得平台值后替换并重启，再生成密钥。
2. 保留现有 HTTPS、后台登录和应用路径。以下以外部 Tomcat 的 `/talent` 为例，反向代理透传 `/talent/*` 并配置下文的发现路由。保留 Authorization、Origin、Cookie 和表单。禁止缓存、记录正文、授权头和 URL 参数，对公网入口限流并限制请求大小。启用 HTTPS 安全 Cookie。
3. 在现有部署环境设置以下变量，替换示例域名和实际回调。默认关闭功能，Flyway V186 随 WAR 启动创建授权和审计表。知识来自构建时仓库内的邮件 Skill、确认 QA 和案例，变更后重新构建 WAR。搜索上下文和草稿预览暂存在内存，在单实例部署或有请求亲和性时使用，重启后需重新搜索。

```sh
QINGFEI_MCP_ENABLED=true
QINGFEI_MCP_ORIGIN=https://qingfei.szwbww.com
QINGFEI_MCP_REDIRECT_URI=https://oauth-redirect.googleusercontent.com/r/REPLACE_WITH_ACTUAL_ID
```

4. 用 admin 登录后台并打开同域名的 `/talent/mcp/manage`，核对回调，生成一次性显示的 Client Secret。Gemini 中添加 `https://qingfei.szwbww.com/talent/mcp`，展开 Advanced features，填写 Client ID `qingfei-gemini` 和密钥。按页面提示登录并明确同意。登录在另一个标签页完成时，返回授权页刷新。切勿将密钥粘贴到聊天窗口。
5. 先测试“@青飞 读取回复规范并概括答疑邮件注意事项”。再选择允许用于测试的专家，要求“提炼最新未回复来信，起草英文和中文翻译，只预览”。核对联系人、历史、主题、署名和附件，打开同域名审核链接，登录后确认才会覆盖后台草稿。关闭页面即放弃。保存会清除旧 QA 绑定，保留现有附件和会议块，不会发送。预览有效期 10 分钟，同一授权和联系人新预览替换旧预览。

## 部署路径与服务发现

`QINGFEI_MCP_ORIGIN` 只填协议和域名（可含端口），不加路径和末尾斜杠。默认读取 ServletContext 的实际部署路径。若网关将外部 `/talent` 剥离后转给根应用，额外设置 `QINGFEI_MCP_PUBLIC_PATH=/talent`。覆盖项仅控制对外 URL，不能替代网关转发。Google 回调地址独立配置，绝不添加应用前缀。

根据 [RFC 8414](https://www.rfc-editor.org/rfc/rfc8414#section-3.1) 和 [RFC 9728](https://www.rfc-editor.org/rfc/rfc9728#section-3.1)，客户端可能从域名根路径发现元数据。子路径 WAR 无法接管域名根路径，请在网关增加以下精确内部转发，保留现有 `/talent/` 代理。Nginx 示例适用于同一 server 已转发 `/talent/` 的情况。

```nginx
location = /.well-known/oauth-authorization-server/talent {
    rewrite ^ /talent/.well-known/oauth-authorization-server last;
}
location = /.well-known/oauth-protected-resource/talent/mcp {
    rewrite ^ /talent/.well-known/oauth-protected-resource/mcp last;
}
```

根路径部署不需要上述转发，去掉示例 URL 中的 `/talent` 即可。切换部署路径后需重新授权，旧令牌仅对应旧资源地址。

## 验收及撤销

```sh
curl -i https://qingfei.szwbww.com/.well-known/oauth-authorization-server/talent
curl -i https://qingfei.szwbww.com/.well-known/oauth-protected-resource/talent/mcp
curl -i -H 'Content-Type: application/json' -d '{}' https://qingfei.szwbww.com/talent/mcp
```

前两项应为 200，issuer 应为 `https://qingfei.szwbww.com/talent`，resource 应为 `https://qingfei.szwbww.com/talent/mcp`。第三项应返回 401 和 Bearer 发现信息，按响应头中的 resource_metadata 地址也应能读取相同的资源信息。支持授权码、PKCE S256、一次性授权码、30 分钟访问令牌和 30 天滚动刷新令牌。刷新后旧令牌作废。令牌仅可访问 MCP，不能用来调用原有后台 API。管理页展示近期授权、工具调用和保存事件，不展示邮件内容。撤销授权后旧令牌和待审预览失效。密钥泄漏时重置密钥并在 Gemini 更新配置。下线时先撤销，再关闭功能开关。普通后台退出登录不会撤销 OAuth 授权。

测试使用 JDK 11，执行 `mvn test -Dtest=McpIntegrationTest`。测试采用 H2 MySQL 兼容模式与模拟邮件服务。真实 MySQL 迁移测试另见 AGENTS.md。

### 草稿附件与日历邀请

需要随信附上启明介绍时，调用 `preview_draft` 传 `attachQiming: true`。省略时，服务端根据英文正文中明确的随附文件名或项目介绍措辞判断。传 `false` 可关闭自动添加，已有草稿附件仍保留。预览返回 `attachments` 和 `attachmentWarning`，只在管理员确认保存时复制内置 PDF。

需要随来信回复附上 Zoom 会议日历邀请（`.ics`）时，调用 `preview_draft` 传 `meeting`（`zoneId`、`startLocal`、`endLocal`、`zoomUrl`，可选 `mode`: `replace` 默认替换正文为系统 `MEETING_INVITATION` 模板，或 `append` 保留自定义正文并将模板会议块追加在末尾），或在审核页填写/修改对应字段（也可勾选移除已有日历附件）。服务端复用 `MeetingConfirmationService` 只读校验时区、时段与 Zoom 链接并生成 `.ics` 快照及会议正文块，预览返回 `calendarAttachment` 与 `renderedBody`，确认保存后在收发件箱可直接核对并带日历附件发送。日历附件仅支持回复专家来信的 `INBOUND` 草稿。

企业介绍 PPT、合作方案等由管理员在审核页选择，可多选。单个文件最多 10 MB，合计最多 20 MB、10 个。正文识别出的随附文件名缺失、声明附带日历邀请却未填写会议信息、或声明附带文件但附件为空时，保存会提示补齐。英文识别无法覆盖所有表述，保存前仍需逐项核对文件与正文。MCP 不接受本地路径或远程下载地址。

### 推荐发送时间（可选）

`preview_draft` 可选传入 `recommendedSendTime`（`beijingTime`、`localTime`、可选 `reason`），由模型结合历史对话时间、专家所在地时区与当地假期自行推算；系统不自动生成。保存后在收发信箱底部发送栏左侧以纯文字展示（无值时不显示），审核页也支持勾选移除。

### 批量待处理预审与 AI 改动说明（`triage.write`）

授权包含 `triage.write` 后，可一句话指令批量处理待处理专家（默认单批 **10** 位）：
- `get_knowledge(section="profile_rules")`：读取专家七项简介核验标准、产业白/黑名单与 `专业不合适` / `职称不合适` 判定规则。
- `list_pending_experts(limit=10, unprocessedOnly=true)`：拉取收发件箱中待处理且当前最新来信尚未生成 AI 记录、也无人工草稿的专家列表。
- `apply_ai_triage(...)`：对当前来信一次性写入标签（`[国家, 专业]` 或额外加 `专业不合适` / `职称不合适`）、跟进状态（合适者设为 `跟进中`）、所在地时区、英文回复草稿（含内置启明 PDF / 日历 / 推荐发送时间）及必填的 `aiReport`（申报要求核验依据、来信中文来意、回信完整中文对照翻译）。服务端强制校验：**绝不发送邮件、绝不把层级修改为 `有效 (APPLICATION)`、绝不覆盖人工已编辑的草稿**。
