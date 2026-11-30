import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { VLMModelConfig } from "../VLMModelConfig";
import type { ProviderConfig, ProviderDefaults } from "../../../types/index";

const toastError = vi.hoisted(() => vi.fn());

type SaveProviderMock = ReturnType<typeof vi.fn<(
  provider: ProviderConfig,
  defaultRole?: keyof ProviderDefaults,
) => Promise<void>>>;

vi.mock("../../../api/client", () => ({
  api: {
    testProvider: vi.fn(),
  },
}));

vi.mock("../../../hooks/useToast", () => ({
  useToast: () => ({ success: vi.fn(), error: toastError }),
}));

const vlmProvider: ProviderConfig = {
  id: "dashscope-vlm",
  name: "DashScope-VLM",
  type: "openai-compatible",
  endpoint: "https://example.invalid/v1",
  apiKey: "redacted",
  model: "qwen3-vl-plus",
  maxTokens: 2048,
  supportsToolUse: false,
  enabled: false,
  temperature: 0.2,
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

function renderConfig(overrides?: {
  providers?: ProviderConfig[];
  defaults?: ProviderDefaults;
  onSaveProvider?: SaveProviderMock;
}) {
  const onSaveProvider = overrides?.onSaveProvider ?? vi.fn<(
    provider: ProviderConfig,
    defaultRole?: keyof ProviderDefaults,
  ) => Promise<void>>().mockResolvedValue(undefined);
  render(
    <VLMModelConfig
      providers={overrides?.providers ?? [vlmProvider]}
      defaults={overrides?.defaults ?? defaults}
      registry={[]}
      onSetDefault={vi.fn()}
      onSaveProvider={onSaveProvider}
    />,
  );
  return onSaveProvider;
}

describe("VLMModelConfig", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("loads the selected provider state and saves the VLM role binding request", async () => {
    const onSaveProvider = renderConfig();

    fireEvent.change(screen.getByRole("combobox"), { target: { value: vlmProvider.id } });

    expect(screen.getByDisplayValue(vlmProvider.model)).toBeInTheDocument();
    expect(screen.getByRole("spinbutton")).toHaveValue(vlmProvider.maxTokens);
    expect(screen.getByRole("checkbox", { name: "启用" })).not.toBeChecked();

    fireEvent.click(screen.getByRole("checkbox", { name: "启用" }));
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));

    await waitFor(() => expect(onSaveProvider).toHaveBeenCalledWith(
      { ...vlmProvider, enabled: true },
      "vlm",
    ));
  });

  it("does not force a disabled default provider to appear enabled", () => {
    renderConfig({ defaults: { ...defaults, vlm: vlmProvider.id } });

    expect(screen.getByDisplayValue(vlmProvider.model)).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "启用" })).not.toBeChecked();
  });

  it("does not report a successful first-time save while VLM is disabled", () => {
    const onSaveProvider = renderConfig();

    fireEvent.change(screen.getByRole("combobox"), { target: { value: vlmProvider.id } });
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));

    expect(onSaveProvider).not.toHaveBeenCalled();
    expect(toastError).toHaveBeenCalledWith("首次保存图像理解模型前，请先勾选“启用”");
  });
});
