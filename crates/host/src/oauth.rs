//! Public native client. Browser state, PKCE and the token exchange never
//! cross the agent channel. The loopback listener exists for one attempt.
use crate::io;
use anyhow::{Context, Result, bail, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use openidconnect::{
    ClientId, IssuerUrl, Nonce,
    core::{CoreIdToken, CoreIdTokenVerifier, CoreJsonWebKeySet},
};
use reqwest::{Client, Url};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    time::timeout,
};

const ISSUER: &str = "https://auth.openai.com";
const DISCOVERY: &str = "https://auth.openai.com/.well-known/openid-configuration";
const AUTHORIZE: &str = "https://auth.openai.com/api/accounts/authorize";
const TOKEN: &str = "https://auth.openai.com/api/accounts/oauth/token";
const RESOURCE: &str = "https://api.openai.com/v1";
const DYNAMIC: &str = "dynamic_agent_client";
const SCOPE: &str = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct";
const DIRECT: &str = "chatgpt.tokens.use.direct";

#[derive(Clone, Serialize, Deserialize)]
pub struct Profile {
    pub client: String,
    subject: String,
    label: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tokens: Option<Tokens>,
}
impl Profile {
    pub fn label(&self, index: usize) -> String {
        format!("{} · {}", index + 1, self.label)
    }
    pub fn same(&self, other: &Self) -> bool {
        self.client == other.client && self.subject == other.subject
    }
    pub fn route(&self) -> String {
        io::hash(format!("{ISSUER}\0{}\0{}", self.client, self.subject))
    }
}
#[derive(Clone, Serialize, Deserialize)]
pub struct Tokens {
    pub access: String,
    pub refresh: Option<String>,
    pub expires: u64,
    pub earliest: u64,
    #[serde(default)]
    pub rotating: bool,
    scope: String,
}
impl Tokens {
    pub fn plan(&self) -> bool {
        self.scope.split_ascii_whitespace().any(|s| s == DIRECT)
    }
    fn from_grant(data: &Value, old: Option<&Self>) -> Result<Self> {
        let access = data["access_token"]
            .as_str()
            .filter(|s| !s.is_empty())
            .context("授权缺少访问凭据")?;
        ensure!(
            data["token_type"]
                .as_str()
                .is_some_and(|t| t.eq_ignore_ascii_case("bearer")),
            "不支持的授权凭据类型"
        );
        let refresh = data["refresh_token"]
            .as_str()
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        ensure!(
            old.is_none() || refresh.is_some(),
            "未收到轮换凭据，请重新登录"
        );
        let scope = data["scope"]
            .as_str()
            .or_else(|| old.map(|t| &*t.scope))
            .unwrap_or_default();
        let ttl = data["expires_in"]
            .as_u64()
            .filter(|n| *n > 0 && *n <= 86400)
            .context("无效凭据有效期")?;
        let earliest = match &data["earliest_refresh_at"] {
            Value::Null => 0,
            v => v
                .as_u64()
                .or_else(|| v.as_str()?.parse().ok())
                .context("无法解析最早刷新时间")?,
        };
        Ok(Self {
            access: access.into(),
            refresh,
            scope: scope.into(),
            expires: now() + ttl,
            earliest,
            rotating: false,
        })
    }
}
pub fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}
fn random() -> Result<String> {
    let mut buf = [0u8; 32];
    getrandom::fill(&mut buf).map_err(|_| anyhow::anyhow!("系统随机源不可用"))?;
    Ok(URL_SAFE_NO_PAD.encode(buf))
}

