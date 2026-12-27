use crate::AppState;
use crate::auth::{AdminUser, AuthUser, user_can_manage_library, user_can_write_library};
use crate::db::Database;
use crate::library::{
    LibraryRecord, ScanError, UPLOAD_STAGING_PREFIX, create_library, delete_library, file_lock,
    library_available, list_libraries_for_user, prune_unused_covers, scan_library,
};
use crate::routes::internal_error;
use crate::wanted;
use axum::extract::multipart::{Field, MultipartError};
use axum::extract::{Multipart, Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use onritsu_core::{AudioFormat, MetadataError, is_ignored_path, read_track_metadata};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::io::Read;
use std::path::{Path as StdPath, PathBuf};
use std::sync::{Mutex, PoisonError};
use tokio::io::AsyncWriteExt;

#[derive(Deserialize)]
pub struct CreateLibraryRequest {
    pub name: String,
    pub root_path: String,
    #[serde(default)]
    pub is_shared: bool,
}

/// A library as seen by one user.
#[derive(Serialize)]
pub struct LibraryDto {
    #[serde(flatten)]
    library: LibraryRecord,
    can_write: bool,
    can_manage: bool,
    available: bool,
}

impl LibraryDto {
    fn for_user(db: &Database, user: &AuthUser, mut library: LibraryRecord) -> rusqlite::Result<Self> {
        let available = library_available(db, &library.id, StdPath::new(&library.root_path));
        // Where the files are on the server is nobody else's business.
        if !user.is_admin() && library.owner_user_id.as_deref() != Some(user.id.as_str()) {
            library.root_path.clear();
        }
        Ok(Self {
            can_write: user_can_write_library(db, user, &library.id)?,
            can_manage: user_can_manage_library(db, user, &library.id)?,
            available,
            library,
        })
    }
}

pub(crate) fn library_unavailable() -> Response {
    (
        StatusCode::CONFLICT,
        Json(serde_json::json!({ "error": "library_unavailable" })),
    )
        .into_response()
}

fn library_not_found() -> Response {
    (
        StatusCode::NOT_FOUND,
        Json(serde_json::json!({ "error": "library_not_found" })),
    )
        .into_response()
}

fn forbidden() -> Response {
    (
        StatusCode::FORBIDDEN,
        Json(serde_json::json!({ "error": "forbidden" })),
    )
        .into_response()
}

pub async fn get_libraries(State(state): State<AppState>, user: AuthUser) -> Response {
    let db = state.db.clone();
    let res = tokio::task::spawn_blocking(move || -> rusqlite::Result<Vec<LibraryDto>> {
        list_libraries_for_user(&db, &user.id)?
            .into_iter()
            .map(|lib| LibraryDto::for_user(&db, &user, lib))
            .collect()
    })
    .await;
    match res {
        Ok(Ok(libs)) => (StatusCode::OK, Json(serde_json::json!({ "libraries": libs }))).into_response(),
        Ok(Err(err)) => internal_error("library listing", err),
        Err(err) => internal_error("library listing", err),
    }
}

pub async fn post_library(
    State(state): State<AppState>,
    AdminUser(user): AdminUser,
    Json(body): Json<CreateLibraryRequest>,
) -> Response {
    if body.name.trim().is_empty() || body.root_path.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "name and root_path are required" })),
        )
            .into_response();
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let name = body.name;
    let root = PathBuf::from(body.root_path);
    let is_shared = body.is_shared;

    let res = tokio::task::spawn_blocking(move || -> anyhow::Result<_> {
        let lib = create_library(&db, &name, &root, Some(&user.id), is_shared)?;
        // The library exists from here on, a failing first scan is repeated by the watcher.
        let report = scan_library(&db, &cache_dir, &lib.id)
            .inspect_err(|err| tracing::warn!("First scan of '{}' failed: {err}", lib.name))
            .ok();
        let updated = list_libraries_for_user(&db, &user.id)?
            .into_iter()
            .find(|l| l.id == lib.id)
            .unwrap_or(lib);
        Ok((LibraryDto::for_user(&db, &user, updated)?, report))
    })
    .await;

    match res {
        Ok(Ok((library, scan))) => (
            StatusCode::CREATED,
            Json(serde_json::json!({ "library": library, "scan": scan })),
        )
            .into_response(),
        Ok(Err(err)) if err.is::<rusqlite::Error>() => internal_error("library creation", err),
        Ok(Err(err)) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
        Err(err) => internal_error("library creation", err),
    }
}

