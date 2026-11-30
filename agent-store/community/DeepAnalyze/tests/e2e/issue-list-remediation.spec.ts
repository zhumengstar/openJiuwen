import { test, expect } from "@playwright/test";
import { createApi } from "./helpers/api";

test.use({ channel: "chrome" });

function sse(events: Array<{ event: string; data: Record<string, unknown> }>): string {
  return events.map(({ event, data }) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`).join("");
}

async function createSession(request: any, title: string, kbScope?: Record<string, unknown>) {
  const api = createApi(request);
  return api.createSession(title, kbScope);
}

async function waitForChatReady(page: any) {
  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    return state?.isSessionLoading === false && state?.currentSessionId;
  }, undefined, { timeout: 10000 });
}

async function fulfillPersistedMessages(route: any, userText: string, assistantText: string, taskId: string) {
  await route.fulfill({
    status: 200,
    contentType: "application/json",
    body: JSON.stringify([
      { id: "server-user", role: "user", content: userText, createdAt: new Date().toISOString() },
      { id: "server-assistant", role: "assistant", content: assistantText, createdAt: new Date().toISOString(), metadata: { taskId } },
    ]),
  });
}

test("tool result status is rendered from structured status", async ({ page, request }) => {
  const session = await createSession(request, "E2E tool status");
  let streamFinished = false;

  await page.route("**/api/agents/run-stream", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-tool-status", agentType: "general" } },
        { event: "tool_call", data: { id: "tool-error", toolName: "push_content", input: {} } },
        { event: "tool_result", data: { id: "tool-error", output: "报告中出现成功字样", status: "error" } },
        { event: "tool_call", data: { id: "tool-success", toolName: "search", input: {} } },
        { event: "tool_result", data: { id: "tool-success", output: "输出包含 error 和失败字样", status: "complete" } },
        { event: "content_delta", data: { taskId: "task-tool-status", delta: "工具状态测试" } },
        { event: "done", data: { taskId: "task-tool-status", status: "completed" } },
      ]),
    });
    streamFinished = true;
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    if (!streamFinished) {
      await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
      return;
    }
    await fulfillPersistedMessages(route, "测试工具状态", "工具状态测试", "task-tool-status");
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("测试工具状态");
  await input.press("Enter");

  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((m: any) => m.role === "assistant");
    return message && message.isStreaming === false;
  }, undefined, { timeout: 15000 });

  const statuses = await page.evaluate(() => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((m: any) => m.role === "assistant");
    return (message?.events ?? [])
      .filter((event: any) => event.type === "tool_call")
      .map((event: any) => ({ id: event.meta?.toolCallId ?? event.meta?.id, status: event.status }));
  });

  expect(statuses).toEqual(expect.arrayContaining([
    expect.objectContaining({ id: "tool-error", status: "error" }),
    expect.objectContaining({ id: "tool-success", status: "complete" }),
  ]));
});

test("cancelling one permission question rejects only that tool call", async ({ page, request }) => {
  const session = await createSession(request, "E2E ask user cancel");
  let cancelCount = 0;
  let messageCount = 0;
  let resumeBody: Record<string, unknown> | undefined;
  let resumeIdempotencyKey: string | null | undefined;

  await page.route("**/api/agents/run-stream", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-ask-cancel", agentType: "general" } },
        {
          event: "ask_user",
          data: {
            taskId: "task-ask-cancel",
            question: "是否继续执行？",
            options: ["继续", "停止"],
            toolCallId: "ask-cancel-tool",
            kind: "permission_confirm",
            toolName: "write_file",
          },
        },
        {
          event: "ask_user",
          data: {
            taskId: "task-ask-cancel",
            question: "是否保留另一个权限问题？",
            options: ["允许", "拒绝"],
            toolCallId: "ask-other-tool",
            kind: "permission_confirm",
            toolName: "bash",
          },
        },
        { event: "done", data: { taskId: "task-ask-cancel", status: "awaiting_answer" } },
      ]),
    });
  });
  await page.route("**/api/agents/cancel/task-ask-cancel", async (route) => {
    cancelCount += 1;
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ taskId: "task-ask-cancel", status: "cancelled" }),
    });
  });
  await page.route("**/api/agents/message/task-ask-cancel", async (route) => {
    messageCount += 1;
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });
  await page.route("**/api/agents/resume/task-ask-cancel", async (route) => {
    resumeBody = route.request().postDataJSON() as Record<string, unknown>;
    resumeIdempotencyKey = await route.request().headerValue("Idempotency-Key");
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        taskId: "task-ask-cancel",
        status: "resumed",
        duplicate: false,
        streamUrl: "/api/agents/stream/task-ask-cancel",
      }),
    });
  });
  await page.route("**/api/agents/stream/task-ask-cancel", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        {
          event: "ask_user_answered",
          data: { taskId: "task-ask-cancel", toolCallId: "ask-cancel-tool", answer: "拒绝" },
        },
        {
          event: "ask_user",
          data: {
            taskId: "task-ask-cancel",
            question: "是否保留另一个权限问题？",
            options: ["允许", "拒绝"],
            toolCallId: "ask-other-tool",
            kind: "permission_confirm",
            toolName: "bash",
          },
        },
        { event: "done", data: { taskId: "task-ask-cancel", status: "awaiting_answer" } },
      ]),
    });
  });
  await page.route("**/api/agents/task/task-ask-cancel", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ id: "task-ask-cancel", status: "awaiting_answer", resumable: true }),
    });
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("测试取消问答");
  await input.press("Enter");

  await expect(page.getByText("工具 write_file 请求确认")).toBeVisible({ timeout: 10000 });
  await expect(page.getByText("2 待确认")).toBeVisible();
  await page.waitForFunction(() => {
    const questions = (window as any).__chatStore?.getState?.().pendingQuestions ?? [];
    return questions.length === 2
      && questions[0]?.toolCallId === "ask-cancel-tool"
      && questions[1]?.toolCallId === "ask-other-tool";
  });
  await page.getByRole("button", { name: "取消任务" }).click();

  await expect(page.getByText("工具 write_file 请求确认")).toBeHidden({ timeout: 10000 });
  await expect(page.getByText("工具 bash 请求确认")).toBeVisible({ timeout: 10000 });
  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    const questions = state?.pendingQuestions ?? [];
    return questions.length === 1 && questions[0]?.toolCallId === "ask-other-tool";
  }, undefined, { timeout: 10000 });

  expect(resumeBody).toEqual({ answer: "拒绝", toolCallId: "ask-cancel-tool" });
  expect(resumeIdempotencyKey).toBeTruthy();
  expect(cancelCount).toBe(0);
  expect(messageCount).toBe(0);
});

test("session scope is not overwritten by stale current knowledge base", async ({ page, request }) => {
  const kbResponse = await request.get("http://localhost:21000/api/knowledge/kbs");
  const kbPayload = await kbResponse.json() as { knowledgeBases?: Array<{ id: string }> };
  const scopeKbId = kbPayload.knowledgeBases?.[0]?.id;
  expect(scopeKbId).toBeTruthy();
  const staleKbId = "22222222-2222-4222-8222-222222222222";
  const session = await createSession(request, "E2E scope hydration", {
    knowledgeBases: [{ kbId: scopeKbId, mode: "all" }],
    webSearch: true,
  });
  expect(session.kbScope).toContain(scopeKbId);
  const persistedScopes: Array<Record<string, unknown>> = [];

  await page.addInitScript(() => {
    localStorage.setItem("deepanalyze-kb", JSON.stringify("22222222-2222-4222-8222-222222222222"));
  });
  await page.route("**/api/knowledge/kbs", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        knowledgeBases: [
          { id: scopeKbId, name: "会话知识库" },
          { id: staleKbId, name: "本地残留知识库" },
        ],
      }),
    });
  });
  await page.route("**/api/knowledge/kbs/*/documents", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ documents: [] }) });
  });
  await page.route("**/api/sessions/*/scope", async (route) => {
    const body = route.request().postDataJSON() as Record<string, unknown>;
    persistedScopes.push(body);
    await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ success: true }) });
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  await page.waitForTimeout(800);

  expect(persistedScopes.length).toBeGreaterThan(0);
  const knowledgeBases = (persistedScopes.at(-1)?.kbScope as { knowledgeBases?: Array<{ kbId?: string }> })?.knowledgeBases;
  expect(knowledgeBases?.map((kb) => kb.kbId)).toEqual([scopeKbId]);
});

test("unsupported knowledge upload is rejected with a visible message", async ({ page }) => {
  let uploadCount = 0;

  await page.route("**/api/knowledge/kbs", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ knowledgeBases: [{ id: "upload-kb", name: "上传提示知识库" }] }),
    });
  });
  await page.route("**/api/knowledge/kbs/*/documents", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ documents: [] }) });
  });
  await page.route("**/api/knowledge/kbs/*/upload", async (route) => {
    uploadCount += 1;
    await route.fulfill({ status: 500, contentType: "application/json", body: "{}" });
  });

  await page.goto("http://localhost:21000/#/knowledge/upload-kb", { waitUntil: "domcontentloaded" });
  const dropZone = page.locator(".drop-zone input[type=file]");
  await expect(dropZone).toBeAttached({ timeout: 10000 });
  await dropZone.setInputFiles({
    name: "not-supported.exe",
    mimeType: "application/vnd.microsoft.portable-executable",
    buffer: Buffer.from("unsupported"),
  });

  await expect(page.getByText("不支持上传 not-supported.exe，已跳过")).toBeVisible({ timeout: 10000 });
  expect(uploadCount).toBe(0);
});

test("push_content download action is clearly labeled", async ({ page, request }) => {
  const session = await createSession(request, "E2E push download");

  await page.route("**/api/agents/run-stream", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-push-download", agentType: "general" } },
        {
          event: "push_content",
          data: {
            type: "report",
            title: "下载标识报告",
            data: "# 测试报告\n\n下载按钮必须带有明确文字。",
            format: "markdown",
            downloadUrl: "/api/files/test-report.md",
          },
        },
        { event: "content_delta", data: { taskId: "task-push-download", delta: "报告已生成" } },
      ]),
    });
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("生成测试报告");
  await input.press("Enter");

  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((m: any) => m.role === "assistant");
    return (message?.pushedContents ?? []).length > 0;
  }, undefined, { timeout: 15000 });

  const download = page.getByTestId("push-content-download");
  await expect(download).toBeVisible({ timeout: 5000 });
  await expect(download).toContainText("下载报告");
  await expect(download).toHaveAttribute("aria-label", "下载报告");
});

test("conversation busy retries automatically and completes", async ({ page, request }) => {
  const session = await createSession(request, "E2E busy retry");
  let attempts = 0;
  let streamFinished = false;

  await page.route("**/api/agents/run-stream", async (route) => {
    attempts += 1;
    if (attempts === 1) {
      await route.fulfill({ status: 409, contentType: "text/plain", body: "conversation_busy" });
      return;
    }
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-busy", agentType: "general" } },
        { event: "content_delta", data: { taskId: "task-busy", delta: "重试成功" } },
        { event: "done", data: { taskId: "task-busy", status: "completed" } },
      ]),
    });
    streamFinished = true;
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    if (!streamFinished) {
      await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
      return;
    }
    await fulfillPersistedMessages(route, "测试会话忙重试", "重试成功", "task-busy");
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("测试会话忙重试");
  await input.press("Enter");

  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((m: any) => m.role === "assistant");
    return message && message.isStreaming === false && message.content === "重试成功";
  }, undefined, { timeout: 15000 });

  expect(attempts).toBe(2);
});

test("stream ending without terminal state recovers from task status", async ({ page, request }) => {
  const session = await createSession(request, "E2E stream recovery");

  await page.route("**/api/agents/run-stream", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-recovery", agentType: "general" } },
        { event: "content_delta", data: { taskId: "task-recovery", delta: "部分输出" } },
      ]),
    });
  });
  await page.route("**/api/agents/task/task-recovery", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ id: "task-recovery", status: "completed", output: "恢复后的完整输出" }),
    });
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("测试断流恢复");
  await input.press("Enter");

  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((m: any) => m.role === "assistant");
    return message && message.isStreaming === false && message.content === "恢复后的完整输出";
  }, undefined, { timeout: 20000 });
  await expect(input).toBeEnabled();
  const state = await page.evaluate(() => {
    const chat = (window as any).__chatStore?.getState?.();
    return { isSending: chat?.isSending, isStreaming: chat?.isStreaming };
  });
  expect(state).toEqual({ isSending: false, isStreaming: false });
});

test("stream EOF restores a cancelled task without freezing the composer", async ({ page, request }) => {
  const session = await createSession(request, "E2E cancelled stream recovery");

  await page.route("**/api/agents/run-stream", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-cancelled-recovery", agentType: "general" } },
        { event: "content_delta", data: { taskId: "task-cancelled-recovery", delta: "取消前的部分输出" } },
      ]),
    });
  });
  await page.route("**/api/agents/task/task-cancelled-recovery", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        id: "task-cancelled-recovery",
        status: "cancelled",
        output: "任务已取消",
      }),
    });
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("测试取消后的断流恢复");
  await input.press("Enter");

  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((item: any) => item.metadata?.taskId === "task-cancelled-recovery");
    return message?.content === "任务已取消"
      && message?.isStreaming === false
      && state?.isSending === false
      && state?.isStreaming === false;
  }, undefined, { timeout: 20000 });
  await expect(input).toBeEnabled();
});

test("running empty EOF retries are bounded and retain manual recovery information", async ({ page, request }) => {
  const session = await createSession(request, "E2E bounded stream recovery");
  let runCount = 0;
  let reconnectCount = 0;

  await page.route("**/api/agents/run-stream", async (route) => {
    runCount += 1;
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-running-recovery", agentType: "general" } },
        { event: "content_delta", data: { taskId: "task-running-recovery", delta: "后台任务仍在运行" } },
      ]),
    });
  });
  await page.route("**/api/agents/stream/task-running-recovery", async (route) => {
    reconnectCount += 1;
    await route.fulfill({ status: 200, contentType: "text/event-stream", body: "" });
  });
  await page.route("**/api/agents/task/task-running-recovery", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ id: "task-running-recovery", status: "running" }),
    });
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("测试运行中断流恢复上限");
  await input.press("Enter");

  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    return state?.error === "任务仍在后台运行，可稍后从任务列表恢复"
      && state?.isSending === false
      && state?.isStreaming === false;
  }, undefined, { timeout: 30000 });

  const recovery = await page.evaluate((sessionId) => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((item: any) => item.metadata?.taskId === "task-running-recovery");
    return {
      taskId: message?.metadata?.taskId,
      isStreaming: message?.isStreaming,
      storedTaskId: sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`),
    };
  }, session.id);
  expect(recovery).toEqual({
    taskId: "task-running-recovery",
    isStreaming: false,
    storedTaskId: "task-running-recovery",
  });
  expect(runCount).toBe(1);
  expect(reconnectCount).toBe(4);
  await expect(input).toBeEnabled();
});

