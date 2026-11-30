// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - Model Capability Dispatcher
// =============================================================================
// Routes non-chat API calls (TTS, image gen, video gen, music gen) to the
// correct provider based on settings configuration. Each capability type has
// its own API protocol which this dispatcher implements.
// =============================================================================

import { getRepos } from "../store/repos/index.js";
import type { ProviderConfig } from "../store/repos/index.js";
import { stripThinkingProcess } from "./strip-thinking.js";
import type { ModelRole } from "./provider.js";
import { resolveRegistryKey, PROVIDER_REGISTRY } from "./provider-registry.js";
import { withRetry } from "../utils/retry.js";
import { logInfo, logWarn } from '../utils/logger.js';


// ---------------------------------------------------------------------------
// Retryable predicate for capability-dispatcher errors
// ---------------------------------------------------------------------------

/**
 * Determine if an error from a capability API call is transient and worth
 * retrying. These errors are regular Error instances with HTTP status codes
 * or network keywords embedded in the message string.
 */
const isTransientApiError = (err: unknown): boolean => {
  if (err instanceof Error) {
    const msg = err.message;
    return /HTTP (429|500|502|503|504)/.test(msg) ||
           /timeout|ECONNREFUSED|ECONNRESET|fetch failed|rate.?limit|too many requests/i.test(msg);
  }
  return false;
};

// ---------------------------------------------------------------------------
// Result types
// ---------------------------------------------------------------------------

export interface TTSResult {
  /** Audio data as ArrayBuffer */
  audio: ArrayBuffer;
  /** MIME type (e.g. "audio/mp3") */
  contentType: string;
}

export interface ImageGenResult {
  /** Image data as ArrayBuffer */
  image: ArrayBuffer;
  /** MIME type (e.g. "image/png") */
  contentType: string;
}

export interface VideoGenResult {
  /** Video file URL or data */
  fileUrl?: string;
  video?: ArrayBuffer;
  contentType: string;
}

export interface MusicGenResult {
  /** Audio data as ArrayBuffer */
  audio: ArrayBuffer;
  /** MIME type (e.g. "audio/mp3") */
  contentType: string;
}

export interface TranscriptionResult {
  /** Transcribed text */
  text: string;
  /** Detected language */
  language?: string;
  /** Audio duration in seconds */
  duration?: number;
}

/** Runtime system capabilities derived from configured providers. */
export interface SystemCapabilities {
  text: boolean;
  vision: boolean;
  tts: boolean;
  audioTranscription: boolean;
  imageGeneration: boolean;
  videoGeneration: boolean;
  musicGeneration: boolean;
  embedding: boolean;
  webSearch: boolean;
}

export interface VisionAnalysisResult {
  /** Text description/analysis of the image */
  content: string;
}

// ---------------------------------------------------------------------------
// CapabilityDispatcher
// ---------------------------------------------------------------------------

export class ASRConfigurationError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "ASRConfigurationError";
  }
}

export class CapabilityDispatcher {
  /**
   * Check whether a provider is configured for the given role.
   */
  async hasProvider(role: ModelRole): Promise<boolean> {
    const provider = await this.resolveProvider(role);
    return provider !== null;
  }

  /**
   * Resolve a provider config for a given role by reading settings.
   */
  private async resolveProvider(role: ModelRole): Promise<ProviderConfig | null> {
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();
    const defaultId = settings.defaults[role as keyof typeof settings.defaults];
    if (!defaultId) { return null; }

    const provider = settings.providers.find(
      (p) => p.id === defaultId && p.enabled,
    );
    return provider ?? null;
  }

