# CordiAct 开发宿主

开发宿主在 Linux 上按 Git 提交创建独立任务 worktree，支持预览和批准多文件文本改动、执行预设验证、导出 Git 差异和查询持久化回执。当前入口为宿主操作员的本地 CLI。需要 Node.js 24 和 Git 2.29 或更新版本。

## 配置

保存为宿主操作员拥有的 JSON 文件。将仓库和状态目录放在彼此独立的位置。状态目录保存任务 worktree 和回执，必须仅对当前用户开放。配置可定义多个项目和多个验证预设。

```json
{
  "version": 1,
  "stateDirectory": "/home/operator/cordiact-tasks",
  "projects": {
    "example": {
      "repository": "/home/operator/projects/example",
      "verification": {
        "unit-tests": {
          "executable": "/usr/bin/node",
          "args": ["--test"],
          "timeoutMs": 60000
        }
      }
    }
  },
  "limits": {
    "maxFiles": 20,
    "maxPatchBytes": 131072,
    "maxVerificationOutputBytes": 131072
  }
}
```

验证使用配置中的程序及参数，在任务 worktree 内启动。执行继承当前 Linux 用户权限，适用于操作员信任的仓库和验证预设。调用省略 shell，使用独立临时主目录、最小环境和进程组。可用预设的 `env` 补充非机密环境变量。需要生成构建产物时，预设可以把构建目录指向临时目录，以便验后复核源版本。

## 操作

以下命令假设开发宿主运行于 CordiAct 检出目录。先获取项目的完整基准提交 ID，再替换示例的 `COMMIT`。

```sh
node host-development/cli.mjs --config /path/to/host.json create task-1 example COMMIT
node host-development/cli.mjs --config /path/to/host.json status task-1
```

`create` 返回任务目录。为每个待改文件计算 SHA-256，并写入提案文件。例如将 `edits.json` 的 `expectedRevision` 替换为对该任务目录文件执行 `sha256sum` 得到的完整摘要。

```json
[
  {
    "path": "src/math.js",
    "expectedRevision": "FILE_SHA256",
    "oldText": "return a - b",
    "newText": "return a + b"
  }
]
```

替换要求原文本恰好出现一次。新增用 `"action": "add"`、`expectedRevision: null` 和空的 `oldText`，目标父目录必须已存在。删除用 `"action": "delete"`、目标摘要、完整的 `oldText` 和空的 `newText`。每条路径只出现一次。使用 `prepare` 查看完整受限的新旧文本，确认后把返回的 `approval` 传给 `apply`。写入期间保持同一个任务只有一个写入者。

```sh
node host-development/cli.mjs --config /path/to/host.json prepare task-1 patch-1 < edits.json
node host-development/cli.mjs --config /path/to/host.json apply task-1 patch-1 PATCH_APPROVAL
node host-development/cli.mjs --config /path/to/host.json diff task-1
node host-development/cli.mjs --config /path/to/host.json plan-verification task-1 test-1 unit-tests
node host-development/cli.mjs --config /path/to/host.json verify task-1 test-1 TEST_APPROVAL
```

标准输出为单个 JSON 对象。`diff` 返回可导出的 `patch` 和其 SHA-256 `revision`，包含任务目录内的普通未跟踪文件。验证方案列出程序、参数、环境变量名和超时，摘要绑定该预设和当时的差异版本。验证回执保存真实退出码、耗时、截断状态及有界日志。若测试通过时无法复核工作树版本，会看到 `UNKNOWN`。Git 检出文件限制为普通文件，包含符号链接或子模块的基线会被拒绝。

## 恢复

任务与操作 ID 可跨宿主 CLI 进程查询。同一终态操作再次提交会返回已有回执。若启动 worktree 后进程中断，可运行 `recover-create RUN` 核对它是否完整。中断的补丁通过 `reconcile RUN OPERATION` 比对每个目标的实际摘要并清理该操作的暂存文件。只有部分目标到达预期修订时返回 `PARTIAL`。回执中的 `checkpointed` 表示进程中断前已持久化的逐文件写入记录。

验证进程被杀或无法确认其结束时，回执保持 `UNKNOWN`，新操作暂停。操作员核对宿主进程后可从新的任务继续。

## 在 Android 查看宿主任务

现有配置可加入 `observer` 对象。宿主明确启动后才开始监听。将 `bindAddress` 设为设备可达的宿主接口地址，将 `host` 设为设备使用的 IPv4 地址或 DNS 名称。证书和私钥文件须由宿主操作员持有，私钥权限设为 `0600`。

```json
{
  "observer": {
    "bindAddress": "192.168.1.20",
    "host": "192.168.1.20",
    "port": 8443,
    "certificateFile": "/home/operator/cordiact-tls/cert.pem",
    "privateKeyFile": "/home/operator/cordiact-tls/key.pem"
  }
}
```

在一个终端启动观察服务，在另一个终端为已有任务生成临时授权。授权最长 24 小时。指定 `--diff` 会允许客户端读取完整任务差异，其中可能包括 Git 忽略的普通产物文件。

```sh
node host-development/cli.mjs --config /path/to/host.json observe-serve
node host-development/cli.mjs --config /path/to/host.json observe-grant example task-1 900 --diff
```

通过受信渠道将授权 JSON 传给 Android 用户。在目标会话进入「会话项目 → 宿主任务」，粘贴命令的完整输出并连接。连接绑定宿主证书、项目、任务和基线。刷新会重新读取宿主回执，适用于断线重连。可在界面主动读取授权范围内的差异，或者发送 `/review --host` 将文本差异交给当轮选定的模型审查。审查快照记录项目、任务、基准提交与差异 SHA-256。任务审批和验证继续在宿主 CLI 完成。

用 `observe-revoke GRANT_ID` 撤销授权。Android 的「解除绑定」移除当前会话保存的凭据。更换证书后重新签发授权。客户端和宿主均使用 TLS 1.3，拒绝无效证书或与授权不符的响应。此功能需要 Android 10 或更高版本。
