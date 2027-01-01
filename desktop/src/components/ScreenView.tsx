import { useEffect, useRef, useState } from 'react';
import { Channel, invoke } from '@tauri-apps/api/core';

type State = 'starting' | 'asking' | 'live' | 'ended';
type Input =
  | { a: 'tap' | 'long'; x: number; y: number }
  | { a: 'swipe'; x: number; y: number; x2: number; y2: number; ms: number }
  | { a: 'scroll'; x: number; y: number; dy: number }
  | { a: 'key'; k: 'back' | 'home' | 'recents' | 'notifications' | 'enter' | 'backspace' }
  | { a: 'text'; s: string };
type Mode = 'WebCodecs' | 'MSE';

const CODEC_HELP =
  "This PC can't play the phone's H.264 video yet. On Fedora: sudo dnf install gstreamer1-plugin-openh264 gstreamer1-plugins-bad-free, then restart Forklog.";

/** Android's own navigation buttons, in the phone's order, plus the notification shade. */
const NAV = [
  {
    k: 'recents',
    label: 'Recents',
    icon: (
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <rect x="6" y="6" width="12" height="12" rx="2.5" fill="currentColor" />
      </svg>
    ),
  },
  {
    k: 'home',
    label: 'Home',
    icon: (
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <circle cx="12" cy="12" r="7" fill="none" stroke="currentColor" strokeWidth="2.4" />
        <circle cx="12" cy="12" r="3.2" fill="currentColor" />
      </svg>
    ),
  },
  {
    k: 'back',
    label: 'Back (right-click or Esc)',
    icon: (
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <path d="M17 5.5v13L6.5 12z" fill="currentColor" strokeLinejoin="round" stroke="currentColor" strokeWidth="1.5" />
      </svg>
    ),
  },
  {
    k: 'notifications',
    label: 'Notifications',
    icon: (
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <path d="M6 9.5l6 6 6-6" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round" />
      </svg>
    ),
  },
] as const;

/** WebCodecs draws each frame as it arrives; MSE (a video element) buffers, so it's only the fallback. */
async function pickMode(): Promise<Mode> {
  if (!window.isSecureContext || !('VideoDecoder' in window)) return 'MSE';
  try {
    const ok = await VideoDecoder.isConfigSupported({ codec: 'avc1.42E01F' });
    return ok.supported ? 'WebCodecs' : 'MSE';
  } catch {
    return 'MSE';
  }
}

/**
 * The phone screen, live. Binary messages from the core: [4] while the phone asks for consent, [3][reason] at the end;
 * WebCodecs: [5][json] once, then [6][key][pts u64][Annex-B] per frame; MSE: [1][json line][init] once, then [2][segment].
 */
