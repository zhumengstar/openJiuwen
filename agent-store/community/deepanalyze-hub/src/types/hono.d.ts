// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Hono type augmentation for authentication context.
 */

import "hono";
import type { SecurityMatch } from "../domain/security-gateway.js";

declare module "hono" {
  interface ContextVariableMap {
    workerId: string;
    userId: string;
    username: string;
    userPermissions: string[];
    userOrgId: string | null;
    isSuperAdmin: boolean;
    // Phase 4: Security Gateway context
    securityInputMatches: SecurityMatch[];
    securityInputAction: string;
    securitySanitizedBody: string;
    // Phase 4: MFA pending secret (between setup and verify)
    pendingMfaSecret: string;
    // API Key scope enforcement (set when X-API-Key auth is used; undefined for JWT)
    apiKeyScope?: string;
  }
}
