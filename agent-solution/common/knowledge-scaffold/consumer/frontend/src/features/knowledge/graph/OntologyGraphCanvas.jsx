// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useMemo, useRef, useState } from 'react';
import { LocateFixed, Minus, Plus } from 'lucide-react';

import { layoutOntologyGraph } from './ontologyGraphLayout';
import './ontologyGraphCanvas.css';

export default function OntologyGraphCanvas({
  nodes, children, className = '', animated = false, label, hint, overlay, onBackgroundClick,
}) {
  const layout = useMemo(() => layoutOntologyGraph(nodes), [nodes]);
  const [zoom, setZoom] = useState(1);
  const [pan, setPan] = useState({ x: 0, y: 0 });
  const dragRef = useRef(null);
  const draggedRef = useRef(false);
  const viewSize = layout.size / zoom;
  const origin = (layout.size - viewSize) / 2;
  const canReset = zoom !== 1 || pan.x !== 0 || pan.y !== 0;
  const endDrag = () => {
    dragRef.current = null;
  };
  const movePointer = (event) => {
    const drag = dragRef.current;
    if (!drag) {
      return;
    }
    const bounds = event.currentTarget.getBoundingClientRect();
    const scale = viewSize / Math.min(bounds.width, bounds.height);
    if (Math.hypot(event.clientX - drag.clientX, event.clientY - drag.clientY) > 3) {
      draggedRef.current = true;
    }
    setPan({ x: drag.x - (event.clientX - drag.clientX) * scale, y: drag.y - (event.clientY - drag.clientY) * scale });
  };
  return (
    <div className={`ontology-graph-canvas ${className}`} data-animated={animated}>
      <div className="ontology-graph-zoom" role="group" aria-label="图谱视图">
        <button type="button" aria-label="放大图谱" disabled={zoom >= 3} onClick={() => setZoom(Math.min(3, zoom + 0.25))}>
          <Plus size={14} />
        </button>
        <span>{Math.round(zoom * 100)}%</span>
        <button type="button" aria-label="缩小图谱" disabled={zoom <= 0.5}
          onClick={() => setZoom(Math.max(0.5, zoom - 0.25))}>
          <Minus size={14} />
        </button>
        {canReset && (
          <button type="button" aria-label="重置图谱视图" title="恢复到 100% 并将图谱居中"
            onClick={() => { setZoom(1); setPan({ x: 0, y: 0 }); }}>
            <LocateFixed size={14} />
          </button>
        )}
      </div>
      {overlay}
      <svg
        viewBox={`${origin + pan.x} ${origin + pan.y} ${viewSize} ${viewSize}`}
        role="group"
        aria-label={label}
        onPointerDown={(event) => {
          if (event.button !== 0 || event.target.closest('[data-node-id]')) {
            return;
          }
          draggedRef.current = false;
          dragRef.current = { ...pan, clientX: event.clientX, clientY: event.clientY };
          event.currentTarget.setPointerCapture?.(event.pointerId);
        }}
        onPointerMove={movePointer}
        onPointerUp={endDrag}
        onPointerCancel={endDrag}
        onLostPointerCapture={endDrag}
        onClick={(event) => {
          if (!draggedRef.current &&
            !event.target.closest('[data-node-id], [data-edge-index], [data-edge-label-index]')) {
            onBackgroundClick?.();
          }
        }}
      >
        {layout.orbits.map(({ type, cx, cy, radius }) => (
          <circle key={type} className="ontology-graph-orbit" cx={cx} cy={cy} r={radius} />
        ))}
        {children({ positions: layout.positions, zoom })}
      </svg>
      <span className="ontology-graph-pan-hint">{hint}</span>
    </div>
  );
}
