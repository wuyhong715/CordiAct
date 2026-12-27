# TypeScript 插件

内置能力通过 `@deepseek-ai/cordis` 注册，回合循环、请求、上下文和工具分别提供服务。外部插件使用 [小型类型接口](../packages/sdk/src/index.ts)。随包示例为 [length.ts](../examples/plugin/length.ts)。

```bash
cordiact --plugin "$PWD/examples/plugin/length.ts" plugins
cordiact --plugin "$PWD/examples/plugin/length.ts" exec "调用 fixture_length，计算「开发」的长度"
```

安装包自带示例，默认路径是 `~/.local/opt/cordiact/current/examples/plugin/length.ts`。上面的 `plugins` 只列出当前注册的组件，`exec` 会把工具声明发给模型并产生用量。插件采用 Node 26 的原生模块加载方式。使用 `import type` 引用 SDK 类型，运行时无需安装 SDK。仓库以外的插件可以像[随包示例](../examples/plugin/length.ts)一样用相对路径指向类型文件，也可以自行配置工作区的类型解析。

插件默认导出包含 `id` 和 `activate` 的对象。激活期可用 `api.tool` 注册函数工具，`api.onEvent` 订阅 JSONL 事件的副本，用 `api.dispose` 清理资源。声明为 `readOnly` 的纯读取工具可与其他读操作并行。写操作会等待已开始的读取完成。

```ts
import type { Plugin } from "@cordiact/sdk"

export default {
  id: "example",
  activate(api) {
    api.tool({
      name: "upper",
      description: "Uppercase a string",
      parameters: {
        type: "object", properties: { value: { type: "string" } },
        required: ["value"], additionalProperties: false
      },
      readOnly: true,
      run({value}) {
        if (typeof value !== "string") throw Error("expected a string")
        return value.toUpperCase()
      }
    })
  }
} satisfies Plugin
```

## 回合和生命周期

- 插件 ID 和工具名均以小写英文字母开头，长度为 1 至 64 个字符。后续可以使用小写字母、数字、下划线和短横线。ID 在当前插件表中唯一。工具名与同一工具目录中的其他工具冲突时会报错。
- 只在 `activate` 完成之前注册工具、订阅事件和登记清理函数。将每个会话的可变状态放在 `activate` 内。Node 会复用同一路径的模块。
- `run(input, context)` 收到对象参数和当前会话的 `threadId`、`cwd`、`signal`、`sandbox`。请校验输入类型，把 `signal` 传给支持取消的操作，返回可以序列化成 JSON 的值。工具输出将发给模型。隔离线程和未选择执行环境的回合不提供外部工具。
- `onEvent` 适合做轻量记录。每个观察函数收到独立副本，异步处理不会暂停回合。观察函数抛出错误或返回被拒绝的 Promise 后停止订阅。需要在退出前写完的数据，请在 `dispose` 中等待。清理函数按注册顺序倒序执行，一个清理函数失败后仍会执行其余函数，最后报告错误。

## 移植内置能力

[默认注册表](../packages/agent/src/index.ts)中的 `defaults()` 将上下文、采样、回合循环、审核和记忆注册为服务。服务类型由 [Services](../packages/agent/src/plugins.ts) 约束。终端和编辑器复用这些服务。外部 SDK 不提供替换内置服务或直接调用 Rust 私有管道的接口。

新增原版内置工具时，先在[移植记录](PORTING.md)核对来源。将工具声明、分派条件和回执放在 [tools](../packages/agent/src/tools) 下，用 `plugins.tools` 注册回合工厂。[Router](../packages/agent/src/tools/router.ts) 负责直接调用和 Code Mode 的共用路由。需要系统操作时，复用现有执行、审批和沙盒接口。可参考[工具对照](../tests/parity.py)和[安装后示例测试](../tests/install.py)，使用回环模型验证调用 ID、输出与实际文件结果。

## 信任边界

`context.sandbox` 是当前模型的权限说明。插件以当前用户的权限在 Node 主进程执行，可访问环境和文件。只加载自己审查过的绝对路径。CordiAct 不会自动导入项目内的 JS 文件。模型生成的 JavaScript 在另一套受限的解释器中运行。两者有独立的安全边界。