  /**
   * Detect system capabilities by inspecting configured providers.
   * For each capability, check if a provider is configured for the
   * corresponding role AND that provider's ProviderFeatures include it.
   */
  async getSystemCapabilities(): Promise<SystemCapabilities> {
    const repos = await getRepos();
    const settings = await repos.settings.getProviderSettings();

    // Build a map of role -> provider config
    const roleProviders: Partial<Record<string, ProviderConfig>> = {};
    for (const [role, providerId] of Object.entries(settings.defaults)) {
      if (!providerId) { continue; }
      const config = settings.providers.find(
        (p) => p.id === providerId && p.enabled,
      );
      if (config) {
        roleProviders[role] = config;
      }
    }

    // Check web search availability (env-based)
    const webSearch = !!(process.env.SEARCH_BACKEND === "serper"
      ? process.env.SERPER_API_KEY
      : true); // SearXNG default, always available if running

    // Derive capabilities from provider features
    const checkFeature = (
      role: string,
      feature: "chat" | "embeddings" | "tts" | "imageGeneration" | "videoGeneration" | "musicGeneration" | "audioTranscription" | "vision",
    ): boolean => {
      const config = roleProviders[role];
      if (!config) { return false; }
      const registryKey = resolveRegistryKey(config);
      if (!registryKey) { return true; } // Unknown provider — assume capable
      // A custom endpoint has no reliable static feature metadata. Explicitly
      // binding it to a role is the user's capability declaration.
      if (registryKey === "custom_openai") { return true; }
      const meta = PROVIDER_REGISTRY[registryKey];
      if (!meta) { return true; } // Unknown provider — assume capable
      return meta.features[feature];
    };

    return {
      text: !!roleProviders.main,
      vision: checkFeature("vlm", "vision"),
      tts: checkFeature("tts", "tts"),
      audioTranscription: checkFeature("audio_transcribe", "audioTranscription"),
      imageGeneration: checkFeature("image_gen", "imageGeneration"),
      videoGeneration: checkFeature("video_gen", "videoGeneration"),
      musicGeneration: checkFeature("music_gen", "musicGeneration"),
      embedding: !!roleProviders.embedding,
      webSearch,
    };
  }

  /** Detect the API protocol based on provider endpoint */
  private detectProtocol(provider: ProviderConfig): 'minimax' | 'openai' {
    const endpoint = provider.endpoint || '';
    if (endpoint.includes('minimax')) { return 'minimax'; }
    return 'openai';
  }

  // -----------------------------------------------------------------------
  // TTS (Text-to-Speech)
  // -----------------------------------------------------------------------

  /**
   * Generate speech from text using the configured TTS provider.
   * Supports MiniMax TTS API format and OpenAI-compatible /audio/speech.
   */
  async textToSpeech(
    text: string,
    options?: {
      voice?: string;
      speed?: number;
      model?: string;
    },
  ): Promise<TTSResult> {
    const provider = await this.resolveProvider("tts");
    if (!provider) { throw new Error("No TTS provider configured. Set the 'tts' role default."); }

    const protocol = this.detectProtocol(provider);
    const endpoint = provider.endpoint.replace(/\/+$/, "");
    const model = options?.model ?? provider.model;

    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (provider.apiKey) {
      headers["Authorization"] = `Bearer ${provider.apiKey}`;
    }

    if (protocol === 'minimax') {
      // MiniMax TTS API: POST /tts/text_to_speech
      return withRetry(async () => {
        const url = `${endpoint}/tts/text_to_speech`;
        const body = {
          model,
          text,
          voice: options?.voice ?? "male-qn-qingse",
          speed: options?.speed ?? 1.0,
          response_format: "mp3",
        };

        const resp = await fetch(url, {
          method: "POST",
          headers,
          body: JSON.stringify(body),
        });

        if (!resp.ok) {
          const errorText = await resp.text().catch(() => "unknown error");
          throw new Error(`TTS API returned HTTP ${resp.status}: ${errorText}`);
        }

        const audio = await resp.arrayBuffer();
        const contentType = resp.headers.get("content-type") ?? "audio/mp3";
        return { audio, contentType };
      }, { maxRetries: 3, baseDelayMs: 1000, isRetryable: isTransientApiError });
    }

    // OpenAI-compatible: POST /audio/speech
    return withRetry(async () => {
      const url = `${endpoint}/audio/speech`;
      const body = {
        model,
        input: text,
        voice: options?.voice ?? "alloy",
        speed: options?.speed ?? 1.0,
        response_format: "mp3",
      };

      const resp = await fetch(url, {
        method: "POST",
        headers,
        body: JSON.stringify(body),
      });

      if (!resp.ok) {
        const errorText = await resp.text().catch(() => "unknown error");
        throw new Error(`TTS API returned HTTP ${resp.status}: ${errorText}`);
      }

      const audio = await resp.arrayBuffer();
      const contentType = resp.headers.get("content-type") ?? "audio/mp3";
      return { audio, contentType };
    }, { maxRetries: 3, baseDelayMs: 1000, isRetryable: isTransientApiError });
  }

  // -----------------------------------------------------------------------
  // Image Generation
  // -----------------------------------------------------------------------

