// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 - see LICENSE for details.

import { useCallback, useEffect, useRef, useState } from "react";
import type { PointerEvent as ReactPointerEvent, WheelEvent as ReactWheelEvent } from "react";
import { Focus, Maximize2, Minimize2, ZoomIn, ZoomOut } from "lucide-react";
import type { GraphEdge, GraphNode } from "../../types/index";

interface ReportGraphProps {
  nodes: GraphNode[];
  edges: GraphEdge[];
  isDark: boolean;
}

interface SimPosition {
  x: number;
  y: number;
  vx: number;
  vy: number;
}

interface ViewTransform {
  scale: number;
  x: number;
  y: number;
}

const INITIAL_ALPHA = 1;
const ALPHA_DECAY = 0.98;
const ALPHA_THRESHOLD = 0.01;
const MIN_SCALE = 0.2;
const MAX_SCALE = 5;
const DEFAULT_VIEW: ViewTransform = { scale: 1, x: 0, y: 0 };

const NODE_COLORS: Record<string, string> = {
  document: "#3b82f6",
  entity: "#34d399",
  concept: "#a78bfa",
  report: "#f59e0b",
};

const LEGEND = [
  { type: "document", label: "\u6587\u6863" },
  { type: "entity", label: "\u5b9e\u4f53" },
  { type: "concept", label: "\u6982\u5ff5" },
  { type: "report", label: "\u62a5\u544a" },
];

function clampScale(scale: number): number {
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, scale));
}

