//! Official builds keep themselves up to date. The newest release is downloaded to
//! `<data_dir>/update/`, tried on a copy of the database and started in place of this program, in
//! the same process, so it works in a container and without one. If it does not run, the server
//! goes back to the version it came from.

use crate::AppState;
use crate::config::Config;
use crate::db::make_private;
use crate::library::now_unix;
use crate::routes::stats::is_anyone_listening;
use anyhow::{Context, bail, ensure};
use axum::body::{Body, Bytes, HttpBody};
use axum::extract::Request;
use axum::middleware::Next;
use axum::response::Response;
use http_body::{Frame, SizeHint};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::process::Command;
use std::sync::{Arc, Mutex, PoisonError};
use std::task::{self, Poll};
use std::time::{Duration, Instant};
use tokio::sync::Notify;

/// The latest release as the GitHub API describes it, or a list with the newest one first, which
/// test versions use. Set by the release workflow: a server someone built from source is never
/// replaced.
fn feed() -> Option<&'static str> {
    option_env!("ONRITSU_UPDATES_FROM").filter(|url| !url.is_empty())
}

const RUNNING: &str = env!("CARGO_PKG_VERSION");
const PROGRAM: &str = "onritsu-server";
/// Set for a downloaded version: the program to go back to.
const STARTED_FROM: &str = "ONRITSU_STARTED_FROM";

const FIRST_CHECK: Duration = Duration::from_secs(60);
const CHECK_EVERY: Duration = Duration::from_secs(6 * 3600);
/// So long no song, download, upload or import may have been on its way before a restart.
const QUIET: Duration = Duration::from_secs(10 * 60);
/// A new version that ran for so long works.
const PROVEN_AFTER: Duration = Duration::from_secs(20);
/// So often a new version may stop before that.
const MAX_STARTS: u32 = 3;
const MAX_ARCHIVE: u64 = 300 * 1024 * 1024;

#[derive(Clone, Default)]
pub struct Updates {
    waiting: Arc<Mutex<Option<String>>>,
    last_use: Arc<Mutex<Option<Instant>>>,
    restart: Arc<Notify>,
}

impl Updates {
    /// A newer version that does not run yet.
    pub fn waiting(&self) -> Option<String> {
        self.waiting.lock().unwrap_or_else(PoisonError::into_inner).clone()
    }

    fn set_waiting(&self, version: Option<String>) {
        *self.waiting.lock().unwrap_or_else(PoisonError::into_inner) = version;
    }

    fn note(&self) {
        *self.last_use.lock().unwrap_or_else(PoisonError::into_inner) = Some(Instant::now());
    }

    /// Notes requests that a restart would disturb, as long as they send or receive something.
    pub async fn watch(self, req: Request, next: Next) -> Response {
        let path = req.uri().path();
        if !["stream", "/file", "upload", "import", "download"].iter().any(|part| path.contains(part)) {
            return next.run(req).await;
        }
        self.note();
        let req = req.map(|body| Body::new(Watched { body, updates: self.clone() }));
        next.run(req).await.map(|body| Body::new(Watched { body, updates: self }))
    }

    fn is_quiet(&self) -> bool {
        self.last_use.lock().unwrap_or_else(PoisonError::into_inner).is_none_or(|at| at.elapsed() >= QUIET)
    }

    /// Resolves when the server should stop to continue as a newer version.
    pub async fn restart_wanted(&self) {
        self.restart.notified().await;
    }
}

/// A body that notes every part of it that passes.
struct Watched {
    body: Body,
    updates: Updates,
}

impl HttpBody for Watched {
    type Data = Bytes;
    type Error = axum::Error;

    fn poll_frame(mut self: Pin<&mut Self>, cx: &mut task::Context<'_>) -> Poll<Option<Result<Frame<Bytes>, axum::Error>>> {
        let frame = Pin::new(&mut self.body).poll_frame(cx);
        if frame.is_ready() {
            self.updates.note();
        }
        frame
    }

    fn is_end_stream(&self) -> bool {
        self.body.is_end_stream()
    }

    fn size_hint(&self) -> SizeHint {
        self.body.size_hint()
    }
}

#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
struct Installed {
    version: String,
    starts: u32,
    works: bool,
}

