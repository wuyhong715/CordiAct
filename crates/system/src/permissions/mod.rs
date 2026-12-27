//! Adapted from OpenAI Codex rust-v0.180.0 core/src/config/permissions.rs,
//! core/src/tools/handlers/request_permissions.rs and codex-sandboxing (Apache-2.0).
//! TS owns grant lifetime and user interaction. This boundary compiles the
//! selected filesystem policy and intersects the authority requested and given.
mod compile;
mod permission_path;

use crate::Host;
use crate::config::{Sandbox, Settings};
use anyhow::{Context, Result, bail, ensure};
use codex_config::ConfigPathContext;
use codex_config::permissions_toml::PermissionsToml;
use codex_config::types::SandboxWorkspaceWrite;
use codex_protocol::models::{
    AdditionalPermissionProfile, ManagedFileSystemPermissions, PermissionProfile,
};
use codex_protocol::permissions::{
    FileSystemAccessMode, FileSystemPath, FileSystemSandboxEntry, FileSystemSandboxPolicyContext,
    FileSystemSpecialPath, NetworkSandboxPolicy,
};
use codex_sandboxing::policy_transforms::{
    effective_permission_profile, intersect_permission_profiles_with_context,
    merge_permission_profiles, normalize_additional_permissions_with_context,
};
use codex_utils_absolute_path::AbsolutePathBuf;
use codex_utils_path_uri::{PathConvention, PathUri};
use compile::{
    BUILT_IN_DANGER_FULL_ACCESS_PROFILE, BUILT_IN_READ_ONLY_PROFILE, BUILT_IN_WORKSPACE_PROFILE,
};
use serde_json::{Value, json};
use std::{
    env,
    path::{Path, PathBuf},
};

pub fn uri(path: &Path) -> Result<PathUri> {
    Ok(PathUri::from_abs_path(
        &AbsolutePathBuf::from_absolute_path(path)?,
    ))
}

pub struct Selection {
    profile: PermissionProfile,
    pub mode: Sandbox,
    configured: Vec<PathUri>,
    fixed: Vec<PathUri>,
    metadata: Value,
    explicit_rules: bool,
}

#[derive(Clone)]
pub enum Workspaces {
    Additional(Vec<PathUri>),
    Replace(Vec<PathUri>),
}

impl Workspaces {
    pub fn new(
        root: &Path,
        home: &Path,
        add: Vec<PathBuf>,
        replace: Option<Vec<PathBuf>>,
    ) -> Result<Self> {
        let replacing = replace.is_some();
        let mut roots = Vec::new();
        for path in replace.unwrap_or(add) {
            ensure!(
                !path.as_os_str().is_empty() && (!replacing || path.is_absolute()),
                "expected an absolute workspace directory"
            );
            let path = root
                .join(path)
                .canonicalize()
                .context("workspace root unavailable")?;
            ensure!(
                path.is_dir() && !path.starts_with(home),
                "invalid workspace directory"
            );
            let path = uri(&path)?;
            if !roots.contains(&path) {
                roots.push(path);
            }
        }
        Ok(if replacing {
            Self::Replace(roots)
        } else {
            Self::Additional(roots)
        })
    }
}

#[derive(Clone)]
pub struct Resolved {
    pub profile: PermissionProfile,
    pub roots: Vec<PathUri>,
    pub summary: Value,
}

impl Selection {
    pub fn show_default_profile(&mut self) {
        let id = match self.mode {
            Sandbox::WorkspaceWrite => BUILT_IN_WORKSPACE_PROFILE,
            Sandbox::ReadOnly => BUILT_IN_READ_ONLY_PROFILE,
            Sandbox::DangerFullAccess => return,
        };
        self.metadata["active"] = json!({"id":id,"extends":Value::Null});
    }