export function ReportGraph({ nodes, edges, isDark }: ReportGraphProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const positionsRef = useRef<Map<string, SimPosition>>(new Map());
  const sizeRef = useRef({ width: 0, height: 0, dpr: 1 });
  const layoutCenterRef = useRef({ x: 0, y: 0 });
  const viewRef = useRef<ViewTransform>(DEFAULT_VIEW);
  const drawRef = useRef<() => void>(() => {});
  const animationRef = useRef(0);
  const alphaRef = useRef(INITIAL_ALPHA);
  const panRef = useRef<{ pointerId: number; x: number; y: number } | null>(null);
  const [view, setView] = useState<ViewTransform>(DEFAULT_VIEW);
  const [isPanning, setIsPanning] = useState(false);
  const [isFullscreen, setIsFullscreen] = useState(false);

  const applyView = useCallback((next: ViewTransform) => {
    viewRef.current = next;
    setView(next);
    drawRef.current();
  }, []);

  const ensurePositions = useCallback((width: number, height: number) => {
    const positions = positionsRef.current;
    const nodeIds = new Set(nodes.map((node) => node.id));
    for (const id of positions.keys()) {
      if (!nodeIds.has(id)) {
        positions.delete(id);
      }
    }

    const centerX = width / 2;
    const centerY = height / 2;
    layoutCenterRef.current = { x: centerX, y: centerY };
    const radius = Math.max(60, Math.min(220, Math.min(width, height) * 0.3));
    nodes.forEach((node, index) => {
      if (positions.has(node.id)) {
        return;
      }
      const angle = (2 * Math.PI * index) / Math.max(nodes.length, 1);
      const distance = nodes.length === 1 ? 0 : radius * (0.8 + Math.random() * 0.4);
      positions.set(node.id, {
        x: centerX + Math.cos(angle) * distance,
        y: centerY + Math.sin(angle) * distance,
        vx: 0,
        vy: 0,
      });
    });
  }, [nodes]);

  const fitGraph = useCallback(() => {
    const { width, height } = sizeRef.current;
    if (width <= 0 || height <= 0) {
      return;
    }
    const positions = Array.from(positionsRef.current.values());
    if (positions.length === 0) {
      applyView(DEFAULT_VIEW);
      return;
    }

    const xs = positions.map((position) => position.x);
    const ys = positions.map((position) => position.y);
    const minX = Math.min(...xs);
    const maxX = Math.max(...xs);
    const minY = Math.min(...ys);
    const maxY = Math.max(...ys);
    const padding = 72;
    const scale = clampScale(Math.min(
      Math.max(width - padding * 2, 1) / Math.max(maxX - minX + 48, 1),
      Math.max(height - padding * 2, 1) / Math.max(maxY - minY + 64, 1),
    ));
    applyView({
      scale,
      x: width / 2 - ((minX + maxX) / 2) * scale,
      y: height / 2 - ((minY + maxY) / 2) * scale,
    });
  }, [applyView]);

  const draw = useCallback(() => {
    const canvas = canvasRef.current;
    const { width, height, dpr } = sizeRef.current;
    if (!canvas || width <= 0 || height <= 0) {
      return;
    }
    const ctx = canvas.getContext("2d");
    if (!ctx) {
      return;
    }

    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, width, height);
    ctx.fillStyle = isDark ? "#0a0e1a" : "#f8fafc";
    ctx.fillRect(0, 0, width, height);

    const transform = viewRef.current;
    const positions = positionsRef.current;
    ctx.save();
    ctx.translate(transform.x, transform.y);
    ctx.scale(transform.scale, transform.scale);

    ctx.strokeStyle = isDark ? "rgba(100, 116, 139, 0.3)" : "rgba(100, 116, 139, 0.2)";
    ctx.lineWidth = 1 / transform.scale;
    for (const edge of edges) {
      const source = positions.get(edge.source);
      const target = positions.get(edge.target);
      if (!source || !target) {
        continue;
      }
      ctx.beginPath();
      ctx.moveTo(source.x, source.y);
      ctx.lineTo(target.x, target.y);
      ctx.stroke();

      if (edge.label) {
        ctx.fillStyle = isDark ? "#64748b" : "#94a3b8";
        ctx.font = "9px sans-serif";
        ctx.textAlign = "center";
        ctx.fillText(
          edge.label,
          (source.x + target.x) / 2,
          (source.y + target.y) / 2 - 4,
        );
      }
    }

    for (const node of nodes) {
      const position = positions.get(node.id);
      if (!position) {
        continue;
      }
      ctx.beginPath();
      ctx.arc(position.x, position.y, 8, 0, Math.PI * 2);
      ctx.fillStyle = NODE_COLORS[node.type] ?? "#64748b";
      ctx.fill();

      ctx.fillStyle = isDark ? "#e2e8f0" : "#1e293b";
      ctx.font = "11px sans-serif";
      ctx.textAlign = "center";
      ctx.fillText(node.label, position.x, position.y + 20);
    }
    ctx.restore();
  }, [edges, isDark, nodes]);

  useEffect(() => {
    drawRef.current = draw;
    draw();
  }, [draw]);

  useEffect(() => {
    const container = containerRef.current;
    const canvas = canvasRef.current;
    if (!container || !canvas) {
      return;
    }

    const resize = () => {
      const width = Math.round(container.clientWidth);
      const height = Math.round(container.clientHeight);
      if (width <= 0 || height <= 0) {
        return;
      }
      const dpr = Math.max(1, window.devicePixelRatio || 1);
      const previous = sizeRef.current;
      if (previous.width === width && previous.height === height && previous.dpr === dpr) {
        return;
      }

      sizeRef.current = { width, height, dpr };
      canvas.width = Math.round(width * dpr);
      canvas.height = Math.round(height * dpr);
      canvas.style.width = `${width}px`;
      canvas.style.height = `${height}px`;
      ensurePositions(width, height);
      fitGraph();
    };

    resize();
    const observer = new ResizeObserver(resize);
    observer.observe(container);
    return () => observer.disconnect();
  }, [ensurePositions, fitGraph, isFullscreen]);

  useEffect(() => {
    cancelAnimationFrame(animationRef.current);
    positionsRef.current.clear();
    const { width, height } = sizeRef.current;
    ensurePositions(width, height);
    fitGraph();
    alphaRef.current = INITIAL_ALPHA;

    if (nodes.length === 0 || width <= 0 || height <= 0) {
      drawRef.current();
      return;
    }

    const simulate = () => {
      const alpha = alphaRef.current;
      if (alpha < ALPHA_THRESHOLD) {
        animationRef.current = 0;
        drawRef.current();
        return;
      }

      const positions = positionsRef.current;
      for (let i = 0; i < nodes.length; i += 1) {
        for (let j = i + 1; j < nodes.length; j += 1) {
          const a = positions.get(nodes[i].id);
          const b = positions.get(nodes[j].id);
          if (!a || !b) {
            continue;
          }
          const dx = a.x - b.x;
          const dy = a.y - b.y;
          const distance = Math.sqrt(dx * dx + dy * dy) || 1;
          const force = (1500 * alpha) / (distance * distance);
          a.vx += (dx / distance) * force;
          a.vy += (dy / distance) * force;
          b.vx -= (dx / distance) * force;
          b.vy -= (dy / distance) * force;
        }
      }

      for (const edge of edges) {
        const source = positions.get(edge.source);
        const target = positions.get(edge.target);
        if (!source || !target) {
          continue;
        }
        const dx = target.x - source.x;
        const dy = target.y - source.y;
        source.vx += dx * 0.005 * alpha;
        source.vy += dy * 0.005 * alpha;
        target.vx -= dx * 0.005 * alpha;
        target.vy -= dy * 0.005 * alpha;
      }

      const center = layoutCenterRef.current;
      for (const position of positions.values()) {
        position.vx += (center.x - position.x) * 0.01 * alpha;
        position.vy += (center.y - position.y) * 0.01 * alpha;
        position.vx *= 0.85;
        position.vy *= 0.85;
        position.x += position.vx;
        position.y += position.vy;
      }

      drawRef.current();
      alphaRef.current *= ALPHA_DECAY;
      animationRef.current = requestAnimationFrame(simulate);
    };

    simulate();
    return () => cancelAnimationFrame(animationRef.current);
  }, [edges, ensurePositions, fitGraph, nodes]);

  useEffect(() => {
    if (!isFullscreen) {
      return;
    }
    const previousOverflow = document.body.style.overflow;
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setIsFullscreen(false);
      }
    };
    document.body.style.overflow = "hidden";
    window.addEventListener("keydown", handleKeyDown);
    return () => {
      document.body.style.overflow = previousOverflow;
      window.removeEventListener("keydown", handleKeyDown);
    };
  }, [isFullscreen]);

  const zoomAt = useCallback((factor: number, screenX?: number, screenY?: number) => {
    const canvas = canvasRef.current;
    const { width, height } = sizeRef.current;
    if (!canvas || width <= 0 || height <= 0) {
      return;
    }
    const anchorX = screenX ?? width / 2;
    const anchorY = screenY ?? height / 2;
    const current = viewRef.current;
    const scale = clampScale(current.scale * factor);
    const ratio = scale / current.scale;
    applyView({
      scale,
      x: anchorX - (anchorX - current.x) * ratio,
      y: anchorY - (anchorY - current.y) * ratio,
    });
  }, [applyView]);

  const handleWheel = useCallback((event: ReactWheelEvent<HTMLCanvasElement>) => {
    event.preventDefault();
    const rect = event.currentTarget.getBoundingClientRect();
    zoomAt(
      Math.exp(-event.deltaY * 0.0015),
      event.clientX - rect.left,
      event.clientY - rect.top,
    );
  }, [zoomAt]);

  const stopPanning = useCallback((event: ReactPointerEvent<HTMLCanvasElement>) => {
    if (panRef.current?.pointerId !== event.pointerId) {
      return;
    }
    panRef.current = null;
    setIsPanning(false);
    if (event.currentTarget.hasPointerCapture?.(event.pointerId)) {
      event.currentTarget.releasePointerCapture(event.pointerId);
    }
  }, []);

  const controlStyle = {
    width: 32,
    height: 32,
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    padding: 0,
    border: "1px solid var(--border-primary)",
    borderRadius: "var(--radius-md)",
    background: "var(--bg-primary)",
    color: "var(--text-secondary)",
    cursor: nodes.length === 0 ? "default" : "pointer",
  } as const;

  return (
    <div
      ref={containerRef}
      data-testid="report-graph"
      data-fullscreen={isFullscreen ? "true" : "false"}
      data-zoom={view.scale}
      data-pan-x={view.x}
      data-pan-y={view.y}
      style={{
        position: isFullscreen ? "fixed" : "relative",
        inset: isFullscreen ? 0 : undefined,
        zIndex: isFullscreen ? 1000 : undefined,
        width: "100%",
        height: isFullscreen ? "100dvh" : "100%",
        minHeight: 280,
        overflow: "hidden",
        background: isDark ? "#0a0e1a" : "#f8fafc",
      }}
    >
      <canvas
        ref={canvasRef}
        data-testid="report-graph-canvas"
        role="img"
        aria-label={"\u77e5\u8bc6\u5e93\u5173\u7cfb\u56fe\uff0c\u53ef\u6eda\u8f6e\u7f29\u653e\u5e76\u62d6\u52a8\u6d4f\u89c8"}
        onWheel={handleWheel}
        onPointerDown={(event) => {
          if (event.button !== 0 || nodes.length === 0) {
            return;
          }
          panRef.current = { pointerId: event.pointerId, x: event.clientX, y: event.clientY };
          event.currentTarget.setPointerCapture?.(event.pointerId);
          setIsPanning(true);
        }}
        onPointerMove={(event) => {
          const pan = panRef.current;
          if (!pan || pan.pointerId !== event.pointerId) {
            return;
          }
          const dx = event.clientX - pan.x;
          const dy = event.clientY - pan.y;
          panRef.current = { pointerId: event.pointerId, x: event.clientX, y: event.clientY };
          applyView({ ...viewRef.current, x: viewRef.current.x + dx, y: viewRef.current.y + dy });
        }}
        onPointerUp={stopPanning}
        onPointerCancel={stopPanning}
        style={{
          display: "block",
          width: "100%",
          height: "100%",
          cursor: isPanning ? "grabbing" : nodes.length > 0 ? "grab" : "default",
          touchAction: "none",
        }}
      />

      {nodes.length === 0 && (
        <div style={{
          position: "absolute",
          inset: 0,
          display: "flex",
          alignItems: "center",
          justifyContent: "center",
          color: "var(--text-tertiary)",
          fontSize: "var(--text-sm)",
          pointerEvents: "none",
        }}>
          {"\u6682\u65e0\u5173\u7cfb\u56fe\u6570\u636e"}
        </div>
      )}

      <div style={{
        position: "absolute",
        top: "var(--space-3)",
        left: "var(--space-3)",
        right: "var(--space-3)",
        display: "flex",
        alignItems: "center",
        justifyContent: "space-between",
        gap: "var(--space-2)",
        pointerEvents: "none",
      }}>
        <span
          data-testid="report-graph-stats"
          style={{
            flexShrink: 0,
            padding: "6px 10px",
            borderRadius: "var(--radius-md)",
            background: "color-mix(in srgb, var(--bg-primary) 88%, transparent)",
            color: "var(--text-tertiary)",
            fontSize: "var(--text-xs)",
          }}
        >
          {nodes.length} {"\u8282\u70b9"} {edges.length} {"\u8fb9"}
        </span>
        <div style={{ display: "flex", alignItems: "center", gap: 4, pointerEvents: "auto" }}>
          <output
            aria-label={"\u5f53\u524d\u7f29\u653e"}
            style={{
              width: 48,
              color: "var(--text-tertiary)",
              fontSize: "var(--text-xs)",
              textAlign: "center",
            }}
          >
            {Math.round(view.scale * 100)}%
          </output>
          <button
            type="button"
            data-testid="report-graph-zoom-out"
            aria-label={"\u7f29\u5c0f"}
            title={"\u7f29\u5c0f"}
            disabled={nodes.length === 0}
            onClick={() => zoomAt(1 / 1.25)}
            style={controlStyle}
          >
            <ZoomOut size={16} />
          </button>
          <button
            type="button"
            data-testid="report-graph-zoom-in"
            aria-label={"\u653e\u5927"}
            title={"\u653e\u5927"}
            disabled={nodes.length === 0}
            onClick={() => zoomAt(1.25)}
            style={controlStyle}
          >
            <ZoomIn size={16} />
          </button>
          <button
            type="button"
            data-testid="report-graph-fit"
            aria-label={"\u9002\u5e94\u753b\u5e03"}
            title={"\u9002\u5e94\u753b\u5e03"}
            disabled={nodes.length === 0}
            onClick={fitGraph}
            style={controlStyle}
          >
            <Focus size={16} />
          </button>
          <button
            type="button"
            data-testid="report-graph-fullscreen"
            aria-label={isFullscreen ? "\u9000\u51fa\u5168\u5c4f" : "\u5168\u5c4f\u67e5\u770b"}
            title={isFullscreen ? "\u9000\u51fa\u5168\u5c4f (Esc)" : "\u5168\u5c4f\u67e5\u770b"}
            aria-pressed={isFullscreen}
            onClick={() => setIsFullscreen((current) => !current)}
            style={{ ...controlStyle, cursor: "pointer" }}
          >
            {isFullscreen ? <Minimize2 size={16} /> : <Maximize2 size={16} />}
          </button>
        </div>
      </div>

      <div style={{
        position: "absolute",
        left: "var(--space-3)",
        bottom: "var(--space-3)",
        display: "flex",
        flexWrap: "wrap",
        alignItems: "center",
        gap: "var(--space-3)",
        maxWidth: "calc(100% - var(--space-6))",
        padding: "6px 10px",
        borderRadius: "var(--radius-md)",
        background: "color-mix(in srgb, var(--bg-primary) 88%, transparent)",
        color: "var(--text-tertiary)",
        fontSize: "var(--text-xs)",
        pointerEvents: "none",
      }}>
        {LEGEND.map(({ type, label }) => (
          <span key={type} style={{ display: "flex", alignItems: "center", gap: "var(--space-1)" }}>
            <span style={{
              width: 8,
              height: 8,
              borderRadius: "var(--radius-full)",
              background: NODE_COLORS[type],
            }} />
            {label}
          </span>
        ))}
      </div>
    </div>
  );
}
