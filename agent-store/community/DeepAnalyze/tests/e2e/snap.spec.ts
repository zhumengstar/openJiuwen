// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { test } from "@playwright/test";
import { openHub } from "./helpers/hubUi";
import { adminLogin, shot } from "./helpers/hubApi";

test("snapshot", async ({ page, request }) => {
  test.skip(!process.env.HUB_E2E, "Hub snapshot test requires the Hub server");
  const admin = await adminLogin(request);
  await openHub(page, admin.token!, "/");
  await page.waitForTimeout(500);
  await shot(page, "hub_now_dash", true);
  for (const p of ["/orgs", "/users", "/skills", "/sharings"]) {
    await page.goto("http://localhost:22000" + p);
    await page.waitForTimeout(500);
    await shot(page, `hub_now${p.replace("/", "_")}`, true);
  }
});
