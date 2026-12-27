//! TOML snapshots and compare-and-swap writes. Adapted from OpenAI Codex
//! rust-v0.180.0, app-server/src/config_manager_service.rs (Apache-2.0).
//! This side owns file IO and typed checks. The TS client owns v2 responses,
//! origins, layer precedence reporting, and application to subsequent threads.
use super::{Init, Settings, apply_override, merge};
use anyhow::{Context, Result, ensure};
use codex_config::config_toml::ConfigToml;
use codex_config::version_for_toml;
use serde::Deserialize;
use serde_json::{Value, json};
use std::path::Path;
use toml::Value as Toml;
use toml_edit::{DocumentMut, Item, Table};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    key_path: String,
    value: Value,
    merge_strategy: merge::MergeStrategy,
}

fn parse(text: &str) -> Result<Toml> {
    toml::from_str::<toml::Table>(text)
        .map(Toml::Table)
        .map_err(|_| anyhow::anyhow!("invalid config.toml"))
}

// Only values used by this client cross the pipe. In particular, never expose
// program arguments, literal environment values, auth, proxy credentials,
// headers, or the contents of unrecognized sections via a config read.
fn visible(mut data: Value) -> Value {
    if let Some(map) = data.as_object_mut() {
        map.retain(|key, value| match key.as_str() {
            "model"
            | "review_model"
            | "model_context_window"
            | "model_auto_compact_token_limit"
            | "model_auto_compact_token_limit_scope"
            | "model_provider"
            | "approval_policy"
            | "approvals_reviewer"
            | "sandbox_mode"
            | "sandbox_workspace_write"
            | "default_permissions"
            | "web_search"
            | "instructions"
            | "developer_instructions"
            | "compact_prompt"
            | "model_reasoning_effort"
            | "model_reasoning_summary"
            | "model_verbosity"
            | "service_tier"
            | "personality"
            | "history"
            | "auto_review"
            | "projects"
            | "skills"
            | "memories"
            | "project_doc_max_bytes"
            | "project_doc_fallback_filenames"
            | "check_for_update_on_startup"
            | "allow_login_shell" => true,
            "features" => {
                if let Some(fields) = value.as_object_mut() {
                    // Only the enablement bit belongs in the public projection.
                    // Keep nested prompts and other agent settings private.
                    fields.retain(|name, flag| {
                        if name == "multi_agent_v2" && flag.is_object() {
                            *flag = json!(flag["enabled"].as_bool());
                        }
                        flag.is_boolean()
                    });
                }
                value.is_object()
            }
            "model_providers" | "mcp_servers" => {
                if let Some(providers) = value.as_object_mut() {
                    for settings in providers.values_mut() {
                        if let Some(fields) = settings.as_object_mut() {
                            fields.retain(|name, field| match name.as_str() {
                                "name"
                                | "env_key"
                                | "wire_api"
                                | "supports_websockets"
                                | "enabled"
                                | "enabled_tools"
                                | "disabled_tools"
                                | "required"
                                | "requires_openai_auth"
                                | "request_max_retries"
                                | "stream_max_retries"
                                | "stream_idle_timeout_ms" => true,
                                "base_url" => field
                                    .as_str()
                                    .is_some_and(|url| super::endpoint(url).is_ok()),
                                _ => false,
                            });
                        } else {
                            *settings = Value::Null;
                        }
                    }
                }
                value.is_object()
            }
            _ => false,
        });
    }
    data
}

fn layers(home: &Path, user: &Toml, args: &Value) -> Result<(Value, Value)> {
    let init: Init = serde_json::from_value(args["init"].clone())?;
    let mut effective = serde_json::to_value(user)?;
    let mut flags = super::overlay(home, &init, &mut effective)?;
    for item in init.overrides {
        apply_override(&mut flags, &item)?;
        apply_override(&mut effective, &item)?;
    }
    for (key, selected) in [
        ("model_provider", json!(init.provider)),
        ("sandbox_mode", json!(init.sandbox)),
        ("approval_policy", json!(init.approval)),
        ("approvals_reviewer", json!(init.reviewer)),
        ("default_permissions", json!(init.permission_profile)),
    ] {
        if !selected.is_null() {
            flags[key] = selected.clone();
            effective[key] = selected;
        }
    }
    let version = version_for_toml(&serde_json::from_value(flags.clone())?);
    let flags = json!({"version":version,"config":visible(flags)});
    Ok((flags, effective))
}

// Internal catalog layer only. Never include plugin credentials, arbitrary
// environment variables or marketplace URLs in editor config/read.
pub(super) fn extension_config(data: &Value) -> Value {
    let plugins = data["plugins"].as_object().map(|entries| {
        entries
            .iter()
            .map(|(id, item)| (id.clone(), json!({"enabled":item["enabled"].as_bool()})))
            .collect::<serde_json::Map<_, _>>()
    });
    let marketplaces = data["marketplaces"].as_object().map(|entries| {
        entries
            .iter()
            .map(|(id, item)| {
                let source = json!({
                    "source_type":item["source_type"],
                    "source":item["source"],
                    "ref":item["ref"],
                    "sparse_paths":item["sparse_paths"],
                    "auto_update":item["auto_update"]
                });
                (id.clone(), source)
            })
            .collect::<serde_json::Map<_, _>>()
    });
    json!({"plugins":plugins, "marketplaces":marketplaces})
}