  /**
   * Generate an image from a text prompt using the configured image_gen provider.
   * Supports MiniMax and OpenAI-compatible image generation API formats.
   */
  async generateImage(
    prompt: string,
    options?: {
      model?: string;
      width?: number;
      height?: number;
    },
  ): Promise<ImageGenResult> {
    const provider = await this.resolveProvider("image_gen");
    if (!provider) { throw new Error("No image generation provider configured. Set the 'image_gen' role default."); }

    const protocol = this.detectProtocol(provider);
    const endpoint = provider.endpoint.replace(/\/+$/, "");
    const model = options?.model ?? provider.model;

    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (provider.apiKey) {
      headers["Authorization"] = `Bearer ${provider.apiKey}`;
    }

    let url: string;
    let body: Record<string, unknown>;

    if (protocol === 'minimax') {
      url = `${endpoint}/image/generation`;
      body = { model, prompt };
      if (options?.width) { body.width = options.width; }
      if (options?.height) { body.height = options.height; }
    } else {
      // OpenAI-compatible: POST /images/generations
      url = `${endpoint}/images/generations`;
      body = {
        model,
        prompt,
        n: 1,
        size: `${options?.width ?? 1024}x${options?.height ?? 1024}`,
        response_format: "b64_json",
      };
    }

    const resp = await fetch(url, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
    });

    if (!resp.ok) {
      const errorText = await resp.text().catch(() => "unknown error");
      throw new Error(`Image Gen API returned HTTP ${resp.status}: ${errorText}`);
    }

    const data = await resp.json() as { data?: Array<{ url?: string; b64_json?: string }> };

    if (data.data?.[0]?.url) {
      const imgResp = await fetch(data.data[0].url);
      const image = await imgResp.arrayBuffer();
      return { image, contentType: "image/png" };
    }

    if (data.data?.[0]?.b64_json) {
      const image = Uint8Array.from(atob(data.data[0].b64_json), (c) => c.charCodeAt(0)).buffer;
      return { image, contentType: "image/png" };
    }

