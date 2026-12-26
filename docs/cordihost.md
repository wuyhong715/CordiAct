# 与 CordiHost 并行开发的接口约定

[返回首页](../README.md) / 对照 [CordiHost 的 b2ae8c4](https://github.com/wuyhong715/CordiHost/tree/b2ae8c457a270c85ff63123c9192c396d1181626) · 2026-12-26

**第一版把 Rust 底座、两个客户端、Node.js 和编译后的 TypeScript Agent 一起交付给 Debian 来宾。** 终端使用现有 PTY，图形工作台使用现有 X11，模型请求经用户开启的 HTTPS 代理发送。宿主无需理解模型、聊天消息或差异，也无需把 Agent 写进启动链。

## 已有能力与限制

| 来自宿主的事实 | 对 CordiAct 的影响 |
| --- | --- |
| [宿主说明](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/README.md)区分 Debian 13 ARM64 与本机 Bionic 终端 | 首发来宾构建使用 `aarch64-unknown-linux-gnu`。本机需要独立 Android 目标与分发方案。禁止跨环境自动续跑 |
| [默认配置](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/app/src/main/java/io/github/cordihost/host/HostState.kt#L3-L9)为 1536 MiB，HTTPS 默认关闭。[镜像](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/guest/build.sh)采用 4 GiB 稀疏盘 | 预编译发包，来宾不需要安装 Rust、pnpm 或 TS 编译器。设置日志、搜索与缓存配额。不能把整块磁盘视为 Agent 可用空间 |
| [来宾会话](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/guest/files/bridge.py#L47-L60)以 `cordi` 用户运行，清空并重建环境变量 | 使用 XDG 目录和用户选择的凭据服务。不要假设从手机侧继承了任何模型密钥 |
| [来宾桥](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/guest/files/bridge.py#L160-L218)管理单个交互式 Bash、尺寸、桌面和网络控制 | Agent 不直接读写 `/dev/hvc0`，不占用 `CH1` 消息类型，不从终端文本识别控制命令 |
| [Android 终端](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/app/src/main/assets/terminal/console.js#L14-L35)会按软键盘和视口变化调整行列数 | TUI 根据实际 PTY 尺寸变化重排，保留输入草稿和正在审阅的版本。旋转屏幕不触发提交或批准 |
| [Xvfb 与 IceWM](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/guest/files/bridge.py#L63-L128)按需启动，分辨率 1024 × 640 | 启动 GUI 前实测 X11 连接。`DISPLAY=:0` 可能已设置而桌面还没启动。没有显示时提供打开显示页的指引，TUI 可继续独立工作 |
| [来宾代理](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/guest/files/network.py)和[手机网络策略](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/app/src/main/java/io/github/cordihost/terminal/GuestNetwork.kt)只支持公网域名 TCP 443 | 尊重 `HTTPS_PROXY` 与 `NO_PROXY`，由客户端校验 TLS。来宾依靠代理处理公网域名，不要求本地公网 DNS。不可假设有局域网访问或手机到来宾的回连 |
| [文件交换](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/guest/files/exchange.py#L9-L19)支持单个不超过 32 MiB 的文件 | 用户可经系统选择器导入离线分卷。来宾内只看到普通文件，不会自动运行、装包或激活插件 |
| [虚拟机 AIDL](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/app/src/main/aidl/io/github/cordihost/avf/IVirtualMachineHost.aidl)只有固定管理操作 | CordiAct 不持有 Shizuku 能力，不请求 Android Shell。来宾命令始终属于来宾执行环境 |

**来宾的信任边界。** [虚拟机磁盘](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/app/src/main/java/io/github/cordihost/avf/GuestStore.kt#L11-L23)位于 Android 调试身份可访问的目录。当前 X11 会话也没有为每个程序提供独立的输入隔离。用户只有在信任该设备、来宾和已运行程序时才应在其中登录。来宾默认不持久化模型令牌，保存本地会话前说明项目内容可能留在磁盘上。删除宿主应用不能视为退出模型账号或清空虚拟机。

## 安装与升级

来宾[镜像包清单](https://github.com/wuyhong715/CordiHost/blob/b2ae8c457a270c85ff63123c9192c396d1181626/guest/build.sh#L13-L22)包含 curl、Git、Python 和 X11 工具，未显式安装 Node.js。发行时提供独立 Linux 目录，内含对应架构的 Rust 底座、客户端、Node 可执行文件、预构建 Agent、官方插件、锁定清单、许可与校验信息。无需在来宾编译或启动时下载依赖。首版不向宿主 APK 增加 Node。

**单文件限制会影响离线安装。** 2026-12-26 核对 [Node.js v26.15.1 的 Linux ARM64 官方发行物](https://nodejs.org/dist/v26.15.1/)并比对[官方 SHA-256 清单](https://nodejs.org/dist/v26.15.1/SHASUMS256.txt)。原始 tar.xz 为 33,549,536 字节，距宿主 33,554,432 字节上限只余 4,896 字节。归档内 `bin/node` 为 153,812,800 字节。这是上游文件大小，CordiAct 成品体积、内存占用与可运行性仍需实测。

| 条件 | 首选交付方式 | 必须验证 |
| --- | --- | --- |
| 用户允许 Debian 联网 | 用户主动在来宾内通过现有 HTTPS 代理下载匹配架构的发行物与校验清单 | 下载站点与重定向可达，证书、内容摘要、版本、可用空间和架构匹配。下载后先检查再运行 |
| 离线或代理无法访问下载站点 | 发行时同时提供分卷和清单，每卷以 30 MiB 为目标。用户通过文件交换导入 `~/Share`，在来宾内按清单顺序校验并合并 | 分卷缺失、重复、顺序错误或被替换时停止。重组后验证完整归档。旧镜像缺少文件接口时明确提示 |
| 仅升级社区插件 | 通过底座获取固定版本的 npm 格式包，或手动导入已打包的离线归档 | 不执行安装脚本。区分下载、安装、启用与授权。用户不用为更换循环重新下载整套桌面 |

安装和升级先估算下载、解包、旧版本与备份的峰值空间，再在用户目录准备候选版本。校验清单须来自可信发布渠道。完成运行时与协议自检后切换，失败保留原安装。除磁盘占用外，单独记录 Rust、Node、X11、浏览器和命令进程的内存。切换客户端时不能出现第二个 Agent 实例或重复加载同一插件树。

## 启动诊断

分开报告运行平台、可写工作区、状态目录、Node 架构与版本、Agent 握手、插件组合、终端、图形连接、浏览器、HTTPS 代理、模型授权与实际请求。代理环境变量即使在关闭联网时也会存在，所以「已配置」和「可连接」要分别显示。默认诊断不发起外部推理。

| 观察到的状态 | 给用户的下一步 |
| --- | --- |
| 实际是本机兼容终端 | 说明 Linux 发行包不适用，保留原来宾任务，等待进入正确环境 |
| JS 运行时缺失或与底座版本不兼容 | 保留查看历史、管理安装与取消命令入口，提示修复对应版本。禁止从项目目录选取同名程序 |
| 代理未启用 | 可以查看本地会话、计划、变更和记录。提示在宿主设置中允许 HTTPS，按宿主要求重启会话 |
| 能访问公网，缺少可用浏览器回调 | 说明可选的登录路径，保留用户自行配置密钥的入口 |
| 模型流中途停止 | 区分链路断开与模型返回的错误，记录未完成尝试，禁止将残缺参数交给工具 |
| 运行进程结束或来宾磁盘变化 | 检查本地会话记录与工作区身份。需要时要求重新绑定，旧批准和账号不会迁移到另一环境 |

手机网络代理最多处理 8 条连接，转发分片带有独立流控，空闲读写超时约 120 秒。首版每个活动会话一次只保留一个推理流，限制并发连接并按流内活动判断超时。需要测试「模型长时间没有正文」与「持续收到协议事件」两种情况。客户端不能靠延长自己的总超时改变宿主的空闲限制。

## SiWC 回调是最早需要联合验证的部分

[OpenAI 的自托管 VM 说明](https://developers.openai.com/siwc/token-sharing-open-source/self-hosted-vms)指出，回调到达运行浏览器的机器。手机浏览器的 `127.0.0.1` 属于 Android，来宾监听器位于 Debian。现有向外的 HTTPS CONNECT 代理不能把前者送到后者。

| 使用场景 | 首选方法 | 目前的限制 |
| --- | --- | --- |
| 普通 Linux | CordiAct 先监听本机回环，再打开系统浏览器完成官方授权 | 需要可用的浏览器与 HTTPS。无头环境单独处理 |
| 当前 Debian 来宾 | 用户在来宾内安装或选择可信浏览器，在同一来宾完成授权，回调直达 CordiAct | 镜像包清单没有预装通用浏览器。须验证浏览器代理、回环绕过、内存、登录页兼容性及输入 |
| 未来的 Android 系统浏览器 | 经用户确认，由宿主提供一次性浏览器回调通道 | 属于新增协作提案。当前宿主没有该能力，需要单独设计、审核和实测 |
| 无头 Linux 虚拟机 | 在符合官方条件时使用官方自托管 VM 流程 | 要求同一用户和注册、受保护的传输与独立实例身份。当前宿主没有内置此传输，不能要求用户往终端里粘贴令牌 |

### 提议给宿主的最小能力

建议由宿主提供通用的「在系统浏览器打开受信任的授权页面，接收一次本机回调」能力。这个接口是提案，独立于 SiWC 模型协议和虚拟机管理 AIDL。

```mermaid
sequenceDiagram
    participant A as Debian 内的 Rust 登录服务
    participant H as CordiHost 普通应用进程
    participant B as Android 系统浏览器
    participant O as OpenAI
    A->>H: 经已认证通道申请一次临时回调
    H->>H: 用户确认并绑定 Android 的回环地址
    H-->>A: 返回一次性请求标识、回调 URI 和期限
    A->>H: 发送与本次请求绑定的授权地址
    H->>B: 核对目标和回调后交给系统浏览器
    B->>O: 用户登录并授权
    O-->>B: 重定向至 Android 回环地址
    B->>H: 提交该次回调
    H-->>A: 只返回该次授权结果并关闭监听
    A->>O: 在来宾内交换授权码、验证身份并请求模型
```

- 必须先具备与来宾实例绑定、验证对端且保护机密性的专用通道。登录尝试只属于一个前台请求。普通控制台输出、终端历史、剪贴板、诊断日志和桌面图像都不承担回调传输。
- Android 端仅绑定本机回环的临时端口。显示发起程序、环境和浏览器目标站点。严格核对授权站点、路径、回调 URI 和请求关联，限定字段与大小。取消、过期、应用退出或实例变化即关闭监听。不能让来宾借此转发任意网络流量。
- 登录插件持有 PKCE verifier 和 nonce，在来宾内验证 state、换码、验证身份与刷新凭据。跨宿主打开的授权地址省略可选的身份令牌提示。宿主不持有模型密钥或刷新令牌，不向外提供通用 RPC 监听。
- 该路径依赖用户对宿主与来宾的信任，须单独验证回调方式与官方要求相容。没有这些条件时关闭该选项。登录可用性由完整授权加真实推理验收，不能凭浏览器成功打开判定。

## 交付与合作清单

| 优先级 | CordiAct 负责 | 需要 CordiHost 侧确认 |
| --- | --- | --- |
| 首发基础 | 提供 Linux ARM64 完整发行物与离线分卷、桌面和终端入口、依赖清单与校验值 | 保持现有 PTY、X11 与可选代理可用。无需增加聊天界面或专用命令 |
| 首发联调 | 在相同来宾上验证图形与终端接管、代理长流、数据恢复、同来宾浏览器登录 | 提供可重现的来宾版本。确认图形文本输入与内存条件 |
| 低成本手机登录 | 实现独立浏览器适配插件，保管授权和模型凭据 | 拟议的一次性回调能力与安全通道，双方另行确认 |
| 后续扩展 | ACP 编辑器入口、远程 MCP、可选 Bionic 发行物 | 如有需求另评估结构化管道、受用户控制的设备工具及 Android 组件分发 |

宿主与 Agent 版本独立。升级只替换经过验证的发行文件，保留用户配置和工作区。需要迁移会话库时先备份。降级遇到未知数据版本时只读提示，禁止覆盖。移除 Agent 后，宿主仍应能开机、启动终端与桌面、运行其他程序。
