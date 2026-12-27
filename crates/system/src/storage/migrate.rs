//! The release's local storage engines own cross-process locking, journal
//! recovery, WAL cutover and SQLite projection. Prompting and CLI reporting
//! stay with the TypeScript client.
use crate::{Host, Reply, config::Settings};
use anyhow::{Context, Result, ensure};
use codex_protocol::ThreadId;
use codex_rollout::RolloutConfig;
use codex_state::{NfsDbMigration, NfsDbMigrationOutcome, SqliteConfig};
use codex_thread_store::{
    LocalThreadStore, LocalThreadStoreConfig, RolloutMigrationMode, RolloutMigrationOptions,
    RolloutMigrationStatus,
};
use codex_utils_absolute_path::AbsolutePathBuf;
use serde::Deserialize;
use serde_json::{Value, json};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

#[derive(Clone)]
pub(crate) struct Databases {
    sqlite: SqliteConfig,
    skip_logs: bool,
}

impl Databases {
    pub(crate) fn load(
        home: &Path,
        root: &Path,
        config: &Value,
        configured: &Value,
    ) -> Result<Self> {
        let env_path = std::env::var_os("CORDIACT_SQLITE_HOME")
            .filter(|s| !s.is_empty())
            .map(PathBuf::from);
        let path = match config["sqlite_home"].as_str() {
            Some(value) => AbsolutePathBuf::resolve_path_against_base(
                value,
                if &config["sqlite_home"] == configured {
                    home
                } else {
                    root
                },
            ),
            None => AbsolutePathBuf::resolve_path_against_base(
                env_path.as_deref().unwrap_or(home),
                root,
            ),
        };
        let mut sqlite = SqliteConfig::from_sqlite_home_with_nfs_enforcement(path, false);
        let logs = config["log_dir"].as_str();
        if let Some(path) = logs {
            let log_dir = AbsolutePathBuf::resolve_path_against_base(path, home).into_path_buf();
            sqlite.validate_log_dir(&log_dir)?;
            sqlite = sqlite.with_local_logs_home(log_dir);
        }
        Ok(Self {
            sqlite,
            skip_logs: logs.is_some(),
        })
    }

    pub(crate) fn history_path(&self) -> Value {
        json!(self.sqlite.thread_history_db_path())
    }

    pub(crate) async fn nfs(&self, params: Value, reply: &Reply) -> Result<Value> {
        let sqlite = &self.sqlite;
        if !sqlite.home().try_exists()? {
            return Ok(json!({"missing":true}));
        }
        let mut permissions = false;
        let paths = sqlite.runtime_db_paths();
        for db in &paths {
            if self.skip_logs && db.path == sqlite.logs_db_path() {
                continue;
            }
            permissions |= NfsDbMigration::needs_permission_confirmation(&db.path)?;
        }
        if params["apply"] != true {
            return Ok(json!({"permissions":permissions}));
        }
        ensure!(
            !permissions || params["permissions"] == true,
            "database permissions changed since confirmation"
        );
        let staging = params["staging"]
            .as_str()
            .map(PathBuf::from)
            .unwrap_or_else(std::env::temp_dir);
        let mut migration = NfsDbMigration::lock(sqlite.home())?;
        let mut found = 0;
        for db in paths {
            if self.skip_logs && db.path == sqlite.logs_db_path() {
                reply.event(json!({"status":"skipped"})).await?;
                continue;
            }
            let path = &db.path;
            let outcome=migration.migrate(path,&staging).await.with_context(||format!("migration failed for {}. Keep all Codex instances stopped. Correct the error and rerun cordiact migrate-nfs-db",path.display()))?;
            let row = match outcome {
                NfsDbMigrationOutcome::Missing => continue,
                NfsDbMigrationOutcome::AlreadyDelete => json!({"status":"already","path":path}),
                NfsDbMigrationOutcome::Migrated { backup_directory } => {
                    json!({"status":"migrated","path":path,"backup":backup_directory})
                }
            };
            found += 1;
            reply.event(row).await?;
        }
        Ok(json!({"found":found}))
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Options {
    apply: bool,
    threads: Vec<String>,
    max_mib: Option<String>,
    progress: bool,
}

pub(crate) async fn rollouts(
    host: &Host,
    settings: &Settings,
    params: Value,
    reply: &Reply,
) -> Result<Value> {
    let Options {
        apply,
        threads,
        max_mib,
        progress,
    } = serde_json::from_value(params)?;
    let thread_ids = threads
        .iter()
        .map(|s| ThreadId::from_string(s))
        .collect::<Result<Vec<_>, _>>()?;
    let max_mib_per_second = max_mib.map(|s| s.parse::<u64>()).transpose()?;
    ensure!(
        max_mib_per_second != Some(0),
        "expected a positive throughput limit"
    );
    let config = RolloutConfig {
        codex_home: host.home.clone(),
        sqlite: settings.databases.sqlite.clone(),
        cwd: host.root.clone(),
        model_provider_id: settings.public["provider"]
            .as_str()
            .unwrap_or("openai")
            .to_owned(),
        generate_memories: false,
    };
    let (mode, db) = if apply {
        let db = codex_rollout::state_db::try_init(&config)
            .await
            .context("failed to initialize local thread metadata")?;
        (RolloutMigrationMode::Apply, Some(db))
    } else {
        (RolloutMigrationMode::DryRun, None)
    };
    let store = LocalThreadStore::new(LocalThreadStoreConfig::from_config(&config), db);
    let options = RolloutMigrationOptions {
        mode,
        thread_ids,
        max_mib_per_second,
    };
    let mut last = Instant::now();
    let mut counts = [0_usize; 4];
    let report=store.migrate_rollouts_with_progress(options,|p|{
        if !progress{return;}
        if let Some(status)=p.outcome_status{
            let index=match status{
                RolloutMigrationStatus::Eligible|RolloutMigrationStatus::Migrated=>0,
                RolloutMigrationStatus::AlreadyPaginated=>1,
                RolloutMigrationStatus::SkippedEmpty|RolloutMigrationStatus::SkippedBusy=>2,
                RolloutMigrationStatus::Failed=>3
            };
            counts[index]+=1;
        }
        if p.processed_paths==p.total_paths || p.processed_paths.is_multiple_of(1000) || last.elapsed()>=Duration::from_millis(250){
            last=Instant::now();
            // State and outcomes are returned reliably even if progress was
            // coalesced while the terminal was writing the previous update.
            let _=reply.tx.try_send(json!({"id":reply.id,"event":{"counts":counts,"processed":p.processed_paths,"total":p.total_paths}}));
        }
    }).await?;
    Ok(serde_json::to_value(report)?)
}
