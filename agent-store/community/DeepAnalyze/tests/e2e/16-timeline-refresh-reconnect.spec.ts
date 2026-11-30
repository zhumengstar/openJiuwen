// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { expect, test } from "@playwright/test";
import { createApi } from "./helpers/api";
import { pollUntil, waitForAgentTask } from "./helpers/wait";

const FRONTEND_BASE = process.env.E2E_FRONTEND_BASE ?? "http://localhost:3001";

test.use({ channel: "chrome" });

interface TimelineEvent {
  id: string;
  type: string;
  status: string;
  text?: string;
}

async function answerVisiblePermission(page: import("@playwright/test").Page) {
  const permissionButton = page.getByRole("button", { name: "允许" });
  if (!(await permissionButton.isVisible({ timeout: 1_000 }).catch(() => false))) return;

  await permissionButton.click();
  const sendButton = page.getByRole("button", { name: "Send" });
  await expect(sendButton).toBeEnabled({ timeout: 10_000 });
  await sendButton.click();
  await page.locator("text=Agent Question").waitFor({ state: "hidden", timeout: 20_000 });
}

function getLatestAssistantEvents(messages: any[]): TimelineEvent[] {
  const assistant = [...messages].reverse().find((m) => m.role === "assistant");
  let metadata = assistant?.metadata;
  if (typeof metadata === "string") {
    try {
      metadata = JSON.parse(metadata);
    } catch {
      metadata = {};
    }
  }
  const events = (metadata as Record<string, unknown> | undefined)?.events;
  return Array.isArray(events) ? (events as TimelineEvent[]) : [];
}

function getLatestAssistantMetadata(messages: any[]): Record<string, unknown> {
  const assistant = [...messages].reverse().find((m) => m.role === "assistant");
  let metadata = assistant?.metadata;
  if (typeof metadata === "string") {
    try {
      metadata = JSON.parse(metadata);
    } catch {
      metadata = {};
    }
  }
  return (metadata ?? {}) as Record<string, unknown>;
}

function assertNoStreamingOrDuplicateEvents(events: TimelineEvent[]) {
  expect(events.length).toBeGreaterThan(0);
  expect(events.filter((e) => e.status === "streaming")).toEqual([]);

  const ids = events.map((e) => e.id).filter(Boolean);
  expect(new Set(ids).size).toBe(ids.length);
}

