use anyhow::{Context, Result, ensure};
use cordiact_protocol::FRAME;
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{fs, io::Write, path::Path, time::Duration};
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub fn hash(data: impl AsRef<[u8]>) -> String {
    format!("{:x}", Sha256::digest(data))
}
pub fn name(s: &str) -> bool {
    s.len() <= 48
        && s.starts_with(|c: char| c.is_ascii_lowercase())
        && s.bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-' || b == b'_')
}
pub async fn read_frame(reader: &mut (impl AsyncBufRead + Unpin)) -> Result<Value> {
    let mut buf = vec![];
    reader
        .take(FRAME as u64)
        .read_until(b'\n', &mut buf)
        .await?;
    ensure!(buf.last() == Some(&b'\n'), "连接已断开或消息超过 1 MiB");
    let frame: Value = serde_json::from_slice(&buf).context("无法解析 JSON")?;
    ensure!(frame["jsonrpc"] == "2.0", "JSON-RPC 版本不兼容");
    Ok(frame)
}
pub async fn write_frame(writer: &mut (impl AsyncWrite + Unpin), frame: &Value) -> Result<()> {
    let mut data = serde_json::to_vec(frame)?;
    data.push(b'\n');
    ensure!(data.len() <= FRAME, "响应超过 1 MiB");
    tokio::time::timeout(Duration::from_secs(5), writer.write_all(&data)).await??;
    Ok(())
}
pub async fn body(mut res: reqwest::Response, limit: usize) -> Result<Vec<u8>> {
    ensure!(
        res.status().is_success(),
        "HTTP 请求失败 ({})",
        res.status().as_u16()
    );
    let mut data = vec![];
    while let Some(chunk) = res
        .chunk()
        .await
        .map_err(|_| anyhow::anyhow!("HTTP 传输中断"))?
    {
        ensure!(data.len() + chunk.len() <= limit, "HTTP 响应过大");
        data.extend_from_slice(&chunk);
    }
    Ok(data)
}
pub async fn json(res: reqwest::Response) -> Result<Value> {
    let data = body(res, 2 * 1024 * 1024).await?;
    serde_json::from_slice(&data).map_err(|_| anyhow::anyhow!("服务返回了无效数据"))
}
pub fn atomic(path: &Path, data: &[u8]) -> Result<()> {
    let parent = path.parent().context("非法保存路径")?;
    let mut tmp = tempfile::NamedTempFile::new_in(parent)?;
    tmp.write_all(data)?;
    tmp.as_file().sync_all()?;
    tmp.persist(path)?;
    fs::File::open(parent)?.sync_all()?;
    Ok(())
}
pub fn http() -> Result<reqwest::Client> {
    Ok(reqwest::Client::builder()
        .user_agent(concat!("CordiAct/", env!("CARGO_PKG_VERSION")))
        .redirect(reqwest::redirect::Policy::none())
        .retry(reqwest::retry::never())
        .connect_timeout(Duration::from_secs(15))
        .timeout(Duration::from_secs(60))
        .build()?)
}
