import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { ModelsPanel } from "../ModelsPanel";
import { api } from "../../../api/client";
import type { ProviderConfig, ProviderDefaults } from "../../../types/index";

const toastError = vi.hoisted(() => vi.fn());
const toastSuccess = vi.hoisted(() => vi.fn());

vi.mock("../../../api/client", () => ({
  api: {
    saveProvider: vi.fn(),
    saveDefaults: vi.fn(),
  },
}));
vi.mock("../../../hooks/useToast", () => ({ useToast: () => ({ success: toastSuccess, error: toastError }) }));
vi.mock("../ModuleStatusBar", () => ({ ModuleStatusBar: () => null }));
vi.mock("../MainModelConfig", () => ({
  MainModelConfig: ({ providers, onSetDefault }: {
    providers: ProviderConfig[];
    onSetDefault: (role: string, providerId: string) => void;
  }) => (
    <>
      <div>Main configuration</div>
      <button onClick={() => onSetDefault("main", providers[0].id)}>Mock default main</button>
    </>
  ),
}));
vi.mock("../EmbeddingModelConfig", () => ({ EmbeddingModelConfig: () => null }));
vi.mock("../VLMModelConfig", () => ({
  VLMModelConfig: ({ providers, onSaveProvider, onSetDefault }: {
    providers: ProviderConfig[];
    onSaveProvider: (provider: ProviderConfig, role: keyof ProviderDefaults) => Promise<void>;
    onSetDefault: (role: string, providerId: string) => void;
  }) => (
    <>
      <button onClick={() => onSaveProvider(providers[0], "vlm")}>Mock save VLM</button>
      <button onClick={() => onSetDefault("vlm", providers[0].id)}>Mock default VLM</button>
    </>
  ),
}));
vi.mock("../ASRModelConfig", () => ({
  ASRModelConfig: ({ providers, onSaveProvider }: {
    providers: ProviderConfig[];
    onSaveProvider: (provider: ProviderConfig, role: keyof ProviderDefaults) => Promise<void>;
  }) => (
    <button onClick={() => onSaveProvider(providers[0], "audio_transcribe")}>Mock save ASR</button>
  ),
}));
vi.mock("../VideoUnderstandModelConfig", () => ({ VideoUnderstandModelConfig: () => null }));
vi.mock("../EnhancedModelsConfig", () => ({ EnhancedModelsConfig: () => null }));
vi.mock("../MinerUConfig", () => ({ MinerUConfig: () => <div>MinerU configuration</div> }));

const provider: ProviderConfig = {
  id: "dashscope-vlm",
  name: "DashScope-VLM",
  type: "openai-compatible",
  endpoint: "https://example.invalid/v1",
  apiKey: "redacted",
  model: "qwen3-vl-plus",
  maxTokens: 0,
  supportsToolUse: false,
  enabled: true,
  temperature: 0.5,
};

const defaults: ProviderDefaults = {
  main: "main-provider",
  summarizer: "",
  embedding: "local-bge-m3",
  vlm: "",
  tts: "",
  image_gen: "",
  video_gen: "",
  music_gen: "",
  audio_transcribe: "",
  video_understand: "",
};

