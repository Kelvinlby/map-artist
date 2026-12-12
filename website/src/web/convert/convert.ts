/**
 * Image to map-art conversion. The image (already scaled to 128·gridW × 128·gridH) is cut into maps; each pixel gets
 * the nearest of the allowed map colors in all three buildable shades (LOW, NORMAL, HIGH: the height staircase), with
 * optional dithering. A map that would use more colors than one station yard holds is converted again with only its
 * most used colors. Pure code: runs in a Web Worker and in tests.
 */

import { packedToRgb } from '../../shared/map-colors.ts';

export type Dither = 'none' | 'floyd-steinberg' | 'atkinson' | 'bayer';
export type Metric = 'lab' | 'rgb';

export interface ConvertOptions {
  gridW: number;
  gridH: number;
  /** Allowed base color ids. */
  colors: number[];
  dither: Dither;
  metric: Metric;
  /** Most base colors one map may use. */
  maxColorsPerMap: number;
}

export interface ConvertResult {
  /** Row-major blueprints (colorId * 4 + shade per pixel, x + 128 y). */
  maps: Uint8Array[];
  /** Pixels per base color id, per map. */
  counts: Map<number, number>[];
  /** Maps whose colors were cut down to the cap. */
  capped: number[];
}

interface Entry {
  packed: number;
  rgb: [number, number, number];
  key: [number, number, number];
}

// ---- color math ----

function srgbToLinear(v: number): number {
  const s = v / 255;
  return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
}

const LINEAR = Float64Array.from({ length: 256 }, (_, i) => srgbToLinear(i));

export function rgbToLab(r: number, g: number, b: number): [number, number, number] {
  const lr = LINEAR[Math.max(0, Math.min(255, Math.round(r)))]!;
  const lg = LINEAR[Math.max(0, Math.min(255, Math.round(g)))]!;
  const lb = LINEAR[Math.max(0, Math.min(255, Math.round(b)))]!;
  const x = (lr * 0.4124564 + lg * 0.3575761 + lb * 0.1804375) / 0.95047;
  const y = lr * 0.2126729 + lg * 0.7151522 + lb * 0.072175;
  const z = (lr * 0.0193339 + lg * 0.119192 + lb * 0.9503041) / 1.08883;
  const f = (t: number) => (t > 216 / 24389 ? Math.cbrt(t) : (24389 / 27 * t + 16) / 116);
  const fx = f(x);
  const fy = f(y);
  const fz = f(z);
  return [116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz)];
}

/** Coordinates in which plain squared distance is the metric. 'rgb' uses the "redmean" weights. */
function metricKey(metric: Metric, r: number, g: number, b: number): [number, number, number] {
  if (metric === 'lab') return rgbToLab(r, g, b);
  return [r * Math.sqrt(2.5), g * 2, b * Math.sqrt(2.5)];
}

function paletteFor(colors: number[], metric: Metric): Entry[] {
  const out: Entry[] = [];
  for (const c of colors) {
    for (const shade of [0, 1, 2]) {
      const packed = c * 4 + shade;
      const rgb = packedToRgb(packed);
      if (rgb) out.push({ packed, rgb, key: metricKey(metric, rgb[0], rgb[1], rgb[2]) });
    }
  }
  return out;
}

/** Nearest palette entry, cached on a 6-bit-per-channel grid (fine enough once dithering adds its own noise). */
class Nearest {
  private readonly palette: Entry[];
  private readonly metric: Metric;
  private readonly cache = new Int16Array(1 << 18).fill(-1);

  constructor(palette: Entry[], metric: Metric) {
    this.palette = palette;
    this.metric = metric;
  }

  find(r: number, g: number, b: number): Entry {
    const ri = Math.max(0, Math.min(255, r)) >> 2;
    const gi = Math.max(0, Math.min(255, g)) >> 2;
    const bi = Math.max(0, Math.min(255, b)) >> 2;
    const k = (ri << 12) | (gi << 6) | bi;
    const hit = this.cache[k]!;
    if (hit >= 0) return this.palette[hit]!;
    const [a0, a1, a2] = metricKey(this.metric, (ri << 2) + 2, (gi << 2) + 2, (bi << 2) + 2);
    let best = 0;
    let bestD = Infinity;
    for (let i = 0; i < this.palette.length; i++) {
      const p = this.palette[i]!.key;
      const d = (p[0] - a0) ** 2 + (p[1] - a1) ** 2 + (p[2] - a2) ** 2;
      if (d < bestD) {
        bestD = d;
        best = i;
      }
    }
    this.cache[k] = best;
    return this.palette[best]!;
  }
}

const BAYER4 = [0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5];

