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
    #[serde(default)]
    remember: bool,
    #[serde(default)]
    welcomed: Vec<String>,
}
struct Welcome {
    owner: String,
    ticket: String,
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
    welcome: Option<Welcome>,
    epoch: CancellationToken,
}
impl State {
    fn profile(&self) -> Option<&Profile> {
        self.saved.profiles.get(self.saved.active?)
    }
    fn invalidate(&mut self) {
        self.epoch.cancel();
        self.epoch = CancellationToken::new();
        self.welcome = None;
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
    pub fn open(root: &Path, remember: bool, forget: bool) -> Result<Arc<Self>> {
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
                remember: false,
                welcomed: vec![],
            }
        };
        ensure!(
            saved.profiles.len() <= 32 && saved.active.is_none_or(|i| i < saved.profiles.len()),
            "账号索引无效"
        );
        // Earlier builds only wrote credentials to disk after an explicit opt-in.
        let remember = !forget
            && (remember || saved.remember || saved.profiles.iter().any(|p| p.tokens.is_some()));
        saved.remember = remember;
        if !remember {
            for p in &mut saved.profiles {
                p.tokens = None;
            }
            saved.active = None;
        }
        let status = match saved.active.and_then(|i| saved.profiles[i].tokens.as_ref()) {
            Some(t) if t.rotating => "上次凭据轮换未确认，请用 /login 账号序号 重新登录。",
            Some(t) if t.plan() => "已记住账号。使用 /models 更新套餐模型目录。",
            Some(_) => "已记住账号，未授权套餐使用。",
            None => "",
        };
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
                status: status.into(),
                pending: None,
                welcome: None,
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
        let bytes = serde_json::to_vec(&safe)?;
        ensure!(
            bytes.len() <= 1024 * 1024,
            "账号数据已达上限，未覆盖原有文件"
        );
        io::atomic(&self.path, &bytes)
    }
    fn changed(&self) {
        self.revision.fetch_add(1, Ordering::Release);
    }
    pub fn revision(&self) -> u64 {
        self.revision.load(Ordering::Acquire)
    }
    pub fn account(&self, who: &str) -> Account {
        let s = self.state.read().unwrap();
        let tokens = s.profile().and_then(|p| p.tokens.as_ref());
        Account {
            login_pending: s.pending.as_ref().is_some_and(|p| p.owner == who),
            remember: self.remember,
            welcome: s
                .welcome
                .as_ref()
                .filter(|w| w.owner == who)
                .map(|w| w.ticket.clone()),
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
        let owner = s.pending.take().expect("matching attempt").owner;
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
            if plan && !next.welcomed.contains(&next.profiles[index].route()) {
                s.welcome = Some(Welcome {
                    owner,
                    ticket: id(),
                });
            }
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
    pub fn acknowledge(&self, owner: &str, ticket: &str) -> Result<()> {
        let mut s = self.state.write().unwrap();
        ensure!(
            s.welcome
                .as_ref()
                .is_some_and(|w| w.owner == owner && w.ticket == ticket),
            "套餐提示已变化"
        );
        let route = s.profile().context("请先登录")?.route();
        let mut saved = s.saved.clone();
        if !saved.welcomed.contains(&route) {
            saved.welcomed.push(route);
        }
        self.persist(&saved)?;
        s.saved = saved;
        s.welcome = None;
        self.changed();
        Ok(())
    }
    pub fn cancel_login(&self, owner: &str) {
        let mut s = self.state.write().unwrap();
        if s.welcome.as_ref().is_some_and(|w| w.owner == owner) {
            s.welcome = None;
            self.changed();
        }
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
    pub async fn authorize(self: &Arc<Self>, p: Provider, route: &str) -> Result<Option<String>> {
        if p == Provider::Api {
            ensure!(
                route == io::hash(&self.endpoint),
                "API 地址已变更，请重新选路"
            );
            return Ok(self.api_key.clone());
        }
        ensure!(p == Provider::Chatgpt, "离线模式禁止推理");
        // A user can cancel the request while a rotating token is in flight.
        // Keep the renewal, its mutex and the durable commit alive independently.
        let auth = self.clone();
        let route = route.to_owned();
        tokio::spawn(async move { auth.renew(&route).await })
            .await
            .context("凭据更新中断")?
    }
    async fn renew(&self, route: &str) -> Result<Option<String>> {
        let _lock = self.renewal.lock().await;
        let (client, tokens, epoch) = {
            let mut s = self.state.write().unwrap();
            let profile = s.profile().context("请重新登录")?;
            ensure!(profile.route() == route, "已更换账号，请重新选择模型");
            let tokens = profile.tokens.clone().context("登录已失效")?;
            ensure!(tokens.plan(), "未授权使用套餐");
            let now = oauth::now();
            if tokens.expires > now + 90
                || (tokens.earliest > now || tokens.refresh.is_none() || tokens.rotating)
                    && tokens.expires > now
            {
                return Ok(Some(tokens.access));
            }
            ensure!(now >= tokens.earliest, "尚未到刷新时间");
            ensure!(
                !tokens.rotating && tokens.refresh.is_some(),
                "无法续期，请重新登录"
            );
            let client = profile.client.clone();
            // A restart must never resend an indeterminate rotating credential.
            // Keep the token for explicit logout and the valid access grant.
            let i = s.saved.active.unwrap();
            let mut next = s.saved.clone();
            next.profiles[i].tokens.as_mut().unwrap().rotating = true;
            self.persist(&next)?;
            s.saved = next;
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
                if self.persist(&s.saved).is_err() {
                    s.status = "新凭据只保留在内存中，保存失败。请检查磁盘。".into();
                }
                self.changed();
                if !ok {
                    s.invalidate();
                    bail!("已失去套餐授权");
                }
                Ok(Some(access))
            }
            Err(e) => {
                let i = s.saved.active.context("已退出")?;
                match e.downcast_ref::<oauth::ExchangeError>() {
                    Some(oauth::ExchangeError::Revoked) => {
                        s.saved.profiles[i].tokens = None;
                        s.invalidate();
                        s.status = "凭据已失效，请重新登录。".into();
                    }
                    Some(oauth::ExchangeError::NotSent) => {
                        s.saved.profiles[i].tokens = Some(tokens);
                        s.status = "无法连接授权服务，已保留凭据。".into();
                    }
                    _ => s.status = "无法确认凭据轮换，未重试。请重新登录。".into(),
                }
                self.changed();
                self.persist(&s.saved)?;
                Err(e)
            }
        }
    }
    pub async fn refresh_models(self: &Arc<Self>) {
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
    use super::*;

    fn complete_fixture(auth: &Auth, owner: &str, plan: bool) -> anyhow::Result<()> {
        let key = id();
        auth.state.write().unwrap().pending = Some(Pending {
            attempt: key.clone(),
            owner: owner.to_owned(),
            cancel: CancellationToken::new(),
        });
        let p = serde_json::from_value(serde_json::json!({
            "client":"issued", "subject":"subject", "label":"fixture",
            "tokens":{"access":"fixture-access","refresh":"fixture-refresh","expires":oauth::now()+3600,
              "earliest":0, "scope":if plan {"openid chatgpt.tokens.use.direct"} else {"openid"}}
        }))?;
        assert_eq!(auth.complete(&key, Ok(p)), plan);
        Ok(())
    }

    #[test]
    fn first_plan_notice_is_private_and_survives_reauthorization() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let auth = Auth::open(tmp.path(), false, false)?;
        complete_fixture(&auth, "gui", false)?;
        assert!(auth.account("gui").welcome.is_none());
        complete_fixture(&auth, "gui", true)?;
        assert!(auth.account("tui").welcome.is_none());
        let ticket = auth.account("gui").welcome.unwrap();
        assert!(auth.acknowledge("tui", &ticket).is_err());
        assert!(auth.acknowledge("gui", "expired").is_err());
        auth.acknowledge("gui", &ticket)?;
        assert!(auth.account("gui").welcome.is_none());
        let disk = fs::read_to_string(&auth.path)?;
        assert!(!disk.contains("fixture-access") && !disk.contains("fixture-refresh"));
        drop(auth);
        let auth = Auth::open(tmp.path(), false, false)?;
        assert!(!auth.account("gui").signed_in);
        complete_fixture(&auth, "tui", true)?;
        assert!(auth.account("tui").welcome.is_none());
        Ok(())
    }
    #[tokio::test]
    async fn remember_and_forget_are_explicit_and_interrupted_refresh_is_not_replayed() -> Result<()>
    {
        let tmp = tempfile::tempdir()?;
        let auth = Auth::open(tmp.path(), true, false)?;
        complete_fixture(&auth, "gui", true)?;
        let route = {
            let mut s = auth.state.write().unwrap();
            let profile = &mut s.saved.profiles[0];
            let t = profile.tokens.as_mut().unwrap();
            t.rotating = true;
            t.expires = 0;
            let route = profile.route();
            auth.persist(&s.saved)?;
            route
        };
        drop(auth);
        let auth = Auth::open(tmp.path(), false, false)?;
        assert!(auth.account("gui").remember);
        assert!(auth.account("gui").status.contains("轮换未确认"));
        assert!(
            auth.authorize(Provider::Chatgpt, &route)
                .await
                .unwrap_err()
                .to_string()
                .contains("无法续期")
        );
        drop(auth);
        let auth = Auth::open(tmp.path(), false, true)?;
        let account = auth.account("gui");
        assert!(!account.remember && !account.signed_in);
        assert_eq!(account.profiles.len(), 1);
        assert!(!fs::read_to_string(&auth.path)?.contains("fixture-refresh"));
        Ok(())
    }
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