describe("model product configuration", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.saveProvider).mockResolvedValue({ success: true, provider });
    vi.mocked(api.saveDefaults).mockResolvedValue({ success: true, defaults });
  });

  it("removes Docling configuration while retaining MinerU configuration", () => {
    render(<ModelsPanel providers={[]} settings={null} registry={[]} onSettingsChanged={vi.fn()} />);
    expect(screen.queryByRole("button", { name: "Docling" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "MinerU" }));
    expect(screen.getByText("MinerU configuration")).toBeInTheDocument();
  });

  it("binds the first enabled VLM provider before reloading settings", async () => {
    const onSettingsChanged = vi.fn().mockResolvedValue(undefined);
    render(
      <ModelsPanel
        providers={[provider]}
        settings={{ providers: [provider], defaults }}
        registry={[]}
        onSettingsChanged={onSettingsChanged}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "图像理解" }));
    fireEvent.click(screen.getByRole("button", { name: "Mock save VLM" }));

    await waitFor(() => expect(api.saveDefaults).toHaveBeenCalledWith({ vlm: provider.id }));
    expect(api.saveProvider).toHaveBeenCalledWith(provider);
    expect(onSettingsChanged).toHaveBeenCalledTimes(1);
    expect(vi.mocked(api.saveProvider).mock.invocationCallOrder[0]).toBeLessThan(
      vi.mocked(api.saveDefaults).mock.invocationCallOrder[0],
    );
    expect(vi.mocked(api.saveDefaults).mock.invocationCallOrder[0]).toBeLessThan(
      onSettingsChanged.mock.invocationCallOrder[0],
    );
  });

  it("does not replace an existing VLM default when editing another provider", async () => {
    const onSettingsChanged = vi.fn().mockResolvedValue(undefined);
    render(
      <ModelsPanel
        providers={[provider]}
        settings={{ providers: [provider], defaults: { ...defaults, vlm: "another-vlm" } }}
        registry={[]}
        onSettingsChanged={onSettingsChanged}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "图像理解" }));
    fireEvent.click(screen.getByRole("button", { name: "Mock save VLM" }));

    await waitFor(() => expect(onSettingsChanged).toHaveBeenCalledTimes(1));
    expect(api.saveProvider).toHaveBeenCalledWith(provider);
    expect(api.saveDefaults).not.toHaveBeenCalled();
  });

  it("binds the first enabled ASR provider before reloading settings", async () => {
    const onSettingsChanged = vi.fn().mockResolvedValue(undefined);
    render(
      <ModelsPanel
        providers={[provider]}
        settings={{ providers: [provider], defaults }}
        registry={[]}
        onSettingsChanged={onSettingsChanged}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "ASR" }));
    fireEvent.click(screen.getByRole("button", { name: "Mock save ASR" }));

    await waitFor(() => expect(api.saveDefaults).toHaveBeenCalledWith({
      audio_transcribe: provider.id,
    }));
    expect(api.saveProvider).toHaveBeenCalledWith(provider);
    expect(onSettingsChanged).toHaveBeenCalledTimes(1);
    expect(vi.mocked(api.saveProvider).mock.invocationCallOrder[0]).toBeLessThan(
      vi.mocked(api.saveDefaults).mock.invocationCallOrder[0],
    );
    expect(vi.mocked(api.saveDefaults).mock.invocationCallOrder[0]).toBeLessThan(
      onSettingsChanged.mock.invocationCallOrder[0],
    );
  });

  it("does not replace an existing ASR default when editing another provider", async () => {
    const onSettingsChanged = vi.fn().mockResolvedValue(undefined);
    render(
      <ModelsPanel
        providers={[provider]}
        settings={{ providers: [provider], defaults: { ...defaults, audio_transcribe: "another-asr" } }}
        registry={[]}
        onSettingsChanged={onSettingsChanged}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "ASR" }));
    fireEvent.click(screen.getByRole("button", { name: "Mock save ASR" }));

    await waitFor(() => expect(onSettingsChanged).toHaveBeenCalledTimes(1));
    expect(api.saveProvider).toHaveBeenCalledWith(provider);
    expect(api.saveDefaults).not.toHaveBeenCalled();
  });

  it("surfaces the server reason when default binding fails", async () => {
    vi.mocked(api.saveDefaults).mockRejectedValueOnce(
      new Error('API error: 400 {"success":false,"error":"Provider \\"dashscope-vlm\\" is disabled (cannot set as vlm)"}'),
    );
    render(
      <ModelsPanel
        providers={[provider]}
        settings={{ providers: [provider], defaults }}
        registry={[]}
        onSettingsChanged={vi.fn()}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "图像理解" }));
    fireEvent.click(screen.getByRole("button", { name: "Mock default VLM" }));

    await waitFor(() => expect(toastError).toHaveBeenCalledWith(
      'Provider "dashscope-vlm" is disabled (cannot set as vlm)',
    ));
  });

  it("does not report a default update as successful when runtime activation is pending", async () => {
    vi.mocked(api.saveDefaults).mockResolvedValueOnce({
      success: true,
      defaults,
      applied: false,
      activation: "pending",
      reason: "Java unavailable",
    });
    render(
      <ModelsPanel
        providers={[provider]}
        settings={{ providers: [provider], defaults }}
        registry={[]}
        onSettingsChanged={vi.fn()}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "Mock default main" }));

    await waitFor(() => expect(toastError).toHaveBeenCalledWith(
      "配置已保存，但执行引擎尚未应用新配置: Java unavailable",
    ));
    expect(toastSuccess).not.toHaveBeenCalledWith("默认模型已更新");
  });
});
