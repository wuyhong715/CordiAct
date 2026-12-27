//! Install archives as inert bytes. Only an explicitly trusted composition
//! may extract an entry point, from that exact digest, into a fresh directory.
use crate::io::{self, name};
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use cordiact_protocol::{Catalog, Package, private_dir, visible};
use flate2::bufread::GzDecoder;
use semver::Version;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha512};
use std::{
    collections::{HashMap, HashSet},
    fs,
    io::Read,
    path::{Path, PathBuf},
    sync::RwLock,
};

const ARCHIVE: u64 = 4 * 1024 * 1024;
const CONTENT: u64 = 12 * 1024 * 1024;
const MAX_PACKAGES: usize = 64;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Manifest {
    api: u16,
    id: String,
    entry: String,
    capabilities: Vec<String>,
    provides: Vec<String>,
    #[serde(default)]
    requires: Vec<String>,
}
struct Parsed {
    package: Package,
    manifest: Manifest,
    module: Vec<u8>,
}

fn list(items: &[String], allowed: &[&str]) -> Result<()> {
    let mut unique = HashSet::new();
    ensure!(
        items
            .iter()
            .all(|x| allowed.contains(&x.as_str()) && unique.insert(x)),
        "清单有重复或不支持的项目"
    );
    Ok(())
}

fn npm_name(n: &str) -> bool {
    let valid = |part: &str| {
        !part.is_empty()
            && !part.starts_with(['.', '_'])
            && part.bytes().all(|b| {
                b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'.' | b'-')
            })
    };
    n.len() <= 160
        && match n.split_once('/') {
            Some((scope, id)) => scope.strip_prefix('@').is_some_and(valid) && valid(id),
            None => valid(n),
        }
}
fn parse(data: &[u8], origin: String) -> Result<Parsed> {
    ensure!(data.len() <= ARCHIVE as usize, "归档超过 4 MiB");
    // Drain through the gzip footer with a hard cap. tar stops at the first
    // zero block and would otherwise miss an invalid checksum or extra member.
    let mut decoder = GzDecoder::new(data);
    let mut decoded = Vec::new();
    decoder
        .by_ref()
        .take(CONTENT + 1)
        .read_to_end(&mut decoded)?;
    ensure!(
        decoded.len() <= CONTENT as usize
            && decoded.len().is_multiple_of(512)
            && decoder.into_inner().is_empty(),
        "压缩归档不完整、过大或含多余数据"
    );
    let mut archive = tar::Archive::new(decoded.as_slice());
    let mut files = HashMap::new();
    let mut total = 0;
    for entry in archive.entries()? {
        let mut e = entry?;
        ensure!(e.header().entry_type().is_file(), "插件只允许普通文件");
        let path = String::from_utf8(e.path_bytes().to_vec())?;
        let file = path
            .strip_prefix("package/")
            .context("请使用 npm 格式归档")?
            .to_owned();
        let cap = match file.as_str() {
            "package.json" | "cordiact.json" => 64 * 1024,
            "plugin.mjs" => 8 * 1024 * 1024,
            "LICENSE" | "NOTICE" | "README.md" | "plugin.mjs.LEGAL.txt" => 1024 * 1024,
            _ => anyhow::bail!("插件含不支持的文件或路径"),
        };
        ensure!(
            e.size() <= cap && !files.contains_key(&file),
            "插件条目过大或重复"
        );
        total += e.size();
        ensure!(total < CONTENT - 16384, "归档内容过大");
        let mut bytes = vec![];
        e.read_to_end(&mut bytes)?;
        ensure!(
            bytes.len() as u64 == e.size() && !bytes.contains(&0),
            "条目不完整或含二进制内容"
        );
        std::str::from_utf8(&bytes)?;
        files.insert(file, bytes);
    }
    let rest = archive.into_inner();
    ensure!(
        rest.len() >= 512 && rest.iter().all(|&b| b == 0),
        "插件归档末尾无效"
    );
    let pkg: Value =
        serde_json::from_slice(files.get("package.json").context("缺少 package.json")?)?;
    ensure!(
        pkg["type"] == "module" && pkg["cordiact"] == "cordiact.json",
        "需要 ESM 和独立插件清单"
    );
    for key in [
        "scripts",
        "dependencies",
        "optionalDependencies",
        "peerDependencies",
        "bundledDependencies",
        "bundleDependencies",
        "bin",
    ] {
        ensure!(
            pkg.get(key)
                .is_none_or(|v| v.as_object().is_some_and(|m| m.is_empty())),
            "归档必须自包含，禁止安装脚本和运行时依赖"
        );
    }
    let n = pkg["name"].as_str().context("包名缺失")?;
    ensure!(npm_name(n), "无效 npm 包名");
    let version = pkg["version"].as_str().context("缺少版本")?;
    ensure!(
        version.len() < 64 && Version::parse(version).is_ok(),
        "需要确切的 SemVer 版本"
    );
    ensure!(
        files.get("LICENSE").is_some_and(|b| !b.is_empty()),
        "缺少 LICENSE"
    );
    let manifest: Manifest =
        serde_json::from_slice(files.get("cordiact.json").context("缺少 cordiact.json")?)?;
    ensure!(
        manifest.api == 1 && name(&manifest.id) && manifest.entry == "plugin.mjs",
        "不支持此插件 API、ID 或入口"
    );
    list(
        &manifest.capabilities,
        &["read", "write", "command", "model", "mcp", "memory", "team"],
    )?;
    for v in [&manifest.provides, &manifest.requires] {
        list(v, &["loop", "context", "model", "memory", "team"])?;
    }
    for service in ["memory", "team"] {
        if manifest.provides.iter().any(|p| p == service) {
            ensure!(
                manifest.capabilities.iter().any(|c| c == service),
                "提供 {service} 服务须声明同名能力"
            );
        }
    }
    let module = files.remove("plugin.mjs").context("缺少 plugin.mjs")?;
    ensure!(!module.is_empty(), "空插件");
    Ok(Parsed {
        package: Package {
            id: manifest.id.clone(),
            version: version.into(),
            name: n.into(),
            digest: io::hash(data),
            origin,
            capabilities: manifest.capabilities.clone(),
            provides: manifest.provides.clone(),
        },
        manifest,
        module,
    })
}
fn local(path: &Path) -> Result<Vec<u8>> {
    let mut buf = vec![];
    let info = path.symlink_metadata()?;
    ensure!(
        info.is_file() && info.len() <= ARCHIVE,
        "仅支持 4 MiB 以内的 npm 归档"
    );
    fs::File::open(path)?
        .take(ARCHIVE + 1)
        .read_to_end(&mut buf)?;
    Ok(buf)
}

