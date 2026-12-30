import { useCallback, useEffect, useRef, useState } from 'react';
import { api, on, type Pairing, type Status, type Transfer } from './api';
import { PairingScreen } from './components/PairingScreen';
import { Browser } from './components/Browser';
import { Transfers } from './components/Transfers';

export function App() {
  const [status, setStatus] = useState<Status>({ state: 'waiting' });
  const [pairing, setPairing] = useState<Pairing | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [transfers, setTransfers] = useState<Transfer[]>([]);
  const [uploaded, setUploaded] = useState(0);
  const starting = useRef(false);

  const fresh = useCallback(async () => {
    if (starting.current) return;
    starting.current = true;
    setError(null);
    try {
      setPairing(await api.start());
    } catch (e) {
      setError(String(e));
    } finally {
      starting.current = false;
    }
  }, []);

  useEffect(() => {
    const offStatus = on.status(setStatus);
    const offTransfer = on.transfer((t) => {
      setTransfers((list) => [t, ...list.filter((x) => x.key !== t.key)].slice(0, 40));
      if (t.dir === 'up' && t.state === 'done') setUploaded((n) => n + 1);
    });
    fresh();
    return () => {
      offStatus.then((f) => f());
      offTransfer.then((f) => f());
    };
  }, [fresh]);

  // a code works once: after a disconnect, show a new one right away
  useEffect(() => {
    if (status.state === 'disconnected') fresh();
  }, [status, fresh]);

  return (
    <>
      {status.state === 'connected' ? (
        <Browser device={status.device} app={status.app} uploaded={uploaded} onDisconnect={() => api.disconnect()} />
      ) : (
        <PairingScreen
          pairing={pairing}
          error={error}
          ended={status.state === 'disconnected' ? status.reason : null}
          onRetry={fresh}
        />
      )}
      <Transfers items={transfers} onClear={() => setTransfers((l) => l.filter((t) => t.state === 'running'))} />
    </>
  );
}
