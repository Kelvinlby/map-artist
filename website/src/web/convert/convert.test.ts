import assert from 'node:assert/strict';
import { test } from 'node:test';
import { BUILDABLE_COLORS, isBuildablePixel, packedToRgb } from '../../shared/map-colors.ts';
import { convert } from './convert.ts';

function image(gridW: number, gridH: number, fill: (x: number, y: number) => [number, number, number]): Uint8ClampedArray {
  const w = 128 * gridW;
  const h = 128 * gridH;
  const out = new Uint8ClampedArray(w * h * 4);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) out.set([...fill(x, y), 255], (y * w + x) * 4);
  return out;
}

const ALL = BUILDABLE_COLORS.map((c) => c.id);

test('an exact map color comes out as itself, in every shade', () => {
  const rgb = [packedToRgb(28 * 4 + 0)!, packedToRgb(28 * 4 + 1)!, packedToRgb(28 * 4 + 2)!];
  const img = image(1, 1, (x) => rgb[x % 3]!);
  const { maps } = convert(img, { gridW: 1, gridH: 1, colors: ALL, dither: 'none', metric: 'lab', maxColorsPerMap: 37 });
  for (let x = 0; x < 128; x++) assert.equal(maps[0]![x], 28 * 4 + (x % 3));
});

test('every pixel is buildable and the maps are cut row-major', () => {
  const img = image(2, 1, (x, y) => [(x * 2) % 256, (y * 2) % 256, x < 128 ? 30 : 220]);
  for (const dither of ['none', 'floyd-steinberg', 'atkinson', 'bayer'] as const) {
    const r = convert(img, { gridW: 2, gridH: 1, colors: ALL, dither, metric: 'lab', maxColorsPerMap: 37 });
    assert.equal(r.maps.length, 2);
    for (const m of r.maps) {
      assert.equal(m.length, 16384);
      assert.ok(m.every(isBuildablePixel), dither);
    }
  }
});

test('a busy map is cut down to the color cap', () => {
  const img = image(1, 1, (x, y) => [(x * 37 + y * 11) % 256, (x * 13 + y * 29) % 256, (x * 7 + y * 53) % 256]);
  const r = convert(img, { gridW: 1, gridH: 1, colors: ALL, dither: 'floyd-steinberg', metric: 'rgb', maxColorsPerMap: 5 });
  assert.ok(r.counts[0]!.size <= 5);
  assert.deepEqual(r.capped, [0]);
});

test('only allowed colors are used', () => {
  const img = image(1, 1, (x, y) => [x * 2, y * 2, 128]);
  const r = convert(img, { gridW: 1, gridH: 1, colors: [8, 29], dither: 'floyd-steinberg', metric: 'lab', maxColorsPerMap: 37 });
  assert.ok(r.maps[0]!.every((p) => p >> 2 === 8 || p >> 2 === 29));
});