async fn npm(spec: &str) -> Result<(Vec<u8>, String, String)> {
    let (n, v) = spec.rsplit_once('@').context("需要 npm:包名@确切版本")?;
    ensure!(
        npm_name(n) && v.len() < 64 && Version::parse(v).is_ok(),
        "需要 npm:包名@确切版本"
    );
    let client = io::http()?;
    let url = format!("https://registry.npmjs.org/{}/{v}", n.replace('/', "%2F"));
    let meta = io::json(client.get(url).send().await?).await?;
    ensure!(
        meta["name"] == n && meta["version"] == v,
        "注册源返回了其他包或版本"
    );
    let dist = &meta["dist"];
    let tarball = reqwest::Url::parse(dist["tarball"].as_str().context("缺少下载地址")?)?;
    ensure!(
        tarball.scheme() == "https"
            && tarball.host_str() == Some("registry.npmjs.org")
            && tarball.port().is_none()
            && tarball.username().is_empty()
            && tarball.password().is_none()
            && tarball.query().is_none()
            && tarball.fragment().is_none(),
        "注册源地址不匹配"
    );
    let expected = dist["integrity"]
        .as_str()
        .and_then(|s| s.strip_prefix("sha512-"))
        .context("缺少 SHA-512 完整性信息")?;
    let data = io::body(client.get(tarball).send().await?, ARCHIVE as usize).await?;
    ensure!(
        STANDARD.encode(Sha512::digest(&data)) == expected,
        "插件完整性校验失败"
    );
    Ok((data, n.into(), v.into()))
}
pub struct Packages {
    dir: PathBuf,
    index: RwLock<Vec<Package>>,
}
pub struct Extensions {
    pub values: Vec<Value>,
    pub grants: Option<HashSet<String>>,
    pub paths: Vec<PathBuf>,
    _dir: tempfile::TempDir,
}
impl Extensions {
    pub fn permits(&self, cap: &str) -> bool {
        self.grants.as_ref().is_none_or(|g| g.contains(cap))
    }
}
impl Packages {
    pub fn open(root: &Path) -> Result<Self> {
        let dir = root.join("packages");
        private_dir(&dir)?;
        let mut index = vec![];
        for entry in fs::read_dir(&dir)? {
            let p = entry?.path();
            if p.extension().is_none_or(|e| e != "json") {
                continue;
            }
            let package: Package = serde_json::from_slice(&local(&p)?)?;
            if package.digest.len() == 64
                && package.digest.bytes().all(|c| c.is_ascii_hexdigit())
                && package.origin.len() <= 256
                && name(&package.id)
            {
                index.push(package);
            }
            ensure!(index.len() <= MAX_PACKAGES, "插件数超出上限");
        }
        index.sort_by_key(Package::key);
        Ok(Self {
            dir,
            index: RwLock::new(index),
        })
    }
    pub fn installed(&self) -> Vec<Package> {
        self.index.read().unwrap().clone()
    }
    pub async fn install(&self, source: &str) -> Result<Package> {
        let (data, origin, expected) = if let Some(spec) = source.strip_prefix("npm:") {
            let (data, n, v) = npm(spec).await?;
            (data, source.into(), Some((n, v)))
        } else {
            let path = PathBuf::from(source);
            ensure!(path.is_absolute(), "本地插件路径必须为绝对路径");
            let filename = visible(path.file_name().and_then(|v| v.to_str()).unwrap_or("local"));
            ensure!(
                filename.len() <= 248 && !filename.contains('\n'),
                "无效文件名"
            );
            (local(&path)?, format!("local:{filename}"), None)
        };
        let Parsed { package, .. } = parse(&data, origin)?;
        if let Some((n, v)) = expected {
            ensure!(
                package.name == n && package.version == v,
                "归档与注册信息不匹配"
            );
        }
        let mut index = self.index.write().unwrap();
        if let Some(prev) = index.iter().find(|p| p.key() == package.key()) {
            ensure!(prev.digest == package.digest, "摘要前缀冲突");
            return Ok(prev.clone());
        }
        ensure!(index.len() < MAX_PACKAGES, "已达到插件上限");
        io::atomic(&self.dir.join(format!("{}.tgz", package.digest)), &data)?;
        io::atomic(
            &self.dir.join(format!("{}.json", package.digest)),
            &serde_json::to_vec(&package)?,
        )?;
        index.push(package.clone());
        index.sort_by_key(Package::key);
        Ok(package)
    }
    pub fn prepare(&self, keys: &[String]) -> Result<Extensions> {
        ensure!(keys.len() <= 8, "同一组合至多 8 个外部包");
        let installed = self.installed();
        let dir = tempfile::Builder::new()
            .prefix("run-")
            .tempdir_in(&self.dir)?;
        let mut values = vec![];
        let mut paths = vec![];
        let mut grants = None::<HashSet<String>>;
        for key in keys {
            let package = installed
                .iter()
                .find(|p| &p.key() == key)
                .context("找不到已安装的插件")?;
            let data = local(&self.dir.join(format!("{}.tgz", package.digest)))?;
            let parsed = parse(&data, package.origin.clone())?;
            ensure!(
                parsed.package.digest == package.digest && parsed.package.key() == *key,
                "插件内容已变更，请重新安装并核对摘要"
            );
            let path = dir.path().join(format!("{}.mjs", parsed.manifest.id));
            ensure!(!path.exists(), "组合里有重复插件 ID");
            io::atomic(&path, &parsed.module)?;
            let caps: HashSet<String> = parsed.manifest.capabilities.iter().cloned().collect();
            // Shared JS globals mean that the strictest combination wins.
            grants = Some(match grants {
                None => caps,
                Some(old) => old.intersection(&caps).cloned().collect(),
            });
            values.push(json!({"manifest":parsed.manifest,"path":path}));
            paths.push(path);
        }
        Ok(Extensions {
            values,
            grants,
            paths,
            _dir: dir,
        })
    }
}

