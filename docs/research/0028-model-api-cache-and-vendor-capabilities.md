# 0028 模型 API、稳定缓存与厂商能力对齐

- 日期：2026-11-29
- 基线：`c64bef64806efbf291d2b4e4d7ad289927c79800`
- 状态：实现中

## 目标

同一套 CordiAct 会话请求需要遵循主流模型厂商的真实协议格式，同时保留稳定的 provider-visible 前缀，让缓存能够连续写入并命中。厂商额外能力必须由模型能力元数据显式声明后才能调节。

## 协议边界

- OpenAI Chat Completions 使用 `messages`、嵌套 function tools、`reasoning_effort`、`service_tier`、`tool_choice`、并行工具和 `prompt_cache_key`。
- OpenAI Responses 使用 `input` 项、扁平 function tools、`reasoning`、`text.format`、并行工具和 `prompt_cache_key`。
- DeepSeek Messages 使用 Anthropic 形状，支持 `thinking`、`output_config.effort`、原生思考流和缓存 usage。DeepSeek OpenAI 兼容端点继续走 Chat Completions 形状。
- Anthropic Messages 使用内容块 system、tool use、tool result 和显式 `cache_control` 稳定块。
- Gemini 使用 `systemInstruction`、`contents`、`functionDeclarations`、`generationConfig` 和 `cachedContent`。稳定前缀缓存通过 `cachedContents` 创建并在请求中引用。

## 稳定缓存

`PromptCacheContext` 由会话层生成，包含稳定 session key、前缀摘要、前缀修订、窗口标识、缓存模式、保留策略和 Gemini 缓存资源名。前缀摘要只覆盖 system 消息和工具目录。动态用户消息、工具结果和摘要尾部不参与稳定摘要。

GPT 与 DeepSeek 发送稳定 `prompt_cache_key`。Claude 在稳定 system 内容块添加 `cache_control: {type: ephemeral}`。Gemini 为稳定 system 与工具目录创建 cached content，并把资源名作为 `cachedContent` 发送。缓存创建失败时 `AUTO` 降级为普通请求，`REQUIRE` 失败回合。

`ModelEvent.Completed` 和 `ModelUsage` 记录缓存读取、写入和未命中 token。原始会话消息和压缩投影不会因为缓存失败而改写。

## 能力参数

公共 `GenerationParameters` 增加 stop sequences 与 top-k。`ProviderGenerationOptions` 为 OpenAI、Anthropic、DeepSeek 和 Gemini 提供结构化输出、工具选择、思考预算、思考开关、输出 effort、verbosity、缓存保留和 Gemini schema 等字段。后端对未声明的模型能力保持拒绝或协议安全默认。

## 验收

协议夹具必须验证每个请求体和流式 usage。真实厂商验收在 GitHub Actions 中运行，使用两次相同稳定前缀请求证明写入和命中，并对每家调节至少一项厂商参数。凭据、原文提示和完整请求正文不进入日志或 artifact。
