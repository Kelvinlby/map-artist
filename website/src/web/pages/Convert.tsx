/**
 * Picture to map art: an uploaded image becomes gridW × gridH maps. Every pixel picks the nearest of the allowed map
 * colors in all three shades (the staircase heights), with optional dithering, in a Web Worker. The image never
 * leaves the browser: only the finished blueprints and the block chosen per color are sent to the queue.
 */

import { useEffect, useMemo, useRef, useState } from 'react';
import { BUILDABLE_COLORS, MAX_COLORS_PER_MAP, packedToRgb, packedRgbaTable } from '../../shared/map-colors.ts';
import { LIMITS } from '../../shared/website-api.ts';
import { api, errorText, toBase64 } from '../api.ts';
import type { ConvertOptions, Dither, Metric } from '../convert/convert.ts';
import { render } from '../convert/convert.ts';
import type { WorkerRequest, WorkerResponse } from '../convert/worker.ts';
import { Icon, Spinner, toast } from '../components/ui.tsx';

type Fit = 'cover' | 'contain' | 'stretch';
const MAX_FILE = 40 * 1024 * 1024;
const TABLE = packedRgbaTable();

interface Result {
  maps: Uint8Array[];
  counts: Map<number, number>[];
  capped: number[];
  gridW: number;
  gridH: number;
}

