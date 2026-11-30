// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

/**
 * Strip thinking-process / reasoning meta-commentary from model output.
 *
 * Universal (model-agnostic): some reasoning models (GLM-5.2, Qwen3.6-27B,
 * DeepSeek-R1, etc.) leak their chain-of-thought into the `content` field
 * when the API proxy doesn't separate `reasoning_content` from `content`.
 *
 * This function cleans that leakage using pattern matching — it does NOT
 * rely on model-specific parameters like /no_think or chat_template_kwargs
 * (those are model-specific hacks that break other providers).
 *
 * The correct architecture is to separate reasoning_content at the API
 * layer (see agent-runner.ts thinking_delta handling). This function is a
 * safety net for non-streaming paths where reasoning_content may be
 * concatenated into content.
 */

/**
 * Patterns that indicate the start of a thinking-process block.
 * The block extends to the next blank line (paragraph break).
 */
const THINKING_START_PATTERNS: RegExp[] = [
  // <think>...</think> tags (some models wrap reasoning in these)
  /<think[\s\S]*?<\/think>/g,

  // English: "Here's a thinking process:", "Let me analyze...", "Step 1: ..."
  /^\s*(here's|here is)\s+a\s+thinking\s+process\s*:?\s*/im,
  /^\s*let\s+me\s+(analyze|think|consider|start|begin)\b/im,

  // Chinese thinking-process intros
  /^(用户|我|首先|第一步|分析|这张图片|让我|好的|明白了|收到|嗯|好的吧)[，,。:、\s]*(希望|需要|来|从|仔细|先|开始|描述|分析|观察|理解|识别)/m,
  /^(好的|明白了|收到|嗯)[，,。]\s*/m,

  // Markdown-structured thinking: "1. **Analyze User Input:**"
  /^\d+\.\s+\*\*(analyze|analysis|step|first|let me|let's|understand|identify|observe)[^*]*\*\*/im,
];

/**
 * Strip thinking-process from model output content.
 * Returns only the actual content, with leading/trailing whitespace trimmed.
 */
export function stripThinkingProcess(content: string): string {
  if (!content || typeof content !== "string") { return content ?? ""; }

  let cleaned = content;

  // 1. Remove <think>...</think> blocks entirely
  cleaned = cleaned.replace(/<think[\s\S]*?<\/think>/gi, "").trim();
  if (!cleaned) { return ""; }

  // 2. Check if content starts with a thinking-process pattern
  // If so, find the paragraph break (double newline) that separates
  // thinking from actual content, and return only the content after it.
  for (const pattern of THINKING_START_PATTERNS) {
    pattern.lastIndex = 0; // reset regex state
    if (pattern.test(cleaned)) {
      // Find the first double-newline after the thinking block
      // The actual content typically follows after a blank line
      const dnlIdx = cleaned.indexOf("\n\n");
      if (dnlIdx > 0 && dnlIdx < 500) {
        const afterThinking = cleaned.slice(dnlIdx + 2).trimStart();
        // Make sure what follows isn't MORE thinking
        if (afterThinking && !THINKING_START_PATTERNS.some(p => p.test(afterThinking))) {
          cleaned = afterThinking;
          break;
        }
      }
      // If no double-newline found, try single newline after a short thinking line
      const firstNl = cleaned.indexOf("\n");
      if (firstNl > 0 && firstNl < 200) {
        const afterLine = cleaned.slice(firstNl + 1).trimStart();
        if (afterLine && !THINKING_START_PATTERNS.some(p => p.test(afterLine))) {
          cleaned = afterLine;
          break;
        }
      }
    }
  }

  return cleaned.trim();
}