test("EOF status lookup failure releases the UI but retains the task recovery key", async ({ page, request }) => {
  const session = await createSession(request, "E2E failed status lookup");

  await page.route("**/api/agents/run-stream", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        { event: "start", data: { taskId: "task-lookup-failed", agentType: "general" } },
        { event: "content_delta", data: { taskId: "task-lookup-failed", delta: "等待状态核对" } },
      ]),
    });
  });
  await page.route("**/api/agents/task/task-lookup-failed", async (route) => {
    await route.fulfill({ status: 503, contentType: "application/json", body: "{}" });
  });
  await page.route("**/api/sessions/*/messages", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "[]" });
  });
  await page.route("**/api/chat/messages/events", async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: "{}" });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  const input = page.getByPlaceholder("输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)");
  await input.fill("测试状态查询失败后的恢复信息");
  await input.press("Enter");

  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    return state?.error === "连接中断，任务状态核对失败，请稍后从任务列表恢复"
      && state?.isSending === false
      && state?.isStreaming === false;
  }, undefined, { timeout: 20000 });

  const recovery = await page.evaluate((sessionId) => {
    const state = (window as any).__chatStore?.getState?.();
    const message = state?.messages?.find((item: any) => item.metadata?.taskId === "task-lookup-failed");
    return {
      currentSessionId: state?.currentSessionId,
      messages: state?.messages?.map((item: any) => ({
        id: item.id,
        role: item.role,
        taskId: item.metadata?.taskId,
        isStreaming: item.isStreaming,
      })),
      invalidSessionIds: state?.invalidSessionIds,
      locationHash: window.location.hash,
      error: state?.error,
      taskId: message?.metadata?.taskId,
      isStreaming: message?.isStreaming,
      storedTaskId: sessionStorage.getItem(`deepanalyze-running-task-${sessionId}`),
    };
  }, session.id);
  expect(recovery, JSON.stringify(recovery)).toMatchObject({
    taskId: "task-lookup-failed",
    isStreaming: false,
    storedTaskId: "task-lookup-failed",
  });
  await expect(input).toBeEnabled();
});