/** Converts one 128×128 region of the image (RGBA, row stride `width`) to a blueprint. */
function convertRegion(rgba: Uint8ClampedArray, width: number, x0: number, y0: number, nearest: Nearest, dither: Dither): Uint8Array {
  const out = new Uint8Array(128 * 128);
  // working copy in floats so diffused error can go past 0..255
  const buf = new Float32Array(128 * 128 * 3);
  for (let y = 0; y < 128; y++) {
    for (let x = 0; x < 128; x++) {
      const s = ((y0 + y) * width + x0 + x) * 4;
      const d = (y * 128 + x) * 3;
      buf[d] = rgba[s]!;
      buf[d + 1] = rgba[s + 1]!;
      buf[d + 2] = rgba[s + 2]!;
    }
  }
  const spread = (x: number, y: number, er: number, eg: number, eb: number, w: number) => {
    if (x < 0 || x >= 128 || y >= 128) return;
    const d = (y * 128 + x) * 3;
    buf[d] = buf[d]! + er * w;
    buf[d + 1] = buf[d + 1]! + eg * w;
    buf[d + 2] = buf[d + 2]! + eb * w;
  };
  for (let y = 0; y < 128; y++) {
    // serpentine for error diffusion: alternate direction every row
    const rtl = dither !== 'none' && dither !== 'bayer' && y % 2 === 1;
    for (let i = 0; i < 128; i++) {
      const x = rtl ? 127 - i : i;
      const d = (y * 128 + x) * 3;
      let r = buf[d]!;
      let g = buf[d + 1]!;
      let b = buf[d + 2]!;
      if (dither === 'bayer') {
        const t = (BAYER4[(y & 3) * 4 + (x & 3)]! / 16 - 0.5) * 24;
        r += t;
        g += t;
        b += t;
      }
      const e = nearest.find(Math.round(r), Math.round(g), Math.round(b));
      out[y * 128 + x] = e.packed;
      if (dither === 'none' || dither === 'bayer') continue;
      const er = r - e.rgb[0];
      const eg = g - e.rgb[1];
      const eb = b - e.rgb[2];
      const dir = rtl ? -1 : 1;
      if (dither === 'floyd-steinberg') {
        spread(x + dir, y, er, eg, eb, 7 / 16);
        spread(x - dir, y + 1, er, eg, eb, 3 / 16);
        spread(x, y + 1, er, eg, eb, 5 / 16);
        spread(x + dir, y + 1, er, eg, eb, 1 / 16);
      } else {
        // Atkinson: 3/4 of the error, keeps contrast
        for (const [dx, dy] of [[1, 0], [2, 0], [-1, 1], [0, 1], [1, 1], [0, 2]] as const) spread(x + dx * dir, y + dy, er, eg, eb, 1 / 8);
      }
    }
  }
  return out;
}

function countColors(map: Uint8Array): Map<number, number> {
  const counts = new Map<number, number>();
  for (const p of map) counts.set(p >> 2, (counts.get(p >> 2) ?? 0) + 1);
  return counts;
}

/** Converts the scaled image (RGBA, 128·gridW wide, 128·gridH high, opaque) to blueprints. */
export function convert(rgba: Uint8ClampedArray, opts: ConvertOptions, onProgress?: (done: number, total: number) => void): ConvertResult {
  const width = 128 * opts.gridW;
  if (rgba.length !== width * 128 * opts.gridH * 4) throw new Error('Image size does not match the grid');
  if (opts.colors.length === 0) throw new Error('Pick at least one color');
  const full = new Nearest(paletteFor(opts.colors, opts.metric), opts.metric);
  const maps: Uint8Array[] = [];
  const counts: Map<number, number>[] = [];
  const capped: number[] = [];
  const total = opts.gridW * opts.gridH;
  for (let row = 0; row < opts.gridH; row++) {
    for (let col = 0; col < opts.gridW; col++) {
      let map = convertRegion(rgba, width, col * 128, row * 128, full, opts.dither);
      let c = countColors(map);
      if (c.size > opts.maxColorsPerMap) {
        // keep the most used colors and convert again with only those
        const keep = [...c.entries()].sort((a, b) => b[1] - a[1]).slice(0, opts.maxColorsPerMap).map(([id]) => id);
        map = convertRegion(rgba, width, col * 128, row * 128, new Nearest(paletteFor(keep, opts.metric), opts.metric), opts.dither);
        c = countColors(map);
        capped.push(maps.length);
      }
      maps.push(map);
      counts.push(c);
      onProgress?.(maps.length, total);
    }
  }
  return { maps, counts, capped };
}

/** Renders blueprints back to an RGBA image of the whole grid (what the finished maps look like). */
export function render(maps: Uint8Array[], gridW: number, gridH: number, table: Uint8ClampedArray): Uint8ClampedArray {
  const width = 128 * gridW;
  const out = new Uint8ClampedArray(width * 128 * gridH * 4);
  maps.forEach((map, i) => {
    const x0 = (i % gridW) * 128;
    const y0 = Math.floor(i / gridW) * 128;
    for (let y = 0; y < 128; y++) {
      for (let x = 0; x < 128; x++) {
        const p = map[y * 128 + x]! * 4;
        const o = ((y0 + y) * width + x0 + x) * 4;
        out[o] = table[p]!;
        out[o + 1] = table[p + 1]!;
        out[o + 2] = table[p + 2]!;
        out[o + 3] = table[p + 3]!;
      }
    }
  });
  return out;
}