    // Always expand the symbolic template afresh. A replaced root must
    // disappear from both patch preflight checks and process execution.
    pub fn resolve(&self, root: &Path, workspace: &Workspaces) -> Result<Resolved> {
        let cwd = uri(root)?;
        let mut roots = match workspace {
            Workspaces::Additional(extra) => {
                let mut all = vec![cwd.clone()];
                all.extend(extra.iter().cloned());
                all.extend(self.configured.iter().cloned());
                all
            }
            Workspaces::Replace(paths) => paths.clone(),
        };
        let mut seen = std::collections::HashSet::new();
        roots.retain(|p| seen.insert(p.clone()));
        let explicit_rules = self.explicit_rules || roots.as_slice() != std::slice::from_ref(&cwd);
        // A v2 sandboxPolicy can additionally grant fixed writable paths.
        // Those are distinct from the environment's runtimeWorkspaceRoots.
        let mut bindings = roots.clone();
        for path in &self.fixed {
            if !bindings.contains(path) {
                bindings.push(path.clone());
            }
        }
        let profile = self
            .profile
            .clone()
            .materialize_project_roots_with_path_uris(&bindings);
        let projection = profile.file_system_sandbox_policy();
        let network_access = profile.network_sandbox_policy().is_enabled();
        let directories = roots
            .iter()
            .map(PathUri::to_abs_path)
            .collect::<Result<Vec<_>, _>>()?;
        let writable = projection.configured_writable_roots_with_cwd(root);
        let mut rules = Vec::new();
        let mut additional = Vec::new();
        let mut slash_tmp = false;
        let mut tmpdir = false;
        for entry in &projection.entries {
            let target = match &entry.path {
                FileSystemPath::Path { path } => {
                    let native = path.to_abs_path()?;
                    if entry.access.can_write() && path != &cwd && !additional.contains(&native) {
                        additional.push(native.clone());
                    }
                    json!({"path":native})
                }
                FileSystemPath::GlobPattern { pattern } => json!({"glob":pattern}),
                FileSystemPath::Special { value } => {
                    match value {
                        FileSystemSpecialPath::SlashTmp => slash_tmp = entry.access.can_write(),
                        FileSystemSpecialPath::Tmpdir => tmpdir = entry.access.can_write(),
                        _ => {}
                    }
                    json!({"special":value})
                }
            };
            rules.push(json!({"access":entry.access,"target":target}));
        }
        let mut summary = self.metadata.clone();
        summary["network_access"] = json!(network_access);
        summary["workspace_roots"] = json!(directories);
        summary["writable_roots"] = json!(writable);
        summary["additional_writable_roots"] = json!(additional);
        summary["exclude_slash_tmp"] = json!(!slash_tmp);
        summary["exclude_tmpdir_env_var"] = json!(!tmpdir);
        summary["rules"] = json!(explicit_rules.then_some(rules));
        Ok(Resolved {
            profile,
            roots,
            summary,
        })
    }
}

// The v2 wire type is camelCase and uses a discriminant. External sandboxes
// are not a usable substitute for a managed sandbox on this local transport.
#[derive(serde::Deserialize)]
#[serde(
    tag = "type",
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
pub enum SandboxPolicy {
    ReadOnly {
        #[serde(default)]
        network_access: bool,
    },
    WorkspaceWrite {
        #[serde(default)]
        writable_roots: Vec<PathBuf>,
        #[serde(default)]
        network_access: bool,
        #[serde(default)]
        exclude_tmpdir_env_var: bool,
        #[serde(default)]
        exclude_slash_tmp: bool,
    },
    DangerFullAccess {},
}