test.describe("16 - Timeline refresh reconnect", () => {
  test("16.1 - refresh during long response rebuilds timeline and exits streaming", async ({ page, request }) => {
    const api = createApi(request);
    const session = await api.createSession("Timeline Refresh Long Reply");
    const criticalErrors: string[] = [];
    const reconnectRequests: Array<{ url: string; lastEventId: string | null }> = [];
    const messageEventStatuses: number[] = [];

    page.on("pageerror", (error) => criticalErrors.push(error.message));
    page.on("console", (message) => {
      const location = message.location();
      const isFavicon = location.url.endsWith("/favicon.ico");
      if (message.type() === "error" && !isFavicon && !message.text().includes("ResizeObserver")) {
        criticalErrors.push(message.text());
      }
    });
    page.on("request", (request) => {
      if (!request.url().includes("/api/agents/stream/")) return;
      reconnectRequests.push({
        url: request.url(),
        lastEventId: request.headerValue("Last-Event-ID"),
      });
    });
    page.on("response", (response) => {
      if (response.url().includes("/api/chat/messages/events")) {
        messageEventStatuses.push(response.status());
      }
    });

    try {
      await page.goto(`${FRONTEND_BASE}/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
      await page.waitForTimeout(1000);

      const textarea = page.locator("textarea").first();
      await textarea.fill(
        "请输出一份较长回答：从1数到25，每个数字单独一行，并在最后用一句话总结。请逐步输出，不要一次性只给结论。",
      );
      await textarea.press("Enter");
      await pollUntil(
        () => api.getTaskStatus(session.id),
        (tasks) => Array.isArray(tasks) && tasks.some((task) => task.status === "running" || task.status === "pending"),
        20_000,
        100,
      );
      await page.waitForTimeout(500);
      await page.screenshot({ path: "test-results/timeline-refresh-01-streaming.png", fullPage: true });

      const timelineSave = page.waitForResponse(
        (response) => response.url().includes("/api/chat/messages/events")
          && response.request().method() === "POST"
          && response.status() === 200,
        { timeout: 20_000 },
      );
      await page.reload({ waitUntil: "domcontentloaded" });
      await page.waitForTimeout(2500);
      await page.screenshot({ path: "test-results/timeline-refresh-02-after-reload.png", fullPage: true });

      const task = await waitForAgentTask(request, session.id, 180_000);
      expect(["completed", "failed", "cancelled"]).toContain(task.status);
      await timelineSave;
      await page.waitForTimeout(3000);
      await page.screenshot({ path: "test-results/timeline-refresh-03-final.png", fullPage: true });

      const messages = await api.getMessages(session.id);
      const metadata = getLatestAssistantMetadata(messages);
      const events = getLatestAssistantEvents(messages);
      assertNoStreamingOrDuplicateEvents(events);
      expect(reconnectRequests.length).toBeGreaterThan(0);
      expect(reconnectRequests.some((request) => request.lastEventId)).toBe(true);
      expect(messageEventStatuses.filter((status) => status >= 400)).toEqual([]);
      expect(typeof metadata.firstEventId).toBe("string");
      expect(typeof metadata.lastEventId).toBe("string");
      expect(events.some((e) => e.type === "content" || e.type === "thinking")).toBe(true);

      const thinking = events.filter((e) => e.type === "thinking");
      expect(thinking.map((e) => e.status)).not.toContain("streaming");

      const bodyText = await page.locator("body").innerText();
      expect(bodyText).not.toContain("等待 Agent 启动…");
      expect(bodyText).not.toContain("思考中\n");
      expect(criticalErrors).toEqual([]);
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });

  test("16.2 - refresh during tool call rebuilds tool timeline", async ({ page, request }) => {
    test.setTimeout(240_000);
    const api = createApi(request);
    const session = await api.createSession("Timeline Refresh Tool Call");
    const criticalErrors: string[] = [];
    const messageEventStatuses: number[] = [];

    page.on("pageerror", (error) => criticalErrors.push(error.message));
    page.on("console", (message) => {
      const location = message.location();
      const isFavicon = location.url.endsWith("/favicon.ico");
      if (message.type() === "error" && !isFavicon && !message.text().includes("ResizeObserver")) {
        criticalErrors.push(message.text());
      }
    });
    page.on("response", (response) => {
      if (response.url().includes("/api/chat/messages/events")) {
        messageEventStatuses.push(response.status());
      }
    });

    try {
      await page.goto(`${FRONTEND_BASE}/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
      await page.waitForTimeout(1000);

      const textarea = page.locator("textarea").first();
      await textarea.fill("请使用 bash 工具执行 echo timeline-refresh-ok，并告诉我执行结果。");
      await textarea.press("Enter");
      await page.getByRole("button", { name: "允许" }).click({ timeout: 20_000 });
      const sendButton = page.getByRole("button", { name: "Send" });
      await expect(sendButton).toBeEnabled({ timeout: 10_000 });
      await sendButton.click();
      await page.locator("text=Agent Question").waitFor({ state: "hidden", timeout: 20_000 });
      await page.waitForTimeout(2500);
      await page.screenshot({ path: "test-results/timeline-refresh-tool-01-streaming.png", fullPage: true });

      await page.reload({ waitUntil: "domcontentloaded" });
      await page.waitForTimeout(2500);
      await page.screenshot({ path: "test-results/timeline-refresh-tool-02-after-reload.png", fullPage: true });

      // The same task can ask for bash permission again after the first tool
      // attempt. Replay must restore that dialog with its own toolCallId.
      let taskComplete = false;
      const permissionLoop = (async () => {
        while (!taskComplete) {
          await answerVisiblePermission(page);
          await page.waitForTimeout(500);
        }
      })();

      let task: any;
      try {
        task = await waitForAgentTask(request, session.id, 180_000);
      } finally {
        taskComplete = true;
        await permissionLoop;
      }
      expect(["completed", "failed", "cancelled"]).toContain(task.status);
      await page.waitForTimeout(3000);
      await page.screenshot({ path: "test-results/timeline-refresh-tool-03-final.png", fullPage: true });

      const messages = await api.getMessages(session.id);
      const events = getLatestAssistantEvents(messages);
      assertNoStreamingOrDuplicateEvents(events);
      expect(events.some((e) => e.type === "tool_call")).toBe(true);
      expect(events.filter((e) => e.type === "tool_call").map((e) => e.status)).not.toContain("streaming");
      expect(messageEventStatuses.filter((status) => status >= 400)).toEqual([]);
      expect(criticalErrors).toEqual([]);
    } finally {
      await api.deleteSession(session.id).catch(() => {});
    }
  });
});