pub(crate) fn read(home: &Path, args: &Value) -> Result<Value> {
    let user = super::base_layer(home, &serde_json::from_value(args["init"].clone())?)?;
    let (flags, effective) = layers(home, &user, args)?;
    if args["hookConfig"] == true {
        return Ok(effective["hooks"].clone());
    }
    if args["extensionConfig"] == true {
        return Ok(
            json!({"version":version_for_toml(&user),"config":extension_config(&effective)}),
        );
    }
    // Fill the upstream defaults for individual structured fields (for
    // example sandbox_workspace_write) before serving the editor projection.
    let typed = ConfigToml::try_from(serde_json::from_value::<Toml>(effective.clone())?)
        .map_err(|_| anyhow::anyhow!("invalid configuration"))?;
    let normalized = serde_json::to_value(&typed)?;
    let mut config = visible(effective);
    if let Some(fields) = config.as_object_mut() {
        for (name, value) in fields {
            if matches!(
                name.as_str(),
                "sandbox_workspace_write" | "history" | "skills" | "memories"
            ) && !normalized[name].is_null()
            {
                *value = normalized[name].clone();
            }
        }
    }
    Ok(json!({
        "file":home.join("config.toml"),
        "user":{"version":version_for_toml(&user),"config":visible(serde_json::to_value(&user)?)},
        "flags":flags,
        "config":config
    }))
}

// Reconcile the verified semantic change into the original syntax tree.
// Unchanged tables, comments and whitespace are preserved.
fn reconcile(table: &mut Table, old: &toml::Table, new: &toml::Table) -> Result<()> {
    for key in old.keys() {
        if !new.contains_key(key) {
            table.remove(key);
        }
    }
    for (name, value) in new {
        let before = old.get(name);
        if before == Some(value) {
            continue;
        }
        if let (Some(Toml::Table(a)), Toml::Table(b), Some(Item::Table(existing))) =
            (before, value, table.get_mut(name))
        {
            reconcile(existing, a, b)?;
        } else {
            let mut item = merge::toml_value_to_item(value)?;
            if let Some(previous) = table.get_mut(name) {
                if let (Some(a), Some(b)) = (previous.as_value(), item.as_value_mut()) {
                    *b.decor_mut() = a.decor().clone();
                }
                *previous = item;
            } else {
                table.insert(name, item);
            }
        }
    }
    Ok(())
}

fn prepare(
    home: &Path,
    root: &Path,
    main: Option<&Path>,
    doc: &mut DocumentMut,
    args: &Value,
    user: &Toml,
) -> Result<Value> {
    let edits: Vec<Edit> = serde_json::from_value(args["edits"].clone())?;
    let mut next = user.clone();
    let mut paths = Vec::new();
    for edit in edits {
        let keys = merge::patch(&mut next, &edit.key_path, &edit.value, edit.merge_strategy)?;
        paths.push(keys);
    }
    ConfigToml::try_from(next.clone())?;
    // Ensure a write cannot leave this build unable to start with the
    // selected provider, sandbox or user options. This opens no connection.
    let preview = Settings::build(
        home,
        root,
        main,
        serde_json::from_value(args["init"].clone())?,
        serde_json::to_value(&next)?,
    )?;
    reconcile(
        doc.as_table_mut(),
        user.as_table().context("invalid user config")?,
        next.as_table().context("invalid result")?,
    )?;
    let verified = parse(&doc.to_string())?;
    ensure!(verified == next, "configuration could not be represented");
    let (flags, effective) = layers(home, &verified, args)?;
    Ok(
        json!({"version":version_for_toml(&verified),"paths":paths,"flags":flags, "effective":visible(effective), "preview":preview.public,
        "file":home.join("config.toml")}),
    )
}

pub(crate) fn batch(
    home: &Path,
    root: &Path,
    main: Option<&Path>,
    doc: &mut DocumentMut,
    args: &Value,
) -> Result<Value> {
    if let Some(path) = args["filePath"].as_str()
        && Path::new(path) != home.join("config.toml")
    {
        return Ok(json!({"failure":"configLayerReadonly"}));
    }
    let original = parse(&doc.to_string())?;
    if let Some(version) = args["expectedVersion"].as_str()
        && version != version_for_toml(&original)
    {
        return Ok(json!({"failure":"configVersionConflict"}));
    }
    // Do not echo rejected values into JSON-RPC errors.
    Ok(prepare(home, root, main, doc, args, &original)
        .unwrap_or_else(|_| json!({"failure":"configValidationError"})))
}
