# Web 工作台

`packages/web` 是 CordiAct 的独立图形工作台。它沿用 Codex 的核心交互顺序，打开后可以直接开始编程对话，常用操作、审批状态和会话切换都在同一屏内完成。插件管理页单独展示插件来源、版本、工具数量、权限范围和启停状态，页面不会暗中加载项目里的 JavaScript。

## 运行与构建

开发时使用 Vite：

```bash
corepack pnpm --dir packages/web dev
```

发布静态产物：

```bash
corepack pnpm web:build
```

产物位于 `dist/web`，可以由桌面壳、独立 WebView 或受保护的静态服务器提供。当前默认内容在没有 app-server bridge 时使用演示会话，方便设计检查。真实运行时由宿主注入 `window.cordiact.request(method, params)`，工作台会调用以下方法：

| 页面动作 | app-server 方法     | 说明                                 |
| -------- | ------------------- | ------------------------------------ |
| 发送回合 | `turn/start`        | 传入 thread ID 与文本输入            |
| 切换插件 | `plugin/setEnabled` | 仅改变显式插件配置，不替换内置 Agent |

插件安装、卸载、市场变更和启停请求完成后，宿主广播
`plugin/transaction/completed`，携带 `transactionId`、操作名、状态和脱敏结果。
失败事务广播 `plugin/transaction/failed`，页面应保留旧状态并提示用户重试。

宿主必须通过已有的本地 app-server 或桌面桥接层提供该接口。浏览器页面不直接读取凭据，也不绕过 Rust 沙盒和审批。远程连接仍遵守 `docs/APP_SERVER.md` 的认证和来源限制。

由 daemon 托管的同源页面在没有桌面注入对象时，会自动连接当前 origin 的 `/ws`，先发送 `initialize`，再把请求和通知适配为 `window.cordiact`。桌面壳注入的 bridge 优先级更高。WebSocket 不接受 URL 查询参数中的 token，页面访问时应由 daemon 通过受保护的 HTTP 引导请求设置 HttpOnly cookie。

## 页面职责

- **工作台**负责会话、消息流、计划、工具回执、审批卡和当前工作区状态的呈现。
- **任务记录**负责恢复同一会话，数据源仍是官方 paginated JSONL 和 app-server。
- **插件管理**负责市场和本地插件的发现、来源显示、权限提示、启停和重新加载入口。实际安装、校验和加载由 TypeScript CLI 的 `Catalog` 与 `Plugins` 完成。
- **Rust 底座**继续负责进程、沙盒、凭据、网络和文件边界。Web UI 只能发起协议请求，不能直接执行命令。

## 视觉约束

工作台采用浅色、留白和清晰文字。深色侧栏只作为导航锚点，主区域使用白色卡片和低对比边框。审批、沙盒和插件权限使用独立色彩提示，避免把“已启用”误解成“已授权”。移动宽度下导航收缩为图标栏，输入框和审批按钮保持可触达尺寸。

## 当前边界

这一版完成了可运行的 Web UI 和插件页，以及对 app-server 的最小桥接契约。需要断线恢复的宿主应先调用实验接口 `thread/resume` 的 `includeEventStream`，再用 `thread/events/replay` 携带上次游标补齐通知。收到 `reset: true` 时以线程快照和未完成条目重建视图。插件市场的真实网络操作仍复用已有 CLI/app-server 服务。演示数据不会被写入会话日志。