test("skill execution waits for user answer and then completes", async ({ page, request }) => {
  const session = await createSession(request, "E2E skill ask user");
  let skillRequestBody: any;

  await page.route("**/api/agent-skills", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify([{
        id: "skill-ask",
        name: "问答技能",
        description: "测试等待用户输入",
        tools: ["search"],
        isActive: true,
      }]),
    });
  });
  await page.route("**/api/agents/run-skill", async (route) => {
    skillRequestBody = route.request().postDataJSON();
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        taskId: "task-skill-ask",
        status: "awaiting_answer",
        question: "请选择处理方式",
        options: ["继续", "停止"],
        toolCallId: "tool-ask",
        skillName: "问答技能",
      }),
    });
  });
  await page.route("**/api/agents/message/task-skill-ask", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ taskId: "task-skill-ask", status: "accepted" }),
    });
  });
  await page.route("**/api/agents/stream/task-skill-ask", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "text/event-stream",
      body: sse([
        {
          event: "ask_user_answered",
          data: { taskId: "task-skill-ask", toolCallId: "tool-ask", answer: "继续" },
        },
        { event: "done", data: { taskId: "task-skill-ask", status: "completed" } },
      ]),
    });
  });
  await page.route("**/api/agents/task/task-skill-ask", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ id: "task-skill-ask", status: "completed", output: "技能执行完成" }),
    });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await page.getByTitle("技能库").click();
  await page.getByPlaceholder("搜索技能...").fill("问答 技能");
  await expect(page.getByText("问答技能")).toBeVisible();
  await page.getByRole("button", { name: "执行" }).first().click();
  await page.getByPlaceholder("请描述要让技能执行的具体任务...").fill("请执行");
  await page.getByRole("button", { name: "执行" }).last().click();

  await expect(page.getByText("请选择处理方式")).toBeVisible({ timeout: 10000 });
  await page.getByRole("button", { name: "继续" }).click();
  await page.getByRole("button", { name: "提交回答" }).click();
  await expect(page.getByText("技能执行完成")).toBeVisible({ timeout: 15000 });
  expect(skillRequestBody).toMatchObject({
    sessionId: session.id,
    skillId: "skill-ask",
    useAgentSkills: true,
    input: "请执行",
  });
});

