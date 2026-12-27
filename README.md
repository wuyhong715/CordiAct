# CordiAct

为 CordiHost 和 Linux 开发者提供的开源编程助手。当前版本 `0.3.0-alpha.1` 正从 [OpenAI Codex 0.180.0](https://github.com/openai/codex/releases/tag/rust-v0.180.0) 移植。Apache-2.0。

Rust 底座提供官方登录、Responses 流、进程、PTY、沙盒和补丁能力。TypeScript 插件负责编程对话、模型循环、工具调度、会话和终端交互。运行时不依赖已安装的 Codex 客户端，也不启动 Codex app-server。

**这是分阶段移植的首个版本。** 先建立官方行为基线，再迁移 CordiHost 专用扩展。旧版独立工作台和自研插件保留在 [history/cordiact-alpha3](https://github.com/wuyhong715/CordiAct/tree/history/cordiact-alpha3)。已实现范围、与原版的差异和验证方法见 [移植记录](docs/PORTING.md)。

## 安装

从 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml) 的成功运行下载 `CordiAct-linux-x86_64` 或 `CordiAct-linux-aarch64`，解压后进入包含 `install.py` 的目录。需要 glibc 2.36 或更新版本、libssl3、libatomic、Git 和 Python 3.11 以上。安装包内置 Node 与 bubblewrap。Linux 内核和宿主须允许相应的沙盒能力。

```bash
sha256sum -c SHA256SUMS
python3 install.py --check
python3 install.py
~/.local/bin/cordiact doctor
```

可用 `--prefix 目录` 指定安装位置，`--remove` 保留账号与会话。与旧工作台并存时建议为此版本单独指定安装目录。

## 开始对话

```bash
cordiact login
cordiact login status
cordiact -C ~/project -s workspace-write -a on-request
```

没有图形浏览器的设备可用 `cordiact login --device-auth`。API Key 可通过 `OPENAI_API_KEY` 环境变量或标准输入提供。

```bash
printf '%s' "$OPENAI_API_KEY" | cordiact login --with-api-key
cordiact exec -m gpt-5.5 "说明这个项目的测试入口"
cordiact exec -s workspace-write --json "修复失败的测试并验证"
cordiact exec resume --last "总结刚才的改动"
cordiact fork --last
cordiact review --uncommitted
```

`cordiact models` 查看发布版内置模型目录。实际可用模型取决于服务和账户。`/help` 列出终端命令，`Ctrl+C` 中断当前回合。`--ephemeral` 关闭会话持久化。`--json` 逐行输出线程、回合、工具与回复事件，`-o 路径` 保存最终回复。运行模型会按所选服务的计费方式产生用量。

## 配置和权限

默认数据目录为 `~/.cordiact/codex`。`CORDIACT_HOME` 可将本版本的认证、配置、技能和会话放到单独位置。旧 CordiAct 的配置、SQLite 数据和 `~/.codex` 不会自动导入。

默认沙盒为 `read-only`。`workspace-write` 允许工作区和临时目录写入，同时限制网络与受保护的项目元数据。非交互会话拒绝需要人工决定的操作。`danger-full-access` 会关闭沙盒，仅限明确接受风险的环境。遇到宿主不支持沙盒时，使用 `doctor` 检查，程序不会自动切换到完全访问。

在 `$CORDIACT_HOME/config.toml` 中可指定模型和项目指令的信任范围。下面的本地服务示例要求服务实现 Responses SSE 接口。

```toml
model = "gpt-5.5"
model_provider = "local"
sandbox_mode = "workspace-write"
approval_policy = "on-request"

[model_providers.local]
name = "Local Responses"
base_url = "http://127.0.0.1:8080/v1"
wire_api = "responses"
# env_key = "LOCAL_MODEL_API_KEY"

[projects."/home/me/project"]
trust_level = "trusted"
```

本地服务不会自动获得 OpenAI 登录凭据。受信任项目会读取从仓库根到工作目录的 `AGENTS.override.md` 或 `AGENTS.md`，以及 `.agents/skills/*/SKILL.md` 的技能目录。用户规则文件放在 `rules/*.rules`。配置项覆盖范围见 [移植记录](docs/PORTING.md)。

## 源码开发

安装 Rust 1.101、Node 26.15.1、pnpm 11.28.5、Python 3.11+、C/C++ 工具链、CMake、pkg-config、libssl-dev、Git、curl 和 bubblewrap。首次拉取会验证 Codex 的提交与归档摘要。

```bash
python3 scripts/upstream.py
pnpm install --frozen-lockfile --ignore-scripts
pnpm check
pnpm build
cargo build --locked -j1
target/debug/cordiact --version
target/debug/cordiact doctor --json
```

[E2E 对照](tests/parity.py) 在隔离的临时 HOME 和本地模型服务上运行。[GitHub Actions](.github/workflows/verify.yml) 执行双架构完整验证和打包。开发插件请参阅 [TypeScript 插件指南](docs/PLUGINS.md)。

## 许可与来源

CordiAct 是独立移植项目。上游 OpenAI Codex 保留其 [Apache-2.0 许可](upstream/codex/LICENSE) 和 [版权声明](upstream/codex/NOTICE)。项目许可及修改声明见 [LICENSE](LICENSE) 和 [NOTICE](NOTICE)，发行包附第三方许可和依赖清单。
