# TypeScript 插件

内置能力通过 `@deepseek-ai/cordis` 注册，回合循环、请求、上下文和工具分别提供服务。外部插件使用 [小型类型接口](../packages/sdk/src/index.ts)。随包示例为 [length.ts](../examples/plugin/length.ts)。

```bash
cordiact --plugin "$PWD/examples/plugin/length.ts" plugins
cordiact --plugin "$PWD/examples/plugin/length.ts" exec "调用 fixture_length，计算「开发」的长度"
```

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

插件以当前用户的权限在 Node 主进程执行，可访问环境和文件。只加载自己审查过的绝对路径。CordiAct 不会自动导入项目内的 JS 文件。模型生成的 JavaScript 在另一套受限的解释器中运行。两者有独立的安全边界。
