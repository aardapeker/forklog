import { useCallback, useEffect, useRef, useState } from 'react';
import { getCurrentWebview } from '@tauri-apps/api/webview';
import { api, clearThumbQueue, type Item, type Kind, type Source } from '../api';
import { Tile } from './Tile';
import { ScreenView } from './ScreenView';

const KINDS: { kind: Kind | null; label: string }[] = [
  { kind: null, label: 'All' },
  { kind: 'image', label: 'Photos' },
  { kind: 'video', label: 'Videos' },
  { kind: 'audio', label: 'Audio' },
  { kind: 'doc', label: 'Documents' },
];

type Props = { device: string; app: string; uploaded: number; onDisconnect: () => void };

export function Browser({ device, app, uploaded, onDisconnect }: Props) {
  const [sources, setSources] = useState<Source[]>([]);
  const [source, setSource] = useState<string | null>(null);
  const [kind, setKind] = useState<Kind | null>(null);
  const [items, setItems] = useState<Item[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [dropping, setDropping] = useState(false);
  const [reload, setReload] = useState(0);
  const [view, setView] = useState<'files' | 'screen'>('files');
  const generation = useRef(0); // ignores pages that arrive after the filter changed
  const sentinel = useRef<HTMLDivElement>(null);

  const total = sources.reduce((n, s) => n + s.count, 0);

  useEffect(() => {
    api.sources().then(setSources).catch((e) => setError(String(e)));
  }, [reload, uploaded]);

  const loadPage = useCallback(
    async (after: string | null) => {
      const gen = generation.current;
      setLoading(true);
      try {
        const page = await api.list(source, kind, after);
        if (gen !== generation.current) return;
        setItems((list) => (after ? [...list, ...page.items] : page.items));
        setNext(page.next);
        setError(null);
      } catch (e) {
        if (gen === generation.current) setError(String(e));
      } finally {
        if (gen === generation.current) setLoading(false);
      }
    },
    [source, kind],
  );

  useEffect(() => {
    generation.current++;
    clearThumbQueue();
    setItems([]);
    setNext(null);
    setSelected(new Set());
    loadPage(null);
  }, [loadPage, reload, uploaded]);

  // infinite scroll
  useEffect(() => {
    const el = sentinel.current;
    if (!el) return;
    const io = new IntersectionObserver((e) => e[0].isIntersecting && next && !loading && loadPage(next), {
      rootMargin: '800px',
    });
    io.observe(el);
    return () => io.disconnect();
  }, [next, loading, loadPage]);

  // drag files from the PC onto the window → the phone's Download/Forklog
  useEffect(() => {
    const off = getCurrentWebview().onDragDropEvent((e) => {
      const p = e.payload;
      if (p.type === 'enter' || p.type === 'over') setDropping(true);
      else if (p.type === 'leave') setDropping(false);
      else if (p.type === 'drop') {
        setDropping(false);
        if (p.paths.length) api.upload(p.paths);
      }
    });
    return () => {
      off.then((f) => f());
    };
  }, []);

  const toggle = (id: string) =>
    setSelected((s) => {
      const n = new Set(s);
      if (n.has(id)) n.delete(id);
      else n.add(id);
      return n;
    });

  const selecting = selected.size > 0;

  return (
    <div className="browser">
      <aside className="side">
        <div className="brand">
          <span className="wordmark small">Forklog</span>
          <span className="device">
            <i className="dot" /> {device}
            {app !== "?" && ` · phone app ${app}`}
          </span>
        </div>
        <div className="views" role="tablist">
          <button role="tab" aria-selected={view === 'files'} className={view === 'files' ? 'kind on' : 'kind'} onClick={() => setView('files')}>
            Files
          </button>
          <button role="tab" aria-selected={view === 'screen'} className={view === 'screen' ? 'kind on' : 'kind'} onClick={() => setView('screen')}>
            Screen
          </button>
        </div>
        <nav className="sources" hidden={view !== 'files'}>
          <button className={source === null ? 'src on' : 'src'} onClick={() => setSource(null)}>
            <span>All files</span>
            <span className="count">{total || ''}</span>
          </button>
          {sources.map((s) => (
            <button key={s.key} className={source === s.key ? 'src on' : 'src'} onClick={() => setSource(s.key)}>
              <span>{s.label}</span>
              <span className="count">{s.count}</span>
            </button>
          ))}
        </nav>
        <div className="side-foot">
          <button className="btn ghost" onClick={() => api.updatePhone().catch((e) => setError(String(e)))} title="Send a new Forklog APK to the phone">
            Update phone app…
          </button>
          <button className="btn ghost" onClick={() => api.openDownloads()}>
            Open downloads folder
          </button>
          <button className="btn ghost danger" onClick={onDisconnect}>
            Disconnect
          </button>
        </div>
      </aside>

      {view === 'screen' && (
        <section className="main screen-main">
          <ScreenView device={device} />
        </section>
      )}

      <section className="main" hidden={view !== 'files'}>
        <header className="bar">
          <div className="kinds" role="tablist">
            {KINDS.map((k) => (
              <button key={k.label} role="tab" aria-selected={kind === k.kind} className={kind === k.kind ? 'kind on' : 'kind'} onClick={() => setKind(k.kind)}>
                {k.label}
              </button>
            ))}
          </div>
          <button className="btn ghost" onClick={() => setReload((n) => n + 1)} title="Load again from the phone">
            Refresh
          </button>
        </header>

        {error && <p className="notice">{error}</p>}

        <div className="grid">
          {items.map((it) => (
            <Tile
              key={it.id}
              item={it}
              selected={selected.has(it.id)}
              onOpen={() => (selecting ? toggle(it.id) : api.download([it.id]))}
              onToggle={() => toggle(it.id)}
            />
          ))}
        </div>
        {!loading && items.length === 0 && !error && <p className="empty">No files here. Pick another app or type.</p>}
        {loading && <p className="empty">Loading from your phone…</p>}
        <div ref={sentinel} className="sentinel" />
        <p className="hint">Click a file to download it. Drop files anywhere to send them to the phone's Download/Forklog.</p>
      </section>

      {selecting && view === 'files' && (
        <div className="selection">
          <span>{selected.size} selected</span>
          <button
            className="btn primary"
            onClick={() => {
              api.download([...selected]);
              setSelected(new Set());
            }}
          >
            Download {selected.size}
          </button>
          <button className="btn ghost" onClick={() => setSelected(new Set(items.map((i) => i.id)))}>
            Select all loaded
          </button>
          <button className="btn ghost" onClick={() => setSelected(new Set())}>
            Clear
          </button>
        </div>
      )}

      {dropping && (
        <div className="drop">
          <div className="drop-inner">
            <strong>Drop to send to {device}</strong>
            <span>Files go to Download/Forklog on the phone</span>
          </div>
        </div>
      )}
    </div>
  );
}