impl SandboxPolicy {
    pub fn compile(self, config: &Value, root: &Path) -> Result<Selection> {
        match self {
            Self::ReadOnly { network_access } => {
                let mut selection = load(config, root, Some(Sandbox::ReadOnly), None)?;
                if network_access {
                    let PermissionProfile::Managed { network, .. } = &mut selection.profile else {
                        bail!("expected a managed read-only profile");
                    };
                    *network = NetworkSandboxPolicy::Enabled;
                }
                Ok(selection)
            }
            Self::WorkspaceWrite {
                writable_roots,
                network_access,
                exclude_tmpdir_env_var,
                exclude_slash_tmp,
            } => {
                ensure!(
                    writable_roots.iter().all(|p| p.is_absolute()),
                    "expected absolute writable roots"
                );
                let mut config = config.clone();
                config["sandbox_workspace_write"] = json!({
                    "writable_roots": writable_roots,
                    "network_access": network_access,
                    "exclude_tmpdir_env_var": exclude_tmpdir_env_var,
                    "exclude_slash_tmp": exclude_slash_tmp
                });
                let mut selection = load(&config, root, Some(Sandbox::WorkspaceWrite), None)?;
                selection.fixed = std::mem::take(&mut selection.configured);
                Ok(selection)
            }
            Self::DangerFullAccess {} => load(config, root, Some(Sandbox::DangerFullAccess), None),
        }
    }
}

pub fn load(
    config: &Value,
    root: &Path,
    explicit: Option<Sandbox>,
    selected: Option<&str>,
) -> Result<Selection> {
    ensure!(
        explicit.is_none() || selected.is_none(),
        "cannot select both a sandbox and a permission profile"
    );
    let name = match (explicit, selected, &config["default_permissions"]) {
        (Some(_), _, _) => None,
        (_, Some(id), _) => Some(id),
        (_, _, Value::Null) => None,
        (_, _, value) => Some(
            value
                .as_str()
                .context("expected a permission profile name")?,
        ),
    };
    let table: Option<PermissionsToml> = serde_json::from_value(config["permissions"].clone())
        .context("invalid permissions table")?;
    compile::validate_user_permission_profile_names(table.as_ref())?;
    let mut descriptions = Vec::new();
    for id in [
        BUILT_IN_READ_ONLY_PROFILE,
        BUILT_IN_WORKSPACE_PROFILE,
        BUILT_IN_DANGER_FULL_ACCESS_PROFILE,
    ] {
        descriptions.push(json!({"id":id,"description":null,"allowed":true}));
    }
    if let Some(profiles) = &table {
        for (id, profile) in &profiles.entries {
            descriptions.push(json!({"id":id,"description":profile.description,"allowed":true}));
        }
    }
    let mut parent = None;
    let mut workspace = None;
    let id = if let Some(id) = name {
        if !id.starts_with(':') {
            let profiles = table.as_ref().context("missing permissions table")?;
            let item = compile::resolve_permission_profile(profiles, id)?;
            // Do not flatten brokered credentials or a domain allowlist to
            // ordinary Linux network access. They require a managed proxy.
            ensure!(
                item.credentials.is_none(),
                "credential brokering is unavailable"
            );
            if let Some(network) = item.network {
                let fields = serde_json::to_value(network)?;
                ensure!(
                    fields
                        .as_object()
                        .is_some_and(|m| m.iter().all(|(k, v)| k == "enabled" || v.is_null())),
                    "managed network rules require network proxy support"
                );
            }
            parent = item.extends;
        }
        id
    } else {
        let mode = match explicit {
            Some(mode) => mode,
            None if config["sandbox_mode"].is_null() => Sandbox::ReadOnly,
            None => serde_json::from_value(config["sandbox_mode"].clone())
                .context("invalid sandbox_mode")?,
        };
        match mode {
            Sandbox::ReadOnly => BUILT_IN_READ_ONLY_PROFILE,
            Sandbox::DangerFullAccess => BUILT_IN_DANGER_FULL_ACCESS_PROFILE,
            Sandbox::WorkspaceWrite => {
                let options: Option<SandboxWorkspaceWrite> =
                    serde_json::from_value(config["sandbox_workspace_write"].clone())
                        .context("invalid sandbox_workspace_write")?;
                workspace = options.map(|w| compile::WorkspaceWriteSettings {
                    writable_roots: w
                        .writable_roots
                        .iter()
                        .map(PathUri::from_abs_path)
                        .collect(),
                    network_access: w.network_access,
                    exclude_slash_tmp: w.exclude_slash_tmp,
                    exclude_tmpdir_env_var: w.exclude_tmpdir_env_var,
                });
                BUILT_IN_WORKSPACE_PROFILE
            }
        }
    };
    let user_home = env::var_os("HOME")
        .map(PathBuf::from)
        .as_deref()
        .map(uri)
        .transpose()?;
    let root_uri = uri(root)?;
    let context = ConfigPathContext::new(PathConvention::Posix, Some(root_uri), user_home);
    let mut warnings = Vec::new();
    // Legacy writable_roots seed runtime workspaces. Avoid materializing
    // them as permanent grants before a possible runtime replacement.
    let configured = workspace
        .as_mut()
        .map(|w| std::mem::take(&mut w.writable_roots))
        .unwrap_or_default();
    let compiled = compile::compile_permission_profile(
        table.as_ref(),
        id,
        &context,
        workspace.as_ref(),
        &mut warnings,
    )?;
    if let Some(warning) = warnings.first() {
        bail!("unsupported permission rule: {warning}");
    }
    let profile = compiled.permission_profile;
    let fs = profile.file_system_sandbox_policy();
    let mode = if matches!(profile, PermissionProfile::Disabled) {
        ensure!(
            id == BUILT_IN_DANGER_FULL_ACCESS_PROFILE,
            "only :danger-full-access may disable the sandbox"
        );
        Sandbox::DangerFullAccess
    } else if fs.has_legacy_write_intent(root) {
        Sandbox::WorkspaceWrite
    } else {
        Sandbox::ReadOnly
    };
    let active = name.map(|_| json!({"id":id,"extends":parent}));
    Ok(Selection {
        profile,
        mode,
        configured,
        fixed: Vec::new(),
        metadata: json!({"active":active,"profiles":descriptions}),
        explicit_rules: name.is_some() || workspace.is_some(),
    })
}