export function ScreenView({ device }: { device: string }) {
  const video = useRef<HTMLVideoElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const [state, setState] = useState<State>('starting');
  const [message, setMessage] = useState<string | null>(null);
  const [aspect, setAspect] = useState(9 / 19.5);
  const [mode, setMode] = useState<Mode | null>(null);
  const [fps, setFps] = useState(0);
  const [run, setRun] = useState(0); // bump to start again
  const forceMse = useRef(false); // set when WebCodecs turns out not to handle the phone's codec
  const stage = useRef<HTMLDivElement>(null);
  const typing = useRef<HTMLTextAreaElement>(null);
  const [problem, setProblem] = useState<string | null>(null);

  // ---- control (phase 3): one queue, so taps and fast typing reach the phone in order; text is merged while waiting
  const ops = useRef<Input[]>([]);
  const sending = useRef(false);
  const problemTimer = useRef<number | undefined>(undefined);
  const drain = async () => {
    if (sending.current) return;
    sending.current = true;
    while (ops.current.length) {
      const op = ops.current.shift()!;
      try {
        await invoke('input', { input: op });
      } catch (e) {
        setProblem(String(e));
        clearTimeout(problemTimer.current);
        problemTimer.current = window.setTimeout(() => setProblem(null), 6000);
      }
    }
    sending.current = false;
  };
  const send = (op: Input) => {
    const last = ops.current[ops.current.length - 1];
    if (op.a === 'text' && last?.a === 'text') last.s += op.s;
    else ops.current.push(op);
    drain();
  };

  /** 0..1 of the video (the stage has the video's shape, so its box is the picture). */
  const at = (e: { clientX: number; clientY: number }) => {
    const r = stage.current!.getBoundingClientRect();
    return { x: (e.clientX - r.left) / r.width, y: (e.clientY - r.top) / r.height };
  };
  const down = useRef<{ x: number; y: number; px: number; py: number; t: number } | null>(null);
  const onPointerDown = (e: React.PointerEvent) => {
    if (state !== 'live' || e.button !== 0) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    down.current = { ...at(e), px: e.clientX, py: e.clientY, t: performance.now() };
    typing.current?.focus({ preventScroll: true });
  };
  const onPointerUp = (e: React.PointerEvent) => {
    const d = down.current;
    down.current = null;
    if (!d || state !== 'live') return;
    const ms = performance.now() - d.t;
    const moved = Math.hypot(e.clientX - d.px, e.clientY - d.py);
    if (moved < 8) send({ a: ms > 500 ? 'long' : 'tap', x: d.x, y: d.y });
    else {
      const to = at(e);
      send({ a: 'swipe', x: d.x, y: d.y, x2: to.x, y2: to.y, ms: Math.round(Math.min(Math.max(ms, 80), 1500)) });
    }
  };
  const lastWheel = useRef(0);
  const onWheel = (e: React.WheelEvent) => {
    if (state !== 'live' || e.deltaY === 0) return;
    const now = performance.now();
    if (now - lastWheel.current < 180) return; // one swipe per wheel burst step
    lastWheel.current = now;
    send({ a: 'scroll', ...at(e), dy: Math.sign(e.deltaY) });
  };
  const onTypingInput = (e: React.FormEvent<HTMLTextAreaElement>) => {
    if ((e.nativeEvent as InputEvent).isComposing) return; // wait for the finished letter (dead keys, compose)
    const t = e.currentTarget;
    if (t.value) send({ a: 'text', s: t.value });
    t.value = '';
  };
  const onTypingKey = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.nativeEvent.isComposing) return;
    const key = ({ Backspace: 'backspace', Enter: 'enter', Escape: 'back' } as const)[e.key as 'Backspace' | 'Enter' | 'Escape'];
    if (!key || (key === 'backspace' && e.currentTarget.value)) return;
    e.preventDefault();
    send({ a: 'key', k: key });
  };

  useEffect(() => {
    const v = video.current!;
    const c = canvas.current!;
    let alive = true;
    let frames = 0;
    const text = new TextDecoder();
    const timers: number[] = [];
    const cleanups: (() => void)[] = [];

    const ended = (why: string) => {
      setState('ended');
      setMessage(why);
    };

    // ---- WebCodecs: decode and draw, nothing buffered
    let decoder: VideoDecoder | null = null;
    let waitingForKey = true;
    const ctx = c.getContext('2d');
    const fallBack = () => {
      // this PC's WebCodecs can't handle the phone's video: switch to MSE for good
      if (!alive || forceMse.current) return;
      forceMse.current = true;
      invoke('screen_stop');
      setRun((n) => n + 1);
    };
    const startDecoder = async (codec: string, description: Uint8Array, width: number, height: number) => {
      // hardware first; Chromium calls "prefer-hardware" unsupported when there's no GPU decoder, so then software
      let config: VideoDecoderConfig | null = null;
      for (const hardwareAcceleration of ['prefer-hardware', 'no-preference'] as const) {
        const c: VideoDecoderConfig = { codec, description, optimizeForLatency: true, hardwareAcceleration };
        const ok = await VideoDecoder.isConfigSupported(c).catch(() => ({ supported: false }));
        if (ok.supported) {
          config = c;
          break;
        }
      }
      if (!alive) return;
      if (!config) return fallBack();
      c.width = width;
      c.height = height;
      if (decoder && decoder.state !== 'closed') decoder.close(); // new parameters: a new decoder
      decoder = null;
      const d = new VideoDecoder({
        output: (frame) => {
          ctx?.drawImage(frame, 0, 0, c.width, c.height);
          frame.close();
          frames++;
        },
        error: () => fallBack(),
      });
      d.configure(config);
      decoder = d;
      waitingForKey = true;
    };
    const decode = (key: boolean, pts: number, data: Uint8Array) => {
      if (!decoder || decoder.state !== 'configured') return;
      if (waitingForKey && !key) return;
      // falling behind: skip to the next keyframe instead of piling up delay
      if (!key && decoder.decodeQueueSize > 6) {
        waitingForKey = true;
        return;
      }
      waitingForKey = false;
      decoder.decode(new EncodedVideoChunk({ type: key ? 'key' : 'delta', timestamp: pts, data }));
    };
    cleanups.push(() => {
      if (decoder && decoder.state !== 'closed') decoder.close();
    });

    // ---- MSE fallback
    let media: MediaSource | null = null;
    let buffer: SourceBuffer | null = null;
    let queue: Uint8Array[] = [];
    const pump = () => {
      if (!buffer || buffer.updating || queue.length === 0) return;
      try {
        buffer.appendBuffer(queue.shift()! as BufferSource);
      } catch {
        queue = [];
      }
    };
    const trim = () => {
      if (!buffer || buffer.updating || !v.buffered.length) return;
      const start = v.buffered.start(0);
      if (v.currentTime - start > 30) buffer.remove(start, v.currentTime - 10);
    };
    const startMse = (codec: string, init: Uint8Array) => {
      const mime = `video/mp4; codecs="${codec}"`;
      if (!('MediaSource' in window) || !MediaSource.isTypeSupported(mime)) {
        invoke('screen_stop');
        ended(CODEC_HELP);
        return;
      }
      const ms = new MediaSource();
      media = ms;
      v.src = URL.createObjectURL(ms);
      ms.addEventListener(
        'sourceopen',
        () => {
          const sb = ms.addSourceBuffer(mime);
          sb.mode = 'segments';
          sb.addEventListener('updateend', () => {
            trim();
            pump();
          });
          buffer = sb;
          queue.unshift(init);
          pump();
        },
        { once: true },
      );
      // live edge: never more than ~0.5 s behind
      timers.push(
        window.setInterval(() => {
          if (!v.buffered.length) return;
          const end = v.buffered.end(v.buffered.length - 1);
          if (end - v.currentTime > 0.5) v.currentTime = end - 0.1;
          if (v.paused) v.play().catch(() => {});
        }, 250),
      );
      v.addEventListener('timeupdate', () => frames++);
    };
    cleanups.push(() => {
      buffer = null;
      queue = [];
      if (media?.readyState === 'open') {
        try {
          media.endOfStream();
        } catch {
          /* closed already */
        }
      }
      v.removeAttribute('src');
      v.load();
    });

    const channel = new Channel<ArrayBuffer>();
    channel.onmessage = (m) => {
      if (!alive) return;
      const bytes = m instanceof ArrayBuffer ? new Uint8Array(m) : Uint8Array.from(m as unknown as number[]);
      const body = bytes.subarray(1);
      switch (bytes[0]) {
        case 4:
          setState('asking');
          break;
        case 5: {
          const nl = body.indexOf(10);
          const head = JSON.parse(text.decode(body.subarray(0, nl))) as { codec: string; width: number; height: number };
          setAspect(head.width / head.height);
          setState('live');
          setMessage(null);
          startDecoder(head.codec, body.slice(nl + 1), head.width, head.height);
          break;
        }
        case 6:
          decode(body[0] === 1, Number(new DataView(body.buffer, body.byteOffset + 1, 8).getBigUint64(0)), body.slice(9));
          break;
        case 1: {
          const nl = body.indexOf(10);
          const head = JSON.parse(text.decode(body.subarray(0, nl))) as { codec: string; width: number; height: number };
          setAspect(head.width / head.height);
          setState('live');
          setMessage(null);
          startMse(head.codec, body.slice(nl + 1));
          break;
        }
        case 2:
          queue.push(body.slice());
          pump();
          break;
        case 3:
          ended(text.decode(body));
          break;
      }
    };

    setState('starting');
    setMessage(null);
    (async () => {
      const m = forceMse.current ? 'MSE' : await pickMode();
      if (!alive) return;
      setMode(m);
      invoke('screen_start', { webcodecs: m === 'WebCodecs', onData: channel }).catch((e) => ended(String(e)));
    })();

    timers.push(
      window.setInterval(() => {
        setFps(frames);
        frames = 0;
      }, 1000),
    );

    return () => {
      alive = false;
      timers.forEach((t) => clearInterval(t));
      invoke('screen_stop');
      cleanups.forEach((f) => f());
    };
  }, [run]);

  const live = state === 'live';
  return (
    <div className="screen">
      <div
        ref={stage}
        className={live ? 'screen-stage live' : 'screen-stage'}
        style={{ aspectRatio: `${aspect}` }}
        onPointerDown={onPointerDown}
        onPointerUp={onPointerUp}
        onWheel={onWheel}
        onContextMenu={(e) => {
          e.preventDefault();
          if (live) send({ a: 'key', k: 'back' });
        }}
      >
        <textarea
          ref={typing}
          className="typing"
          aria-label="Type on the phone"
          autoCapitalize="off"
          autoComplete="off"
          spellCheck={false}
          onInput={onTypingInput}
          onKeyDown={onTypingKey}
          onCompositionEnd={(e) => {
            const t = e.currentTarget;
            if (t.value) send({ a: 'text', s: t.value });
            t.value = '';
          }}
        />
        <canvas ref={canvas} className={live && mode === 'WebCodecs' ? 'on' : ''} />
        <video ref={video} muted autoPlay playsInline className={live && mode === 'MSE' ? 'on' : ''} />
        {!live && (
          <div className="screen-note">
            {state === 'starting' && <p>Asking {device}…</p>}
            {state === 'asking' && (
              <>
                <strong>Look at your phone</strong>
                <p>Tap Forklog's notification, then Start. Android asks every time you share the screen.</p>
              </>
            )}
            {state === 'ended' && (
              <>
                <p>{message ?? 'Screen sharing ended'}</p>
                <button className="btn primary" onClick={() => setRun((n) => n + 1)}>
                  Show the screen again
                </button>
              </>
            )}
          </div>
        )}
      </div>
      <div className="screen-foot">
        {live && (
          <div className="phone-keys" role="toolbar" aria-label="Phone buttons">
            {NAV.map(({ k, label, icon }) => (
              <button key={k} className="nav-key" onClick={() => send({ a: 'key', k })} title={label} aria-label={label}>
                {icon}
              </button>
            ))}
          </div>
        )}
        {(live || state === 'asking') && (
          <button className="btn ghost danger" onClick={() => invoke('screen_stop')}>
            Stop sharing
          </button>
        )}
      </div>
      {problem && live && <p className="notice screen-problem">{problem}</p>}
      <p className="hint screen-hint">
        {live
          ? `${mode} · ${fps} fps · click, drag, scroll or type. Apps that block capture (banking, passwords, paid video) show black.`
          : 'Your phone shows a recording icon while its screen is shared.'}
      </p>
    </div>
  );
}
