use crate::AppState;
use crate::auth::{AdminUser, AuthUser, user_can_manage_library};
use crate::library::{
    create_library, delete_library, list_libraries_for_user, scan_library,
};
use axum::extract::{Multipart, Path, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use onritsu_core::AudioFormat;
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use std::path::PathBuf;

#[derive(Deserialize)]
pub struct CreateLibraryRequest {
    pub name: String,
    pub root_path: String,
    #[serde(default)]
    pub is_shared: bool,
}

pub async fn get_libraries(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    match list_libraries_for_user(&state.db, &user.id) {
        Ok(libs) => (StatusCode::OK, Json(serde_json::json!({ "libraries": libs }))).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn post_library(
    State(state): State<AppState>,
    AdminUser(user): AdminUser,
    Json(body): Json<CreateLibraryRequest>,
) -> impl IntoResponse {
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
    let owner_id = user.id.clone();

    let res = tokio::task::spawn_blocking(move || -> anyhow::Result<_> {
        let lib = create_library(&db, &name, &root, Some(&owner_id), is_shared)?;
        let report = scan_library(&db, &cache_dir, &lib.id)?;
        let updated = list_libraries_for_user(&db, &owner_id)?
            .into_iter()
            .find(|l| l.id == lib.id)
            .unwrap_or(lib);
        Ok((updated, report))
    })
    .await;

    match res {
        Ok(Ok((library, scan))) => (
            StatusCode::CREATED,
            Json(serde_json::json!({ "library": library, "scan": scan })),
        )
            .into_response(),
        Ok(Err(err)) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn post_scan_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match user_can_manage_library(&state.db, &user, &id) {
        Ok(true) => {}
        Ok(false) => {
            return (
                StatusCode::FORBIDDEN,
                Json(serde_json::json!({ "error": "forbidden" })),
            )
                .into_response();
        }
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();

    let res = tokio::task::spawn_blocking(move || scan_library(&db, &cache_dir, &id)).await;

    match res {
        Ok(Ok(report)) => (StatusCode::OK, Json(report)).into_response(),
        Ok(Err(err)) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn remove_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match user_can_manage_library(&state.db, &user, &id) {
        Ok(true) => {}
        Ok(false) => {
            return (
                StatusCode::FORBIDDEN,
                Json(serde_json::json!({ "error": "forbidden" })),
            )
                .into_response();
        }
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    }

    match delete_library(&state.db, &id) {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "library_not_found" })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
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

struct StagingCleanup(PathBuf);

impl Drop for StagingCleanup {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

async fn move_or_copy_file(src: &std::path::Path, dest: &std::path::Path) -> std::io::Result<()> {
    match tokio::fs::rename(src, dest).await {
        Ok(()) => Ok(()),
        Err(_) => {
            tokio::fs::copy(src, dest).await?;
            let _ = tokio::fs::remove_file(src).await;
            Ok(())
        }
    }
}

pub async fn upload_to_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    mut multipart: Multipart,
) -> impl IntoResponse {
    if !user_can_manage_library(&state.db, &user, &id).unwrap_or(false) {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "forbidden" })),
        )
            .into_response();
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
        Err(err) => {
            tracing::error!("upload_to_library db error: {err}");
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": "internal_error" })),
            )
                .into_response();
        }
    };

    let Some(root_path) = root_path else {
        return (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "library_not_found" })),
        )
            .into_response();
    };

    let staging_dir = state
        .config
        .cache_dir()
        .join("upload_tmp")
        .join(uuid::Uuid::now_v7().to_string());
    if let Err(err) = tokio::fs::create_dir_all(&staging_dir).await {
        tracing::error!("Failed creating upload staging dir: {err}");
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": "upload_staging_failed" })),
        )
            .into_response();
    }
    let _cleanup = StagingCleanup(staging_dir.clone());

    let mut subfolder = PathBuf::new();
    let mut staged_files: Vec<(String, PathBuf)> = Vec::new();
    let mut failed: Vec<String> = Vec::new();

    while let Ok(Some(mut field)) = multipart.next_field().await {
        let name = field.name().unwrap_or("").to_string();
        if name == "subfolder" {
            if let Ok(txt) = field.text().await {
                match sanitize_subpath(&txt) {
                    Some(p) => subfolder = p,
                    None => {
                        return (
                            StatusCode::BAD_REQUEST,
                            Json(serde_json::json!({ "error": "invalid_subfolder" })),
                        )
                            .into_response();
                    }
                }
            }
            continue;
        }

        let Some(raw_filename) = field.file_name().map(str::to_string) else {
            continue;
        };
        let safe_name = match PathBuf::from(&raw_filename)
            .file_name()
            .and_then(|s| s.to_str())
        {
            Some(f) if !f.starts_with('.') && !f.contains('\0') => f.to_string(),
            _ => continue,
        };
        if AudioFormat::from_path(std::path::Path::new(&safe_name)).is_none() {
            continue;
        }

        let tmp_path = staging_dir.join(format!("{}_{}", staged_files.len(), safe_name));
        let mut out_file = match tokio::fs::File::create(&tmp_path).await {
            Ok(f) => f,
            Err(err) => {
                failed.push(format!("{safe_name}: {err}"));
                continue;
            }
        };

        let mut write_err: Option<String> = None;
        loop {
            match field.chunk().await {
                Ok(Some(chunk)) => {
                    if let Err(err) = tokio::io::AsyncWriteExt::write_all(&mut out_file, &chunk).await
                    {
                        write_err = Some(err.to_string());
                        break;
                    }
                }
                Ok(None) => break,
                Err(err) => {
                    write_err = Some(err.to_string());
                    break;
                }
            }
        }

        if let Some(err) = write_err {
            let _ = tokio::fs::remove_file(&tmp_path).await;
            failed.push(format!("{safe_name}: {err}"));
            continue;
        }
        if let Err(err) = tokio::io::AsyncWriteExt::flush(&mut out_file).await {
            let _ = tokio::fs::remove_file(&tmp_path).await;
            failed.push(format!("{safe_name}: {err}"));
            continue;
        }
        drop(out_file);
        staged_files.push((safe_name, tmp_path));
    }

    if staged_files.is_empty() && failed.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "no_supported_audio_files_uploaded" })),
        )
            .into_response();
    }

    let dest_dir = root_path.join(&subfolder);
    if let Err(err) = tokio::fs::create_dir_all(&dest_dir).await {
        tracing::error!("Failed creating upload destination dir: {err}");
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": "upload_write_failed" })),
        )
            .into_response();
    }

    let mut uploaded: Vec<String> = Vec::new();
    for (fname, tmp_path) in staged_files {
        let target = dest_dir.join(&fname);
        match move_or_copy_file(&tmp_path, &target).await {
            Ok(()) => {
                let rel = if subfolder.as_os_str().is_empty() {
                    fname
                } else {
                    format!("{}/{}", subfolder.to_string_lossy(), fname)
                };
                uploaded.push(rel);
            }
            Err(err) => {
                failed.push(format!("{fname}: {err}"));
            }
        }
    }

    if uploaded.is_empty() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({
                "error": "upload_write_failed",
                "failed": failed
            })),
        )
            .into_response();
    }

    let db = state.db.clone();
    let cache = state.config.cache_dir();
    let lib_id = id.clone();
    let scan = tokio::task::spawn_blocking(move || scan_library(&db, &cache, &lib_id))
        .await
        .ok()
        .and_then(Result::ok);

    (
        StatusCode::CREATED,
        Json(serde_json::json!({ "uploaded": uploaded, "failed": failed, "scan": scan })),
    )
        .into_response()
}

#[derive(serde::Serialize)]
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
) -> impl IntoResponse {
    if !user_can_manage_library(&state.db, &user, &id).unwrap_or(false) {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "forbidden" })),
        )
            .into_response();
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
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub async fn upsert_library_member(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<UpsertLibraryMemberRequest>,
) -> impl IntoResponse {
    if !user_can_manage_library(&state.db, &user, &id).unwrap_or(false) {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "forbidden" })),
        )
            .into_response();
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
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub async fn remove_library_member(
    State(state): State<AppState>,
    user: AuthUser,
    Path((id, member_user_id)): Path<(String, String)>,
) -> impl IntoResponse {
    if !user_can_manage_library(&state.db, &user, &id).unwrap_or(false) {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "forbidden" })),
        )
            .into_response();
    }
    match state.db.with_conn(|c| {
        c.execute(
            "DELETE FROM library_members WHERE library_id = ?1 AND user_id = ?2",
            params![id, member_user_id],
        )
    }) {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}
