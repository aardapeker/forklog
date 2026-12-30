import { createRoot } from 'react-dom/client';
import { App } from './App';
import './styles.css';

// no StrictMode: its double effects would open two listeners on start
createRoot(document.getElementById('root')!).render(<App />);
