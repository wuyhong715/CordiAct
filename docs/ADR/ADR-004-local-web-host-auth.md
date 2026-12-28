# ADR-004 本地 daemon Web 宿主与认证

状态为已接受。日期为 2026-12-28。

## 背景

独立图形工作台和桌面壳需要复用同一 app-server 协议。静态页面直接访问本地进程会遇到跨源请求、未授权命令和断线后状态丢失。宿主还需要托管 `dist/web`，便于桌面壳与浏览器使用一致实现。

## 决策

`cordiactd` 提供本地 HTTP 和 WebSocket daemon。

- 默认只绑定 loopback。Unix 平台优先使用 Unix socket，TCP 监听必须显式启用。
- Web UI 由 daemon 托管，静态资源和 app-server 使用同一 origin。
- 首次启动生成一次性 bearer token。token 只通过受信任的启动握手交给桌面壳或本地浏览器。
- HTTP 和 WebSocket 都要求 bearer token。WebSocket 在握手阶段校验 token，连接建立后不接受 query string 中的凭据。
- Origin 使用严格 allowlist。缺少或不匹配 Origin 的浏览器请求拒绝，桌面壳使用宿主注入的 origin。
- daemon 关闭、token 轮换或认证失败时，所有会话流发送可恢复的关闭事件，不泄漏凭据或本地路径。

## 请求边界

Web 层只能调用公开 app-server 方法。命令、文件修改、MCP 调用、插件事务和 shell 命令仍由 TypeScript Agent 与 Rust 系统底座校验。静态页面不能直接访问凭据、插件目录或 Rust 私有 RPC。

事件流使用 `threadId`、`turnId`、`itemId` 和单调 sequence。客户端断线后使用 `thread/resume` 和 sequence cursor 补齐事件，重复事件按 ID 幂等处理。daemon 不把 bearer token 写入 rollout、浏览器日志或错误文本。

## 威胁模型

该设计防护同一用户机器上的普通网页跨源访问、误绑定局域网地址和重放旧 token。它不把本地 daemon 视为多用户隔离边界，也不能抵御拥有同一用户权限的恶意本地进程。需要远程访问时，应部署独立身份代理和显式反向代理，不得直接开放 daemon 端口。

## 后果

桌面壳、终端和浏览器共享协议，恢复逻辑集中在 daemon。一次性 token 和严格 Origin 会要求开发工具提供显式登录流程，但能避免把本地命令面暴露给任意网页。
