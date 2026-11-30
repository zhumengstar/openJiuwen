import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { EventTimeline } from "./EventTimeline";
import type { ChatTimelineEvent } from "../../types/index";

vi.mock("./MessageItem", () => ({
  processEvidenceLinks: (text: string) => text,
  processDocRefs: (text: string) => text,
}));

describe("EventTimeline tool cancellation", () => {
  it("shows a cancelled tool as cancelled rather than running or completed", () => {
    const event: ChatTimelineEvent = {
      id: "cancelled-tool",
      type: "tool_call",
      status: "cancelled",
      text: "",
      startedAt: 1000,
      meta: { toolName: "kb_search", toolCallId: "call-1" },
    };

    render(<EventTimeline events={[event]} />);

    expect(screen.getByText("已取消")).toBeInTheDocument();
    expect(screen.queryByText("运行中")).not.toBeInTheDocument();
    expect(screen.queryByText("完成")).not.toBeInTheDocument();
  });
});

describe("EventTimeline delegated output quality", () => {
  function toolEvents(resultText: string): ChatTimelineEvent[] {
    return [
      {
        id: "delegate-call",
        type: "tool_call",
        status: "complete",
        text: "",
        startedAt: 1000,
        meta: { toolName: "task_output", toolCallId: "call-quality", toolArgs: { task_id: "task-2" } },
      },
      {
        id: "delegate-result",
        type: "tool_result",
        status: "complete",
        text: resultText,
        startedAt: 1100,
        meta: { toolCallId: "call-quality" },
      },
    ];
  }

  it("flags a suspect delegated output and exposes the hint when expanded", () => {
    const hint = "The delegated output looks degenerate; do not treat it as evidence.";
    const events = toolEvents(JSON.stringify({
      status: "completed",
      output: "DSML|tool_calls|",
      quality: "suspect",
      quality_flags: ["tool_markup"],
      quality_hint: hint,
    }));

    render(<EventTimeline events={events} />);

    expect(screen.getByTestId("tool-output-suspect")).toHaveTextContent("输出可疑");
    fireEvent.click(screen.getByText("task_output"));
    expect(screen.getByTestId("tool-output-suspect-hint")).toHaveTextContent(hint);
  });

  it("keeps a healthy delegated output unmarked", () => {
    const events = toolEvents(JSON.stringify({ status: "completed", output: "结论正文", quality: "ok" }));

    render(<EventTimeline events={events} />);

    expect(screen.queryByTestId("tool-output-suspect")).not.toBeInTheDocument();
  });
});