/// `update/state.json`
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
struct State {
    installed: Option<Installed>,
    /// The version that worked before it.
    previous: Option<String>,
    /// Did not run here and is not tried again.
    refused: Option<String>,
}

impl State {
    fn read(dir: &Path) -> Self {
        std::fs::read(dir.join("state.json")).ok().and_then(|raw| serde_json::from_slice(&raw).ok()).unwrap_or_default()
    }

    fn write(&self, dir: &Path) -> anyhow::Result<()> {
        let new = dir.join("state.new");
        let mut file = std::fs::File::create(&new)?;
        file.write_all(&serde_json::to_vec(self)?)?;
        file.sync_all()?;
        Ok(std::fs::rename(new, dir.join("state.json"))?)
    }

    /// Goes back to the version before.
    fn give_up(mut self, dir: &Path) -> anyhow::Result<()> {
        self.refused = self.installed.take().map(|i| i.version);
        self.installed = self.previous.take().map(|version| Installed { version, starts: 0, works: true });
        self.write(dir)?;
        remove_others(dir, self.installed.as_ref().map(|i| i.version.as_str()));
        Ok(())
    }
}

/// Says nothing about the new version, so it is tried again later.
fn is_disk_full(err: &anyhow::Error) -> bool {
    // SQLite, this program and the new one each have their own words for it.
    let text = format!("{err:#}");
    ["disk is full", "No space left", "quota exceeded"].iter().any(|t| text.contains(t))
}

fn update_dir(config: &Config) -> PathBuf {
    config.data_dir.join("update")
}

fn program(dir: &Path, version: &str) -> PathBuf {
    dir.join(version).join(PROGRAM)
}

fn backup(dir: &Path, version: &str) -> PathBuf {
    dir.join(format!("before-{version}.db"))
}

/// Sorts versions, the way `scripts/release-version.py` writes them.
fn order(version: &str) -> Option<(u32, u32, u32, u32, u32)> {
    let (numbers, stage) = version.split_once('-').map_or((version, None), |(n, s)| (n, Some(s)));
    let mut parts = numbers.split('.').map(|n| n.parse::<u32>().ok());
    let (major, minor, patch) = (parts.next()??, parts.next()??, parts.next()??);
    if parts.next().is_some() {
        return None;
    }
    let (stage, number) = match stage.map(|s| s.split_once('.')) {
        None => (3, 0),
        Some(Some(("alpha", n))) => (0, n.parse().ok()?),
        Some(Some(("beta", n))) => (1, n.parse().ok()?),
        Some(Some(("rc", n))) => (2, n.parse().ok()?),
        Some(_) => return None,
    };
    Some((major, minor, patch, stage, number))
}

fn is_newer(version: &str, than: &str) -> bool {
    matches!((order(version), order(than)), (Some(a), Some(b)) if a > b)
}

/// Whether this is a downloaded version that was started by an older one.
fn was_started_by_another() -> bool {
    std::env::var_os(STARTED_FROM).is_some()
}

/// Whether this program passes on to downloaded versions.
fn is_first(config: &Config) -> bool {
    feed().is_some() && config.auto_update && !was_started_by_another()
}

/// Continues as the downloaded version if there is a newer one that works. Called before anything
/// is opened. Returns if this is the version to run.
pub fn enter(config: &Config) {
    if !is_first(config) {
        return;
    }
    let dir = update_dir(config);
    if let Err(err) = start_newest(&dir, &config.db_path()) {
        tracing::error!("Update was not started: {err:#}");
    }
}

/// Runs a command in the version that the server runs as. The database may be too new for this one.
/// Returns if this is the version to run.
pub fn enter_command(config: &Config, args: &[String]) {
    let dir = update_dir(config);
    if is_first(config)
        && let Some(version) = active(&dir, RUNNING)
    {
        let err = start(&dir, &version, args);
        tracing::error!("Version {version} could not be started: {err}");
    }
}

fn start_newest(dir: &Path, db: &Path) -> anyhow::Result<()> {
    loop {
        let chosen = choose(dir, db, RUNNING).unwrap_or_else(|err| {
            tracing::error!("Update was not started: {err:#}");
            active(dir, RUNNING)
        });
        let Some(version) = chosen else { return Ok(()) };
        let err = start(dir, &version, &[]);
        tracing::error!("Version {version} could not be started: {err}");
        State::read(dir).give_up(dir)?;
    }
}

