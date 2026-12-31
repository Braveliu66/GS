mod engine;
mod import;
mod masks;
mod model;
mod pair;
use anyhow::{Context, Result, ensure};
use axum::{
    Json, Router,
    body::Body,
    extract::{DefaultBodyLimit, Multipart, Path as Params, Request, State},
    http::{HeaderValue, Method, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use engine::Job;
use model::*;
use serde::Deserialize;
use serde_json::json;
use std::{
    collections::HashMap,
    env,
    fs::{self, File},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};
use tokio::sync::{Semaphore, mpsc};
use tokio_util::sync::CancellationToken;
use tower_http::services::{ServeDir, ServeFile};

#[derive(Default)]
struct Index {
    projects: HashMap<String, Project>,
    jobs: HashMap<String, CancellationToken>,
    warnings: Vec<String>,
}
type App = Arc<Shared>;
struct Shared {
    home: PathBuf,
    engine: Engine,
    index: Mutex<Index>,
    sender: mpsc::UnboundedSender<Job>,
    _file_lock: File,
    imports: Semaphore,
    pairing: pair::Controller,
}
impl Shared {
    fn open(home: PathBuf, engine: Engine) -> Result<(App, mpsc::UnboundedReceiver<Job>)> {
        fs::create_dir_all(&home)?;
        let lock = File::options()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(home.join(".lock"))?;
        fs2::FileExt::try_lock_exclusive(&lock).context("作品库已由另一个拾景工作台打开")?;
        let mut index = Index::default();
        for entry in fs::read_dir(&home)? {
            let e = entry?;
            if !e.file_type()?.is_dir() || !valid_id(&e.file_name().to_string_lossy()) {
                continue;
            }
            let mut p = match Project::load(&e.path()) {
                Ok(p) => p,
                Err(err) => {
                    tracing::warn!("无法载入 {:?} {err:#}", e.file_name());
                    index.warnings.push(format!(
                        "作品 {} 的项目记录无法读取，已保留原文件",
                        e.file_name().to_string_lossy()
                    ));
                    continue;
                }
            };
            if p.status.busy() && !p.versions.is_empty() {
                p.change(
                    Status::Failed,
                    "上次处理被中断",
                    Some("可重新生成，之前的成品和原片已保留".into()),
                );
                p.save(&home)?;
            }
            index.projects.insert(p.id.clone(), p);
        }
        let (sender, rx) = mpsc::unbounded_channel();
        Ok((
            Arc::new(Self {
                home,
                engine,
                index: Mutex::new(index),
                sender,
                _file_lock: lock,
                imports: Semaphore::new(1),
                pairing: pair::Controller::default(),
            }),
            rx,
        ))
    }
    fn project(&self, id: &str) -> Result<Project> {
        self.index
            .lock()
            .unwrap()
            .projects
            .get(id)
            .cloned()
            .context("找不到这个作品")
    }
    fn modify(&self, id: &str, change: impl FnOnce(&mut Project) -> Result<()>) -> Result<Project> {
        let mut db = self.index.lock().unwrap();
        let mut p = db.projects.get(id).cloned().context("找不到这个作品")?;
        change(&mut p)?;
        p.save(&self.home)?;
        db.projects.insert(p.id.clone(), p.clone());
        Ok(p)
    }
    fn submit(
        &self,
        mut p: Project,
        preset: Preset,
        batch: Option<&import::Prepared>,
    ) -> Result<Project> {
        let mut db = self.index.lock().unwrap();
        // Imports can run concurrently with displaying and activating another version.
        if let Some(existing) = db.projects.get(&p.id) {
            ensure!(!existing.status.busy(), "这个作品正在处理，请稍后重试");
            if let Some(batch) = batch {
                ensure!(
                    existing.images.len() == batch.base_count,
                    "已有其他照片导入，请重试"
                );
                p.versions.clone_from(&existing.versions);
                p.active_version.clone_from(&existing.active_version);
                p.mask_overrides.clone_from(&existing.mask_overrides);
            } else {
                let mask_mode = p.mask_mode;
                p = existing.clone();
                p.mask_mode = mask_mode;
            }
        }
        p.queue(preset, &self.engine, batch.is_some())?;
        if let Some(b) = batch {
            b.install(&self.home)?
        }
        p.save(&self.home)?;
        db.projects.insert(p.id.clone(), p.clone());
        if p.status == Status::Queued {
            let v = p.versions[0].id.clone();
            let cancel = CancellationToken::new();
            db.jobs.insert(v.clone(), cancel.clone());
            self.sender
                .send(Job {
                    project: p.id.clone(),
                    version: v,
                    cancel,
                })
                .context("任务队列不可用，请重启工作台")?;
        }
        Ok(p)
    }
    fn cancel(&self, id: &str) -> Result<Project> {
        let mut db = self.index.lock().unwrap();
        let mut p = db.projects.get(id).cloned().context("找不到这个作品")?;
        ensure!(p.status.busy(), "当前没有需取消的任务");
        let v = p.versions[0].id.clone();
        let token = db.jobs.get(&v).context("找不到任务")?;
        token.cancel();
        if p.status == Status::Queued {
            p.change(Status::Cancelled, "已取消，原片已保留", None);
            db.jobs.remove(&v);
        } else {
            p.change(Status::Running, "正在停止引擎", None);
        }
        p.save(&self.home)?;
        db.projects.insert(p.id.clone(), p.clone());
        Ok(p)
    }
}

struct ApiError(anyhow::Error);
impl<E: Into<anyhow::Error>> From<E> for ApiError {
    fn from(e: E) -> Self {
        Self(e.into())
    }
}
impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":format!("{:#}",self.0)})),
        )
            .into_response()
    }
}
type Api<T> = Result<T, ApiError>;
async fn state(State(app): State<App>) -> Json<serde_json::Value> {
    let db = app.index.lock().unwrap();
    let mut projects: Vec<_> = db.projects.values().collect();
    projects.sort_by_key(|p| std::cmp::Reverse(p.created_at));
    Json(json!({"engine":app.engine,"projects":projects,"warnings":db.warnings}))
}
async fn upload(app: App, existing: Option<Project>, multipart: Multipart) -> Api<Json<Project>> {
    if existing.as_ref().is_some_and(|p| p.status.busy()) {
        return Err(anyhow::anyhow!("正在重建，完成后可继续补拍").into());
    }
    let _permit = app.imports.acquire().await?;
    let batch = import::receive(&app.home, multipart).await?;
    let prepared = tokio::task::spawn_blocking(move || import::prepare(batch, existing)).await??;
    Ok(Json(app.submit(
        prepared.project.clone(),
        prepared.preset,
        Some(&prepared),
    )?))
}
async fn create(State(app): State<App>, form: Multipart) -> Api<Json<Project>> {
    upload(app, None, form).await
}
async fn append(
    State(app): State<App>,
    Params(id): Params<String>,
    form: Multipart,
) -> Api<Json<Project>> {
    let p = app.project(&id)?;
    upload(app, Some(p), form).await
}
#[derive(Deserialize)]
struct Settings {
    preset: Preset,
    mask_mode: Option<MaskMode>,
}
async fn rebuild(
    State(app): State<App>,
    Params(id): Params<String>,
    Json(body): Json<Settings>,
) -> Api<Json<Project>> {
    let mut p = app.project(&id)?;
    p.mask_mode = body.mask_mode.unwrap_or(p.mask_mode);
    Ok(Json(app.submit(p, body.preset, None)?))
}
async fn cancel(State(app): State<App>, Params(id): Params<String>) -> Api<Json<Project>> {
    Ok(Json(app.cancel(&id)?))
}
#[derive(Deserialize)]
struct Selection {
    version: String,
}
async fn activate(
    State(app): State<App>,
    Params(id): Params<String>,
    Json(body): Json<Selection>,
) -> Api<Json<Project>> {
    Ok(Json(
        app.modify(&id, |p| p.activate(&body.version, &app.home))?,
    ))
}
async fn stream(path: PathBuf, request: Request) -> Api<Response> {
    let response = ServeFile::new(path).try_call(request).await?;
    Ok(response.map(Body::new))
}
type Three = Params<(String, String, String)>;
async fn photo(State(app): State<App>, Params((id, img, key)): Three, r: Request) -> Api<Response> {
    let p = app.project(&id)?;
    let image = p
        .images
        .iter()
        .find(|f| f.id == img)
        .context("照片不存在")?;
    if key != "thumb.jpg" && key != image.original {
        return Ok(StatusCode::NOT_FOUND.into_response());
    }
    stream(image.dir(&p.dir(&app.home)).join(key), r).await
}
async fn artifact(
    State(app): State<App>,
    Params((id, version, key)): Three,
    r: Request,
) -> Api<Response> {
    let p = app.project(&id)?;
    let v = p
        .versions
        .iter()
        .find(|v| v.id == version)
        .context("版本不存在")?;
    let dir = p.dir(&app.home).join("versions").join(version);
    if key == "views.json" && v.status.usable() {
        let file = dir.join("views.json");
        if !file.is_file() {
            return Ok(Json(json!([])).into_response());
        }
        return stream(file, r).await;
    }
    if key == "log.txt" {
        let mut text = format!(
            "{} · {}\n{}\n",
            v.engine,
            v.stage,
            v.error.as_deref().unwrap_or_default()
        );
        for log in [
            "log.txt",
            "errors.log",
            "out/report.json",
            "out/sfm.log",
            "out/repair.log",
            "out/train.log",
            "out/ply.log",
            "out/sog.log",
        ] {
            if let Ok(data) = tokio::fs::read(dir.join(log)).await {
                use std::fmt::Write;
                let tail = &data[data.len().saturating_sub(32768)..];
                let _ = writeln!(text, "\n--- {log} ---\n{}", String::from_utf8_lossy(tail));
            }
        }
        return Ok(text.into_response());
    }
    match key.as_str() {
        "report.json" => {}
        "model.ply" | "model.sog" | "cameras.json" if v.status.usable() => {}
        _ => return Ok(StatusCode::NOT_FOUND.into_response()),
    }
    stream(dir.join("out").join(key), r).await
}
#[derive(Deserialize, serde::Serialize)]
struct Pose {
    center: [f64; 3],
    distance: f64,
    yaw: f64,
    pitch: f64,
}
#[derive(Deserialize, serde::Serialize)]
struct View {
    title: String,
    point: Option<[f64; 3]>,
    pose: Pose,
}
async fn save_views(
    State(app): State<App>,
    Params((id, version, key)): Three,
    Json(views): Json<Vec<View>>,
) -> Api<Response> {
    let p = app.project(&id)?;
    if key != "views.json"
        || !p
            .versions
            .iter()
            .any(|v| v.id == version && v.status.usable())
    {
        return Ok(StatusCode::NOT_FOUND.into_response());
    }
    if views.len() > 500
        || views.iter().any(|v| {
            v.title.chars().count() > 100 || v.title.trim().is_empty() || v.pose.distance <= 0.0
        })
    {
        return Err(anyhow::anyhow!("标注或书签内容无效，最多保存 500 条").into());
    }
    let file = p
        .dir(&app.home)
        .join("versions")
        .join(version)
        .join("views.json");
    save_json(&file, &views)?;
    Ok(Json(json!({"saved":views.len()})).into_response())
}
async fn local_only(req: Request, next: Next) -> Response {
    let headers = req.headers();
    let host = headers
        .get(header::HOST)
        .and_then(|h| h.to_str().ok())
        .unwrap_or("");
    let local = matches!(host.split(':').next(), Some("127.0.0.1" | "localhost"));
    let origin = headers
        .get(header::ORIGIN)
        .is_none_or(|o| o == format!("http://{host}").as_str());
    let allowed = matches!(*req.method(), Method::GET | Method::HEAD)
        || (*req.method() == Method::POST && headers.get("x-shijing").is_some_and(|v| v == "1"));
    if !local || !origin || !allowed {
        return (
            StatusCode::FORBIDDEN,
            Json(json!({"error":"请从本机拾景工作台打开"})),
        )
            .into_response();
    }
    let mut response = next.run(req).await;
    let headers = response.headers_mut();
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(
        header::X_FRAME_OPTIONS,
        HeaderValue::from_static("SAMEORIGIN"),
    );
    headers.insert(
        "cross-origin-resource-policy",
        HeaderValue::from_static("same-origin"),
    );
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}
fn router(app: App, root: &Path) -> Router {
    let uploads = Router::new()
        .route("/api/projects", post(create))
        .route("/api/projects/{id}/append", post(append))
        .layer(DefaultBodyLimit::max(import::MAX_BODY));
    Router::new()
        .merge(uploads)
        .route("/api/state", get(state))
        .route(
            "/api/projects/{id}/masks/{version}/{file}",
            get(masks::load)
                .post(masks::save)
                .layer(DefaultBodyLimit::max(64 * 1024 * 1024)),
        )
        .route("/api/pair", get(pair::inspect).post(pair::open))
        .route("/api/pair/close", post(pair::close))
        .route("/api/projects/{id}/rebuild", post(rebuild))
        .route("/api/projects/{id}/activate", post(activate))
        .route("/api/projects/{id}/cancel", post(cancel))
        .route("/api/projects/{id}/photos/{img}/{file}", get(photo))
        .route(
            "/api/projects/{id}/versions/{version}/{file}",
            get(artifact).post(save_views),
        )
        .nest_service("/viewer", ServeDir::new(root.join("viewer/dist")))
        .fallback_service(ServeDir::new(root.join("web")))
        .layer(middleware::from_fn(local_only))
        .with_state(app)
}
fn full(path: PathBuf) -> Result<PathBuf> {
    Ok(std::path::absolute(path)?)
}
pub async fn serve() -> Result<()> {
    tracing_subscriber::fmt().with_ansi(false).init();
    let root = full(
        env::var_os("SHIJING_ROOT")
            .map(PathBuf::from)
            .unwrap_or(env::current_dir()?),
    )?;
    ensure!(
        root.join("web/index.html").is_file(),
        "请从拾景项目根目录启动或设置 SHIJING_ROOT"
    );
    let home = full(
        env::var_os("SHIJING_HOME")
            .map(PathBuf::from)
            .unwrap_or_else(|| root.join(".local/library")),
    )?;
    let custom = env::var_os("SHIJING_SPIRULA")
        .map(PathBuf::from)
        .map(full)
        .transpose()?;
    let engine = Engine::detect(&root, custom);
    if let Some(msg) = &engine.reason {
        tracing::warn!("{msg}");
    }
    let port: u16 = env::var("SHIJING_PORT")
        .unwrap_or_else(|_| "38380".to_string())
        .parse()?;
    let (app, rx) = Shared::open(home, engine)?;
    let socket = tokio::net::TcpListener::bind(("127.0.0.1", port)).await?;
    println!(
        "拾景工作台 http://{}  作品库 {}",
        socket.local_addr()?,
        app.home.display()
    );
    let worker = tokio::spawn(engine::worker(app.clone(), rx));
    axum::serve(socket, router(app.clone(), &root))
        .with_graceful_shutdown(async move {
            let _ = tokio::signal::ctrl_c().await;
            for token in app.index.lock().unwrap().jobs.values() {
                token.cancel();
            }
        })
        .await?;
    worker.abort();
    Ok(())
}

#[cfg(test)]
mod tests;