export function ConvertPage({ onSubmitted }: { onSubmitted: () => void }) {
  const [bitmap, setBitmap] = useState<ImageBitmap | null>(null);
  const [name, setName] = useState('');
  const [gridW, setGridW] = useState(1);
  const [gridH, setGridH] = useState(1);
  const [fit, setFit] = useState<Fit>('cover');
  const [background, setBackground] = useState('#ffffff');
  const [brightness, setBrightness] = useState(100);
  const [contrast, setContrast] = useState(100);
  const [saturation, setSaturation] = useState(100);
  const [dither, setDither] = useState<Dither>('floyd-steinberg');
  const [metric, setMetric] = useState<Metric>('lab');
  const [maxColors, setMaxColors] = useState(MAX_COLORS_PER_MAP);
  const [enabled, setEnabled] = useState<Set<number>>(() => new Set(BUILDABLE_COLORS.map((c) => c.id)));
  const [blocks, setBlocks] = useState<Record<number, string>>(() => Object.fromEntries(BUILDABLE_COLORS.map((c) => [c.id, c.blocks[0]!])));
  const [result, setResult] = useState<Result | null>(null);
  const [progress, setProgress] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [view, setView] = useState<'art' | 'original'>('art');
  const [over, setOver] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);
  const worker = useRef<Worker | null>(null);
  const job = useRef(0);

  useEffect(() => {
    const w = new Worker(new URL('../convert/worker.ts', import.meta.url), { type: 'module' });
    worker.current = w;
    return () => w.terminate();
  }, []);

  const load = async (file: File | undefined) => {
    if (!file) return;
    setError(null);
    if (!file.type.startsWith('image/')) return setError('That is not an image');
    if (file.size > MAX_FILE) return setError('Images up to 40 MB');
    try {
      const bmp = await createImageBitmap(file);
      setBitmap(bmp);
      setName(file.name.replace(/\.[^.]+$/, '').slice(0, LIMITS.projectNameMax));
      // suggest a grid with the image's aspect ratio
      const ratio = bmp.width / bmp.height;
      if (gridW * gridH === 1 && Math.abs(ratio - 1) > 0.3) {
        if (ratio > 1) setGridW(Math.min(LIMITS.maxGrid, Math.round(ratio)));
        else setGridH(Math.min(LIMITS.maxGrid, Math.round(1 / ratio)));
      }
    } catch {
      setError('This image could not be read');
    }
  };

  /** The image scaled and adjusted to the grid, as opaque RGBA. */
  const scaled = useMemo(() => {
    if (!bitmap) return null;
    const w = 128 * gridW;
    const h = 128 * gridH;
    const c = new OffscreenCanvas(w, h);
    const g = c.getContext('2d', { willReadFrequently: true })!;
    g.fillStyle = background;
    g.fillRect(0, 0, w, h);
    g.imageSmoothingEnabled = true;
    g.imageSmoothingQuality = 'high';
    g.filter = `brightness(${brightness}%) contrast(${contrast}%) saturate(${saturation}%)`;
    let sx = 0, sy = 0, sw = bitmap.width, sh = bitmap.height, dx = 0, dy = 0, dw = w, dh = h;
    const src = bitmap.width / bitmap.height;
    const dst = w / h;
    if (fit === 'cover') {
      if (src > dst) { sw = bitmap.height * dst; sx = (bitmap.width - sw) / 2; } else { sh = bitmap.width / dst; sy = (bitmap.height - sh) / 2; }
    } else if (fit === 'contain') {
      if (src > dst) { dh = w / src; dy = (h - dh) / 2; } else { dw = h * src; dx = (w - dw) / 2; }
    }
    g.drawImage(bitmap, sx, sy, sw, sh, dx, dy, dw, dh);
    g.filter = 'none';
    const data = g.getImageData(0, 0, w, h);
    // flatten any transparency onto the background
    const [br, bg, bb] = [1, 3, 5].map((i) => parseInt(background.slice(i, i + 2), 16)) as [number, number, number];
    const d = data.data;
    for (let i = 0; i < d.length; i += 4) {
      const a = d[i + 3]! / 255;
      if (a < 1) {
        d[i] = d[i]! * a + br * (1 - a);
        d[i + 1] = d[i + 1]! * a + bg * (1 - a);
        d[i + 2] = d[i + 2]! * a + bb * (1 - a);
        d[i + 3] = 255;
      }
    }
    return { data, gridW, gridH };
  }, [bitmap, gridW, gridH, fit, background, brightness, contrast, saturation]);

  // convert (debounced) whenever the image or an option changes
  useEffect(() => {
    if (!scaled || !worker.current) return;
    const colors = [...enabled];
    if (colors.length === 0) {
      setError('Turn on at least one color');
      return;
    }
    const id = ++job.current;
    const t = setTimeout(() => {
      const opts: ConvertOptions = { gridW: scaled.gridW, gridH: scaled.gridH, colors, dither, metric, maxColorsPerMap: maxColors };
      const w = worker.current!;
      setProgress('Converting…');
      setError(null);
      w.onmessage = (e: MessageEvent<WorkerResponse>) => {
        const m = e.data;
        if (m.id !== job.current) return;
        if (m.kind === 'progress') setProgress(`Converting map ${m.done} of ${m.total}…`);
        else if (m.kind === 'error') {
          setProgress(null);
          setError(m.message);
        } else {
          setProgress(null);
          setResult({ maps: m.maps, counts: m.counts.map((c) => new Map(c)), capped: m.capped, gridW: scaled.gridW, gridH: scaled.gridH });
        }
      };
      const rgba = new Uint8ClampedArray(scaled.data.data);
      w.postMessage({ id, rgba, opts } satisfies WorkerRequest, [rgba.buffer]);
    }, 220);
    return () => clearTimeout(t);
  }, [scaled, enabled, dither, metric, maxColors]);

  const totals = useMemo(() => {
    const m = new Map<number, number>();
    for (const c of result?.counts ?? []) for (const [id, n] of c) m.set(id, (m.get(id) ?? 0) + n);
    return m;
  }, [result]);

  const submit = async () => {
    if (!result) return;
    setSubmitting(true);
    try {
      const palette: Record<string, string> = {};
      for (const id of totals.keys()) palette[String(id)] = `minecraft:${blocks[id]}`;
      await api.addProject({ name: name.trim() || 'Untitled', gridW: result.gridW, gridH: result.gridH, palette, maps: result.maps.map(toBase64) });
      toast('Added to the queue');
      onSubmitted();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setSubmitting(false);
    }
  };

  const toggle = (id: number) => {
    const next = new Set(enabled);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    setEnabled(next);
  };

  return (
    <>
      <div className="page-head">
        <div>
          <h1>New map art</h1>
          <p>Convert a picture into maps using every map color in all three heights. Each map is one build task.</p>
        </div>
        <div className="toolbar">
          {progress && <span className="row muted small"><Spinner /> {progress}</span>}
          <button className="btn primary" disabled={!result || submitting || !!progress} onClick={() => void submit()}>
            {submitting ? <Spinner /> : <Icon name="queue" size={16} />} Add {result ? result.maps.length : ''} map{result?.maps.length === 1 ? '' : 's'} to the queue
          </button>
        </div>
      </div>
      {error && <div className="alert error" style={{ marginBottom: 14 }}>{error}</div>}
      <div className="convert">
        <div className="stack">
          <div className="card card-pad stack">
            <div
              className={`drop ${over ? 'over' : ''}`}
              role="button"
              tabIndex={0}
              onClick={() => fileInput.current?.click()}
              onKeyDown={(e) => (e.key === 'Enter' || e.key === ' ') && fileInput.current?.click()}
              onDragOver={(e) => { e.preventDefault(); setOver(true); }}
              onDragLeave={() => setOver(false)}
              onDrop={(e) => { e.preventDefault(); setOver(false); void load(e.dataTransfer.files[0]); }}
            >
              <Icon name="upload" size={22} />
              <div style={{ fontWeight: 600, marginTop: 6 }}>{bitmap ? 'Replace image' : 'Drop an image or click to choose'}</div>
              <div className="small faint">{bitmap ? `${bitmap.width} × ${bitmap.height} px` : 'PNG, JPEG, WebP, GIF… processed in your browser'}</div>
            </div>
            <input ref={fileInput} type="file" accept="image/*" hidden onChange={(e) => void load(e.target.files?.[0])} />
            <label className="field">Name<input className="input" value={name} maxLength={LIMITS.projectNameMax} onChange={(e) => setName(e.target.value)} placeholder="My map art" /></label>
            <div className="row" style={{ alignItems: 'end' }}>
              <label className="field">Maps wide<input className="input num" type="number" min={1} max={LIMITS.maxGrid} value={gridW} onChange={(e) => setGridW(clamp(e.target.value))} /></label>
              <span style={{ paddingBottom: 8 }} className="faint">×</span>
              <label className="field">Maps high<input className="input num" type="number" min={1} max={LIMITS.maxGrid} value={gridH} onChange={(e) => setGridH(clamp(e.target.value))} /></label>
              <span className="faint small" style={{ paddingBottom: 9 }}>{128 * gridW} × {128 * gridH} px</span>
            </div>
            <div className="field">Fit
              <div className="seg">
                {(['cover', 'contain', 'stretch'] as Fit[]).map((f) => <button key={f} className={fit === f ? 'on' : ''} onClick={() => setFit(f)}>{f[0]!.toUpperCase() + f.slice(1)}</button>)}
              </div>
            </div>
            <label className="field">Background <span className="hint">Fills transparent and letterboxed areas</span>
              <input type="color" value={background} onChange={(e) => setBackground(e.target.value)} style={{ width: 60, height: 30, border: 0, background: 'none' }} />
            </label>
          </div>
          <div className="card card-pad stack">
            <h3>Adjust</h3>
            <Slider label="Brightness" value={brightness} set={setBrightness} />
            <Slider label="Contrast" value={contrast} set={setContrast} />
            <Slider label="Saturation" value={saturation} set={setSaturation} max={200} />
            <div className="field">Dithering
              <select className="select" value={dither} onChange={(e) => setDither(e.target.value as Dither)}>
                <option value="floyd-steinberg">Floyd–Steinberg (smooth gradients)</option>
                <option value="atkinson">Atkinson (crisper, more contrast)</option>
                <option value="bayer">Ordered (Bayer pattern)</option>
                <option value="none">None (flat areas)</option>
              </select>
            </div>
            <div className="field">Color matching
              <div className="seg">
                <button className={metric === 'lab' ? 'on' : ''} onClick={() => setMetric('lab')}>Perceptual (Lab)</button>
                <button className={metric === 'rgb' ? 'on' : ''} onClick={() => setMetric('rgb')}>Weighted RGB</button>
              </div>
            </div>
            <label className="field">Colors per map: {maxColors}
              <input type="range" min={2} max={MAX_COLORS_PER_MAP} value={maxColors} onChange={(e) => setMaxColors(Number(e.target.value))} />
              <span className="hint">A station yard has chests for {MAX_COLORS_PER_MAP} colors; busier maps keep their most used ones.</span>
            </label>
          </div>
        </div>
        <div className="stack">
          <div className="card">
            <div className="card-head">
              <div className="seg">
                <button className={view === 'art' ? 'on' : ''} onClick={() => setView('art')}>Map art</button>
                <button className={view === 'original' ? 'on' : ''} onClick={() => setView('original')}>Original</button>
              </div>
              {result && (
                <span className="small muted">
                  {totals.size} colors · {result.maps.length} map{result.maps.length === 1 ? '' : 's'}
                  {result.capped.length > 0 && ` · ${result.capped.length} capped to ${maxColors} colors`}
                </span>
              )}
            </div>
            <div className="card-pad">
              {scaled ? <Preview result={result} scaled={scaled.data} view={view} /> : (
                <div className="empty" style={{ padding: 80 }}>
                  <Icon name="convert" size={28} />
                  <div style={{ marginTop: 8 }}>Choose an image to see it as map art</div>
                </div>
              )}
            </div>
          </div>
          <div className="card">
            <div className="card-head">
              <h3>Colors and blocks</h3>
              <div className="row" style={{ gap: 6 }}>
                <span className="faint small">{enabled.size} of {BUILDABLE_COLORS.length} on</span>
                <button className="btn sm" onClick={() => setEnabled(new Set(BUILDABLE_COLORS.map((c) => c.id)))}>All</button>
                <button className="btn sm" onClick={() => setEnabled(new Set())}>None</button>
              </div>
            </div>
            <div className="card-pad">
              <div className="palette">
                {[...BUILDABLE_COLORS].sort((a, b) => (totals.get(b.id) ?? 0) - (totals.get(a.id) ?? 0)).map((c) => (
                  <div key={c.id} className={`swatch-row ${enabled.has(c.id) ? '' : 'off'}`}>
                    <input type="checkbox" checked={enabled.has(c.id)} onChange={() => toggle(c.id)} aria-label={`Use ${c.name}`} />
                    <span className="swatch" title={c.name}>
                      {[2, 1, 0].map((s) => { const rgb = packedToRgb(c.id * 4 + s)!; return <span key={s} style={{ background: `rgb(${rgb.join(',')})` }} />; })}
                    </span>
                    <div className="grow" style={{ minWidth: 0 }}>
                      <div className="swatch-name">{c.name.toLowerCase().replace(/_/g, ' ')}</div>
                      <select className="select" value={blocks[c.id]} onChange={(e) => setBlocks({ ...blocks, [c.id]: e.target.value })} aria-label={`Block for ${c.name}`}>
                        {c.blocks.map((b) => <option key={b} value={b}>{b.replace(/_/g, ' ')}</option>)}
                      </select>
                    </div>
                    <span className="count" title="Blocks needed">{totals.get(c.id)?.toLocaleString() ?? ''}</span>
                  </div>
                ))}
              </div>
              {totals.size > 0 && (
                <p className="faint small" style={{ margin: '12px 0 0' }}>
                  Counts are blocks in the finished art ({[...totals.values()].reduce((a, b) => a + b, 0).toLocaleString()} in all,
                  about {Math.ceil([...totals.values()].reduce((a, b) => a + Math.ceil(b / 64), 0))} stacks). Filler for the staircase comes on top.
                </p>
              )}
            </div>
          </div>
        </div>
      </div>
    </>
  );
}

