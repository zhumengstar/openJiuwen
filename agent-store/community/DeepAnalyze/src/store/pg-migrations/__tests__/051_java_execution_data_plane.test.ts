// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it } from "vitest";
import { migration } from "../051_java_execution_data_plane.js";

describe("051_java_execution_data_plane", () => {
  it("defines the Java execution data-plane schema", () => {
    expect(migration.version).toBe(51);
    expect(migration.name).toBe("java_execution_data_plane");
    expect(migration.sql).toContain("CREATE TABLE IF NOT EXISTS agent_todos");
    expect(migration.sql).toContain("ADD COLUMN IF NOT EXISTS a2a_task_id TEXT");
    expect(migration.sql).toContain("DROP CONSTRAINT IF EXISTS session_memory_session_id_fkey");
    expect(migration.sql).toContain("DROP CONSTRAINT IF EXISTS reports_session_id_fkey");
  });
});
