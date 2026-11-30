// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 - see LICENSE for details.

import { useEffect, useState } from "react";
import { X } from "lucide-react";
import { useChatStore } from "../../store/chat";
import type { AskOption, AskUserQuestionItem } from "../../types/index.js";

/**
 * Floating dialog for ask_user events. A task can have multiple pending
 * confirmations, so the dialog always renders the head of the queue.
 */
/**
 * 只展示可读问句：上游若把整段 JSON 塞进 question，前端不能原样打印。
 * 能解析出 question/message/text/content 就取该字段，否则退回通用提示。
 */
function readableQuestion(raw: string | undefined): string {
  const text = (raw ?? "").trim();
  if (!text) { return "请确认或补充相关信息。"; }
  if (!text.startsWith("{") && !text.startsWith("[")) { return text; }
  try {
    const parsed = JSON.parse(text) as Record<string, unknown>;
    for (const key of ["question", "message", "text", "content"]) {
      const value = parsed?.[key];
      if (typeof value === "string" && value.trim()) { return value.trim(); }
    }
  } catch {
    // fall through to the generic prompt
  }
  return "请确认或补充相关信息。";
}

function shortText(raw: string | undefined, maxLength = 200): string {
  const text = (raw ?? "").trim();
  return text.length > maxLength ? `${text.slice(0, maxLength)}…` : text;
}

