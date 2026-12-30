// The UI's only way to the Rust core: typed commands and events.
import { invoke } from '@tauri-apps/api/core';
import { listen, type UnlistenFn } from '@tauri-apps/api/event';
import { open } from '@tauri-apps/plugin-dialog';

export type Kind = 'image' | 'video' | 'audio' | 'doc';

export type Pairing = { uri: string; host: string; port: number; qr_svg: string };
export type Source = { key: string; label: string; count: number };
export type Item = {
  id: string;
  name: string;
  size: number;
  mime: string;
  type: Kind;
  date: number;
  source: string;
  w?: number;
  h?: number;
};
export type Page = { items: Item[]; next: string | null };
export type Status =
  | { state: 'waiting' }
  | { state: 'connected'; device: string; app: string }
  | { state: 'disconnected'; reason: string };
export type Transfer = {
  key: string;
  dir: 'down' | 'up' | 'update';
  name: string;
  done: number;
  total: number;
  state: 'running' | 'done' | 'failed';
  error: string | null;
};

export const api = {
  start: () => invoke<Pairing>('start'),
  disconnect: () => invoke<void>('disconnect'),
  device: () => invoke<string | null>('device'),
  sources: () => invoke<Source[]>('sources'),
  list: (source: string | null, kind: Kind | null, after: string | null) =>
    invoke<Page>('list', { source, kind, after }),
  download: (files: string[]) => invoke<void>('download', { files }),
  upload: (paths: string[]) => invoke<void>('upload', { paths }),
  downloadsDir: () => invoke<string>('downloads_dir'),
  openDownloads: () => invoke<void>('open_downloads'),
  /** Asks for a Forklog APK and sends it; the phone installs it after asking. False if nothing was picked. */
  updatePhone: async () => {
    const path = await open({ title: 'Pick the new Forklog APK', filters: [{ name: 'Forklog for Android', extensions: ['apk'] }] });
    if (typeof path !== 'string') return false;
    await invoke<void>('update_phone', { path });
    return true;
  },
};

export const on = {
  status: (f: (s: Status) => void): Promise<UnlistenFn> => listen<Status>('status', (e) => f(e.payload)),
  transfer: (f: (t: Transfer) => void): Promise<UnlistenFn> => listen<Transfer>('transfer', (e) => f(e.payload)),
};

// Thumbnails: at most 4 in flight, so scrolling a big grid doesn't flood the phone.
const MAX_THUMBS = 4;
let running = 0;
const queue: (() => void)[] = [];

export function thumb(file: string): Promise<string | null> {
  return new Promise((resolve) => {
    const go = () => {
      running++;
      invoke<string | null>('thumb', { file })
        .then((b64) => resolve(b64 ? `data:image/jpeg;base64,${b64}` : null))
        .catch(() => resolve(null))
        .finally(() => {
          running--;
          queue.shift()?.();
        });
    };
    if (running < MAX_THUMBS) go();
    else queue.push(go);
  });
}

/** Drops thumbnails that haven't started (after a filter change). */
export function clearThumbQueue() {
  queue.length = 0;
}
