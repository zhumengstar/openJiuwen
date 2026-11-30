// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// Stub: notebook.ts - Notebook types
export interface NotebookCell {
  cell_type: string
  source: string[]
  outputs?: unknown[]
  [key: string]: unknown
}

export interface Notebook {
  cells: NotebookCell[]
  metadata: Record<string, unknown>
  nbformat: number
}
