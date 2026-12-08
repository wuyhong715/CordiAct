# CordiAct 开发环境与验证入口

先按改动面选择入口：业务逻辑、模型协议、MCP、编排用纯 JVM；Compose、SQLite Android 适配、AIDL、JNI 和 APK 用 Android CI 验证，设备行为再单独取证。纯 JVM 通过不代表 Android 层通过。**Debug、Release 和 Beta APK 只由 GitHub Actions 打包，不在本地打包。**

Linux 用户态工具链的功能审查、版本基线、分层门禁和内置 Linux 工作区的实施顺序见[功能实现审查与 Linux 用户态工具链基线](research/0013-cordiact-linux-userspace-toolchain-audit-20261207.md)。

统一入口为 `tools/cordiact-linux`。`check` 检查 Linux、Git、Node、JDK、Gradle 和可选 Android SDK，`bootstrap` 安装锁定的 Node 依赖，`all` 依次执行治理、JVM 和 Node 验证。Node 主版本与主 CI 共用 [`.node-version`](../.node-version)。APK 由下文的 Android CI 工作流产出。

## 纯 JVM：Linux ARM64 与常规开发机

需要 JDK 21 启动 Gradle，JDK 17 用于 JVM 模块的 toolchain。推荐用 [Gradle Wrapper](../gradle/wrapper/gradle-wrapper.properties)，版本与分发包 SHA-256 已固定。以下操作从 CordiAct 仓库根执行，JDK 的环境变量只在当前 shell 生效：

```sh
export JAVA_HOME=/path/to/jdk-21
export JAVA17_HOME=/path/to/jdk-17
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew -p verification/jvm \
  -Porg.gradle.java.installations.fromEnv=JAVA_HOME,JAVA17_HOME javaToolchains
./gradlew -p verification/jvm \
  -Porg.gradle.java.installations.fromEnv=JAVA_HOME,JAVA17_HOME test
```

[独立 JVM 设置](../verification/jvm/settings.gradle.kts) 直接引用生产模块和它们自己的测试，不复制源文件，不加载 Android Gradle Plugin。首次在空缓存下需要联网获取 Gradle/Kotlin 插件与 Maven 依赖；缓存齐备后可加 `--offline`。只跑一类时把 `test` 换为 `:core:test`、`:mcp-client:test` 等；还可用 `--tests 'com.cordiact.core.tool.*'` 聚焦 core 用例。这里不需要 Android SDK 或 QuickJS 子模块。

Linux 内置工作区的纯 JVM 契约位于 `core`，包括 PRoot/AVF 后端种类、签名 rootfs manifest、profile 上限、argv/cwd 校验和工作区/作业状态机。基础测试位于 `com.cordiact.core.linux.LinuxRuntimeContractsTest`，规范见 [Linux 内置工作区运行时](architecture/linux-workspace-runtime.md)，夹具约定见 [Linux 工作区测试契约](testing/linux-workspace-runtime.md)。该测试通过不能把 PRoot 或 AVF 运行时宣称为可用：

```sh
./gradlew -p verification/jvm --no-parallel --max-workers=1 :core:test \
  --tests 'com.cordiact.core.linux.*'
```

**本工作区的现成环境。** 在 CordiAct 的父工作区运行以下命令。脚本仅为本地工作区提供 PATH、JDK、Gradle 缓存和 SDK 路径；不会改全局环境，也不需要配置 GitHub、模型或其他凭据。

```sh
sh .cordiact-dev/gradle.sh jvm -q javaToolchains
sh .cordiact-dev/gradle.sh jvm test --console=plain
sh .cordiact-dev/gradle.sh jvm test --offline --console=plain
```

本地 ARM64 基线 `71e26bc09aed`：Temurin 17.0.21.1／21.0.13.1、Gradle 9.8.2；六个模块实际执行 979 项测试，0 失败、0 跳过。`deepseek-harness` 适配模块编译成功，没有测试源。离线复跑成功，使用了已缓存的任务结果。要强制重新执行选定测试，可给相应的 `test` 任务加 `--rerun`。XML 和 HTML 报告在各模块的 `build/test-results/test/` 和 `build/reports/tests/test/` 下。

## Android：由 GitHub Actions 验证和打包