pub async fn post_scan_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> Response {
    match user_can_write_library(&state.db, &user, &id) {
        Ok(true) => {}
        Ok(false) => return forbidden(),
        Err(err) => return internal_error("library access lookup", err),
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();

    let res = tokio::task::spawn_blocking(move || scan_library(&db, &cache_dir, &id)).await;

    match res {
        Ok(Ok(report)) => (StatusCode::OK, Json(report)).into_response(),
        Ok(Err(err)) => match err.downcast_ref::<ScanError>() {
            Some(ScanError::Unavailable) => library_unavailable(),
            Some(ScanError::LibraryNotFound) => library_not_found(),
            None => internal_error("library scan", err),
        },
        Err(err) => internal_error("library scan", err),
    }
}

pub async fn remove_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> Response {
    match user_can_manage_library(&state.db, &user, &id) {
        Ok(true) => {}
        Ok(false) => return forbidden(),
        Err(err) => return internal_error("library access lookup", err),
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let res = tokio::task::spawn_blocking(move || -> rusqlite::Result<bool> {
        let deleted = delete_library(&db, &id)?;
        if deleted {
            prune_unused_covers(&db, &cache_dir);
        }
        Ok(deleted)
    })
    .await;
    match res {
        Ok(Ok(true)) => StatusCode::NO_CONTENT.into_response(),
        Ok(Ok(false)) => library_not_found(),
        Ok(Err(err)) => internal_error("library deletion", err),
        Err(err) => internal_error("library deletion", err),
    }
}

fn sanitize_subpath(raw: &str) -> Option<PathBuf> {
    let mut clean = PathBuf::new();
    for seg in raw.replace('\\', "/").split('/') {
        let s = seg.trim();
        if s.is_empty() || s == "." {
            continue;
        }
        if s == ".." || s.contains('\0') {
            return None;
        }
        clean.push(s);
    }
    Some(clean)
}

/// Discord takes no longer image links.
const MAX_COVER_URL_LEN: usize = 256;

/// A link that others may be sent to: HTTPS, and no sign-in in it.
fn sanitize_cover_url(raw: &str) -> Option<String> {
    let url = reqwest::Url::parse(raw.trim()).ok()?;
    let is_public = url.scheme() == "https"
        && url.domain().is_some_and(|host| host.contains('.'))
        && url.username().is_empty()
        && url.password().is_none();
    let url = url.to_string();
    (is_public && url.len() <= MAX_COVER_URL_LEN).then_some(url)
}

fn store_cover_url(db: &Database, library_id: &str, outcome: &UploadOutcome, url: &str) -> rusqlite::Result<()> {
    db.with_tx(|tx| {
        for rel_path in outcome.uploaded.iter().chain(&outcome.duplicates) {
            tx.execute(
                "UPDATE tracks SET public_cover_url = ?1 WHERE library_id = ?2 AND rel_path = ?3",
                params![url, library_id, rel_path],
            )?;
        }
        Ok(())
    })
}

fn track_id_at(db: &Database, library_id: &str, rel_path: &str) -> rusqlite::Result<Option<String>> {
    db.with_conn(|c| {
        c.query_row(
            "SELECT id FROM tracks WHERE library_id = ?1 AND rel_path = ?2 AND missing_since IS NULL",
            params![library_id, rel_path],
            |r| r.get(0),
        )
        .optional()
    })
}

/// Bare file name of an upload, or `None` when the scanner would ignore it.
fn sanitize_file_name(raw: &str) -> Option<String> {
    let name = raw.replace('\\', "/");
    let name = StdPath::new(&name).file_name()?.to_str()?.trim().to_string();
    if name.is_empty() || name.contains('\0') || is_ignored_path(StdPath::new(&name)) {
        return None;
    }
    Some(name)
}

struct StagingCleanup(PathBuf);

impl Drop for StagingCleanup {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

struct StagedFile {
    name: String,
    path: PathBuf,
}

#[derive(Serialize)]
struct UploadFailure {
    name: String,
    error: &'static str,
}

#[derive(Default)]
struct UploadOutcome {
    uploaded: Vec<String>,
    duplicates: Vec<String>,
    failed: Vec<UploadFailure>,
}

impl UploadOutcome {
    fn fail(&mut self, name: impl Into<String>, error: &'static str) {
        self.failed.push(UploadFailure {
            name: name.into(),
            error,
        });
    }
}

/// Stands in for the file name when the request ended before the next file could be read.
const UNNAMED_PART: &str = "upload";

fn multipart_error_code(err: &MultipartError) -> &'static str {
    if err.status() == StatusCode::PAYLOAD_TOO_LARGE {
        "too_large"
    } else {
        "write_failed"
    }
}

/// Writes one multipart file to `dest`. `Err` carries the reason and whether the request itself
/// is broken, so that nothing more can be read from it.
async fn stage_field(field: &mut Field<'_>, dest: &StdPath) -> Result<(), (&'static str, bool)> {
    let write_failed = |err: std::io::Error| {
        tracing::error!("Upload to '{}' failed: {err}", dest.display());
        ("write_failed", false)
    };
    let mut out = tokio::fs::File::create(dest).await.map_err(write_failed)?;
    loop {
        match field.chunk().await {
            Ok(Some(chunk)) => out.write_all(&chunk).await.map_err(write_failed)?,
            Ok(None) => break,
            Err(err) => return Err((multipart_error_code(&err), true)),
        }
    }
    finish_file(out).await.map_err(write_failed)
}

/// Writes happen in the background, and `sync_all` alone does not tell that the last one failed.
async fn finish_file(mut file: tokio::fs::File) -> std::io::Result<()> {
    file.flush().await?;
    file.sync_all().await
}

fn same_content(a: &StdPath, b: &StdPath) -> std::io::Result<bool> {
    let (mut a, mut b) = (std::fs::File::open(a)?, std::fs::File::open(b)?);
    if a.metadata()?.len() != b.metadata()?.len() {
        return Ok(false);
    }
    let (mut buf_a, mut buf_b) = (vec![0u8; 64 * 1024], vec![0u8; 64 * 1024]);
    loop {
        let n = a.read(&mut buf_a)?;
        if n == 0 {
            return Ok(true);
        }
        b.read_exact(&mut buf_b[..n])?;
        if buf_a[..n] != buf_b[..n] {
            return Ok(false);
        }
    }
}

enum Placed {
    New(String),
    Duplicate(String),
}

/// Moves a staged file to `dir`, as `name (2).ext` and so on when the name is taken by
/// different content. Never replaces a file.
fn place_file(staged: &StagedFile, dir: &StdPath) -> std::io::Result<Placed> {
    // One at a time, or the same song uploaded twice at once would not be seen as a duplicate.
    static PLACING: Mutex<()> = Mutex::new(());
    let _guard = PLACING.lock().unwrap_or_else(PoisonError::into_inner);
    let name = StdPath::new(&staged.name);
    let stem = name.file_stem().unwrap_or_default().to_string_lossy();
    let ext = name.extension().unwrap_or_default().to_string_lossy();
    for n in 1..=999 {
        let candidate = if n == 1 {
            staged.name.clone()
        } else {
            format!("{stem} ({n}).{ext}")
        };
        let target = dir.join(&candidate);
        // A link never replaces a file and never shows half of one.
        match std::fs::hard_link(&staged.path, &target) {
            Ok(()) => return Ok(Placed::New(candidate)),
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {
                if target.is_file() && same_content(&staged.path, &target)? {
                    return Ok(Placed::Duplicate(candidate));
                }
                continue;
            }
            // Another filesystem, or one without links.
            Err(_) => {}
        }
        // Creating the name first reserves it; the rename then replaces only our own empty file.
        match std::fs::OpenOptions::new().write(true).create_new(true).open(&target) {
            Ok(_) => {}
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {
                if target.is_file() && same_content(&staged.path, &target)? {
                    return Ok(Placed::Duplicate(candidate));
                }
                continue;
            }
            Err(err) => return Err(err),
        }
        if let Err(err) = move_over(&staged.path, &target) {
            let _ = std::fs::remove_file(&target);
            return Err(err);
        }
        return Ok(Placed::New(candidate));
    }
    Err(std::io::ErrorKind::AlreadyExists.into())
}

fn move_over(src: &StdPath, target: &StdPath) -> std::io::Result<()> {
    if std::fs::rename(src, target).is_ok() {
        return Ok(());
    }
    // The subfolder is on another filesystem.
    std::fs::copy(src, target)?;
    // Windows only stores what was opened for writing.
    std::fs::File::options().write(true).open(target)?.sync_all()
}

/// An upload is complete when it is placed, so its tags can be edited right away.
fn remember_upload(path: &StdPath) {
    if let Ok(meta) = std::fs::metadata(path) {
        file_lock(path).lock().unwrap_or_else(PoisonError::into_inner).remember(&meta);
    }
}

/// Checks the staged files with the audio reader and moves the good ones into the library.
fn finish_upload(root: &StdPath, subfolder: &StdPath, staged: Vec<StagedFile>, outcome: &mut UploadOutcome) {
    let dir = root.join(subfolder);
    for file in staged {
        match read_track_metadata(&file.path) {
            Ok(_) => {}
            Err(MetadataError::ContainsVideo) => {
                outcome.fail(file.name, "unsupported_format");
                continue;
            }
            Err(err) => {
                tracing::info!("Rejected upload '{}': {err}", file.name);
                outcome.fail(file.name, "unreadable_audio");
                continue;
            }
        }
        let rel_path = |name: String| {
            subfolder.join(name).to_string_lossy().replace(std::path::MAIN_SEPARATOR, "/")
        };
        match std::fs::create_dir_all(&dir).and_then(|()| place_file(&file, &dir)) {
            Ok(Placed::New(name)) => {
                remember_upload(&dir.join(&name));
                outcome.uploaded.push(rel_path(name));
            }
            Ok(Placed::Duplicate(name)) => outcome.duplicates.push(rel_path(name)),
            Err(err) => {
                tracing::error!("Could not store upload in '{}': {err}", dir.display());
                outcome.fail(file.name, "write_failed");
            }
        }
    }
}

pub async fn upload_to_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    mut multipart: Multipart,
) -> Response {
    if !user_can_write_library(&state.db, &user, &id).unwrap_or(false) {
        return forbidden();
    }

    let root_path: Option<PathBuf> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT root_path FROM libraries WHERE id = ?1",
            params![id],
            |r| r.get::<_, String>(0).map(PathBuf::from),
        )
        .optional()
    }) {
        Ok(r) => r,
        Err(err) => return internal_error("upload", err),
    };
    let Some(root_path) = root_path else {
        return library_not_found();
    };

    // Writing below the mount point of a missing drive would hide the files later.
    let staging_dir = root_path.join(format!("{UPLOAD_STAGING_PREFIX}{}", uuid::Uuid::now_v7()));
    let (db, lib_id, root, staging) =
        (state.db.clone(), id.clone(), root_path.clone(), staging_dir.clone());
    let prepared = tokio::task::spawn_blocking(move || {
        library_available(&db, &lib_id, &root).then(|| std::fs::create_dir(&staging))
    })
    .await;
    match prepared {
        Ok(Some(Ok(()))) => {}
        Ok(None) => return library_unavailable(),
        Ok(Some(Err(err))) => {
            tracing::error!("Failed creating upload staging dir: {err}");
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": "upload_write_failed" })),
            )
                .into_response();
        }
        Err(err) => return internal_error("upload", err),
    }
    let _cleanup = StagingCleanup(staging_dir.clone());

    let mut subfolder = PathBuf::new();
    let mut cover_url: Option<String> = None;
    let mut staged: Vec<StagedFile> = Vec::new();
    let mut outcome = UploadOutcome::default();

    loop {
        let mut field = match multipart.next_field().await {
            Ok(Some(field)) => field,
            Ok(None) => break,
            Err(err) => {
                outcome.fail(UNNAMED_PART, multipart_error_code(&err));
                break;
            }
        };
        if field.name() == Some("subfolder") {
            match field.text().await.ok().as_deref().and_then(sanitize_subpath) {
                Some(p) if !is_ignored_path(&p) => subfolder = p,
                _ => {
                    return (
                        StatusCode::BAD_REQUEST,
                        Json(serde_json::json!({ "error": "invalid_subfolder" })),
                    )
                        .into_response();
                }
            }
            continue;
        }
        if field.name() == Some("public_cover_url") {
            cover_url = field.text().await.ok().as_deref().and_then(sanitize_cover_url);
            if cover_url.is_none() {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(serde_json::json!({ "error": "invalid_public_cover_url" })),
                )
                    .into_response();
            }
            continue;
        }

        let Some(raw_name) = field.file_name().map(str::to_string) else {
            continue;
        };
        let name = sanitize_file_name(&raw_name)
            .filter(|n| AudioFormat::from_path(StdPath::new(n)).is_some());
        let Some(name) = name else {
            outcome.fail(raw_name, "unsupported_format");
            continue;
        };

        // The reader goes by the extension, so the staged file needs it too.
        let ext = StdPath::new(&name).extension().unwrap_or_default().to_string_lossy();
        let path = staging_dir.join(format!("{}.{ext}", staged.len()));
        match stage_field(&mut field, &path).await {
            Ok(()) => staged.push(StagedFile { name, path }),
            Err((error, request_broken)) => {
                let _ = tokio::fs::remove_file(&path).await;
                outcome.fail(name, error);
                if request_broken {
                    break;
                }
            }
        }
    }

    let db = state.db.clone();
    let cache = state.config.cache_dir();
    let imports = state.imports.clone();
    let finished = tokio::task::spawn_blocking(move || {
        finish_upload(&root_path, &subfolder, staged, &mut outcome);
        let scan = if outcome.uploaded.is_empty() {
            None
        } else {
            scan_library(&db, &cache, &id)
                .inspect_err(|err| tracing::warn!("Scan after upload failed: {err}"))
                .ok()
        };
        if let Some(url) = cover_url
            && let Err(err) = store_cover_url(&db, &id, &outcome, &url)
        {
            tracing::error!("Could not store the cover link of an upload: {err}");
        }
        if let Some(rel_path) = outcome.uploaded.first().or(outcome.duplicates.first()) {
            match track_id_at(&db, &id, rel_path) {
                Ok(Some(track_id)) => imports.uploaded(&user.session_hash, track_id),
                Ok(None) => {}
                Err(err) => tracing::error!("Could not look up an upload: {err}"),
            }
        }
        (outcome, scan)
    })
    .await;
    let (outcome, scan) = match finished {
        Ok(done) => done,
        Err(err) => return internal_error("upload", err),
    };

    let failed: Vec<&str> = outcome.failed.iter().map(|f| f.name.as_str()).collect();
    if outcome.uploaded.is_empty() && outcome.duplicates.is_empty() {
        return (
            StatusCode::UNPROCESSABLE_ENTITY,
            Json(serde_json::json!({
                "error": "no_valid_audio",
                "failed": failed,
                "failed_details": outcome.failed,
            })),
        )
            .into_response();
    }
    let status = if outcome.uploaded.is_empty() {
        StatusCode::OK
    } else {
        StatusCode::CREATED
    };
    (
        status,
        Json(serde_json::json!({
            "uploaded": outcome.uploaded,
            "duplicates": outcome.duplicates,
            "failed": failed,
            "failed_details": outcome.failed,
            "scan": scan,
        })),
    )
        .into_response()
}