fn private_dirs(host: &Host) -> Vec<PathBuf> {
    let mut dirs = vec![host.home.clone()];
    if let Some(home) = env::var_os("HOME") {
        let path = PathBuf::from(home).join(".codex");
        if let Ok(path) = path.canonicalize()
            && path != host.home
        {
            dirs.push(path);
        }
    }
    dirs
}

fn enabled(config: &Settings) -> bool {
    let flags = &config.public["features"];
    config.can_prompt
        && (flags["request_permissions_tool"] == true || flags["exec_permission_approvals"] == true)
}

fn normalized(
    host: &Host,
    value: AdditionalPermissionProfile,
    context: &FileSystemSandboxPolicyContext<'_>,
) -> Result<AdditionalPermissionProfile> {
    let value = normalize_additional_permissions_with_context(value, context)
        .map_err(anyhow::Error::msg)?;
    if let Some(fs) = &value.file_system {
        ensure!(fs.entries.len() <= 128, "too many requested paths");
        for entry in &fs.entries {
            let FileSystemPath::Path { path } = &entry.path else {
                bail!("expected a literal filesystem path")
            };
            ensure!(
                entry.access != FileSystemAccessMode::Deny,
                "invalid additional permission"
            );
            let path = path.to_abs_path()?;
            let mut parent = path.as_path();
            while !parent.try_exists()? {
                parent = parent.parent().context("could not resolve grant path")?;
            }
            let canonical = parent.canonicalize()?.join(path.strip_prefix(parent)?);
            ensure!(canonical == path.as_path(), "use the canonical grant path");
            ensure!(
                path.parent().is_some() && !private_dirs(host).iter().any(|d| path.starts_with(d)),
                "invalid or private permission root"
            );
        }
    }
    Ok(value)
}

