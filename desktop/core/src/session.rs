//! The PC side: shows a fresh code, accepts one phone, routes requests and streams files.
//! Nothing here logs file names or contents.

use crate::mp4::{Annexb, Muxer, Out, RawOut};
use crate::protocol::*;
use aes_gcm::aead::{rand_core::RngCore, OsRng};
use serde::Serialize;
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    net::{IpAddr, Ipv4Addr, UdpSocket},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU32, Ordering::SeqCst},
        Arc, Mutex,
    },
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, BufReader, BufWriter},
    net::{TcpListener, TcpStream},
    sync::{mpsc, oneshot},
    task::JoinHandle,
    time::timeout,
};

/// Fixed so a firewall rule only needs opening once.
pub const PORT: u16 = 47100;

/// How the core talks to the UI ("status", "transfer", "log").
pub trait Events: Send + Sync + 'static {
    fn emit(&self, event: &str, payload: Value);
}

#[derive(Serialize, Clone, Debug)]
pub struct Pairing {
    pub uri: String,
    pub host: String,
    pub port: u16,
    pub qr_svg: String,
}

enum Pending {
    Reply(oneshot::Sender<Result<Value>>),
    Stream(mpsc::UnboundedSender<StreamEv>),
}

enum StreamEv {
    Meta(Value),
    Chunk(Vec<u8>),
    Done,
    Error(String, String),
}

struct Conn {
    tx: mpsc::Sender<Vec<u8>>,
    pending: Arc<Mutex<HashMap<u32, Pending>>>,
    tasks: Vec<JoinHandle<()>>,
}

#[derive(Default)]
struct State {
    listener: Option<JoinHandle<()>>,
    conn: Option<Arc<Conn>>,
    device: Option<String>,
    app: Option<String>,
    /// The id of the running screen request.
    screen: Option<u32>,
}

/// What the screen view gets, in order: Asking (the phone shows its consent dialog), Init once,
/// then Segments, and Ended last.
pub enum ScreenEvent {
    Asking,
    Init { codec: String, width: u16, height: u16, data: Vec<u8> },
    Segment(Vec<u8>),
    /// WebCodecs mode instead of Init/Segment: a Config, then Annex-B frames.
    Config { codec: String, width: u16, height: u16, description: Vec<u8> },
    Frame { key: bool, pts: u64, data: Vec<u8> },
    Ended(String),
}

pub struct Core {
    events: Arc<dyn Events>,
    downloads: PathBuf,
    state: Mutex<State>,
    next_id: AtomicU32,
    /// Bumped by every start/stop, so a dying old connection can't touch the new one.
    generation: AtomicU32,
    thumbs: Mutex<HashMap<String, String>>,
}

fn es<E: std::fmt::Display>(e: E) -> String {
    e.to_string()
}

impl Core {
    pub fn new(events: Arc<dyn Events>, downloads: PathBuf) -> Arc<Self> {
        Arc::new(Self {
            events,
            downloads,
            state: Mutex::default(),
            next_id: AtomicU32::new(1),
            generation: AtomicU32::new(0),
            thumbs: Mutex::default(),
        })
    }

    pub fn downloads_dir(&self) -> &Path {
        &self.downloads
    }

    fn id(&self) -> u32 {
        self.next_id.fetch_add(1, SeqCst)
    }

    fn status(&self, state: &str, extra: Value) {
        let mut v = json!({ "state": state });
        if let (Some(o), Value::Object(e)) = (v.as_object_mut(), extra) {
            o.extend(e);
        }
        self.events.emit("status", v);
    }