/// Only returns if it did not work.
fn start(dir: &Path, version: &str, args: &[String]) -> std::io::Error {
    let from = std::env::current_exe().unwrap_or_else(|_| PROGRAM.into());
    run_in_place(Command::new(program(dir, version)).args(args).env(STARTED_FROM, from))
}

/// Stops this process and starts the program it came from, which finds the new version.
pub fn restart() -> std::io::Error {
    let program = std::env::var_os(STARTED_FROM).map(PathBuf::from).or_else(|| std::env::current_exe().ok());
    run_in_place(Command::new(program.unwrap_or_else(|| PROGRAM.into())).env_remove(STARTED_FROM))
}

/// Only returns if it did not work.
#[cfg(unix)]
fn run_in_place(command: &mut Command) -> std::io::Error {
    std::os::unix::process::CommandExt::exec(command)
}

#[cfg(not(unix))]
fn run_in_place(_: &mut Command) -> std::io::Error {
    std::io::ErrorKind::Unsupported.into()
}

fn make_executable(file: &std::fs::File) -> std::io::Result<()> {
    #[cfg(unix)]
    file.set_permissions(std::os::unix::fs::PermissionsExt::from_mode(0o755))?;
    file.sync_all()
}

/// The downloaded version that had the database last, if it is newer than `running`.
fn active(dir: &Path, running: &str) -> Option<String> {
    let State { installed, previous, .. } = State::read(dir);
    let version = installed.filter(|i| i.works || i.starts > 0).map(|i| i.version).or(previous)?;
    (is_newer(&version, running) && program(dir, &version).is_file()).then_some(version)
}

/// The downloaded version to run instead of `running`.
fn choose(dir: &Path, db: &Path, running: &str) -> anyhow::Result<Option<String>> {
    let mut state = State::read(dir);
    let Some(ref mut installed) = state.installed else { return Ok(None) };
    let version = installed.version.clone();
    if !is_newer(&version, running) || !program(dir, &version).is_file() {
        // This program was replaced by hand.
        State { refused: state.refused, ..State::default() }.write(dir)?;
        remove_others(dir, None);
        return Ok(None);
    }
    if !installed.works {
        if installed.starts >= MAX_STARTS {
            tracing::error!("Version {version} did not run, going back to the one before");
            restore(&backup(dir, &version), db)?;
            state.give_up(dir)?;
            return choose(dir, db, running);
        }
        if installed.starts == 0 {
            // The new version may change the database in a way this one cannot read.
            copy_database(db, &backup(dir, &version)).context("no copy of the database")?;
        }
        installed.starts += 1;
        state.write(dir)?;
    }
    Ok(Some(version))
}

fn copy_database(from: &Path, to: &Path) -> anyhow::Result<()> {
    let _ = std::fs::remove_file(to);
    make_private(to)?;
    let conn = Connection::open(from)?;
    conn.pragma_update(None, "busy_timeout", 5000)?;
    conn.execute("VACUUM INTO ?1", [to.to_str().context("path is not UTF-8")?])?;
    Ok(())
}

fn restore(backup: &Path, db: &Path) -> anyhow::Result<()> {
    if !backup.is_file() {
        return Ok(()); // It came back already, but the server was stopped before it was noted.
    }
    for ending in ["-wal", "-shm"] {
        let mut path = db.as_os_str().to_owned();
        path.push(ending);
        match std::fs::remove_file(&path) {
            Err(err) if err.kind() != std::io::ErrorKind::NotFound => return Err(err.into()),
            _ => {}
        }
    }
    Ok(std::fs::rename(backup, db)?)
}

/// Deletes downloaded versions and copies of the database, except those of `keep`.
fn remove_others(dir: &Path, keep: Option<&str>) {
    let kept = keep.map(|v| [v.to_string(), format!("before-{v}.db")]).unwrap_or_default();
    for entry in std::fs::read_dir(dir).into_iter().flatten().flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name == "state.json" || kept.contains(&name) {
            continue;
        }
        let path = entry.path();
        let _ = if path.is_dir() { std::fs::remove_dir_all(path) } else { std::fs::remove_file(path) };
    }
}

