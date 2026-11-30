// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { ImageRawData, AudioRawData, VideoRawData } from "./modality-types.js";

export interface ParsedContent {
  text: string;
  metadata: Record<string, unknown>;
  success: boolean;
  error?: string;
  /** Pipeline name used to produce this result (set by PipelineOrchestrator). */
  usedPipeline?: string;
  /** Raw structured data from processor (modality-specific). */
  raw?: Record<string, unknown> | ImageRawData | AudioRawData | VideoRawData;
  /** DocTags text representation. */
  doctags?: string;
  /** Markdown text representation (for L1_md pages). */
  markdown?: string;
  /** Document modality type. */
  modality?: 'document' | 'image' | 'audio' | 'video' | 'excel';
  /** Extracted tables, each as structured data string (CSV/HTML). */
  tables?: Array<{ data: string; page: number | null }>;
}

export interface DocumentProcessor {
  canHandle(fileType: string): boolean;
  parse(filePath: string, options?: Record<string, unknown>): Promise<ParsedContent>;
  getStepLabel(): string;
}
