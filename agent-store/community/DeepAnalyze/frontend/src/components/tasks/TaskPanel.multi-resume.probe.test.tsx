import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { TaskPanel } from "./TaskPanel";

const mocks = vi.hoisted(() => ({
  getAgentTasks: vi.fn(),
  listKnowledgeBases: vi.fn(),
  resumeAgentTask: vi.fn(),
  cancelAgentTask: vi.fn(),
  agentTasks: [],
  pendingQuestions: [
    { taskId: "task-d09", question: "允许读取卷宗？", options: ["允许"], toolCallId: "call-1" },
    { taskId: "task-d09", question: "允许写入报告？", options: ["允许"], toolCallId: "call-2" },
  ],
}));

vi.mock("../../api/client", () => ({ api: mocks }));
vi.mock("../../store/chat", () => ({
  useChatStore: (select: any) => select({
    currentSessionId: "session-d09",
    agentTasks: mocks.agentTasks,
    pendingQuestions: mocks.pendingQuestions,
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

describe("D09 TaskPanel multi-permission boundary probe", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.pendingQuestions = [
      { taskId: "task-d09", question: "允许读取卷宗？", options: ["允许"], toolCallId: "call-1" },
      { taskId: "task-d09", question: "允许写入报告？", options: ["允许"], toolCallId: "call-2" },
    ];
    mocks.listKnowledgeBases.mockResolvedValue([]);
    mocks.getAgentTasks.mockResolvedValue([{
      id: "task-d09",
      sessionId: "session-d09",
      agentType: "remote",
      input: "synthetic task with two pending permissions",
      status: "awaiting_answer",
      resumable: true,
    }]);
    mocks.resumeAgentTask.mockResolvedValue(undefined);
  });

  it("requires a target and resumes the selected permission without sending a generic request", async () => {
    render(<TaskPanel />);

    const task = await screen.findByText("synthetic task with two pending permissions");
    fireEvent.click(task.closest("button")!);
    fireEvent.change(await screen.findByPlaceholderText("输入恢复任务所需的回答"), {
      target: { value: "允许" },
    });
    const resumeButton = screen.getByRole("button", { name: "恢复任务" });
    expect(resumeButton).toBeDisabled();
    fireEvent.click(resumeButton);
    expect(mocks.resumeAgentTask).not.toHaveBeenCalled();

    fireEvent.change(screen.getByRole("combobox", { name: "选择待回答事项" }), {
      target: { value: "call-2" },
    });
    expect(resumeButton).toBeEnabled();
    fireEvent.click(resumeButton);

    await waitFor(() => expect(mocks.resumeAgentTask).toHaveBeenCalledWith("task-d09", "允许", "call-2"));
    expect(mocks.resumeAgentTask).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("automatically binds the only pending permission", async () => {
    mocks.pendingQuestions = [mocks.pendingQuestions[0]];
    render(<TaskPanel />);

    const task = await screen.findByText("synthetic task with two pending permissions");
    fireEvent.click(task.closest("button")!);
    fireEvent.change(await screen.findByPlaceholderText("输入恢复任务所需的回答"), {
      target: { value: "允许" },
    });
    fireEvent.click(screen.getByRole("button", { name: "恢复任务" }));

    await waitFor(() => expect(mocks.resumeAgentTask).toHaveBeenCalledWith("task-d09", "允许", "call-1"));
  });
});
