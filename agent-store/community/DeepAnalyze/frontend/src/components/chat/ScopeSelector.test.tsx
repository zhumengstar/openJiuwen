// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { StrictMode, useMemo, useState } from "react";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { ScopeSelector } from "./ScopeSelector";
import type { AnalysisScope } from "../../types/index";

const kbList = [
  { id: "kb-a", name: "知识库 A", documents: [] },
  { id: "kb-b", name: "知识库 B", documents: [] },
  { id: "kb-c", name: "知识库 C", documents: [] },
];

const persistedScope: AnalysisScope = {
  knowledgeBases: kbList.map((kb) => ({ kbId: kb.id, mode: "all" as const })),
  webSearch: false,
};

describe("ScopeSelector hydration guard", () => {
  it("waits for a late fallback KB instead of persisting an intermediate empty scope", async () => {
    const onScopeChange = vi.fn();
    const emptyScope: AnalysisScope = { knowledgeBases: [], webSearch: true };
    const fallbackScope: AnalysisScope = {
      knowledgeBases: [{ kbId: "kb-b", mode: "all" }],
      webSearch: true,
    };
    const selector = (kbId: string) => (
      <StrictMode>
        <ScopeSelector
          kbList={kbList}
          currentKbId={kbId}
          initialScope={undefined}
          onScopeChange={onScopeChange}
          scopeHydrated={true}
        />
      </StrictMode>
    );

    const { rerender } = render(selector(""));
    expect(onScopeChange).not.toHaveBeenCalled();

    rerender(selector("kb-b"));

    await waitFor(() => expect(onScopeChange).toHaveBeenCalledWith(fallbackScope));
    expect(onScopeChange).not.toHaveBeenCalledWith(emptyScope);
    expect(onScopeChange.mock.calls.every(([scope]) => scope.knowledgeBases.length === 1)).toBe(true);
    expect(screen.getByText("1个知识库, 网络搜索")).toBeInTheDocument();
  });

  it("does not loop when the fallback KB is written back by a controlled parent", async () => {
    const onScopeChange = vi.fn();
    const fallbackScope: AnalysisScope = {
      knowledgeBases: [{ kbId: "kb-b", mode: "all" }],
      webSearch: true,
    };

    function ControlledScopeSelector() {
      const [serializedScope, setSerializedScope] = useState<string | undefined>(undefined);
      const scope = useMemo<AnalysisScope | undefined>(
        () => serializedScope ? JSON.parse(serializedScope) : undefined,
        [serializedScope],
      );
      return (
        <ScopeSelector
          kbList={kbList}
          currentKbId="kb-b"
          initialScope={scope}
          onScopeChange={(nextScope) => {
            onScopeChange(nextScope);
            setSerializedScope(JSON.stringify(nextScope));
          }}
          scopeHydrated={true}
        />
      );
    }

    render(<StrictMode><ControlledScopeSelector /></StrictMode>);

    await waitFor(() => expect(onScopeChange).toHaveBeenCalledWith(fallbackScope));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.getByText("1个知识库, 网络搜索")).toBeInTheDocument();
    expect(onScopeChange).toHaveBeenLastCalledWith(fallbackScope);
    expect(onScopeChange.mock.calls.length).toBeLessThan(10);
  });

  it("waits for session metadata instead of adopting the locally selected KB", () => {
    const onScopeChange = vi.fn();

    const { rerender } = render(
      <ScopeSelector
        kbList={kbList}
        currentKbId="kb-b"
        initialScope={undefined}
        onScopeChange={onScopeChange}
        scopeHydrated={false}
      />,
    );

    expect(screen.queryByText("1个知识库")).not.toBeInTheDocument();
    expect(onScopeChange).not.toHaveBeenCalled();

    rerender(
      <ScopeSelector
        kbList={kbList}
        currentKbId="kb-b"
        initialScope={persistedScope}
        onScopeChange={onScopeChange}
        scopeHydrated={true}
      />,
    );

    expect(onScopeChange).toHaveBeenCalledWith(persistedScope);
    expect(screen.getByText("3个知识库")).toBeInTheDocument();
  });
});

describe("ScopeSelector document count", () => {
  const kbWithDocs = [{
    id: "kb-a",
    name: "知识库 A",
    documents: [{ id: "doc-1", filename: "a.pdf", status: "ready" }],
  }];

  it("counts only selected documents that still exist in the knowledge base", () => {
    const scope: AnalysisScope = {
      knowledgeBases: [{ kbId: "kb-a", mode: "selected", documentIds: ["doc-1", "doc-deleted"] }],
      webSearch: false,
    };
    const onScopeChange = vi.fn();

    render(<ScopeSelector kbList={kbWithDocs} initialScope={scope} onScopeChange={onScopeChange} />);

    expect(screen.getByText("1个知识库, 1个文档")).toBeInTheDocument();
    expect(onScopeChange).toHaveBeenLastCalledWith(scope);
  });

  it("asks the parent to reload the knowledge base list when the dropdown opens", () => {
    const onOpen = vi.fn();
    render(
      <ScopeSelector
        kbList={kbWithDocs}
        initialScope={{ knowledgeBases: [{ kbId: "kb-a", mode: "all" }], webSearch: false }}
        onOpen={onOpen}
      />,
    );

    fireEvent.click(screen.getByText("1个知识库, 1个文档"));
    expect(onOpen).toHaveBeenCalledTimes(1);
  });
});

describe("ScopeSelector explicit empty scope", () => {
  it("does not adopt currentKbId when the session has an explicitly empty scope", () => {
    render(
      <ScopeSelector
        kbList={kbList}
        currentKbId="kb-b"
        initialScope={{ knowledgeBases: [], webSearch: false }}
        scopeHydrated={true}
        onScopeChange={vi.fn()}
      />,
    );

    expect(screen.getByText("未选择范围")).toBeInTheDocument();
  });

  it("still adopts currentKbId as fallback when the session has no persisted scope", () => {
    render(
      <ScopeSelector
        kbList={kbList}
        currentKbId="kb-b"
        initialScope={undefined}
        scopeHydrated={true}
        onScopeChange={vi.fn()}
      />,
    );

    expect(screen.getByText("1个知识库, 网络搜索")).toBeInTheDocument();
  });
});
