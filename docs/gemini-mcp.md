# Gemini 网页版接入青飞邮件

使用项目的 Spring Boot WAR。现有域名根路径提供网页、授权和 MCP，无需单独的 Python 服务、OAuth 服务或 Gemini API Key。此实现面向单个受信任的 Gemini 客户端和后台 admin 账号。请先核实 [Google 自定义应用准入要求](https://support.google.com/gemini/answer/17209137)。授权后，Gemini 可以读取 admin 可见范围内的专家邮件、草稿和内部业务知识。只为允许处理这些数据的账号授权。

## 启用

1. 在 Gemini 网页版 Settings → Connected Apps → Custom apps 中取得该应用实际使用的完整 OAuth redirect URI。按 [Google 授权文档](https://developers.google.com/connected-apps/mcp/oauth) 核实来源，生产环境使用 Google 提供的确切地址。拒绝使用通配符、请求中任意传来的地址或示例值。若需要先完成服务发现，可临时将回调配置为自有域名下不可授权的占位路径，取得平台值后替换并重启，再生成密钥。
2. 应用部署在 HTTPS 域名根路径。保留现有登录验证。反向代理转发 `/.well-known/oauth-authorization-server`、`/.well-known/oauth-protected-resource`、`/.well-known/oauth-protected-resource/mcp`、`/oauth/*`、`/mcp` 和 `/mcp/*`。保留 Authorization、Origin、Cookie 和表单。禁止缓存、记录正文、授权头和 URL 参数，对公网入口限流并限制请求大小。启用 HTTPS 安全 Cookie。
3. 在现有部署环境设置以下变量，替换示例域名和实际回调。默认关闭功能，Flyway V186 随 WAR 启动创建授权和审计表。知识来自构建时仓库内的邮件 Skill、确认 QA 和案例，变更后重新构建 WAR。搜索上下文和草稿预览暂存在内存，在单实例部署或有请求亲和性时使用，重启后需重新搜索。

```sh
QINGFEI_MCP_ENABLED=true
QINGFEI_MCP_ORIGIN=https://mail.example.org
QINGFEI_MCP_REDIRECT_URI=https://oauth-redirect.googleusercontent.com/r/REPLACE_WITH_ACTUAL_ID
```

4. 用 admin 登录后台并打开同域名的 `/mcp/manage`，核对回调，生成一次性显示的 Client Secret。Gemini 中添加 `https://mail.example.org/mcp`，展开 Advanced features，填写 Client ID `qingfei-gemini` 和密钥。按页面提示登录并明确同意。登录在另一个标签页完成时，返回授权页刷新。切勿将密钥粘贴到聊天窗口。
5. 先测试“@青飞 读取回复规范并概括答疑邮件注意事项”。再选择允许用于测试的专家，要求“提炼最新未回复来信，起草英文和中文翻译，只预览”。核对联系人、历史、主题、署名和附件，打开同域名审核链接，登录后确认才会覆盖后台草稿。关闭页面即放弃。保存会清除旧 QA 绑定，保留现有附件和会议块，不会发送。预览有效期 10 分钟，同一授权和联系人新预览替换旧预览。

## 验收及撤销

```sh
curl -i https://mail.example.org/.well-known/oauth-authorization-server
curl -i https://mail.example.org/.well-known/oauth-protected-resource/mcp
curl -i -H 'Content-Type: application/json' -d '{}' https://mail.example.org/mcp
```

前两项应为 200，第三项应返回 401 和 Bearer 发现信息。支持授权码、PKCE S256、一次性授权码、30 分钟访问令牌和 30 天滚动刷新令牌。刷新后旧令牌作废。令牌仅可访问 MCP，不能用来调用原有后台 API。管理页展示近期授权、工具调用和保存事件，不展示邮件内容。撤销授权后旧令牌和待审预览失效。密钥泄漏时重置密钥并在 Gemini 更新配置。下线时先撤销，再关闭功能开关。普通后台退出登录不会撤销 OAuth 授权。

测试使用 JDK 11，执行 `mvn test -Dtest=McpIntegrationTest`。测试采用 H2 MySQL 兼容模式与模拟邮件服务。真实 MySQL 迁移测试另见 AGENTS.md。
