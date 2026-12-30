import { useEffect, useRef, useState } from 'react';
import { thumb, type Item } from '../api';
import { ext, size, when } from '../format';

type Props = { item: Item; selected: boolean; onOpen: () => void; onToggle: () => void };

export function Tile({ item, selected, onOpen, onToggle }: Props) {
  const ref = useRef<HTMLDivElement>(null);
  // undefined = not asked yet, null = no picture for this file
  const [src, setSrc] = useState<string | null | undefined>(item.type === 'audio' ? null : undefined);

  useEffect(() => {
    if (item.type === 'audio' || !ref.current) return;
    let alive = true;
    const io = new IntersectionObserver(
      (e) => {
        if (!e[0].isIntersecting) return;
        io.disconnect();
        thumb(item.id).then((s) => alive && setSrc(s));
      },
      { rootMargin: '300px' },
    );
    io.observe(ref.current);
    return () => {
      alive = false;
      io.disconnect();
    };
  }, [item.id, item.type]);

  return (
    <div ref={ref} className={selected ? 'tile selected' : 'tile'} title={item.name}>
      <button className="tile-open" onClick={onOpen} aria-label={`Download ${item.name}`}>
        <div className={`pic kind-${item.type}`}>
          {src ? <img src={src} alt="" draggable={false} /> : <span className="ext">{src === null ? ext(item.name) : ''}</span>}
          {item.type === 'video' && <span className="badge">Video</span>}
        </div>
        <div className="meta">
          <span className="name">{item.name}</span>
          <span className="sub">
            {size(item.size)} · {when(item.date)}
          </span>
        </div>
      </button>
      <button className="check" onClick={onToggle} aria-pressed={selected} aria-label={selected ? 'Unselect' : 'Select'}>
        {selected ? '✓' : ''}
      </button>
    </div>
  );
}
