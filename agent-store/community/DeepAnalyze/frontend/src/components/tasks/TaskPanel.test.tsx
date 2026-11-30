import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { TaskPanel } from "./TaskPanel";

const mocks = vi.hoisted(() => ({
  getAgentTasks: vi.fn(),
  listKnowledgeBases: vi.fn(),
  resumeAgentTask: vi.fn(),
  cancelAgentTask: vi.fn(),
  agentTasks: [],
}));

vi.mock("../../api/client", () => ({ api: mocks }));
vi.mock("../../store/chat", () => ({
  useChatStore: (select: any) => select({
    currentSessionId: "session-q16",
    agentTasks: mocks.agentTasks,
    resumeAgentTask: mocks.resumeAgentTask,
    cancelAgentTask: mocks.cancelAgentTask,
  }),
}));
vi.mock("../../store/ui", () => ({
  useUIStore: (select: any) => select({ currentKbId: null, navigateToDoc: vi.fn() }),
}));
vi.mock("../../hooks/useDocProcessing", () => ({
  useDocProcessing: () => ({ processingDocs: new Map() }),
}));
vi.mock("./UsageSummary", () => ({ UsageSummary: () => null }));

describe("TaskPanel resumable tasks", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.listKnowledgeBases.mockResolvedValue([]);
    mocks.getAgentTasks.mockResolvedValue([{
      id: "task-q16",
      sessionId: "session-q16",
      agentType: "remote",
      input: "本案最值得继续追查的三条主线",
      status: "awaiting_answer",
      resumable: true,
    }]);
    mocks.resumeAgentTask.mockResolvedValue(undefined);
  });

  it("shows awaiting_answer tasks and resumes them from the all tab", async () => {
    render(<TaskPanel />);

    const input = await screen.findByText("本案最值得继续追查的三条主线");
    expect(screen.getByText("等待回答")).toBeInTheDocument();
    fireEvent.click(input.closest("button")!);

    fireEvent.change(await screen.findByPlaceholderText("输入恢复任务所需的回答"), {
      target: { value: "允许" },
    });
    fireEvent.click(screen.getByRole("button", { name: "恢复任务" }));

    await waitFor(() => expect(mocks.resumeAgentTask).toHaveBeenCalledWith("task-q16", "允许"));
  });

  it("refreshes a running task when the remote engine waits without a done event", async () => {
    mocks.getAgentTasks.mockResolvedValueOnce([{
      id: "task-q16",
      sessionId: "session-q16",
      agentType: "remote",
      input: "本案最值得继续追查的三条主线",
      status: "running",
      resumable: false,
    }]);

    render(<TaskPanel />);

    expect(await screen.findByText("运行中", { exact: true })).toBeInTheDocument();
    expect(await screen.findByText("等待回答", { exact: true }, { timeout: 5000 })).toBeInTheDocument();
    await waitFor(() => expect(mocks.getAgentTasks).toHaveBeenCalledTimes(2));
    await new Promise((resolve) => setTimeout(resolve, 3500));
    expect(mocks.getAgentTasks).toHaveBeenCalledTimes(2);
  }, 10000);
});
