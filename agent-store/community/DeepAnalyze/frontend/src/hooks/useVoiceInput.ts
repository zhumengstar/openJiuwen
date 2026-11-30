// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze - useVoiceInput Hook
// Manages browser audio recording via MediaRecorder API and transcription.
// State machine: idle → recording → transcribing → idle
// =============================================================================

import { useState, useCallback, useRef } from "react";
import { api } from "../api/client";

type VoiceState = "idle" | "recording" | "transcribing";

interface RecordingSession {
  recorder: MediaRecorder;
  stream: MediaStream;
  chunks: Blob[];
}

function recorderOptions(): MediaRecorderOptions | undefined {
  const mimeType = ["audio/webm;codecs=opus", "audio/webm"].find((candidate) =>
    MediaRecorder.isTypeSupported(candidate),
  );
  return mimeType ? { mimeType } : undefined;
}

function releaseRecording(session: RecordingSession) {
  session.recorder.ondataavailable = null;
  session.recorder.onstop = null;
  session.stream.getTracks().forEach((track) => track.stop());
  session.chunks.length = 0;
}

function formatVoiceError(err: unknown): string {
  if (window.isSecureContext === false) {
    return "当前页面通过 HTTP 非安全连接访问，浏览器已禁用麦克风。请改用 HTTPS 或 localhost 访问后重试";
  }
  if (err instanceof DOMException) {
    if (err.name === "NotAllowedError" || err.name === "SecurityError") {
      return "麦克风权限被拒绝，请在浏览器地址栏权限设置中允许麦克风后重试";
    }
    if (err.name === "NotFoundError" || err.name === "DevicesNotFoundError") {
      return "未检测到可用的麦克风设备，请连接音频输入设备后重试";
    }
    if (err.name === "NotReadableError" || err.name === "TrackStartError") {
      return "麦克风被其他应用占用，请关闭占用程序后重试";
    }
    if (err.name === "OverconstrainedError") {
      return "当前麦克风无法满足录音约束，请检查默认输入设备";
    }
  }
  if (!navigator.mediaDevices || typeof navigator.mediaDevices.getUserMedia !== "function") {
    return "当前浏览器不支持麦克风录音，请使用支持 getUserMedia 的新版 Chrome、Edge 或其他浏览器";
  }
  return err instanceof Error ? `麦克风启动失败: ${err.message}` : "麦克风启动失败";
}

export function useVoiceInput() {
  const [state, setState] = useState<VoiceState>("idle");
  const [error, setError] = useState<string | null>(null);
  const sessionRef = useRef<RecordingSession | null>(null);

  const start = useCallback(async () => {
    setError(null);
    if (sessionRef.current?.recorder.state === "recording") {
      return;
    }

    let stream: MediaStream | null = null;
    try {
      stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      const session: RecordingSession = {
        recorder: new MediaRecorder(stream, recorderOptions()),
        stream,
        chunks: [],
      };
      sessionRef.current = session;

      session.recorder.ondataavailable = ({ data }) => {
        if (data.size > 0) {
          session.chunks.push(data);
        }
      };

      session.recorder.start(250);
      setState("recording");
    } catch (err) {
      if (stream) {
        stream.getTracks().forEach((track) => track.stop());
      }
      sessionRef.current = null;
      setError(formatVoiceError(err));
      setState("idle");
    }
  }, []);

  const stop = useCallback(async (): Promise<string | null> => {
    const session = sessionRef.current;
    if (!session || session.recorder.state !== "recording") {
      setState("idle");
      return null;
    }

    return new Promise<string | null>((resolve) => {
      session.recorder.onstop = async () => {
        const audio = new Blob(session.chunks, {
          type: session.recorder.mimeType || "audio/webm",
        });
        releaseRecording(session);
        sessionRef.current = null;

        if (audio.size === 0) {
          setState("idle");
          resolve(null);
          return;
        }

        setState("transcribing");
        try {
          const result = await api.transcribeAudio(audio);
          setState("idle");
          resolve(result.text || null);
        } catch (err) {
          setError(err instanceof Error ? `语音转写失败: ${err.message}` : "语音转写失败");
          setState("idle");
          resolve(null);
        }
      };

      session.recorder.stop();
    });
  }, []);

  const cancel = useCallback(() => {
    const session = sessionRef.current;
    sessionRef.current = null;
    if (session) {
      session.recorder.onstop = null;
      if (session.recorder.state === "recording") {
        session.recorder.stop();
      }
      releaseRecording(session);
    }
    setState("idle");
    setError(null);
  }, []);

  const clearError = useCallback(() => {
    setError(null);
  }, []);

  return { state, error, start, stop, cancel, clearError };
}
