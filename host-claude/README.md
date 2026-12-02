# Claude Code 宿主

CordiAct 可连接由你运行的 Claude Code 宿主。宿主使用固定版本的 Claude Agent SDK，沿用宿主账号的 Claude 认证和会话记录。手机持有独立的连接令牌。

安装 Node.js 22 和 Git 之后，进入本目录运行 `npm ci`。使用运行服务的系统账号配置 Claude 凭据，并准备手机信任的 TLS 证书。创建服务配置文件，例如 `claude-host.json`。

```json
{
  "bindAddress": "192.168.1.20",
  "port": 8443,
  "certificateFile": "/path/to/cert.pem",
  "privateKeyFile": "/path/to/key.pem",
  "stateFile": "/path/to/private/claude-sessions.json",
  "projects": [
    { "directory": "/home/developer/projects/example", "handedOff": [] }
  ]
}
```

用宿主的服务配置注入随机的 `CORDIACT_CLAUDE_TOKEN`，然后运行 `node cli.mjs claude-host.json`。在 Android 的工作区设置启用 Claude Code 连接器，从「工作区会话 → 连接宿主」输入 HTTPS 地址和连接令牌。不同信任范围的项目使用独立服务和令牌。

历史会话默认以只读方式出现。要续聊此前在桌面 CLI 中创建的会话，先在原终端退出该会话，再把它的 UUID 加入对应项目的 `handedOff` 并重启宿主。服务启动的会话可由同一服务续聊，服务在状态文件中保存其归属。断开手机连接后，活动回合和待回答请求继续由宿主管理。Git 差异显示已跟踪的文件，以宿主的 HEAD 为基准。

宿主的审批绑定到具体工具调用，并在超时后失效。项目文件和测试使用宿主进程的系统权限。通过宿主账号和运行环境设置项目权限。
