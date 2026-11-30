import { beforeEach, describe, expect, it, vi } from "vitest";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MessageInput } from "./MessageInput";
import { api } from "../../api/client";

const chatState = vi.hoisted(() => ({
  isStreaming: false,
  currentSessionId: null as string | null,
  stopStreaming: vi.fn(),
  sendMessage: vi.fn(),
  injectMessage: vi.fn(),
  createSession: vi.fn(),
}));

vi.mock("../../store/chat", () => ({
  useChatStore: (selector: (state: typeof chatState) => unknown) => selector(chatState),
}));

vi.mock("../../hooks/useChatMedia.js", () => ({
  useChatMedia: () => ({
    pendingMedia: [],
    addFiles: vi.fn(),
    remove: vi.fn(),
    uploadAll: vi.fn(),
    clearDone: vi.fn(),
    hasPending: false,
  }),
}));

vi.mock("../../api/client", () => ({
  api: {
    listAgentSkills: vi.fn(),
    transcribeAudio: vi.fn(),
  },
}));

function mockMediaRecorder() {
  class TestMediaRecorder {
    static isTypeSupported = vi.fn().mockReturnValue(true);
    state = "inactive";
    mimeType = "audio/webm";
    ondataavailable: ((event: { data: Blob }) => void) | null = null;
    onstop: (() => void) | null = null;

    constructor(public stream: MediaStream, public options?: MediaRecorderOptions) {}

    start() {
      this.state = "recording";
      this.ondataavailable?.({ data: new Blob(["audio"], { type: this.mimeType }) });
    }

    stop() {
      this.state = "inactive";
      this.onstop?.();
    }
  }

  Object.defineProperty(window, "MediaRecorder", {
    configurable: true,
    writable: true,
    value: TestMediaRecorder,
  });
}

describe("MessageInput voice control", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    chatState.currentSessionId = null;
    Object.defineProperty(window, "isSecureContext", {
      configurable: true,
      value: true,
    });
    mockMediaRecorder();
    vi.mocked(api.listAgentSkills).mockResolvedValue([]);
  });

  it("identifies an insecure HTTP page instead of blaming browser support", async () => {
    Object.defineProperty(window, "isSecureContext", {
      configurable: true,
      value: false,
    });
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: undefined,
    });

    render(<MessageInput />);
    fireEvent.click(screen.getByTitle("语音输入"));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "当前页面通过 HTTP 非安全连接访问，浏览器已禁用麦克风。请改用 HTTPS 或 localhost 访问后重试",
    );
  });

  it("distinguishes a secure browser without getUserMedia support", async () => {
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: undefined,
    });

    render(<MessageInput />);
    fireEvent.click(screen.getByTitle("语音输入"));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "当前浏览器不支持麦克风录音，请使用支持 getUserMedia 的新版 Chrome、Edge 或其他浏览器",
    );
  });

  it("clears a microphone error when switching sessions", async () => {
    Object.defineProperty(window, "isSecureContext", {
      configurable: true,
      value: false,
    });
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: undefined,
    });
    chatState.currentSessionId = "session-a";
    const view = render(<MessageInput />);
    fireEvent.click(screen.getByTitle("语音输入"));
    await screen.findByRole("alert");

    act(() => {
      chatState.currentSessionId = "session-b";
    });
    view.rerender(<MessageInput />);

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("shows an actionable error when microphone permission is rejected", async () => {
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: {
        getUserMedia: vi.fn().mockRejectedValue(
          new DOMException("Permission denied", "NotAllowedError"),
        ),
      },
    });

    render(<MessageInput />);
    fireEvent.click(screen.getByTitle("语音输入"));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "麦克风权限被拒绝，请在浏览器地址栏权限设置中允许麦克风后重试",
    );
    expect(screen.getByTitle("语音输入")).toBeInTheDocument();
  });

  it("shows a device-specific message when no microphone is available", async () => {
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: {
        getUserMedia: vi.fn().mockRejectedValue(
          new DOMException("No input device", "NotFoundError"),
        ),
      },
    });

    render(<MessageInput />);
    fireEvent.click(screen.getByTitle("语音输入"));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "未检测到可用的麦克风设备，请连接音频输入设备后重试",
    );
  });

  it("still starts recording and appends the transcription result", async () => {
    const track = { stop: vi.fn() };
    const stream = { getTracks: () => [track] } as unknown as MediaStream;
    const getUserMedia = vi.fn().mockResolvedValue(stream);
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: { getUserMedia },
    });
    vi.mocked(api.transcribeAudio).mockResolvedValue({
      text: "The quick brown fox jumps over the lazy dog.",
      language: "English",
    });

    render(<MessageInput />);
    fireEvent.click(screen.getByTitle("语音输入"));
    await screen.findByTitle("停止录音");
    fireEvent.click(screen.getByTitle("停止录音"));

    await waitFor(() => {
      expect(screen.getByPlaceholderText(/Enter 发送/)).toHaveValue(
        "The quick brown fox jumps over the lazy dog.",
      );
    });
    expect(getUserMedia).toHaveBeenCalledWith({ audio: true });
    expect(api.transcribeAudio).toHaveBeenCalledTimes(1);
  });
});
