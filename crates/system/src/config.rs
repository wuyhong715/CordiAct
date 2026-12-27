//! Read only the user's selected home. Repository files cannot redirect credentials,
//! select a sandbox, or register executable extensions.
pub(super) mod document;
mod merge;
use crate::permissions::{Resolved, Selection, Workspaces};
use anyhow::{Context, Result, ensure};
use codex_config::types::{MemoriesConfig, MemoriesToml, MemoryVersion};
use codex_execpolicy::{Policy, PolicyParser};
use codex_protocol::config_types::ApprovalsReviewer;
use serde::Deserialize;
use serde_json::{Value, json};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::{env, fs};
use url::{Host, Url};

#[derive(Clone, Copy, PartialEq, Eq, Deserialize, serde::Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Sandbox {
    ReadOnly,
    WorkspaceWrite,
    DangerFullAccess,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Init {
    #[serde(default)]
    overrides: Vec<String>,
    #[serde(default)]
    add_dir: Vec<PathBuf>,
    runtime_workspace_roots: Option<Vec<PathBuf>>,
    profile: Option<String>,
    sandbox: Option<Sandbox>,
    permission_profile: Option<String>,
    approval: Option<String>,
    reviewer: Option<ApprovalsReviewer>,
    provider: Option<String>,
    interactive: bool,
}

#[derive(Clone)]
pub struct Settings {
    interactive: bool,
    permission_config: Arc<Value>,
    pub public: Value,
    pub endpoint: Option<String>,
    pub key_env: Option<String>,
    pub usage: Option<(String, String)>,
    pub retries: u64,
    pub idle_ms: u64,
    pub resolved: Arc<Resolved>,
    selection: Arc<Selection>,
    workspaces: Workspaces,
    pub can_prompt: bool,
    pub policy: Arc<Policy>,
    pub http: reqwest::Client,
    pub mcp: Arc<crate::mcp::Servers>,
}

fn get_config(home: &Path) -> Result<Value> {
    let text = crate::storage::read_user(home)?;
    let table =
        toml::from_str::<toml::Table>(&text).map_err(|_| anyhow::anyhow!("invalid config.toml"))?;
    Ok(serde_json::to_value(table)?)
}

// Dotted key=value overrides with the same TOML-or-unquoted-string convention as -c.
fn apply_override(config: &mut Value, text: &str) -> Result<()> {
    let (key, value) = text.split_once('=').context("-c requires key=value")?;
    let mut cursor = config;
    for part in key.trim().split('.') {
        ensure!(
            !part.is_empty() && (cursor.is_object() || cursor.is_null()),
            "bad -c path"
        );
        cursor = &mut cursor[part];
    }
    let value = value.trim();
    *cursor = toml::from_str::<toml::Table>(&format!("v={value}"))
        .ok()
        .filter(|t| t.len() == 1)
        .and_then(|t| serde_json::to_value(t.get("v")?).ok())
        .unwrap_or_else(|| json!(value));
    Ok(())
}

fn rules(home: &Path) -> Result<Policy> {
    let mut parser = PolicyParser::new();
    let dir = home.join("rules");
    if dir.try_exists()? {
        let mut paths = fs::read_dir(dir)?
            .map(|e| e.map(|e| e.path()))
            .collect::<std::io::Result<Vec<_>>>()?;
        paths.sort();
        for path in paths {
            if path.extension().is_some_and(|ext| ext == "rules") {
                parser.parse(&path.to_string_lossy(), &fs::read_to_string(&path)?)?;
            }
        }
    }
    Ok(parser.build())
}

pub fn endpoint(url: &str) -> Result<String> {
    Ok(provider_url(url)?.as_str().trim_end_matches('/').to_owned())
}

fn provider_url(url: &str) -> Result<Url> {
    let parsed = Url::parse(url).context("invalid model provider base_url")?;
    let local = match parsed.host() {
        Some(Host::Ipv4(addr)) => addr.is_loopback(),
        Some(Host::Ipv6(addr)) => addr.is_loopback(),
        Some(Host::Domain("localhost")) => true,
        _ => false,
    };
    ensure!(
        parsed.scheme() == "https" || (parsed.scheme() == "http" && local),
        "provider requires https or loopback http"
    );
    ensure!(
        parsed.host().is_some()
            && parsed.username().is_empty()
            && parsed.password().is_none()
            && parsed.query().is_none()
            && parsed.fragment().is_none(),
        "invalid provider URL"
    );
    Ok(parsed)
}

