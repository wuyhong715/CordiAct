//! Constrained local MCP client. Only stdio initialize, tools/list and
//! tools/call are supported. No sampling, roots, server requests or URLs.
use crate::{
    io,
    process::{self, Group},
    workspace::Workspace,
};
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::CORDI;
use serde_json::{Value, json};
use std::{collections::BTreeMap, path::Path, process::Stdio, time::Duration};
use tokio::{
    io::BufReader,
    process::{Child, ChildStdin, ChildStdout},
    time::timeout,
};

const PROTOCOL: &str = "2025-11-25";
pub struct Server {
    _group: Group,
    child: Child,
    reader: BufReader<ChildStdout>,
    writer: ChildStdin,
    methods: BTreeMap<String, (String, Value)>,
    pub source: String,
    pub cordihost: bool,
}
impl Server {
    pub async fn start(workspace: &Workspace, program: &str, args: &[String]) -> Result<Self> {
        ensure!(Path::new(program).is_absolute(), "MCP 服务须使用绝对路径");
        process::validate(program, args)?;
        workspace.check_root()?;
        let cordihost = program == CORDI && args == ["mcp"];
        if cordihost {
            ensure!(
                Path::new(CORDI).is_file(),
                "找不到来宾的 /usr/local/bin/cordi。请在支持 Agent 工具的 CordiHost Debian 来宾中连接。"
            );
        }
        let mut child = process::command(&workspace.root, program, args)
            .stdin(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()?;
        let mut server = Self {
            _group: Group::of(&child),
            reader: BufReader::new(child.stdout.take().context("缺少 MCP 管道")?),
            writer: child.stdin.take().context("缺少 MCP 管道")?,
            child,
            methods: BTreeMap::new(),
            source: serde_json::to_string(
                &std::iter::once(program)
                    .chain(args.iter().map(String::as_str))
                    .collect::<Vec<_>>(),
            )?,
            cordihost,
        };
        let initialize=server.rpc("initialize",json!({"protocolVersion":PROTOCOL,"capabilities":{},"clientInfo":{"name":"cordiact","version":env!("CARGO_PKG_VERSION")}})).await?;
        if cordihost {
            ensure!(
                initialize["serverInfo"]["name"] == "cordihost",
                "未识别到 CordiHost MCP 服务"
            );
        }
        ensure!(
            matches!(
                initialize["protocolVersion"].as_str(),
                Some(PROTOCOL | "2025-06-18" | "2025-03-26")
            ) && initialize["capabilities"]["tools"].is_object(),
            "服务不兼容或未提供工具"
        );
        io::write_frame(
            &mut server.writer,
            &json!({"jsonrpc":"2.0","method":"notifications/initialized"}),
        )
        .await?;
        let list = server.rpc("tools/list", json!({})).await?;
        let tools = list["tools"].as_array().context("无效的 MCP 工具目录")?;
        ensure!(
            list["nextCursor"].is_null()
                && !tools.is_empty()
                && tools.len() <= 24
                && serde_json::to_vec(&list)?.len() <= 48 * 1024,
            "需要 1 至 24 项单页工具目录"
        );
        for (i, t) in tools.iter().enumerate() {
            let name = t["name"].as_str().context("缺少工具名")?;
            ensure!(
                name.len() <= 64
                    && !name.is_empty()
                    && name
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b)),
                "无效的 MCP 工具名"
            );
            ensure!(
                !server.methods.values().any(|(n, _)| n == name),
                "MCP 工具重名"
            );
            let alias = if cordihost {
                ensure!(
                    name.starts_with("android_") && io::name(name),
                    "无效的 CordiHost 工具名"
                );
                name.to_owned()
            } else {
                format!("mcp_{i}")
            };
            ensure!(t["inputSchema"]["type"] == "object", "工具参数须为对象");
            let source = if cordihost {
                "CordiHost. Use android_dirs for authorized aliases. Local paths are relative to ~/Share. Respect phone confirmations."
            } else {
                "Local MCP tool"
            };
            let spec = json!({"name":alias,"description":format!("{source} {name}. {}",t["description"].as_str().unwrap_or("")),"parameters":t["inputSchema"]});
            server.methods.insert(alias, (name.to_string(), spec));
        }
        Ok(server)
    }
    pub fn specs(&self) -> Vec<Value> {
        self.methods.values().map(|(_, v)| v.clone()).collect()
    }
    pub fn names(&self) -> Vec<String> {
        self.methods
            .iter()
            .map(|(alias, (n, _))| {
                if self.cordihost {
                    n.clone()
                } else {
                    format!("{alias} · {n}")
                }
            })
            .collect()
    }
    pub fn target(&self, tool: &str) -> Result<String> {
        Ok(self
            .methods
            .get(tool)
            .context("未登记该 MCP 工具")?
            .0
            .clone())
    }
    pub async fn call(&mut self, tool: &str, arguments: Value) -> Result<Value> {
        let name = self.target(tool)?;
        let result = self
            .rpc("tools/call", json!({"name":name,"arguments":arguments}))
            .await?;
        ensure!(
            result["content"].is_array() && serde_json::to_vec(&result)?.len() <= 64 * 1024,
            "MCP 结果过大或格式错误"
        );
        Ok(result)
    }
    async fn rpc(&mut self, method: &str, params: Value) -> Result<Value> {
        ensure!(self.child.try_wait()?.is_none(), "MCP 服务已经退出");
        let id = cordiact_protocol::id();
        io::write_frame(
            &mut self.writer,
            &json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}),
        )
        .await?;
        // Android can wait up to 120 seconds for a foreground confirmation.
        let seconds = if self.cordihost && method == "tools/call" {
            180
        } else {
            30
        };
        timeout(Duration::from_secs(seconds), async {
            for _ in 0..128 {
                let mut r = io::read_frame(&mut self.reader).await?;
                if r.get("id").is_none()
                    && r["method"]
                        .as_str()
                        .is_some_and(|s| s.starts_with("notifications/"))
                {
                    continue;
                }
                ensure!(
                    r["id"] == id && r.get("method").is_none(),
                    "MCP 响应 ID 不匹配或服务发起了未授权的请求"
                );
                ensure!(
                    r.get("error").is_none() && r["result"].is_object(),
                    "MCP 请求失败"
                );
                return Ok(r["result"].take());
            }
            bail!("MCP 通知过多")
        })
        .await?
    }
}