pub fn validate(catalog: &Catalog) -> Result<()> {
    let reserved = [
        "board",
        "account",
        "login",
        "logout",
        "login-cancel",
        "login-link",
        "model",
        "models",
        "usage",
        "help",
        "plugins",
        "status",
        "exit",
        "quit",
        "takeover",
        "cancel",
        "permissions",
        "reviewer",
        "sandbox",
        "plan",
        "set-plan",
        "edit-plan",
        "clear-plan",
        "code",
        "resume",
        "history",
        "reload",
        "disable",
        "enable",
        "install",
        "rollback",
        "no-loop",
        "mcp",
        "mcp-stop",
        "cordihost",
        "q",
        "diff",
        "open",
    ];
    let mut ids = HashSet::new();
    ensure!(
        catalog.actions.len() <= 64 && serde_json::to_vec(catalog)?.len() <= 32768,
        "插件目录过大"
    );
    for a in &catalog.actions {
        ensure!(
            name(&a.id) && ids.insert(&a.id) && !reserved.contains(&a.id.as_str()),
            "插件动作无效、重复或保留"
        );
        for s in [&a.title, &a.description] {
            ensure!(
                s.len() <= 384 && visible(s) == *s && !s.contains('\n'),
                "动作标题或说明无效"
            );
        }
    }
    list(
        &catalog.services,
        &["loop", "model", "context", "memory", "team"],
    )?;
    for v in [&catalog.plugins, &catalog.tools] {
        let mut ids = HashSet::new();
        ensure!(
            v.len() <= 64 && v.iter().all(|n| name(n) && ids.insert(n)),
            "服务目录无效或有重复"
        );
    }
    Ok(())
}
