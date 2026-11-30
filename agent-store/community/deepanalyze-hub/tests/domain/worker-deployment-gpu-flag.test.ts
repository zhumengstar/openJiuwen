// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Tests for buildGpuFlag() — Docker `--gpus` flag construction.
//
// The GPU spec whitelist prevents shell injection when interpolating
// opts.gpus into `docker run` SSH commands. It MUST accept:
//   - "all" (string)
//   - Numeric indices: "0", "0,1,2"
//   - NVIDIA GPU UUIDs with hyphens: "device=GPU-12345678-90ab-cdef-..."
//   - Combinations: "device=GPU-a,GPU-b"
//
// It MUST reject anything that could break out of the `--gpus` argument
// (semicolons, pipes, backticks, $(), etc.), falling back to "all".
//
// Hyphens were missing from the original PR #57 regex, causing NVIDIA
// GPU UUIDs to silently fall back to "all". This test locks the fix.

import { describe, test, expect } from "bun:test";
import { buildGpuFlag } from "../../src/domain/worker-deployment";

describe("buildGpuFlag", () => {
  test("returns empty string when gpus is undefined or empty", () => {
    expect(buildGpuFlag(undefined)).toBe("");
    expect(buildGpuFlag("")).toBe("");
  });

  test("accepts 'all' literal", () => {
    expect(buildGpuFlag("all")).toBe("--gpus all");
  });

  test("accepts single numeric GPU index", () => {
    expect(buildGpuFlag("0")).toBe("--gpus 0");
    expect(buildGpuFlag("2")).toBe("--gpus 2");
  });

  test("accepts comma-separated GPU indices", () => {
    expect(buildGpuFlag("0,1,2")).toBe("--gpus 0,1,2");
    expect(buildGpuFlag("0, 1, 2")).toBe("--gpus 0, 1, 2");
  });

  test("accepts device= with numeric indices", () => {
    expect(buildGpuFlag("device=0,1,2")).toBe("--gpus device=0,1,2");
  });

  test("accepts device= with NVIDIA GPU UUID containing hyphens", () => {
    // NVIDIA GPU UUID format: GPU-xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx
    const uuid = "device=GPU-12345678-90ab-cdef-1234-567890abcdef";
    expect(buildGpuFlag(uuid)).toBe(`--gpus ${uuid}`);
  });

  test("accepts multiple device= GPU UUIDs separated by commas", () => {
    const multi = "device=GPU-11111111-2222-3333-4444-555555555555,GPU-66666666-7777-8888-9999-aaaaaaaaaaaa";
    expect(buildGpuFlag(multi)).toBe(`--gpus ${multi}`);
  });

  test("rejects shell injection via semicolon — falls back to 'all'", () => {
    expect(buildGpuFlag("all; rm -rf /")).toBe("--gpus all");
  });

  test("rejects shell injection via pipe — falls back to 'all'", () => {
    expect(buildGpuFlag("all | cat /etc/passwd")).toBe("--gpus all");
  });

  test("rejects command substitution $() — falls back to 'all'", () => {
    expect(buildGpuFlag("$(whoami)")).toBe("--gpus all");
  });

  test("rejects backticks — falls back to 'all'", () => {
    expect(buildGpuFlag("all`whoami`")).toBe("--gpus all");
  });

  test("rejects spaces outside comma separators — falls back to 'all'", () => {
    // "all " has trailing space which is not in the whitelist
    expect(buildGpuFlag("all ")).toBe("--gpus all");
  });

  test("rejects newline injection — falls back to 'all'", () => {
    expect(buildGpuFlag("all\n--privileged")).toBe("--gpus all");
    expect(buildGpuFlag("all\nrm -rf /")).toBe("--gpus all");
  });
});
