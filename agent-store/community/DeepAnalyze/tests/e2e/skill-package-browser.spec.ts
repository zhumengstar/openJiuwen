// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { expect, test } from "@playwright/test";

const FRONTEND_URL = process.env.E2E_FRONTEND_URL ?? "http://localhost:3000";

test("skill package upload preview and delete works in browser", async ({ page, request }) => {
  const unique = `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
  const skillName = `E2E 技能包 ${unique}`;
  const sessionName = `E2E 技能包会话 ${unique}`;

  const createSkillResponse = await request.post("/api/agent-skills", {
    data: {
      name: skillName,
      description: "浏览器端到端验证技能文件包",
      prompt: "用于验证技能文件包上传、预览和删除。",
      isActive: true,
    },
  });
  expect(createSkillResponse.ok()).toBeTruthy();
  const skill = await createSkillResponse.json();

  const createSessionResponse = await request.post("/api/sessions", {
    data: { title: sessionName },
  });
  expect(createSessionResponse.ok()).toBeTruthy();
  const session = await createSessionResponse.json();

  const pageErrors: string[] = [];
  page.on("pageerror", (error) => pageErrors.push(error.message));

  try {
    await page.goto(`${FRONTEND_URL}/#/sessions/${session.id}`, { waitUntil: "domcontentloaded" });
    await page.getByTitle("技能库").click();

    await page.getByPlaceholder("搜索技能...").fill(skillName);
    const skillHeading = page.getByRole("heading", { name: skillName, exact: true });
    await expect(skillHeading).toBeVisible({ timeout: 20_000 });
    const card = skillHeading.locator("xpath=../..");
    await expect(card.getByRole("button", { name: "分享" })).toHaveCount(0);

    await card.getByRole("button", { name: "文件包" }).click();
    const modal = page.locator('[role="dialog"]');
    await expect(modal).toBeVisible({ timeout: 10_000 });
    await expect(modal.getByText(`技能文件包: ${skillName}`)).toBeVisible();

    await page.setInputFiles('input[type="file"]', {
      name: "hello.md",
      mimeType: "text/markdown",
      buffer: Buffer.from("# browser package\n", "utf8"),
    });

    const fileButton = modal.getByTitle("references/hello.md", { exact: true });
    await expect(fileButton).toBeVisible({ timeout: 10_000 });
    await fileButton.click();
    await expect(modal.getByText("# browser package")).toBeVisible({ timeout: 10_000 });

    await modal.getByTitle("删除 references/hello.md").click();
    const confirmDialog = page.locator('[role="dialog"]').filter({ hasText: "删除文件" });
    await expect(confirmDialog).toBeVisible();
    await confirmDialog.getByRole("button", { name: "确定" }).click();

    await expect(modal.getByText("暂无文件")).toBeVisible({ timeout: 10_000 });
    await page.keyboard.press("Escape");
    await expect(modal).not.toBeVisible({ timeout: 10_000 });

    const packageResponse = await request.get(`/api/agent-skills/${skill.id}/package`);
    expect(packageResponse.ok()).toBeTruthy();
    const tree = await packageResponse.json();
    expect(tree.files).toEqual([]);

    expect(pageErrors).toEqual([]);
  } finally {
    await request.delete(`/api/agent-skills/${skill.id}`).catch(() => undefined);
    await request.delete(`/api/sessions/${session.id}`).catch(() => undefined);
  }
});