// Match core/src/config/mod.rs for profiles without an older memories root.
fn memories(home: &Path, config: &Value) -> Result<Option<MemoriesConfig>> {
    if config["features"]["memories"] != true {
        return Ok(None);
    }
    let mut options: MemoriesToml =
        serde_json::from_value::<Option<MemoriesToml>>(config["memories"].clone())?
            .unwrap_or_default();
    if options.version.is_none()
        && options.dual_write != Some(false)
        && matches!(
            home.join(MemoryVersion::V1.directory_name()).try_exists(),
            Ok(false)
        )
    {
        options.version = Some(MemoryVersion::V2);
    }
    Ok(Some(options.into()))
}

// Use the pinned release's input types and expose only the settings the TS
// scheduler needs. Role files and provider secrets stay out of this projection.
fn agents(config: &Value) -> Result<Value> {
    use codex_config::config_toml::AgentsToml;
    use codex_features::{FeatureToml, MultiAgentV2ConfigToml};

    let agents = serde_json::from_value::<Option<AgentsToml>>(config["agents"].clone())
        .context("invalid agents configuration")?
        .unwrap_or_default();
    let feature = serde_json::from_value::<Option<FeatureToml<MultiAgentV2ConfigToml>>>(
        config["features"]["multi_agent_v2"].clone(),
    )
    .context("invalid multi_agent_v2 configuration")?;
    let enabled = feature.as_ref().and_then(FeatureToml::enabled);
    let v2 = match feature {
        Some(FeatureToml::Config(value)) => value,
        _ => MultiAgentV2ConfigToml::default(),
    };
    ensure!(
        agents.max_concurrent_threads_per_session != Some(0)
            && v2.max_concurrent_threads_per_session != Some(0),
        "agent concurrency must be at least 1"
    );
    let min = v2.min_wait_timeout_ms.unwrap_or(10000);
    let max = v2.max_wait_timeout_ms.unwrap_or(3600000);
    let default = v2.default_wait_timeout_ms.unwrap_or(30000);
    ensure!(
        min >= 0 && min <= default && default <= max && max <= 3600000,
        "invalid agent wait timeout range"
    );
    Ok(json!({
        "enabled":agents.enabled,
        "max_threads":agents.max_concurrent_threads_per_session,
        "max_depth":agents.max_depth,
        "default_model":agents.default_subagent_model,
        "default_effort":agents.default_subagent_reasoning_effort,
        "v2_enabled":enabled,
        "v2_slots":v2.max_concurrent_threads_per_session,
        "root_text":v2.root_agent_usage_hint_text,
        "child_text":v2.subagent_usage_hint_text,
        "mode_hint":v2.multi_agent_mode_hint_text,
        "wait_enabled":v2.wait_agent_enabled,
        "model_overrides":v2.expose_spawn_agent_model_overrides,
        "disable_native_tools":v2.disable_native_tools,
        "disable_direct_message":v2.disable_direct_message,
        "wait_min":min, "wait_max":max, "wait_default":default
    }))
}

