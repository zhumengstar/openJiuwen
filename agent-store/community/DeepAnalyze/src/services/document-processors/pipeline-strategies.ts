// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Docling 解析服务下架，文档解析主通道收敛到 MinerU

/**
 * Default pipeline strategies — determines which parser to use per file type.
 */

export interface PipelineEntry {
  pipeline: "mineru" | "native" | "asr" | "text" | "doc_converter" | "image" | "video";
  /** MinerU backend (only when pipeline === "mineru") */
  mineruBackend?: string;
  priority: number;
}

export interface PipelineStrategy {
  /** File type category or specific extension */
  fileType: string;
  pipelines: PipelineEntry[];
}

// ---------------------------------------------------------------------------
// Default strategies
// ---------------------------------------------------------------------------

export const DEFAULT_STRATEGIES: PipelineStrategy[] = [
  // PDF — MinerU only (backend controlled by mineru_config.defaultBackend,
  // which may be "hybrid-auto-engine" or "pipeline").
  // MinerU processor has its own internal hybrid→pipeline fallback, so we
  // don't need a separate "pipeline" entry here. This lets users switch
  // backends via settings API without code changes — critical on Ascend NPU
  // where hybrid-engine has a known "Device string must not be empty" bug
  // (Issue #143): without this, every PDF wastes a hybrid attempt before
  // falling back to pipeline.
  {
    fileType: "pdf",
    pipelines: [
      { pipeline: "mineru", priority: 1 },
    ],
  },
  // DOCX — MinerU Office
  {
    fileType: "docx",
    pipelines: [
      { pipeline: "mineru", mineruBackend: "pipeline", priority: 1 },
    ],
  },
  // PPTX — MinerU Office (better spatial ordering)
  {
    fileType: "pptx",
    pipelines: [
      { pipeline: "mineru", mineruBackend: "pipeline", priority: 1 },
    ],
  },
  // Images — VLM description plus MinerU OCR.
  {
    fileType: "image",
    pipelines: [
      { pipeline: "image", priority: 1 },
    ],
  },
  // Audio — Local ASR (uses Whisper with Simplified Chinese prompt).
  {
    fileType: "audio",
    pipelines: [
      { pipeline: "asr", priority: 1 },
    ],
  },
  // Video — Dedicated multimodal processor (MinerU does not support video).
  {
    fileType: "video",
    pipelines: [
      { pipeline: "video", priority: 1 },
    ],
  },
  // Spreadsheet — Native only (best for structured data)
  {
    fileType: "spreadsheet",
    pipelines: [
      { pipeline: "native", priority: 1 },
    ],
  },
  // Plain text — TextProcessor (trivial readFile + encoding detection).
  {
    fileType: "txt",
    pipelines: [
      { pipeline: "text", priority: 1 },
    ],
  },
  // Markup formats — TextProcessor.
  {
    fileType: "text",
    pipelines: [
      { pipeline: "text", priority: 1 },
    ],
  },
  // Legacy office formats (.doc, .ppt, .rtf, .odt) — LibreOffice conversion
  // to modern equivalent (.docx/.pptx), then MinerU.
  {
    fileType: "doc_legacy",
    pipelines: [
      { pipeline: "doc_converter", priority: 1 },
    ],
  },
];

// Map file extensions to strategy file type categories
const FILE_TYPE_CATEGORIES: Record<string, string> = {
  // PDF
  pdf: "pdf",
  // Office
  docx: "docx", pptx: "pptx", xlsx: "spreadsheet", xls: "spreadsheet",
  xlsm: "spreadsheet", csv: "spreadsheet",
  // Images — svg is XML text, routed to txt
  jpg: "image", jpeg: "image", png: "image", gif: "image",
  bmp: "image", tiff: "image", tif: "image", webp: "image",
  // Audio
  mp3: "audio", wav: "audio", flac: "audio", m4a: "audio",
  aac: "audio", ogg: "audio",
  // Video
  mp4: "video", avi: "video", mov: "video", mkv: "video", webm: "video",
  // Plain text — txt gets its own category (simple readFile + encoding detection)
  txt: "txt",
  // YAML/TOML/INI — plain text config files, same as txt
  yaml: "txt", yml: "txt", toml: "txt", ini: "txt",
  // SVG — XML text, read via TextProcessor
  svg: "txt",
  // Markup formats — TextProcessor
  md: "text", html: "text", htm: "text",
  latex: "text", tex: "text", json: "text", xml: "text",
  asciidoc: "text", adoc: "text", asc: "text",
  // Office legacy — need LibreOffice conversion before parsing
  doc: "doc_legacy", ppt: "doc_legacy", rtf: "doc_legacy", odt: "doc_legacy",
};

/**
 * Get the strategy category for a file extension.
 */
export function getFileTypeCategory(fileType: string): string {
  return FILE_TYPE_CATEGORIES[fileType] ?? "text";
}
