# 技术栈与取舍

[返回首页](../README.md) / 设计基线 0.1 · 2026-12-26

首发有两种真实运行环境。普通 Linux 电脑能直接启动终端或图形工作台。CordiHost 的 Debian ARM64 来宾只有按需启动的 X11 桌面和用户允许的 HTTPS 代理。选型首先要回答三件事。

1. 只开终端时，是否必须载入浏览器、图形栈或另一套语言运行时？
2. 从一个入口接管另一个入口的任务时，是否可能产生第二次执行或第二次扣费？
3. 换掉模型、编程循环或存储实现时，需要改动几个客户端？

## 首发选择

下面的版本范围用于设计评估。在开始实现后再锁定工具链补丁版本、实际依赖版本与 Cargo.lock。库功能可用和产品通过验收是两项不同结论。

| 层次 | 选择 | 具体用途和成本 |
| --- | --- | --- |
| 工程与平台 | Rust stable、Edition 2024、Cargo workspace | 统一构建运行时、终端和 GUI。先交付 [Linux ARM64 GNU](https://doc.rust-lang.org/rustc/platform-support/aarch64-unknown-linux-gnu.html) 与 Linux x86_64 GNU，构建环境与 Debian 13 的 glibc 基线对齐 |
| 异步执行 | Tokio 1、tokio-util、有界消息队列 | 每个会话按序处理命令。模型流、工具输出和客户端连接异步运行。阻塞文件操作、SQL 和高成本差异计算离开交互事件循环。[取消与关闭](https://tokio.rs/tokio/topics/shutdown)贯穿任务树 |
| 依赖与扩展 | 自研轻量插件容器、Rust trait、Serde、TOML、SemVer | 插件按服务版本与作用域装配。配置和扩展包清单用 TOML，跨进程消息用 JSON。用 JSON Schema 描述工具输入与声明式界面数据 |
| 本地通信 | [Tokio UnixStream](https://docs.rs/tokio/latest/tokio/net/struct.UnixStream.html)、JSON-RPC 2.0、按行分帧 | 同机两端共享实例，检查对端 UID。普通客户端不开放 TCP 端口。需要协议兼容、快照与背压处理 |
| 终端 | clap 4、Ratatui、Crossterm、unicode-width、unicode-segmentation | 命令解析、[内嵌视口](https://docs.rs/ratatui/latest/ratatui/enum.Viewport.html)、[粘贴与尺寸事件](https://docs.rs/crossterm/latest/crossterm/event/enum.Event.html)、字符宽度与字素边界。保留可降级的纯文本输出 |
| 图形工作台 | Iced 0.14、X11、tiny-skia、复杂文字排版 | 来宾发行组合显式选择 [X11 与软件渲染功能](https://docs.rs/crate/iced/0.14.0/features)，不要求 GPU。自建长列表、差异审阅和触控交互，需要实测字形、输入法和内存 |
| 模型传输 | reqwest 0.13、rustls、SSE 解析与 Serde JSON | 显式启用 [TLS、系统代理、表单、JSON、流式读取](https://docs.rs/crate/reqwest/0.13.5/features)。使用[环境代理](https://docs.rs/reqwest/latest/reqwest/)，独立设置连接、空闲与整体超时 |
| 登录与凭据 | openidconnect、OAuth 2.0 授权码与 PKCE、UUID、系统凭据服务 | [OIDC 库](https://docs.rs/openidconnect/latest/openidconnect/)负责标准验证。SiWC 插件处理动态注册及实际授权范围。通过异步 HTTP 适配器复用代理和证书策略 |
| 会话存储 | SQLite、[rusqlite bundled](https://github.com/rusqlite/rusqlite)、专用数据库线程 | 固定 SQLite 构建来源，减少终端安装依赖。引入 C 组件构建与更新责任，必须跟随安全修复维护 |
| 文件与检索 | [rustix](https://docs.rs/rustix/latest/rustix/fs/fn.openat2.html)、[ignore](https://docs.rs/ignore/latest/ignore/)、regex、[similar](https://docs.rs/similar/latest/similar/)、SHA-256 | 根目录句柄限制路径、按项目规则过滤、生成可复核的统一差异和内容版本。忽略规则只影响检索，不代表安全隔离 |
| Git | [gix 的受限打开选项](https://docs.rs/gix/latest/gix/open/struct.Options.html)与内置文件比较 | 首版只读取核准范围内的引用、索引和对象，工作区文件仍走统一文件服务。遇到外部 Git 目录、过滤器或不支持的仓库布局时，说明限制并退回文件审查。需要系统 Git 的操作经命令审批 |
| 进程 | [tokio::process](https://docs.rs/tokio/latest/tokio/process/struct.Command.html)、Unix 进程组 | 受控运行命令，异步排空 stdout 和 stderr，管理超时、取消与退出。独立交互 PTY 由宿主负责 |
| 外部工具 | [rmcp](https://github.com/modelcontextprotocol/rust-sdk) 和 [MCP stdio](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports) | 优先本地工具发现与调用，按协商版本声明能力。远程 Streamable HTTP 在单独授权、超时和代理验证后再开放 |
| 诊断与测试 | tracing、thiserror、临时工作区、可控时钟、离线模型替身 | 结构化错误便于两端采取一致的恢复动作。日志仅记录白名单字段，不收集提示词、密钥、回调或完整命令输出 |

### 三条协议各自解决什么

| 连接双方 | 使用什么 | 为什么分开 |
| --- | --- | --- |
| 自有 GUI / TUI 与运行时 | 本地 Unix 域套接字上的版本化协议 | 双端同时订阅、接管、插件式视图和持久游标都是产品必需能力 |
| 编辑器与 Agent | 可选 [ACP v1 标准输入输出](https://agentclientprotocol.com/protocol/v1/transports)，优先采用 [Rust SDK](https://docs.rs/agent-client-protocol/latest/agent_client_protocol/) | 支持第三方编辑器已有的会话、工具更新、[审批](https://agentclientprotocol.com/protocol/v1/tool-calls)和[取消](https://agentclientprotocol.com/protocol/v1/prompt-turn)语义 |
| Agent 与工具服务 | MCP | 外部程序提供工具。用户会话控制权和登录权限仍由 CordiAct 掌握 |

## 影响后续维护的五项选择

### 1. 共享本地运行时

两个客户端各自嵌入一套引擎，单独启动更简单，但同时打开时必须额外协调模型计费、凭据轮换、执行锁和迟到的审批。共享运行时把这些状态集中在一个写入者中。代价是需要进程发现、断线恢复与版本协商。

如果后续平台禁止驻留子进程，可增加单客户端的进程内组合。它仍须复用同一套插件和运行规则，并明确声明不支持实时跨端接管。

### 2. 图形端先用原生 Rust 软件渲染

| 候选 | 对目前来宾的适配 | 何时重新选择 |
| --- | --- | --- |
| **Iced + tiny-skia** | 直接使用 [CPU 渲染后端](https://github.com/iced-rs/iced)，与 TUI 共享 Rust 数据类型，桌面不需要内置浏览器 | 若目标机中文输入、可访问性或大差异浏览未通过验收，启动替代方案对照 |
| GTK 4 + gtk-rs | 具备原生 Linux 控件与文本能力，需引入 GTK 运行库并维护系统包适配 | Iced 输入法或辅助功能测试长期不达标时优先对照 |
| Tauri + Web 前端 | Web 组件库丰富，但 Linux 端需 [WebKitGTK 等依赖](https://v2.tauri.app/start/prerequisites/)，增加镜像与前端构建成本 | 当复杂编辑器和 Web 扩展成为核心需求，且镜像、内存与加载时间实测合格时再选 |
| 本地 Web 服务 | 适合浏览器和跨设备访问。当前来宾未预装通用浏览器，手机又缺少入站转发 | 宿主提供受控的端口转发与浏览器会话后，作为新增客户端评估 |

图形和终端单独交付可执行文件，完整发行包包含两端与运行时。纯终端安装无需拉入窗口依赖。GUI 入口自动找到或启动匹配的运行时，不需要用户先手动打开终端。

### 3. 插件优先按能力组合

首版内置插件使用显式的静态注册表，用户可在运行时选择已编入的服务。可独立安装的声明式包负责组合动作、技能与界面。社区工具可以走现有 MCP 生态。[Rust 原生 ABI 没有稳定性承诺](https://doc.rust-lang.org/reference/items/external-blocks.html)，因此不把任意 Rust 动态库当作开放插件格式。

需要在外部扩展内执行纯计算时引入 wasmi。限定单模块的[线性内存、实例与表数量](https://docs.rs/wasmi/latest/wasmi/struct.StoreLimitsBuilder.html)，配合[指令预算](https://docs.rs/wasmi/latest/wasmi/struct.Config.html)、超时与输入输出大小上限。若插件需要持续高吞吐或标准组件接口，再据同一组插件比较 Wasmtime 的运行速度、冷启动和发行包体积。

### 4. 持久化先选 SQLite 回滚日志

一个运行时持有数据库写入权，客户端经协议读快照，首版使用回滚日志和 `synchronous=FULL`。只在状态变化和关键动作边界提交事务，避免逐字写盘。需要会话列表、按序号补发、唯一约束与操作查询，所以把 JSON Lines 用于交换和导出。

采用 [SQLite 原子提交](https://www.sqlite.org/atomiccommit.html)后仍要单独登记命令和文件的执行意图。若测得并发读显著拖慢写入，再评估 [WAL](https://www.sqlite.org/wal.html) 和检查点策略，增加数据库备份、恢复与磁盘占用测试。

### 5. 平台按可验证能力发布

- **首发**覆盖 Debian 13 ARM64 来宾与普通 Linux x86_64。验证同一源码、同一工作流、不同发行包。证书根、系统浏览器和 X11 依赖要随发行物列出。
- **后续 Android 本机**使用 [Rust Android 目标与 NDK](https://doc.rust-lang.org/rustc/platform-support/android.html)。[可写应用目录的执行限制](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission)和[平台证书验证器对 Android 初始化的要求](https://docs.rs/rustls-platform-verifier/latest/rustls_platform_verifier/)需要单独验证。先核实可信分发、应用身份、证书和子进程，再开放终端入口。Linux GUI 的 X11 能力不能直接推定存在。
- **暂缓**云端托管、多机调度、常驻后台任务、通用原生扩展市场和完整 IDE。优先验证一次真实的编程、授权、撤销和恢复流程，再决定是否引入这些成本。
