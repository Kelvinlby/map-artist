/** Small shared UI pieces: icons, modal, theme switch, toast, confirm. */

import { useEffect, useState, type ReactNode } from 'react';

// ---- icons (inline SVG: the CSP allows no third-party fonts) ----

const paths: Record<string, ReactNode> = {
  agents: <><rect x="3" y="4" width="18" height="12" rx="2" /><path d="M8 20h8M12 16v4" /></>,
  queue: <><path d="M4 6h16M4 12h16M4 18h10" /></>,
  convert: <><rect x="3" y="3" width="7" height="7" rx="1" /><rect x="14" y="14" width="7" height="7" rx="1" /><path d="M14 6.5h4a2 2 0 0 1 2 2V11M10 17.5H6a2 2 0 0 1-2-2V13" /></>,
  users: <><circle cx="9" cy="8" r="3.5" /><path d="M2.5 20a6.5 6.5 0 0 1 13 0M16 4.5a3.5 3.5 0 0 1 0 7M18.5 14.5A6.5 6.5 0 0 1 21.5 20" /></>,
  account: <><circle cx="12" cy="8" r="4" /><path d="M4 21a8 8 0 0 1 16 0" /></>,
  sun: <><circle cx="12" cy="12" r="4" /><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4" /></>,
  moon: <path d="M20 14.5A8 8 0 0 1 9.5 4a8 8 0 1 0 10.5 10.5Z" />,
  system: <><rect x="3" y="4" width="18" height="13" rx="2" /><path d="M12 4v13" /></>,
  logout: <><path d="M15 4h3a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-3M10 17l5-5-5-5M15 12H3" /></>,
  plus: <path d="M12 5v14M5 12h14" />,
  trash: <><path d="M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3" /></>,
  up: <path d="M6 15l6-6 6 6" />,
  down: <path d="M6 9l6 6 6-6" />,
  top: <><path d="M6 4h12M6 14l6-6 6 6M12 8v12" /></>,
  key: <><circle cx="8" cy="15" r="4" /><path d="M11 12l9-9M17 6l3 3M14 9l2 2" /></>,
  play: <path d="M7 4l13 8-13 8V4Z" />,
  pause: <><path d="M8 5v14M16 5v14" /></>,
  retry: <><path d="M4 12a8 8 0 0 1 14-5.3L20 9M20 4v5h-5M20 12a8 8 0 0 1-14 5.3L4 15M4 20v-5h5" /></>,
  upload: <><path d="M12 16V4M7 9l5-5 5 5M4 20h16" /></>,
  x: <path d="M6 6l12 12M18 6L6 18" />,
  map: <><path d="M9 4 3 6v14l6-2 6 2 6-2V4l-6 2-6-2Z" /><path d="M9 4v14M15 6v14" /></>,
  shield: <path d="M12 3l8 3v6c0 4.5-3.4 8.3-8 9-4.6-.7-8-4.5-8-9V6l8-3Z" />,
  power: <><path d="M12 3v8" /><path d="M6.4 6.4a8 8 0 1 0 11.2 0" /></>,
  edit: <><path d="M4 20h4L19 9l-4-4L4 16v4Z" /></>,
};

export function Icon({ name, size = 18 }: { name: keyof typeof paths | string; size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      {paths[name]}
    </svg>
  );
}

export function BrandMark() {
  const colors = ['#7fb238', '#d87f33', '#6699d8', '#e5e533', '#993333', '#f7e9a3', '#4c7f99', '#ffffff', '#7f3fb2'];
  return (
    <span className="brand-mark" aria-hidden="true">
      {colors.map((c) => <span key={c} style={{ background: c }} />)}
    </span>
  );
}

// ---- theme ----

export type ThemeChoice = 'system' | 'light' | 'dark';

