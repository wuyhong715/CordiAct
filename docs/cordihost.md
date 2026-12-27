# 与 CordiHost 并行开发的接口约定

[返回首页](../README.md) · [当前发行说明](alpha.md) · [CordiHost 公开接口](https://github.com/wuyhong715/CordiHost/tree/82559008aab79d7808d1ab4bc0ef7d8249c8ec5c)

## 当前配套方式

CordiAct 运行在 Debian 来宾。安装包提供 Rust 底座、终端、X11 工作台、Node.js 与预构建 Agent。普通 Linux 电脑不需要 CordiHost。Android Bionic 终端无法直接运行该 glibc 包。

[新版宿主](https://github.com/wuyhong715/CordiHost/blob/82559008aab79d7808d1ab4bc0ef7d8249c8ec5c/README.md)提供公网、仅 HTTPS 或离线三种模式。新版来宾支持流式传输大文件，能够直接导入整个 Actions ZIP。在 `~/Share` 中用 `python3 -m zipfile -e 安装包.zip CordiAct` 解开，进入 `CordiAct` 目录后按[安装指南](../README.md#安装与运行)操作。保留旧来宾的用户仍可在手机上解压，逐个传入小于 32 MiB 的分卷和清单。增大旧虚拟盘不会升级盘内程序。

### 终端和桌面

先在 Debian 终端中运行 `cordiact doctor`。点宿主右上角的显示器图标启动桌面，回到终端后再次诊断。看到「已连接 X11」即可在同一项目运行 `cordiact-gui -C .`。当前宿主的桌面输入栏支持英文，终端支持 UTF-8。需要中文输入时，可以从终端发起任务，再到图形工作台接管和审批。桌面关闭不会改变文件访问授权。

宿主终端和桌面里的 XTerm 是两个独立的 shell。新开的终端找不到命令时，再运行 `export PATH="$HOME/.local/bin:$PATH"`，也可以用 `~/.local/bin/cordiact` 或 `~/.local/bin/cordiact-gui`。安装器不会改写 shell 配置。工作台在小屏上把窗口位置交给窗口管理器，并请求最大化，给标题栏和任务栏留出空间。

### 手机工具

1. 在宿主中按需选择手机目录。建议先只读。打开「本次会话访问」后，同一来宾会话内的其他程序也可能调用这些工具。请只在可信环境中操作。
2. 在 CordiAct 中输入 `/code`，核对本机程序后提交 `/cordihost --trust`。它等价于 `/mcp --trust ["/usr/local/bin/cordi","mcp"]`。工作台的「插件管理 → MCP 服务 → 连接 CordiHost」将命令填入输入框，需自行提交。连接前不会启动宿主工具。
3. `/phone` 从本轮目录列出可用工具。`/phone status` 检查宿主，`/phone dirs` 查看已授权的目录，`/phone ls {"remote":"d1"}` 列出一页。下一页的 `after` 使用前一页返回的 `next`。
4. `/phone pull {"remote":"d1/project","local":"work"}` 将项目复制到 `~/Share/work`，请用 `/open /home/cordi/Share/work` 打开这个副本。操作只影响选定的副本。把结果导回可写手机目录需要再次连接并批准 `/phone push {"local":"work","remote":"d2/result"}`。目的地必须是新路径。中断后先核对已完成的文件。
5. 执行模式可把已连接的 MCP 工具交给模型。每次调用都展示程序、真实工具名和参数，人工批准后执行。打开、分享和浏览器预览另需手机前台确认。命令、MCP 服务和外部插件具有本机程序的信任要求。禁止把令牌和授权链接粘贴到聊天、工具命令或分享文本中。
6. `/plan` 或 `/mcp-stop` 关闭当前会话的 MCP 服务。切换会话不会给新会话自动授权。收回整台来宾的手机访问时，还要关闭宿主的「本次会话访问」。

[TypeScript 插件](../packages/agent/src/phone.ts)复用公开 MCP 能力。[Rust 客户端](../crates/host/src/mcp.rs)仅在指定的来宾程序、参数和服务器信息都匹配时保留 `android_*` 名称。其他本地 MCP 服务使用隔离的别名。CordiAct 不直接访问 Android 管理接口、虚拟机控制台或宿主私有套接字。

### 来宾实测

下面两张图记录了旧版工作台与终端的同一次离线修复。[当前工作台](images/workbench.png)和[当前终端](images/terminal-home.png)使用新的浅色主题。点开可核对工作区、文件基础版本和待审差异。工作台接管后，Agent 进程、回合标识和操作编号保持不变。批准修改并复验后，新增的空行回归测试和原有用例都通过。

| 来宾 XTerm 等待审批 | 来宾 IceWM 工作台接管 |
| --- | --- |
| [![终端中的 parser.py 差异](images/guest-terminal.jpg)](images/guest-terminal.jpg) | [![工作台中的相同差异](images/guest-approval.jpg)](images/guest-approval.jpg) |

使用 QEMU、768 MiB 内存、断网快照和 [CordiHost 8255900 的内核与 Debian 13 根盘](https://github.com/wuyhong715/CordiHost/actions/runs/51988173642/job/160740000433)。[CordiAct 9a295c1](https://github.com/wuyhong715/CordiAct/actions/runs/51991023776) 的 ARM64 包通过 `share-v2` 导入，工作台从安装目录加载三个 XKB 库。图中窗口已手动最大化。编程循环为随包的 `test-first` 离线示例。另用真实来宾的 `cordi mcp` 发送一次经过审批的 `/phone status`，Android 端由本地测试程序应答。

### 验证边界

[ARM64 工作流](../.github/workflows/verify.yml)在原生 ARM64 Linux 运行器构建发行物。额外的 Debian 13 容器以 `cordi` 用户在 1536 MiB 内存限制和断网状态下安装并执行。[测试镜像](../tests/guest.Dockerfile)保留 X11、字体与自动化工具。Debian 13 的 `xdotool` 依赖 `libxkbcommon0`，这份库仅对自动化工具可见。工作台的系统搜索路径中没有 `libxkbcommon.so.0`、`libxkbcommon-x11.so.0` 与 `libxcb-xkb.so.1`。测试核对实际工作台进程从安装目录加载了这三个库，并用缺库的临时副本检查诊断提示。测试使用固定提交的[上游命令行程序](https://github.com/wuyhong715/CordiHost/blob/82559008aab79d7808d1ab4bc0ef7d8249c8ec5c/guest/cli/cordi.c)，通过本地套接字与[模拟 Android 端](../tests/guest_bridge.py)通信。上游客户端不打入 CordiAct 安装包。容器结果不能证明 Android 权限、真实 AVF、手机输入或 SiWC 浏览器回调已经通过。

新版的手动回环映射用于网页预览，手机上其他应用也可能连接。CordiAct 不会把它自动用作登录通道，也不会用手机分享工具转发 OAuth 链接。当前默认登录仍需要能到达底座回环地址的浏览器。

## 旧来宾设计基线

以下记录对应 [b2ae8c4](https://github.com/wuyhong715/CordiHost/tree/b2ae8c457a270c85ff63123c9192c396d1181626)。保留这些条件用于旧磁盘兼容测试。网络、单文件上限和磁盘大小以所用来宾的实际版本为准。

### 原有能力与限制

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

旧版手机网络代理最多处理 8 条连接，转发分片带有独立流控，空闲读写超时约 120 秒。普通回合一次只保留一个推理流。[团队执行](memory-and-teams.md#执行边界)期间最多有两名队友同时推理，另有一个可选的后台记忆生成进程。模型长时间没有正文和持续收到协议事件时，按流内活动判断超时。客户端不能靠延长自己的总超时改变宿主的空闲限制。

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
