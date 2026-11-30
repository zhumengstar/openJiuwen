// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Vision verification types shared across provider implementations.
 */

export interface VisionExpectations {
  /** Text content the screenshot MUST contain (vision-extracted). */
  mustContain?: string[];
  /** Text content the screenshot MUST NOT contain. */
  shouldNotContain?: string[];
  /** Layout heuristic checks. */
  layoutCheck?: "vertical-center" | "horizontal-flow" | "sidebar" | "grid";
  /** Freeform color hints, e.g. "绿色状态点表示 online". */
  colorHints?: string[];
  /** Human-readable description for the vision prompt. */
  altText?: string;
}

export interface VerifyResult {
  passed: boolean;
  reasons: string[];
  rawResponse: string;
  provider: "glm-4v" | "claude" | "skeleton" | "disabled";
  durationMs: number;
}

/** Report written to vision-reports/<case>.json */
export interface VisionReport {
  name: string;
  expectations: VisionExpectations;
  result: VerifyResult;
  screenshotPath: string;
  timestamp: string;
}
