# 在 CordiHost 的 Debian 里使用 CordiAct

[返回首页](../README.md) · [宿主说明](https://github.com/wuyhong715/CordiHost/blob/327a9223ff500bf79e8a9e9028510bc0205c3b1a/README.md)

## 安装到来宾

在 CordiHost 中启动 **Debian 13**，可选 AVF 或软件模拟。在来宾终端执行 `uname -m` 和 `getconf GNU_LIBC_VERSION`。看到 `aarch64` 和 glibc 2.36 以上时选 Linux ARM64 包。即使手机使用 x86_64，也按来宾输出选择。Android 本机终端的 Bionic 不能直接运行此包。

1. 从 [Actions](https://github.com/wuyhong715/CordiAct/actions/workflows/verify.yml) 下载成功运行的 `CordiAct-linux-aarch64`，核对仓库和运行对应的提交。
2. 用「从手机导入」将 ZIP 放进 `~/Share`。旧磁盘若有单文件限制，可先在手机解压，把全部分卷、清单、安装脚本和校验文件传到同一目录。
3. 在终端运行下列命令。若下载文件被重命名，替换第一条解压命令里的文件名。旧版工作台用户可以指定另一个 `--prefix`，详见[安装说明](../README.md#安装)。

```sh
cd ~/Share
python3 -m zipfile -e CordiAct-linux-aarch64.zip CordiAct
cd CordiAct
sha256sum -c SHA256SUMS
python3 install.py --check
python3 install.py
export PATH="$HOME/.local/bin:$PATH"
cd ~
cordiact --version
cordiact doctor
```

新开终端找不到命令时，再运行上面的 `export`。安装器不会修改 shell 配置。`doctor` 会在当前权限档案下实际执行一条命令，检查 `system` 是否为 `true`。如遇用户命名空间或 bubblewrap 错误，请检查来宾内核和运行环境是否允许沙盒。安装、登录或列出插件成功不能证明沙盒可用。不要为消除诊断错误而关闭沙盒。

### 开始编程

在能访问模型服务的网络下执行 `cordiact login --device-auth`，按终端提示在自己的浏览器中完成授权。可用 `cordiact login status` 检查。也可使用[独立模型服务](../README.md#配置和权限)。模型请求可能产生费用。不要在提示词、共享目录或项目配置里保留密钥、验证码或登录链接。

先用[随包示例](../README.md#试做一次代码修改)验证整个回合。已有项目可直接运行 `cordiact -C ~/Share/work -s workspace-write -a on-request`。建议选择独立的项目目录，避免将整个共享目录授权为可写。主机手动导入、导出文件即可完成这个流程，无需开启手机 Agent 权限。

在窄屏终端中，标题栏优先显示权限档位与审批方式，路径过长时只显示末级目录或缩写。横屏高度不足 12 行时，标题和权限共用一行。可用 `/pwd` 看完整目录，`/status` 查看模型、权限和额度。

## 可选的手机工具

CordiAct 通过标准 MCP stdio 调用来宾已有的 `/usr/local/bin/cordi mcp`。先在同一个终端运行 `cordi status`，确认桥接可用。只想让模型检查状态时，建议直接在 `~/.cordiact/codex/config.toml` 中加入以下内容。指定了 `CORDIACT_HOME` 时改用该目录下的 `config.toml`。已有同名表时编辑原段。

```toml
[mcp_servers.cordihost]
command = "/usr/local/bin/cordi"
args = ["mcp"]
env_vars = ["CORDI_SOCKET"]
enabled_tools = ["android_status"]
default_tools_approval_mode = "prompt"
```

也可先执行 `cordiact mcp add cordihost -- /usr/local/bin/cordi mcp` 生成命令和参数，再把上面最后三行加入生成的表，随后重新启动。只运行 `add` 会采用默认工具范围和自动审批策略。`env_vars` 允许该服务读取当前会话的套接字地址，缺省时来宾客户端使用自己的默认路径。

```sh
cordiact mcp get cordihost
cordiact -a on-request "请通过 cordihost 的 android_status 查询当前环境"
```

`mcp get` 和 `/mcp` 仅查看配置。人工审批模式下，核对工具名和参数后手动输入 `yes` 才会调用。MCP 程序以当前用户身份在命令沙盒外运行，结果会发给模型。工具名单限制这条 MCP 连接，不能限制同一来宾中的其他程序或用户批准的命令。

如需传输项目，在宿主的「Agent 与目录」里先选一个只读手机目录，再开启「本次会话访问」。该开关作用于整个来宾会话。可手动执行下面的命令，示例假设 `d1` 下有 `project`，且目标 `~/Share/work` 尚不存在。

```sh
cordi dirs
cordi pull d1/project work
cordiact -C ~/Share/work -s workspace-write -a on-request
```

如需由模型调用目录工具，按需把 `android_dirs`、`android_ls` 或 `android_pull` 加入上面的 `enabled_tools` 并重启。写回手机需要独立的可写授权和新目标路径。完成后关闭宿主的「本次会话访问」。执行 `cordiact mcp remove cordihost` 可删除本地配置，已有会话需退出。删除配置不会撤销 Android 的目录授权。

## 验证范围

[ARM64 测试](../tests/guest.sh)在原生 ARM64 运行器的 Debian 13 容器里断网安装，以普通用户和 1536 MiB 内存运行。[桥接用例](../tests/guest_bridge.py)通过随宿主发布的[原版 C 客户端](https://github.com/wuyhong715/CordiHost/blob/17d0f2e0b8431ba2b0745e310c7cce90b2948b9a/guest/cli/cordi.c)访问临时 Unix 套接字。模型和 Android 端均由测试程序模拟。测试覆盖注册、工具筛选、拒绝、批准、返回结果和移除。安装包不包含这个客户端。容器使用运行器的内核。

### 在来宾内核下复验

[虚拟机用例](../tests/guest_vm.py)另行启动 CordiHost 的 Debian 13 ARM64 内核和根文件系统。使用带 2 个虚拟 CPU 和 1024 MiB 内存的临时 QEMU TCG 快照，不提供外部网卡或主机目录挂载。通过来宾自带的 `share-v2` 协议传输离线安装包和测试程序。以普通用户安装后检查只读和工作区写入、Git 元数据保护、插件、修改 Python 示例前后的测试结果、重启恢复、终端审批、`cordi mcp` 和卸载。

复验需要 Linux、Python 3.11 以上、支持 ARM64 的 `qemu-system-aarch64` 和支持稀疏文件的临时目录。在 CordiAct 源码根目录执行。第一个参数使用 [CordiHost 327a9223 的镜像产物](https://github.com/wuyhong715/CordiHost/actions/runs/52093597008/artifacts/17969906266)，脚本内锁定了它的 SHA-256。第二个参数使用 CordiAct 的 ARM64 安装包，第三个参数填写该次 Actions 公布的安装包 SHA-256。两个 ZIP 均保留原样。

```sh
python3 tests/guest_vm.py debian-arm64.zip CordiAct-linux-aarch64.zip "$PACKAGE_SHA256"
```

运行过程中检查内核、初始内存盘、磁盘和 ZIP 摘要。可用 `--disk-dir` 单独指定基盘临时目录。模型回复通过来宾内的回环接口提供。Android 端由主机脚本模拟，仅响应 MCP 初始化、工具列表和一次 `android_status` 只读调用。这个用例不验证手机实机、AVF、真实网络登录、Android 前台授权或手机文件读写。
