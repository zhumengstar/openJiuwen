// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { storage } from "./storage";

export const DEFAULT_UPLOAD_LIMIT_MB = 256;
export const MIN_UPLOAD_LIMIT_MB = 1;
export const MAX_UPLOAD_LIMIT_MB = 2048;

const STORAGE_KEY = "upload-limit-mb";

export function isValidUploadLimitMB(value: number): boolean {
  return Number.isInteger(value)
    && value >= MIN_UPLOAD_LIMIT_MB
    && value <= MAX_UPLOAD_LIMIT_MB;
}

export function getUploadLimitMB(): number {
  const saved = storage.get<unknown>(STORAGE_KEY, DEFAULT_UPLOAD_LIMIT_MB);
  const value = typeof saved === "number" ? saved : Number(saved);
  return isValidUploadLimitMB(value) ? value : DEFAULT_UPLOAD_LIMIT_MB;
}

export function setUploadLimitMB(value: number): void {
  if (!isValidUploadLimitMB(value)) {
    throw new RangeError(`Upload limit must be an integer between ${MIN_UPLOAD_LIMIT_MB} and ${MAX_UPLOAD_LIMIT_MB}MB`);
  }
  storage.set(STORAGE_KEY, value);
}