以 [App 构建配置](../app/build.gradle.kts#L11-L42) 和 [Android 主工作流](../.github/workflows/android.yml#L35-L76) 为准：Actions 初始化固定的 QuickJS-NG 子模块，配置 Java 17/21、Android SDK Platform 36、Build Tools 36.0.0、Platform Tools、NDK 27.2.12479018、CMake 3.22.1，执行单测并打包。工作流上传测试报告和 Debug APK，构建 Release 检查调试探针，并在 API 29/35 模拟器上运行设备测试。需要真机验收时，取 CI 产生的 APK 与配套测试产物。签名 Beta 走[独立 Actions 工作流](../.github/workflows/beta.yml)，见 [Beta 放行清单](beta-readiness.md)。

官方 Linux Build Tools 36.0.0 中的 AAPT2 和 AIDL 适用于 x86_64。ARM64 开发机可使用独立 JVM 入口，Android 完整构建由 CI 执行。GitHub 的 `CI` 文件检查、Android 主工作流和真机各自提供对应环境的证据。

Android Actions 在 x86_64 和 arm64 原生 Linux runner 构建并测试离线 Debian 开发镜像。Android 构建任务使用固定 NDK、Python 3.11、GNU make、GNU awk 和 OpenSSL 生成签名交付包。验收 APK、镜像和对应原生源码通过同一次 Actions 的产物获取。构建输入的布局见 [Linux 运行时](architecture/linux-workspace-runtime.md#签名-rootfs-安装)。

## 日常流程

1. 先定范围：会话/工具改动本地跑对应 JVM 模块；Android 适配由主 CI 跑 App 单测和打包；真机验收使用 Actions 产物并单独取证。
2. 不新增与主入口平行的 stub 构建作为通过证据。独立 JVM 项目的 Kotlin 插件版本需与[根项目](../build.gradle.kts)保持一致；新增生产 JVM 模块需更新[独立 JVM 设置](../verification/jvm/settings.gradle.kts)。
3. 项目指令、补丁、Linux 工作区和远端适配等未来改动按[长期路线图](roadmap.md)、[开发能力验收场景](testing/development-capability-benchmark.md)与[Linux 工作区测试契约](testing/linux-workspace-runtime.md)补确定性测试，再做外部端点或真机验证。不要提交本机 SDK、缓存、密钥或 APK。

## PR 自动审查与 Actions 凭据

在 GitHub 的 Settings → Environments 中建立以下环境，将部署分支限制为 `main`。迁移时先在目标环境配置并验证，再移除同名仓库级或组织级 Secret 在本仓库的授权。

| Environment | Secret 与触发方式 |
| --- | --- |
| `pr-review` | 配置专供审查使用的 Secret `CORDIACT_REVIEW_API_KEY` 和变量 `CORDIACT_REVIEW_BASE_URL`。CordiAct 使用 `https://cpa.cordiact.dev/jiang/v1`。端点须为以 `/v1` 结尾的 HTTPS URL，直接支持 OpenAI Responses API 和结构化输出。工作流在完整路径后追加 `/responses`。可选变量 `CORDIACT_REVIEW_MODEL`，默认 `gpt-5-mini`。 |
| `live-models` | 迁移 `CORDIACT_LIVE_OPENAI_KEY`、`CORDIACT_LIVE_DEEPSEEK_KEY`、`CORDIACT_LIVE_ANTHROPIC_KEY`、`CORDIACT_LIVE_GEMINI_KEY`。在 `main` 手动运行 Model interoperability 并勾选 `run_live`。四个模型名变量仍可自定义。 |
| `release-signing` | 迁移 `CORDIACT_BETA_KEYSTORE_BASE64`、`CORDIACT_BETA_STORE_PASSWORD`、`CORDIACT_BETA_KEY_ALIAS`、`CORDIACT_BETA_KEY_PASSWORD` 和长期可信的 `CORDIACT_LINUX_PUBLISHER_KEY_PEM`。签名与分发见 [Beta 放行清单](beta-readiness.md)。 |

[Agent PR review](../.github/workflows/agent-pr-review.yml) 自动审查目标为 `main` 的同仓非草稿 PR。Fork PR 可由维护者从 `main` 手动运行，填写 PR 编号和完整 head SHA。手动运行默认启用 `dry_run`，会调用模型并在 Actions 摘要记录覆盖文件数和发现数量。试跑与会发布的评审分别排队。取消勾选可在当前提交下发布最多五条行内发现。结果供人工审查参考。

审查代码来自 `main`，将筛查后的有界文本差异发往配置好的 Responses 端点。输入上限为约 80 KB，优先覆盖工作流、工具权限、存储、插件和宿主相关文件。疑似凭据会阻止发送，二进制及不完整或超出预算的补丁会计入未覆盖范围。分析任务的 GitHub 令牌仅供读取，模型 Key 仅进入模型调用步骤。发布任务使用独立的 GitHub 写权限，并再次核对提交和行号。配置缺失、未覆盖全部差异与模型错误均可在 Actions 摘要查看。

无需模型 Key 即可运行审查边界的夹具测试。

```sh
python3 -B .github/scripts/test_agent_pr_review.py
```

## 工作区生成设置

`.cordiact/models.toml` 的 `[generation]` 可为工作区设定生成参数。每轮开始读取一次，覆盖前台对话、唤醒回合和委派回合。有效设置在整轮工具调用和重试中固定，显式回合参数优先。工作区输出上限受模型上下文预算约束。文件校验失败时沿用模型默认值，工作区默认设置页会标出配置错误。

```toml
[generation]
temperature = 0.2
topP = 0.9
maxOutputTokens = 4096
```

这组参数继承现有模型能力判断。审核、上下文压缩和记忆提取使用各自的请求设置。

`.cordiact/agent.toml` 的 `[toolLoop]` 可配置会话及子 Agent 共用工具循环的请求次数、工具调用次数、工具结果保留字数和折叠阈值。无效文件使用默认预算，工具结果保留字数受宿主上限约束。`foldToolResultsAfter = 0` 关闭折叠。达到次数限制后，仍可额外请求一次无工具的最终回复。

```toml
[toolLoop]
maxRounds = 8
maxToolCalls = 24
maxResultChars = 4000
foldToolResultsAfter = 6
```

MCP 工具默认按需加载。工作区可通过 `.cordiact/agent.toml` 对其他工具启用同一行为。含延迟工具的回合会向模型提供 `tool_search`。它按名称、描述、参数和关键词匹配，符合上下文预算的工具定义在下一次模型请求中加入。搜索只查看该回合允许的工具，执行继续经过插件状态、工作区可见性和审批检查。加载状态限于本次会话回合。

`deferByDefault` 将目录默认设为延迟加载，`directToolIds` 中的工具优先随首轮发送。`deferredToolIds` 和 `deferredOwnerPluginIds` 分别按工具和所属插件配置延迟加载。`searchResultLimit` 的范围为 1 到 64，默认 8。

```toml
[toolCatalog]
deferByDefault = false
directToolIds = ["core.mcp.example.lookup"]
deferredToolIds = ["search.web"]
deferredOwnerPluginIds = ["pkg.example"]
searchResultLimit = 8
```