pub fn intersect(host: &Host, config: &Settings, params: Value) -> Result<Value> {
    ensure!(
        enabled(config),
        "additional permissions require interactive approval"
    );
    let cwd = uri(&host.root)?;
    let context = FileSystemSandboxPolicyContext {
        cwd: &cwd,
        workspace_roots: &config.resolved.roots,
        user_home_dir: None,
        temporary_directories: None,
    };
    let requested = normalized(
        host,
        serde_json::from_value(params["requested"].clone())?,
        &context,
    )?;
    ensure!(
        !requested.is_empty(),
        "request_permissions requires at least one permission"
    );
    let granted = normalized(
        host,
        serde_json::from_value(params["granted"].clone())?,
        &context,
    )?;
    let profile = intersect_permission_profiles_with_context(requested, granted, &context);
    Ok(serde_json::to_value(profile)?)
}

pub fn effective(
    host: &Host,
    config: &Settings,
    escalated: bool,
    grants: &[AdditionalPermissionProfile],
) -> Result<PermissionProfile> {
    if escalated {
        ensure!(config.can_prompt, "interactive approval required");
        return Ok(PermissionProfile::Disabled);
    }
    let mut profile = config.resolved.profile.clone();
    if !grants.is_empty() {
        ensure!(
            enabled(config),
            "additional permissions require interactive approval"
        );
        let cwd = uri(&host.root)?;
        let context = FileSystemSandboxPolicyContext {
            cwd: &cwd,
            workspace_roots: &config.resolved.roots,
            user_home_dir: None,
            temporary_directories: None,
        };
        let mut all = None;
        for grant in grants {
            let extra = normalized(host, grant.clone(), &context)?;
            all = merge_permission_profiles(all.as_ref(), Some(&extra));
        }
        profile = effective_permission_profile(&profile, all.as_ref());
    }
    protect(host, config, profile)
}

// OpenAI Codex ext/guardian-reviewer/src/settings.rs. A review receives
// the parent's read restrictions with no write, grant, or network rights.
pub fn reviewer(host: &Host, config: &Settings) -> Result<PermissionProfile> {
    let profile = config
        .resolved
        .profile
        .intersect_with_read_only()
        .context("no managed read-only sandbox")?;
    protect(host, config, profile)
}
// A denied parent in the Linux mount planner can reopen a writable child,
// but cannot reopen a read-only child. When a verified checkout needs such
// a view, start with the empty filesystem instead of exposing its parent.
// Preserve metadata masks, explicit denies, narrower writes and the network.
fn checkout_view(
    host: &Host,
    entries: &mut Vec<FileSystemSandboxEntry>,
    checkout: &Path,
    main: &Path,
) -> Result<()> {
    use FileSystemAccessMode::{Deny, Read};
    use FileSystemPath::{Path as Literal, Special};
    let home = &host.home;
    ensure!(
        checkout.canonicalize()? == checkout && host.root.starts_with(checkout),
        "worktree changed"
    );
    // A private directory nested in a platform read root cannot be split
    // safely by the symbolic :minimal grant.
    for prefix in [
        "/bin",
        "/sbin",
        "/usr",
        "/etc",
        "/lib",
        "/lib64",
        "/nix/store",
        "/run/current-system/sw",
        "/proc",
        "/dev",
    ] {
        let path = Path::new(prefix);
        ensure!(
            !home.starts_with(path) && !path.canonicalize().is_ok_and(|p| home.starts_with(p)),
            "private state must be outside a system read root"
        );
    }
    let mut broad_read = false;
    let mut retained = Vec::new();
    for entry in std::mem::take(entries) {
        if entry.access != Deny {
            let scope = match &entry.path {
                Special {
                    value: FileSystemSpecialPath::Root,
                } => {
                    ensure!(entry.access == Read, "unsafe shared write root");
                    broad_read = true;
                    continue;
                }
                Special {
                    value: FileSystemSpecialPath::SlashTmp,
                } => Some(PathBuf::from("/tmp")),
                Special {
                    value: FileSystemSpecialPath::Tmpdir,
                } => env::var_os("TMPDIR").map(PathBuf::from),
                Literal { path } => Some(path.to_abs_path()?.into_path_buf()),
                Special {
                    value: FileSystemSpecialPath::ProjectRoots { .. },
                } => bail!("unresolved workspace path"),
                _ => None,
            };
            if let Some(scope) = scope {
                let target = scope.canonicalize().unwrap_or(scope);
                if home.starts_with(&target)
                    || (target.starts_with(home) && !target.starts_with(checkout))
                {
                    continue;
                }
            }
        }
        retained.push(entry);
    }
    if broad_read {
        retained.push(FileSystemSandboxEntry::new(
            Special {
                value: FileSystemSpecialPath::Minimal,
            },
            Read,
        ));
        for path in [checkout.to_owned(), main.to_owned(), env::current_exe()?] {
            if path != checkout && (path.starts_with(home) || home.starts_with(&path)) {
                continue;
            }
            retained.push(FileSystemSandboxEntry::new(
                Literal { path: uri(&path)? },
                Read,
            ));
        }
    }
    *entries = retained;
    Ok(())
}
fn protect(
    host: &Host,
    config: &Settings,
    mut profile: PermissionProfile,
) -> Result<PermissionProfile> {
    let checkout = config.private_checkout.as_ref().filter(|(checkout, _)| {
        checkout != &host.root
            || !profile
                .file_system_sandbox_policy()
                .can_write_local_path_with_cwd(&host.root, &host.root)
    });
    if let PermissionProfile::Managed { file_system, .. } = &mut profile {
        let ManagedFileSystemPermissions::Restricted { entries, .. } = file_system else {
            bail!("unrestricted custom filesystems cannot protect the private home");
        };
        if let Some((checkout, main)) = checkout {
            checkout_view(host, entries, checkout, main)?;
        }
        for path in private_dirs(host) {
            if checkout.is_some() && path == host.home {
                continue;
            }
            entries.push(FileSystemSandboxEntry {
                path: FileSystemPath::Path { path: uri(&path)? },
                access: FileSystemAccessMode::Deny,
                missing_path_behavior: None,
            });
        }
    }
    Ok(profile)
}

