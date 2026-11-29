+# CordiAct 开发宿主
+
+开发宿主在 Linux 上按 Git 提交创建独立任务 worktree，支持预览和批准多文件文本改动、执行预设验证、导出 Git 差异和查询持久化回执。当前入口为宿主操作员的本地 CLI。需要 Node.js 24 和 Git 2.29 或更新版本。
+
+## 配置
+
+保存为宿主操作员拥有的 JSON 文件。将仓库和状态目录放在彼此独立的位置。状态目录保存任务 worktree 和回执，必须仅对当前用户开放。配置可定义多个项目和多个验证预设。
+
+```json
+{
+  "version": 1,
+  "stateDirectory": "/home/operator/cordiact-tasks",
+  "projects": {
+    "example": {
+      "repository": "/home/operator/projects/example",
+      "verification": {
+        "unit-tests": {
+          "executable": "/usr/bin/node",
+          "args": ["--test"],
+          "timeoutMs": 60000
+        }
+      }
+    }
+  },
+  "limits": {
+    "maxFiles": 20,
+    "maxPatchBytes": 131072,
+    "maxVerificationOutputBytes": 131072
+  }
+}
+```
+
+验证使用配置中的程序及参数，在任务 worktree 内启动。执行继承当前 Linux 用户权限，适用于操作员信任的仓库和验证预设。调用省略 shell，使用独立临时主目录、最小环境和进程组。可用预设的 `env` 补充非机密环境变量。需要生成构建产物时，预设可以把构建目录指向临时目录，以便验后复核源版本。
+
+## 操作
+
+以下命令假设开发宿主运行于 CordiAct 检出目录。先获取项目的完整基准提交 ID，再替换示例的 `COMMIT`。
+
+```sh
+node host-development/cli.mjs --config /path/to/host.json create task-1 example COMMIT
+node host-development/cli.mjs --config /path/to/host.json status task-1
+```
+
+`create` 返回任务目录。为每个待改文件计算 SHA-256，并写入提案文件。例如将 `edits.json` 的 `expectedRevision` 替换为对该任务目录文件执行 `sha256sum` 得到的完整摘要。
+
+```json
+[
+  {
+    "path": "src/math.js",
+    "expectedRevision": "FILE_SHA256",
+    "oldText": "return a - b",
+    "newText": "return a + b"
+  }
+]
+```
+
+替换要求原文本恰好出现一次。新增用 `"action": "add"`、`expectedRevision: null` 和空的 `oldText`，目标父目录必须已存在。删除用 `"action": "delete"`、目标摘要、完整的 `oldText` 和空的 `newText`。每条路径只出现一次。使用 `prepare` 查看完整受限的新旧文本，确认后把返回的 `approval` 传给 `apply`。写入期间保持同一个任务只有一个写入者。
+
+```sh
+node host-development/cli.mjs --config /path/to/host.json prepare task-1 patch-1 < edits.json
+node host-development/cli.mjs --config /path/to/host.json apply task-1 patch-1 PATCH_APPROVAL
+node host-development/cli.mjs --config /path/to/host.json diff task-1
+node host-development/cli.mjs --config /path/to/host.json plan-verification task-1 test-1 unit-tests
+node host-development/cli.mjs --config /path/to/host.json verify task-1 test-1 TEST_APPROVAL
+```
+
+标准输出为单个 JSON 对象。`diff` 返回可导出的 `patch` 和其 SHA-256 `revision`，包含任务目录内的普通未跟踪文件。验证方案列出程序、参数、环境变量名和超时，摘要绑定该预设和当时的差异版本。验证回执保存真实退出码、耗时、截断状态及有界日志。若测试通过时无法复核工作树版本，会看到 `UNKNOWN`。Git 检出文件限制为普通文件，包含符号链接或子模块的基线会被拒绝。
+
+## 恢复
+
+任务与操作 ID 可跨宿主 CLI 进程查询。同一终态操作再次提交会返回已有回执。若启动 worktree 后进程中断，可运行 `recover-create RUN` 核对它是否完整。中断的补丁通过 `reconcile RUN OPERATION` 比对每个目标的实际摘要并清理该操作的暂存文件。只有部分目标到达预期修订时返回 `PARTIAL`。回执中的 `checkpointed` 表示进程中断前已持久化的逐文件写入记录。
+
+验证进程被杀或无法确认其结束时，回执保持 `UNKNOWN`，新操作暂停。操作员核对宿主进程后可从新的任务继续。CLI 已覆盖本机进程间恢复，Android 认证接入与跨设备重新连接仍需独立验收。