#[derive(Serialize)]
pub struct LibraryMemberDto {
    pub user_id: String,
    pub username: String,
    pub permission: String,
}

#[derive(Deserialize)]
pub struct UpsertLibraryMemberRequest {
    pub username: String,
    #[serde(default = "default_read_perm")]
    pub permission: String,
}

fn default_read_perm() -> String {
    "read".to_string()
}

pub async fn list_library_members(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> Response {
    if !user_can_manage_library(&state.db, &user, &id).unwrap_or(false) {
        return forbidden();
    }
    let res = state.db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT lm.user_id, u.username, lm.permission
             FROM library_members lm
             JOIN users u ON u.id = lm.user_id
             WHERE lm.library_id = ?1
             ORDER BY u.username COLLATE NOCASE ASC",
        )?;
        let rows = stmt.query_map(params![id], |r| {
            Ok(LibraryMemberDto {
                user_id: r.get(0)?,
                username: r.get(1)?,
                permission: r.get(2)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });
    match res {
        Ok(members) => (StatusCode::OK, Json(serde_json::json!({ "members": members }))).into_response(),
        Err(err) => internal_error("library members", err),
    }
}

pub async fn upsert_library_member(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<UpsertLibraryMemberRequest>,
) -> Response {
    if !user_can_manage_library(&state.db, &user, &id).unwrap_or(false) {
        return forbidden();
    }
    let perm = match body.permission.as_str() {
        "read" => "read",
        "write" => "write",
        _ => {
            return (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({ "error": "permission must be 'read' or 'write'" })),
            )
                .into_response();
        }
    };
    let username = body.username.trim();
    if username.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "username is required" })),
        )
            .into_response();
    }

    let res = state.db.with_conn(|c| {
        let target: Option<(String, String)> = c
            .query_row(
                "SELECT id, username FROM users WHERE username = ?1",
                params![username],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let Some((target_id, actual_name)) = target else {
            return Ok(None);
        };
        c.execute(
            "INSERT INTO library_members (library_id, user_id, permission)
             VALUES (?1, ?2, ?3)
             ON CONFLICT(library_id, user_id) DO UPDATE SET permission = excluded.permission",
            params![id, target_id, perm],
        )?;
        Ok(Some(LibraryMemberDto {
            user_id: target_id,
            username: actual_name,
            permission: perm.to_string(),
        }))
    });

    match res {
        Ok(Some(member)) => {
            wanted::fill(&state.db, &id);
            (StatusCode::OK, Json(serde_json::json!({ "member": member }))).into_response()
        }
        Ok(None) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "user_not_found" })),
        )
            .into_response(),
        Err(err) => internal_error("library members", err),
    }
}