export function AskUserDialog() {
  const pendingQuestions = useChatStore((s) => s.pendingQuestions);
  const answerQuestion = useChatStore((s) => s.answerQuestion);
  const cancelQuestion = useChatStore((s) => s.cancelQuestion);
  const [answers, setAnswers] = useState<string[]>([]);

  const activeQuestion = pendingQuestions[0];
  const isPermission = activeQuestion?.kind === "permission_confirm";
  // 权限确认只展示关键信息：忽略可能夹带大段结构化数据的 questions，问句也做 JSON 兜底。
  const questionItems: AskUserQuestionItem[] = activeQuestion
    ? isPermission
      ? [{
        question: activeQuestion.toolName
          ? `工具 ${activeQuestion.toolName} 请求确认`
          : readableQuestion(activeQuestion.question),
        options: activeQuestion.options,
      }]
      : activeQuestion.questions?.length
        ? activeQuestion.questions.map((item) => ({ ...item, question: readableQuestion(item.question) }))
        : [{ question: readableQuestion(activeQuestion.question), options: activeQuestion.options }]
    : [];

const optionEntries = (options: AskOption[] | undefined) =>
  (options ?? [])
    .map((option) => ({
      label: typeof option === "string"
        ? option
        : typeof option?.label === "string"
          ? option.label
          : "",
      description: typeof option === "object" && typeof option.description === "string"
        ? option.description
        : undefined,
    }))
    .filter((option) => option.label.length > 0);
  const questionKey = activeQuestion
    ? [
      activeQuestion.taskId,
      activeQuestion.toolCallId ?? "",
      questionItems.map((item) => item.question).join("\u0000"),
    ].join("\u0001")
    : "";

  useEffect(() => {
    setAnswers(questionItems.map(() => ""));
    // The serialized key covers task, tool call, and all question text.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [questionKey]);

  if (!activeQuestion) { return null; }

  const setAnswer = (index: number, value: string) => {
    setAnswers((previous) => previous.map((answer, i) => i === index ? value : answer));
  };
  const allAnswered = questionItems.every((_, index) => answers[index]?.trim());
  // 权限确认卡只有一道题：点“允许/拒绝”就是最终决定，再点一次 Send 是多余动作（#509）
  const isPermissionPrompt =
    questionItems.length === 1 && activeQuestion.kind === "permission_confirm";

  const handleSubmit = () => {
    if (!allAnswered) { return; }

    const trimmedAnswers = questionItems.map((_, index) => answers[index].trim());
    const answer = questionItems.length > 1
      ? questionItems
        .map((item, index) => `${index + 1}. ${item.question}：${trimmedAnswers[index]}`)
        .join("\n")
      : trimmedAnswers[0];

    answerQuestion(activeQuestion.taskId, answer, activeQuestion.toolCallId);
    setAnswers(questionItems.map(() => ""));
  };

  const handleOptionClick = (index: number, label: string) => {
    if (isPermissionPrompt) {
      answerQuestion(activeQuestion.taskId, label, activeQuestion.toolCallId);
      setAnswers(questionItems.map(() => ""));
      return;
    }
    setAnswer(index, label);
  };

  const handleCancel = () => {
    cancelQuestion(activeQuestion.taskId, activeQuestion.toolCallId);
    setAnswers(questionItems.map(() => ""));
  };

  return (
    <div
      style={{
        position: "absolute",
        bottom: 80,
        left: "50%",
        transform: "translateX(-50%)",
        zIndex: 100,
        width: "min(560px, calc(100% - 32px))",
        maxHeight: "min(60vh, 480px)",
        overflowY: "auto",
        animation: "fadeIn 0.2s ease-out",
      }}
    >
      <div
        style={{
          background: "var(--surface-elevated)",
          border: "1px solid var(--interactive)",
          borderRadius: "var(--radius-lg)",
          boxShadow: "0 8px 32px rgba(0,0,0,0.2), 0 0 0 1px var(--interactive)",
          padding: "var(--space-4)",
        }}
      >
        <div
          style={{
            display: "flex",
            alignItems: "center",
            justifyContent: "space-between",
            gap: "var(--space-2)",
            marginBottom: "var(--space-3)",
            fontSize: "var(--text-xs)",
            color: "var(--interactive)",
            fontWeight: 600,
            textTransform: "uppercase" as const,
            letterSpacing: "0.05em",
          }}
        >
          <span>
            Agent Question
            {activeQuestion.toolName ? ` · ${activeQuestion.toolName}` : ""}
          </span>
          {pendingQuestions.length > 1 && <span>{pendingQuestions.length} 待确认</span>}
        </div>

        {questionItems.map((item, index) => {
          const options = optionEntries(item.options);
          return (
            <div key={`${index}-${item.question}`} style={{ marginBottom: "var(--space-3)" }}>
              {item.title && (
                <div
                  style={{
                    fontSize: "var(--text-xs)",
                    color: "var(--text-tertiary)",
                    marginBottom: "var(--space-1)",
                  }}
                >
                  {item.title}
                </div>
              )}
              <p
                style={{
                  margin: "0 0 var(--space-2)",
                  fontSize: "var(--text-sm)",
                  color: "var(--text-primary)",
                  lineHeight: "var(--leading-relaxed)",
                }}
              >
                {item.question}
              </p>

              {activeQuestion.kind === "permission_confirm" && (
                <div
                  style={{
                    marginBottom: "var(--space-2)",
                    padding: "var(--space-2) var(--space-3)",
                    border: "1px solid var(--border-primary)",
                    borderRadius: "var(--radius-md)",
                    background: "var(--surface-secondary)",
                    fontSize: "var(--text-xs)",
                    color: "var(--text-secondary)",
                    lineHeight: "var(--leading-relaxed)",
                  }}
                >
                  {activeQuestion.commandSummary && (
                    <div>
                      命令：<code style={{ wordBreak: "break-all" }}>
                        {shortText(activeQuestion.commandSummary)}
                      </code>
                    </div>
                  )}
                  {activeQuestion.riskHint && <div>风险：{activeQuestion.riskHint}</div>}
                </div>
              )}

              {options.length > 0 && (
                <div
                  style={{
                    display: "flex",
                    flexWrap: "wrap",
                    gap: "var(--space-2)",
                    marginBottom: "var(--space-2)",
                  }}
                >
                  {options.map((option, optionIndex) => (
                    <button
                      key={`${optionIndex}-${option.label}`}
                      type="button"
                      title={option.description}
                      onClick={() => handleOptionClick(index, option.label)}
                      style={{
                        padding: "var(--space-1) var(--space-3)",
                        border: "1px solid var(--border-primary)",
                        borderRadius: "var(--radius-md)",
                        background: "var(--surface-primary)",
                        color: "var(--text-secondary)",
                        fontSize: "var(--text-sm)",
                        cursor: "pointer",
                      }}
                    >
                      {option.label}
                    </button>
                  ))}
                </div>
              )}

              <input
                type="text"
                value={answers[index] ?? ""}
                onChange={(event) => setAnswer(index, event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === "Enter") { handleSubmit(); }
                }}
                placeholder={options.length ? "或输入自定义回答..." : "输入你的回答..."}
                style={{
                  width: "100%",
                  boxSizing: "border-box",
                  padding: "var(--space-2) var(--space-3)",
                  border: "1px solid var(--border-primary)",
                  borderRadius: "var(--radius-md)",
                  background: "var(--surface-primary)",
                  color: "var(--text-primary)",
                  fontSize: "var(--text-sm)",
                  outline: "none",
                }}
                autoFocus={index === 0}
              />
            </div>
          );
        })}

        <div style={{ display: "flex", gap: "var(--space-2)" }}>
          <button
            type="button"
            onClick={handleCancel}
            style={{
              flex: "0 0 auto",
              display: "inline-flex",
              alignItems: "center",
              gap: "var(--space-1)",
              padding: "var(--space-2) var(--space-3)",
              border: "1px solid var(--border-primary)",
              borderRadius: "var(--radius-md)",
              background: "var(--surface-primary)",
              color: "var(--text-secondary)",
              fontSize: "var(--text-sm)",
              cursor: "pointer",
            }}
          >
            <X size={14} />
            取消任务
          </button>
          <button
            type="button"
            onClick={handleSubmit}
            disabled={!allAnswered}
            style={{
              flex: 1,
              padding: "var(--space-2) var(--space-3)",
              border: "none",
              borderRadius: "var(--radius-md)",
              background: allAnswered ? "var(--interactive)" : "var(--surface-secondary)",
              color: allAnswered ? "#fff" : "var(--text-tertiary)",
              fontSize: "var(--text-sm)",
              cursor: allAnswered ? "pointer" : "default",
            }}
          >
            Send
          </button>
        </div>
      </div>
    </div>
  );
}
