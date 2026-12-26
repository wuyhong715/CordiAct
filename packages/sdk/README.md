# 用 TypeScript 给 CordiAct 增加一个动作

安装包带有完整的 [`/markers` 示例](https://github.com/wuyhong715/CordiAct/tree/main/packages/sdk/starter)。它在终端和工作台中查找 `TODO` 或给定的文字。所有搜索都经过 Rust 的工作区检查。开发和测试此动作只需要 Node.js 26、npm 与 TypeScript 7，不需要 Rust、手机、账号或运行中的底座。

## 在独立目录中试用

准备同一构建的 `cordiact-sdk-0.1.0-alpha.1.tgz` 和 `cordiact-testkit-0.1.0-alpha.1.tgz`。安装 Linux 发行物后可在下方默认路径找到，也可以直接解压 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml) 的 `SDK-and-native-evidence-*`，将 `kit` 改为解压目录的绝对路径。系统的 `PATH` 中需有 `node`、`npm` 和 `tsc`。仅使用 Agent 的用户无需全局安装这些开发工具。

```sh
kit="$HOME/.local/opt/cordiact/current/examples"
sdk="$kit/cordiact-sdk-0.1.0-alpha.1.tgz"
testkit="$kit/cordiact-testkit-0.1.0-alpha.1.tgz"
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
- 替换 `loop`、`context` 或 `model` 时，在清单和入口中同时声明 `provides` 与 `requires`，激活时用 `ctx.provide` 与 `ctx.get` 装配。可参考[完全替换编程循环的示例](https://github.com/wuyhong715/CordiAct/blob/main/examples/test-first/index.ts)和[公共类型](https://github.com/wuyhong715/CordiAct/blob/main/packages/sdk/src/index.ts)。
- API 1 的权限包括 `read`、`write`、`command`、`model` 和 `mcp`。**所有扩展共用一个 Node 进程，底座取各外部包声明权限的交集。** 只启用本示例就会把当前组合限制为只读，暂停在线模型和命令。需要恢复原能力时先停用它。权限检查不能替代对可执行代码的审查。
- 运行时只导入自包含 ESM。需要依赖库时请自行打包，保留许可证与必要声明。归档必须包含 `package.json`、`cordiact.json`、`plugin.mjs` 和 `LICENSE`，不含生命周期脚本、运行时依赖或额外源码。详细约束见[当前版本说明](https://github.com/wuyhong715/CordiAct/blob/main/docs/alpha.md#社区插件)。

这些包随构建分发。当前没有向公共 npm 注册源发布。
