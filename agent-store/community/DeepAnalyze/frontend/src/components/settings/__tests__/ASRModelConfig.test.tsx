import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { ASRModelConfig } from "../ASRModelConfig";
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

vi.mock("../ModuleCard", () => ({ ModuleCard: () => null }));

const asrProvider: ProviderConfig = {
  id: "qwen-asr",
  name: "Qwen ASR",
  type: "openai-compatible",
  endpoint: "https://example.invalid/v1",
  apiKey: "redacted",
  model: "Qwen/Qwen3-ASR-1.7B",
  maxTokens: 0,
  supportsToolUse: false,
  enabled: false,
  temperature: 0,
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
    <ASRModelConfig
      providers={overrides?.providers ?? [asrProvider]}
      defaults={overrides?.defaults ?? defaults}
      registry={[]}
      onSetDefault={vi.fn()}
      onSaveProvider={onSaveProvider}
    />,
  );
  return onSaveProvider;
}

describe("ASRModelConfig", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("saves the ASR role binding request with the provider configuration", async () => {
    const onSaveProvider = renderConfig();

    fireEvent.change(screen.getByRole("combobox"), { target: { value: asrProvider.id } });
    fireEvent.click(screen.getByRole("checkbox", { name: "启用" }));
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));

    await waitFor(() => expect(onSaveProvider).toHaveBeenCalledWith(
      { ...asrProvider, enabled: true },
      "audio_transcribe",
    ));
  });

  it("allows saving an enable-only change for the selected ASR provider", async () => {
    const onSaveProvider = renderConfig({
      defaults: { ...defaults, audio_transcribe: asrProvider.id },
    });

    fireEvent.click(screen.getByRole("checkbox", { name: "启用" }));
    expect(screen.getByRole("button", { name: "保存配置" })).toBeEnabled();
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));

    await waitFor(() => expect(onSaveProvider).toHaveBeenCalledWith(
      { ...asrProvider, enabled: true },
      "audio_transcribe",
    ));
  });

  it("does not report a successful first-time save while ASR is disabled", () => {
    const onSaveProvider = renderConfig();

    fireEvent.change(screen.getByRole("combobox"), { target: { value: asrProvider.id } });
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));

    expect(onSaveProvider).not.toHaveBeenCalled();
    expect(toastError).toHaveBeenCalledWith("首次保存 ASR 模型前，请先勾选“启用”");
  });

  it("does not force a disabled default provider to appear enabled", () => {
    renderConfig({ defaults: { ...defaults, audio_transcribe: asrProvider.id } });

    expect(screen.getByDisplayValue(asrProvider.model)).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "启用" })).not.toBeChecked();
  });

  it("hydrates the selected provider and survives an empty-default settings reload", () => {
    const configured = {
      ...asrProvider,
      enabled: true,
      temperature: 0.2,
      maxTokens: 128,
    };
    const onSaveProvider = vi.fn().mockResolvedValue(undefined);
    const view = render(
      <ASRModelConfig
        providers={[configured]}
        defaults={defaults}
        registry={[]}
        onSetDefault={vi.fn()}
        onSaveProvider={onSaveProvider}
      />,
    );

    fireEvent.change(screen.getByRole("combobox"), { target: { value: configured.id } });
    expect(screen.getByDisplayValue(configured.model)).toBeInTheDocument();
    expect(screen.getByDisplayValue("128")).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "启用" })).toBeChecked();
    expect(screen.getByRole("button", { name: "设为默认 ASR 模型" })).toBeInTheDocument();

    view.rerender(
      <ASRModelConfig
        providers={[{ ...configured }]}
        defaults={{ ...defaults }}
        registry={[]}
        onSetDefault={vi.fn()}
        onSaveProvider={onSaveProvider}
      />,
    );
    expect(screen.getByDisplayValue(configured.model)).toBeInTheDocument();
    expect(screen.getByRole("combobox")).toHaveValue(configured.id);
    expect(screen.getByRole("checkbox", { name: "启用" })).toBeChecked();
  });
});
