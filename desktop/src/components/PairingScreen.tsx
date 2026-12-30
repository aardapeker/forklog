import type { Pairing } from '../api';

type Props = {
  pairing: Pairing | null;
  error: string | null;
  /** Why the last connection ended, if one did. */
  ended: string | null;
  onRetry: () => void;
};

export function PairingScreen({ pairing, error, ended, onRetry }: Props) {
  return (
    <main className="pair">
      <section className="pair-text">
        <h1 className="wordmark">Forklog</h1>
        <p className="lede">Your phone's files on this PC, over your own Wi‑Fi. Nothing goes to the internet.</p>
        {ended && <p className="notice">Connection ended: {ended}. Scan the new code to reconnect.</p>}
        <ol className="steps">
          <li>Open Forklog on your phone.</li>
          <li>
            Tap <strong>Scan the PC code</strong>.
          </li>
          <li>Point the camera at this code.</li>
        </ol>
        <details className="help">
          <summary>The phone can't connect?</summary>
          <p>Both devices must be on the same Wi-Fi. Then let port {pairing?.port ?? 47100} through this PC's firewall:</p>
          <p>
            <b>Fedora:</b> <code>sudo firewall-cmd --permanent --add-port={pairing?.port ?? 47100}/tcp && sudo firewall-cmd --reload</code>
          </p>
          <p>
            <b>Windows:</b> allow Forklog on <i>private networks</i> when Windows asks.
          </p>
        </details>
      </section>

      <section className="pair-code">
        {error ? (
          <div className="qr qr-error">
            <p>{error}</p>
            <button className="btn" onClick={onRetry}>
              Try again
            </button>
          </div>
        ) : pairing ? (
          <img className="qr" alt="Pairing code" src={`data:image/svg+xml;utf8,${encodeURIComponent(pairing.qr_svg)}`} />
        ) : (
          <div className="qr qr-empty" />
        )}
        {pairing && (
          <p className="addr">
            Waiting on {pairing.host}:{pairing.port} · a new code every time
            <button className="link" onClick={onRetry}>
              New code
            </button>
          </p>
        )}
      </section>
    </main>
  );
}