pub struct Attempt {
    listener: TcpListener,
    pub url: String,
    redirect: String,
    state: String,
    nonce: String,
    verifier: String,
    selected: Option<Profile>,
}
impl Attempt {
    pub async fn start(host: &str, selected: Option<Profile>) -> Result<Self> {
        let listener = TcpListener::bind(("127.0.0.1", 0)).await?;
        let redirect = format!("http://{}/auth/callback", listener.local_addr()?);
        let (state, nonce, verifier) = (random()?, random()?, random()?);
        let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(&verifier));
        let mut url = Url::parse(AUTHORIZE)?;
        {
            let mut q = url.query_pairs_mut();
            q.append_pair(
                "client_id",
                selected.as_ref().map_or(DYNAMIC, |p| &p.client),
            )
            .append_pair("response_type", "code")
            .append_pair("redirect_uri", &redirect)
            .append_pair("scope", SCOPE)
            .append_pair("resource", RESOURCE)
            .append_pair("ext_agent_host_id", host)
            .append_pair("state", &state)
            .append_pair("nonce", &nonce)
            .append_pair("code_challenge_method", "S256")
            .append_pair("code_challenge", &challenge);
            if selected.is_none() {
                q.append_pair("agent_name_hint", "CordiAct");
            }
            if selected
                .as_ref()
                .and_then(|p| p.tokens.as_ref())
                .is_some_and(|t| !t.plan())
            {
                q.append_pair("prompt", "consent");
            }
        }
        Ok(Self {
            listener,
            url: url.to_string(),
            redirect,
            state,
            nonce,
            verifier,
            selected,
        })
    }

    fn query(&self, head: &str) -> Result<HashMap<String, String>> {
        let mut lines = head.split("\r\n");
        let mut start = lines.next().unwrap_or_default().split(' ');
        ensure!(start.next() == Some("GET"), "回调方法错误");
        let target = start
            .next()
            .filter(|t| t.starts_with("/auth/callback?") && !t.contains('#'))
            .context("回调路径错误")?;
        ensure!(
            start.next() == Some("HTTP/1.1") && start.next().is_none(),
            "回调格式错误"
        );
        let hosts: Vec<_> = lines
            .filter_map(|s| s.split_once(':'))
            .filter(|(k, _)| k.eq_ignore_ascii_case("host"))
            .map(|(_, v)| v.trim())
            .collect();
        ensure!(
            hosts == [self.listener.local_addr()?.to_string()],
            "回调来源不匹配"
        );
        let url = Url::parse(&self.redirect)?.join(target)?;
        let mut q = HashMap::new();
        for (k, v) in url.query_pairs() {
            ensure!(
                q.insert(k.into_owned(), v.into_owned()).is_none(),
                "回调参数重复"
            );
        }
        ensure!(
            q.get("state").is_some_and(|s| s == &self.state),
            "回调不属于本次登录"
        );
        Ok(q)
    }
    #[cfg(test)]
    fn callback(&self, head: &str) -> Result<(String, String)> {
        let q = self.query(head)?;
        self.grant_params(q)
    }
    fn grant_params(&self, q: HashMap<String, String>) -> Result<(String, String)> {
        ensure!(!q.contains_key("error"), "用户未授权或登录失败");
        let issued = q.get("client_id").map(String::as_str);
        let client = if let Some(expected) = &self.selected {
            ensure!(
                issued.is_none_or(|n| n == expected.client),
                "登录注册不匹配"
            );
            expected.client.as_str()
        } else {
            issued.context("授权未返回已签发的客户端 ID")?
        };
        ensure!(
            !client.is_empty()
                && client != DYNAMIC
                && client.len() <= 256
                && client
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_'),
            "无效的客户端 ID"
        );
        let code = q
            .get("code")
            .filter(|v| !v.is_empty())
            .context("缺少授权码")?;
        Ok((client.into(), code.to_string()))
    }
    async fn receive(&self, mut socket: TcpStream) -> Result<Option<(String, String)>> {
        let mut bytes = vec![];
        let mut b = [0u8; 2048];
        while !bytes.windows(4).any(|w| w == b"\r\n\r\n") {
            let n = socket.read(&mut b).await.unwrap_or(0);
            if n == 0 || bytes.len() + n > 16384 {
                return Ok(None);
            }
            bytes.extend_from_slice(&b[..n]);
        }
        // Unrelated loopback traffic (including browser preconnects) cannot
        // end the attempt. A denial carrying the correct state must end it.
        let query = std::str::from_utf8(&bytes)
            .ok()
            .and_then(|s| self.query(s).ok());
        let result = query.map(|q| self.grant_params(q)).transpose();
        let (status, body) = if matches!(result, Ok(Some(_))) {
            (
                "200 OK",
                "CordiAct received the callback. Return to the app to check sign-in.",
            )
        } else {
            (
                "400 Bad Request",
                "Invalid or cancelled sign-in. Return to CordiAct.",
            )
        };
        let reply = format!(
            "HTTP/1.1 {status}\r\nCache-Control: no-store\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Security-Policy: default-src 'none'\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        );
        let _ = socket.write_all(reply.as_bytes()).await;
        result
    }
    async fn listen(&self) -> Result<(String, String)> {
        for _ in 0..16 {
            let (socket, addr) = self.listener.accept().await?;
            ensure!(addr.ip().is_loopback(), "非本机回调");
            if let Ok(result) = timeout(Duration::from_secs(3), self.receive(socket)).await
                && let Some(params) = result?
            {
                return Ok(params);
            }
        }
        bail!("无效回调过多，请重新登录")
    }
    pub async fn finish(self, http: &Client) -> Result<Profile> {
        let (client, code) = self.listen().await?;
        drop(self.listener);
        let grant = exchange(
            http,
            &[
                ("grant_type", "authorization_code"),
                ("client_id", &client),
                ("code", &code),
                ("code_verifier", &self.verifier),
                ("redirect_uri", &self.redirect),
                ("resource", RESOURCE),
            ],
        )
        .await?;
        let raw = grant["id_token"].as_str().context("缺少身份凭据")?;
        let id_token: CoreIdToken = raw.parse().map_err(|_| anyhow::anyhow!("身份凭据无效"))?;
        let endpoint = discovery(http, "jwks_uri").await?;
        let keys: CoreJsonWebKeySet =
            serde_json::from_value(io::json(http.get(endpoint).send().await?).await?)?;
        let verifier = CoreIdTokenVerifier::new_public_client(
            ClientId::new(client.clone()),
            IssuerUrl::new(ISSUER.into())?,
            keys,
        );
        let claims = id_token
            .claims(&verifier, &Nonce::new(self.nonce))
            .map_err(|_| anyhow::anyhow!("OIDC 签名、身份、有效期或 nonce 验证失败"))?;
        let subject = claims.subject().as_str().to_string();
        let label = claims
            .email()
            .map(|email| email.as_str())
            .unwrap_or("ChatGPT");
        ensure!(
            label.len() <= 256 && !label.chars().any(char::is_control),
            "账号标签无效"
        );
        let profile = Profile {
            client,
            subject,
            label: cordiact_protocol::visible(label),
            tokens: Some(Tokens::from_grant(&grant, None)?),
        };
        ensure!(
            self.selected.is_none_or(|p| p.same(&profile)),
            "登录身份与选定账号不一致"
        );
        Ok(profile)
    }
}
async fn discovery(http: &Client, key: &str) -> Result<Url> {
    let doc = io::json(http.get(DISCOVERY).send().await?).await?;
    ensure!(doc["issuer"] == ISSUER, "授权服务签发者不匹配");
    let endpoint = Url::parse(doc[key].as_str().context("授权服务未发布所需地址")?)?;
    ensure!(
        endpoint.origin().ascii_serialization() == ISSUER
            && endpoint.username().is_empty()
            && endpoint.password().is_none(),
        "授权服务地址不匹配"
    );
    Ok(endpoint)
}
#[derive(Debug, PartialEq)]
pub enum ExchangeError {
    NotSent,
    Revoked,
    InvalidClient,
    Unknown,
}
impl std::fmt::Display for ExchangeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::NotSent => "无法连接授权服务，未发送请求",
            Self::Revoked => "授权已失效，请重新登录",
            Self::InvalidClient => "客户端注册无效，请核对账号注册信息",
            Self::Unknown => "授权结果未确认，未自动重试",
        })
    }
}
impl std::error::Error for ExchangeError {}
fn exchange_error(body: &Value) -> ExchangeError {
    let error = &body["error"];
    match error.as_str().or_else(|| error["code"].as_str()) {
        Some(
            "invalid_grant"
            | "invalid_refresh_token"
            | "token_expired"
            | "refresh_token_expired"
            | "refresh_token_invalidated"
            | "refresh_token_reused",
        ) => ExchangeError::Revoked,
        Some("invalid_client") => ExchangeError::InvalidClient,
        _ => ExchangeError::Unknown,
    }
}
async fn exchange(http: &Client, form: &[(&str, &str)]) -> Result<Value> {
    let mut response = http.post(TOKEN).form(form).send().await.map_err(|e| {
        if e.is_connect() {
            ExchangeError::NotSent
        } else {
            ExchangeError::Unknown
        }
    })?;
    if response.status().as_u16() != 200 {
        let mut data = Vec::new();
        while let Ok(Some(chunk)) = response.chunk().await {
            ensure!(data.len() + chunk.len() <= 16384, ExchangeError::Unknown);
            data.extend_from_slice(&chunk);
        }
        let code = exchange_error(&serde_json::from_slice(&data).unwrap_or(Value::Null));
        return Err(code.into());
    }
    io::json(response).await
}
pub async fn refresh(http: &Client, client: &str, old: &Tokens) -> Result<Tokens> {
    let token = old.refresh.as_deref().context("需要重新登录")?;
    let grant = exchange(
        http,
        &[
            ("grant_type", "refresh_token"),
            ("client_id", client),
            ("resource", RESOURCE),
            ("refresh_token", token),
        ],
    )
    .await?;
    Tokens::from_grant(&grant, Some(old))
}
pub async fn revoke(http: &Client, profile: Profile) -> Result<()> {
    let Some(token) = profile.tokens.and_then(|s| s.refresh) else {
        return Ok(());
    };
    let url = discovery(http, "revocation_endpoint").await?;
    for attempt in 0..2 {
        let r = http
            .post(url.clone())
            .form(&[
                ("token", token.as_str()),
                ("token_type_hint", "refresh_token"),
                ("client_id", &profile.client),
            ])
            .send()
            .await;
        if let Ok(res) = r {
            if res.status().as_u16() == 200 {
                return Ok(());
            }
            if !res.status().is_server_error() {
                break;
            }
        }
        if attempt == 0 {
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    }
    bail!("无法确认远端撤销")
}

#[cfg(test)]
mod tests {
    use super::*;
    fn request(a: &Attempt, extra: &str) -> String {
        format!(
            "GET /auth/callback?state={}&code=sample{} HTTP/1.1\r\nHost: {}\r\n\r\n",
            a.state,
            extra,
            a.listener.local_addr().unwrap()
        )
    }
    #[tokio::test]
    async fn registration_is_bound_to_one_attempt() -> Result<()> {
        let a = Attempt::start("urn:uuid:test", None).await?;
        assert!(
            a.url.contains("agent_name_hint=CordiAct")
                && a.url.contains("code_challenge_method=S256")
        );
        assert!(!a.url.contains(&a.verifier));
        assert!(a.callback(&request(&a, "")).is_err());
        assert!(
            a.callback(&request(&a, "&client_id=dynamic_agent_client"))
                .is_err()
        );
        let valid = request(&a, "&client_id=issued");
        assert!(a.callback(&valid.replace(&a.state, "wrong")).is_err());
        assert!(
            a.callback(&request(&a, "&client_id=issued&state=again"))
                .is_err()
        );
        assert!(
            a.callback(&request(&a, "&client_id=issued&error=access_denied"))
                .is_err()
        );
        assert_eq!(a.callback(&valid)?.0, "issued");
        let profile = Profile {
            client: "issued".into(),
            subject: "s".into(),
            label: "test".into(),
            tokens: None,
        };
        let b = Attempt::start("urn:uuid:test", Some(profile)).await?;
        assert!(!b.url.contains("agent_name_hint"));
        assert_eq!(b.callback(&request(&b, ""))?.0, "issued");
        assert!(b.callback(&request(&b, "&client_id=other")).is_err());
        Ok(())
    }
    #[test]
    fn identity_does_not_imply_inference() -> Result<()> {
        let mut grant = serde_json::json!({"access_token":"fixture","token_type":"Bearer","scope":"openid email","expires_in":3600});
        assert!(!Tokens::from_grant(&grant, None)?.plan());
        grant["scope"] = "openid chatgpt.tokens.use.direct".into();
        assert!(Tokens::from_grant(&grant, None)?.plan());
        Ok(())
    }
    #[test]
    fn refresh_failures_are_classified_without_returning_server_text() {
        use serde_json::json;
        assert_eq!(
            exchange_error(&json!({"error":"invalid_grant"})),
            ExchangeError::Revoked
        );
        assert_eq!(
            exchange_error(&json!({"error":{"code":"refresh_token_reused"}})),
            ExchangeError::Revoked
        );
        assert_eq!(
            exchange_error(&json!({"error":"invalid_client"})),
            ExchangeError::InvalidClient
        );
        assert_eq!(
            exchange_error(&json!({"message":"unavailable"})),
            ExchangeError::Unknown
        );
    }
    #[tokio::test]
    async fn browser_preconnect_and_unrelated_loopback_requests_are_ignored() -> Result<()> {
        let attempt = Attempt::start("urn:uuid:test", None).await?;
        let address = attempt.listener.local_addr()?;
        let client = async {
            drop(TcpStream::connect(address).await?);
            for (message, status) in [
                (
                    request(&attempt, "").replace(&attempt.state, "other"),
                    "400",
                ),
                (request(&attempt, "&client_id=issued"), "200"),
            ] {
                let mut socket = TcpStream::connect(address).await?;
                socket.write_all(message.as_bytes()).await?;
                let mut body = String::new();
                socket.read_to_string(&mut body).await?;
                assert!(body.starts_with(&format!("HTTP/1.1 {status}")));
                assert!(!body.contains(&attempt.state));
            }
            Ok::<_, anyhow::Error>(())
        };
        let (pair, ()) = timeout(Duration::from_secs(5), async {
            tokio::try_join!(attempt.listen(), client)
        })
        .await??;
        assert_eq!(pair.0, "issued");
        Ok(())
    }
}
