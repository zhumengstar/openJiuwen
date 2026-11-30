import { act, renderHook } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { api } from "../api/client";
import { useVoiceInput } from "./useVoiceInput";

vi.mock("../api/client", () => ({
  api: { transcribeAudio: vi.fn() },
}));

const track = { stop: vi.fn() };

class TestMediaRecorder {
  static isTypeSupported = vi.fn().mockReturnValue(true);
  static instances: TestMediaRecorder[] = [];

  state = "inactive";
  mimeType: string;
  ondataavailable: ((event: { data: Blob }) => void) | null = null;
  onstop: (() => void) | null = null;

  constructor(
    public stream: MediaStream,
    options?: MediaRecorderOptions,
  ) {
    this.mimeType = options?.mimeType || "audio/webm";
    TestMediaRecorder.instances.push(this);
  }

  start() {
    this.state = "recording";
  }

  stop() {
    this.state = "inactive";
    this.onstop?.();
  }

  emit(data: Blob) {
    this.ondataavailable?.({ data });
  }
}

describe("useVoiceInput", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    TestMediaRecorder.instances = [];
    Object.defineProperty(window, "isSecureContext", { configurable: true, value: true });
    Object.defineProperty(window, "MediaRecorder", {
      configurable: true,
      writable: true,
      value: TestMediaRecorder,
    });
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: {
        getUserMedia: vi.fn().mockResolvedValue({
          getTracks: () => [track],
        }),
      },
    });
  });

  it("transcribes a recording and releases the microphone", async () => {
    vi.mocked(api.transcribeAudio).mockResolvedValue({ text: "hello", language: "en" });
    const { result } = renderHook(() => useVoiceInput());

    await act(async () => result.current.start());
    const recorder = TestMediaRecorder.instances[0];
    recorder.emit(new Blob(["audio"], { type: recorder.mimeType }));

    let text: string | null = null;
    await act(async () => {
      text = await result.current.stop();
    });

    expect(text).toBe("hello");
    expect(api.transcribeAudio).toHaveBeenCalledWith(expect.any(Blob));
    expect(track.stop).toHaveBeenCalledTimes(1);
    expect(result.current.state).toBe("idle");
  });

  it("cancels without submitting audio", async () => {
    const { result } = renderHook(() => useVoiceInput());
    await act(async () => result.current.start());

    act(() => result.current.cancel());

    expect(track.stop).toHaveBeenCalledTimes(1);
    expect(api.transcribeAudio).not.toHaveBeenCalled();
    expect(result.current.state).toBe("idle");
    expect(result.current.error).toBeNull();
  });

  it("reports transcription failures and returns to idle", async () => {
    vi.mocked(api.transcribeAudio).mockRejectedValue(new Error("service unavailable"));
    const { result } = renderHook(() => useVoiceInput());
    await act(async () => result.current.start());
    const recorder = TestMediaRecorder.instances[0];
    recorder.emit(new Blob(["audio"], { type: recorder.mimeType }));

    let text: string | null = "unchanged";
    await act(async () => {
      text = await result.current.stop();
    });

    expect(text).toBeNull();
    expect(result.current.state).toBe("idle");
    expect(result.current.error).toBe("语音转写失败: service unavailable");
  });
});
