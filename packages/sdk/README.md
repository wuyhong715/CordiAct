# 用 TypeScript 给 CordiAct 增加一个动作

安装包带有完整的 [`/markers` 示例](https://github.com/wuyhong715/CordiAct/tree/main/packages/sdk/starter)。它在终端和工作台中查找 `TODO` 或给定的文字。所有搜索都经过 Rust 的工作区检查。开发和测试此动作只需要 Node.js 26、npm 与 TypeScript 7，不需要 Rust、手机、账号或运行中的底座。

## 在独立目录中试用

准备同一构建的 `cordiact-sdk-0.2.0-alpha.3.tgz` 和 `cordiact-testkit-0.2.0-alpha.3.tgz`。安装 Linux 发行物后可在下方默认路径找到，也可以直接解压 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml) 的 `SDK-and-native-evidence-*`，将 `kit` 改为解压目录的绝对路径。系统的 `PATH` 中需有 `node`、`npm` 和 `tsc`。仅使用 Agent 的用户无需全局安装这些开发工具。

```sh
kit="$HOME/.local/opt/cordiact/current/examples"
sdk="$kit/cordiact-sdk-0.2.0-alpha.3.tgz"
testkit="$kit/cordiact-testkit-0.2.0-alpha.3.tgz"
work="$(mktemp -d)"
cd "$work"
tar -xzf "$sdk" --strip-components=2 package/starter
npm install --offline --ignore-scripts --no-save --no-audit --no-fund "$sdk" "$testkit"
tsc --project .
node check.mjs
npm pack --ignore-scripts
```

`plugin.mts` 只用 `import type`，TypeScript 会生成自包含的 `plugin.mjs`。`check.mjs` 用测试替身核对工具参数、匹配结果、被拒情况和清理。测试工具不会替作者执行文件操作或授权。`npm pack` 的产物是 `cordiact-example-markers-0.1.0.tgz`。核对归档内容和来源后，可以在临时项目中联调。

```sh
project="$(mktemp -d)"
printf '%s\n' 'TODO: add tests' 'FIXME: parser' > "$project/notes.md"
cordiact -C "$project" plugins install "$work/cordiact-example-markers-0.1.0.tgz"
cordiact -C "$project" plugins
cordiact -C "$project"
```

1. 从 `/plugins` 复制包含版本和摘要前缀的包标识。确认信任自己的代码后输入 `/enable --trust 包标识`。
2. 使用 `/markers` 查看第一行，使用 `/markers FIXME` 查看第二行。工作台「动作」中也会出现「查找待办」。
3. 用 `/disable project-markers` 单独停用。修改源码后可重新编译、测试、打包并导入新的归档。即便版本号相同也要核对新摘要。

## 如何改成自己的插件

