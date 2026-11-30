// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { createMemoryRouter, MemoryRouter, Route, RouterProvider, Routes } from "react-router-dom";
import { describe, expect, it, vi } from "vitest";
import { useChatStore } from "../store/chat";
import { useWorkflowStore } from "../store/workflow";
import { ChatWindow } from "./ChatWindow";
import { CHAT_SCROLL_STATE_EVENT } from "./chat/chat-navigation";

const apiMock = vi.hoisted(() => ({
  listKnowledgeBases: vi.fn(),
  listAgentSkills: vi.fn(),
  updateSessionScope: vi.fn(),
}));

const uiStoreMock = vi.hoisted(() => ({
  useUIStore: (selector: (state: { currentKbId: string | null }) => string | null) =>
    selector({ currentKbId: null }),
}));

vi.mock("../api/client.js", () => ({
  api: apiMock,
}));

vi.mock("../store/ui.js", () => uiStoreMock);

describe("ChatWindow stale session guard", () => {
  it("shows terminal failure details and allows dismissing them", () => {
    apiMock.listKnowledgeBases.mockResolvedValue([]);
    apiMock.listAgentSkills.mockResolvedValue([]);
    const message = "内容生成被模型安全审核拦截，任务未完成。请调整敏感表述，或联系模型服务管理员核实。";
    useChatStore.setState({
      currentSessionId: "failed-session",
      invalidSessionIds: [],
      sessions: [{
        id: "failed-session",
        title: "失败会话",
        kbScope: null,
        createdAt: "2026-11-13T00:00:00.000Z",
        updatedAt: "2026-11-13T00:00:00.000Z",
      }],
      isSessionLoading: false,
      error: message,
    });

    render(
      <MemoryRouter initialEntries={["/sessions/failed-session"]}>
        <Routes>
          <Route path="/sessions/:sessionId" element={<ChatWindow />} />
        </Routes>
      </MemoryRouter>,
    );

    expect(screen.getByRole("alert")).toHaveTextContent(message);
    fireEvent.click(screen.getByRole("button", { name: "关闭错误提示" }));
    expect(useChatStore.getState().error).toBeNull();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("returns to the new chat route without reselecting an invalid session", () => {
    apiMock.listKnowledgeBases.mockResolvedValue([]);
    apiMock.listAgentSkills.mockResolvedValue([]);
    const selectSession = vi.fn();
    useChatStore.setState({
      currentSessionId: null,
      invalidSessionIds: ["stale-session"],
      sessions: [],
      selectSession,
    });
    window.location.hash = "#/sessions/stale-session";

    render(
      <MemoryRouter initialEntries={["/sessions/stale-session"]}>
        <Routes>
          <Route path="/sessions/:sessionId" element={<ChatWindow />} />
        </Routes>
      </MemoryRouter>,
    );

    expect(window.location.hash).toBe("#/chat");
    expect(selectSession).not.toHaveBeenCalled();
  });

  it("shows the new chat title instead of loading after creating an untitled session", () => {
    apiMock.listKnowledgeBases.mockResolvedValue([]);
    apiMock.listAgentSkills.mockResolvedValue([]);
    useChatStore.setState({
      currentSessionId: "new-session",
      invalidSessionIds: [],
      sessions: [{
        id: "new-session",
        title: null,
        kbScope: null,
        createdAt: "2026-10-20T00:00:00.000Z",
        updatedAt: "2026-10-20T00:00:00.000Z",
      }],
      isSessionLoading: false,
    });

    render(
      <MemoryRouter initialEntries={["/sessions/new-session"]}>
        <Routes>
          <Route path="/sessions/:sessionId" element={<ChatWindow />} />
        </Routes>
      </MemoryRouter>,
    );

    expect(screen.getByText("新对话")).toBeInTheDocument();
    expect(screen.queryByText("加载中…")).not.toBeInTheDocument();
  });
});

describe("ChatWindow session scope persistence", () => {
  const scopedSession = {
    id: "s1",
    title: "范围会话",
    kbScope: JSON.stringify({ knowledgeBases: [{ kbId: "kb-a", mode: "all" }], webSearch: false }),
    createdAt: "2026-11-06T00:00:00.000Z",
    updatedAt: "2026-11-06T00:00:00.000Z",
  };

  function renderChatWindow() {
    return render(
      <MemoryRouter initialEntries={["/sessions/s1"]}>
        <Routes>
          <Route path="/sessions/:sessionId" element={<ChatWindow />} />
        </Routes>
      </MemoryRouter>,
    );
  }

  it("persists cancel-to-empty scope to the store and backend, and restores it after remount", async () => {
    apiMock.listKnowledgeBases.mockResolvedValue([
      { id: "kb-a", name: "知识库 A", documents: [] },
    ]);
    apiMock.listAgentSkills.mockResolvedValue([]);
    apiMock.updateSessionScope.mockResolvedValue(undefined);
    useChatStore.setState({
      currentSessionId: "s1",
      invalidSessionIds: [],
      sessions: [{ ...scopedSession }],
      isSessionLoading: false,
    });

    const { unmount } = renderChatWindow();
    expect(screen.getByText("1个知识库")).toBeInTheDocument();

    fireEvent.click(screen.getByText("1个知识库"));
    // 等知识库行渲染出来，避免把下拉框里唯一的"网络搜索" checkbox 当成知识库勾选框。
    await screen.findByText("知识库 A");
    fireEvent.click(screen.getAllByRole("checkbox")[0]);

    await waitFor(() => {
      expect(useChatStore.getState().sessions[0]?.kbScope).toBe(
        JSON.stringify({ knowledgeBases: [], webSearch: false }),
      );
    });
    await waitFor(() => {
      expect(apiMock.updateSessionScope).toHaveBeenCalledWith(
        "s1",
        { knowledgeBases: [], webSearch: false },
      );
    });

    // 切页（卸载）再回来：ScopeSelector 从 store 的 kbScope 重建，应保持空范围。
    unmount();
    renderChatWindow();
    expect(screen.queryByText("1个知识库")).not.toBeInTheDocument();
    expect(screen.getByText("未选择范围")).toBeInTheDocument();
  });
});

describe("ChatWindow historical session switching", () => {
  it("does not feed the previous session scope back during repeated switches", async () => {
    const scopeA = JSON.stringify({
      knowledgeBases: [{ kbId: "kb-a", mode: "all" }],
      webSearch: false,
    });
    const scopeB = JSON.stringify({
      knowledgeBases: [
        { kbId: "kb-a", mode: "all" },
        { kbId: "kb-b", mode: "all" },
      ],
      webSearch: true,
    });
    const sessions = [
      {
        id: "session-a",
        title: "会话 A",
        kbScope: scopeA,
        createdAt: "2026-11-06T00:00:00.000Z",
        updatedAt: "2026-11-06T00:00:00.000Z",
      },
      {
        id: "session-b",
        title: "会话 B",
        kbScope: scopeB,
        createdAt: "2026-11-06T00:00:00.000Z",
        updatedAt: "2026-11-06T00:00:00.000Z",
      },
    ];
    apiMock.listKnowledgeBases.mockResolvedValue([]);
    apiMock.listAgentSkills.mockResolvedValue([]);
    apiMock.updateSessionScope.mockResolvedValue(undefined);
    useChatStore.setState({
      currentSessionId: "session-a",
      invalidSessionIds: [],
      sessions,
      isSessionLoading: false,
      messages: [],
      pendingQuestions: [],
    });

    const router = createMemoryRouter(
      [{ path: "/sessions/:sessionId", element: <ChatWindow /> }],
      { initialEntries: ["/sessions/session-a"] },
    );
    render(<RouterProvider router={router} />);

    for (const sessionId of ["session-b", "session-a", "session-b", "session-a"]) {
      await act(async () => {
        // Sidebar selectSession updates the store synchronously before changing
        // the URL. Mirror that ordering to exercise the real transition boundary.
        useChatStore.setState({ currentSessionId: sessionId });
        await router.navigate(`/sessions/${sessionId}`);
      });

      expect(screen.getByText(sessionId === "session-a" ? "会话 A" : "会话 B")).toBeInTheDocument();
      expect(useChatStore.getState().sessions.find((session) => session.id === "session-b")?.kbScope).toBe(scopeB);
      expect(useChatStore.getState().sessions.find((session) => session.id === "session-a")?.kbScope).toBe(scopeA);
    }
  });
});

describe("ChatWindow history navigation", () => {
  it("shows the jump action in an active session while reading history", async () => {
    apiMock.listKnowledgeBases.mockResolvedValue([]);
    apiMock.listAgentSkills.mockResolvedValue([]);
    useChatStore.setState({
      currentSessionId: "history-session",
      invalidSessionIds: [],
      sessions: [{
        id: "history-session",
        title: "历史会话",
        kbScope: null,
        createdAt: "2026-11-10T00:00:00.000Z",
        updatedAt: "2026-11-10T00:00:00.000Z",
      }],
      isSessionLoading: false,
      messages: [],
      pendingQuestions: [],
      error: null,
    });
    useWorkflowStore.setState({ activeWorkflows: new Map() });

    render(
      <MemoryRouter initialEntries={["/sessions/history-session"]}>
        <Routes>
          <Route path="/sessions/:sessionId" element={<ChatWindow />} />
        </Routes>
      </MemoryRouter>,
    );

    fireEvent(window, new CustomEvent(CHAT_SCROLL_STATE_EVENT, { detail: { nearBottom: false } }));

    expect(await screen.findByRole("button", { name: "跳转至最新（Ctrl+End）" })).toBeInTheDocument();
  });
});

describe("ChatWindow workflow expand/collapse controls", () => {
  it("hides the whole list on collapse, restores it on expand, and removes completed workflows immediately", () => {
    apiMock.listKnowledgeBases.mockResolvedValue([]);
    apiMock.listAgentSkills.mockResolvedValue([]);
    useChatStore.setState({
      currentSessionId: "workflow-session",
      invalidSessionIds: [],
      sessions: [{
        id: "workflow-session",
        title: "工作流会话",
        kbScope: null,
        createdAt: "2026-11-12T00:00:00.000Z",
        updatedAt: "2026-11-12T00:00:00.000Z",
      }],
      isSessionLoading: false,
      messages: [],
      pendingQuestions: [],
    });
    useWorkflowStore.setState({
      activeWorkflows: new Map(),
      globalPanelMode: null,
      panelModeRevision: 0,
      userOverride: new Map(),
    });

    for (let index = 1; index <= 5; index += 1) {
      const workflowId = `wf-${index}`;
      const agentId = `agent-${index}`;
      useWorkflowStore.getState().handleWorkflowStart({
        workflowId,
        sessionId: "workflow-session",
        teamName: `工作流 ${index}`,
        mode: "parallel",
        agentCount: 1,
      });
      useWorkflowStore.getState().handleAgentStart({
        workflowId,
        agentId,
        role: `分析员 ${index}`,
        task: "测试任务",
      });
      useWorkflowStore.getState().handleAgentComplete({
        workflowId,
        agentId,
        duration: 10,
      });
    }
    useWorkflowStore.setState({ userOverride: new Map([["wf-1", "expanded"]]) });

    render(
      <MemoryRouter initialEntries={["/sessions/workflow-session"]}>
        <Routes>
          <Route path="/sessions/:sessionId" element={<ChatWindow />} />
        </Routes>
      </MemoryRouter>,
    );

    const panel = (workflowId: string) =>
      document.querySelector(`[data-workflow-id="${workflowId}"]`);

    expect(panel("wf-1")).toHaveAttribute("data-panel-mode", "expanded");
    expect(panel("wf-2")).toHaveAttribute("data-panel-mode", "compact");

    fireEvent.click(screen.getByText("工作流 1"));
    expect(panel("wf-1")).toHaveAttribute("data-panel-mode", "detail");

    fireEvent.click(screen.getByTestId("subagent-collapse-all"));
    expect(screen.getByTestId("subagent-stack-header")).toBeInTheDocument();
    expect(document.querySelectorAll("[data-workflow-id]")).toHaveLength(0);
    expect(useWorkflowStore.getState().userOverride.size).toBe(0);
    expect(screen.getByTestId("subagent-collapse-all")).toHaveTextContent("展开全部");

    fireEvent.click(screen.getByTestId("subagent-collapse-all"));
    for (let index = 1; index <= 5; index += 1) {
      expect(panel(`wf-${index}`)).toHaveAttribute("data-panel-mode", "expanded");
    }
    expect(screen.getByTestId("subagent-collapse-all")).toHaveTextContent("收起全部");

    act(() => {
      useWorkflowStore.getState().handleWorkflowComplete({
        workflowId: "wf-1",
        status: "completed",
        duration: 10,
      });
    });
    expect(panel("wf-1")).not.toBeInTheDocument();
    expect(screen.getByTestId("subagent-stack-header")).toHaveTextContent("4 个工作流");

    act(() => {
      for (let index = 2; index <= 5; index += 1) {
        useWorkflowStore.getState().handleWorkflowComplete({
          workflowId: `wf-${index}`,
          status: "completed",
          duration: 10,
        });
      }
    });
    expect(screen.queryByTestId("subagent-stack")).not.toBeInTheDocument();
    expect(useWorkflowStore.getState().activeWorkflows.size).toBe(0);
  });
});
