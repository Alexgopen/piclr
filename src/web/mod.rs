use std::collections::HashSet;
use std::io;
use std::net::SocketAddr;
use std::path::PathBuf;

use axum::body::Body;
use axum::extract::{Path, Request, State};
use axum::http::header::{CACHE_CONTROL, CONTENT_LENGTH, CONTENT_TYPE, COOKIE, ORIGIN, SET_COOKIE};
use axum::http::{HeaderValue, Method, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{Html, IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::json;

use crate::app::AppContext;
use crate::domain::{DecisionSide, ImageEntry};
use crate::fs::{
    ApplyOutcome, ApplyPlan, ApplySummary, JournalSummary, build_apply_plan_with_destination,
    is_supported_image_path, list_recovery, media_type, read_indexed_image, resume_operation,
    run_apply_plan, scan_images,
};

const SESSION_COOKIE: &str = "piclr_session";
const INDEX_HTML: &str = include_str!("../../tauri-dist/index.html");
const APP_JS: &str = include_str!("../../assets/app.js");
const APP_CSS: &str = include_str!("../../assets/app.css");

#[derive(Clone)]
pub struct ServerSession {
    expected_host: String,
    ticket: String,
}

impl ServerSession {
    pub fn new(address: SocketAddr) -> io::Result<Self> {
        Ok(Self {
            expected_host: address.to_string(),
            ticket: format!(
                "{}{}",
                uuid::Uuid::new_v4().simple(),
                uuid::Uuid::new_v4().simple()
            ),
        })
    }

    pub fn bootstrap_url(&self, address: SocketAddr) -> String {
        format!("http://{address}/?session={}", self.ticket)
    }
}

#[derive(Clone)]
pub struct WebState {
    pub ctx: AppContext,
}

pub fn router(ctx: AppContext, session: ServerSession) -> Router {
    let state = WebState { ctx };
    Router::new()
        .route("/", get(index))
        .route("/assets/app.js", get(app_js))
        .route("/assets/app.css", get(app_css))
        .route("/api/state", get(get_state))
        .route("/api/source", post(select_source))
        .route("/api/target", post(set_target))
        .route("/api/classify", post(classify))
        .route("/api/like", post(set_liked))
        .route("/api/navigate", post(navigate))
        .route("/api/undo", post(undo))
        .route("/api/redo", post(redo))
        .route("/api/preflight", post(preflight))
        .route("/api/apply", post(apply))
        .route("/api/recovery/{id}/resume", post(resume))
        .route("/image/{id}", get(image_by_id))
        .with_state(state)
        .layer(middleware::from_fn_with_state(session, authorize_request))
}

async fn authorize_request(
    State(session): State<ServerSession>,
    request: Request,
    next: Next,
) -> Response {
    let origin = format!("http://{}", session.expected_host);
    let host_matches = request
        .headers()
        .get(axum::http::header::HOST)
        .and_then(|value| value.to_str().ok())
        == Some(session.expected_host.as_str());
    if !host_matches {
        return StatusCode::FORBIDDEN.into_response();
    }

    let path = request.uri().path();
    let method = request.method().clone();
    let query_ticket = request.uri().query().and_then(|query| {
        query
            .split('&')
            .find_map(|piece| piece.strip_prefix("session="))
    });
    let bootstrap =
        method == Method::GET && path == "/" && query_ticket == Some(session.ticket.as_str());
    if !bootstrap {
        let cookie_matches = request
            .headers()
            .get(COOKIE)
            .and_then(|value| value.to_str().ok())
            .is_some_and(|cookie| {
                cookie
                    .split(';')
                    .any(|part| part.trim() == format!("{SESSION_COOKIE}={}", session.ticket))
            });
        if !cookie_matches {
            return StatusCode::FORBIDDEN.into_response();
        }
    }

    let is_mutating = [Method::POST, Method::PUT, Method::PATCH, Method::DELETE]
        .iter()
        .any(|method| request.method() == method);
    if is_mutating {
        let origin_matches = request
            .headers()
            .get(ORIGIN)
            .and_then(|value| value.to_str().ok())
            == Some(origin.as_str());
        if !origin_matches {
            return StatusCode::FORBIDDEN.into_response();
        }
        if request
            .headers()
            .get("sec-fetch-site")
            .and_then(|value| value.to_str().ok())
            .is_some_and(|site| site != "same-origin")
        {
            return StatusCode::FORBIDDEN.into_response();
        }
    }

    if bootstrap {
        let mut response =
            (StatusCode::SEE_OTHER, [(axum::http::header::LOCATION, "/")]).into_response();
        let cookie = format!(
            "{SESSION_COOKIE}={}; Path=/; HttpOnly; SameSite=Strict",
            session.ticket
        );
        if let Ok(value) = HeaderValue::from_str(&cookie) {
            response.headers_mut().insert(SET_COOKIE, value);
        }
        add_security_headers(response.headers_mut());
        return response;
    }

    let mut response = next.run(request).await;
    add_security_headers(response.headers_mut());
    response
}

fn add_security_headers(headers: &mut axum::http::HeaderMap) {
    headers
        .entry(CACHE_CONTROL)
        .or_insert(HeaderValue::from_static("no-store"));
    headers.insert(
        "x-content-type-options",
        HeaderValue::from_static("nosniff"),
    );
    headers.insert("x-frame-options", HeaderValue::from_static("DENY"));
    headers.insert("referrer-policy", HeaderValue::from_static("no-referrer"));
    headers.insert(
        "permissions-policy",
        HeaderValue::from_static("camera=(), microphone=(), geolocation=()"),
    );
    headers.insert(
        "content-security-policy",
        HeaderValue::from_static("default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'"),
    );
}

async fn index() -> Html<&'static str> {
    Html(INDEX_HTML)
}

async fn app_js() -> Response {
    asset_response("text/javascript; charset=utf-8", APP_JS)
}

async fn app_css() -> Response {
    asset_response("text/css; charset=utf-8", APP_CSS)
}

fn asset_response(content_type: &'static str, body: &'static str) -> Response {
    let mut response = Response::new(Body::from(body));
    response
        .headers_mut()
        .insert(CONTENT_TYPE, HeaderValue::from_static(content_type));
    response
        .headers_mut()
        .insert(CACHE_CONTROL, HeaderValue::from_static("no-cache"));
    response
}

#[derive(Serialize)]
struct UiState {
    source: Option<String>,
    target: Option<String>,
    index: usize,
    total: usize,
    current: Option<UiImage>,
    images: Vec<UiImage>,
    left: usize,
    right: usize,
    unclassified: usize,
    applied_left: usize,
    applied_right: usize,
    remaining: usize,
    pending_staged: usize,
    can_undo: bool,
    can_redo: bool,
    staged: Vec<StagedImage>,
    status: String,
    applying: bool,
    apply_preparing: bool,
    apply_total: usize,
    finished: bool,
    destination_ready: bool,
    recovery: Vec<JournalSummary>,
}

#[derive(Serialize)]
struct UiImage {
    id: String,
    path: String,
    size: u64,
    decision: Option<DecisionSide>,
    liked: bool,
    sha256_ready: bool,
    in_flight: bool,
}

#[derive(Serialize)]
struct StagedImage {
    id: String,
    path: String,
    side: DecisionSide,
    liked: bool,
    in_flight: bool,
}

async fn get_state(State(state): State<WebState>) -> impl IntoResponse {
    let applying = state.ctx.state.read().await.applying;
    let recovery = if applying {
        Vec::new()
    } else {
        list_recovery(state.ctx.journal_dir.clone()).await
    };
    let app = state.ctx.state.read().await;
    let (left, right, unclassified) = app.counts();
    let visible_images: Vec<_> = app
        .images
        .iter()
        .filter(|image| !app.in_flight.contains(&image.id))
        .collect();
    let current = app.current().map(|image| ui_image(image, false));
    let current_id = current.as_ref().map(|image| image.id.as_str());
    let index = current_id
        .and_then(|id| visible_images.iter().position(|image| image.id == id))
        .map(|index| index + 1)
        .unwrap_or(0);
    let images = visible_images
        .iter()
        .map(|image| ui_image(image, false))
        .collect();
    let staged = app
        .images
        .iter()
        .filter_map(|image| {
            image.decision.map(|side| StagedImage {
                id: image.id.clone(),
                path: image.relative_path.to_string_lossy().into_owned(),
                side,
                liked: image.liked,
                in_flight: app.in_flight.contains(&image.id),
            })
        })
        .collect();
    let pending_staged = app
        .images
        .iter()
        .filter(|image| image.decision.is_some() && !app.in_flight.contains(&image.id))
        .count();
    Json(UiState {
        source: app
            .source
            .as_ref()
            .map(|path| path.to_string_lossy().into_owned()),
        target: app
            .target
            .as_ref()
            .map(|path| path.to_string_lossy().into_owned()),
        index,
        total: app.total_images,
        current,
        images,
        left,
        right,
        unclassified,
        applied_left: app.applied_left,
        applied_right: app.applied_right,
        remaining: visible_images.len(),
        pending_staged,
        can_undo: !app.undo.is_empty(),
        can_redo: !app.redo.is_empty(),
        staged,
        status: app.status.clone(),
        applying: app.applying,
        apply_preparing: app.apply_preparing,
        apply_total: app.apply_total,
        finished: app.finished,
        destination_ready: app.destination_identity.is_some(),
        recovery,
    })
}

fn ui_image(image: &ImageEntry, in_flight: bool) -> UiImage {
    UiImage {
        id: image.id.clone(),
        path: image.relative_path.to_string_lossy().into_owned(),
        size: image.identity.size,
        decision: image.decision,
        liked: image.liked,
        sha256_ready: image.content_sha256.is_some(),
        in_flight,
    }
}

#[derive(Deserialize)]
struct PathPayload {
    path: String,
}

async fn select_source(
    State(state): State<WebState>,
    Json(payload): Json<PathPayload>,
) -> Response {
    {
        let app = state.ctx.state.read().await;
        if app.applying || app.apply_preparing {
            return api_error(StatusCode::CONFLICT, "A save is already running.");
        }
    }
    let path = PathBuf::from(payload.path);
    let result = scan_images(&path).await;
    match result {
        Ok((root, root_identity, images)) => {
            let mut app = state.ctx.state.write().await;
            if app.applying || app.apply_preparing {
                return api_error(StatusCode::CONFLICT, "A save is already running.");
            }
            app.source = Some(root.clone());
            app.source_identity = Some(root_identity);
            app.target = None;
            app.destination_identity = None;
            app.in_flight.clear();
            app.images = images;
            app.total_images = app.images.len();
            app.applied_left = 0;
            app.applied_right = 0;
            app.cursor = 0;
            app.undo.clear();
            app.redo.clear();
            app.finished = false;
            app.apply_total = 0;
            app.status = format!(
                "Found {} images. Your files are unchanged.",
                app.images.len()
            );
            Json(json!({"ok": true, "source": root.to_string_lossy()})).into_response()
        }
        Err(error) => api_error(StatusCode::BAD_REQUEST, &error),
    }
}

async fn set_target(State(state): State<WebState>, Json(payload): Json<PathPayload>) -> Response {
    let mut app = state.ctx.state.write().await;
    if app.applying || app.apply_preparing || app.finished {
        return api_error(StatusCode::CONFLICT, "This session cannot be changed now.");
    }
    let target = PathBuf::from(payload.path);
    if app.destination_identity.is_some() && app.target.as_ref() != Some(&target) {
        return api_error(
            StatusCode::CONFLICT,
            "The save location is fixed after the first batch in this sorting session.",
        );
    }
    app.target = Some(target);
    app.status = "Save location set. It will be created only after you confirm Save.".into();
    Json(json!({"ok": true})).into_response()
}

#[derive(Deserialize)]
struct DecisionPayload {
    side: DecisionSide,
}

#[derive(Deserialize)]
struct LikePayload {
    liked: bool,
}

async fn classify(State(state): State<WebState>, Json(payload): Json<DecisionPayload>) -> Response {
    let mut app = state.ctx.state.write().await;
    if app.apply_preparing || app.finished {
        return api_error(StatusCode::CONFLICT, "This session cannot be changed now.");
    }
    let Some(current) = app.current() else {
        return api_error(StatusCode::BAD_REQUEST, "Choose a source directory first.");
    };
    if current.content_sha256.is_none() {
        return api_error(
            StatusCode::CONFLICT,
            "Wait for the current image to load before classifying it.",
        );
    }
    if !app.classify(payload.side) {
        return api_error(StatusCode::CONFLICT, "Could not stage this classification.");
    }
    Json(json!({"ok": true})).into_response()
}

async fn set_liked(State(state): State<WebState>, Json(payload): Json<LikePayload>) -> Response {
    let mut app = state.ctx.state.write().await;
    if app.apply_preparing || app.finished {
        return api_error(StatusCode::CONFLICT, "This session cannot be changed now.");
    }
    let Some(current) = app.current() else {
        return api_error(StatusCode::BAD_REQUEST, "Choose a source directory first.");
    };
    if current.content_sha256.is_none() {
        return api_error(
            StatusCode::CONFLICT,
            "Wait for the current image to load before marking it liked.",
        );
    }
    if !app.set_liked(payload.liked) {
        return api_error(StatusCode::CONFLICT, "Could not update the like marker.");
    }
    Json(json!({"ok": true})).into_response()
}

#[derive(Deserialize)]
struct NavigationPayload {
    direction: String,
}

async fn navigate(
    State(state): State<WebState>,
    Json(payload): Json<NavigationPayload>,
) -> Response {
    let mut app = state.ctx.state.write().await;
    if app.apply_preparing || app.finished {
        return api_error(StatusCode::CONFLICT, "This session cannot be changed now.");
    }
    if !app.navigate(&payload.direction) {
        return api_error(StatusCode::BAD_REQUEST, "No image in that direction.");
    }
    Json(json!({"ok": true})).into_response()
}

async fn undo(State(state): State<WebState>) -> Response {
    let mut app = state.ctx.state.write().await;
    if !app.undo_last() {
        return api_error(
            StatusCode::CONFLICT,
            "There is no staged classification to undo.",
        );
    }
    Json(json!({"ok": true})).into_response()
}

async fn redo(State(state): State<WebState>) -> Response {
    let mut app = state.ctx.state.write().await;
    if !app.redo_last() {
        return api_error(
            StatusCode::CONFLICT,
            "There is no staged classification to redo.",
        );
    }
    Json(json!({"ok": true})).into_response()
}

async fn preflight(State(state): State<WebState>) -> Response {
    let app = state.ctx.state.read().await;
    if app.applying || app.apply_preparing || app.finished {
        return api_error(
            StatusCode::CONFLICT,
            "This sorting session is already complete.",
        );
    }
    let (left, right, unclassified) = app.counts();
    let preview = ApplySummary {
        source: app
            .source
            .as_ref()
            .map(|path| path.to_string_lossy().into_owned())
            .unwrap_or_else(|| "Not selected".into()),
        target: app
            .target
            .as_ref()
            .map(|path| path.to_string_lossy().into_owned())
            .unwrap_or_else(|| "Not selected".into()),
        left,
        right,
        liked: app
            .images
            .iter()
            .filter(|image| image.decision.is_some() && image.liked)
            .count(),
        unclassified,
        bytes: app
            .images
            .iter()
            .filter(|image| image.decision.is_some())
            .fold(0u64, |total, image| {
                total.saturating_add(image.identity.size)
            }),
    };
    let plan = build_apply_plan_with_destination(
        app.source.clone(),
        app.source_identity.clone(),
        app.target.clone(),
        app.images.clone(),
        app.destination_identity.clone(),
    )
    .await;
    match plan {
        Ok(plan) => Json(json!({"ok": true, "summary": plan.summary})).into_response(),
        Err(errors) => {
            Json(json!({"ok": false, "summary": preview, "errors": errors})).into_response()
        }
    }
}

async fn apply(State(state): State<WebState>) -> Response {
    let apply_guard = state.ctx.apply_lock.clone().lock_owned().await;
    let snapshot = {
        let mut app = state.ctx.state.write().await;
        if app.applying || app.apply_preparing || app.finished {
            return api_error(
                StatusCode::CONFLICT,
                "A save is already running or this sorting session is complete.",
            );
        }
        if !app
            .images
            .iter()
            .any(|image| image.decision.is_some() && !app.in_flight.contains(&image.id))
        {
            return api_error(
                StatusCode::CONFLICT,
                "Swipe at least one image left or right before saving.",
            );
        }
        app.apply_preparing = true;
        app.status = "Checking your selected images and save location…".into();
        (
            app.source.clone(),
            app.source_identity.clone(),
            app.target.clone(),
            app.images.clone(),
            app.destination_identity.clone(),
        )
    };
    let plan = build_apply_plan_with_destination(
        snapshot.0,
        snapshot.1,
        snapshot.2,
        snapshot.3,
        snapshot.4.clone(),
    )
    .await;
    let plan: ApplyPlan = match plan {
        Ok(plan) => plan,
        Err(errors) => {
            let mut app = state.ctx.state.write().await;
            app.apply_preparing = false;
            app.status = errors.join(" ");
            return (
                StatusCode::UNPROCESSABLE_ENTITY,
                Json(json!({"ok": false, "errors": errors})),
            )
                .into_response();
        }
    };
    let batch_ids: HashSet<String> = plan
        .files
        .iter()
        .map(|file| file.image_id.clone())
        .collect();
    let batch_total = plan.files.len();
    {
        let mut app = state.ctx.state.write().await;
        app.apply_preparing = false;
        app.applying = true;
        app.apply_total = batch_total;
        app.in_flight.extend(batch_ids.iter().cloned());
        app.undo
            .retain(|change| !batch_ids.contains(&change.image_id));
        app.redo
            .retain(|change| !batch_ids.contains(&change.image_id));
        app.normalize_cursor();
        app.status =
            format!("Saving {batch_total} photos in the background. Keep sorting while it runs.");
    }

    let ctx = state.ctx.clone();
    tokio::spawn(async move {
        let _apply_guard = apply_guard;
        let outcome = run_apply_plan(plan, ctx.journal_dir.clone()).await;
        let mut app = ctx.state.write().await;
        let completed: HashSet<_> = outcome.moved_image_ids.iter().cloned().collect();
        let (moved_left, moved_right) = app
            .images
            .iter()
            .filter(|image| completed.contains(&image.id))
            .fold((0usize, 0usize), |(left, right), image| {
                match image.decision {
                    Some(DecisionSide::Left) => (left + 1, right),
                    Some(DecisionSide::Right) => (left, right + 1),
                    None => (left, right),
                }
            });
        app.applied_left += moved_left;
        app.applied_right += moved_right;
        app.images.retain(|image| !completed.contains(&image.id));
        app.in_flight.retain(|id| !batch_ids.contains(id));
        if let Some(destination) = outcome.destination_identity.clone() {
            app.destination_identity = Some(destination);
        }
        app.applying = false;
        app.apply_total = 0;
        app.finished = app.images.is_empty();
        app.normalize_cursor();
        app.status = match &outcome.error {
            Some(error) => format!(
                "Save stopped after moving {} of {} photos. {error} Remaining choices are ready for review.",
                outcome.moved, outcome.total
            ),
            None if app.finished => format!("Saved {} photos. Sorting is complete.", outcome.moved),
            None => format!(
                "Saved {} photos. {} remain to review; you can save another batch when ready.",
                outcome.moved,
                app.images.len()
            ),
        };
    });

    (
        StatusCode::ACCEPTED,
        Json(json!({"ok": true, "started": true, "total": batch_total})),
    )
        .into_response()
}

async fn resume(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    let _apply_guard = state.ctx.apply_lock.lock().await;
    {
        let mut app = state.ctx.state.write().await;
        if app.applying || app.apply_preparing {
            return api_error(StatusCode::CONFLICT, "An operation is already running.");
        }
        app.applying = true;
        app.apply_preparing = true;
    }
    let outcome: ApplyOutcome = resume_operation(state.ctx.journal_dir.clone(), id).await;
    let mut app = state.ctx.state.write().await;
    app.applying = false;
    app.apply_preparing = false;
    if let Some(destination) = outcome.destination_identity.clone() {
        app.destination_identity = Some(destination);
    }
    app.finished = app.images.is_empty();
    app.status = outcome_text(&outcome);
    Json(json!({"ok": outcome.success, "outcome": outcome})).into_response()
}

fn outcome_text(outcome: &ApplyOutcome) -> String {
    match &outcome.error {
        Some(error) => format!(
            "Save stopped after moving {} of {} photos. {error}",
            outcome.moved, outcome.total
        ),
        None => format!(
            "Saved {} photos. Unsorted originals remain in the source folder.",
            outcome.moved
        ),
    }
}

async fn image_by_id(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    let (source, source_identity, relative, identity, expected_hash) = {
        let app = state.ctx.state.read().await;
        let Some(source) = app.source.clone() else {
            return StatusCode::NOT_FOUND.into_response();
        };
        let Some(source_identity) = app.source_identity.clone() else {
            return StatusCode::NOT_FOUND.into_response();
        };
        let Some(image) = app.images.iter().find(|image| image.id == id) else {
            return StatusCode::NOT_FOUND.into_response();
        };
        (
            source,
            source_identity,
            image.relative_path.clone(),
            image.identity.clone(),
            image.content_sha256.clone(),
        )
    };
    if !is_supported_image_path(&relative) {
        return StatusCode::NOT_FOUND.into_response();
    }
    let read_source = source.clone();
    let read_source_identity = source_identity.clone();
    let read_relative = relative.clone();
    let read_identity = identity.clone();
    let expected = expected_hash.clone();
    let loaded = tokio::task::spawn_blocking(move || {
        read_indexed_image(
            &read_source,
            &read_source_identity,
            &read_relative,
            &read_identity,
            expected.as_deref(),
        )
    })
    .await;
    let (bytes, hash) = match loaded {
        Ok(Ok(value)) => value,
        _ => return StatusCode::NOT_FOUND.into_response(),
    };
    {
        let mut app = state.ctx.state.write().await;
        if let Some(image) = app.images.iter_mut().find(|image| image.id == id) {
            if image.identity != identity
                || image
                    .content_sha256
                    .as_ref()
                    .is_some_and(|known| known != &hash)
            {
                return StatusCode::CONFLICT.into_response();
            }
            image.content_sha256 = Some(hash.clone());
        } else {
            return StatusCode::NOT_FOUND.into_response();
        }
    }
    let content_length = bytes.len().to_string();
    let mut response = Response::new(Body::from(bytes));
    *response.status_mut() = StatusCode::OK;
    // The media type is selected from the indexed extension, never from request input.
    let content_type = media_type(
        PathBuf::from(format!(
            "image.{}",
            relative
                .extension()
                .and_then(|extension| extension.to_str())
                .unwrap_or("")
        ))
        .as_path(),
    );
    response
        .headers_mut()
        .insert(CONTENT_TYPE, HeaderValue::from_static(content_type));
    response.headers_mut().insert(
        "x-content-type-options",
        HeaderValue::from_static("nosniff"),
    );
    response
        .headers_mut()
        .insert("x-piclr-sha256", HeaderValue::from_str(&hash).unwrap());
    response
        .headers_mut()
        .insert(CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response.headers_mut().insert(
        CONTENT_LENGTH,
        HeaderValue::from_str(&content_length).unwrap(),
    );
    response
}

fn api_error(status: StatusCode, message: &str) -> Response {
    (status, Json(json!({"ok": false, "error": message}))).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::to_bytes;
    use axum::http::{Request, header};
    use tower::ServiceExt;

    #[tokio::test]
    async fn rejects_wrong_host_and_requests_without_session_cookie() {
        let address: SocketAddr = "127.0.0.1:32123".parse().unwrap();
        let session = ServerSession {
            expected_host: address.to_string(),
            ticket: "a".repeat(64),
        };
        let app = router(AppContext::new(), session);
        let wrong_host = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/")
                    .header(header::HOST, "evil.example")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(wrong_host.status(), StatusCode::FORBIDDEN);
        let no_cookie = app
            .oneshot(
                Request::builder()
                    .uri("/api/state")
                    .header(header::HOST, address.to_string())
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(no_cookie.status(), StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn bootstrap_issues_strict_session_cookie_then_redirects() {
        let address: SocketAddr = "127.0.0.1:32124".parse().unwrap();
        let session = ServerSession {
            expected_host: address.to_string(),
            ticket: "b".repeat(64),
        };
        let app = router(AppContext::new(), session);
        let response = app
            .oneshot(
                Request::builder()
                    .uri(format!("/?session={}", "b".repeat(64)))
                    .header(header::HOST, address.to_string())
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::SEE_OTHER);
        let cookie = response
            .headers()
            .get(SET_COOKIE)
            .unwrap()
            .to_str()
            .unwrap();
        assert!(cookie.contains("HttpOnly"));
        assert!(cookie.contains("SameSite=Strict"));
        let _ = to_bytes(response.into_body(), usize::MAX).await.unwrap();
    }

    #[tokio::test]
    async fn rejects_wrong_origin_even_with_a_valid_session_cookie() {
        let address: SocketAddr = "127.0.0.1:32125".parse().unwrap();
        let ticket = "d".repeat(64);
        let session = ServerSession {
            expected_host: address.to_string(),
            ticket: ticket.clone(),
        };
        let app = router(AppContext::new(), session);
        let response = app
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/target")
                    .header(header::HOST, address.to_string())
                    .header(header::COOKIE, format!("{SESSION_COOKIE}={ticket}"))
                    .header(ORIGIN, "http://evil.example")
                    .header("sec-fetch-site", "cross-site")
                    .header(CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"path":"/tmp/new"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn image_endpoint_rejects_unknown_opaque_ids() {
        let address: SocketAddr = "127.0.0.1:32126".parse().unwrap();
        let ticket = "e".repeat(64);
        let session = ServerSession {
            expected_host: address.to_string(),
            ticket: ticket.clone(),
        };
        let app = router(AppContext::new(), session);
        let response = app
            .oneshot(
                Request::builder()
                    .uri("/image/../../etc/passwd")
                    .header(header::HOST, address.to_string())
                    .header(header::COOKIE, format!("{SESSION_COOKIE}={ticket}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::NOT_FOUND);
    }
}
