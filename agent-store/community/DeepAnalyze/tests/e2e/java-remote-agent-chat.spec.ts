import { test, expect } from "@playwright/test";

test("frontend chat reaches the remote Java agent", async ({ page, request }) => {
  test.setTimeout(120_000);

  const session = await request.post("/api/sessions", {
    data: { title: "Java Remote Agent UI E2E" },
  });
  expect(session.ok()).toBeTruthy();
  const { id: sessionId } = await session.json();

  await page.goto(`/#/sessions/${sessionId}`);
  await page.waitForLoadState("networkidle");

  const input = page.locator("textarea, [contenteditable='true']").first();
  await expect(input).toBeVisible({ timeout: 20_000 });
  await input.fill("Reply with exactly pong and do not use tools.");
  await input.press("Enter");

  const response = page.waitForResponse(
    (res) => res.url().endsWith("/api/agents/run-stream") && res.status() === 200,
    { timeout: 90_000 },
  );
  const apiResponse = await response;
  const body = await apiResponse.text();
  expect(body).toContain("completed");
  expect(body).toContain("pong");

  await expect(page.locator("main")).toContainText("pong", {
    timeout: 30_000,
  });

  await request.delete(`/api/sessions/${sessionId}`);
});
