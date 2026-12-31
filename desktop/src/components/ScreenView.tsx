import { useEffect, useRef, useState } from 'react';
import { Channel, invoke } from '@tauri-apps/api/core';

type State = 'starting' | 'asking' | 'live' | 'ended';

const CODEC_HELP =
  "This PC can't play the phone's H.264 video yet. On Fedora: sudo dnf install gstreamer1-plugin-openh264 gstreamer1-plugins-bad-free, then restart Forklog.";

/**
 * The phone screen, live. The core sends fragmented MP4 over a binary channel:
 * [1][json line][init] once, [2][segment] per frame, [3][reason] at the end, [4] while the phone asks for consent.
 */
export function ScreenView({ device }: { device: string }) {
  const video = useRef<HTMLVideoElement>(null);
  const [state, setState] = useState<State>('starting');
  const [message, setMessage] = useState<string | null>(null);
  const [aspect, setAspect] = useState(9 / 19.5);
  const [run, setRun] = useState(0); // bump to start again

  useEffect(() => {
    const v = video.current!;
    let media: MediaSource | null = null;
    let buffer: SourceBuffer | null = null;
    let queue: Uint8Array[] = [];
    let alive = true;
    const text = new TextDecoder();

    const pump = () => {
      if (!buffer || buffer.updating || queue.length === 0) return;
      try {
        buffer.appendBuffer(queue.shift()! as BufferSource);
      } catch {
        queue = []; // quota or a decode error: wait for the next init
      }
    };
    // keep only the last ~10 s, so memory stays flat during long sessions
    const trim = () => {
      if (!buffer || buffer.updating || !v.buffered.length) return;
      const start = v.buffered.start(0);
      if (v.currentTime - start > 30) buffer.remove(start, v.currentTime - 10);
    };

    const reset = () => {
      buffer = null;
      queue = [];
      if (media && media.readyState === 'open') {
        try {
          media.endOfStream();
        } catch {
          /* already closed */
        }
      }
      media = null;
    };

    const channel = new Channel<ArrayBuffer>();
    channel.onmessage = (m) => {
      if (!alive) return;
      const bytes = m instanceof ArrayBuffer ? new Uint8Array(m) : Uint8Array.from(m as unknown as number[]);
      const body = bytes.subarray(1);
      switch (bytes[0]) {
        case 4:
          setState('asking');
          break;
        case 1: {
          const nl = body.indexOf(10);
          const head = JSON.parse(text.decode(body.subarray(0, nl))) as { codec: string; width: number; height: number };
          const mime = `video/mp4; codecs="${head.codec}"`;
          if (!('MediaSource' in window) || !MediaSource.isTypeSupported(mime)) {
            setState('ended');
            setMessage(CODEC_HELP);
            invoke('screen_stop');
            return;
          }
          reset();
          const init = body.slice(nl + 1);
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
          setAspect(head.width / head.height);
          setState('live');
          setMessage(null);
          break;
        }
        case 2:
          queue.push(body.slice());
          pump();
          break;
        case 3:
          setState('ended');
          setMessage(text.decode(body));
          reset();
          break;
      }
    };

    setState('starting');
    setMessage(null);
    invoke('screen_start', { onData: channel }).catch((e) => {
      setState('ended');
      setMessage(String(e));
    });

    // live edge: never more than ~0.5 s behind the phone
    const edge = setInterval(() => {
      if (!v.buffered.length) return;
      const end = v.buffered.end(v.buffered.length - 1);
      if (end - v.currentTime > 0.5) v.currentTime = end - 0.1;
      if (v.paused) v.play().catch(() => {});
    }, 250);

    return () => {
      alive = false;
      clearInterval(edge);
      invoke('screen_stop');
      reset();
      v.removeAttribute('src');
      v.load();
    };
  }, [run]);

  return (
    <div className="screen">
      <div className="screen-stage" style={{ aspectRatio: `${aspect}` }}>
        <video ref={video} muted autoPlay playsInline className={state === 'live' ? 'on' : ''} />
        {state !== 'live' && (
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
          {state === 'live'
            ? 'Live from the phone. Apps that block screen capture (banking, passwords, paid video) show black.'
            : 'Your phone shows a recording icon while its screen is shared.'}
        </p>
        {(state === 'live' || state === 'asking') && (
          <button className="btn ghost danger" onClick={() => invoke('screen_stop')}>
            Stop sharing
          </button>
        )}
      </div>
    </div>
  );
}
