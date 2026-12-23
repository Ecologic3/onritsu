use crate::AppState;
use crate::auth::{AdminUser, AuthUser, user_can_manage_library, user_can_write_library};
use crate::db::Database;
use crate::library::{
    LibraryRecord, ScanError, UPLOAD_STAGING_PREFIX, create_library, delete_library,
    library_available, list_libraries_for_user, prune_unused_covers, scan_library,
};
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
    fn for_user(db: &Database, user: &AuthUser, library: LibraryRecord) -> rusqlite::Result<Self> {
        Ok(Self {
            can_write: user_can_write_library(db, user, &library.id)?,
            can_manage: user_can_manage_library(db, user, &library.id)?,
            available: library_available(db, &library.id, StdPath::new(&library.root_path)),
            library,
        })
    }
}

/// Logs an unexpected error and hides its text from the client.
pub(crate) fn internal_error(context: &str, err: impl std::fmt::Display) -> Response {
    tracing::error!("{context} failed: {err}");
    (
        StatusCode::INTERNAL_SERVER_ERROR,
        Json(serde_json::json!({ "error": "internal_error" })),
    )
        .into_response()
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
    out.sync_all().await.map_err(write_failed)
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
    std::fs::File::open(target)?.sync_all()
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
            Ok(Placed::New(name)) => outcome.uploaded.push(rel_path(name)),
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
    let finished = tokio::task::spawn_blocking(move || {
        finish_upload(&root_path, &subfolder, staged, &mut outcome);
        let scan = if outcome.uploaded.is_empty() {
            None
        } else {
            scan_library(&db, &cache, &id)
                .inspect_err(|err| tracing::warn!("Scan after upload failed: {err}"))
                .ok()
        };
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
        Ok(Some(member)) => (StatusCode::OK, Json(serde_json::json!({ "member": member }))).into_response(),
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