/// Looks for new versions as long as the server runs.
pub fn spawn_updater(state: &AppState) {
    let Some(feed) = feed() else { return };
    if !state.config.auto_update {
        return;
    }
    let (dir, db_path) = (update_dir(&state.config), state.config.db_path());
    let (db, updates) = (state.db.clone(), state.updates.clone());
    let first_check = first_check(&dir, RUNNING);
    tokio::spawn(async move {
        tokio::time::sleep(PROVEN_AFTER).await;
        if was_started_by_another() {
            prove(&dir);
        }
        tokio::time::sleep(first_check - PROVEN_AFTER).await;
        loop {
            match install(feed, &dir, &db_path, RUNNING, &updates).await {
                Ok(Some(version)) => {
                    tracing::info!("Version {version} is ready, the server restarts when nobody uses it");
                    // Players load ahead, so a long song can play without a request.
                    while !updates.is_quiet() || db.with_conn(|c| is_anyone_listening(c, now_unix())).unwrap_or(false) {
                        tokio::time::sleep(Duration::from_secs(30)).await;
                    }
                    updates.restart.notify_one();
                    return;
                }
                Ok(None) => {}
                Err(err) => tracing::warn!("No update: {err:#}"),
            }
            let spread = Duration::from_secs(rand::random::<u64>() % 3600);
            tokio::time::sleep(CHECK_EVERY + spread).await;
        }
    });
}

/// A version that is ready but does not run could not be started just now, because the disk is full
/// for example. Another restart right away would not help.
fn first_check(dir: &Path, running: &str) -> Duration {
    match State::read(dir).installed {
        Some(installed) if is_newer(&installed.version, running) => CHECK_EVERY,
        _ => FIRST_CHECK,
    }
}

fn prove(dir: &Path) {
    let mut state = State::read(dir);
    if let Some(ref mut installed) = state.installed
        && !installed.works
    {
        installed.works = true;
        let version = installed.version.clone();
        state.previous = None;
        tracing::info!("Updated to version {version}");
        if let Err(err) = state.write(dir) {
            tracing::error!("cannot write to {}: {err:#}", dir.display());
        }
        remove_others(dir, Some(&version));
    }
}

