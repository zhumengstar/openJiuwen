import { test, expect, type Page } from "@playwright/test";

/**
 * 手动中止任务提示验证：点中止按钮后，当前 assistant 消息应出现
 * “已手动中止任务”提示，而不是静默消失或误报为错误。
 */

const SESSION_ID = "manual-stop-session";

async function installMocks(page: Page): Promise<void> {
  const session = {
    id: SESSION_ID,
    title: "手工中止验证",
    kbScope: null,
    createdAt: "2026-11-25T00:00:00.000Z",
    updatedAt: "2026-11-25T00:00:00.000Z",
  };

  await page.addInitScript((sessionId) => {
    localStorage.setItem("deepanalyze-session", sessionId);
    localStorage.setItem("deepanalyze-route", `/sessions/${sessionId}`);
  }, SESSION_ID);

  await page.route((url) => new URL(url).pathname.startsWith("/api/"), async (route) => {
    const request = route.request();
    const method = request.method();
    const path = new URL(request.url()).pathname;
    const json = (body: unknown, status = 200) => route.fulfill({
      status,
      contentType: "application/json",
      body: JSON.stringify(body),
    });

    if (path === "/api/sessions" && method === "GET") { return json([session]); }
    if (path === `/api/sessions/${SESSION_ID}` && method === "GET") { return json(session); }
    if (path === `/api/sessions/${SESSION_ID}/messages`) { return json([]); }
    if (path === `/api/sessions/${SESSION_ID}/workflows`) { return json({ sessionId: SESSION_ID, workflows: [] }); }
    if (path === `/api/agents/tasks/${SESSION_ID}`) { return json([]); }
    if (path === "/api/auth/mode") { return json({ mode: "none" }); }
    if (path === "/api/auth/me") { return json(null); }
    if (path === "/api/setup/state") { return json({ complete: true }); }
    if (path === "/api/modules/first-run-status") { return json({ hasBundle: false, isFirstRun: false }); }
    if (path === "/api/health") { return json({ status: "ok", version: "browser-test", llm: { providersWithKey: [] } }); }
    if (path === "/api/hub/sync-state") { return json({ serverReachable: false }); }
    if (path === "/api/knowledge/kbs") { return json({ knowledgeBases: [] }); }
    if (path === "/api/agent-skills") { return json([]); }
    if (path === "/api/reports/pushed-by-kb") { return json({ groups: [] }); }
    if (path === "/api/settings/registry") { return json([]); }
    if (path === "/api/agents/cancel/task-stop") { return json({ taskId: "task-stop", status: "cancelled" }); }

    if (path === "/api/agents/run-stream" && method === "POST") {
      // 永不 fulfill —— 请求保持挂起，sendMessage 已将 isStreaming 置 true，
      // 中止按钮稳定显示直到 stopStreaming 触发 abort。
      return new Promise(() => {});
    }

    return json({});
  });
}

test("clicking stop shows a manual-abort notice on the message", async ({ page }) => {
  await installMocks(page);
  await page.goto("/#/", { waitUntil: "domcontentloaded" });
  await expect(page.getByPlaceholder(/输入消息/)).toBeVisible({ timeout: 15000 });

  await page.getByPlaceholder(/输入消息/).fill("触发一个会中止的任务");
  await page.getByPlaceholder(/输入消息/).press("Enter");

  const stopButton = page.getByTitle("停止所有任务");
  await expect(stopButton).toBeVisible({ timeout: 10000 });
  await stopButton.click();

  await expect(page.getByTestId("interrupted-notice")).toBeVisible();
  await expect(page.getByText("已手动中止任务")).toBeVisible();
});
