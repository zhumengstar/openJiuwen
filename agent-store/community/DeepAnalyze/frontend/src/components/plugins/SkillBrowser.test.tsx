import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { SkillBrowser } from "./SkillBrowser";

const mocks = vi.hoisted(() => ({
  listAgentSkills: vi.fn(), runAgentSkill: vi.fn(), answerAskUser: vi.fn(),
  cancelAgentTask: vi.fn(), reconnectAgentStream: vi.fn(), getAgentTask: vi.fn(),
  success: vi.fn(), warning: vi.fn(), error: vi.fn(),
  publishSkillToMarket: vi.fn(),
  hub: { isWorkerMode: false },
}));
vi.mock("../../api/client", () => ({ api: mocks }));
vi.mock("../../store/chat", () => ({ useChatStore: (select: any) => select({ currentSessionId: "synthetic-session" }) }));
vi.mock("../../store/hub", () => ({ useHubStore: (select: any) => select(mocks.hub) }));
vi.mock("../../hooks/useToast", () => ({ useToast: () => mocks }));
vi.mock("../../hooks/useConfirm", () => ({ useConfirm: () => vi.fn().mockResolvedValue(true) }));

async function startWaitingSkill() {
  render(<SkillBrowser />);
  await screen.findByText("Synthetic skill");
  fireEvent.click(screen.getByRole("button", { name: "执行" }));
  fireEvent.change(await screen.findByPlaceholderText("请描述要让技能执行的具体任务..."), { target: { value: "Synthetic task" } });
  const execute = screen.getAllByRole("button", { name: "执行" });
  fireEvent.click(execute[execute.length - 1]);
  await screen.findByText("First question?");
}

function submitFirstAnswer() {
  fireEvent.click(screen.getByRole("button", { name: "A" }));
  fireEvent.click(screen.getByRole("button", { name: "提交回答" }));
}

describe("SkillBrowser marketplace sharing", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.hub.isWorkerMode = false;
    mocks.listAgentSkills.mockResolvedValue([{ id: "skill-1", name: "Synthetic skill", description: "Synthetic fixture", tools: [], isActive: true }]);
  });

  it("explains Hub configuration instead of silently hiding the sharing action", async () => {
    render(<SkillBrowser />);
    await screen.findByText("Synthetic skill");

    fireEvent.click(screen.getByRole("button", { name: "分享" }));

    expect(mocks.warning).toHaveBeenCalledWith(expect.stringContaining("DA_SERVER_URL"));
    expect(mocks.publishSkillToMarket).not.toHaveBeenCalled();
  });

  it("submits the skill when Hub is connected", async () => {
    mocks.hub.isWorkerMode = true;
    mocks.publishSkillToMarket.mockResolvedValue({ submissionId: "submission-1", status: "pending" });
    render(<SkillBrowser />);
    await screen.findByText("Synthetic skill");

    fireEvent.click(screen.getByRole("button", { name: "分享" }));

    await waitFor(() => expect(mocks.publishSkillToMarket).toHaveBeenCalledWith("skill-1"));
  });
});

describe("SkillBrowser execution errors", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.hub.isWorkerMode = false;
    mocks.listAgentSkills.mockResolvedValue([{ id: "skill-1", name: "Synthetic skill", description: "Synthetic fixture", tools: [], isActive: true }]);
  });

  it("guides the user to model configuration when Java reports a model failure", async () => {
    mocks.runAgentSkill.mockResolvedValue({
      taskId: null, status: "failed", code: "ENGINE_MODEL_ERROR",
      error: "connection keys missing: [model]",
    });
    render(<SkillBrowser />);
    await screen.findByText("Synthetic skill");
    fireEvent.click(screen.getByRole("button", { name: "执行" }));
    fireEvent.change(await screen.findByPlaceholderText("请描述要让技能执行的具体任务..."), { target: { value: "test" } });
    fireEvent.click(screen.getAllByRole("button", { name: "执行" }).at(-1)!);

    await waitFor(() => expect(mocks.error).toHaveBeenCalledWith(expect.stringContaining("模型接入地址、API Key 和模型名")));
  });
});