function applyTheme(choice: ThemeChoice): void {
  const dark = choice === 'dark' || (choice === 'system' && matchMedia('(prefers-color-scheme: dark)').matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
}

export function useTheme(): [ThemeChoice, (t: ThemeChoice) => void] {
  const [choice, setChoice] = useState<ThemeChoice>(() => {
    const v = localStorage.getItem('theme');
    return v === 'light' || v === 'dark' ? v : 'system';
  });
  useEffect(() => {
    applyTheme(choice);
    if (choice !== 'system') return;
    const mq = matchMedia('(prefers-color-scheme: dark)');
    const on = () => applyTheme('system');
    mq.addEventListener('change', on);
    return () => mq.removeEventListener('change', on);
  }, [choice]);
  const set = (t: ThemeChoice) => {
    localStorage.setItem('theme', t);
    setChoice(t);
  };
  return [choice, set];
}

export function ThemeSwitch() {
  const [choice, set] = useTheme();
  const options: { v: ThemeChoice; icon: string; label: string }[] = [
    { v: 'light', icon: 'sun', label: 'Light' },
    { v: 'system', icon: 'system', label: 'Auto' },
    { v: 'dark', icon: 'moon', label: 'Dark' },
  ];
  return (
    <div className="seg" role="radiogroup" aria-label="Color theme">
      {options.map((o) => (
        <button key={o.v} className={choice === o.v ? 'on' : ''} role="radio" aria-checked={choice === o.v} title={`${o.label} theme`} onClick={() => set(o.v)}>
          <Icon name={o.icon} size={15} />
        </button>
      ))}
    </div>
  );
}

// ---- modal ----

export function Modal({ title, children, footer, onClose }: { title: string; children: ReactNode; footer?: ReactNode; onClose: () => void }) {
  useEffect(() => {
    const key = (e: KeyboardEvent) => e.key === 'Escape' && onClose();
    addEventListener('keydown', key);
    return () => removeEventListener('keydown', key);
  }, [onClose]);
  return (
    <div className="backdrop" onMouseDown={(e) => e.target === e.currentTarget && onClose()}>
      <div className="modal" role="dialog" aria-modal="true" aria-label={title}>
        <div className="modal-head"><h2>{title}</h2></div>
        <div className="modal-body">{children}</div>
        {footer && <div className="modal-foot">{footer}</div>}
      </div>
    </div>
  );
}

/** Shows a one-time secret (a generated password) with a copy button. */
export function SecretModal({ title, intro, secret, onClose }: { title: string; intro: string; secret: string; onClose: () => void }) {
  const [copied, setCopied] = useState(false);
  return (
    <Modal title={title} onClose={onClose} footer={<button className="btn primary" onClick={onClose}>Done</button>}>
      <p className="muted" style={{ margin: 0 }}>{intro}</p>
      <div className="secret">{secret}</div>
      <div className="row">
        <button className="btn sm" onClick={() => void navigator.clipboard.writeText(secret).then(() => setCopied(true))}>{copied ? 'Copied' : 'Copy'}</button>
        <span className="faint small">It is shown only once.</span>
      </div>
    </Modal>
  );
}

// ---- toast ----

let showToast: (text: string) => void = () => {};
export function toast(text: string): void {
  showToast(text);
}

export function ToastHost() {
  const [text, setText] = useState<string | null>(null);
  useEffect(() => {
    let t: ReturnType<typeof setTimeout>;
    showToast = (s) => {
      setText(s);
      clearTimeout(t);
      t = setTimeout(() => setText(null), 2600);
    };
    return () => clearTimeout(t);
  }, []);
  return text ? <div className="toast" role="status">{text}</div> : null;
}

export function Spinner() {
  return <span className="spinner" aria-label="Loading" />;
}

export function timeAgo(ms: number | null): string {
  if (ms === null) return 'never';
  const s = Math.round((Date.now() - ms) / 1000);
  if (s < 5) return 'just now';
  if (s < 60) return `${s}s ago`;
  if (s < 3600) return `${Math.floor(s / 60)}m ago`;
  if (s < 86400) return `${Math.floor(s / 3600)}h ago`;
  return `${Math.floor(s / 86400)}d ago`;
}
