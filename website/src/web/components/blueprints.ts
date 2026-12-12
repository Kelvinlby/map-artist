/** Project blueprints, fetched once per project and cached for the session. */

import { useEffect, useState } from 'react';
import { packedRgbaTable } from '../../shared/map-colors.ts';
import { api, fromBase64 } from '../api.ts';

const cache = new Map<number, Promise<Uint8Array[]>>();

export function loadBlueprints(projectId: number): Promise<Uint8Array[]> {
  let p = cache.get(projectId);
  if (!p) {
    p = api.blueprints(projectId).then((r) => r.maps.map(fromBase64));
    p.catch(() => cache.delete(projectId));
    cache.set(projectId, p);
  }
  return p;
}

export function useBlueprints(projectId: number | null): Uint8Array[] | null {
  const [maps, setMaps] = useState<Uint8Array[] | null>(null);
  useEffect(() => {
    setMaps(null);
    if (projectId === null) return;
    let live = true;
    loadBlueprints(projectId).then((m) => live && setMaps(m), () => {});
    return () => {
      live = false;
    };
  }, [projectId]);
  return maps;
}

/** RGBA for every packed map byte. */
export const RGBA = packedRgbaTable();

/** Writes a 128×128 map into ImageData at (x0, y0). alpha scales the opacity (for ghost blueprints). */
export function paintMap(img: ImageData, map: Uint8Array, x0 = 0, y0 = 0, alpha = 1): void {
  for (let y = 0; y < 128; y++) {
    for (let x = 0; x < 128; x++) {
      const p = map[y * 128 + x]! * 4;
      const o = ((y0 + y) * img.width + x0 + x) * 4;
      img.data[o] = RGBA[p]!;
      img.data[o + 1] = RGBA[p + 1]!;
      img.data[o + 2] = RGBA[p + 2]!;
      img.data[o + 3] = RGBA[p + 3]! * alpha;
    }
  }
}