describe("SkillBrowser remote task lifecycle", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.hub.isWorkerMode = false;
    mocks.listAgentSkills.mockResolvedValue([{ id: "skill-1", name: "Synthetic skill", description: "Synthetic fixture", tools: [], isActive: true }]);
    mocks.runAgentSkill.mockResolvedValue({ taskId: "skill-task", status: "awaiting_answer", skillName: "Synthetic skill", question: "First question?", options: ["A", "B"], toolCallId: "call-1" });
    mocks.answerAskUser.mockResolvedValue({ status: "answered" });
    mocks.cancelAgentTask.mockResolvedValue({ status: "cancelled" });
    mocks.getAgentTask.mockResolvedValue({ status: "completed", output: "Synthetic final result" });
  });

  it("cancels the remote task before dismissing its pending question", async () => {
    await startWaitingSkill();
    fireEvent.click(screen.getByRole("button", { name: "取消任务" }));
    await waitFor(() => expect(screen.queryByText("First question?")).not.toBeInTheDocument());
    expect(mocks.cancelAgentTask).toHaveBeenCalledWith("skill-task");
  });

  it("preserves the question and allows retry when remote cancellation fails", async () => {
    mocks.cancelAgentTask.mockRejectedValueOnce(new Error("synthetic unavailable"));
    await startWaitingSkill();
    fireEvent.click(screen.getByRole("button", { name: "取消任务" }));
    await waitFor(() => expect(mocks.error).toHaveBeenCalledWith(expect.stringContaining("synthetic unavailable")));
    expect(screen.getByText("First question?")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "取消任务" }));
    await waitFor(() => expect(screen.queryByText("First question?")).not.toBeInTheDocument());
    expect(mocks.cancelAgentTask).toHaveBeenCalledTimes(2);
  });

  it("replays the next structured question and answers its own tool call", async () => {
    mocks.reconnectAgentStream.mockImplementationOnce((_task, callbacks) => ({
      abort: vi.fn(), promise: Promise.resolve().then(() => {
        callbacks.onAskUser({ taskId: "skill-task", question: "First question?", options: ["A"], toolCallId: "call-1" });
        callbacks.onAskUserAnswered({ taskId: "skill-task", toolCallId: "call-1", answer: "A" });
        callbacks.onAskUser({ taskId: "skill-task", question: "Follow-up", options: [], toolCallId: "call-2", questions: [
          { question: "Second choice?", options: ["C", "D"] },
          { question: "Third choice?", options: ["E", "F"] },
        ] });
        callbacks.onDone({ taskId: "skill-task", status: "awaiting_answer" });
      }),
    })).mockImplementationOnce((_task, callbacks) => ({
      abort: vi.fn(), promise: Promise.resolve().then(() => callbacks.onDone({ taskId: "skill-task", status: "completed" })),
    }));
    await startWaitingSkill();
    submitFirstAnswer();
    await screen.findByText("Second choice?");
    expect(mocks.answerAskUser).toHaveBeenNthCalledWith(1, "skill-task", "A", "call-1");
    fireEvent.click(screen.getByRole("button", { name: "C" }));
    expect(screen.getByRole("button", { name: "提交回答" })).toBeDisabled();
    fireEvent.click(screen.getByRole("button", { name: "E" }));
    fireEvent.click(screen.getByRole("button", { name: "提交回答" }));
    await screen.findByText("Synthetic final result");
    expect(mocks.answerAskUser).toHaveBeenNthCalledWith(2, "skill-task", "1. Second choice?：C\n2. Third choice?：E", "call-2");
    expect(mocks.reconnectAgentStream).toHaveBeenCalledWith("skill-task", expect.any(Object), { fullReplay: true });
  });

  it("keeps a recoverable accepted-answer task without submitting its answer twice", async () => {
    const abort = vi.fn();
    mocks.reconnectAgentStream.mockImplementationOnce(() => ({ abort, promise: Promise.reject(new Error("synthetic connection lost")) }))
      .mockImplementationOnce((_task, callbacks) => ({
        abort: vi.fn(), promise: Promise.resolve().then(() => callbacks.onDone({ taskId: "skill-task", status: "completed" })),
      }));
    await startWaitingSkill();
    submitFirstAnswer();
    await screen.findByText("synthetic connection lost");
    expect(abort).toHaveBeenCalled();
    expect(screen.queryByRole("button", { name: "提交回答" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "恢复任务" }));
    await screen.findByText("Synthetic final result");
    expect(mocks.answerAskUser).toHaveBeenCalledTimes(1);
  });
});
