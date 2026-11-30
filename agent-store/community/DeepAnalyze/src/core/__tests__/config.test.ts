// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it } from "vitest";
import { parseCronTenantIds } from "../config.js";

describe("cron tenant configuration", () => {
  it("defaults to the default tenant", () => {
    expect(parseCronTenantIds(undefined)).toEqual(["default-user"]);
  });

  it("normalizes tenant ids", () => {
    expect(parseCronTenantIds(" tenant-a , tenant-b ,, ")).toEqual([
      "tenant-a",
      "tenant-b",
    ]);
  });

  it("falls back to the default tenant when only empty values are provided", () => {
    expect(parseCronTenantIds(" , ,")).toEqual(["default-user"]);
  });
});
