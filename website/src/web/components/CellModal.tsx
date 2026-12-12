/** Admin: set or clear an agent's home platform (the map cell its yard and lane belong to, doc/platform.md). */

import { useState } from 'react';
import type { AgentView } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { Modal, toast } from './ui.tsx';

export function CellModal({ agent, onClose }: { agent: AgentView; onClose: () => void }) {
  const [a, setA] = useState(String(agent.cell?.a ?? 0));
  const [b, setB] = useState(String(agent.cell?.b ?? 0));
  const [g, setG] = useState(String(agent.cell?.groundY ?? -61));
  const [xp, setXp] = useState(agent.cell?.xpBath ?? false);
  const [error, setError] = useState<string | null>(null);

  const save = async (clear: boolean) => {
    try {
      await api.setCell(agent.id, clear ? null : { a: Number(a), b: Number(b), groundY: Number(g), xpBath: xp });
      toast(clear ? 'Home platform cleared' : 'Home platform saved');
      onClose();
    } catch (e) {
      setError(errorText(e));
    }
  };

  return (
    <Modal title={`Home platform of ${agent.name}`} onClose={onClose} footer={
      <>
        {agent.cell && <button className="btn danger" onClick={() => void save(true)}>Clear</button>}
        <span className="grow" />
        <button className="btn" onClick={onClose}>Cancel</button>
        <button className="btn primary" onClick={() => void save(false)}>Save</button>
      </>
    }>
      <p className="muted small" style={{ margin: 0 }}>
        The dispatcher builds every map of this agent on this cell (blocks x = 128a ± 64, z = 128b ± 64), with the station yard
        south of it. The yard's restock chests must hold the palette of each map: filler, map, glass pane, then the colors by id.
      </p>
      <div className="form-grid" style={{ gridTemplateColumns: 'repeat(3, 1fr)' }}>
        <label className="field">Cell a<input className="input" type="number" value={a} onChange={(e) => setA(e.target.value)} /></label>
        <label className="field">Cell b<input className="input" type="number" value={b} onChange={(e) => setB(e.target.value)} /></label>
        <label className="field">Floor Y<input className="input" type="number" value={g} onChange={(e) => setG(e.target.value)} /></label>
      </div>
      <label className="check"><input type="checkbox" checked={xp} onChange={(e) => setXp(e.target.checked)} /> The yard has an xp bath (mending tools)</label>
      <div className="faint small">Cell center: x {128 * Number(a) || 0}, z {128 * Number(b) || 0}. Cells in one column must be 2 apart from other agents' cells.</div>
      {error && <div className="alert error">{error}</div>}
    </Modal>
  );
}
