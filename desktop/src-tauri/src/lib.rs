//! Tauri shell: exposes the core to the UI and forwards its events.

use forklog_core::{session::ScreenEvent, Core, Events, Pairing};
use serde_json::Value;
use std::{path::PathBuf, sync::Arc};
use tauri::{
    ipc::{Channel, InvokeResponseBody},
    AppHandle, Emitter, Manager, State,
};

struct UiEvents(AppHandle);

impl Events for UiEvents {
    fn emit(&self, event: &str, payload: Value) {
        let _ = self.0.emit(event, payload);
    }
}

type CoreState = Arc<Core>;

// Every command that starts or stops core tasks is async: Tauri runs sync commands on the
// window's main thread, where there's no Tokio runtime, and tokio::spawn would panic there.

#[tauri::command]
async fn start(core: State<'_, CoreState>) -> Result<Pairing, String> {
    core.inner().start(None).await
}

#[tauri::command]
async fn disconnect(core: State<'_, CoreState>) -> Result<(), String> {
    core.disconnect();
    Ok(())
}

#[tauri::command]
fn device(core: State<'_, CoreState>) -> Option<String> {
    core.device()
}

#[tauri::command]
async fn sources(core: State<'_, CoreState>) -> Result<Value, String> {
    core.sources().await
}

#[tauri::command]
async fn list(
    core: State<'_, CoreState>,
    source: Option<String>,
    kind: Option<String>,
    after: Option<String>,
) -> Result<Value, String> {
    core.list(source, kind, after).await
}

#[tauri::command]
async fn thumb(core: State<'_, CoreState>, file: String) -> Result<Option<String>, String> {
    core.thumb(file).await
}

#[tauri::command]
async fn download(core: State<'_, CoreState>, files: Vec<String>) -> Result<(), String> {
    core.inner().download(files);
    Ok(())
}

#[tauri::command]
async fn upload(core: State<'_, CoreState>, paths: Vec<String>) -> Result<(), String> {
    core.inner().upload(paths.into_iter().map(PathBuf::from).collect());
    Ok(())
}

#[tauri::command]
async fn update_phone(core: State<'_, CoreState>, path: String) -> Result<(), String> {
    core.inner().update_phone(PathBuf::from(path));
    Ok(())
}

/// The phone screen as binary messages: [kind][body]. 1 = MSE init (codec, width, height as JSON line + MP4 bytes),
/// 2 = MP4 segment, 3 = ended (UTF-8 reason), 4 = waiting for the OK on the phone,
/// 5 = WebCodecs config (JSON line + avcC description), 6 = frame ([key u8][pts µs u64 BE][AVCC NAL units]).
#[tauri::command]
async fn screen_start(core: State<'_, CoreState>, webcodecs: bool, on_data: Channel<InvokeResponseBody>) -> Result<(), String> {
    core.inner()
        .screen_start(webcodecs, Arc::new(move |e| {
            let msg = match e {
                ScreenEvent::Asking => vec![4],
                ScreenEvent::Init { codec, width, height, data } => {
                    let head = serde_json::json!({ "codec": codec, "width": width, "height": height }).to_string();
                    [&[1u8][..], head.as_bytes(), &b"\n"[..], &data[..]].concat()
                }
                ScreenEvent::Segment(s) => [&[2u8][..], &s[..]].concat(),
                ScreenEvent::Ended(reason) => [&[3u8][..], reason.as_bytes()].concat(),
                ScreenEvent::Config { codec, width, height, description } => {
                    let head = serde_json::json!({ "codec": codec, "width": width, "height": height }).to_string();
                    [&[5u8][..], head.as_bytes(), &b"\n"[..], &description[..]].concat()
                }
                ScreenEvent::Frame { key, pts, data } => [&[6u8, key as u8][..], &pts.to_be_bytes()[..], &data[..]].concat(),
            };
            let _ = on_data.send(InvokeResponseBody::Raw(msg));
        }))
        .await
}

#[tauri::command]
async fn input(core: State<'_, CoreState>, input: Value) -> Result<(), String> {
    core.input(input).await
}

#[tauri::command]
async fn screen_stop(core: State<'_, CoreState>) -> Result<(), String> {
    core.screen_stop().await;
    Ok(())
}

#[tauri::command]
fn phone_app(core: State<'_, CoreState>) -> Option<String> {
    core.phone_app()
}

#[tauri::command]
fn downloads_dir(core: State<'_, CoreState>) -> String {
    core.downloads_dir().display().to_string()
}

#[tauri::command]
fn open_downloads(core: State<'_, CoreState>) -> Result<(), String> {
    let dir = core.downloads_dir();
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    open::that_detached(dir).map_err(|e| e.to_string())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .setup(|app| {
            let base = app.path().download_dir().or_else(|_| app.path().home_dir()).unwrap_or_else(|_| PathBuf::from("."));
            let core = Core::new(Arc::new(UiEvents(app.handle().clone())), base.join("Forklog"));
            app.manage(core);
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            start,
            disconnect,
            device,
            sources,
            list,
            thumb,
            download,
            upload,
            update_phone,
            phone_app,
            screen_start,
            screen_stop,
            input,
            downloads_dir,
            open_downloads
        ])
        .run(tauri::generate_context!())
        .expect("error while running Forklog");
}