#[derive(Deserialize)]
struct Release {
    tag_name: String,
    assets: Vec<Asset>,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum Feed {
    List(Vec<Release>),
    Latest(Release),
}

#[derive(Deserialize)]
struct Asset {
    name: String,
    browser_download_url: String,
}

impl Release {
    fn url(&self, name: &str) -> anyhow::Result<&str> {
        let asset = self.assets.iter().find(|a| a.name == name);
        Ok(&asset.with_context(|| format!("release {} has no {name}", self.tag_name))?.browser_download_url)
    }
}

/// Downloads and tries the latest release. Returns its version if it should run in place of `running`.
async fn install(feed: &str, dir: &Path, db: &Path, running: &str, updates: &Updates) -> anyhow::Result<Option<String>> {
    let client = reqwest::Client::builder()
        .user_agent(PROGRAM)
        .connect_timeout(Duration::from_secs(20))
        .read_timeout(Duration::from_secs(60))
        .build()?;
    let newest = match client.get(feed).send().await?.error_for_status()?.json().await? {
        Feed::List(releases) => releases.into_iter().next(),
        Feed::Latest(release) => Some(release),
    };
    let Some(release) = newest else {
        updates.set_waiting(None);
        return Ok(None);
    };
    let version = release.tag_name.strip_prefix('v').unwrap_or(&release.tag_name).to_string();
    if !is_newer(&version, running) {
        updates.set_waiting(None);
        return Ok(None);
    }
    updates.set_waiting(Some(version.clone()));
    let state = State::read(dir);
    if state.refused.as_ref() == Some(&version) {
        return Ok(None);
    }
    if state.installed.as_ref().is_some_and(|i| i.version == version) && program(dir, &version).is_file() {
        return Ok(Some(version));
    }
    // One that never worked is not what to go back to.
    let working = state.installed.filter(|i| i.works).map(|i| i.version).or(state.previous);

    let arch = if cfg!(target_arch = "aarch64") { "arm64" } else { std::env::consts::ARCH };
    let name = format!("{PROGRAM}-{version}-linux-{arch}.tar.gz");
    let sums = client.get(release.url("SHA256SUMS")?).send().await?.error_for_status()?.text().await?;
    let expected = sums
        .lines()
        .filter_map(|line| line.split_once("  "))
        .find_map(|(sum, file)| (file == name).then_some(sum))
        .with_context(|| format!("no checksum for {name}"))?;

    std::fs::create_dir_all(dir)?;
    let before = State {
        installed: working.clone().map(|version| Installed { version, starts: 0, works: true }),
        previous: None,
        refused: state.refused,
    };
    before.write(dir)?;
    remove_others(dir, working.as_deref());
    let archive = dir.join("download.tar.gz");
    if let Err(err) = download(&client, release.url(&name)?, &archive, expected).await {
        // A full disk stays full otherwise.
        let _ = std::fs::remove_file(&archive);
        return Err(err);
    }
    let (dir, db, new) = (dir.to_path_buf(), db.to_path_buf(), version.clone());
    tokio::task::spawn_blocking(move || {
        let tried = unpack(&archive, &dir, &new).and_then(|()| try_out(&dir, &db, &new));
        let _ = std::fs::remove_file(&archive);
        if let Err(err) = tried {
            remove_others(&dir, working.as_deref());
            if is_disk_full(&err) {
                return Err(err);
            }
            State { refused: Some(new.clone()), ..before }.write(&dir)?;
            return Err(err.context(format!("version {new} does not run here")));
        }
        State { installed: Some(Installed { version: new, starts: 0, works: false }), previous: working, refused: None }.write(&dir)
    })
    .await??;
    Ok(Some(version))
}

async fn download(client: &reqwest::Client, url: &str, to: &Path, expected: &str) -> anyhow::Result<()> {
    let mut res = client.get(url).send().await?.error_for_status()?;
    let mut file = std::fs::File::create(to)?;
    let (mut sum, mut size) = (Sha256::new(), 0);
    while let Some(chunk) = res.chunk().await? {
        size += chunk.len() as u64;
        ensure!(size <= MAX_ARCHIVE, "download is too large");
        sum.update(&chunk);
        file.write_all(&chunk)?;
    }
    file.sync_all()?;
    ensure!(hex::encode(sum.finalize()) == expected, "download is damaged");
    Ok(())
}

/// Takes only the program out of the archive.
fn unpack(archive: &Path, dir: &Path, version: &str) -> anyhow::Result<()> {
    let mut archive = tar::Archive::new(flate2::read::GzDecoder::new(std::fs::File::open(archive)?));
    for entry in archive.entries()? {
        let mut entry = entry?;
        if entry.header().entry_type().is_file() && entry.path()?.file_name().is_some_and(|n| n == PROGRAM) {
            let target = program(dir, version);
            std::fs::create_dir_all(target.parent().unwrap_or(dir))?;
            let mut file = std::fs::File::create(&target)?;
            std::io::copy(&mut entry, &mut file)?;
            return Ok(make_executable(&file)?);
        }
    }
    bail!("no {PROGRAM} in it")
}

/// Lets the new version open a copy of the database, while this one goes on.
fn try_out(dir: &Path, db: &Path, version: &str) -> anyhow::Result<()> {
    let copy = dir.join("try.db");
    copy_database(db, &copy)?;
    let run = |args: &[&str]| -> anyhow::Result<String> {
        let out = Command::new(program(dir, version)).args(args).output()?;
        ensure!(out.status.success(), "{}: {}", args[0], String::from_utf8_lossy(&out.stderr).trim());
        Ok(String::from_utf8_lossy(&out.stdout).trim().to_string())
    };
    let answer = run(&["version"])?;
    ensure!(answer == format!("{PROGRAM} {version}"), "it says it is {answer}");
    run(&["check-database", copy.to_str().context("path is not UTF-8")?])?;
    for ending in ["", "-wal", "-shm"] {
        let _ = std::fs::remove_file(dir.join(format!("try.db{ending}")));
    }
    Ok(())
}

// The versions in here are shell scripts.
#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use crate::db::Database;
    use axum::Router;
    use axum::routing::get;
    use tempfile::{TempDir, tempdir};
    use tower::ServiceExt;