- 同时修改 `package.json` 的 npm 名称和版本、`cordiact.json` 与入口默认导出的插件 ID。动作 ID 使用独立名称。插件和动作 ID 都以小写英文字母开头，最多 48 个字符，可含小写字母、数字、`-`、`_`。
- 入口默认导出 `Plugin`。`activate(ctx)` 中使用 `ctx.action` 注册手动动作，`ctx.tool` 注册模型工具，`ctx.onDispose` 释放资源。两种入口共享同一个 `Turn`。动作的 `turn.prompt` 是斜杠命令之后的文本。
- `turn.perform(key, operation)` 返回回执。每个不同的操作在回合内使用不同的键。同一键和相同参数返回已有回执。报告真实错误，批准或冲突交给底座处理。异步循环中检查 `turn.signal`。
- 替换 `loop`、`context`、`model`、`memory` 或 `team` 时，在清单和入口中同时声明 `provides` 与 `requires`，激活时用 `ctx.provide` 与 `ctx.get` 装配。可参考[完全替换编程循环的示例](https://github.com/wuyhong715/CordiAct/blob/main/examples/test-first/index.ts)和[公共类型](https://github.com/wuyhong715/CordiAct/blob/main/packages/sdk/src/index.ts)。
- API 1 的权限包括 `read`、`write`、`command`、`model`、`mcp`、`memory` 和 `team`。**同一 Agent 实例内的扩展共用一个 Node 进程，底座取各外部包声明权限的交集。** 只启用本示例就会把当前组合限制为只读，暂停在线模型和命令。需要恢复原能力时先停用它。权限检查不能替代对可执行代码的审查。
- 运行时只导入自包含 ESM。需要依赖库时请自行打包，保留许可证与必要声明。归档必须包含 `package.json`、`cordiact.json`、`plugin.mjs` 和 `LICENSE`，不含生命周期脚本、运行时依赖或额外源码。详细约束见[当前版本说明](https://github.com/wuyhong715/CordiAct/blob/main/docs/alpha.md#社区插件)。

### 提议命令

`turn.permissions` 提供当前档位，`turn.policy` 展示沙盒、审批条件和审批人。两个字段可选，用于兼容 API 1 的旧测试夹具。由 Rust 按真实会话、插件能力与队友角色共同限制，修改 TS 对象不能提权。插件需要声明 `command` 能力，写入和运行命令时先检查 `turn.mode`。

```ts
if (turn.mode === "plan") return "当前只读，跳过测试";
const result = await turn.perform("unit-tests", {
  kind: "command",
  program: "python3",
  args: ["-B", "-m", "unittest"],
  scope: "read-only",
});
if (result.status !== "ok") {
  return String(result.error ?? result.value.reason ?? result.status);
}
return String(result.value.stdout || result.value.stderr || "测试通过");
```

省略 `scope` 时遵循当前会话。`read-only` 运行在只读副本，`workspace` 请求可回写的断网副本。成功后检查回执中的 `sandbox`、`backend`、`written` 和 `omitted_inputs`。不要把命令退出码 0 当成文件已回写的证明。仅在用户明确需要本机操作时才提议 `{ kind: "command", program: "git", args: ["status"], scope: "host", justification: "需要读取真实工作区中的 Git 元数据" }`。拒绝或失败后不要自行扩大范围或重试。详见[权限与沙盒](https://github.com/wuyhong715/CordiAct/blob/main/docs/permissions.md)。

### 为回合添加上下文或替换服务

`ctx.around(async (turn, next) => next({ ...turn, history: ... }))` 可以为当前回合增加参考资料。在激活顺序中先注册的钩子先执行。调用 `next` 时保留原始工具、模式和取消信号，避免重复调用以免产生额外用量。testkit 的 `harness` 也运行这些钩子。

- `memory` 插件用 `ctx.around` 读取获准的 `turn.memory`，选出参考条目。普通回合结束时，用 `turn.stageMemory({ recall, learn, generate })` 提交回忆编号、本地降级用的用户原文片段以及是否请求自动生成。即使没有原文片段，也可以请求模型抽取。用户的管理动作通过 `turn.manageMemory()` 单独执行。见 [memory.ts](https://github.com/wuyhong715/CordiAct/blob/main/packages/agent/src/memory.ts)。
- `ctx.provide("memory", async (job, generate) => …)` 在独立进程中接收 `job.source` 和 `job.records`。按顺序用 `generate("extract", instructions, content)` 和 `generate("merge", instructions, content)` 请求模型。没有新事实时可以在抽取后直接返回 `{ writes: [] }`。每条写入包含 `text`、要合并的自动记录编号 `replaces` 和本轮原文依据 `evidence`。只能合并已经提供且未置顶的自动记录。底座负责复核和自动提交。用 Testkit 的 `h.distill(job, generate)` 离线测试。见 [distill.ts](https://github.com/wuyhong715/CordiAct/blob/main/packages/agent/src/distill.ts)。
- 从 `0.2.0-alpha.1` 迁移时，将旧的管理函数注册为动作，单独实现 `MemoryService`。`MemoryEffect` 的 `proposals` 已移除。使用同一构建发布的 SDK、测试夹具及底座。
- `team` 服务处理 `/team` 分工。`turn.coordinate` 的请求由用户原始动作约束。队友只获得 `turn.teammate` 中的角色、目标、分配、依赖和个人历史，能读取过滤后的任务板并发送消息。每名队友拥有独立进程，同一任务内需要共享的状态请使用板上消息。实现见 [team.ts](https://github.com/wuyhong715/CordiAct/blob/main/packages/agent/src/team.ts)。
- 提供上述服务要在清单里声明同名能力，并注册对应斜杠动作。替换内置服务的插件需要自行实现钩子。仅依赖已有服务时，在清单与插件中声明 `requires`，再用 `ctx.get` 获取。API 1 旧扩展没有新能力时组合不会自动拿到记忆和团队内容。
- 测试时可提供 `manageMemory`、`stageMemory`、`coordinate` 三种模拟服务。类型见 [collaboration.ts](https://github.com/wuyhong715/CordiAct/blob/main/packages/sdk/src/collaboration.ts)，例子见[回合钩子和队友消息测试](https://github.com/wuyhong715/CordiAct/blob/main/packages/agent/test/collaboration.test.ts)。

这些包随构建分发。当前没有向公共 npm 注册源发布。