    /// Starts listening with a fresh key. `host` overrides the LAN address (tests use 127.0.0.1).
    pub async fn start(self: &Arc<Self>, host: Option<IpAddr>) -> Result<Pairing> {
        self.stop();
        let ip = match host.or_else(lan_ip) {
            Some(ip) => ip,
            None => return Err("This PC isn't on a home network. Connect it to your Wi-Fi.".into()),
        };
        let listener = match TcpListener::bind((ip, PORT)).await {
            Ok(l) => l,
            Err(_) => TcpListener::bind((ip, 0)).await.map_err(|e| format!("Couldn't listen on {ip}: {e}"))?,
        };
        let port = listener.local_addr().map_err(es)?.port();
        let mut k = [0u8; 32];
        OsRng.fill_bytes(&mut k);
        let uri = pairing_uri(&ip.to_string(), port, &k, &pc_name());
        let qr_svg = qr_svg(&uri)?;
        let gen = self.generation.fetch_add(1, SeqCst) + 1;
        let me = self.clone();
        let handle = tokio::spawn(async move { me.accept_loop(listener, k, gen).await });
        self.state.lock().unwrap().listener = Some(handle);
        self.status("waiting", json!({}));
        Ok(Pairing { uri, host: ip.to_string(), port, qr_svg })
    }

    /// Closes the listener and any connection, silently.
    fn stop(&self) {
        self.generation.fetch_add(1, SeqCst);
        let mut s = self.state.lock().unwrap();
        if let Some(l) = s.listener.take() {
            l.abort();
        }
        if let Some(c) = s.conn.take() {
            c.tasks.iter().for_each(|t| t.abort());
            c.pending.lock().unwrap().clear();
        }
        s.device = None;
        s.app = None;
    }

    pub fn disconnect(&self) {
        self.stop();
        self.status("disconnected", json!({ "reason": "You disconnected" }));
    }

