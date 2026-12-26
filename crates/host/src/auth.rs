//! The API-key destination is explicitly configured by the daemon's owner.
//! ChatGPT credentials have no configurable destination.
use crate::{
    io,
    oauth::{self, Attempt, Profile},
};
use anyhow::{Context, Result, bail, ensure};
use cordiact_protocol::{Account, Model, Provider, id, visible};
use reqwest::{Client, Url};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{
    env, fs,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
    sync::{
        Arc, RwLock,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::sync::Mutex;
use tokio_util::sync::CancellationToken;

const MODELS: &str = "https://api.openai.com/v1/models";
pub const RESPONSES: &str = "https://api.openai.com/v1/responses";

#[derive(Serialize, Deserialize, Clone)]
struct Saved {
    host: String,
    profiles: Vec<Profile>,
    active: Option<usize>,
}
struct Pending {
    owner: String,
    attempt: String,
    cancel: CancellationToken,
}
struct State {
    saved: Saved,
    models: Vec<Model>,
    status: String,
    pending: Option<Pending>,
    epoch: CancellationToken,
}
impl State {
    fn profile(&self) -> Option<&Profile> {
        self.saved.profiles.get(self.saved.active?)
    }
    fn invalidate(&mut self) {
        self.epoch.cancel();
        self.epoch = CancellationToken::new();
        self.models.clear();
    }
}
pub struct Auth {
    path: PathBuf,
    remember: bool,
    state: RwLock<State>,
    pub http: Client,
    pub endpoint: String,
    api_key: Option<String>,
    api_model: String,
    renewal: Mutex<()>,
    revision: AtomicU64,
}
impl Auth {
    pub fn open(root: &Path, remember: bool) -> Result<Arc<Self>> {
        let path = root.join("accounts.json");
        let mut saved: Saved = if path.try_exists()? {
            let meta = path.symlink_metadata()?;
            ensure!(
                meta.is_file()
                    && meta.mode() & 0o077 == 0
                    && meta.nlink() == 1
                    && meta.uid() == rustix::process::geteuid().as_raw()
                    && meta.len() <= 1024 * 1024,
                "账号文件权限或大小不正确"
            );
            serde_json::from_slice(&fs::read(&path)?).context("无法读取账号注册信息")?
        } else {
            Saved {
                host: format!("urn:uuid:{}", uuid::Uuid::new_v4()),
                profiles: vec![],
                active: None,
            }
        };
        if !remember {
            for p in &mut saved.profiles {
                p.tokens = None;
            }
            saved.active = None;
        }
        let custom = env::var("CORDIACT_API_BASE").ok();
        let base = custom
            .as_deref()
            .unwrap_or("https://api.openai.com/v1")
            .trim_end_matches('/');
        let url = Url::parse(base).context("CORDIACT_API_BASE 无效")?;
        ensure!(
            url.host_str().is_some()
                && url.username().is_empty()
                && url.password().is_none()
                && url.fragment().is_none()
                && url.query().is_none()
                && base.len() <= 512,
            "请使用不含凭据和查询参数的 API 基址"
        );
        ensure!(
            url.scheme() == "https"
                || url.scheme() == "http" && matches!(url.host_str(), Some("127.0.0.1" | "[::1]")),
            "仅回环地址可使用明文 HTTP"
        );
        let api_key = env::var("CORDIACT_API_KEY")
            .ok()
            .or_else(|| {
                if custom.is_none() {
                    env::var("OPENAI_API_KEY").ok()
                } else {
                    None
                }
            })
            .filter(|v| !v.is_empty());
        let auth = Arc::new(Self {
            path,
            remember,
            api_key,
            api_model: env::var("CORDIACT_API_MODEL").unwrap_or_default(),
            endpoint: format!("{base}/chat/completions"),
            http: io::http()?,
            state: RwLock::new(State {
                saved,
                status: String::new(),
                pending: None,
                models: vec![],
                epoch: CancellationToken::new(),
            }),
            revision: AtomicU64::new(0),
            renewal: Mutex::new(()),
        });
        auth.persist(&auth.state.read().unwrap().saved)?;
        Ok(auth)
    }
    fn persist(&self, saved: &Saved) -> Result<()> {
        let mut safe = saved.clone();
        if !self.remember {
            safe.active = None;
            for p in &mut safe.profiles {
                p.tokens = None;
            }
        }
        io::atomic(&self.path, &serde_json::to_vec(&safe)?)
    }
    fn changed(&self) {
        self.revision.fetch_add(1, Ordering::Release);
    }
    pub fn revision(&self) -> u64 {
        self.revision.load(Ordering::Acquire)
    }
    pub fn account(&self) -> Account {
        let s = self.state.read().unwrap();
        let tokens = s.profile().and_then(|p| p.tokens.as_ref());
        Account {
            signed_in: tokens.is_some(),
            plan: tokens.is_some_and(|t| t.plan()),
            name: s
                .profile()
                .zip(s.saved.active)
                .map(|(p, i)| p.label(i))
                .unwrap_or_default(),
            profiles: s
                .saved
                .profiles
                .iter()
                .enumerate()
                .map(|(i, p)| p.label(i))
                .collect(),
            models: s.models.clone(),
            status: s.status.clone(),
        }
    }
    pub fn select(&self, p: Provider, model: &str) -> Result<(String, String, CancellationToken)> {
        if p == Provider::Offline {
            return Ok((String::new(), String::new(), CancellationToken::new()));
        }
        let m = if p == Provider::Api && model.is_empty() {
            &self.api_model
        } else {
            model
        };
        ensure!(
            !m.is_empty()
                && m.len() <= 160
                && !m.chars().any(char::is_whitespace)
                && visible(m) == m,
            "请指定有效的模型名"
        );
        if p == Provider::Api {
            ensure!(
                self.api_key.is_some() || self.endpoint.starts_with("http://"),
                "请在启动底座前设置 CORDIACT_API_KEY"
            );
            return Ok((m.into(), io::hash(&self.endpoint), CancellationToken::new()));
        }
        let s = self.state.read().unwrap();
        let profile = s.profile().context("请先使用 Continue with ChatGPT")?;
        ensure!(
            profile.tokens.as_ref().is_some_and(|t| t.plan()),
            "尚未授权使用 ChatGPT 套餐"
        );
        ensure!(
            s.models.iter().any(|v| v.slug == m),
            "请用 /models 更新并选择账号可用的模型"
        );
        Ok((m.into(), profile.route(), s.epoch.child_token()))
    }
    pub async fn login(self: &Arc<Self>, owner: &str, index: Option<usize>) -> Result<String> {
        let (host, selected) = {
            let s = self.state.read().unwrap();
            let p = match index {
                Some(i) => Some(
                    s.saved
                        .profiles
                        .get(i.checked_sub(1).context("账号序号从 1 开始")?)
                        .context("无此账号")?
                        .clone(),
                ),
                None => {
                    ensure!(s.saved.profiles.len() < 32, "账号注册数量已达上限");
                    None
                }
            };
            (s.saved.host.clone(), p)
        };
        let attempt = Attempt::start(&host, selected).await?;
        let url = attempt.url.clone();
        let key = id();
        let cancel = CancellationToken::new();
        {
            let mut s = self.state.write().unwrap();
            ensure!(
                s.pending.is_none(),
                "已有待完成的登录，可先在发起端输入 /login-cancel"
            );
            s.pending = Some(Pending {
                owner: owner.to_string(),
                attempt: key.clone(),
                cancel: cancel.clone(),
            });
            s.status = "等待浏览器授权，5 分钟内有效".into();
            self.changed();
        }
        let auth = self.clone();
        tokio::spawn(async move {
            let outcome = tokio::select! {
                _=cancel.cancelled()=>return,
                result=tokio::time::timeout(Duration::from_secs(300),attempt.finish(&auth.http))=>
                    result.context("登录超时，请重新发起").and_then(|r|r),
            };
            let plan = auth.complete(&key, outcome);
            if plan {
                auth.refresh_models().await;
            }
        });
        Ok(url)
    }
    fn complete(&self, key: &str, result: Result<Profile>) -> bool {
        let mut s = self.state.write().unwrap();
        if !s.pending.as_ref().is_some_and(|p| p.attempt == key) {
            return false;
        }
        s.pending = None;
        let result = result.and_then(|profile| {
            let mut next = s.saved.clone();
            let plan = profile.tokens.as_ref().is_some_and(|t| t.plan());
            let index = next
                .profiles
                .iter()
                .position(|p| p.same(&profile))
                .unwrap_or(next.profiles.len());
            if index == next.profiles.len() {
                next.profiles.push(profile);
            } else {
                next.profiles[index] = profile;
            }
            next.active = Some(index);
            self.persist(&next)?;
            s.invalidate();
            s.saved = next;
            Ok(plan)
        });
        s.status = match &result {
            Ok(true) => "已获授权，正在读取可用模型。使用此路线会计入 ChatGPT 套餐。".into(),
            Ok(false) => "登录成功，未授权使用 ChatGPT 套餐。".into(),
            Err(e) => format!("登录失败：{e}"),
        };
        self.changed();
        result.unwrap_or(false)
    }
    pub fn cancel_login(&self, owner: &str) {
        let mut s = self.state.write().unwrap();
        if s.pending.as_ref().is_some_and(|p| p.owner == owner) {
            if let Some(p) = s.pending.take() {
                p.cancel.cancel();
            }
            s.status = "已取消登录".into();
            self.changed();
        }
    }
    pub fn logout(self: &Arc<Self>) -> Result<()> {
        let (previous, epoch) = {
            let mut s = self.state.write().unwrap();
            if let Some(p) = s.pending.take() {
                p.cancel.cancel();
            }
            let previous = s.profile().cloned();
            if let Some(i) = s.saved.active.take() {
                s.saved.profiles[i].tokens = None;
            }
            s.invalidate();
            s.status = "已退出本机账号，正在确认远端撤销".into();
            self.changed();
            self.persist(&s.saved)?;
            (previous, s.epoch.clone())
        };
        let auth = self.clone();
        tokio::spawn(async move {
            let ok = if let Some(profile) = previous {
                oauth::revoke(&auth.http, profile).await.is_ok()
            } else {
                true
            };
            let mut s = auth.state.write().unwrap();
            if !epoch.is_cancelled() && s.pending.is_none() {
                s.status = if ok {
                    "已退出".into()
                } else {
                    "已在本机退出，远端撤销未确认。请在 ChatGPT 设置中核对连接。".into()
                };
                auth.changed();
            }
        });
        Ok(())
    }
    pub async fn authorize(&self, p: Provider, route: &str) -> Result<Option<String>> {
        if p == Provider::Api {
            ensure!(
                route == io::hash(&self.endpoint),
                "API 地址已变更，请重新选路"
            );
            return Ok(self.api_key.clone());
        }
        ensure!(p == Provider::Chatgpt, "离线模式禁止推理");
        let _lock = self.renewal.lock().await;
        let (client, tokens, epoch) = {
            let mut s = self.state.write().unwrap();
            let profile = s.profile().context("请重新登录")?;
            ensure!(profile.route() == route, "已更换账号，请重新选择模型");
            let tokens = profile.tokens.clone().context("登录已失效")?;
            ensure!(tokens.plan(), "未授权使用套餐");
            let now = oauth::now();
            if tokens.expires > now + 90 || tokens.earliest > now && tokens.expires > now {
                return Ok(Some(tokens.access));
            }
            ensure!(now >= tokens.earliest, "尚未到刷新时间");
            let client = profile.client.clone();
            // Remove the rotating credential from durable state *before* sending.
            // An interrupted refresh must never send that token again.
            let i = s.saved.active.unwrap();
            s.saved.profiles[i].tokens = None;
            self.persist(&s.saved)?;
            (client, tokens, s.epoch.clone())
        };
        let grant = oauth::refresh(&self.http, &client, &tokens).await;
        let mut s = self.state.write().unwrap();
        ensure!(!epoch.is_cancelled(), "授权已变更");
        match grant {
            Ok(t) => {
                let access = t.access.clone();
                let ok = t.plan();
                let i = s.saved.active.context("已退出")?;
                s.saved.profiles[i].tokens = Some(t);
                self.persist(&s.saved)?;
                self.changed();
                if !ok {
                    s.invalidate();
                    bail!("已失去套餐授权");
                }
                Ok(Some(access))
            }
            Err(e) => {
                s.invalidate();
                s.status = "无法确认凭据轮换，请重新登录。".into();
                self.changed();
                Err(e)
            }
        }
    }
    pub async fn refresh_models(&self) {
        let (route, epoch) = {
            let s = self.state.read().unwrap();
            (
                s.profile().map(Profile::route).unwrap_or_default(),
                s.epoch.clone(),
            )
        };
        let result = async {
            let key = self
                .authorize(Provider::Chatgpt, &route)
                .await?
                .context("需要登录")?;
            let result = self.http.get(MODELS).bearer_auth(key).send().await?;
            let models = io::json(result).await?;
            catalog(&models)
        }
        .await;
        let mut s = self.state.write().unwrap();
        if epoch.is_cancelled() {
            return;
        }
        match result {
            Ok(models) => {
                s.models = models;
                s.status = "选择模型后将使用 ChatGPT 套餐，/usage 管理用量。".into();
            }
            Err(e) => s.status = format!("模型目录未更新：{e}"),
        }
        self.changed();
    }
}
fn catalog(data: &Value) -> Result<Vec<Model>> {
    let mut models = vec![];
    for item in data["models"].as_array().context("缺少模型目录")? {
        if item["visibility"] != "list" {
            continue;
        }
        let slug = item["slug"].as_str().context("缺少模型标识")?;
        let label = item["display_name"].as_str().context("缺少显示名称")?;
        ensure!(
            slug.len() <= 160
                && label.len() <= 160
                && visible(slug) == slug
                && visible(label) == label
                && !label.contains('\n')
                && models.len() < 128,
            "模型目录格式无效"
        );
        models.push(Model {
            slug: slug.into(),
            name: label.into(),
        });
    }
    ensure!(!models.is_empty(), "没有可用的套餐模型");
    Ok(models)
}
#[cfg(test)]
mod tests {
    #[test]
    fn model_picker_uses_account_order() {
        let values = serde_json::json!({"models":[{"visibility":"list","slug":"z","display_name":"Z"},{"visibility":"hidden"},{"visibility":"list","slug":"b","display_name":"Beta"}]});
        let models = super::catalog(&values).unwrap();
        assert_eq!(
            models.iter().map(|m| &*m.slug).collect::<Vec<_>>(),
            ["z", "b"]
        );
    }
}
