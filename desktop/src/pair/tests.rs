use super::*;

async fn sample() -> (App, Link, TempDir) {
    let temp = tempfile::tempdir().unwrap();
    let (app, _rx) = Shared::open(temp.path().into(), Engine::detect(temp.path(), None)).unwrap();
    let session = start(&app, Ipv4Addr::LOCALHOST, 0).await.unwrap();
    let link = Link {
        app: Arc::downgrade(&app),
        session,
    };
    (app, link, temp)
}
async fn pair(link: &Link, code: &str) -> StatusCode {
    exchange(State(link.clone()), Json(Code { code: code.into() }))
        .await
        .status()
}
#[tokio::test]
async fn one_time_pairing_hides_qr_after_accept_and_revokes() {
    let (app, link, _dir) = sample().await;
    let s = &link.session;
    *app.pairing.0.lock().await = Some(s.clone());
    assert!(
        inspect(State(app.clone())).await.0["qr"]
            .as_str()
            .unwrap()
            .starts_with("data:image/svg+xml;")
    );
    assert_eq!(pair(&link, "incorrect").await, 401);
    assert_eq!(pair(&link, &s.code).await, 200);
    assert_eq!(pair(&link, &s.code).await, 401);
    let status = inspect(State(app.clone())).await.0;
    assert!(status["qr"].is_null());
    assert_eq!(status["paired"], true);
    let _ = close(State(app)).await;
    assert!(s.stop.is_cancelled());
    assert_eq!(pair(&link, &s.code).await, 401);
}
#[tokio::test]
async fn only_local_private_network_adapters_allowed() {
    let (app, link, _dir) = sample().await;
    for address in [
        Ipv4Addr::LOCALHOST,
        Ipv4Addr::UNSPECIFIED,
        Ipv4Addr::new(192, 0, 2, 5),
    ] {
        assert!(
            open(State(app.clone()), Json(Address { address }))
                .await
                .is_err()
        );
    }
    link.session.stop.cancel();
}
#[tokio::test]
async fn resume_and_replay_protect_chunks_and_whole_file() {
    let (_app, link, _dir) = sample().await;
    let part = Bytes::from_static(b"abc");
    let sha = format!("{:x}", Sha256::digest(&part));
    let pkg = || Package {
        size: 6,
        sha256: "0".repeat(64),
    };
    assert_eq!(link.begin(pkg()).unwrap().0["offset"], 0);
    assert!(link.put(1, &sha, part.clone()).is_err());
    assert!(link.put(0, "bad", part.clone()).is_err());
    assert_eq!(link.put(0, &sha, part.clone()).unwrap().0["offset"], 3);
    assert_eq!(link.begin(pkg()).unwrap().0["offset"], 3);
    assert_eq!(link.put(0, &sha, part.clone()).unwrap().0["offset"], 3);
    assert!(link.commit().is_err());
    assert_eq!(link.put(3, &sha, part).unwrap().0["offset"], 6);
    assert!(link.commit().is_err());
    assert_eq!(link.begin(pkg()).unwrap().0["offset"], 0);
    link.session.stop.cancel();
}
