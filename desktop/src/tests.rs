use super::*;
use axum::body::to_bytes;
use image::{ImageBuffer, Rgb};
use serde_json::Value;
use std::io::{Cursor, Write};
use tempfile::TempDir;
use tower::ServiceExt;
use zip::{ZipWriter, write::SimpleFileOptions};

struct Test {
    app: App,
    router: Router,
    _rx: mpsc::UnboundedReceiver<Job>,
    temp: TempDir,
}
impl Test {
    fn new(engine: bool) -> Self {
        let temp = tempfile::tempdir().unwrap();
        let mut config = Engine::detect(temp.path(), None);
        if engine {
            config.available = true;
            config.reason = None;
        }
        let (app, _rx) = Shared::open(temp.path().into(), config).unwrap();
        let router = router(app.clone(), temp.path());
        Self {
            app,
            router,
            _rx,
            temp,
        }
    }
    async fn request(&self, path: &str, kind: &str, data: Vec<u8>) -> (StatusCode, Vec<u8>) {
        let req = Request::builder()
            .header("host", "127.0.0.1:38380")
            .header("x-shijing", "1")
            .uri(path)
            .method(if data.is_empty() { "GET" } else { "POST" })
            .header("content-type", kind)
            .body(Body::from(data))
            .unwrap();
        let res = self.router.clone().oneshot(req).await.unwrap();
        (
            res.status(),
            to_bytes(res.into_body(), 16 * 1024 * 1024)
                .await
                .unwrap()
                .to_vec(),
        )
    }
    async fn send(&self, path: &str, items: &[(&str, &str, Vec<u8>)]) -> (StatusCode, Value) {
        let mut buf = vec![];
        for (field, name, data) in items {
            write!(buf,"--boundary\r\nContent-Disposition: form-data; name=\"{field}\"; filename=\"{name}\"\r\n\r\n").unwrap();
            buf.extend(data);
            buf.extend(b"\r\n");
        }
        buf.extend(b"--boundary--\r\n");
        let (code, body) = self
            .request(path, "multipart/form-data; boundary=boundary", buf)
            .await;
        (code, serde_json::from_slice(&body).unwrap())
    }
    async fn four(&self) -> Project {
        let photos: Vec<_> = (1..=4).map(|i| ("files", "same.png", png(i))).collect();
        let (code, p) = self.send("/api/projects", &photos).await;
        assert_eq!(code, 200, "{p}");
        serde_json::from_value(p).unwrap()
    }
}
fn png(color: u8) -> Vec<u8> {
    let image = ImageBuffer::from_pixel(9, 6, Rgb([color, 42u8, 165]));
    let mut buf = Cursor::new(vec![]);
    image.write_to(&mut buf, image::ImageFormat::Png).unwrap();
    buf.into_inner()
}
fn archive(manifest: Value, path: &str, data: &[u8]) -> Vec<u8> {
    let mut zip = ZipWriter::new(Cursor::new(vec![]));
    zip.start_file("manifest.json", SimpleFileOptions::default())
        .unwrap();
    zip.write_all(&serde_json::to_vec(&manifest).unwrap())
        .unwrap();
    zip.start_file(path, SimpleFileOptions::default()).unwrap();
    zip.write_all(data).unwrap();
    zip.finish().unwrap().into_inner()
}
fn manifest() -> Value {
    json!({"schema_version":1,"mode":"space","name":"书房","images":[{"path":"images/test.png","role":"detail"}]})
}

