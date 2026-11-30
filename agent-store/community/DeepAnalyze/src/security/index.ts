// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze - Security Module
// =============================================================================

export {
  detectSuspiciousPatterns,
  wrapExternalContent,
  unwrapExternalContent,
  hasBoundaryMarkers,
  type ExternalContentSource,
  type InjectionDetectionResult,
  type WrapOptions,
  type WrapResult,
} from "./prompt-injection.js";