function clamp(v: string): number {
  return Math.max(1, Math.min(LIMITS.maxGrid, Math.round(Number(v)) || 1));
}

function Slider({ label, value, set, max = 150 }: { label: string; value: number; set: (v: number) => void; max?: number }) {
  return (
    <label className="field">
      <span className="spread"><span>{label}</span><span className="faint small">{value}%</span></span>
      <input type="range" min={50} max={max} value={value} onChange={(e) => set(Number(e.target.value))} onDoubleClick={() => set(100)} />
    </label>
  );
}

function Preview({ result, scaled, view }: { result: Result | null; scaled: ImageData; view: 'art' | 'original' }) {
  const ref = useRef<HTMLCanvasElement>(null);
  const w = scaled.width;
  const h = scaled.height;
  useEffect(() => {
    const c = ref.current;
    const g = c?.getContext('2d');
    if (!c || !g) return;
    const show = view === 'art' && result && result.gridW * 128 === w && result.gridH * 128 === h
      ? new ImageData(render(result.maps, result.gridW, result.gridH, TABLE) as Uint8ClampedArray<ArrayBuffer>, w, h)
      : scaled;
    g.putImageData(show, 0, 0);
  }, [result, scaled, view, w, h]);
  // display at an integer zoom so pixels stay square
  const zoom = Math.max(1, Math.floor(Math.min(900 / w, 640 / h)));
  return (
    <div className="preview-wrap">
      <div style={{ position: 'relative', width: w * zoom, maxWidth: '100%', margin: '0 auto' }}>
        <canvas ref={ref} width={w} height={h} style={{ width: '100%', aspectRatio: `${w} / ${h}` }} />
        <Gridlines gridW={w / 128} gridH={h / 128} />
      </div>
    </div>
  );
}

function Gridlines({ gridW, gridH }: { gridW: number; gridH: number }) {
  if (gridW * gridH === 1) return null;
  const lines = [];
  for (let i = 1; i < gridW; i++) lines.push(<div key={`v${i}`} style={{ position: 'absolute', top: 0, bottom: 0, left: `${(i / gridW) * 100}%`, borderLeft: '1px dashed rgba(255,255,255,0.55)', mixBlendMode: 'difference' }} />);
  for (let i = 1; i < gridH; i++) lines.push(<div key={`h${i}`} style={{ position: 'absolute', left: 0, right: 0, top: `${(i / gridH) * 100}%`, borderTop: '1px dashed rgba(255,255,255,0.55)', mixBlendMode: 'difference' }} />);
  return <div className="compare">{lines}</div>;
}
