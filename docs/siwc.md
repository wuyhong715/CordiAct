# Sign in with ChatGPT 与模型适配

[返回首页](../README.md) / 依据 2026-12-26 查阅的 OpenAI 开源客户端文档

**选用 SiWC 开源客户端的官方直连模式。** CordiAct 自己控制编程循环、上下文、工具和审批。OpenAI 负责账号授权及符合条件的模型推理。通过此流程获准的能力不包含用户的 ChatGPT 历史对话和记忆。上线前仍须按[官方说明](https://developers.openai.com/siwc/token-sharing-open-source)重新核对资格与预览限制。

## 三项独立判断

| 要回答的问题 | 判断依据 | 不满足时 |
| --- | --- | --- |
| 当前是谁 | 已验证的 OIDC 身份与本次签发的客户端注册 | 不更换当前账号，结束本次登录尝试 |
| 用户是否允许使用 ChatGPT 套餐 | 令牌响应实际授予的权限，含 `chatgpt.tokens.use.direct` | 保留有效登录，显示「未授权使用套餐」，停止套餐推理 |
| 这次模型调用能否成功 | 当前账号的模型目录、权限策略、可用额度与流式终态 | 按错误类别提示，不自动改用另一账号或付费 API Key |

首个正式模型插件使用 SiWC 与公共 Responses API。另一个独立插件用用户配置的 API Key 接入兼容 Chat Completions 的服务。两者共用会话、工具和 UI 契约，各自决定认证、费用提示、请求字段与错误处理。**SiWC 令牌始终限定在官方路线，不能跟随自定义 Base URL。**

## 登录流程与账号边界

```mermaid
sequenceDiagram
    actor U as 用户
    participant F as 工作台或终端
    participant A as SiWC 登录插件
    participant B as 系统浏览器
    participant O as OpenAI
    U->>F: 选择 Continue with ChatGPT
    F->>A: 发起独立登录尝试
    A->>A: 绑定本机回调并准备本次校验参数
    A->>B: 打开官方授权页面
    B->>O: 选择账号、工作区并确认授权
    O-->>B: 导向回环回调地址
    B-->>A: 返回本次授权结果
    A->>O: 校验请求关联后交换授权码
    O-->>A: 返回身份与已授予范围
    A->>A: 验证身份并保存独立注册记录
    A-->>F: 仅返回账号摘要与套餐授权状态
    F-->>U: 展示当前账号、费用来源和管理入口
```

图中基线为**浏览器与回调监听器处在同一网络环境**。手机浏览器与 Debian 来宾分离时，须按[宿主回调方案](cordihost.md)处理。

### 注册一次，按账号重新登录

- **运行实例。** 安装首次登录前生成并持久化稳定、匿名的 `ext_agent_host_id`。首版选官方允许的 `urn:uuid:` 加 UUIDv4。终端与图形工作台共享一个运行时身份。启动新会话、重启程序或重复登录均沿用。全新来宾磁盘与另一台电脑各自生成，不使用硬件标识、邮箱、项目路径或镜像内预置的相同值。
- **客户端注册。** 首次选择新账号或新 ChatGPT 工作区时使用动态注册入口 `dynamic_agent_client` 和固定应用名称 `CordiAct`。回调返回的已签发 `client_id` 才用于换码与后续登录。返回用户沿用该注册，不再发送首次注册的名称提示。CordiAct 不要求合作方密钥，也不读取其他工具的登录记录。
- **身份。** 按签发者、验证后的主体标识和已签发客户端 ID 分开管理。相同邮箱可对应不同注册。ChatGPT 工作区与本地项目工作区是两种独立概念。新登录验证完毕前保留原账号。
- **单次尝试。** 先在 `127.0.0.1` 建立限时回调监听，再启动浏览器。授权码模式使用 PKCE S256，每次重新生成 state、nonce 和 verifier。同一次授权与换码使用完全一致的 HTTP 回环 URI，固定路径 `/auth/callback`。仅端口可以在不同尝试间变化。
- **授权范围。** 身份范围为 `openid profile email`，请求套餐访问时包含 `offline_access resource.invoke chatgpt.tokens.use.direct`，资源为 `https://api.openai.com/v1`。拒绝、取消、超时、重复回调、state 不匹配或登记返回的 ID 与预期不一致时不提交新凭据。
- **验证。** 使用成熟 OIDC 库，按官方发布的 JWKS 验证签名，并校验签发者、受众、有效期、nonce 和所选账号。首次注册缺少已签发的客户端 ID 时不换码。回调里出现的权限文本不能替代令牌响应。

具体参数遵循[官方注册与登录流程](https://developers.openai.com/siwc/token-sharing-open-source/sign-in)。以上是开源、本地运行产品的设计。以后若改成付费托管服务，应重新评估适用路径。

## 两端如何呈现

两个客户端共用登录服务。只有发起登录的客户端收到交互提示，其他客户端只能观察账号摘要。取消登录关闭本次回调，旧回调不能覆盖新账号。拒绝套餐使用后，只有用户主动选择重新授权时才重新请求同意。

首次授权套餐使用后解释费用来源，在输入区或模型选择器附近显示「正在使用 ChatGPT 套餐」及「管理用量」。模型选择器标出当前账号。限额错误优先引导到 ChatGPT 用量设置。外部账号切换、撤销和登录凭据变化均使相关待审动作失效。界面依据[官方交互指引](https://developers.openai.com/siwc/ui-ux-guidelines)设计。

## 一次模型请求

| 阶段 | 设计约定 |
| --- | --- |
| 账号与模型 | 用同一授权向 `GET https://api.openai.com/v1/models` 请求目录。保持服务器顺序，只显示 `visibility=list` 的项目，显示名称用 `display_name`，请求用 `slug`。切换账号后重新获取 |
| 发送 | 只向 `POST https://api.openai.com/v1/responses` 发送该路线的推理请求。关闭跨站重定向。使用 HTTP 流，固定 `store=false`、`stream=true`，`input` 为数组 |
| 上下文 | 每次带上必要历史，指令使用 `instructions` 或开发者消息。HTTP 不依赖 `previous_response_id`、云端会话或显式 system 消息项。仅发送此路线允许的字段 |
| 工具 | 将允许的函数按 namespace 分组。文件、命令和本地 MCP 工具由 CordiAct 执行。不请求托管 MCP、托管文件搜索、Code Interpreter 或 `tool_search` |
| 流式解析 | 按事件和输出项标识组装增量。文本可以先显示，函数参数只作候选。只有 `response.completed` 且完整响应校验通过才能交给工具注册表 |
| 多步推理 | 依原始顺序保留本步骤所需的响应项和对应的 `function_call_output`，通过 `call_id` 一一配对。需要续传的加密元数据只在同一路线本次回合暂存，不作 UI 文本、插件事件或普通日志 |
| 结束 | `response.failed`、`response.incomplete`、显式错误、取消或无完成事件的断流各自记录。界面已经显示了部分文本也不能执行未确认完成的工具 |

模型协议以[模型与推理](https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference)、[预览限制](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations)、[函数调用关联](https://developers.openai.com/api/docs/guides/function-calling)和[无状态推理](https://developers.openai.com/api/docs/guides/reasoning)为准。普通 API 的字段不能整包复用到 SiWC。限制最大步骤数、时长和工具次数的逻辑在本地运行时执行。

## 凭据生命周期

凭据插件是唯一负责持久化、刷新与撤销的组件。模型插件使用绑定官方目的地与账号的受控请求服务。前端、扩展、工具进程和通用事件只拿到可显示状态或受限引用。访问、刷新及身份令牌不进入项目、会话 SQLite、命令行、浏览器存储、诊断包或通用配置。

- **保存。** 桌面优先使用可用的系统凭据服务。来宾无可用凭据服务时，默认只在当前运行时保留令牌。用户明确选择记住账号后，才在私有目录中原子写入仅属主可读写的凭据文件。持久化实例标识和非机密注册映射，与持久化令牌分别控制。
- **刷新。** 按实际返回的到期和最早刷新时间调度。同一注册的并发请求只能触发一次刷新。把新访问令牌、轮换后的刷新令牌、作用域和到期信息作为一个版本原子替换。旧结果不能覆盖较新的账号状态。轮换结果不确定时不并发重用旧刷新令牌。
- **退出。** 停止该注册的新请求，作废在途尝试，按官方发现文档提供的撤销端点撤销可续期会话，清除本地令牌。外部撤销无法确认时明确提示。保留注册映射和实例标识，彻底移除账号另行操作。
- **隔离限制。** 同一 Linux 用户启动的任意原生程序可能具有相同文件权限。来宾内 `cordi` 用户可以免密使用 sudo。文件模式、环境变量清理和插件权限均不能取代系统隔离。启用原生命令和外部进程前必须展示这项风险。

账号切换与刷新依据[账号和会话](https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions)及[令牌说明](https://developers.openai.com/siwc/token-sharing-open-source/token-reference)。已开始执行的工具即使被取消也可能产生效果，退出不删除文件或改变既有操作记录。

## 错误与恢复

| 可观察情况 | 两个客户端应给出的结果 |
| --- | --- |
| 用户拒绝登录或套餐访问 | 终止本次尝试或保留仅身份登录。明确提示可主动重试或选择另一费用来源 |
| 凭据被撤销、刷新明确失效 | 停止使用失效令牌，保留原有注册，提示重新授权 |
| 账号不符合条件或工作区策略拒绝 | 展示可操作的限制原因，不重复发起 OAuth |
| 套餐使用受限，包含已开始输出后的限额错误 | 本轮标记失败，暂停该路线，提供管理用量入口，不推测恢复时间 |
| 临时网络、代理或服务不可用 | 保存登录状态。对只读请求作有限退避。推理已发出而结果不明时让用户决定是否重试 |
| 请求字段或路由不支持 | 记录脱敏的请求标识、状态、错误码和参数名，修正适配器后再发起，禁止原样循环 |

错误分类优先使用[官方错误与恢复](https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery)中的结构化错误码。未经真实授权账号验证，不将接口设计记成登录或推理已通过。
