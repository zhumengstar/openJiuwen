// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 - see LICENSE for details.

import { fireEvent, render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AskUserDialog } from "./AskUserDialog";
import type { AskOption } from "../../types/index.js";

const chatStoreMock = vi.hoisted(() => ({
  pendingQuestions: [] as Array<{
    taskId: string;
    question: string;
    options: AskOption[];
    toolCallId?: string;
    kind?: string;
    toolName?: string;
    commandSummary?: string;
    matchedRules?: string[];
    fileGuardHits?: string[];
    riskHint?: string;
    decision?: string;
    actions?: string[];
    questions?: Array<{ title?: string; question: string; options?: AskOption[] }>;
  }>,
  answerQuestion: vi.fn(),
  cancelQuestion: vi.fn(),
}));

vi.mock("../../store/chat", () => ({
  useChatStore: (selector: (state: unknown) => unknown) =>
    selector({
      pendingQuestions: chatStoreMock.pendingQuestions,
      answerQuestion: chatStoreMock.answerQuestion,
      cancelQuestion: chatStoreMock.cancelQuestion,
    }),
}));

describe("AskUserDialog", () => {
  beforeEach(() => {
    chatStoreMock.pendingQuestions.length = 0;
    chatStoreMock.answerQuestion.mockClear();
    chatStoreMock.cancelQuestion.mockClear();
  });

  it("renders structured permission details", () => {
    chatStoreMock.pendingQuestions.push({
      taskId: "task-1",
      question: "工具 write_file 请求确认",
      options: ["允许", "拒绝"],
      toolCallId: "call-1",
      kind: "permission_confirm",
      toolName: "write_file",
      commandSummary: "write_file path=/etc/passwd",
      matchedRules: ["tools.write_file"],
      fileGuardHits: ["/etc/passwd"],
      riskHint: "高",
      decision: "ask",
      actions: ["allow", "reject"],
    });

    render(<AskUserDialog />);

    expect(screen.getByText(/write_file path=\/etc\/passwd/)).toBeInTheDocument();
    expect(screen.getByText(/风险：高/)).toBeInTheDocument();
    expect(screen.queryByText(/tools\.write_file/)).not.toBeInTheDocument();
    expect(screen.queryByText(/文件保护：/)).not.toBeInTheDocument();
  });

  it("does not print raw JSON from the question field", () => {
    chatStoreMock.pendingQuestions.push({
      taskId: "task-1",
      question: "{\"message\":\"Permission approval required\",\"args\":{\"path\":\"/etc/passwd\"}}",
      options: ["允许", "拒绝"],
      toolCallId: "call-1",
      kind: "permission_confirm",
      toolName: "write_file",
    });

    render(<AskUserDialog />);

    expect(screen.queryByText(/\{"message"/)).not.toBeInTheDocument();
    expect(screen.queryByText(/\/etc\/passwd/)).not.toBeInTheDocument();
    expect(screen.getByText("工具 write_file 请求确认")).toBeInTheDocument();
  });

  it("cancels the pending task without submitting an answer", () => {
    chatStoreMock.pendingQuestions.push({
      taskId: "task-1",
      question: "是否继续执行？",
      options: ["继续", "停止"],
      toolCallId: "call-1",
    });

    render(<AskUserDialog />);

    fireEvent.click(screen.getByRole("button", { name: "取消任务" }));

    expect(chatStoreMock.cancelQuestion).toHaveBeenCalledWith("task-1", "call-1");
    expect(chatStoreMock.answerQuestion).not.toHaveBeenCalled();
  });

  it("requires every structured question before submitting one merged answer", () => {
    chatStoreMock.pendingQuestions.push(
      {
        taskId: "task-1",
        question: "主问题",
        options: [],
        toolCallId: "call-1",
        questions: [
          { title: "权限", question: "是否允许访问？" },
          { title: "路径", question: "使用哪个目录？", options: ["docs"] },
        ],
      },
      {
        taskId: "task-2",
        question: "后续问题",
        options: [],
        toolCallId: "call-2",
      },
    );

    render(<AskUserDialog />);

    const inputs = screen.getAllByRole("textbox");
    const submit = screen.getByRole("button", { name: "Send" });
    expect(inputs).toHaveLength(2);
    expect(screen.getByText("2 待确认")).toBeInTheDocument();
    expect(submit).toBeDisabled();

    fireEvent.change(inputs[0], { target: { value: "允许" } });
    expect(submit).toBeDisabled();

    fireEvent.click(screen.getByRole("button", { name: "docs" }));
    expect(inputs[1]).toHaveValue("docs");
    expect(submit).toBeEnabled();

    fireEvent.click(submit);
    expect(chatStoreMock.answerQuestion).toHaveBeenCalledWith(
      "task-1",
      "1. 是否允许访问？：允许\n2. 使用哪个目录？：docs",
      "call-1",
    );
  });

  it("renders object options and submits their labels", () => {
    chatStoreMock.pendingQuestions.push({
      taskId: "task-1",
      question: "Allow file access?",
      options: [
        { label: "Approve", description: "Allow write access" },
        { label: "", description: "Invalid option" },
      ],
      toolCallId: "call-1",
    });

    render(<AskUserDialog />);

    const approve = screen.getByRole("button", { name: "Approve" });
    expect(approve).toHaveAttribute("title", "Allow write access");
    expect(screen.queryByRole("button", { name: "Invalid option" }))
      .not.toBeInTheDocument();

    fireEvent.click(approve);
    fireEvent.click(screen.getByRole("button", { name: "Send" }));

    expect(chatStoreMock.answerQuestion).toHaveBeenCalledWith(
      "task-1",
      "Approve",
      "call-1",
    );
  });
});