    /// A release with a shell script as the program.
    async fn release(version: &str, script: &str, damaged: bool) -> String {
        let mut tar = tar::Builder::new(flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast()));
        for (name, content) in [("README.md", "text"), (PROGRAM, script)] {
            let mut header = tar::Header::new_gnu();
            header.set_size(content.len() as u64);
            header.set_mode(0o644);
            tar.append_data(&mut header, format!("{PROGRAM}-{version}/{name}"), content.as_bytes()).unwrap();
        }
        let archive = tar.into_inner().unwrap().finish().unwrap();
        let arch = if cfg!(target_arch = "aarch64") { "arm64" } else { "x86_64" };
        let name = format!("{PROGRAM}-{version}-linux-{arch}.tar.gz");
        let sum = if damaged { "0".repeat(64) } else { hex::encode(Sha256::digest(&archive)) };
        let sums = format!("{}  other.apk\n{sum}  {name}\n", "1".repeat(64));

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let latest = serde_json::json!({ "tag_name": format!("v{version}"), "assets": [
            { "name": "SHA256SUMS", "browser_download_url": format!("{base}/sums") },
            { "name": name, "browser_download_url": format!("{base}/archive") },
        ]});
        let list = serde_json::json!([latest, { "tag_name": "v9.9.9", "assets": [] }]);
        let app = Router::new()
            .route("/latest", get(move || async move { axum::Json(latest) }))
            .route("/list", get(move || async move { axum::Json(list) }))
            .route("/empty", get(async || axum::Json(serde_json::json!([]))))
            .route("/sums", get(move || async move { sums }))
            .route("/archive", get(move || async move { archive }));
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        format!("{base}/latest")
    }

    fn script(version: &str) -> String {
        format!("#!/bin/sh\n[ \"$1\" = version ] && echo '{PROGRAM} {version}'\n[ \"$1\" != check-database ] || [ -f \"$2\" ]\n")
    }

    fn server() -> (TempDir, PathBuf, PathBuf) {
        let data = tempdir().unwrap();
        let db = data.path().join("onritsu.db");
        Database::open(&db).unwrap();
        let dir = data.path().join("update");
        (data, dir, db)
    }

    fn mark(db: &Path, value: &str) {
        Connection::open(db).unwrap().execute("INSERT OR REPLACE INTO schema_meta VALUES ('mark', ?1)", [value]).unwrap();
    }

    fn marked(db: &Path) -> String {
        Connection::open(db).unwrap().query_row("SELECT value FROM schema_meta WHERE key = 'mark'", [], |r| r.get(0)).unwrap()
    }

    #[test]
    fn versions_are_in_the_order_of_the_releases() {
        let sorted = ["0.9.9", "1.0.0-alpha.2", "1.0.0-beta.1", "1.0.0-rc.1", "1.0.0-rc.12", "1.0.0", "1.0.1", "1.2.0", "1.10.0"];
        for pair in sorted.windows(2) {
            assert!(is_newer(pair[1], pair[0]) && !is_newer(pair[0], pair[1]), "{pair:?}");
        }
        for odd in ["", "1", "1.2", "1.2.3.4", "1.2.x", "1.2.3-dev", "../1.2.3"] {
            assert!(!is_newer(odd, "0.0.1"), "{odd}");
        }
        assert!(order(RUNNING).is_some());
    }

    #[tokio::test]
    async fn a_new_version_is_downloaded_tried_and_chosen() {
        let (_data, dir, db) = server();
        let updates = Updates::default();
        let feed = release("1.1.0", &script("1.1.0"), false).await;
        assert_eq!(install(&feed, &dir, &db, "1.1.0", &updates).await.unwrap(), None);
        assert_eq!(updates.waiting(), None);
        assert_eq!(install(&feed, &dir, &db, "1.0.0", &updates).await.unwrap().as_deref(), Some("1.1.0"));
        assert_eq!(updates.waiting().as_deref(), Some("1.1.0"));
        assert!(!dir.join("try.db").exists() && !dir.join("download.tar.gz").exists());

        mark(&db, "old");
        assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some("1.1.0"));
        assert_eq!(marked(&backup(&dir, "1.1.0")), "old");
        prove(&dir);
        // A version that worked once is not given up, however often it is started.
        for _ in 0..5 {
            assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some("1.1.0"));
        }
        // The program itself was replaced by a newer one.
        assert_eq!(choose(&dir, &db, "1.2.0").unwrap(), None);
        assert!(!dir.join("1.1.0").exists());
        assert_eq!(State::read(&dir), State::default());
    }

    #[tokio::test]
    async fn a_version_that_stops_again_and_again_is_given_up_and_the_database_comes_back() {
        let (_data, dir, db) = server();
        let updates = Updates::default();
        let feed = release("1.1.0", &script("1.1.0"), false).await;
        install(&feed, &dir, &db, "1.0.0", &updates).await.unwrap();
        mark(&db, "old");
        for _ in 0..MAX_STARTS {
            assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some("1.1.0"));
            mark(&db, "changed by 1.1.0");
        }
        assert_eq!(choose(&dir, &db, "1.0.0").unwrap(), None);
        assert_eq!(marked(&db), "old");
        assert_eq!(install(&feed, &dir, &db, "1.0.0", &updates).await.unwrap(), None);
        assert_eq!(updates.waiting().as_deref(), Some("1.1.0"));
        let next = release("1.1.1", &script("1.1.1"), false).await;
        assert_eq!(install(&next, &dir, &db, "1.0.0", &updates).await.unwrap().as_deref(), Some("1.1.1"));
        assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some("1.1.1"));
        prove(&dir);

        // The version before is now a downloaded one too.
        for (version, does_run) in [("1.2.0", true), ("1.3.0", false)] {
            let script = if does_run { script(version) } else { "#!/bin/sh\nexit 1\n".into() };
            let feed = release(version, &script, false).await;
            assert_eq!(install(&feed, &dir, &db, "1.1.1", &updates).await.is_ok(), does_run);
            if does_run {
                for _ in 0..MAX_STARTS {
                    assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some(version));
                }
            }
            assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some("1.1.1"), "{version}");
            assert!(program(&dir, "1.1.1").is_file() && !program(&dir, version).exists());
        }
    }

    #[tokio::test]
    async fn what_does_not_run_or_is_damaged_is_never_chosen() {
        let (_data, dir, db) = server();
        let updates = Updates::default();
        let damaged = release("1.1.0", &script("1.1.0"), true).await;
        assert!(install(&damaged, &dir, &db, "1.0.0", &updates).await.unwrap_err().to_string().contains("damaged"));
        // A broken download is tried again later.
        assert_eq!(State::read(&dir).refused, None);
        assert!(!dir.join("download.tar.gz").exists());

        for (version, script) in [("1.1.1", script("1.0.9")), ("1.1.2", "#!/bin/sh\n[ \"$1\" = version ] && echo 'onritsu-server 1.1.2'\n".into())] {
            let feed = release(version, &script, false).await;
            assert!(install(&feed, &dir, &db, "1.0.0", &updates).await.is_err(), "{version}");
            assert_eq!(State::read(&dir).refused.as_deref(), Some(version));
            assert_eq!(choose(&dir, &db, "1.0.0").unwrap(), None);
        }
    }

    #[tokio::test]
    async fn test_versions_are_found_in_a_list() {
        let (_data, dir, db) = server();
        let updates = Updates::default();
        let feed = release("1.1.0-alpha.2", &script("1.1.0-alpha.2"), false).await;
        let empty = feed.replace("/latest", "/empty");
        assert_eq!(install(&empty, &dir, &db, "1.1.0-alpha.1", &updates).await.unwrap(), None);
        let list = feed.replace("/latest", "/list");
        assert_eq!(install(&list, &dir, &db, "1.1.0", &updates).await.unwrap(), None);
        assert_eq!(updates.waiting(), None);
        let found = install(&list, &dir, &db, "1.1.0-alpha.1", &updates).await.unwrap();
        assert_eq!(found.as_deref(), Some("1.1.0-alpha.2"));
    }

    #[tokio::test]
    async fn a_full_disk_is_no_reason_to_refuse_a_version() {
        let (_data, dir, db) = server();
        let updates = Updates::default();
        let full = "#!/bin/sh\n[ \"$1\" = version ] && echo 'onritsu-server 1.1.0' && exit\necho 'Error: database or disk is full' >&2\nexit 1\n";
        let feed = release("1.1.0", full, false).await;
        assert!(install(&feed, &dir, &db, "1.0.0", &updates).await.is_err());
        assert_eq!(State::read(&dir), State::default());
        assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 1, "only state.json is left");
        let feed = release("1.1.0", &script("1.1.0"), false).await;
        assert_eq!(install(&feed, &dir, &db, "1.0.0", &updates).await.unwrap().as_deref(), Some("1.1.0"));
    }

    #[tokio::test]
    async fn commands_and_failed_updates_use_the_version_that_has_the_database() {
        let (_data, dir, db) = server();
        let updates = Updates::default();
        let get = async |version: &str, running: &str| {
            let feed = release(version, &script(version), false).await;
            install(&feed, &dir, &db, running, &updates).await.unwrap().unwrap()
        };
        assert_eq!(active(&dir, "1.0.0"), None);
        get("1.1.0", "1.0.0").await;
        // It has not touched the database yet.
        assert_eq!(active(&dir, "1.0.0"), None);
        choose(&dir, &db, "1.0.0").unwrap();
        assert_eq!(active(&dir, "1.0.0").as_deref(), Some("1.1.0"));
        prove(&dir);
        assert_eq!(active(&dir, "1.0.0").as_deref(), Some("1.1.0"));
        assert_eq!(active(&dir, "1.1.0"), None);
        assert_eq!(first_check(&dir, "1.1.0"), FIRST_CHECK);

        // No room for the copy of the database: the version before goes on, and there is no restart
        // every minute.
        get("1.2.0", "1.1.0").await;
        std::fs::create_dir(backup(&dir, "1.2.0")).unwrap();
        assert!(choose(&dir, &db, "1.0.0").is_err());
        assert_eq!(active(&dir, "1.0.0").as_deref(), Some("1.1.0"));
        assert_eq!(first_check(&dir, "1.1.0"), CHECK_EVERY);

        // The next version replaces the one that never ran, not the one that works.
        std::fs::remove_dir(backup(&dir, "1.2.0")).unwrap();
        get("1.3.0", "1.1.0").await;
        assert!(program(&dir, "1.1.0").is_file() && !program(&dir, "1.2.0").exists());
        for _ in 0..MAX_STARTS {
            assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some("1.3.0"));
            assert_eq!(active(&dir, "1.0.0").as_deref(), Some("1.3.0"));
        }
        // The server was killed after the database came back.
        restore(&backup(&dir, "1.3.0"), &db).unwrap();
        assert_eq!(choose(&dir, &db, "1.0.0").unwrap().as_deref(), Some("1.1.0"));
        assert_eq!(active(&dir, "1.0.0").as_deref(), Some("1.1.0"));
        assert_eq!(State::read(&dir).refused.as_deref(), Some("1.3.0"));
    }

    #[tokio::test]
    async fn a_restart_waits_until_nothing_is_on_its_way() {
        let updates = Updates::default();
        let watched = updates.clone();
        let app = axum::Router::new()
            .fallback(|body: Body| async { body })
            .layer(axum::middleware::from_fn(move |req: Request, next: Next| watched.clone().watch(req, next)));
        let call = async |path: &str| {
            let req = Request::builder().uri(path).body(Body::from("song")).unwrap();
            app.clone().oneshot(req).await.unwrap().into_body()
        };
        let forget = || *updates.last_use.lock().unwrap() = None;

        axum::body::to_bytes(call("/api/v1/health").await, 100).await.unwrap();
        assert!(updates.is_quiet());
        for path in ["/api/v1/tracks/a/stream", "/api/v1/tracks/a/file", "/rest/download", "/api/v1/libraries/a/upload"] {
            let body = call(path).await;
            assert!(!updates.is_quiet(), "{path}");
            assert_eq!(body.size_hint().exact(), Some(4));
            // It started long ago and still goes on.
            forget();
            assert_eq!(axum::body::to_bytes(body, 100).await.unwrap(), "song");
            assert!(!updates.is_quiet(), "{path}");
            forget();
        }
    }
}
