// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 - see LICENSE for details.

import { act, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ReportGraph } from "./ReportGraph";

const NODES = [
  { id: "doc-1", label: "Document", type: "document" },
  { id: "entity-1", label: "Entity", type: "entity" },
  { id: "concept-1", label: "Concept", type: "concept" },
];

const EDGES = [
  { source: "doc-1", target: "entity-1", type: "entity_ref", label: "mentions" },
  { source: "entity-1", target: "concept-1", type: "concept_ref" },
];

describe("ReportGraph", () => {
  let resizeObserver: ResizeObserverCallback;
  let dimensions: { width: number; height: number };

  beforeEach(() => {
    dimensions = { width: 640, height: 480 };
    vi.stubGlobal("ResizeObserver", class {
      constructor(callback: ResizeObserverCallback) {
        resizeObserver = callback;
      }

      observe() {}
      disconnect() {}
      unobserve() {}
    });
    vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockImplementation(() => dimensions.width);
    vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(() => dimensions.height);
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue({
      setTransform: vi.fn(),
      clearRect: vi.fn(),
      fillRect: vi.fn(),
      save: vi.fn(),
      restore: vi.fn(),
      translate: vi.fn(),
      scale: vi.fn(),
      beginPath: vi.fn(),
      moveTo: vi.fn(),
      lineTo: vi.fn(),
      stroke: vi.fn(),
      arc: vi.fn(),
      fill: vi.fn(),
      fillText: vi.fn(),
    } as unknown as CanvasRenderingContext2D);
    vi.spyOn(window, "requestAnimationFrame").mockReturnValue(1);
    vi.spyOn(window, "cancelAnimationFrame").mockImplementation(() => {});
    Object.defineProperty(window, "devicePixelRatio", { configurable: true, value: 2 });
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  function renderGraph() {
    return render(<ReportGraph nodes={NODES} edges={EDGES} isDark={false} />);
  }

  function zoom(): number {
    return Number(screen.getByTestId("report-graph").getAttribute("data-zoom"));
  }

  it("zooms with buttons and the wheel, then fits the graph back into the canvas", () => {
    renderGraph();
    fireEvent.click(screen.getByRole("button", { name: "\u9002\u5e94\u753b\u5e03" }));
    const initialZoom = zoom();

    fireEvent.click(screen.getByRole("button", { name: "\u653e\u5927" }));
    expect(zoom()).toBeGreaterThan(initialZoom);

    fireEvent.click(screen.getByRole("button", { name: "\u7f29\u5c0f" }));
    expect(zoom()).toBeCloseTo(initialZoom);

    fireEvent.wheel(screen.getByTestId("report-graph-canvas"), {
      deltaY: -120,
      clientX: 320,
      clientY: 240,
    });
    expect(zoom()).toBeGreaterThan(initialZoom);

    fireEvent.click(screen.getByRole("button", { name: "\u9002\u5e94\u753b\u5e03" }));
    expect(zoom()).toBeCloseTo(initialZoom);
    expect(screen.getByTestId("report-graph-stats")).toHaveTextContent("3 \u8282\u70b9 2 \u8fb9");
  });

  it("pans the canvas with pointer dragging", () => {
    renderGraph();
    const graph = screen.getByTestId("report-graph");
    const canvas = screen.getByTestId("report-graph-canvas");
    const initialX = Number(graph.getAttribute("data-pan-x"));
    const initialY = Number(graph.getAttribute("data-pan-y"));

    fireEvent.pointerDown(canvas, { button: 0, pointerId: 1, clientX: 100, clientY: 120 });
    fireEvent.pointerMove(canvas, { pointerId: 1, clientX: 145, clientY: 150 });
    fireEvent.pointerUp(canvas, { pointerId: 1, clientX: 145, clientY: 150 });

    expect(Number(graph.getAttribute("data-pan-x"))).toBeCloseTo(initialX + 45);
    expect(Number(graph.getAttribute("data-pan-y"))).toBeCloseTo(initialY + 30);
  });

  it("supports fullscreen and Escape without leaving body scrolling locked", () => {
    renderGraph();
    fireEvent.click(screen.getByRole("button", { name: "\u5168\u5c4f\u67e5\u770b" }));

    expect(screen.getByTestId("report-graph")).toHaveAttribute("data-fullscreen", "true");
    expect(document.body.style.overflow).toBe("hidden");

    fireEvent.keyDown(window, { key: "Escape" });
    expect(screen.getByTestId("report-graph")).toHaveAttribute("data-fullscreen", "false");
    expect(document.body.style.overflow).not.toBe("hidden");
  });

  it("resizes the backing canvas for the container and device pixel ratio", () => {
    renderGraph();
    const canvas = screen.getByTestId("report-graph-canvas") as HTMLCanvasElement;
    expect(canvas.width).toBe(1280);
    expect(canvas.height).toBe(960);

    dimensions = { width: 800, height: 500 };
    act(() => {
      resizeObserver([], {} as ResizeObserver);
    });

    expect(canvas.width).toBe(1600);
    expect(canvas.height).toBe(1000);
    expect(canvas.style.width).toBe("800px");
    expect(canvas.style.height).toBe("500px");
  });
});
