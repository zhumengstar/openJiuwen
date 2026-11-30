import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { FirstRunModuleWizard } from "./FirstRunModuleWizard";

const mocks = vi.hoisted(() => ({
  detectGpu: vi.fn(), updateModuleConfig: vi.fn(), installModule: vi.fn(),
}));
vi.mock("../../api/client", () => ({ api: mocks }));

describe("module presets after Docling retirement", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.detectGpu.mockResolvedValue({ tier: "none", hasNvidia: false, vramMB: 0 });
    mocks.updateModuleConfig.mockResolvedValue({});
    mocks.installModule.mockResolvedValue({});
  });

  it.each([0, 1, 2])("applies preset %s without retired modules and preserves module deployment modes", async index => {
    const onDone = vi.fn();
    render(<FirstRunModuleWizard onDone={onDone} />);
    await waitFor(() => expect(mocks.detectGpu).toHaveBeenCalledOnce());
    fireEvent.click(screen.getAllByRole("radio")[index]);
    fireEvent.click(screen.getByRole("button", { name: /预设/ }));
    await waitFor(() => expect(onDone).toHaveBeenCalledOnce());
    expect(mocks.updateModuleConfig.mock.calls.map(call => call[0])).toEqual(["embedding", "asr", "mineru"]);
    expect(mocks.installModule.mock.calls.map(call => call[0])).not.toContain("docling");
    expect(mocks.installModule.mock.calls.map(call => call[0])).not.toContain("paddleocr");
    expect(mocks.updateModuleConfig).toHaveBeenCalledWith("asr", { mode: "local" });
    expect(mocks.updateModuleConfig).toHaveBeenCalledWith("mineru", { mode: index === 2 ? "local" : "remote" });
  });
});
