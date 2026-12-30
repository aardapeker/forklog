import type { Transfer } from '../api';
import { size } from '../format';

const DONE: Record<Transfer['dir'], string> = {
  down: 'Saved to Downloads/Forklog',
  up: 'On the phone in Download/Forklog',
  update: 'Sent. Tap Install on the phone',
};

type Props = { items: Transfer[]; onClear: () => void };

export function Transfers({ items, onClear }: Props) {
  if (items.length === 0) return null;
  const running = items.filter((t) => t.state === 'running').length;
  return (
    <aside className="transfers" aria-live="polite">
      <header>
        <span>{running ? `${running} moving` : 'Transfers'}</span>
        {items.length > running && (
          <button className="link" onClick={onClear}>
            Clear finished
          </button>
        )}
      </header>
      <ul>
        {items.slice(0, 6).map((t) => {
          const pct = t.total ? Math.min(100, Math.round((t.done / t.total) * 100)) : 0;
          return (
            <li key={t.key} className={`tr ${t.state}`}>
              <span className="arrow">{t.dir === 'down' ? '↓' : '↑'}</span>
              <div className="tr-body">
                <span className="name">{t.name}</span>
                {t.state === 'failed' ? (
                  <span className="sub err">{t.error}</span>
                ) : t.state === 'done' ? (
                  <span className="sub">{DONE[t.dir]}</span>
                ) : (
                  <span className="sub">
                    {size(t.done)} of {size(t.total)}
                  </span>
                )}
                {t.state === 'running' && (
                  <span className="track">
                    <span className="fill" style={{ width: `${pct}%` }} />
                  </span>
                )}
              </div>
            </li>
          );
        })}
      </ul>
    </aside>
  );
}
