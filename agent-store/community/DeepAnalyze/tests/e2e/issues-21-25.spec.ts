import { expect, test, type Page, type TestInfo } from "@playwright/test";

test.use({ channel: "chrome" });

const BASE_URL = "http://127.0.0.1:21000";
const KB_ID = "kb-issues-21-25";
const INPUT_PLACEHOLDER = "输入消息... (Enter 发送, Shift+Enter 换行, @ 触发技能)";

interface MockState {
  sessionId: string;
  messages: Array<Record<string, unknown>>;
  providers: Array<Record<string, unknown>>;
  defaults: Record<string, string>;
  settingsCalls: string[];
  runRequests: number;
  reconnectRequests: number;
}

function sse(events: Array<{ event: string; data: Record<string, unknown> }>): string {
  return events.map(({ event, data }) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`).join("");
}

function createMockState(sessionId: string): MockState {
  return {
    sessionId,
    messages: [],
    providers: [{
      id: "vlm-provider",
      name: "离线视觉模型",
      type: "openai-compatible",
      registryId: "custom-vlm",
      endpoint: "http://models.internal/v1",
      apiKey: "browser-test-key",
      model: "vlm-preview-1",
      supportsToolUse: true,
      enabled: false,
      temperature: 0.5,
      maxTokens: 4096,
      contextWindow: 128000,
    }],
    defaults: {
      main: "",
      summarizer: "",
      embedding: "",
      vlm: "",
      tts: "",
      image_gen: "",
      video_gen: "",
      music_gen: "",
      audio_transcribe: "",
      video_understand: "",
    },
    settingsCalls: [],
    runRequests: 0,
    reconnectRequests: 0,
  };
}

async function installCommonMocks(
  page: Page,
  state: MockState,
  overrides: {
    graph?: { nodes: Array<Record<string, unknown>>; edges: Array<Record<string, unknown>> };
    runStream?: string;
    reconnectStream?: string;
    reconnectMessages?: Array<Record<string, unknown>>;
  } = {},
): Promise<void> {
  const session = {
    id: state.sessionId,
    title: "Issue 21-25 浏览器回归",
    kbScope: null,
    createdAt: "2026-11-16T06:00:00.000Z",
    updatedAt: "2026-11-16T06:00:00.000Z",
  };
  const knowledgeBase = {
    id: KB_ID,
    name: "联合回归知识库",
    description: "Issue 21-25",
    documentCount: 0,
    chunkCount: 0,
  };

  await page.addInitScript(({ sessionId, kbId }) => {
    localStorage.setItem("deepanalyze-session", sessionId);
    localStorage.setItem("deepanalyze-kb", JSON.stringify(kbId));
    localStorage.setItem("deepanalyze-route", `/sessions/${sessionId}`);
  }, { sessionId: state.sessionId, kbId: KB_ID });

  await page.route("**/api/**", async (route) => {
    const request = route.request();
    const method = request.method();
    const path = new URL(request.url()).pathname;
    const json = (body: unknown, status = 200) => route.fulfill({
      status,
      contentType: "application/json",
      body: JSON.stringify(body),
    });

    if (path === "/api/agents/run-stream" && method === "POST") {
      state.runRequests += 1;
      return route.fulfill({
        status: 200,
        contentType: "text/event-stream",
        body: overrides.runStream ?? sse([
          { event: "start", data: { taskId: "unused-task", agentType: "general" } },
          { event: "done", data: { taskId: "unused-task", status: "completed", output: "" } },
        ]),
      });
    }
    if (path.startsWith("/api/agents/stream/") && overrides.reconnectStream) {
      state.reconnectRequests += 1;
      state.messages = overrides.reconnectMessages ?? state.messages;
      return route.fulfill({
        status: 200,
        contentType: "text/event-stream",
        body: overrides.reconnectStream,
      });
    }
    if (path === "/api/sessions" && method === "GET") { return json([session]); }
    if (path === `/api/sessions/${state.sessionId}` && method === "GET") { return json(session); }
    if (path === `/api/sessions/${state.sessionId}/messages` && method === "GET") {
      return json(state.messages);
    }
    if (path === `/api/sessions/${state.sessionId}/workflows`) {
      return json({ sessionId: state.sessionId, workflows: [] });
    }
    if (path === `/api/agents/tasks/${state.sessionId}`) { return json([]); }
    if (path === "/api/chat/messages/events" && method === "POST") {
      return json({ ok: true, messageId: "browser-message", eventsCount: 0 });
    }
    if (path === "/api/auth/mode") { return json({ mode: "none" }); }
    if (path === "/api/auth/me") { return json(null); }
    if (path === "/api/setup/state") { return json({ complete: true }); }
    if (path === "/api/modules/first-run-status") {
      return json({ hasBundle: false, isFirstRun: false });
    }
    if (path === "/api/health") {
      return json({ status: "ok", version: "browser-test", llm: { providersWithKey: [] } });
    }
    if (path === "/api/hub/sync-state") { return json({ serverReachable: false }); }
    if (path === "/api/knowledge/kbs") { return json({ knowledgeBases: [knowledgeBase] }); }
    if (path === "/api/agent-skills") { return json([]); }
    if (path === "/api/reports/pushed-by-kb") { return json({ groups: [] }); }
    if (path === `/api/reports/timeline/${KB_ID}`) {
      return json({ events: [], totalCount: 0 });
    }
    if (path === `/api/reports/graph/${KB_ID}`) {
      const nodes = overrides.graph?.nodes ?? [];
      const edges = overrides.graph?.edges ?? [];
      return json({ nodes, edges, stats: { nodeCount: nodes.length, edgeCount: edges.length } });
    }
    if (path === "/api/settings/registry") { return json([]); }
    if (path === "/api/settings/providers" && method === "GET") {
      state.settingsCalls.push("GET providers");
      return json({ providers: state.providers, defaults: state.defaults });
    }
    if (path === "/api/settings/providers/vlm-provider" && method === "PUT") {
      state.settingsCalls.push("PUT provider");
      const provider = request.postDataJSON() as Record<string, unknown>;
      state.providers = state.providers.map((item) => item.id === "vlm-provider" ? provider : item);
      return json({ success: true, provider });
    }
    if (path === "/api/settings/defaults" && method === "PUT") {
      state.settingsCalls.push("PUT defaults");
      state.defaults = {
        ...state.defaults,
        ...(request.postDataJSON() as Record<string, string>),
      };
      return json({ success: true, defaults: state.defaults });
    }
    if (path === "/api/settings/defaults" && method === "GET") { return json(state.defaults); }
    return json({});
  });
}

async function waitForChatReady(page: Page): Promise<void> {
  await page.waitForFunction(() => {
    const state = (window as any).__chatStore?.getState?.();
    return state?.isSessionLoading === false && state?.currentSessionId;
  }, undefined, { timeout: 15000 });
}

async function sendMessage(page: Page, text: string): Promise<void> {
  const input = page.getByPlaceholder(INPUT_PLACEHOLDER);
  await input.fill(text);
  await input.press("Enter");
}

async function openVlmSettings(page: Page): Promise<void> {
  await page.locator('button[title="设置"]').click();
  await page.getByRole("button", { name: "图像理解", exact: true }).click();
  await expect(page.getByText("VLM 图像理解模型", { exact: true })).toBeVisible();
}

function monitorPageErrors(page: Page): string[] {
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));
  return errors;
}

async function saveScreenshot(page: Page, testInfo: TestInfo, name: string): Promise<void> {
  await page.screenshot({ path: testInfo.outputPath(`${name}.png`), fullPage: true });
}

test("Issue #21: report graph renders 100 nodes and supports zoom, pan, fit, fullscreen and resize", async ({ page }, testInfo) => {
  const state = createMockState("issue-21-session");
  const pageErrors = monitorPageErrors(page);
  const nodes = Array.from({ length: 100 }, (_, index) => ({
    id: `node-${index}`,
    label: `节点 ${index}`,
    type: ["document", "entity", "concept", "report"][index % 4],
  }));
  const edges = Array.from({ length: 603 }, (_, index) => ({
    source: `node-${index % 100}`,
    target: `node-${(index * 7 + 13) % 100}`,
    type: "related",
    label: index % 17 === 0 ? "关联" : undefined,
  }));
  await installCommonMocks(page, state, { graph: { nodes, edges } });
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(`${BASE_URL}/#/reports`, { waitUntil: "domcontentloaded" });
  await page.getByRole("button", { name: "关系图", exact: true }).click();

  const graph = page.getByTestId("report-graph");
  const canvas = page.getByTestId("report-graph-canvas");
  await expect(graph).toBeVisible();
  await expect(page.getByTestId("report-graph-stats")).toHaveText("100 节点 603 边");
  const zoom = async () => Number(await graph.getAttribute("data-zoom"));
  const initialZoom = await zoom();
  await page.getByTestId("report-graph-zoom-in").click();
  await expect.poll(zoom).toBeGreaterThan(initialZoom);
  const enlargedZoom = await zoom();
  await page.getByTestId("report-graph-zoom-out").click();
  await expect.poll(zoom).toBeLessThan(enlargedZoom);

  const beforeWheel = await zoom();
  await canvas.hover({ position: { x: 400, y: 300 } });
  await page.mouse.wheel(0, -240);
  await expect.poll(zoom).not.toBe(beforeWheel);

  const beforePanX = Number(await graph.getAttribute("data-pan-x"));
  const beforePanY = Number(await graph.getAttribute("data-pan-y"));
  const box = await canvas.boundingBox();
  expect(box).toBeTruthy();
  await page.mouse.move(box!.x + box!.width / 2, box!.y + box!.height / 2);
  await page.mouse.down();
  await page.mouse.move(box!.x + box!.width / 2 + 65, box!.y + box!.height / 2 + 45, { steps: 5 });
  await page.mouse.up();
  await expect.poll(async () => Number(await graph.getAttribute("data-pan-x"))).not.toBe(beforePanX);
  await expect.poll(async () => Number(await graph.getAttribute("data-pan-y"))).not.toBe(beforePanY);

  const beforeFit = `${await graph.getAttribute("data-zoom")}:${await graph.getAttribute("data-pan-x")}`;
  await page.getByTestId("report-graph-fit").click();
  await expect.poll(async () => `${await graph.getAttribute("data-zoom")}:${await graph.getAttribute("data-pan-x")}`)
    .not.toBe(beforeFit);

  const coloredPixels = await canvas.evaluate((element) => {
    const canvasElement = element as HTMLCanvasElement;
    const context = canvasElement.getContext("2d")!;
    const pixels = context.getImageData(0, 0, canvasElement.width, canvasElement.height).data;
    const background = [pixels[0], pixels[1], pixels[2]];
    let count = 0;
    for (let index = 0; index < pixels.length; index += 16) {
      if (pixels[index + 3] > 0 && (
        pixels[index] !== background[0]
        || pixels[index + 1] !== background[1]
        || pixels[index + 2] !== background[2]
      )) {
        count += 1;
      }
    }
    return count;
  });
  expect(coloredPixels).toBeGreaterThan(100);

  await page.getByTestId("report-graph-fullscreen").click();
  await expect(graph).toHaveAttribute("data-fullscreen", "true");
  await page.keyboard.press("Escape");
  await expect(graph).toHaveAttribute("data-fullscreen", "false");

  const widthBeforeResize = await canvas.evaluate((element) => (element as HTMLCanvasElement).width);
  await page.setViewportSize({ width: 1180, height: 760 });
  await expect.poll(() => canvas.evaluate((element) => (element as HTMLCanvasElement).width))
    .not.toBe(widthBeforeResize);
  await saveScreenshot(page, testInfo, "issue-21-graph");
  expect(pageErrors).toEqual([]);
});