test("skill execution blocks empty input and reports empty completed output", async ({ page, request }) => {
  const session = await createSession(request, "E2E skill empty output");

  await page.route("**/api/agent-skills", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify([{
        id: "skill-empty",
        name: "空结果技能",
        description: "验证空结果提示",
        tools: [],
        isActive: true,
      }]),
    });
  });
  await page.route("**/api/agents/run-skill", async (route) => {
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({
        taskId: "task-skill-empty",
        status: "completed",
        output: "",
        skillName: "空结果技能",
      }),
    });
  });

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await page.getByTitle("技能库").click();
  await page.getByRole("button", { name: "执行" }).first().click();
  const executeButton = page.getByRole("button", { name: "执行" }).last();
  await expect(executeButton).toBeDisabled();
  await page.getByPlaceholder("请描述要让技能执行的具体任务...").fill("执行空结果场景");
  await executeButton.click();

  await expect(page.getByText("空结果技能已结束，但没有返回结果")).toBeVisible({ timeout: 10000 });
});

test("settings panel opens without runtime errors", async ({ page, request }) => {
  const session = await createSession(request, "E2E settings smoke");
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));

  await page.goto(`http://localhost:21000/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
  await page.getByTitle("设置").click();
  await expect(page.getByText("设置", { exact: true })).toBeVisible({ timeout: 10000 });
  expect(errors).toEqual([]);
});
