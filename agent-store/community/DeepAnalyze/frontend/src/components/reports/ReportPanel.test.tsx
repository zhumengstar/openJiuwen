// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ReportPanel } from "./ReportPanel";
import { api } from "../../api/client";
import { useUIStore } from "../../store/ui";

vi.mock("../../api/client", () => ({
  api: {
    listKnowledgeBases: vi.fn(),
    getPushedByKb: vi.fn(),
    getTimeline: vi.fn(),
    getGraph: vi.fn(),
  },
}));

const KBS = [
  { id: "kb-1", name: "动力电池产业研究库" },
  { id: "kb-2", name: "测试" },
];

describe("ReportPanel", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.stubGlobal("ResizeObserver", class {
      private readonly callback: ResizeObserverCallback;

      constructor(callback: ResizeObserverCallback) {
        this.callback = callback;
      }

      observe() {
        this.callback([], this as unknown as ResizeObserver);
      }

      disconnect() {}
      unobserve() {}
    });
    vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(640);
    vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockReturnValue(480);
    vi.mocked(api.listKnowledgeBases).mockResolvedValue(KBS as never);
    vi.mocked(api.getPushedByKb).mockResolvedValue({ groups: [] } as never);
    vi.mocked(api.getTimeline).mockResolvedValue({ events: [] } as never);
    vi.mocked(api.getGraph).mockResolvedValue({ nodes: [], edges: [], stats: { nodeCount: 0, edgeCount: 0 } } as never);
    useUIStore.setState({ currentKbId: "kb-2" });
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it("names the filtered knowledge base in the header and the empty state", async () => {
    render(<ReportPanel />);

    expect(await screen.findByTestId("report-current-kb")).toHaveTextContent("当前知识库：测试");
    expect(await screen.findByText("知识库「测试」下暂无推送内容")).toBeInTheDocument();
    expect(api.getPushedByKb).toHaveBeenCalledWith("kb-2");
  });

  it("keeps the generic empty state when no knowledge base is selected", async () => {
    useUIStore.setState({ currentKbId: "" });

    render(<ReportPanel />);

    expect(await screen.findByText("暂无推送内容")).toBeInTheDocument();
    expect(screen.queryByTestId("report-current-kb")).not.toBeInTheDocument();
    expect(api.listKnowledgeBases).not.toHaveBeenCalled();
  });

  it("stops the relationship graph animation after the simulation settles", async () => {
    vi.mocked(api.getGraph).mockResolvedValue({
      nodes: [
        { id: "node-1", label: "Node 1", type: "document" },
        { id: "node-2", label: "Node 2", type: "entity" },
      ],
      edges: [{ source: "node-1", target: "node-2", type: "entity_ref" }],
      stats: { nodeCount: 2, edgeCount: 1 },
    } as never);

    const canvasContext = {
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
    } as unknown as CanvasRenderingContext2D;
    const getContextSpy = vi.spyOn(HTMLCanvasElement.prototype, "getContext")
      .mockReturnValue(canvasContext);

    let frameCallback: FrameRequestCallback | null = null;
    let nextFrameId = 0;
    const requestFrameSpy = vi.spyOn(window, "requestAnimationFrame")
      .mockImplementation((callback) => {
        nextFrameId += 1;
        frameCallback = callback;
        return nextFrameId;
      });
    const cancelFrameSpy = vi.spyOn(window, "cancelAnimationFrame")
      .mockImplementation(() => {});

    try {
      render(<ReportPanel />);
      fireEvent.click(await screen.findByRole("button", { name: "关系图" }));
      await screen.findByText(/2 节点 1 边/);

      expect(frameCallback).not.toBeNull();
      let frameCount = 0;
      await act(async () => {
        while (frameCallback && frameCount < 500) {
          const callback = frameCallback;
          frameCallback = null;
          callback(frameCount + 1);
          frameCount += 1;
        }
      });

      expect(frameCount).toBeGreaterThan(1);
      expect(frameCount).toBeLessThan(500);
      expect(frameCallback).toBeNull();
    } finally {
      cancelFrameSpy.mockRestore();
      requestFrameSpy.mockRestore();
      getContextSpy.mockRestore();
    }
  });

  it("falls back to the generic empty state when the name cannot be loaded", async () => {
    vi.mocked(api.listKnowledgeBases).mockRejectedValue(new Error("offline"));

    render(<ReportPanel />);

    expect(await screen.findByText("暂无推送内容")).toBeInTheDocument();
    expect(screen.queryByTestId("report-current-kb")).not.toBeInTheDocument();
  });

  it("shows the new knowledge base after switching", async () => {
    render(<ReportPanel />);
    expect(await screen.findByTestId("report-current-kb")).toHaveTextContent("当前知识库：测试");

    act(() => {
      useUIStore.setState({ currentKbId: "kb-1" });
    });

    await waitFor(() => {
      expect(screen.getByTestId("report-current-kb")).toHaveTextContent("当前知识库：动力电池产业研究库");
    });
    expect(api.getPushedByKb).toHaveBeenLastCalledWith("kb-1");
  });

  it("does not let a stale response overwrite the current knowledge base", async () => {
    const pending = new Map<string, (groups: unknown[]) => void>();
    vi.mocked(api.getPushedByKb).mockImplementation(((kbId?: string) =>
      new Promise((resolve) => {
        pending.set(kbId ?? "", (groups) => resolve({ groups }));
      })) as never);
    useUIStore.setState({ currentKbId: "" });

    render(<ReportPanel />);
    // App 启动后把当前库纠正为第一个库：先发的「全部」请求还没返回
    act(() => {
      useUIStore.setState({ currentKbId: "kb-2" });
    });
    await waitFor(() => expect(pending.has("kb-2")).toBe(true));

    await act(async () => {
      pending.get("kb-2")!([]);
    });
    await act(async () => {
      pending.get("")!([{
        kbId: "kb-1",
        kbName: "动力电池产业研究库",
        items: [{
          sessionId: "s1",
          sessionTitle: "旧会话",
          messageId: "m1",
          pushedContent: { type: "markdown", title: "不属于当前库的推送" },
          createdAt: "2026-10-30T00:00:00.000Z",
        }],
      }]);
    });

    expect(await screen.findByText("知识库「测试」下暂无推送内容")).toBeInTheDocument();
    expect(screen.queryByText("不属于当前库的推送")).not.toBeInTheDocument();
  });

  it("keeps the sub-tab buttons from shrinking next to a long knowledge base name", async () => {
    vi.mocked(api.listKnowledgeBases).mockResolvedValue([{ id: "kb-2", name: "长".repeat(200) }] as never);

    render(<ReportPanel />);

    const label = await screen.findByTestId("report-current-kb");
    const tabs = screen.getByRole("button", { name: /推送内容/ }).parentElement!;
    expect(tabs).toHaveStyle({ flexShrink: "0" });
    expect(label).toHaveStyle({ minWidth: "0", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" });
  });
});
