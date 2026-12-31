//! A separate, opt-in, single-project transfer service. No workbench routes are exposed.
use super::*;
#[cfg(test)]
mod tests;
use axum::{body::Bytes, extract::Query, http::HeaderMap};
use base64::{Engine as _, engine::general_purpose::STANDARD};
use hyper_util::{rt::TokioIo, service::TowerToHyperService};
use qrcode::{QrCode, render::svg};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    io::{Seek, SeekFrom, Write},
    net::{IpAddr, Ipv4Addr},
    sync::Weak,
    time::Duration,
};
use subtle::ConstantTimeEq;
use tempfile::TempDir;
use tokio::{net::TcpListener, sync::Mutex as AsyncMutex};
use tokio_rustls::{
    TlsAcceptor,
    rustls::{ServerConfig, pki_types::PrivatePkcs8KeyDer},
};

const CHUNK: usize = 4 * 1024 * 1024;
const CODE_LIFE: u64 = 5 * 60 * 1000;
const SESSION_LIFE: u64 = 2 * 60 * 60 * 1000;

#[derive(Default)]
pub struct Controller(AsyncMutex<Option<Arc<Session>>>);
struct Session {
    address: Ipv4Addr,
    qr: String,
    code: String,
    token: String,
    started: u64,
    stop: CancellationToken,
    transfer: Mutex<Transfer>,
    writer: AsyncMutex<()>,
    #[cfg(test)]
    payload: String,
}
#[derive(Default)]
struct Transfer {
    paired: bool,
    attempts: usize,
    received: u64,
    total: u64,
    hash: String,
    dir: Option<TempDir>,
    project_id: Option<String>,
    version: Option<String>,
    error: Option<String>,
}
#[derive(Clone)]
struct Link {
    app: Weak<Shared>,
    session: Arc<Session>,
}

