// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；合入 923 指定解析通道的能力判断与提示；编码规范：日志输出统一收口到 logger；下架 Docling 并将历史通道映射到 MinerU

import type { DocumentProcessor, ParsedContent } from "./types.js";
import { TextProcessor } from "./text-processor.js";
import { DocConverterProcessor } from "./doc-converter.js";
import { NativeTableProcessor } from "./native-table-processor.js";
import { ImageProcessor } from "./image-processor.js";
import { AudioProcessor } from "./audio-processor.js";
import { VideoProcessor } from "./video-processor.js";
import { MinerUProcessor } from "./mineru-processor.js";
import { PipelineOrchestrator } from "./pipeline-orchestrator.js";
import { getFileTypeCategory } from "./pipeline-strategies.js";
import { logWarn } from '../../utils/logger.js';


export class ProcessorFactory {
  private processors: DocumentProcessor[];
  private orchestrator: PipelineOrchestrator;
  private orchestratorInitialized = false;
  private static instance: ProcessorFactory | null = null;

  private constructor() {
    this.orchestrator = new PipelineOrchestrator();
    this.processors = [
      // Priority 1: Native Table — handles xlsx/xls/csv natively.
      new NativeTableProcessor(),
      // Priority 2: Video (not supported by MinerU)
      new VideoProcessor(),
      // Priority 3: Image — VLM description + MinerU OCR + EXIF + thumbnail.
      new ImageProcessor(),
      // Priority 4: Legacy office conversion via LibreOffice, then MinerU.
      new DocConverterProcessor(),
      // Priority 5: MinerU handles PDF, DOCX, PPTX, and image OCR.
      new MinerUProcessor(),
      // Priority 7: Audio fallback (ASR with speaker diarization)
      new AudioProcessor(),
      // Priority 8: Text formats not handled by the specialized processors.
      new TextProcessor(),
    ];
  }

  static getInstance(): ProcessorFactory {
    if (!ProcessorFactory.instance) {
      ProcessorFactory.instance = new ProcessorFactory();
    }
    return ProcessorFactory.instance;
  }

  getProcessor(fileType: string): DocumentProcessor {
    const processor = this.processors.find(p => p.canHandle(fileType));
    // Unknown extensions are treated as text to avoid invoking a heavy parser.
    return processor ?? this.processors.find(p => p instanceof TextProcessor) ?? this.processors[0];
  }

  async parse(filePath: string, fileType: string): Promise<ParsedContent> {
    const processor = this.getProcessor(fileType);
    return processor.parse(filePath);
  }

  /**
   * Parse with automatic pipeline selection via PipelineOrchestrator.
   * Spreadsheet types (xlsx/xls/csv) bypass the orchestrator and use NativeTableProcessor directly.
   * Falls back to the legacy processor chain for types the orchestrator doesn't cover.
   */
  async parseWithFallback(filePath: string, fileType: string, options?: Record<string, unknown>): Promise<ParsedContent> {
    const category = getFileTypeCategory(fileType);

    // Spreadsheet types always use NativeTableProcessor directly
    if (category === "spreadsheet") {
      const native = this.processors.find(p => p instanceof NativeTableProcessor);
      if (native) { return native.parse(filePath); }
    }

    // Video types use VideoProcessor directly (MinerU doesn't support video)
    if (category === "video") {
      const video = this.processors.find(p => p instanceof VideoProcessor);
      if (video) { return video.parse(filePath); }
    }

    // Image types use ImageProcessor directly (VLM + OCR + EXIF + thumbnail)
    // This bypasses PipelineOrchestrator for formats with dedicated processors.
    if (category === "image") {
      const image = this.processors.find(p => p instanceof ImageProcessor);
      if (image) { return image.parse(filePath, options); }
    }

    // Initialize orchestrator once (lazy)
    if (!this.orchestratorInitialized) {
      try {
        await this.orchestrator.initialize();
      } catch { /* use defaults */ }
      this.orchestratorInitialized = true;
    }

    // Use orchestrator for auto pipeline selection
    try {
      const result = await this.orchestrator.parse(filePath, fileType, options);
      if (result.success) { return result; }

      // If orchestrator failed, fall through to legacy chain
      logWarn(
        `[ProcessorFactory] PipelineOrchestrator failed for ${fileType}: ${result.error}, trying legacy fallback...`,
      );
    } catch (err) {
      logWarn(
        `[ProcessorFactory] PipelineOrchestrator threw for ${fileType}: ${err}, trying legacy fallback...`,
      );
    }

    // Legacy fallback: try each processor that can handle this file type
    const candidates = this.processors.filter(p => p.canHandle(fileType));
    let lastError: string | undefined;
    for (const processor of candidates) {
      try {
        const result = await processor.parse(filePath);
        if (result.success && result.text.trim().length > 0) {
          return result;
        }
        lastError = result.error ?? `${processor.getStepLabel()} returned empty content`;
      } catch (err) {
        lastError = err instanceof Error ? err.message : String(err);
      }
    }

    return {
      text: "",
      metadata: {},
      success: false,
      error: lastError ?? `All processors failed for file type: ${fileType}`,
    };
  }

