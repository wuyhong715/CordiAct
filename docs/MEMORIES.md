# 长期记忆

`features.memories` 默认关闭。开启后会在新的根会话启动时异步处理历史，可能产生额外的模型费用。提取和合并自动运行，无需人工审批。对于未曾开启记忆的会话，日后开启也不会回填。

## 启用

可用 `cordiact features enable memories` 持续开启，`cordiact features disable memories` 关闭。开关只更新用户配置，不会调用模型或删除现有记忆。在新的会话中生效。

需要调整细节时，在 `~/.cordiact/codex/config.toml` 中配置以下选项。设置过 `CORDIACT_HOME` 时，改用该目录中的 `config.toml`。如果已有对应的表，请把字段合并到原表。

```toml
[features]
memories = true

[memories]
version = "v2"
generate_memories = true
use_memories = true
dedicated_tools = true
disable_on_external_context = true
# extract_model = "服务支持的提取模型"
# consolidation_model = "服务支持的合并模型"
```

这是启用示例。`dedicated_tools` 和 `disable_on_external_context` 的上游默认值均为 `false`。只想使用已有的摘要时，保留 `use_memories = true`，将 `generate_memories` 改为 `false`。此时不会追加备注或更新使用次数。关闭总开关后不再读取、生成或注入记忆，已保存的文件仍在。

- 仅在一次启动中启用可用 `cordiact --enable memories`。之后的启动同样需要开启才能生成或使用记忆。
- 在 ChatGPT 登录模式下，未选专用模型时，按固定发布版的推荐顺序使用 `gpt-6-luna` 提取、`gpt-6.1-terra` 合并。API Key 模式或自定义服务回退到会话模型。两项均可单独覆盖。提取模型需要支持严格 JSON Schema，合并模型需要支持工具调用或直接返回有效 Markdown。
- 只向当前配置的模型提供方发请求。若模型不支持、响应非法或网络中断，保留上一次成功的摘要。相同输入失败后退避一小时。退出时最多给正在进行的任务 2.5 秒收尾，未完成的工作可在下次启动继续。
- 只有开启自动生成期间新建的交互式终端和编辑器会话能作为材料。`exec` 可以读取已发布的上下文。临时会话、关闭历史的会话、子代理和独立审核不会启动处理。开启 `disable_on_external_context` 后，使用 MCP 或网页搜索的会话会被标记并跳过。
- 提取前会过滤图片、加密推理和界面事件，并尽力遮盖常见密钥、令牌和签名查询参数。脱敏不能识别所有敏感信息。可能包含秘密或受限信息的项目建议关闭记忆。

## 执行与存储

新配置优先选择 v2。显式指定 `version = "v1"` 或已有 v1 目录时沿用旧格式。可以在 v1 下开启 `dual_write = true`，让两种格式依次更新。双写会额外调用模型。两种格式的模型提示和四种记忆工具的声明来自固定版 Codex。

| 用户配置字段 | 默认值 | 作用 |
|---|---|---|
| `min_rate_limit_remaining_percent` | 25 | ChatGPT 主窗口和次窗口各自需要保留的最低百分比 |
| `min_rollout_idle_hours` | 6 | 仅处理已空闲的线程，最少 1 小时 |
| `max_rollout_age_days` | 10 | 最长历史回看窗口 |
| `max_rollouts_per_startup` | 2 | 单次启动最多提取的会话数 |
| `max_raw_memories_for_consolidation` | 256 | 参与本次合并的记录上限 |
| `max_unused_days` | 30 | 最近使用或生成后可参与合并的天数 |
| `consolidation_service_tier` | `default` | 合并请求的服务档位 |

启用自动生成并使用 ChatGPT 账号时，后台任务在启动时先查询额度。优先使用 `codex`，没有时检查首个可用配额。任一已知窗口剩余额度低于阈值，或服务已明确返回限额耗尽时，跳过这次提取和合并。恰好位于阈值时仍可执行，比较使用原始百分比。已有记忆仍可读取。与固定发布版相同，缺少快照或查询失败时仍会尝试生成。API Key 和自定义服务不执行这项检查。这个阈值不能用作费用上限。

1. 从同一工作目录、服务和账户范围内查找合格的历史。每个范围仅允许一个后台写入者。提取时优先保留用户原话和明确结果，按时间顺序发送。v2 使用 `rollout_summary` 和 `rollout_slug` 两个字段，正文上限为 9,000 UTF-8 字节。v1 还使用 `raw_memory`。
2. 根据使用次数和新鲜程度选择材料，计算相对于上一次成功快照的变化。没有变化就不调用合并模型。合并使用独立的临时上下文，只能读取记忆快照并改写允许的 Markdown 文件。没有终端、MCP、其他插件或联网工具。
3. 通过检查后发布新快照。已开始的会话继续使用启动时的摘要。下一次新会话才会看到更新。v2 的 `memory_summary.md` 小于 10,000 UTF-8 字节，引用的具体摘要文件必须存在。
4. 用户明确要求记住、忘记或修正某件事时，模型可以通过 `memories.add_ad_hoc_note` 追加一份带时间戳的备注。备注在后续合并生效，保留窗口为 14 天。`list`、`read`、`search` 支持分页、行号和跨行匹配。关闭专用工具展示时，已有摘要的会话可以延迟发现这些工具。

每个范围用私有散列子目录隔离。v2 存在 `$CORDIACT_HOME/memories_v2/`，v1 存在 `$CORDIACT_HOME/memories/`。散列包含工作目录、模型服务名称、端点、密钥环境变量名和可用的 ChatGPT 账户标识。API Key 的具体值不参与计算。若不同用户共用同一系统账户及相同的 API 配置，请为每人指定不同的 `CORDIACT_HOME`。

`.state.sqlite` 保存提取结果、失败记录和最后成功的快照。`rollout_summaries/`、`memory_summary.md` 等 Markdown 文件供本地查看。直接修改导出文件不会改写数据库。要清除已有记忆，先关闭功能并退出相关进程，再移走对应范围的整个目录。原会话日志独立存放在 `sessions/`。如需防止再次提取，保留关闭状态或将日志一同归档到其他位置。

## 与上游的差异

CordiAct 采用独立的工作目录范围，使用 SQLite 快照和临时差异文件，未引入上游全局状态服务及嵌套 Git。合并模型使用受限虚拟文件工具。单个超过 8 MiB 的日志跳过本轮提取。工具输出长度、检索游标和上下文预算采用本地上限。当前未接入远程记忆服务或完整引用展示。请按模型费用和隐私要求决定是否开启。
