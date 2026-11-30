// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it } from "vitest";
import { shouldUseLocalExecutionDataPlane } from "../execution-data-plane.js";

describe("execution data plane", () => {
  it("never enables TS execution writes in remote-only mode", () => {
    expect(shouldUseLocalExecutionDataPlane()).toBe(false);
    expect(shouldUseLocalExecutionDataPlane("local")).toBe(false);
  });

  it("stops TS execution writes in remote mode", () => {
    expect(shouldUseLocalExecutionDataPlane("remote")).toBe(false);
  });
});
