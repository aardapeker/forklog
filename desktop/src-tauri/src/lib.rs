//! Tauri shell: exposes the core to the UI and forwards its events.

use forklog_core::{Core, Events, Pairing};
use serde_json::Value;
use std::{path::PathBuf, sync::Arc};
use tauri::{AppHandle, Emitter, Manager, State};

struct UiEvents(AppHandle);

impl Events for UiEvents {
    fn emit(&self, event: &str, payload: Value) {
        let _ = self.0.emit(event, payload);
    }
}

type CoreState = Arc<Core>;

#[tauri::command]
async fn start(core: State<'_, CoreState>) -> Result<Pairing, String> {
    core.inner().start(None).await
}

#[tauri::command]
fn disconnect(core: State<'_, CoreState>) {
    core.disconnect()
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
fn download(core: State<'_, CoreState>, files: Vec<String>) {
    core.inner().download(files)
}

#[tauri::command]
fn upload(core: State<'_, CoreState>, paths: Vec<String>) {
    core.inner().upload(paths.into_iter().map(PathBuf::from).collect())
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
            downloads_dir,
            open_downloads
        ])
        .run(tauri::generate_context!())
        .expect("error while running Forklog");
}