#[tokio::test]
async fn zip_keeps_original_role_mode_and_skips_duplicates() {
    let t = Test::new(false);
    let data = png(8);
    let zip = archive(manifest(), "images/test.png", &data);
    let (code, p) = t
        .send("/api/projects", &[("files", "mobile.zip", zip.clone())])
        .await;
    assert_eq!(code, 200, "{p}");
    assert_eq!(p["mode"], "space");
    assert_eq!(p["name"], "书房");
    assert_eq!(p["images"][0]["role"], "detail");
    let id = p["id"].as_str().unwrap();
    let (code, bytes) = t
        .request(p["images"][0]["url"].as_str().unwrap(), "", vec![])
        .await;
    assert_eq!(code, 200);
    assert_eq!(bytes, data);
    let append = format!("/api/projects/{id}/append");
    let (code, _) = t
        .send(&append, &[("files", "mobile.zip", zip.clone())])
        .await;
    assert_eq!(code, 400);
    let (_, p) = t
        .send(
            &append,
            &[("files", "mobile.zip", zip), ("files", "same.png", png(7))],
        )
        .await;
    assert_eq!(p["images"].as_array().unwrap().len(), 2);
    assert_eq!(p["status"], "imported");
}
#[tokio::test]
async fn invalid_batch_rolls_back_without_extracting_paths() {
    let t = Test::new(false);
    let mut m = manifest();
    m["images"][0]["sha256"] = json!("mismatch");
    let mut repeated = manifest();
    repeated["images"]
        .as_array_mut()
        .unwrap()
        .push(manifest()["images"][0].clone());
    for z in [
        archive(m, "images/test.png", &png(1)),
        archive(manifest(), "../escape.png", &png(1)),
        archive(repeated, "images/test.png", &png(1)),
        archive(manifest(), "images/test.png", b"bad data"),
        vec![0; 38],
    ] {
        let (code, err) = t
            .send(
                "/api/projects",
                &[("files", "valid.png", png(4)), ("files", "bad.zip", z)],
            )
            .await;
        assert_eq!(code, 400, "{err}");
        assert!(err["error"].is_string());
    }
    assert!(t.app.index.lock().unwrap().projects.is_empty());
    assert_eq!(fs::read_dir(t.temp.path()).unwrap().count(), 1);
}
#[tokio::test]
async fn no_engine_keeps_photos_and_reports_reason() {
    let t = Test::new(false);
    let p = t.four().await;
    assert_eq!(p.status, Status::Imported);
    assert_eq!(p.images.len(), 4);
    assert!(p.versions.is_empty());
    assert!(!p.warnings.is_empty());
    assert!(t.app.submit(p, Preset::Quick, None).is_err());
}
#[tokio::test]
async fn cancel_queue_and_append_leave_previous_snapshot_untouched() {
    let t = Test::new(true);
    let p = t.four().await;
    assert_eq!(p.status, Status::Queued);
    assert_eq!(p.versions[0].image_ids.len(), 4);
    assert!(t.app.submit(p.clone(), Preset::Quick, None).is_err());
    assert_eq!(t.app.cancel(&p.id).unwrap().status, Status::Cancelled);
    let (_, u) = t
        .send(
            &format!("/api/projects/{}/append", p.id),
            &[("detail_files", "a.png", png(8))],
        )
        .await;
    assert_eq!(u["status"], "queued");
    assert_eq!(u["versions"][0]["image_ids"].as_array().unwrap().len(), 5);
    assert_eq!(u["versions"][1]["image_ids"].as_array().unwrap().len(), 4);
    assert_eq!(u["images"][4]["role"], "detail");
}
#[tokio::test]
async fn one_writer_and_recovery_after_interrupted_run() {
    let t = Test::new(true);
    let p = t.four().await;
    assert!(Shared::open(t.temp.path().into(), t.app.engine.clone()).is_err());
    let home = t.temp.path().to_owned();
    let cfg = t.app.engine.clone();
    let _temp = t.temp;
    drop(t.router);
    drop(t.app);
    let (new, _rx) = Shared::open(home, cfg).unwrap();
    let loaded = new.project(&p.id).unwrap();
    assert_eq!(loaded.status, Status::Failed);
    assert!(loaded.error.is_some());
    assert_eq!(loaded.images.len(), 4);
}
#[tokio::test]
async fn block_external_origin_bad_host_and_plain_form() {
    let t = Test::new(false);
    for (method, host, origin) in [
        ("GET", "foreign.invalid", ""),
        ("POST", "localhost", ""),
        ("GET", "127.0.0.1", "https://foreign.invalid"),
    ] {
        let mut req = Request::builder()
            .method(method)
            .uri("/api/state")
            .header("Host", host);
        if !origin.is_empty() {
            req = req.header("origin", origin)
        }
        let res = t
            .router
            .clone()
            .oneshot(req.body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(res.status(), 403);
    }
}
#[tokio::test]
async fn invalid_version_cannot_replace_active() {
    let t = Test::new(true);
    let mut p = t.four().await;
    p.change(Status::Ready, "完成", None);
    let v = p.versions[0].id.clone();
    p.versions[0].model_url = Some("model.ply".into());
    let path = p.dir(&t.app.home).join("versions").join(&v).join("out");
    assert!(p.activate(&v, &t.app.home).is_err());
    fs::create_dir_all(&path).unwrap();
    fs::write(path.join("model.ply"), b"test fixture").unwrap();
    p.activate(&v, &t.app.home).unwrap();
    p.queue(Preset::Quality, &t.app.engine, false).unwrap();
    p.change(Status::Failed, "失败", Some("显存不足".into()));
    assert!(p.activate(&p.versions[0].id.clone(), &t.app.home).is_err());
    assert_eq!(p.active_version, Some(v));
}
