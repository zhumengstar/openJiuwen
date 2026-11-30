// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// bun:test shim — redirects to vitest for Node.js test execution
export { describe, test, it, expect, beforeEach, afterEach, beforeAll, afterAll, vi } from "vitest";
