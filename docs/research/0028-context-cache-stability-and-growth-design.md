# 0028 模型 API 与上下文缓存稳定性

CordiAct 基线为 [PR #98 的合并提交](https://github.com/wuyhong715/CordiAct/commit/c64bef64806efbf291d2b4e4d7ad289927c79800)。[0014](0014-context-control-and-compaction-design.md) 记录了 P0–P3 的初始设计。当前实现已经有工具输出分页、历史投影、溢出恢复和后台候选。

## 上游对照

Codex 在普通回合保留已发送的请求前缀和线程缓存键，追加上下文更新。自动压缩可按前缀之后的增长计费，模型总窗口仍限制完整输入。后台候选安装前检查历史代次和路由归属，并保留生成摘要期间的新输入。 [前缀测试](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/tests/suite/prompt_caching.rs#L474) · [窗口预算](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/session/context_window.rs#L60) · [候选安装](https://github.com/openai/codex/blob/065e18b04021008e2e7d504db8dc50275f589f73/codex-rs/core/src/session/compaction_replacement.rs#L40)

DeepSeek Harness 的 Messages 适配器分别处理请求序列化、usage 和思考块，在工具续轮回放原生思考块，并按模型支持的档位发送 `thinking` 和 `output_config.effort`。 [请求序列化](https://github.com/deepseek-ai/deepseek-harness/blob/4b399c39a6d1479cd84ca591b4d7c88e24d38a96/packages/llm/llm-deepseek/src/serialize.ts) · [流式解析](https://github.com/deepseek-ai/deepseek-harness/blob/4b399c39a6d1479cd84ca591b4d7c88e24d38a96/packages/llm/llm-deepseek/src/translate.ts)

## CordiAct 请求与缓存

| 路由 | 请求能力 | 缓存证据 |
| --- | --- | --- |
| OpenAI Chat Completions / Responses | 分别使用 messages 或 input，按协议映射推理强度、结构化输出和工具选项。Responses 支持 verbosity。 | 发送会话稳定 `prompt_cache_key`，读取嵌套 `cached_tokens`。 |
| DeepSeek Chat Completions / Messages | 按路由编码思考开关与档位。工具续轮回放同模型的原生思考信息。 | 服务端按前缀缓存，读取 Chat hit/miss 或 Messages cache usage。 |
| Anthropic Messages | Claude 推理预算、工具选择和停止序列。并行工具结果共用一个用户消息。 | 将可复用的系统内容标为 `cache_control`，分别读取 cache creation 和 cache read。 |
| Gemini GenerateContent | `generationConfig` 承载 thinking、采样和输出 schema。保留函数调用 ID 和签名。 | 官方端点复用 `cachedContents`，从 usage 验证 `cachedContentTokenCount`。 |

会话层的缓存键跨普通回合与压缩保持稳定。稳定输入指纹覆盖固定系统消息和排序后的工具目录。会话、模型、端点或前缀变化才需要更换 Gemini 资源，资源与凭据和工作区绑定。Android 保存资源名和到期时间。过期、找不到资源或创建失败遵循缓存模式和有界重试。缓存是否命中还取决于厂商阈值、账户资格和有效期。 [OpenAI](https://platform.openai.com/docs/guides/prompt-caching) · [DeepSeek](https://api-docs.deepseek.com/guides/kv_cache) · [Anthropic](https://docs.anthropic.com/en/docs/build-with-claude/prompt-caching) · [Gemini](https://ai.google.dev/gemini-api/docs/caching)

阈值计算同时考虑稳定前缀和总窗口，将系统提示、工具声明、引用和通知纳入输入预算。原生工具循环在结果第一次发送前限制内联内容，提供 spill 分页读取。历史压缩只更改投影。后台候选绑定活动压缩记录、窗口预算和请求身份。安装时比较预期记录并在同一事务替换。连续选到同一压缩范围时复用已安装的摘要。达到总窗口硬上限之前，下一次自动压缩至少要多覆盖可用输入预算的 5%，下限为 256 个估算 token。

安卓模型设置和输入区使用已声明的推理档位。高级请求选项由类型化接口表达。旧配置缺失新字段时继续使用默认值。用量按模型展示厂商上报的缓存读取、写入与未命中数量。

## 验收

协议夹具检查请求格式、usage 字段、Gemini 资源跨实例复用，以及压缩后缓存键不变。GitHub Actions 的 `Model interoperability` 运行这些夹具。四家真实端点验收使用每次唯一且足够长的合成前缀，要求 warm 请求返回正的缓存读计数，并以不同参数再运行一次。Anthropic 同时要求 cold 写计数大于零，Gemini 同时要求资源名相同。

真实测试需要仓库的 `CORDIACT_LIVE_OPENAI_KEY`、`CORDIACT_LIVE_DEEPSEEK_KEY`、`CORDIACT_LIVE_ANTHROPIC_KEY` 和 `CORDIACT_LIVE_GEMINI_KEY`。同仓库 PR 添加 `live-models` 标签时执行，工作流进入默认分支后也可手动触发。产物包含脱敏用量和测试结果。
