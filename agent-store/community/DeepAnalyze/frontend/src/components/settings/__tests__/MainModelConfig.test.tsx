import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MainModelConfig } from "../MainModelConfig";
import { api } from "../../../api/client";
import type { ProviderConfig, ProviderDefaults, ProviderSaveResult } from "../../../types/index";

const toast = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }));

vi.mock("../../../api/client", () => ({ api: { testProvider: vi.fn() } }));
vi.mock("../../../hooks/useToast", () => ({ useToast: () => toast }));

const providerA: ProviderConfig = {
  id: "provider-a",
  name: "Provider A",
  type: "openai-compatible",
  endpoint: "https://a.example/v1",
  apiKey: "key-a",
  model: "model-a",
  temperature: 0.2,
  maxTokens: 2048,
  supportsToolUse: true,
  enabled: true,
};

const providerB: ProviderConfig = {
  ...providerA,
  id: "provider-b",
  name: "Provider B",
  endpoint: "https://b.example/v1",
  model: "model-b",
  temperature: 0.7,
  maxTokens: 8192,
};

const defaults: ProviderDefaults = {
  main: providerA.id,
  summarizer: "",
  embedding: "",
  vlm: "",
  tts: "",
  image_gen: "",
  video_gen: "",
  music_gen: "",
  audio_transcribe: "",
  video_understand: "",
};

type SetDefaultMock = ReturnType<typeof vi.fn<(role: string, providerId: string) => void>>;
type SaveProviderMock = ReturnType<typeof vi.fn<(provider: ProviderConfig) => Promise<ProviderSaveResult>>>;

function renderConfig(overrides: {
  providers?: ProviderConfig[];
  defaults?: ProviderDefaults;
  onSetDefault?: SetDefaultMock;
  onSaveProvider?: SaveProviderMock;
} = {}) {
  const providers = overrides.providers ?? [providerA, providerB];
  const currentDefaults = overrides.defaults ?? defaults;
  const onSetDefault = overrides.onSetDefault ?? vi.fn<(role: string, providerId: string) => void>();
  const onSaveProvider = overrides.onSaveProvider ?? vi.fn<(provider: ProviderConfig) => Promise<ProviderSaveResult>>(async (provider) => ({
    success: true,
    provider,
    applied: true,
    activation: "applied",
  }));
  const view = render(
    <MainModelConfig
      providers={providers}
      defaults={currentDefaults}
      registry={[]}
      onSetDefault={onSetDefault}
      onSaveProvider={onSaveProvider}
    />,
  );
  return { ...view, providers, currentDefaults, onSetDefault, onSaveProvider };
}

describe("MainModelConfig", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.testProvider).mockResolvedValue({
      success: true,
      models: ["model-a"],
      testedModel: "model-a",
      verification: "chat_completion",
    });
  });

  it("loads the selected provider parameters and invalidates the previous test result", async () => {
    renderConfig();
    expect(await screen.findByDisplayValue("model-a")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "测试连接" }));
    expect(await screen.findByText(/连接成功，当前模型/)).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText("提供商"), { target: { value: providerB.id } });

    expect(screen.getByDisplayValue("model-b")).toBeInTheDocument();
    expect(screen.getByLabelText(/温度:/)).toHaveValue("0.7");
    expect(screen.getByLabelText("最大 Tokens")).toHaveValue(8192);
    expect(screen.queryByText(/连接成功，当前模型/)).not.toBeInTheDocument();
  });

  it("keeps B selected after saving and supports the full A-B-A default flow", async () => {
    const view = renderConfig();
    expect(await screen.findByDisplayValue("model-a")).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText("提供商"), { target: { value: providerB.id } });
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));
    await waitFor(() => expect(view.onSaveProvider).toHaveBeenCalledWith(providerB));

    view.rerender(
      <MainModelConfig
        providers={view.providers}
        defaults={defaults}
        registry={[]}
        onSetDefault={view.onSetDefault}
        onSaveProvider={view.onSaveProvider}
      />,
    );
    expect(screen.getByLabelText("提供商")).toHaveValue(providerB.id);
    expect(screen.getByDisplayValue("model-b")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "设为默认主模型" }));
    expect(view.onSetDefault).toHaveBeenLastCalledWith("main", providerB.id);

    const defaultsB = { ...defaults, main: providerB.id };
    view.rerender(
      <MainModelConfig
        providers={view.providers}
        defaults={defaultsB}
        registry={[]}
        onSetDefault={view.onSetDefault}
        onSaveProvider={view.onSaveProvider}
      />,
    );
    fireEvent.change(screen.getByLabelText("提供商"), { target: { value: providerA.id } });
    fireEvent.click(screen.getByRole("button", { name: "保存配置" }));
    await waitFor(() => expect(view.onSaveProvider).toHaveBeenCalledWith(providerA));
    fireEvent.click(screen.getByRole("button", { name: "设为默认主模型" }));
    expect(view.onSetDefault).toHaveBeenLastCalledWith("main", providerA.id);
  });

  it("saves the visible model before testing and displays model warnings", async () => {
    vi.mocked(api.testProvider).mockResolvedValue({
      success: true,
      models: ["model-b"],
      warning: '当前模型 "model-custom" 不在 /models 返回的模型列表中，请核对模型名称。',
    });
    const view = renderConfig();
    expect(await screen.findByDisplayValue("model-a")).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText("模型名称"), { target: { value: "model-custom" } });
    fireEvent.click(screen.getByRole("button", { name: "测试连接" }));

    expect(await screen.findByText(/端点可连接，但目标模型未验证/)).toBeInTheDocument();
    expect(view.onSaveProvider).toHaveBeenCalledWith({ ...providerA, model: "model-custom" });
    expect(api.testProvider).toHaveBeenCalledWith(providerA.id);
    expect(view.onSaveProvider.mock.invocationCallOrder[0]).toBeLessThan(
      vi.mocked(api.testProvider).mock.invocationCallOrder[0],
    );
  });

  it("does not turn a legacy model-list response into a green verification", async () => {
    vi.mocked(api.testProvider).mockResolvedValue({
      success: true,
      models: ["deepseek-ai/DeepSeek-V4.1-Flash", "MiniMaxAI/MiniMax-H3"],
    });
    renderConfig();
    expect(await screen.findByDisplayValue("model-a")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "测试连接" }));

    const warning = await screen.findByRole("alert");
    expect(warning).toHaveAttribute("data-status", "warning");
    expect(warning).toHaveTextContent("当前模型未完成实际调用验证");
    expect(screen.queryByText(/调用验证通过/)).not.toBeInTheDocument();
  });
});