  /**
   * Whether parseWithChannel(channel) can genuinely parse this fileType.
   * Mirrors the dispatch in parseWithChannel below; callers reject invalid
   * processor overrides before enqueuing work. auto is handled separately.
   */
  canParseWithChannel(fileType: string, channel: string): boolean {
    const handles = (ctor: abstract new (...args: never[]) => DocumentProcessor): boolean => {
      const p = this.processors.find((x) => x instanceof ctor);
      return !!p && p.canHandle(fileType);
    };
    switch (channel) {
      case 'vlm':
      case 'image-vlm':
      case 'image-ocr':
        return handles(ImageProcessor);
      case 'video-vlm':
      case 'video-asr':
        return handles(VideoProcessor);
      case 'asr':
        return handles(AudioProcessor);
      case 'mineru':
      case 'mineru-hybrid':
      case 'mineru-pipeline':
        return handles(MinerUProcessor);
      // Historical Docling channels are accepted as MinerU aliases.
      case 'docling':
      case 'docling-vlm':
        return handles(MinerUProcessor);
      case 'native':
        return handles(TextProcessor) || handles(NativeTableProcessor);
      default:
        return false;
    }
  }

  /**
   * All channels parseWithChannel supports for this fileType, excluding auto.
   */
  supportedChannels(fileType: string): string[] {
    const allChannels = [
      'vlm', 'image-ocr', 'video-vlm', 'video-asr', 'asr',
      'mineru', 'mineru-hybrid', 'mineru-pipeline',
      'docling', 'docling-vlm', 'native',
    ];
    return allChannels.filter((channel) => this.canParseWithChannel(fileType, channel));
  }

  /**
   * Parse with a specific processing channel (bypasses auto-detection).
   * channel: "auto" | "vlm" | "mineru" | "mineru-hybrid" | "mineru-pipeline" |
   *          "native" | "asr"; legacy "docling" and "docling-vlm" map to MinerU.
   */
  async parseWithChannel(filePath: string, fileType: string, channel: string, options?: Record<string, unknown>): Promise<ParsedContent> {
    if (channel === "auto") {
      return this.parseWithFallback(filePath, fileType, options);
    }

    // VLM / multimodal — route images through ImageProcessor (VLM + OCR + EXIF)
    if (channel === "vlm" || channel === "image-vlm") {
      const image = this.processors.find(p => p instanceof ImageProcessor);
      if (image && image.canHandle(fileType)) { return image.parse(filePath); }
      // For non-image types, fall through to other channels
    }

    const mineruBackendMap: Record<string, string> = {
      "mineru": "pipeline",
      "mineru-hybrid": "hybrid-auto-engine",
      "mineru-pipeline": "pipeline",
      // Legacy aliases keep historical reprocessing jobs runnable.
      "docling": "pipeline",
      "docling-vlm": "hybrid-auto-engine",
    };
    const mineruBackend = mineruBackendMap[channel];
    if (mineruBackend) {
      const mineru = this.processors.find(p => p instanceof MinerUProcessor);
      if (mineru) {
        return mineru.parse(filePath, { mineruBackend, ...(options ?? {}) });
      }
      return this.parseWithFallback(filePath, fileType);
    }

    // Map channel names to processor types
    const channelMap: Record<string, (p: DocumentProcessor) => boolean> = {
      native: (p) => p instanceof TextProcessor || p instanceof NativeTableProcessor,
      asr: (p) => p instanceof AudioProcessor,
    };

    const matcher = channelMap[channel];
    if (!matcher) {
      return this.parseWithFallback(filePath, fileType);
    }

    // Find the requested processor
    const processor = this.processors.find(p => matcher(p) && p.canHandle(fileType));
    if (!processor) {
      // Fall back to any processor matching the channel regardless of file type
      const anyProcessor = this.processors.find(p => matcher(p));
      if (anyProcessor) { return anyProcessor.parse(filePath); }
      return this.parseWithFallback(filePath, fileType);
    }

    return processor.parse(filePath);
  }
}