// Only the selected package is readable. A nested read grant is masked by
// the parent deny on Linux, so reconstruct the restricted checkout view first.
pub(super) fn plugin_hook(
    host: &Host,
    config: &Settings,
    path: &Path,
) -> Result<PermissionProfile> {
    let parent = host.home.join("plugins/cache");
    let suffix = path.strip_prefix(&parent)?;
    ensure!(
        suffix.components().count() == 3
            && suffix
                .components()
                .all(|p| matches!(p, std::path::Component::Normal(_)))
            && path.canonicalize()? == path
            && path.is_dir(),
        "invalid hook package"
    );
    let mut profile = config.resolved.profile.clone();
    if let PermissionProfile::Managed { file_system, .. } = &mut profile {
        let ManagedFileSystemPermissions::Restricted { entries, .. } = file_system else {
            bail!("cannot isolate plugin package");
        };
        ensure!(
            !host.home.starts_with(&host.root),
            "hook workspace contains private state"
        );
        // Do not remove any configured deny. Split only the private-state
        // mask we normally add ourselves in protect().
        for private in private_dirs(host) {
            if private != host.home {
                entries.push(FileSystemSandboxEntry::new(
                    FileSystemPath::Path {
                        path: uri(&private)?,
                    },
                    FileSystemAccessMode::Deny,
                ));
            }
        }
        let (checkout, main) = config.private_checkout.as_ref().map_or(
            (host.root.as_path(), host.root.as_path()),
            |(base, main)| (base.as_path(), main.as_path()),
        );
        checkout_view(host, entries, checkout, main)?;
        entries.push(FileSystemSandboxEntry::new(
            FileSystemPath::Path { path: uri(path)? },
            FileSystemAccessMode::Read,
        ));
    }
    Ok(profile)
}
