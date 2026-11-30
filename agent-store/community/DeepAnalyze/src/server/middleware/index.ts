// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze - Middleware Barrel Export
// =============================================================================

export { errorHandler, safeJson, wrapHandler, HttpError, requireResource } from "./error-handler.js";
export { requestLogger } from "./request-logger.js";
export { authMiddleware, getAuthMode, _resetAuthModeCache, type AuthMode, type AuthUser } from "./auth.js";
