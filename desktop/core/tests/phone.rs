//! A fake phone (same steps as the Android app) against the real core, over localhost.

use forklog_core::protocol::*;
use forklog_core::{Core, Events};
use serde_json::{json, Value};
use std::{
    net::{IpAddr, Ipv4Addr},
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{io::AsyncReadExt, io::AsyncWriteExt, net::TcpStream};

#[derive(Default)]
struct Recorder(Mutex<Vec<(String, Value)>>);

impl Events for Recorder {
    fn emit(&self, event: &str, payload: Value) {
        self.0.lock().unwrap().push((event.to_string(), payload));
    }
}

impl Recorder {
    fn has(&self, event: &str, f: impl Fn(&Value) -> bool) -> bool {
        self.0.lock().unwrap().iter().any(|(e, p)| e == event && f(p))
    }
}

fn key_of(uri: &str) -> [u8; 32] {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
    let k = uri.split("k=").nth(1).unwrap().split('&').next().unwrap();
    URL_SAFE_NO_PAD.decode(k).unwrap().try_into().unwrap()
}

struct Phone {
    sock: TcpStream,
    sealer: Sealer,
    opener: Opener,
}

impl Phone {
    async fn connect(port: u16, k: &[u8; 32]) -> Phone {
        let mut sock = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
        let salt = [7u8; 16];
        sock.write_all(&[&MAGIC[..], &salt].concat()).await.unwrap();
        let mut reply = [0u8; 20];
        sock.read_exact(&mut reply).await.unwrap();
        assert_eq!(&reply[..4], MAGIC);
        let (p2c, c2p) = derive(k, &salt, &reply[4..]);
        let mut p = Phone { sock, sealer: Sealer::new(&p2c), opener: Opener::new(&c2p) };
        p.send_json(json!({"t": "hello", "v": 1, "device": "FakePhone", "app": "0.2.9"})).await;
        assert_eq!(p.read().await.unwrap_json()["t"], "welcome");
        p
    }
    async fn send(&mut self, plain: Vec<u8>) {
        let sealed = self.sealer.seal(&plain);
        write_frame(&mut self.sock, &sealed).await.unwrap();
    }
    async fn send_json(&mut self, v: Value) {
        self.send(json_plain(&v)).await
    }
    async fn read(&mut self) -> Frame {
        let sealed = read_frame(&mut self.sock).await.unwrap();
        decode(&self.opener.open(&sealed).unwrap()).unwrap()
    }
}

trait UnwrapJson {
    fn unwrap_json(self) -> Value;
}
impl UnwrapJson for Frame {
    fn unwrap_json(self) -> Value {
        match self {
            Frame::Json(v) => v,
            other => panic!("expected JSON, got {other:?}"),
        }
    }
}

#[tokio::test]
async fn full_session() {
    let events = Arc::new(Recorder::default());
    let dl = tempfile::tempdir().unwrap();
    let core = Core::new(events.clone(), dl.path().to_path_buf());
    let pairing = core.start(Some(IpAddr::V4(Ipv4Addr::LOCALHOST))).await.unwrap();
    assert!(pairing.uri.starts_with("forklog1://127.0.0.1:"));
    assert!(pairing.qr_svg.contains("<svg"));
    let k = key_of(&pairing.uri);

    // a visitor with a wrong key is dropped, and the code keeps working
    let mut bad = TcpStream::connect(("127.0.0.1", pairing.port)).await.unwrap();
    bad.write_all(b"GET / HTTP/1.1\r\n\r\n__").await.unwrap();
    drop(bad);
    tokio::time::sleep(Duration::from_millis(100)).await;

    let mut phone = Phone::connect(pairing.port, &k).await;
    tokio::time::sleep(Duration::from_millis(50)).await;
    assert_eq!(core.device().as_deref(), Some("FakePhone"));
    assert_eq!(core.phone_app().as_deref(), Some("0.2.9"));
    assert!(events.has("log", |p| p["msg"].as_str().unwrap().contains("not a Forklog phone")));

    // the phone side: answer whatever the PC asks
    let upload = vec![9u8; 700_000];
    let up_path = dl.path().join("to-phone.bin");
    std::fs::write(&up_path, &upload).unwrap();
    let phone_task = tokio::spawn(async move {
        let file = vec![5u8; 600_000];
        let mut received = Vec::new();
        let mut installing: Option<u64> = None;
        phone.send_json(json!({"t": "ping"})).await;
        loop {
            match phone.read().await {
                Frame::Chunk(_, d) => received.extend(d),
                Frame::Json(v) => {
                    let id = v["id"].clone();
                    match v["t"].as_str().unwrap() {
                        "pong" => {}
                        "sources" => phone.send_json(json!({"t": "sources", "id": id, "sources": [{"key": "camera", "label": "Camera", "count": 1}]})).await,
                        "screen" => {
                            let rid = id.as_u64().unwrap() as u32;
                            phone.send_json(json!({"t": "screen", "id": id, "state": "asking"})).await;
                            phone.send_json(json!({"t": "screen", "id": id, "state": "on", "w": 576, "h": 1280})).await;
                            let frame = |flags: u8, pts: u64, nals: &[u8]| [&[flags][..], &pts.to_be_bytes(), nals].concat();
                            phone.send(chunk_plain(rid, &frame(1, 0, &[0, 0, 0, 1, 0x67, 0x42, 0xc0, 0x1e, 0, 0, 0, 1, 0x68, 0xce]))).await;
                            phone.send(chunk_plain(rid, &frame(2, 0, &[0, 0, 0, 1, 0x65, 1, 2, 3]))).await;
                            phone.send(chunk_plain(rid, &frame(0, 33_333, &[0, 0, 0, 1, 0x41, 4]))).await;
                            phone.send_json(json!({"t": "done", "id": id, "reason": "stopped on the phone"})).await;
                        }
                        "list" if v["after"] == "bye" => {
                            phone.send_json(json!({"t": "bye", "reason": "You stopped Forklog"})).await;
                            return;
                        }
                        "list" => phone.send_json(json!({"t": "list", "id": id, "items": [{"id": "1", "name": "a.jpg", "size": 600000, "mime": "image/jpeg", "type": "image", "date": 1, "source": "camera"}], "next": "1:1"})).await,
                        "thumb" if v["file"] == "nothumb" => phone.send_json(json!({"t": "error", "id": id, "code": "none", "msg": "none"})).await,
                        "thumb" => {
                            phone.send(chunk_plain(id.as_u64().unwrap() as u32, b"\xff\xd8jpeg")).await;
                            phone.send_json(json!({"t": "done", "id": id, "mime": "image/jpeg"})).await;
                        }
                        "get" => {
                            let rid = id.as_u64().unwrap() as u32;
                            phone.send_json(json!({"t": "meta", "id": id, "name": "../../evil/a.jpg", "size": file.len()})).await;
                            for c in file.chunks(MAX_CHUNK) {
                                phone.send(chunk_plain(rid, c)).await;
                            }
                            phone.send_json(json!({"t": "done", "id": id})).await;
                        }
                        "put" => assert_eq!(v["size"], 700_000),
                        "install" => {
                            assert_eq!(v["size"], 1234);
                            installing = id.as_u64();
                        }
                        "end" if installing == id.as_u64() => {
                            assert_eq!(received.len(), 700_000 + 1234);
                            phone.send_json(json!({"t": "installing", "id": id})).await;
                        }
                        "end" => {
                            assert_eq!(received.len(), 700_000);
                            // keep going: the update test sends more
                            phone.send_json(json!({"t": "saved", "id": id, "name": "to-phone (1).bin"})).await;
                        }
                        other => panic!("unexpected {other}"),
                    }
                }
            }
        }
    });

    let sources = core.sources().await.unwrap();
    assert_eq!(sources[0]["label"], "Camera");
    let page = core.list(Some("camera".into()), Some("image".into()), None).await.unwrap();
    assert_eq!(page["items"][0]["name"], "a.jpg");
    assert_eq!(page["next"], "1:1");
    let t = core.thumb("1".into()).await.unwrap().unwrap();
    assert!(!t.is_empty());
    assert_eq!(core.thumb("nothumb".into()).await.unwrap(), None);

    core.download(vec!["1".into()]);
    let wait = |f: Box<dyn Fn() -> bool>| async move {
        for _ in 0..100 {
            if f() {
                return true;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        false
    };
    let ev = events.clone();
    assert!(wait(Box::new(move || ev.has("transfer", |p| p["dir"] == "down" && p["state"] == "done"))).await);
    // the "../../evil/" part of the phone's name was dropped
    assert_eq!(std::fs::read(dl.path().join("a.jpg")).unwrap().len(), 600_000);
    assert!(!dl.path().join("a.jpg.part").exists());

    core.upload(vec![up_path]);
    let ev = events.clone();
    assert!(wait(Box::new(move || ev.has("transfer", |p| p["dir"] == "up" && p["state"] == "done" && p["name"] == "to-phone (1).bin"))).await);

    // an update: only .apk files, and the phone answers "installing"
    let not_apk = dl.path().join("notes.txt");
    std::fs::write(&not_apk, b"x").unwrap();
    core.update_phone(not_apk);
    let ev = events.clone();
    assert!(wait(Box::new(move || ev.has("transfer", |p| p["dir"] == "update" && p["state"] == "failed"))).await);
    let apk = dl.path().join("Forklog-0.2.9.apk");
    std::fs::write(&apk, vec![1u8; 1234]).unwrap();
    core.update_phone(apk);
    let ev = events.clone();
    assert!(wait(Box::new(move || ev.has("transfer", |p| p["dir"] == "update" && p["state"] == "done"))).await);

    // screen: asking → init (with the codec) → 2 segments → ended
    let seen: Arc<Mutex<Vec<String>>> = Arc::default();
    let log = seen.clone();
    core.screen_start(false, Arc::new(move |e| {
        log.lock().unwrap().push(match e {
            forklog_core::session::ScreenEvent::Asking => "asking".into(),
            forklog_core::session::ScreenEvent::Init { codec, width, height, .. } => format!("init {codec} {width}x{height}"),
            forklog_core::session::ScreenEvent::Segment(_) => "segment".into(),
            forklog_core::session::ScreenEvent::Ended(r) => format!("ended: {r}"),
            forklog_core::session::ScreenEvent::Config { .. } | forklog_core::session::ScreenEvent::Frame { .. } => "raw".into(),
        })
    }))
    .await
    .unwrap();
    let s2 = seen.clone();
    assert!(wait(Box::new(move || s2.lock().unwrap().iter().any(|x| x.starts_with("ended")))).await);
    assert_eq!(
        *seen.lock().unwrap(),
        vec!["asking", "init avc1.42C01E 576x1280", "segment", "segment", "ended: The phone stopped sharing its screen"]
    );

    // the fake phone says bye when asked (a test-only message)
    let _ = core.list(None, None, Some("bye".into())).await;
    phone_task.await.unwrap();
    let ev = events.clone();
    assert!(wait(Box::new(move || ev.has("status", |p| p["state"] == "disconnected" && p["reason"] == "You stopped Forklog"))).await);
    assert_eq!(core.device(), None);
}
