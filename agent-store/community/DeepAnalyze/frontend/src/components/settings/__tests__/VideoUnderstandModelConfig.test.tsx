import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { VideoUnderstandModelConfig } from "../VideoUnderstandModelConfig";
import type { ProviderConfig, ProviderDefaults } from "../../../types/index";

const toastError = vi.hoisted(() => vi.fn());

vi.mock("../../../api/client", () => ({ api: { testProvider: vi.fn() } }));
vi.mock("../../../hooks/useToast", () => ({
  useToast: () => ({ success: vi.fn(), error: toastError }),
}));

const provider: ProviderConfig = {
  id: "video-provider",
  name: "Video Provider",
  type: "openai-compatible",
  endpoint: "https://example.invalid/v1",
  apiKey: "redacted",
  model: "video-model",
  maxTokens: 256,
  supportsToolUse: false,
  enabled: true,
  temperature: 0.3,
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

function renderConfig(onSaveProvider = vi.fn().mockResolvedValue(undefined)) {
  render(
    <VideoUnderstandModelConfig
      providers={[provider]}
      defaults={defaults}
      registry={[]}
      onSetDefault={vi.fn()}
      onSaveProvider={onSaveProvider}
    />,
  );
  return onSaveProvider;
}

describe("VideoUnderstandModelConfig", () => {
  beforeEach(() => vi.clearAllMocks());

  it("hydrates the selected provider and binds the first default on save", async () => {
    const onSaveProvider = renderConfig();
    fireEvent.change(screen.getByRole("combobox"), { target: { value: provider.id } });

    expect(screen.getByDisplayValue(provider.model)).toBeInTheDocument();
    expect(screen.getByDisplayValue("256")).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "启用" })).toBeChecked();
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));

    await waitFor(() => expect(onSaveProvider).toHaveBeenCalledWith(
      provider,
      "video_understand",
    ));
  });

  it("requires enablement before the first default binding", () => {
    const onSaveProvider = renderConfig();
    fireEvent.change(screen.getByRole("combobox"), { target: { value: provider.id } });
    fireEvent.click(screen.getByRole("checkbox", { name: "启用" }));
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));

    expect(onSaveProvider).not.toHaveBeenCalled();
    expect(toastError).toHaveBeenCalledWith("首次保存视频理解模型前，请先勾选“启用”");
  });
});
