export function size(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const units = ['KB', 'MB', 'GB'];
  let v = bytes / 1024;
  let i = 0;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v < 10 ? v.toFixed(1) : Math.round(v)} ${units[i]}`;
}

const day = new Intl.DateTimeFormat(undefined, { day: 'numeric', month: 'short' });
const dayYear = new Intl.DateTimeFormat(undefined, { day: 'numeric', month: 'short', year: 'numeric' });
const time = new Intl.DateTimeFormat(undefined, { hour: '2-digit', minute: '2-digit' });

/** "14:05" today, "Yesterday", "28 Dec", or "3 Mar 2025". */
export function when(ms: number): string {
  const d = new Date(ms);
  const now = new Date();
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  if (ms >= startOfToday) return time.format(d);
  if (ms >= startOfToday - 86_400_000) return 'Yesterday';
  return d.getFullYear() === now.getFullYear() ? day.format(d) : dayYear.format(d);
}

/** "PDF", "DOCX", "APK"… for files without a thumbnail. */
export function ext(name: string): string {
  const i = name.lastIndexOf('.');
  return i > 0 && name.length - i <= 6 ? name.slice(i + 1).toUpperCase() : 'FILE';
}