fn secret() -> String {
    format!("{}{}", uid(), uid())
}
fn equal(a: &str, b: &str) -> bool {
    a.as_bytes().ct_eq(b.as_bytes()).into()
}
fn addresses() -> Vec<Ipv4Addr> {
    let mut result: Vec<_> = if_addrs::get_if_addrs()
        .unwrap_or_default()
        .into_iter()
        .filter_map(|ifc| match ifc.ip() {
            IpAddr::V4(ip) if ip.is_private() => Some(ip),
            _ => None,
        })
        .collect();
    result.sort_unstable();
    result.dedup();
    result
}
impl Session {
    fn live(&self, t: &Transfer) -> bool {
        let life = if t.paired { SESSION_LIFE } else { CODE_LIFE };
        !self.stop.is_cancelled() && now() < self.started + life
    }
}
fn summary(s: Option<&Arc<Session>>) -> Json<Value> {
    let mut result = json!({"addresses":addresses(),"enabled":false,"address":null,"paired":false,"qr":null,
        "received":0,"total":0,"project_id":null,"error":null,"expires_at":null});
    if let Some(s) = s {
        let t = s.transfer.lock().unwrap();
        if s.live(&t) {
            result["enabled"] = true.into();
            result["address"] = s.address.to_string().into();
            result["paired"] = t.paired.into();
            if !t.paired {
                result["qr"] = json!(&s.qr);
            }
            result["expires_at"] =
                (s.started + if t.paired { SESSION_LIFE } else { CODE_LIFE }).into();
            result["total"] = t.total.into();
            result["received"] = t.received.into();
            result["project_id"] = json!(t.project_id);
            result["error"] = json!(t.error);
        }
    }
    Json(result)
}
pub async fn inspect(State(app): State<App>) -> Json<Value> {
    summary(app.pairing.0.lock().await.as_ref())
}
#[derive(Deserialize)]
pub struct Address {
    address: Ipv4Addr,
}
pub async fn open(State(app): State<App>, Json(body): Json<Address>) -> Api<Json<Value>> {
    if !addresses().contains(&body.address) {
        return Err(anyhow::anyhow!("请选择本机的局域网 IPv4 地址").into());
    }
    let mut guard = app.pairing.0.lock().await;
    if let Some(s) = guard.as_ref()
        && s.live(&s.transfer.lock().unwrap())
    {
        return Err(anyhow::anyhow!("已有接收任务，请先关闭上次配对").into());
    }
    let session = start(&app, body.address, 38381).await?;
    *guard = Some(session);
    Ok(summary(guard.as_ref()))
}
pub async fn close(State(app): State<App>) -> Json<Value> {
    let mut guard = app.pairing.0.lock().await;
    if let Some(s) = guard.take() {
        s.stop.cancel();
    }
    summary(None)
}
async fn start(app: &App, address: Ipv4Addr, port: u16) -> Result<Arc<Session>> {
    let listener = TcpListener::bind((address, port))
        .await
        .context("无法启动局域网接收，请检查网卡和端口")?;
    let address_port = listener.local_addr()?;
    let generated = rcgen::generate_simple_self_signed(vec![address.to_string()])?;
    let cert = generated.cert.der().clone();
    let sha = format!("{:x}", Sha256::digest(cert.as_ref()));
    let key = PrivatePkcs8KeyDer::from(generated.key_pair.serialize_der());
    // The pinned Windows GNU build uses ring. Its conventional TLS suites interoperate with
    // the Android client. Revisit this provider when the Windows build supports hybrid KX.
    #[expect(
        deprecated,
        reason = "rustls 0.23.49 warns that ring has no post-quantum support"
    )]
    let config = ServerConfig::builder_with_provider(Arc::new(
        tokio_rustls::rustls::crypto::ring::default_provider(),
    ))
    .with_safe_default_protocol_versions()?
    .with_no_client_auth()
    .with_single_cert(vec![cert], key.into())?;
    let tls = TlsAcceptor::from(Arc::new(config));
    let code = secret();
    let payload =
        json!({"v":1,"url":format!("https://{address_port}"),"sha256":sha,"code":code}).to_string();
    let svg = QrCode::new(payload.as_bytes())?
        .render::<svg::Color>()
        .min_dimensions(440, 440)
        .build();
    let qr = format!("data:image/svg+xml;base64,{}", STANDARD.encode(svg));
    let session = Arc::new(Session {
        address,
        qr,
        code,
        token: secret(),
        started: now(),
        stop: CancellationToken::new(),
        transfer: Mutex::default(),
        writer: AsyncMutex::default(),
        #[cfg(test)]
        payload,
    });
    let link = Link {
        app: Arc::downgrade(app),
        session: session.clone(),
    };
    let routes = Router::new()
        .route("/upload", post(init).put(chunk))
        .route("/finish", post(finish))
        .route("/status", get(status))
        .route("/model.sog", get(sog))
        .route("/model.ply", get(ply))
        .route("/cameras.json", get(cameras))
        .route_layer(middleware::from_fn_with_state(link.clone(), authorized))
        .route("/pair", post(exchange))
        .layer(DefaultBodyLimit::max(CHUNK))
        .with_state(link.clone());
    tokio::spawn(accept(listener, tls, routes, link));
    Ok(session)
}
async fn accept(listener: TcpListener, tls: TlsAcceptor, routes: Router, link: Link) {
    let s = link.session;
    let limit = Arc::new(Semaphore::new(8));
    let mut timer = tokio::time::interval(Duration::from_secs(1));
    loop {
        tokio::select! {
            _=s.stop.cancelled()=>break,
            _=timer.tick()=>{
                if !s.live(&s.transfer.lock().unwrap()) || link.app.strong_count()==0 {s.stop.cancel();break;}
            }
            result=listener.accept()=>{
                let Ok((stream,remote))=result else{ s.stop.cancel();break };
                if !matches!(remote.ip(),IpAddr::V4(ip) if ip.is_private() || (cfg!(test) && ip.is_loopback())){continue}
                let Ok(permit)=limit.clone().try_acquire_owned() else{continue};
                let (tls,stop,service)=(tls.clone(),s.stop.clone(),TowerToHyperService::new(routes.clone()));
                tokio::spawn(async move{
                    let _permit=permit;
                    let serve=async{
                        let Ok(Ok(stream))=tokio::time::timeout(Duration::from_secs(8),tls.accept(stream)).await else{return};
                        let _=hyper::server::conn::http1::Builder::new().max_buf_size(32768)
                            .serve_connection(TokioIo::new(stream),service).await;
                    };
                    tokio::select!{ _=stop.cancelled()=>{}, _=tokio::time::timeout(Duration::from_secs(600),serve)=>{} }
                });
            }
        }
    }
}
fn denied() -> Response {
    (
        StatusCode::UNAUTHORIZED,
        Json(json!({"error":"配对无效或已过期，请重新扫码"})),
    )
        .into_response()
}
#[derive(Deserialize)]
struct Code {
    code: String,
}
async fn exchange(State(link): State<Link>, Json(body): Json<Code>) -> Response {
    let s = &link.session;
    let mut t = s.transfer.lock().unwrap();
    if !s.live(&t) || t.paired || t.attempts >= 10 {
        return denied();
    }
    t.attempts += 1;
    if !equal(&body.code, &s.code) {
        return denied();
    }
    t.paired = true;
    Json(json!({"token":s.token})).into_response()
}
async fn authorized(State(link): State<Link>, req: Request, next: Next) -> Response {
    let s = &link.session;
    let ok = {
        let t = s.transfer.lock().unwrap();
        t.paired
            && s.live(&t)
            && req
                .headers()
                .get(header::AUTHORIZATION)
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.strip_prefix("Bearer "))
                .is_some_and(|v| equal(&s.token, v))
    };
    if !ok {
        return denied();
    }
    let mut res = next.run(req).await;
    res.headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    res
}
#[derive(Deserialize)]
struct Package {
    size: u64,
    sha256: String,
}
impl Link {
    fn app(&self) -> Result<App> {
        self.app.upgrade().context("工作台已退出")
    }
    fn begin(&self, data: Package) -> Result<Json<Value>> {
        let app = self.app()?;
        let mut t = self.session.transfer.lock().unwrap();
        ensure!(
            data.size > 0
                && data.size <= import::MAX_BODY as u64
                && data.sha256.len() == 64
                && data.sha256.bytes().all(|b| b.is_ascii_hexdigit()),
            "项目包大小或校验信息错误"
        );
        if t.total == 0 {
            ensure!(
                fs2::available_space(&app.home)? > data.size * 2 + 256 * 1024 * 1024,
                "电脑的作品库空间不足"
            );
            let dir = tempfile::Builder::new()
                .prefix("receive-")
                .tempdir_in(&app.home)?;
            File::create(dir.path().join("mobile.zip"))?;
            t.dir = Some(dir);
            t.total = data.size;
            t.hash = data.sha256.to_ascii_lowercase();
        }
        ensure!(
            t.hash.eq_ignore_ascii_case(&data.sha256) && t.total == data.size,
            "此会话只能续传同一个项目包"
        );
        Ok(Json(json!({"offset":t.received})))
    }
    fn put(&self, offset: u64, hash: &str, data: Bytes) -> Result<Json<Value>> {
        let mut t = self.session.transfer.lock().unwrap();
        ensure!(
            !data.is_empty()
                && data.len() <= CHUNK
                && offset <= t.received
                && offset + data.len() as u64 <= t.total
                && t.project_id.is_none(),
            "传输位置或分块大小错误"
        );
        ensure!(
            format!("{:x}", Sha256::digest(&data)).eq_ignore_ascii_case(hash),
            "分块校验失败"
        );
        let dir = t.dir.as_ref().context("请先声明项目包")?;
        let mut f = File::options()
            .read(true)
            .write(true)
            .open(dir.path().join("mobile.zip"))?;
        f.seek(SeekFrom::Start(offset))?;
        if offset < t.received {
            use std::io::Read;
            let mut previous = vec![0; data.len()];
            f.read_exact(&mut previous)?;
            ensure!(previous == data, "已接收的分块与重传内容不同");
        } else {
            f.write_all(&data)?;
            f.flush()?;
            t.received += data.len() as u64;
        }
        Ok(Json(json!({"offset":t.received})))
    }
    fn bound(&self) -> Result<(Project, Option<Version>)> {
        let t = self.session.transfer.lock().unwrap();
        let p = self
            .app()?
            .project(t.project_id.as_deref().context("项目尚未导入")?)?;
        let version = p
            .versions
            .iter()
            .find(|v| Some(&v.id) == t.version.as_ref())
            .cloned();
        Ok((p, version))
    }
    fn report(&self) -> Result<Json<Value>> {
        let (p, v) = self.bound()?;
        Ok(Json(json!({"id":p.id,"name":p.name,"mode":p.mode,
            "cameras":v.as_ref().is_some_and(|v|v.cameras_url.is_some()),
            "status":v.as_ref().map_or(Status::Imported,|v|v.status),
            "stage":v.as_ref().map_or("已保存原片",|v|v.stage.as_str()),
            "error":v.as_ref().and_then(|v|v.error.as_ref()),
            "model":v.as_ref().is_some_and(|v|v.sog_url.is_some()),
            "ply":v.as_ref().is_some_and(|v|v.model_url.is_some())})))
    }
    fn commit(&self) -> Result<Json<Value>> {
        let app = self.app()?;
        let s = &self.session;
        let (dir, hash) = {
            let mut t = s.transfer.lock().unwrap();
            if t.project_id.is_some() {
                drop(t);
                return self.report();
            }
            ensure!(t.received == t.total && t.total > 0, "项目包尚未传完");
            (t.dir.take().context("需要重新上传")?, t.hash.clone())
        };
        let attempt = || -> Result<Project> {
            let mut file = File::open(dir.path().join("mobile.zip"))?;
            let mut sha = Sha256::new();
            std::io::copy(&mut file, &mut sha)?;
            ensure!(
                format!("{:x}", sha.finalize()) == hash,
                "项目包校验失败，请重新发送"
            );
            drop(file);
            let batch = import::prepare_mobile(dir)?;
            ensure!(!s.stop.is_cancelled(), "传输授权已撤销");
            app.submit(batch.project.clone(), batch.preset, Some(&batch))
        };
        match attempt() {
            Ok(p) => {
                let mut t = s.transfer.lock().unwrap();
                t.version = p.versions.first().map(|v| v.id.clone());
                t.project_id = Some(p.id);
                t.error = None;
                drop(t);
                self.report()
            }
            Err(e) => {
                let mut t = s.transfer.lock().unwrap();
                t.total = 0;
                t.received = 0;
                t.error = Some(e.to_string());
                Err(e)
            }
        }
    }
}
async fn init(State(link): State<Link>, Json(data): Json<Package>) -> Api<Json<Value>> {
    let _permit = link.session.writer.lock().await;
    Ok(link.begin(data)?)
}
#[derive(Deserialize)]
struct Offset {
    offset: u64,
}
async fn chunk(
    State(link): State<Link>,
    Query(o): Query<Offset>,
    headers: HeaderMap,
    data: Bytes,
) -> Api<Json<Value>> {
    let hash = headers
        .get("x-sha256")
        .context("缺少分块校验值")?
        .to_str()?
        .to_owned();
    let writer = link.session.clone();
    let _permit = writer.writer.lock().await;
    Ok(tokio::task::spawn_blocking(move || link.put(o.offset, &hash, data)).await??)
}
async fn finish(State(link): State<Link>) -> Api<Json<Value>> {
    let app = link.app()?;
    let _permit = app.imports.acquire().await?;
    let s = link.session.clone();
    let _writer = s.writer.lock().await;
    Ok(tokio::task::spawn_blocking(move || link.commit()).await??)
}
async fn status(State(link): State<Link>) -> Api<Json<Value>> {
    Ok(link.report()?)
}
async fn model(link: Link, name: &str, req: Request) -> Api<Response> {
    let (p, v) = link.bound()?;
    let v = v
        .filter(|v| v.status.usable())
        .context("三维作品尚未生成")?;
    stream(
        p.dir(&link.app()?.home)
            .join("versions")
            .join(v.id)
            .join("out")
            .join(name),
        req,
    )
    .await
}
async fn sog(State(link): State<Link>, req: Request) -> Api<Response> {
    model(link, "model.sog", req).await
}
async fn ply(State(link): State<Link>, req: Request) -> Api<Response> {
    model(link, "model.ply", req).await
}
async fn cameras(State(link): State<Link>, req: Request) -> Api<Response> {
    model(link, "cameras.json", req).await
}

/// Loopback-only runner for Android JVM interop. Place its one-time credential in an ignored
/// directory and expire it on exit. No network adapter is exposed by this test.
#[cfg(test)]
#[tokio::test]
#[ignore = "requires a JVM client, the Vulkan runtime and a public mobile fixture"]
async fn jvm_interop() -> Result<()> {
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .unwrap()
        .to_owned();
    let home = root.join(".local/jvm-test");
    let (app, rx) = Shared::open(home.clone(), Engine::detect(&root, None))?;
    let worker = tokio::spawn(engine::worker(app.clone(), rx));
    let s = start(&app, Ipv4Addr::LOCALHOST, 0).await?;
    let credential = home.join("pair-test.json");
    fs::write(&credential, &s.payload)?;
    println!("Loopback fixture ready");
    for _ in 0..700 {
        tokio::time::sleep(Duration::from_secs(1)).await;
        if s.stop.is_cancelled() || !credential.exists() {
            break;
        }
    }
    s.stop.cancel();
    let _ = fs::remove_file(credential);
    worker.abort();
    Ok(())
}