    throw new Error("Image generation returned no data");
  }

  // -----------------------------------------------------------------------
  // Video Generation
  // -----------------------------------------------------------------------

  /**
   * Generate a video from a text prompt using the configured video_gen provider.
   * MiniMax video generation is asynchronous - this submits the task and polls
   * for completion.
   */
  async generateVideo(
    prompt: string,
    options?: {
      model?: string;
    },
  ): Promise<VideoGenResult> {
    const provider = await this.resolveProvider("video_gen");
    if (!provider) { throw new Error("No video generation provider configured. Set the 'video_gen' role default."); }

    const endpoint = provider.endpoint.replace(/\/+$/, "");
    const model = options?.model ?? provider.model;

    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (provider.apiKey) {
      headers["Authorization"] = `Bearer ${provider.apiKey}`;
    }

    // Step 1: Submit video generation task
    const submitUrl = `${endpoint}/video/generation`;
    const submitBody = { model, prompt };

    const submitResp = await fetch(submitUrl, {
      method: "POST",
      headers,
      body: JSON.stringify(submitBody),
    });

    if (!submitResp.ok) {
      const errorText = await submitResp.text().catch(() => "unknown error");
      throw new Error(`Video Gen submit returned HTTP ${submitResp.status}: ${errorText}`);
    }

    const submitData = await submitResp.json() as { task_id?: string; id?: string };
    const taskId = submitData.task_id ?? submitData.id;

    if (!taskId) { throw new Error("Video generation did not return a task ID"); }

    // Step 2: Poll for completion
    const pollUrl = `${endpoint}/video/generation/task`;
    const maxPolls = 120; // 10 minutes max at 5s intervals
    for (let i = 0; i < maxPolls; i++) {
      await new Promise((r) => setTimeout(r, 5000));

      const pollResp = await fetch(`${pollUrl}?task_id=${taskId}`, { headers });
      if (!pollResp.ok) { continue; }

      const pollData = await pollResp.json() as {
        status?: string;
        file?: { download_url?: string };
        output?: { download_url?: string };
      };

      if (pollData.status === "success" || pollData.status === "succeeded") {
        const downloadUrl = pollData.file?.download_url ?? pollData.output?.download_url;
        if (downloadUrl) {
          return { fileUrl: downloadUrl, contentType: "video/mp4" };
        }
      }

      if (pollData.status === "fail" || pollData.status === "failed") {
        throw new Error("Video generation task failed");
      }
    }

    throw new Error("Video generation timed out");
  }

  // -----------------------------------------------------------------------
  // Music Generation
  // -----------------------------------------------------------------------

  /**
   * Generate music from a text prompt using the configured music_gen provider.
   */
  async generateMusic(
    prompt: string,
    options?: {
      model?: string;
      duration?: number;
    },
  ): Promise<MusicGenResult> {
    const provider = await this.resolveProvider("music_gen");
    if (!provider) { throw new Error("No music generation provider configured. Set the 'music_gen' role default."); }

    const endpoint = provider.endpoint.replace(/\/+$/, "");
    const model = options?.model ?? provider.model;

    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (provider.apiKey) {
      headers["Authorization"] = `Bearer ${provider.apiKey}`;
    }

    // MiniMax Music Gen API: POST /music/generation
    const url = `${endpoint}/music/generation`;
    const body: Record<string, unknown> = {
      model,
      prompt,
    };
    if (options?.duration) { body.duration = options.duration; }

    const resp = await fetch(url, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
    });

    if (!resp.ok) {
      const errorText = await resp.text().catch(() => "unknown error");
      throw new Error(`Music Gen API returned HTTP ${resp.status}: ${errorText}`);
    }

    const data = await resp.json() as { data?: { audio_url?: string; audio?: string } };

    if (data.data?.audio_url) {
      const audioResp = await fetch(data.data.audio_url);
      const audio = await audioResp.arrayBuffer();
      return { audio, contentType: "audio/mp3" };
    }

    if (data.data?.audio) {
      // base64 encoded audio
      const audio = Uint8Array.from(atob(data.data.audio), (c) => c.charCodeAt(0)).buffer;
      return { audio, contentType: "audio/mp3" };
    }

    throw new Error("Music generation returned no audio data");
  }

  // -----------------------------------------------------------------------
  // Audio Transcription (ASR)
  // -----------------------------------------------------------------------

  /**
   * Transcribe audio to text.
   * Mode-driven dispatch via module_states:
   *   - disabled (or no row): error
   *   - local: must be status=running, then call local Whisper HTTP service
   *   - remote: call the configured audio_transcribe provider
   */
  async transcribeAudio(
    audioData: ArrayBuffer,
    filename: string,
    options?: {
      language?: string;
      model?: string;
    },
  ): Promise<{
    text: string;
    language?: string;
    duration?: number;
  }> {
    // Read the ASR module's effective mode from module_states (single source
    // of truth — replaces the old hardcoded local-first priority).
    const { getPool } = await import("../store/pg.ts");
    const { PgModuleStatesRepo } = await import("../store/repos/module-states.ts");
    const repo = new PgModuleStatesRepo(await getPool());
    const state = await repo.get("asr");

    const mode = state?.mode ?? "disabled";

    if (mode === "disabled" || !state) {
      throw new ASRConfigurationError("ASR module is disabled — configure it in Settings → Models → ASR");
    }

    if (mode === "local") {
      // Try the call first — do NOT block on a stale module_states.status.
      // The status column is a snapshot that can lag behind the actual service
      // state (e.g. supervisor marks running but probe hasn't caught up, or
      // Docker Compose mode where status is never transitioned). If the service
      // is genuinely down, the HTTP call fails and we include a status hint.
      try {
        const localResult = await this.transcribeViaLocalWhisper(audioData, filename, options);
        if (localResult !== null) { return localResult; }
        throw new Error("Local Whisper service returned no result");
      } catch (err) {
        const detail = err instanceof Error ? err.message : String(err);
        throw new Error(state.status !== "running"
          ? `ASR local service is ${state.status} (call failed: ${detail}) — start it in Settings`
          : `Local Whisper failed: ${detail}`);
      }
    }

    if (mode === "remote") {
      const provider = await this.resolveProvider("audio_transcribe");
      if (!provider) { throw new ASRConfigurationError("no remote ASR provider configured"); }

      // Dispatch based on ASR protocol (defaults to whisper for backward compat)
      // Protocol is determined by the provider's registryId or model name
      const protocol = this.resolveAsrProtocol(provider);

      if (protocol === "qwen-audio") {
        return await this.transcribeViaQwenAudio(provider, audioData, filename, options);
      }

      // Default: Whisper-compatible protocol
      return await this.transcribeViaWhisper(provider, audioData, filename, options);
    }

    throw new Error(`unsupported ASR mode: ${mode}`);
  }

  /**
   * Resolve ASR protocol from provider config.
   * Defaults to "whisper" for backward compatibility.
   * Detects qwen-audio from model name patterns.
   */
  private resolveAsrProtocol(provider: { model: string; endpoint: string }): string {
    const model = provider.model.toLowerCase();
    // Qwen-Audio models use chat completions API, not /audio/transcriptions
    if (model.includes("qwen-audio") || model.includes("qwen2-audio") || model.includes("qwen_audio")) {
      return "qwen-audio";
    }
    return "whisper";
  }

  /**
   * Transcribe via Whisper-compatible API (POST /audio/transcriptions).
   * Default protocol — works with OpenAI, Azure OpenAI Whisper, Groq, etc.
   */
  private async transcribeViaWhisper(
    provider: { endpoint: string; apiKey?: string; model: string },
    audioData: ArrayBuffer,
    filename: string,
    options?: { language?: string; model?: string },
  ): Promise<{ text: string; language?: string; duration?: number }> {
    const endpoint = provider.endpoint.replace(/\/+$/, "");
    const model = options?.model ?? provider.model;

    const buildFormData = (includeVerboseResponseFormat: boolean) => {
      const formData = new FormData();
      formData.append("file", new Blob([audioData]), filename);
      formData.append("model", model);
      if (includeVerboseResponseFormat) {
        formData.append("response_format", "verbose_json");
      }
      if (options?.language) { formData.append("language", options.language); }
      return formData;
    };

    const headers: Record<string, string> = {};
    if (provider.apiKey) { headers["Authorization"] = `Bearer ${provider.apiKey}`; }

    return withRetry(async () => {
      const resp = await fetch(`${endpoint}/audio/transcriptions`, {
        method: "POST", headers, body: buildFormData(true),
      });
      if (!resp.ok) {
        const errorText = await resp.text().catch(() => "unknown error");
        // Some Whisper-compatible services (e.g. SiliconFlow Qwen3-ASR)
        // implement the endpoint but reject the optional response_format field
        // with an empty 400 body. Retry once without the optional field rather
        // than classifying the whole provider as unreachable.
        if (resp.status === 400 && !errorText.trim()) {
          const retryResp = await fetch(`${endpoint}/audio/transcriptions`, {
            method: "POST", headers, body: buildFormData(false),
          });
          if (!retryResp.ok) {
            const retryText = await retryResp.text().catch(() => "unknown error");
            throw new Error(`Whisper ASR returned HTTP ${retryResp.status}: ${retryText}`);
          }
          const retryData = await retryResp.json() as { text?: string; language?: string; duration?: number };
          return { text: retryData.text ?? "", language: retryData.language, duration: retryData.duration };
        }
        throw new Error(`Whisper ASR returned HTTP ${resp.status}: ${errorText}`);
      }
      const data = await resp.json() as { text?: string; language?: string; duration?: number };
      return { text: data.text ?? "", language: data.language, duration: data.duration };
    }, { maxRetries: 3, baseDelayMs: 1000, isRetryable: isTransientApiError });
  }

  /**
   * Transcribe via Qwen-Audio chat completions API.
   * Qwen-Audio models use /v1/chat/completions with audio input as base64 content.
   * Supports long audio (>60s) via ffmpeg chunking: audio is split at silence
   * points into ≤60s segments, each transcribed separately, results concatenated.
   */
  private async transcribeViaQwenAudio(
    provider: { endpoint: string; apiKey?: string; model: string },
    audioData: ArrayBuffer,
    filename: string,
    options?: { language?: string; model?: string },
  ): Promise<{ text: string; language?: string; duration?: number }> {
    // Try to get audio duration via ffprobe to decide if chunking is needed
    let needsChunking = false;
    try {
      const { execFile } = await import("node:child_process");
      const { promisify } = await import("node:util");
      const execFileAsync = promisify(execFile);
      const fs = await import("node:fs/promises");
      const os = await import("node:os");
      const path = await import("node:path");

      // Write audio to temp file for ffprobe
      const tmpFile = path.join(os.tmpdir(), `asr_${Date.now()}_${filename}`);
      await fs.writeFile(tmpFile, new Uint8Array(audioData));

      try {
        const { stdout } = await execFileAsync("ffprobe", [
          "-v", "quiet", "-show_entries", "format=duration",
          "-of", "default=noprint_wrappers=1:nokey=1", tmpFile,
        ]);
        const duration = parseFloat(stdout.trim());
        if (!isNaN(duration) && duration > 60) {
          needsChunking = true;
          logInfo(`[ASR] Audio is ${duration.toFixed(1)}s, chunking needed (Qwen-Audio 80s limit)`);
        }
      } finally {
        await fs.unlink(tmpFile).catch(() => {});
      }
    } catch {
      // ffprobe not available — try single call, fall back to chunking on error
    }

    if (needsChunking) {
      return await this.transcribeQwenAudioChunked(provider, audioData, filename, options);
    }

    // Single call for short audio
    return await this.transcribeQwenAudioSingle(provider, audioData, filename, options);
  }

  /**
   * Single Qwen-Audio transcription call (for audio ≤60s).
   */
  private async transcribeQwenAudioSingle(
    provider: { endpoint: string; apiKey?: string; model: string },
    audioData: ArrayBuffer,
    filename: string,
    options?: { language?: string; model?: string },
  ): Promise<{ text: string; language?: string; duration?: number }> {
    const endpoint = provider.endpoint.replace(/\/+$/, "");
    const model = options?.model ?? provider.model;

    // Convert audio to base64
    const bytes = new Uint8Array(audioData);
    let base64Audio = "";
    for (let i = 0; i < bytes.length; i++) {
      base64Audio += String.fromCharCode(bytes[i]);
    }
    base64Audio = btoa(base64Audio);
    const audioUrl = `data:audio/${filename.endsWith(".wav") ? "wav" : "mp3"};base64,${base64Audio}`;

    const headers: Record<string, string> = { "Content-Type": "application/json" };
    if (provider.apiKey) { headers["Authorization"] = `Bearer ${provider.apiKey}`; }

    const prompt = options?.language === "zh"
      ? "请将这段音频转录为中文文字。只输出转录文本，不加任何解释。"
      : "Transcribe this audio to text. Output only the transcription.";

    return withRetry(async () => {
      const resp = await fetch(`${endpoint}/chat/completions`, {
        method: "POST",
        headers,
        body: JSON.stringify({
          model,
          messages: [{
            role: "user",
            content: [
              { type: "text", text: prompt },
              { type: "audio_url", audio_url: { url: audioUrl } },
            ],
          }],
        }),
      });

      if (!resp.ok) {
        const errorText = await resp.text().catch(() => "unknown error");
        // If encoder cache overflow, try chunking as fallback
        if (resp.status === 400 && errorText.includes("encoder cache size")) {
          logWarn("[ASR] Qwen-Audio encoder cache overflow, retrying with chunking");
          return await this.transcribeQwenAudioChunked(provider, audioData, filename, options);
        }
        throw new Error(`Qwen-Audio ASR returned HTTP ${resp.status}: ${errorText}`);
      }

      const data = await resp.json() as { choices?: Array<{ message?: { content?: string } }> };
      return { text: data.choices?.[0]?.message?.content ?? "", language: options?.language };
    }, { maxRetries: 3, baseDelayMs: 1000, isRetryable: isTransientApiError });
  }

  /**
   * Chunked Qwen-Audio transcription for long audio (>60s).
   * Splits audio at silence points into ≤60s segments using ffmpeg,
   * transcribes each segment, concatenates results.
   */
  private async transcribeQwenAudioChunked(
    provider: { endpoint: string; apiKey?: string; model: string },
    audioData: ArrayBuffer,
    filename: string,
    options?: { language?: string; model?: string },
  ): Promise<{ text: string; language?: string; duration?: number }> {
    const { execFile } = await import("node:child_process");
    const { promisify } = await import("node:util");
    const execFileAsync = promisify(execFile);
    const fs = await import("node:fs/promises");
    const os = await import("node:os");
    const path = await import("node:path");

    const tmpDir = path.join(os.tmpdir(), `asr_chunks_${Date.now()}`);
    await fs.mkdir(tmpDir, { recursive: true });
    const inputFile = path.join(tmpDir, filename);
    await fs.writeFile(inputFile, new Uint8Array(audioData));

    try {
      // Split audio into 60s segments at silence points
      // silencedetect finds silence, then we split at those points
      await execFileAsync("ffmpeg", [
        "-i", inputFile,
        "-f", "segment",
        "-segment_time", "55",  // Target 55s segments (safety margin under 60s)
        "-c", "copy",            // No re-encode for speed
        "-y",
        path.join(tmpDir, "chunk_%03d" + (filename.endsWith(".wav") ? ".wav" : ".mp3")),
      ]);

      // List chunk files
      const files = (await fs.readdir(tmpDir))
        .filter(f => f.startsWith("chunk_"))
        .sort();

      logInfo(`[ASR] Split into ${files.length} chunks`);

      // Transcribe each chunk sequentially
      let fullText = "";
      for (const chunkFile of files) {
        const chunkPath = path.join(tmpDir, chunkFile);
        const chunkData = await fs.readFile(chunkFile);
        logInfo(`[ASR] Transcribing chunk ${chunkFile} (${(chunkData.length / 1024).toFixed(0)}KB)`);

        try {
          const result = await this.transcribeQwenAudioSingle(
            provider,
            chunkData.buffer.slice(chunkData.byteOffset, chunkData.byteOffset + chunkData.byteLength),
            chunkFile,
            options,
          );
          if (result.text) {
            fullText += (fullText && !fullText.endsWith(" ") ? " " : "") + result.text.trim();
          }
        } catch (err) {
          // Single chunk failure doesn't abort the whole transcription
          logWarn(`[ASR] Chunk ${chunkFile} failed:`, err instanceof Error ? err.message : String(err));
        }
      }

      return { text: fullText, language: options?.language };
    } finally {
      // Clean up temp files
      await fs.rm(tmpDir, { recursive: true, force: true }).catch(() => {});
    }
  }

  /**
   * Try to transcribe audio via the local Whisper HTTP service.
   * Uses curl subprocess to bypass any proxy env vars that might interfere
   * with direct fetch() calls to localhost.
   * Returns null if local Whisper is unavailable.
   */
  private async transcribeViaLocalWhisper(
    audioData: ArrayBuffer,
    filename: string,
    options?: { language?: string; model?: string },
  ): Promise<{ text: string; language?: string; duration?: number } | null> {
    try {
      const { writeFile, unlink } = await import("node:fs/promises");
      const { join } = await import("node:path");
      const { tmpdir } = await import("node:os");
      const { execFile } = await import("node:child_process");

      // Write to temp file — use only extension to avoid filename corruption
      const ext = filename.includes(".") ? filename.split(".").pop() : "wav";
      const tmpPath = join(tmpdir(), `asr-${Date.now()}.${ext}`);
      await writeFile(tmpPath, new Uint8Array(audioData));

      const whisperPort = process.env.WHISPER_HTTP_PORT ?? "9877";
      const whisperHost = process.env.WHISPER_HOST ?? "127.0.0.1";
      const model = options?.model ?? "base";
      const curlArgs = [
        "-s", "--noproxy", "*", "--max-time", "30",
        "-X", "POST",
        `http://${whisperHost}:${whisperPort}/v1/audio/transcriptions`,
        "-F", `file=@${tmpPath}`,
        "-F", `model=${model}`,
      ];
      if (options?.language) {
        curlArgs.push("-F", `language=${options.language}`);
      }

      try {
        return await new Promise<{ text: string; language?: string; duration?: number } | null>((resolve) => {
          execFile("curl", curlArgs, { timeout: 35000 }, (err, stdout) => {
            if (err) {
              logWarn(`[ASR] curl error: ${err.message}`);
              resolve(null);
              return;
            }
            try {
              const data = JSON.parse(stdout);
              if (data.error) {
                logWarn(`[ASR] Whisper error: ${data.error}`);
                resolve(null);
              } else if (typeof data.text === "string") {
                resolve({ text: data.text ?? "", language: data.language, duration: data.duration });
              } else {
                resolve(null);
              }
            } catch {
              resolve(null);
            }
          });
        });
      } finally {
        await unlink(tmpPath).catch(() => {});
      }
    } catch (subErr) {
      logWarn("[ASR] Local Whisper failed:", subErr instanceof Error ? subErr.message : String(subErr));
      return null;
    }
  }

  // -----------------------------------------------------------------------
  // Vision / Image Understanding (VLM)
  // -----------------------------------------------------------------------

  /**
   * Analyze an image using the configured VLM provider.
   * For MiniMax: uses the /v1/coding_plan/vlm endpoint (Token Plan VLM API).
   * For OpenAI-compatible: uses /chat/completions with vision-format messages.
   */
  async analyzeImage(
    imageDataUrl: string,
    prompt: string,
    options?: {
      signal?: AbortSignal;
    },
  ): Promise<VisionAnalysisResult> {
    const provider = await this.resolveProvider("vlm");
    if (!provider) { throw new Error("No VLM provider configured. Set the 'vlm' role default."); }

    const protocol = this.detectProtocol(provider);
    const endpoint = provider.endpoint.replace(/\/+$/, "");

    // #221: If imageDataUrl is an external URL (not data: or local file),
    // download through proxy and convert to base64 data URI.
    // This prevents VLM API from failing DNS resolution in proxy environments.
    let effectiveImageUrl = imageDataUrl;
    if (imageDataUrl.startsWith("http://") || imageDataUrl.startsWith("https://")) {
      try {
        const { getWebProxyFetchOptions } = await import("../services/agent/web-proxy.js");
        const proxyOpts = getWebProxyFetchOptions(imageDataUrl);
        const imgResp = await fetch(imageDataUrl, {
          signal: AbortSignal.timeout(15_000),
          ...proxyOpts,
        });
        if (imgResp.ok) {
          const imgBuffer = await imgResp.arrayBuffer();
          // Buffer.from handles arbitrary sizes; btoa(String.fromCharCode(...))
          // stack-overflows around ~100KB (N1).
          const base64 = Buffer.from(imgBuffer).toString("base64");
          const contentType = imgResp.headers.get("content-type") || "image/png";
          effectiveImageUrl = `data:${contentType};base64,${base64}`;
        } else {
          // Non-2xx — do NOT fall back to the raw URL (B1). The raw URL will
          // fail DNS/proxy resolution in proxy environments, which is the
          // exact failure mode #221 was filed for. Surface the HTTP status so
          // the catch below can wrap it with the proxy/CA hint.
          throw new Error(`Image download returned HTTP ${imgResp.status} for ${imageDataUrl}`);
        }
      } catch (err) {
        // Download failed — do NOT fall back to the raw URL (it will fail in proxy
        // environments). Surface a clear error so the caller can handle it.
        const detail = err instanceof Error ? err.message : String(err);
        throw new Error(
          `Failed to download image through proxy: ${detail}. ` +
          `If behind an SSL-intercepting proxy, set DA_CA_CERT_PATH to the corporate CA PEM.`,
        );
      }
    }

    const headers: Record<string, string> = {
      "Content-Type": "application/json",
    };
    if (provider.apiKey) {
      headers["Authorization"] = `Bearer ${provider.apiKey}`;
    }

    if (protocol === 'minimax') {
      // MiniMax Token Plan VLM: POST /v1/coding_plan/vlm
      return withRetry(async () => {
        const url = `${endpoint}/coding_plan/vlm`;
        const body = {
          prompt,
          image_url: effectiveImageUrl,
        };

        const resp = await fetch(url, {
          method: "POST",
          headers,
          body: JSON.stringify(body),
          signal: options?.signal,
        });

        if (!resp.ok) {
          const errorText = await resp.text().catch(() => "unknown error");
          throw new Error(`MiniMax VLM API returned HTTP ${resp.status}: ${errorText}`);
        }

        const data = await resp.json() as {
          content?: string;
          base_resp?: { status_code: number; status_msg: string };
        };

        if (data.base_resp?.status_code !== undefined && data.base_resp.status_code !== 0) {
          throw new Error(`MiniMax VLM API error: ${data.base_resp.status_msg} (code ${data.base_resp.status_code})`);
        }

        return { content: data.content ?? "" };
      }, { maxRetries: 3, baseDelayMs: 1000, isRetryable: isTransientApiError, signal: options?.signal });
    }

    // OpenAI-compatible vision: POST /chat/completions with image_url content
    return withRetry(async () => {
      const url = `${endpoint}/chat/completions`;
      const body = {
        model: provider.model,
        messages: [
          {
            role: "user",
            content: [
              { type: "text", text: prompt },
              { type: "image_url", image_url: { url: effectiveImageUrl } },
            ],
          },
        ],
        max_tokens: 4096,
      };

      const resp = await fetch(url, {
        method: "POST",
        headers,
        body: JSON.stringify(body),
        signal: options?.signal,
      });

      if (!resp.ok) {
        const errorText = await resp.text().catch(() => "unknown error");
        throw new Error(`VLM API returned HTTP ${resp.status}: ${errorText}`);
      }

      const data = await resp.json() as {
        choices?: Array<{ message?: { content?: string; reasoning_content?: string } }>;
      };

      if (!data.choices?.[0]?.message?.content) {
        throw new Error("VLM API returned no content");
      }

      // Universal thinking-process cleanup: some reasoning models (GLM-5.2,
      // Qwen3.6-27B, DeepSeek-R1) leak chain-of-thought into content when the
      // API proxy concatenates reasoning_content into content. We strip it
      // model-agnostically — no /no_think or chat_template_kwargs hacks that
      // would break non-vllm providers.
      const rawContent = data.choices[0].message.content;
      const cleanedContent = stripThinkingProcess(rawContent);
      return { content: cleanedContent };
    }, { maxRetries: 3, baseDelayMs: 1000, isRetryable: isTransientApiError, signal: options?.signal });
  }
}