fn validate_approval(approval: &str) -> Result<()> {
    ensure!(
        matches!(
            approval,
            "never" | "on-request" | "on-failure" | "untrusted"
        ),
        "unsupported approval policy"
    );
    Ok(())
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Change {
    runtime_workspace_roots: Option<Vec<PathBuf>>,
    permission_profile: Option<String>,
    sandbox: Option<Sandbox>,
    sandbox_policy: Option<crate::permissions::SandboxPolicy>,
    approval: Option<String>,
    reviewer: Option<ApprovalsReviewer>,
}

impl Settings {
    // Compile against the original trusted permission table. In particular,
    // changing a profile must not reload credentials, MCP servers, or rules.
    pub fn changed(&self, home: &Path, root: &Path, params: Value) -> Result<Self> {
        let change: Change = serde_json::from_value(params)?;
        let selection = if let Some(policy) = change.sandbox_policy {
            ensure!(
                change.permission_profile.is_none() && change.sandbox.is_none(),
                "cannot combine sandboxPolicy with another permission selection"
            );
            Some(policy.compile(&self.permission_config, root)?)
        } else if change.sandbox.is_some() || change.permission_profile.is_some() {
            Some(crate::permissions::load(
                &self.permission_config,
                root,
                change.sandbox,
                change.permission_profile.as_deref(),
            )?)
        } else {
            None
        };
        let mut next = self.clone();
        if selection.is_some() || change.runtime_workspace_roots.is_some() {
            if let Some(selection) = selection {
                next.selection = Arc::new(selection);
            }
            if let Some(paths) = change.runtime_workspace_roots {
                next.workspaces = Workspaces::new(root, home, Vec::new(), Some(paths))?;
            }
            next.resolved = Arc::new(next.selection.resolve(root, &next.workspaces)?);
            next.public["sandbox"] = json!(next.selection.mode);
            next.public["permissions"] = next.resolved.summary.clone();
        }
        if let Some(value) = change.approval {
            validate_approval(&value)?;
            next.public["approval"] = json!(value);
        }
        if let Some(value) = change.reviewer {
            next.public["reviewer"] = json!(value);
        }
        next.can_prompt = (self.interactive || next.public["reviewer"] == "auto_review")
            && next.public["approval"] != "never";
        Ok(next)
    }

    pub fn permission_settings(&self) -> Value {
        json!({
            "sandbox": self.public["sandbox"],
            "permissions": self.public["permissions"],
            "approval": self.public["approval"],
            "reviewer": self.public["reviewer"],
        })
    }

    pub fn load(home: &Path, root: &Path, params: Value) -> Result<Self> {
        Self::build(
            home,
            root,
            serde_json::from_value(params)?,
            get_config(home)?,
        )
    }

    fn build(home: &Path, root: &Path, init: Init, mut c: Value) -> Result<Self> {
        if let Some(profile) = init.profile {
            let values = c["profiles"][&profile]
                .as_object()
                .context("unknown profile")?
                .clone();
            c.as_object_mut().context("invalid config")?.extend(values);
        }
        for item in init.overrides {
            apply_override(&mut c, &item)?;
        }
        let name = init
            .provider
            .as_deref()
            .or_else(|| c["model_provider"].as_str())
            .unwrap_or("openai");
        let p = &c["model_providers"][name];
        let (base_url, key_env) = if name == "openai" {
            ensure!(
                p.is_null() && c["openai_base_url"].is_null(),
                "use a named model_provider and its own env_key for a custom endpoint"
            );
            (None, None)
        } else {
            ensure!(
                p["wire_api"].as_str().unwrap_or("responses") == "responses",
                "only wire_api=responses is supported"
            );
            ensure!(
                !p["requires_openai_auth"].as_bool().unwrap_or(false),
                "custom endpoints cannot use ChatGPT credentials"
            );
            let url = endpoint(
                p["base_url"]
                    .as_str()
                    .context("missing provider base_url")?,
            )?;
            let key = p["env_key"].as_str().map(String::from);
            if let Some(k) = key.as_deref() {
                ensure!(
                    !k.is_empty() && k.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_'),
                    "invalid provider env_key"
                );
                ensure!(
                    k != "CODEX_ACCESS_TOKEN",
                    "custom endpoints cannot use Codex access tokens"
                );
            }
            (Some(url), key)
        };
        let usage = match (&base_url, &p["usage_url"]) {
            (_, Value::Null) => None,
            (Some(base), Value::String(raw)) => {
                let url = provider_url(raw)?;
                ensure!(
                    url.origin() == Url::parse(base)?.origin(),
                    "usage_url must have the same origin as the model provider"
                );
                Some((url.into(), p["name"].as_str().unwrap_or(name).to_owned()))
            }
            _ => anyhow::bail!("invalid provider usage_url"),
        };
        let permissions =
            crate::permissions::load(&c, root, init.sandbox, init.permission_profile.as_deref())?;
        let workspaces = Workspaces::new(root, home, init.add_dir, init.runtime_workspace_roots)?;
        let resolved = Arc::new(permissions.resolve(root, &workspaces)?);
        let reviewer = match init.reviewer {
            Some(r) => r,
            None if c["approvals_reviewer"].is_null() => ApprovalsReviewer::User,
            None => serde_json::from_value(c["approvals_reviewer"].clone())
                .context("invalid approvals_reviewer")?,
        };
        let automatic = reviewer == ApprovalsReviewer::AutoReview;
        let review_timeout: Option<u32> =
            serde_json::from_value(c["auto_review"]["timeout_ms"].clone())
                .context("invalid auto_review.timeout_ms")?;
        let review_policy: Option<String> =
            serde_json::from_value(c["auto_review"]["policy"].clone())
                .context("invalid auto_review.policy")?;
        let approval = init
            .approval
            .as_deref()
            .or_else(|| c["approval_policy"].as_str())
            .unwrap_or(if init.interactive || automatic {
                "on-request"
            } else {
                "never"
            });
        validate_approval(approval)?;
        // Match the exact cwd first, then the nearest repository, as in
        // codex-config. A nested repository must not inherit outer trust.
        let projects = codex_config::config_toml::ConfigToml {
            projects: serde_json::from_value(c["projects"].clone())
                .context("invalid project trust settings")?,
            ..Default::default()
        };
        let repo = root
            .ancestors()
            .find(|path| path.join(".git").symlink_metadata().is_ok());
        let trusted = projects
            .get_active_project(root, repo)
            .is_some_and(|p| p.is_trusted());
        let mcp = crate::mcp::Servers::parse(&c["mcp_servers"])?;
        let skills: Option<codex_config::types::SkillsConfig> =
            serde_json::from_value(c["skills"].clone()).context("invalid skills configuration")?;
        let public = json!({
            "root":root, "home":home, "trusted":trusted,
            "model":c["model"], "review_model":c["review_model"], "provider":name, "effort":c["model_reasoning_effort"],
            "verbosity":c["model_verbosity"], "web_search":c["web_search"],
            "personality":c["personality"], "reasoning_summary":c["model_reasoning_summary"],
            "reviewer":reviewer, "auto_review":{"policy":review_policy,"timeout_ms":review_timeout.unwrap_or(90000)},
            "sandbox":permissions.mode, "approval":approval, "permissions":resolved.summary,
            "skills":skills, "instructions":c["developer_instructions"], "compact_prompt":c["compact_prompt"],
            "model_context_window":c["model_context_window"], "model_auto_compact_token_limit":c["model_auto_compact_token_limit"],
            "project_doc_max_bytes":c["project_doc_max_bytes"], "project_doc_fallback_filenames":c["project_doc_fallback_filenames"],
            "stream_retries":p["stream_max_retries"].as_u64().unwrap_or(5).min(10),
            "features":c["features"], "agents":agents(&c)?, "history":c["history"]["persistence"],
            "update_plan":c["tools"]["update_plan"]["enabled"],
            "user_input":c["tools"]["experimental_request_user_input"]["enabled"],
            "memories":memories(home, &c)?, "mcp_servers":mcp.describe(),
            "websockets":p["supports_websockets"].as_bool().unwrap_or(name=="openai") && c["features"]["responses_websockets"]!=false,
            "shell":env::var("SHELL").ok().filter(|s| matches!(s.as_str(),"/bin/bash"|"/bin/sh"|"/usr/bin/bash"|"/bin/zsh"|"/usr/bin/zsh")).unwrap_or_else(|| "/bin/bash".into()),
        });
        let http = reqwest::Client::builder()
            .user_agent(concat!(
                "cordiact/",
                env!("CARGO_PKG_VERSION"),
                " (Linux; Codex 0.180.0 port)"
            ))
            .connect_timeout(std::time::Duration::from_secs(30))
            .redirect(reqwest::redirect::Policy::none())
            .build()?;
        Ok(Self {
            public,
            interactive: init.interactive,
            permission_config: Arc::new(json!({
                "permissions":c["permissions"],
                "sandbox_workspace_write":c["sandbox_workspace_write"]
            })),
            mcp: Arc::new(mcp),
            endpoint: base_url,
            key_env,
            usage,
            selection: Arc::new(permissions),
            workspaces,
            resolved,
            policy: Arc::new(rules(home)?),
            http,
            can_prompt: (init.interactive || automatic) && approval != "never",
            retries: p["request_max_retries"].as_u64().unwrap_or(4).min(10),
            idle_ms: p["stream_idle_timeout_ms"]
                .as_u64()
                .unwrap_or(300_000)
                .clamp(250, 3_600_000),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn endpoint_validation() {
        for url in [
            "http://127.0.0.1:8900/v1",
            "http://[::1]/v1/",
            "https://example.com/v1",
        ] {
            assert!(endpoint(url).is_ok());
        }
        for url in [
            "http://example.com",
            "https://key@example.com",
            "file:///path",
            "https://example.com?key=bad",
        ] {
            assert!(endpoint(url).is_err());
        }
    }
    #[test]
    fn overrides() -> Result<()> {
        let mut settings = json!({});
        apply_override(&mut settings, "features.flag=true")?;
        apply_override(&mut settings, "model=gpt-5.5")?;
        assert_eq!(
            settings,
            json!({"features":{"flag":true},"model":"gpt-5.5"})
        );
        Ok(())
    }
}
