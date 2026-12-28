# CordiAct Plugin Bundle 规范

版本为 `cordiact.bundle/v1`。本文定义 profile 和 bundle 的发现、锁定、安装、组合及回滚协议。它与 TypeScript SDK 的工具接口相互独立。

## 目录布局

一个 profile 位于 `$CORDIACT_HOME/profiles/<name>/`。

```text
package.json
cordis.patch.yml
pnpm-lock.yaml
bundles/                 # 可选的离线 bundle
state/                   # daemon 生成的事务和审计状态
```

`package.json` 描述 profile 的名称、版本、Node 和 SDK 兼容范围。`cordis.patch.yml` 描述 ordered patches。`pnpm-lock.yaml` 是解析后的依赖锁，不能由 daemon 在 `commit` 阶段隐式改写。

## Bundle manifest

bundle 根目录中的 `bundle.json` 必须包含以下字段。

```json
{
  "format": "cordiact.bundle/v1",
  "id": "example.tools",
  "version": "1.2.3",
  "source": {
    "type": "npm",
    "name": "@example/cordiact-tools",
    "version": "1.2.3",
    "integrity": "sha256-..."
  },
  "compatibility": {
    "node": ">=26 <27",
    "sdk": ">=0.3.0-alpha.2 <0.4.0",
    "cordex": "0.181.0-alpha.32"
  },
  "capabilities": ["tools", "ui"],
  "entry": "dist/index.js",
  "files": [{"path": "dist/index.js", "sha256": "..."}]
}
```

`source.type` 支持 `npm`、`git` 和 `local`。npm 必须包含精确版本和完整性摘要。git 必须包含仓库地址、固定 commit 和摘要。local 必须是绝对路径，并在安装时计算摘要。`entry` 必须位于 bundle 根目录，不能是符号链接或路径穿越结果。

能力名称用于组合前检查和 UI 展示。推荐能力包括 `llm`、`sessions`、`systemPrompt`、`tools`、`agents`、`agentLoop`、`approvals` 和 `ui`。声明能力不等于获得权限。文件、网络、凭据和模型访问仍由 Rust 与 Agent 上下文限制。

## Ordered patch

`cordis.patch.yml` 是有序数组。每项包含 `id`、`target`、`operation`、`plugin` 和可选的 `before`、`after`。`target` 必须是公开 seam 名称，`operation` 支持 `replace`、`extend` 和 `observe`。

```yaml
patches:
  - id: example-tools
    target: tools
    operation: extend
    plugin: example.tools
    after: codex.defaults
```

同一个 target 的顺序由 `before` 和 `after` 解析。出现环、未满足依赖、重复 ID 或未知 target 时，候选组合整体失败。默认 Codex patch 具有固定 ID，插件不能删除它。需要改变默认提示词、审批或沙盒的 profile 必须显式声明兼容风险，并在 UI 中显示。

## 安装事务

市场和本地 CLI 都调用同一个事务协议。

1. `prepare` 验证来源、签名或摘要、兼容范围和许可证。
2. `stage` 把内容写入 profile 的临时目录，并校验每个 `files` 摘要。
3. `check` 解析 lockfile、patch 图和能力边界，执行组合健康检查。
4. `commit` 在 Rust writer lock 下原子替换 manifest、lockfile 和组合指针。
5. `activate` 发出 `plugin/transaction/completed`，并附上 revision。

任一阶段失败都发出 `plugin/transaction/failed`，旧组合继续服务。回滚使用最近一次成功 revision。涉及 Rust、沙盒、凭据或存储边界的变更必须返回 `restart-required`，不得通过 HMR 强行加载。

当前 `profile/transaction` 已实现候选 profile 的原子写入、bundle 兼容性、文件摘要、路径和 patch 图预检。npm 或 Git bundle 必须已经物化到 profile 的 `bundles/<id>`，并在来源中带与 bundle 内容摘要匹配的 `sha256-*` 完整性字段。市场下载和物化仍由 Catalog 事务负责，预检失败会恢复旧 `package.json` 并广播失败事件。

## 运行时约束

- 插件代码运行在受信任 Node 进程，安装前必须展示来源和权限声明。
- 插件只能 import 公开 SDK，不能读取 `.upstream`、token 文件或 Rust 私有管道。
- `activate` 必须注册工具、事件和清理函数。`dispose` 按逆序执行，单个失败不阻止其余清理。
- 工具输入必须校验，结果必须可 JSON 序列化。写操作不能标记为 `readOnly`。
- HMR 只替换候选 TypeScript 组合。运行中的回合不迁移，当前回合完成后才使用新 revision。
- 日志不包含凭据、原始响应、私有推理或未脱敏文件内容。

## lockfile 最小字段

lockfile 的每个条目至少包含 bundle ID、版本、来源、commit 或 npm 版本、SHA-256、解析后的依赖、SDK 兼容范围、激活 revision 和安装时间。安装时间只用于审计，不参与行为哈希。排序使用 UTF-8 字节序，以便不同平台得到相同摘要。
