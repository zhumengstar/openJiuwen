import { expect, test } from "@playwright/test";
import { createApi } from "./helpers/api";
import { waitForAgentTask } from "./helpers/wait";

test.use({ channel: "chrome" });

test("browser task enriches remote KB scope and persists doc-state baseline", async ({ page, request }) => {
  test.setTimeout(240_000);
  const api = createApi(request);

  const kbs = await api.listKBs();
  let kbWithDocs: typeof kbs[number] | undefined;
  for (const kb of kbs) {
    if ((await api.listDocuments(kb.id)).some((doc) => doc.status === "ready")) {
      kbWithDocs = kb;
      break;
    }
  }
  expect(kbWithDocs, "Test database should contain a knowledge base with ready documents").toBeDefined();

  const session = await api.createSession("KB DocStats Browser E2E", {
    kbIds: [kbWithDocs!.id],
  });
  const criticalErrors: string[] = [];

  page.on("pageerror", (error) => criticalErrors.push(error.message));
  page.on("console", (message) => {
    const location = message.location();
    const isFavicon = location.url.endsWith("/favicon.ico");
    if (message.type() === "error" && !isFavicon && !message.text().includes("ResizeObserver")) {
      criticalErrors.push(message.text());
    }
  });

  async function runFromBrowser(marker: string) {
    await page.goto(`/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
    await page.waitForTimeout(1000);

    const input = page.locator("textarea").first();
    await expect(input).toBeVisible({ timeout: 20_000 });
    const runRequestPromise = page.waitForRequest(
      (req) => req.url().endsWith("/api/agents/run-stream") && req.method() === "POST",
      { timeout: 20_000 },
    );
    const responsePromise = page.waitForResponse(
      (res) => res.url().endsWith("/api/agents/run-stream") && res.status() === 200,
      { timeout: 120_000 },
    );

    await input.fill(`请只回复 ${marker}，不要调用工具。`);
    await input.press("Enter");

    const runRequest = await runRequestPromise;
    const requestBody = runRequest.postDataJSON() as {
      scope?: { knowledgeBases?: Array<Record<string, unknown>> };
    };
    expect(requestBody.scope?.knowledgeBases?.[0]).toMatchObject({
      kbId: kbWithDocs!.id,
      mode: "all",
    });
    expect(requestBody.scope?.knowledgeBases?.[0].docStats).toBeUndefined();

    const response = await responsePromise;
    const body = await response.text();
    expect(body).toContain("done");
    await waitForAgentTask(request, session.id, 180_000);
    await page.screenshot({
      path: `test-results/kb-doc-stats-${marker}.png`,
      fullPage: true,
    });
  }

  try {
    await runFromBrowser("docstats-ok-1");
    const first = await api.getSession(session.id);
    const firstSnapshot = first.kbDocStateSnapshot as {
      version?: number;
      knowledgeBases?: Array<{ kbId?: string; selectionKey?: string; total?: number; capturedAt?: string }>;
    };
    expect(firstSnapshot.version).toBe(1);
    expect(firstSnapshot.knowledgeBases?.[0]).toMatchObject({
      kbId: kbWithDocs!.id,
      selectionKey: "all",
    });
    expect(firstSnapshot.knowledgeBases?.[0].total).toBeGreaterThan(0);
    expect(firstSnapshot.knowledgeBases?.[0].capturedAt).toBeTruthy();

    await runFromBrowser("docstats-ok-2");
    const second = await api.getSession(session.id);
    const secondSnapshot = second.kbDocStateSnapshot as typeof firstSnapshot;
    expect(secondSnapshot.knowledgeBases?.[0].capturedAt).not.toBe(
      firstSnapshot.knowledgeBases?.[0].capturedAt,
    );
    expect(criticalErrors).toEqual([]);
  } finally {
    await api.deleteSession(session.id).catch(() => {});
  }
});