test("Issue #22: workflow completion immediately removes its card and restores the composer", async ({ page }, testInfo) => {
  const sessionId = "issue-22-session";
  const taskId = "issue-22-task";
  const workflowId = "issue-22-workflow";
  const state = createMockState(sessionId);
  const pageErrors = monitorPageErrors(page);
  await installCommonMocks(page, state, {
    runStream: sse([
      { event: "start", data: { taskId, agentType: "general" } },
      { event: "workflow_event", data: { type: "workflow_start", workflowId, sessionId, parentTaskId: taskId, teamName: "完成清理团队", mode: "parallel" } },
      { event: "workflow_event", data: { type: "workflow_agent_start", workflowId, sessionId, agentId: "agent-1", agentRunId: "run-1", role: "分析员", task: "验证完成清理" } },
      { event: "workflow_event", data: { type: "workflow_complete", workflowId, sessionId, parentTaskId: taskId, status: "completed", totalDuration: 20 } },
      { event: "done", data: { taskId, status: "completed", output: "工作流已完成" } },
    ]),
  });
  await page.goto(`${BASE_URL}/#/sessions/${sessionId}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  await sendMessage(page, "验证工作流完成清理");

  await page.waitForFunction((id) => {
    const store = (window as any).__WORKFLOW_STORE__;
    return store && !store.getState().activeWorkflows.has(id);
  }, workflowId);
  await expect(page.locator(`[data-workflow-id="${workflowId}"]`)).toHaveCount(0);
  await expect(page.getByTestId("subagent-stack")).toHaveCount(0);
  await expect(page.getByPlaceholder(INPUT_PLACEHOLDER)).toBeEnabled();
  await saveScreenshot(page, testInfo, "issue-22-workflow-cleared");
  expect(pageErrors).toEqual([]);
});

test("Issue #23: collapse-all and expand-all preserve the stack header and global panel mode", async ({ page }, testInfo) => {
  const sessionId = "issue-23-session";
  const taskId = "issue-23-task";
  const workflowId = "issue-23-workflow";
  const state = createMockState(sessionId);
  const pageErrors = monitorPageErrors(page);
  await installCommonMocks(page, state, {
    runStream: sse([
      { event: "start", data: { taskId, agentType: "general" } },
      { event: "workflow_event", data: { type: "workflow_start", workflowId, sessionId, parentTaskId: taskId, teamName: "折叠团队", mode: "parallel" } },
      { event: "workflow_event", data: { type: "workflow_agent_start", workflowId, sessionId, agentId: "agent-1", agentRunId: "run-1", role: "分析员", task: "保持运行以验证折叠" } },
      { event: "done", data: { taskId, status: "awaiting_answer" } },
    ]),
  });
  await page.goto(`${BASE_URL}/#/sessions/${sessionId}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  await sendMessage(page, "验证工作流展开折叠");

  const workflow = page.locator(`[data-workflow-id="${workflowId}"]`);
  const toggle = page.getByTestId("subagent-collapse-all");
  await expect(workflow).toBeVisible();
  await expect(toggle).toHaveText("收起全部");
  await toggle.click();
  await expect(page.locator("[data-workflow-id]")).toHaveCount(0);
  await expect(page.getByTestId("subagent-stack-header")).toBeVisible();
  await expect(toggle).toHaveText("展开全部");
  expect(await page.evaluate(() => (window as any).__WORKFLOW_STORE__.getState().globalPanelMode)).toBe("compact");

  await toggle.click();
  await expect(workflow).toHaveAttribute("data-panel-mode", "expanded");
  await expect(toggle).toHaveText("收起全部");
  expect(await page.evaluate(() => (window as any).__WORKFLOW_STORE__.getState().globalPanelMode)).toBe("expanded");
  await saveScreenshot(page, testInfo, "issue-23-workflow-expanded");
  expect(pageErrors).toEqual([]);
});

test("Issue #24: recovering reconnects once, renders the full answer and clears recovery state", async ({ page }, testInfo) => {
  const sessionId = "issue-24-session";
  const taskId = "issue-24-task";
  const state = createMockState(sessionId);
  const pageErrors = monitorPageErrors(page);
  const partial = "第一段正文，";
  const fullAnswer = "第一段正文，第二段正文。";
  await installCommonMocks(page, state, {
    runStream: sse([
      { event: "start", data: { taskId, agentType: "general" } },
      { event: "content_delta", data: { taskId, delta: partial } },
      { event: "done", data: { taskId, status: "recovering" } },
    ]),
    reconnectStream: sse([
      { event: "content", data: { taskId, content: fullAnswer, accumulated: fullAnswer } },
      { event: "done", data: { taskId, status: "completed", output: fullAnswer } },
    ]),
    reconnectMessages: [
      { id: "issue-24-user", role: "user", content: "验证断流自动续跑", createdAt: new Date().toISOString() },
      { id: "issue-24-assistant", role: "assistant", content: fullAnswer, createdAt: new Date().toISOString(), metadata: { taskId } },
    ],
  });
  await page.goto(`${BASE_URL}/#/sessions/${sessionId}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  await sendMessage(page, "验证断流自动续跑");

  await expect.poll(() => state.reconnectRequests, { timeout: 15000 }).toBeGreaterThan(0);
  await page.waitForFunction((expected) => {
    const current = (window as any).__chatStore?.getState?.();
    const assistant = current?.messages?.find((message: any) => message.role === "assistant");
    return assistant?.content === expected
      && assistant?.isStreaming === false
      && current?.isSending === false
      && current?.isStreaming === false
      && current?.error === null;
  }, fullAnswer, { timeout: 15000 });
  await expect(page.getByText(fullAnswer, { exact: true })).toBeVisible();
  await expect(page.getByPlaceholder(INPUT_PLACEHOLDER)).toBeEnabled();
  await expect(page.getByText(/连接中断，正在核对任务|连接中断，正在恢复任务/)).toHaveCount(0);
  expect(state.runRequests).toBe(1);
  expect(state.reconnectRequests).toBe(1);
  await saveScreenshot(page, testInfo, "issue-24-recovered");
  expect(pageErrors).toEqual([]);
});

test("Issue #25: first VLM save binds the default and refresh restores provider, model and enabled state", async ({ page }, testInfo) => {
  const state = createMockState("issue-25-session");
  const pageErrors = monitorPageErrors(page);
  await installCommonMocks(page, state);
  await page.goto(`${BASE_URL}/#/sessions/${state.sessionId}`, { waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  await openVlmSettings(page);

  const providerSelect = page.locator("select").filter({ has: page.locator('option[value="vlm-provider"]') });
  const modelInput = page.getByPlaceholder("模型 ID，如 gpt-4o, deepseek-chat");
  const enabled = page.getByRole("checkbox", { name: "启用", exact: true }).last();
  await providerSelect.selectOption("vlm-provider");
  await modelInput.fill("vlm-vision-final");
  await enabled.check();
  const saveStart = state.settingsCalls.length;
  await page.getByRole("button", { name: "保存配置", exact: true }).click();

  await expect.poll(() => state.settingsCalls.slice(saveStart, saveStart + 3)).toEqual([
    "PUT provider",
    "PUT defaults",
    "GET providers",
  ]);
  expect(state.providers[0]).toMatchObject({
    id: "vlm-provider",
    model: "vlm-vision-final",
    enabled: true,
  });
  expect(state.defaults.vlm).toBe("vlm-provider");

  await page.reload({ waitUntil: "domcontentloaded" });
  await waitForChatReady(page);
  await openVlmSettings(page);
  await expect(providerSelect).toHaveValue("vlm-provider");
  await expect(modelInput).toHaveValue("vlm-vision-final");
  await expect(enabled).toBeChecked();
  await expect(page.getByText("离线视觉模型 / vlm-vision-final", { exact: true })).toBeVisible();
  await saveScreenshot(page, testInfo, "issue-25-vlm-restored");
  expect(pageErrors).toEqual([]);
});