pub async fn remove_library_member(
    State(state): State<AppState>,
    user: AuthUser,
    Path((id, member_user_id)): Path<(String, String)>,
) -> Response {
    if !user_can_manage_library(&state.db, &user, &id).unwrap_or(false) {
        return forbidden();
    }
    match state.db.with_conn(|c| {
        c.execute(
            "DELETE FROM library_members WHERE library_id = ?1 AND user_id = ?2",
            params![id, member_user_id],
        )
    }) {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("library members", err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::{json_body, minimal_wav_bytes, register_member, send, setup_owner_bearer, test_state};
    use crate::build_app;
    use axum::Router;
    use axum::body::Body;
    use axum::http::{Request, header};
    use serde_json::{Value, json};
    use tempfile::{TempDir, tempdir};
    use tokio_util::io::ReaderStream;
    use tower::ServiceExt;

    struct Server {
        _data: TempDir,
        music: TempDir,
        state: AppState,
        app: Router,
        token: String,
        library: String,
    }

    async fn server() -> Server {
        let (data, state) = test_state();
        let app = build_app(state.clone());
        let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let music = tempdir().unwrap();
        let library = create_library(&state.db, "Music", music.path(), None, true).unwrap().id;
        Server {
            _data: data,
            music,
            state,
            app,
            token,
            library,
        }
    }

    /// One part of a multipart body: field name, file name and content.
    type Part<'a> = (&'a str, Option<&'a str>, &'a [u8]);

    impl Server {
        async fn call(&self, token: &str, method: &str, uri: &str, body: Option<Value>) -> (StatusCode, Value) {
            let uri = format!("/api/v1{uri}");
            let res = send(&self.app, method, &uri, Some(token), None, body).await;
            let status = res.status();
            let json = if status == StatusCode::NO_CONTENT { Value::Null } else { json_body(res).await };
            (status, json)
        }

        async fn upload_as(&self, token: &str, parts: &[Part<'_>]) -> (StatusCode, Value) {
            let mut body = Vec::new();
            for (name, file_name, content) in parts {
                let file_name = file_name.map(|f| format!("; filename=\"{f}\"")).unwrap_or_default();
                let head = format!(
                    "--XX\r\nContent-Disposition: form-data; name=\"{name}\"{file_name}\r\n\r\n"
                );
                body.extend_from_slice(head.as_bytes());
                body.extend_from_slice(content);
                body.extend_from_slice(b"\r\n");
            }
            body.extend_from_slice(b"--XX--\r\n");
            // Arrives piece by piece, as over a network.
            let (mut client, server) = tokio::io::duplex(64 * 1024);
            tokio::spawn(async move { client.write_all(&body).await });
            let req = Request::builder()
                .method("POST")
                .uri(format!("/api/v1/libraries/{}/upload", self.library))
                .header(header::AUTHORIZATION, format!("Bearer {token}"))
                .header(header::CONTENT_TYPE, "multipart/form-data; boundary=XX")
                .body(Body::from_stream(ReaderStream::new(server)))
                .unwrap();
            let res = self.app.clone().oneshot(req).await.unwrap();
            (res.status(), json_body(res).await)
        }

        async fn upload(&self, parts: &[Part<'_>]) -> (StatusCode, Value) {
            self.upload_as(&self.token, parts).await
        }

        /// Everything below the library folder, hidden entries included.
        fn files(&self) -> Vec<String> {
            fn walk(dir: &StdPath, root: &StdPath, out: &mut Vec<String>) {
                for entry in std::fs::read_dir(dir).unwrap().flatten() {
                    let path = entry.path();
                    out.push(path.strip_prefix(root).unwrap().to_str().unwrap().replace(std::path::MAIN_SEPARATOR, "/"));
                    if path.is_dir() {
                        walk(&path, root, out);
                    }
                }
            }
            let mut out = Vec::new();
            walk(self.music.path(), self.music.path(), &mut out);
            out.sort();
            out
        }
    }

    /// A readable file that differs from other lengths of itself.
    fn wav(extra_samples: usize) -> Vec<u8> {
        let mut bytes = minimal_wav_bytes();
        bytes.resize(bytes.len() + extra_samples * 2, 0);
        let data = (bytes.len() - 44) as u32;
        bytes[4..8].copy_from_slice(&(data + 36).to_le_bytes());
        bytes[40..44].copy_from_slice(&data.to_le_bytes());
        bytes
    }

    #[tokio::test]
    async fn upload_never_replaces_a_file() {
        let s = server().await;
        let original = wav(0);
        std::fs::write(s.music.path().join("song.wav"), &original).unwrap();

        let other = wav(100);
        let (status, json) = s.upload(&[("file", Some("song.wav"), &other)]).await;
        assert_eq!((status, &json["uploaded"]), (StatusCode::CREATED, &json!(["song (2).wav"])), "{json}");
        assert_eq!(json["scan"]["added"], 2);
        assert_eq!(std::fs::read(s.music.path().join("song.wav")).unwrap(), original);
        assert_eq!(std::fs::read(s.music.path().join("song (2).wav")).unwrap(), other);

        for content in [&original, &other] {
            let (status, json) = s.upload(&[("file", Some("song.wav"), content)]).await;
            assert_eq!((status, &json["uploaded"]), (StatusCode::OK, &json!([])), "{json}");
            assert_eq!(json["duplicates"].as_array().unwrap().len(), 1);
        }
        assert_eq!(s.files(), ["song (2).wav", "song.wav"]);

        // The same name twice in one request.
        let (a, b) = (wav(10), wav(20));
        let (_, json) = s
            .upload(&[("subfolder", None, b"New"), ("file", Some("x.wav"), &a), ("file", Some("x.wav"), &b)])
            .await;
        assert_eq!(json["uploaded"], json!(["New/x.wav", "New/x (2).wav"]));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn the_same_file_uploaded_several_times_at_once_is_stored_once() {
        let s = server().await;
        let content = wav(5000);
        let parts: [Part<'_>; 1] = [("file", Some("song.wav"), &content)];
        for round in 1..=5 {
            let folder = round.to_string();
            let parts = [("subfolder", None, folder.as_bytes()), parts[0]];
            let up = || s.upload(&parts);
            let done = tokio::join!(up(), up(), up(), up());
            let created = [done.0.0, done.1.0, done.2.0, done.3.0].iter().filter(|c| **c == StatusCode::CREATED).count();
            assert_eq!(created, 1);
            assert_eq!(std::fs::read_dir(s.music.path().join(&folder)).unwrap().count(), 1);
        }
    }

    #[tokio::test]
    async fn an_uploaded_file_can_be_edited_right_away() {
        let s = server().await;
        let (status, json) = s.upload(&[("file", Some("song.wav"), &wav(800))]).await;
        assert_eq!(status, StatusCode::CREATED, "{json}");
        let id = s.call(&s.token, "GET", "/tracks", None).await.1["tracks"][0]["id"].as_str().unwrap().to_string();
        let edit = Some(json!({ "title": "Edited" }));
        let (status, json) = s.call(&s.token, "PATCH", &format!("/tracks/{id}"), edit).await;
        assert_eq!((status, &json["title"]), (StatusCode::OK, &json!("Edited")), "{json}");
    }

    #[tokio::test]
    async fn an_upload_can_bring_a_public_cover_link() {
        const LINK: &str = "https://covers.example.com/a%20b.jpg";
        let s = server().await;
        let cover_url = async || {
            let (_, json) = s.call(&s.token, "GET", "/tracks", None).await;
            json["tracks"][0]["public_cover_url"].clone()
        };
        let song = wav(1);
        let file: Part<'_> = ("file", Some("a.wav"), &song);
        assert_eq!(s.upload(&[file]).await.0, StatusCode::CREATED);
        assert_eq!(cover_url().await, Value::Null);

        let too_long = format!("https://covers.example.com/{}", "a".repeat(MAX_COVER_URL_LEN));
        for bad in ["", "a.jpg", "http://covers.example.com/a.jpg", "https://u:p@example.com/a.jpg", "https://nas/a.jpg", "https://10.0.0.1/a.jpg", &too_long] {
            let (status, json) = s.upload(&[("public_cover_url", None, bad.as_bytes()), file]).await;
            assert_eq!((status, &json["error"]), (StatusCode::BAD_REQUEST, &json!("invalid_public_cover_url")), "{bad}");
        }

        // A file that is already there gets the link too.
        assert_eq!(s.upload(&[file, ("public_cover_url", None, LINK.as_bytes())]).await.0, StatusCode::OK);
        assert_eq!(cover_url().await, LINK);
        let id = s.call(&s.token, "GET", "/tracks", None).await.1["tracks"][0]["id"].clone();
        let report = json!({ "track_id": id, "position_ms": 0, "playing": true });
        s.call(&s.token, "POST", "/now-playing", Some(report)).await;
        assert_eq!(s.call(&s.token, "GET", "/now-playing", None).await.1["public_cover_url"], LINK);

        // Other tags keep it, another cover drops it.
        let patch = format!("/tracks/{}", id.as_str().unwrap());
        s.call(&s.token, "PATCH", &patch, Some(json!({ "title": "New" }))).await;
        assert_eq!(cover_url().await, LINK);
        let png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";
        let (status, _) = s.call(&s.token, "PATCH", &patch, Some(json!({ "cover_base64": png, "cover_mime": "image/png" }))).await;
        assert_eq!((status, cover_url().await), (StatusCode::OK, Value::Null));
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn a_disk_that_is_full_at_the_last_byte_is_noticed() {
        let mut file = tokio::fs::File::create("/dev/full").await.unwrap();
        file.write_all(b"the end of a song").await.unwrap();
        let err = finish_file(file).await.unwrap_err();
        assert_eq!(err.kind(), std::io::ErrorKind::StorageFull);
    }

    #[tokio::test]
    async fn broken_uploads_are_reported_and_leave_nothing_behind() {
        let s = server().await;
        let good = wav(0);
        let (status, json) = s
            .upload(&[("file", Some("broken.mp3"), b"not audio"), ("file", Some("notes.txt"), b"text")])
            .await;
        assert_eq!((status, &json["error"]), (StatusCode::UNPROCESSABLE_ENTITY, &json!("no_valid_audio")));
        assert_eq!(
            json["failed_details"],
            json!([
                { "name": "notes.txt", "error": "unsupported_format" },
                { "name": "broken.mp3", "error": "unreadable_audio" }
            ])
        );
        assert!(s.files().is_empty());

        let (status, json) = s
            .upload(&[("file", Some("broken.flac"), b"fLaC"), ("file", Some("good.wav"), &good)])
            .await;
        assert_eq!((status, &json["uploaded"]), (StatusCode::CREATED, &json!(["good.wav"])));
        assert_eq!(json["failed"], json!(["broken.flac"]));
        assert_eq!(s.files(), ["good.wav"]);
    }

    #[tokio::test]
    async fn upload_over_the_size_limit_is_an_error() {
        let s = server().await;
        let good = wav(0);
        let huge = vec![0u8; 257 * 1024 * 1024];
        let (status, json) = s.upload(&[("file", Some("a.wav"), &good), ("file", Some("huge.wav"), &huge)]).await;
        assert_eq!((status, &json["uploaded"]), (StatusCode::CREATED, &json!(["a.wav"])), "{json}");
        assert_eq!(json["failed_details"], json!([{ "name": "huge.wav", "error": "too_large" }]));

        let (status, json) = s.upload(&[("file", Some("huge.wav"), &huge)]).await;
        assert_eq!(status, StatusCode::UNPROCESSABLE_ENTITY);
        assert_eq!(json["failed_details"][0]["error"], "too_large");
        assert_eq!(s.files(), ["a.wav"]);
    }

    #[tokio::test]
    async fn uploads_stay_inside_the_library() {
        let s = server().await;
        let good = wav(0);
        for subfolder in ["../out", "a/../../out", "..\\out", ".hidden"] {
            let (status, json) = s
                .upload(&[("subfolder", None, subfolder.as_bytes()), ("file", Some("a.wav"), &good)])
                .await;
            assert_eq!((status, &json["error"]), (StatusCode::BAD_REQUEST, &json!("invalid_subfolder")));
        }
        assert!(s.files().is_empty());
        let (_, json) = s
            .upload(&[("subfolder", None, b"/etc"), ("file", Some("../../evil.wav"), &good)])
            .await;
        assert_eq!(json["uploaded"], json!(["etc/evil.wav"]));
        assert_eq!(s.files(), ["etc", "etc/evil.wav"]);
    }

    #[tokio::test]
    async fn write_members_change_files_but_do_not_manage() {
        let s = server().await;
        let (member, member_id) = register_member(&s.app, &s.token, "neon").await;
        let good = wav(0);
        let base = format!("/libraries/{}", s.library);
        let (scan, members) = (format!("{base}/scan"), format!("{base}/members"));

        let flags = |json: &Value| {
            let lib = &json["libraries"][0];
            (lib["can_write"].clone(), lib["can_manage"].clone(), lib["available"].clone())
        };
        let yes = json!(true);
        let no = json!(false);
        let listed = s.call(&member, "GET", "/libraries", None).await.1;
        assert_eq!(flags(&listed), (no.clone(), no.clone(), yes.clone()));
        assert_eq!(s.call(&member, "POST", &scan, None).await.0, StatusCode::FORBIDDEN);
        assert_eq!(s.upload_as(&member, &[("file", Some("a.wav"), &good)]).await.0, StatusCode::FORBIDDEN);
        assert!(s.files().is_empty());

        let grant = json!({ "username": "neon", "permission": "write" });
        assert_eq!(s.call(&s.token, "POST", &members, Some(grant.clone())).await.0, StatusCode::OK);
        let listed = s.call(&member, "GET", "/libraries", None).await.1;
        assert_eq!(flags(&listed), (yes.clone(), no.clone(), yes.clone()));
        assert_eq!(s.call(&member, "POST", &scan, None).await.0, StatusCode::OK);
        assert_eq!(s.upload_as(&member, &[("file", Some("a.wav"), &good)]).await.0, StatusCode::CREATED);

        for (method, uri, body) in [
            ("DELETE", base.clone(), None),
            ("GET", members.clone(), None),
            ("POST", members.clone(), Some(grant)),
            ("DELETE", format!("{members}/{member_id}"), None),
        ] {
            let (status, _) = s.call(&member, method, &uri, body).await;
            assert_eq!(status, StatusCode::FORBIDDEN, "{method} {uri}");
        }
        let listed = s.call(&s.token, "GET", "/libraries", None).await.1;
        assert_eq!(flags(&listed), (yes.clone(), yes.clone(), yes));
        assert_eq!(s.call(&s.token, "DELETE", &base, None).await.0, StatusCode::NO_CONTENT);
        assert_eq!(s.files(), ["a.wav"]);
    }

    #[tokio::test]
    async fn only_admins_and_the_owner_see_where_a_library_is() {
        let s = server().await;
        let (member, member_id) = register_member(&s.app, &s.token, "neon").await;
        let root = onritsu_core::real_path(s.music.path()).unwrap();
        let shown_to = async |token: &str| {
            let (status, json) = s.call(token, "GET", "/libraries", None).await;
            assert_eq!(status, StatusCode::OK);
            let library = &json["libraries"][0];
            assert_eq!(library["available"], true);
            library["root_path"].as_str().unwrap().to_string()
        };
        assert_eq!(shown_to(&s.token).await, root.to_str().unwrap());
        assert_eq!(shown_to(&member).await, "");

        let set = |sql: &str| s.state.db.with_conn(|c| c.execute(sql, params![member_id])).unwrap();
        set("UPDATE libraries SET owner_user_id = ?1");
        assert_eq!(shown_to(&member).await, root.to_str().unwrap());
        assert_eq!(shown_to(&s.token).await, root.to_str().unwrap());

        s.state.db.with_conn(|c| c.execute("UPDATE libraries SET owner_user_id = NULL", [])).unwrap();
        assert_eq!(shown_to(&member).await, "");
        set("UPDATE users SET role = 'admin' WHERE id = ?1");
        assert_eq!(shown_to(&member).await, root.to_str().unwrap());
    }

    #[tokio::test]
    async fn an_unavailable_library_refuses_scans_and_uploads() {
        let s = server().await;
        let good = wav(0);
        s.upload(&[("file", Some("a.wav"), &good)]).await;
        let away = s.music.path().with_extension("away");
        std::fs::rename(s.music.path(), &away).unwrap();
        std::fs::create_dir(s.music.path()).unwrap();

        let scan = format!("/libraries/{}/scan", s.library);
        let (status, json) = s.call(&s.token, "POST", &scan, None).await;
        assert_eq!((status, &json["error"]), (StatusCode::CONFLICT, &json!("library_unavailable")));
        let (status, _) = s.upload(&[("file", Some("b.wav"), &good)]).await;
        assert_eq!(status, StatusCode::CONFLICT);
        assert!(s.files().is_empty());
        let (_, json) = s.call(&s.token, "GET", "/libraries", None).await;
        assert_eq!(json["libraries"][0]["available"], false);
        assert_eq!(s.call(&s.token, "GET", "/tracks", None).await.1["count"], 1);

        std::fs::remove_dir(s.music.path()).unwrap();
        std::fs::rename(&away, s.music.path()).unwrap();
        let (status, json) = s.call(&s.token, "POST", &scan, None).await;
        assert_eq!((status, &json["removed"], &json["added"]), (StatusCode::OK, &json!(0), &json!(0)));
    }

    #[tokio::test]
    async fn overlapping_libraries_are_refused() {
        let s = server().await;
        let inner = s.music.path().join("Inner");
        std::fs::create_dir(&inner).unwrap();
        for root in [s.music.path(), &inner, s.music.path().parent().unwrap()] {
            let body = json!({ "name": "Again", "root_path": root });
            let (status, json) = s.call(&s.token, "POST", "/libraries", Some(body)).await;
            assert_eq!(status, StatusCode::BAD_REQUEST, "{json}");
        }
        let count: i64 = s
            .state
            .db
            .with_conn(|c| c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get(0)))
            .unwrap();
        assert_eq!(count, 1);
    }

    #[tokio::test]
    async fn internal_errors_do_not_reveal_details() {
        let s = server().await;
        s.state
            .db
            .with_conn(|c| c.execute_batch("PRAGMA foreign_keys = OFF; DROP TABLE tracks;"))
            .unwrap();
        for uri in ["/tracks", "/artists", "/albums", "/folders", "/tracks/x"] {
            let (status, json) = s.call(&s.token, "GET", uri, None).await;
            assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR, "{uri}");
            assert_eq!(json, json!({ "error": "internal_error" }), "{uri}");
        }
    }
}
