import { useEffect, useRef, useState } from 'react';
import { Channel, invoke } from '@tauri-apps/api/core';

type State = 'starting' | 'asking' | 'live' | 'ended';
type Mode = 'WebCodecs' | 'MSE';

const CODEC_HELP =
  "This PC can't play the phone's H.264 video yet. On Fedora: sudo dnf install gstreamer1-plugin-openh264 gstreamer1-plugins-bad-free, then restart Forklog.";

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
      <div className="screen-stage" style={{ aspectRatio: `${aspect}` }}>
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
        <p className="hint">
          {live
            ? `${mode} · ${fps} fps. Apps that block screen capture (banking, passwords, paid video) show black.`
            : 'Your phone shows a recording icon while its screen is shared.'}
        </p>
        {(live || state === 'asking') && (
          <button className="btn ghost danger" onClick={() => invoke('screen_stop')}>
            Stop sharing
          </button>
        )}
      </div>
    </div>
  );
}