    async fn accept_loop(self: Arc<Self>, listener: TcpListener, k: [u8; 32], gen: u32) {
        loop {
            let (sock, addr) = match listener.accept().await {
                Ok(a) => a,
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(200)).await;
                    continue;
                }
            };
            match timeout(Duration::from_secs(10), handshake(sock, &k)).await {
                Ok(Ok((sock, sealer, opener, hello))) => {
                    if self.generation.load(SeqCst) == gen {
                        self.connected(sock, sealer, opener, hello, gen);
                    }
                    return; // one phone per code: the listener closes here
                }
                Ok(Err(e)) => self.events.emit("log", json!({ "msg": format!("Ignored {}: {e}", addr.ip()) })),
                Err(_) => self.events.emit("log", json!({ "msg": format!("Ignored {}: too slow", addr.ip()) })),
            }
        }
    }

    fn connected(self: &Arc<Self>, sock: TcpStream, sealer: Sealer, mut opener: Opener, hello: Hello, gen: u32) {
        let (r, w) = sock.into_split();
        let (tx, mut rx) = mpsc::channel::<Vec<u8>>(32);
        let pending: Arc<Mutex<HashMap<u32, Pending>>> = Arc::default();

        let writer = tokio::spawn(async move {
            let mut w = BufWriter::with_capacity(64 * 1024, w);
            let mut sealer = sealer;
            while let Some(plain) = rx.recv().await {
                if write_frame(&mut w, &sealer.seal(&plain)).await.is_err() {
                    break;
                }
            }
        });

        let me = self.clone();
        let pend = pending.clone();
        let pong = tx.clone();
        let reader = tokio::spawn(async move {
            let mut r = BufReader::with_capacity(64 * 1024, r);
            let reason = loop {
                // the phone pings every 30 s, so 100 s of silence means it's gone
                let sealed = match timeout(Duration::from_secs(100), read_frame(&mut r)).await {
                    Err(_) => break "The phone stopped answering".to_string(),
                    Ok(Err(_)) => break "The phone disconnected".to_string(),
                    Ok(Ok(b)) => b,
                };
                let frame = match opener.open(&sealed).and_then(|p| decode(&p)) {
                    Ok(f) => f,
                    Err(e) => break format!("Broken connection ({e})"),
                };
                match frame {
                    Frame::Json(v) => {
                        let t = v["t"].as_str().unwrap_or("").to_string();
                        match t.as_str() {
                            "ping" => {
                                let _ = pong.send(json_plain(&json!({ "t": "pong" }))).await;
                            }
                            "bye" => break v["reason"].as_str().unwrap_or("The phone stopped Forklog").to_string(),
                            _ => {
                                if let Some(id) = v["id"].as_u64() {
                                    dispatch(&pend, id as u32, &t, v);
                                }
                            }
                        }
                    }
                    Frame::Chunk(id, data) => {
                        if let Some(Pending::Stream(s)) = pend.lock().unwrap().get(&id) {
                            let _ = s.send(StreamEv::Chunk(data));
                        }
                    }
                }
            };
            me.lost(gen, &reason);
        });

        let mut s = self.state.lock().unwrap();
        s.listener = None;
        s.conn = Some(Arc::new(Conn { tx, pending, tasks: vec![writer, reader] }));
        s.device = Some(hello.device.clone());
        s.app = Some(hello.app.clone());
        drop(s);
        self.thumbs.lock().unwrap().clear();
        self.status("connected", json!({ "device": hello.device, "app": hello.app }));
    }

    fn lost(&self, gen: u32, reason: &str) {
        if self.generation.load(SeqCst) != gen {
            return;
        }
        let conn = {
            let mut s = self.state.lock().unwrap();
            s.device = None;
            s.app = None;
            s.conn.take()
        };
        if let Some(c) = conn {
            c.pending.lock().unwrap().clear(); // waiting requests fail with "Disconnected"
            c.tasks[0].abort();
            self.status("disconnected", json!({ "reason": reason }));
        }
    }

    pub fn device(&self) -> Option<String> {
        self.state.lock().unwrap().device.clone()
    }

    /** The phone's Forklog version. */
    pub fn phone_app(&self) -> Option<String> {
        self.state.lock().unwrap().app.clone()
    }

    fn conn(&self) -> Result<Arc<Conn>> {
        self.state.lock().unwrap().conn.clone().ok_or_else(|| "Not connected".to_string())
    }

    /// A request answered by one JSON message.
    async fn ask(&self, mut req: Value) -> Result<Value> {
        let c = self.conn()?;
        let id = self.id();
        req["id"] = json!(id);
        let (tx, rx) = oneshot::channel();
        c.pending.lock().unwrap().insert(id, Pending::Reply(tx));
        c.tx.send(json_plain(&req)).await.map_err(|_| "Not connected")?;
        match timeout(Duration::from_secs(60), rx).await {
            Err(_) => {
                c.pending.lock().unwrap().remove(&id);
                Err("The phone didn't answer".into())
            }
            Ok(Err(_)) => Err("Disconnected".into()),
            Ok(Ok(r)) => r,
        }
    }

    /// A request answered by meta/chunks/done.
    async fn stream(&self, mut req: Value) -> Result<(u32, mpsc::UnboundedReceiver<StreamEv>)> {
        let c = self.conn()?;
        let id = self.id();
        req["id"] = json!(id);
        let (tx, rx) = mpsc::unbounded_channel();
        c.pending.lock().unwrap().insert(id, Pending::Stream(tx));
        c.tx.send(json_plain(&req)).await.map_err(|_| "Not connected")?;
        Ok((id, rx))
    }

    async fn cancel(&self, id: u32) {
        if let Ok(c) = self.conn() {
            c.pending.lock().unwrap().remove(&id);
            let _ = c.tx.send(json_plain(&json!({ "t": "cancel", "id": id }))).await;
        }
    }

    pub async fn sources(&self) -> Result<Value> {
        Ok(self.ask(json!({ "t": "sources" })).await?["sources"].take())
    }

    pub async fn list(&self, source: Option<String>, kind: Option<String>, after: Option<String>) -> Result<Value> {
        let mut req = json!({ "t": "list", "limit": 120 });
        if let Some(s) = source {
            req["source"] = json!(s);
        }
        if let Some(k) = kind {
            req["type"] = json!(k);
        }
        if let Some(a) = after {
            req["after"] = json!(a);
        }
        let mut page = self.ask(req).await?;
        Ok(json!({ "items": page["items"].take(), "next": page["next"].take() }))
    }

    /// A base64 JPEG, or None when the file has no picture. Cached per connection.
    pub async fn thumb(&self, file: String) -> Result<Option<String>> {
        if let Some(t) = self.thumbs.lock().unwrap().get(&file) {
            return Ok(Some(t.clone()));
        }
        let (id, mut rx) = self.stream(json!({ "t": "thumb", "file": file, "size": 320 })).await?;
        let mut jpeg = Vec::new();
        loop {
            match timeout(Duration::from_secs(30), rx.recv()).await {
                Err(_) => {
                    self.cancel(id).await;
                    return Err("The phone didn't answer".into());
                }
                Ok(None) => return Err("Disconnected".into()),
                Ok(Some(StreamEv::Chunk(d))) => jpeg.extend(d),
                Ok(Some(StreamEv::Done)) => break,
                Ok(Some(StreamEv::Error(code, msg))) => return if code == "none" { Ok(None) } else { Err(msg) },
                Ok(Some(StreamEv::Meta(_))) => {}
            }
        }
        use base64::{engine::general_purpose::STANDARD, Engine};
        let b64 = STANDARD.encode(jpeg);
        let mut cache = self.thumbs.lock().unwrap();
        if cache.len() > 1500 {
            cache.clear();
        }
        cache.insert(file, b64.clone());
        Ok(Some(b64))
    }

    fn transfer(&self, key: &str, dir: &str, name: &str, done: u64, total: u64, state: &str, error: Option<&str>) {
        self.events.emit(
            "transfer",
            json!({ "key": key, "dir": dir, "name": name, "done": done, "total": total, "state": state, "error": error }),
        );
    }

    /// Asks the phone to share its screen. `sink` gets the video as raw H.264 frames for WebCodecs (`raw`),
    /// or as fragmented MP4 for MSE.
    pub async fn screen_start(self: &Arc<Self>, raw: bool, sink: Arc<dyn Fn(ScreenEvent) + Send + Sync>) -> Result<()> {
        self.screen_stop().await;
        let (id, mut rx) = self.stream(json!({ "t": "screen", "on": true })).await?;
        self.state.lock().unwrap().screen = Some(id);
        let me = self.clone();
        tokio::spawn(async move {
            let mut mux: Option<(Muxer, u16, u16)> = None;
            let mut frames: Option<(Annexb, u16, u16)> = None;
            let reason = loop {
                match rx.recv().await {
                    None => break "Stopped".to_string(),
                    Some(StreamEv::Meta(v)) => match v["state"].as_str() {
                        Some("asking") => sink(ScreenEvent::Asking),
                        Some("on") => {
                            let (w, h) = (v["w"].as_u64().unwrap_or(0) as u16, v["h"].as_u64().unwrap_or(0) as u16);
                            if raw {
                                frames = Some((Annexb::default(), w, h));
                            } else {
                                mux = Some((Muxer::new(w, h), w, h));
                            }
                        }
                        _ => {}
                    },
                    // [flags: 1 config, 2 key][pts µs, u64][H.264 Annex-B]
                    Some(StreamEv::Chunk(d)) if d.len() > 9 => {
                        let pts = u64::from_be_bytes(d[1..9].try_into().unwrap());
                        if let Some((a, w, h)) = frames.as_mut() {
                            for o in a.push(&d[9..], d[0] & 2 != 0) {
                                sink(match o {
                                    RawOut::Config { codec, description } => ScreenEvent::Config { codec, width: *w, height: *h, description },
                                    RawOut::Frame { key, data } => ScreenEvent::Frame { key, pts, data },
                                });
                            }
                        }
                        if let Some((m, w, h)) = mux.as_mut() {
                            for o in m.push(&d[9..], d[0] & 2 != 0, pts) {
                                sink(match o {
                                    Out::Init { codec, data } => ScreenEvent::Init { codec, width: *w, height: *h, data },
                                    Out::Segment(s) => ScreenEvent::Segment(s),
                                });
                            }
                        }
                    }
                    Some(StreamEv::Chunk(_)) => {}
                    Some(StreamEv::Done) => break "The phone stopped sharing its screen".to_string(),
                    Some(StreamEv::Error(_, msg)) => break msg,
                }
            };
            {
                let mut s = me.state.lock().unwrap();
                if s.screen == Some(id) {
                    s.screen = None;
                }
            }
            sink(ScreenEvent::Ended(reason));
        });
        Ok(())
    }

    /// A tap, swipe, scroll, system button or text for the phone (phase 3). `input` is the message without "t"/"id",
    /// e.g. {"a":"tap","x":0.5,"y":0.3}; coordinates are 0..1 of the video.
    pub async fn input(&self, mut input: Value) -> Result<()> {
        input["t"] = json!("input");
        self.ask(input).await.map(|_| ())
    }

    pub async fn screen_stop(&self) {
        let id = self.state.lock().unwrap().screen.take();
        if let Some(id) = id {
            self.cancel(id).await;
        }
    }

    /// Downloads files one after another into the downloads folder, reporting "transfer" events.
    pub fn download(self: &Arc<Self>, files: Vec<String>) {
        let me = self.clone();
        tokio::spawn(async move {
            for f in files {
                me.download_one(&f).await;
            }
        });
    }

    async fn download_one(&self, file: &str) {
        let key = format!("down-{}", self.id());
        let mut name = String::from("file");
        let mut total = 0u64;
        let mut part: Option<PathBuf> = None;
        let res: Result<()> = async {
            let (id, mut rx) = self.stream(json!({ "t": "get", "file": file })).await?;
            let mut out: Option<(tokio::fs::File, PathBuf)> = None;
            let mut done = 0u64;
            let mut last = Instant::now();
            loop {
                let ev = match timeout(Duration::from_secs(60), rx.recv()).await {
                    Err(_) => {
                        self.cancel(id).await;
                        return Err("The phone stopped sending".into());
                    }
                    Ok(None) => return Err("Disconnected".into()),
                    Ok(Some(ev)) => ev,
                };
                match ev {
                    StreamEv::Meta(v) => {
                        name = safe_name(v["name"].as_str().unwrap_or("file"));
                        total = v["size"].as_u64().unwrap_or(0);
                        tokio::fs::create_dir_all(&self.downloads).await.map_err(es)?;
                        let target = unique(&self.downloads, &name);
                        let p = target.with_file_name(format!("{}.part", target.file_name().unwrap().to_string_lossy()));
                        out = Some((tokio::fs::File::create(&p).await.map_err(es)?, target));
                        part = Some(p);
                        self.transfer(&key, "down", &name, 0, total, "running", None);
                    }
                    StreamEv::Chunk(d) => {
                        let (f, _) = out.as_mut().ok_or("Data before the file's name")?;
                        f.write_all(&d).await.map_err(es)?;
                        done += d.len() as u64;
                        if last.elapsed() > Duration::from_millis(200) {
                            last = Instant::now();
                            self.transfer(&key, "down", &name, done, total, "running", None);
                        }
                    }
                    StreamEv::Done => {
                        let (mut f, target) = out.take().ok_or("No file was sent")?;
                        f.flush().await.map_err(es)?;
                        drop(f);
                        tokio::fs::rename(part.take().unwrap(), &target).await.map_err(es)?;
                        self.transfer(&key, "down", &name, done, total.max(done), "done", None);
                        return Ok(());
                    }
                    StreamEv::Error(_, msg) => return Err(msg),
                }
            }
        }
        .await;
        if let Err(e) = res {
            if let Some(p) = part {
                let _ = tokio::fs::remove_file(p).await;
            }
            self.transfer(&key, "down", &name, 0, total, "failed", Some(&e));
        }
    }

    /// Sends files to the phone's Download/Forklog, one after another.
    pub fn upload(self: &Arc<Self>, paths: Vec<PathBuf>) {
        let me = self.clone();
        tokio::spawn(async move {
            for p in paths {
                me.send_one(&p, Outgoing::File).await;
            }
        });
    }

    /// Sends a new Forklog APK; the phone installs it after asking the user.
    pub fn update_phone(self: &Arc<Self>, apk: PathBuf) {
        let me = self.clone();
        tokio::spawn(async move { me.send_one(&apk, Outgoing::Update).await });
    }

    async fn send_one(&self, path: &Path, what: Outgoing) {
        let (dir, start, done_msg) = match what {
            Outgoing::File => ("up", "put", "saved"),
            Outgoing::Update => ("update", "install", "installing"),
        };
        let key = format!("{dir}-{}", self.id());
        let name = path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_else(|| "file".into());
        let mut total = 0u64;
        let res: Result<String> = async {
            let meta = tokio::fs::metadata(path).await.map_err(es)?;
            if !meta.is_file() {
                return Err("Folders can't be sent yet; zip it first".into());
            }
            if what == Outgoing::Update && !name.to_lowercase().ends_with(".apk") {
                return Err("Pick a Forklog .apk file".into());
            }
            total = meta.len();
            let c = self.conn()?;
            let id = self.id();
            let (tx, mut rx) = oneshot::channel();
            c.pending.lock().unwrap().insert(id, Pending::Reply(tx));
            let gone = |_| "Disconnected".to_string();
            c.tx.send(json_plain(&json!({ "t": start, "id": id, "name": name, "size": total }))).await.map_err(gone)?;
            self.transfer(&key, dir, &name, 0, total, "running", None);
            let mut f = tokio::fs::File::open(path).await.map_err(es)?;
            let mut buf = vec![0u8; MAX_CHUNK];
            let mut done = 0u64;
            let mut last = Instant::now();
            loop {
                match rx.try_recv() {
                    Ok(Err(e)) => return Err(e), // the phone refused (no space, too big…)
                    Ok(Ok(_)) => return Err("The phone answered too early".into()),
                    Err(oneshot::error::TryRecvError::Closed) => return Err("Disconnected".into()),
                    Err(oneshot::error::TryRecvError::Empty) => {}
                }
                let n = f.read(&mut buf).await.map_err(es)?;
                if n == 0 {
                    break;
                }
                c.tx.send(chunk_plain(id, &buf[..n])).await.map_err(gone)?;
                done += n as u64;
                if last.elapsed() > Duration::from_millis(200) {
                    last = Instant::now();
                    self.transfer(&key, dir, &name, done, total, "running", None);
                }
            }
            c.tx.send(json_plain(&json!({ "t": "end", "id": id }))).await.map_err(gone)?;
            match timeout(Duration::from_secs(120), rx).await {
                Err(_) => Err("The phone didn't confirm".into()),
                Ok(Err(_)) => Err("Disconnected".into()),
                Ok(Ok(r)) => {
                    let r = r?;
                    if r["t"] != done_msg {
                        return Err("Unexpected answer from the phone".into());
                    }
                    Ok(r["name"].as_str().unwrap_or(&name).to_string())
                }
            }
        }
        .await;
        match res {
            Ok(saved) => self.transfer(&key, dir, &saved, total, total, "done", None),
            Err(e) => self.transfer(&key, dir, &name, 0, total, "failed", Some(&e)),
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Outgoing {
    File,
    Update,
}

fn dispatch(pending: &Mutex<HashMap<u32, Pending>>, id: u32, t: &str, v: Value) {
    let mut map = pending.lock().unwrap();
    match map.get(&id) {
        Some(Pending::Stream(s)) => {
            let ev = match t {
                "meta" | "screen" => StreamEv::Meta(v),
                "done" => StreamEv::Done,
                "error" => StreamEv::Error(
                    v["code"].as_str().unwrap_or("io").to_string(),
                    v["msg"].as_str().unwrap_or("Failed on the phone").to_string(),
                ),
                _ => return,
            };
            let finished = !matches!(ev, StreamEv::Meta(_));
            let _ = s.send(ev);
            if finished {
                map.remove(&id);
            }
        }
        Some(Pending::Reply(_)) => {
            if let Some(Pending::Reply(tx)) = map.remove(&id) {
                let _ = tx.send(if t == "error" {
                    Err(v["msg"].as_str().unwrap_or("Failed on the phone").to_string())
                } else {
                    Ok(v)
                });
            }
        }
        None => {}
    }
}

/// The phone's model and Forklog version.
pub struct Hello {
    pub device: String,
    pub app: String,
}

type Handshake = (TcpStream, Sealer, Opener, Hello);

async fn handshake(mut sock: TcpStream, k: &[u8; 32]) -> Result<Handshake> {
    sock.set_nodelay(true).ok();
    let mut hello = [0u8; 20];
    sock.read_exact(&mut hello).await.map_err(|_| "not a Forklog phone")?;
    if &hello[..4] != MAGIC {
        return Err("not a Forklog phone".into());
    }
    let mut salt = [0u8; 16];
    OsRng.fill_bytes(&mut salt);
    sock.write_all(&[&MAGIC[..], &salt].concat()).await.map_err(es)?;
    let (p2c, c2p) = derive(k, &hello[4..], &salt);
    let mut opener = Opener::new(&p2c);
    let mut sealer = Sealer::new(&c2p);
    let first = opener.open(&read_frame(&mut sock).await.map_err(es)?)?;
    let Frame::Json(v) = decode(&first)? else { return Err("bad hello".into()) };
    if v["t"] != "hello" {
        return Err("bad hello".into());
    }
    write_frame(&mut sock, &sealer.seal(&json_plain(&json!({ "t": "welcome", "v": 1 })))).await.map_err(es)?;
    let clean = |key: &str, fallback: &str| -> String {
        v[key].as_str().unwrap_or(fallback).chars().filter(|c| !c.is_control()).take(40).collect()
    };
    Ok((sock, sealer, opener, Hello { device: clean("device", "Phone"), app: clean("app", "?") }))
}

/// The address other devices on the Wi-Fi reach this PC at (the interface of the default route).
fn lan_ip() -> Option<IpAddr> {
    let s = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
    s.connect((Ipv4Addr::new(8, 8, 8, 8), 80)).ok()?; // no packet is sent
    match s.local_addr().ok()?.ip() {
        IpAddr::V4(v4) if v4.is_private() => Some(IpAddr::V4(v4)),
        _ => None,
    }
}

fn pc_name() -> String {
    let raw = std::env::var("COMPUTERNAME")
        .ok()
        .or_else(|| std::fs::read_to_string("/etc/hostname").ok())
        .or_else(|| std::env::var("HOSTNAME").ok())
        .unwrap_or_default();
    let name: String = raw.trim().chars().filter(|c| !c.is_control()).take(40).collect();
    if name.is_empty() { "PC".into() } else { name }
}

fn qr_svg(uri: &str) -> Result<String> {
    use qrcode::{render::svg, EcLevel, QrCode};
    let code = QrCode::with_error_correction_level(uri, EcLevel::M).map_err(es)?;
    Ok(code
        .render()
        .min_dimensions(260, 260)
        .quiet_zone(true)
        .dark_color(svg::Color("#0e1116"))
        .light_color(svg::Color("#ffffff"))
        .build())
}

/// A phone-sent name reduced to a plain file name.
pub fn safe_name(raw: &str) -> String {
    let base = raw.rsplit(['/', '\\']).next().unwrap_or("");
    let clean: String = base.chars().filter(|c| !c.is_control() && !"<>:\"|?*".contains(*c)).collect();
    let clean = clean.trim_start_matches(['.', ' ']).trim_end_matches(['.', ' ']);
    let clean: String = clean.chars().take(150).collect();
    if clean.is_empty() { "file".into() } else { clean }
}

/// `name`, or `name (2)`, `name (3)`… so nothing is overwritten.
fn unique(dir: &Path, name: &str) -> PathBuf {
    let (stem, ext) = match name.rfind('.') {
        Some(i) if i > 0 => (&name[..i], &name[i..]),
        _ => (name, ""),
    };
    let mut p = dir.join(name);
    let mut n = 2;
    while p.exists() || p.with_file_name(format!("{}.part", p.file_name().unwrap().to_string_lossy())).exists() {
        p = dir.join(format!("{stem} ({n}){ext}"));
        n += 1;
    }
    p
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names() {
        assert_eq!(safe_name("../../etc/passwd"), "passwd");
        assert_eq!(safe_name("C:\\Users\\x\\a.pdf"), "a.pdf");
        assert_eq!(safe_name("..."), "file");
        assert_eq!(safe_name("a<b>.txt"), "ab.txt");
    }

    #[test]
    fn unique_names() {
        let d = tempfile::tempdir().unwrap();
        std::fs::write(d.path().join("a.jpg"), b"x").unwrap();
        assert_eq!(unique(d.path(), "a.jpg"), d.path().join("a (2).jpg"));
        assert_eq!(unique(d.path(), "b.jpg"), d.path().join("b.jpg"));
    }
}
