import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { PluginManager } from './PluginManager';
import type { PluginInfo } from '../../types/index';

const mocks = vi.hoisted(() => ({
  listPlugins: vi.fn(),
  discoverPlugins: vi.fn(),
  updatePluginConfig: vi.fn(),
  enablePlugin: vi.fn(),
  disablePlugin: vi.fn(),
  deletePlugin: vi.fn(),
  uploadPlugin: vi.fn(),
  confirm: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
}));

vi.mock('../../api/client', () => ({ api: mocks }));
vi.mock('../../hooks/useToast', () => ({ useToast: () => mocks }));
vi.mock('../../hooks/useConfirm', () => ({ useConfirm: () => mocks.confirm }));

function pluginFixture(overrides: Partial<PluginInfo> = {}): PluginInfo {
  return {
    id: 'judicial-analysis',
    name: '司法分析',
    version: '1.0.0',
    description: '证据链与案件分析',
    enabled: true,
    desiredEnabled: true,
    active: true,
    loaded: true,
    activationStatus: 'active',
    generation: 1,
    config: { threshold: 1 },
    toolNames: ['judicial_analysis'],
    agentTypes: [],
    loadedAt: '2026-11-09T00:00:00.000Z',
    updatedAt: '2026-11-17T01:02:03.000Z',
    ...overrides,
  };
}

function selectZip(file = new File(['zip'], 'uploaded-plugin.zip', { type: 'application/zip' })) {
  fireEvent.change(screen.getByLabelText('选择插件 ZIP'), { target: { files: [file] } });
  fireEvent.click(screen.getByRole('button', { name: '上传并安装' }));
  return file;
}

describe('PluginManager configuration', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    mocks.listPlugins.mockResolvedValue([pluginFixture()]);
    mocks.discoverPlugins.mockResolvedValue([]);
    mocks.updatePluginConfig.mockResolvedValue({
      pluginId: 'judicial-analysis',
      configUpdated: true,
      config: {},
    });
    mocks.enablePlugin.mockResolvedValue({
      pluginId: 'judicial-analysis',
      enabled: true,
      desiredEnabled: true,
      active: true,
      loaded: true,
      activationStatus: 'active',
      generation: 2,
      toolNames: ['judicial_analysis'],
    });
    mocks.disablePlugin.mockResolvedValue({
      pluginId: 'judicial-analysis',
      enabled: false,
      desiredEnabled: false,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
      generation: 2,
      toolNames: [],
    });
    mocks.uploadPlugin.mockResolvedValue({
      pluginId: 'uploaded-plugin',
      installed: true,
      desiredEnabled: true,
      active: true,
      loaded: true,
      activationStatus: 'active',
      generation: 2,
      toolNames: ['uploaded_plugin_echo'],
    });
    mocks.confirm.mockResolvedValue(true);
    mocks.deletePlugin.mockResolvedValue({
      pluginId: 'judicial-analysis',
      deleted: true,
      active: false,
      activationStatus: 'not_installed',
    });
  });

  it('reports Java activation only when the upload response confirms it', async () => {
    render(<PluginManager />);
    await screen.findByText('司法分析');
    const file = new File(['zip'], 'uploaded-plugin.zip', { type: 'application/zip' });

    expect(selectZip(file)).toBe(file);

    await waitFor(() => expect(mocks.uploadPlugin).toHaveBeenCalledWith(file));
    expect(mocks.success).toHaveBeenCalledWith(
      '插件 uploaded-plugin 已在 Java 执行引擎中安装并激活',
    );
    expect(mocks.success).not.toHaveBeenCalledWith(expect.stringContaining('技能对账'));
  });

  it('does not turn a legacy upload success into a Java activation claim', async () => {
    mocks.uploadPlugin.mockResolvedValue({ pluginId: 'uploaded-plugin', installed: true });
    render(<PluginManager />);
    await screen.findByText('司法分析');

    selectZip();

    await waitFor(() => expect(mocks.success).toHaveBeenCalledWith(
      '插件 uploaded-plugin 安装包已保存，Java 激活状态请刷新确认',
    ));
    expect(mocks.success).not.toHaveBeenCalledWith(expect.stringContaining('已安装并激活'));
  });

  it('surfaces an upload response that did not activate the plugin', async () => {
    mocks.uploadPlugin.mockResolvedValue({
      pluginId: 'uploaded-plugin',
      installed: true,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
    });
    render(<PluginManager />);
    await screen.findByText('司法分析');

    selectZip();

    await waitFor(() => expect(mocks.error).toHaveBeenCalledWith(
      '插件 uploaded-plugin 安装包已保存，但 Java 尚未激活',
    ));
  });

  it('accepts a ZIP dropped on the upload zone', async () => {
    render(<PluginManager />);
    await screen.findByText('司法分析');
    const file = new File(['zip'], 'dropped.zip', { type: 'application/zip' });

    fireEvent.drop(screen.getByRole('button', { name: '拖拽插件 ZIP 到这里，或点击选择文件' }), {
      dataTransfer: { files: [file] },
    });

    expect(screen.getByText('dropped.zip')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '上传并安装' }));
    await waitFor(() => expect(mocks.uploadPlugin).toHaveBeenCalledWith(file));
  });

  it('scans the shared plugin root from the panel header', async () => {
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByRole('button', { name: '扫描插件' }));

    await waitFor(() => expect(mocks.discoverPlugins).toHaveBeenCalledTimes(1));
  });

  it('edits and persists configuration without claiming Java activation', async () => {
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByRole('button', { name: '配置' }));
    const editor = screen.getByLabelText('配置 司法分析');
    expect((editor as HTMLTextAreaElement).value).toContain('"threshold": 1');

    fireEvent.change(editor, { target: { value: '{"threshold": 5}' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));

    await waitFor(() => expect(mocks.updatePluginConfig).toHaveBeenCalledWith(
      'judicial-analysis',
      { threshold: 5 },
    ));
    expect(mocks.success).toHaveBeenCalledWith(
      '司法分析 配置已保存，Java 运行状态以刷新结果为准',
    );
    expect(mocks.success).not.toHaveBeenCalledWith(expect.stringContaining('重新加载'));
  });

  it('rejects invalid JSON without calling the backend', async () => {
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByRole('button', { name: '配置' }));
    fireEvent.change(screen.getByLabelText('配置 司法分析'), { target: { value: '{invalid' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));

    expect(mocks.updatePluginConfig).not.toHaveBeenCalled();
    expect(mocks.error).toHaveBeenCalledWith('配置必须是合法 JSON');
  });

  it('uses the real Java delete result and refreshes the list', async () => {
    mocks.listPlugins
      .mockResolvedValueOnce([pluginFixture()])
      .mockResolvedValueOnce([]);
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByRole('button', { name: '删除' }));

    await waitFor(() => expect(mocks.confirm).toHaveBeenCalledWith(expect.objectContaining({
      title: '删除插件',
    })));
    await waitFor(() => expect(mocks.deletePlugin).toHaveBeenCalledWith('judicial-analysis'));
    await waitFor(() => expect(mocks.listPlugins).toHaveBeenCalledTimes(2));
    expect(mocks.success).toHaveBeenCalledWith('插件已从 Java 执行引擎删除');
  });

  it('does not claim Java deletion for a legacy TS-only response', async () => {
    mocks.deletePlugin.mockResolvedValue({
      pluginId: 'judicial-analysis',
      deleted: true,
      activation: 'pending_reload',
    });
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByRole('button', { name: '删除' }));

    await waitFor(() => expect(mocks.success).toHaveBeenCalledWith(
      'TS 侧插件已移除，Java 运行状态请刷新确认',
    ));
    expect(mocks.success).not.toHaveBeenCalledWith(expect.stringContaining('重新加载'));
  });

  it('shows the real disabled snapshot after toggle and refresh', async () => {
    const disabled = pluginFixture({
      enabled: false,
      desiredEnabled: false,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
      generation: 8,
      toolNames: [],
      updatedAt: '2026-11-17T02:03:04.000Z',
    });
    mocks.disablePlugin.mockResolvedValue({
      pluginId: disabled.id,
      enabled: false,
      desiredEnabled: false,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
      generation: 8,
      toolNames: [],
      updatedAt: disabled.updatedAt,
    });
    mocks.listPlugins
      .mockResolvedValueOnce([pluginFixture()])
      .mockResolvedValueOnce([disabled]);
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByLabelText('禁用 司法分析'));

    expect(await screen.findByText('配置期望：禁用')).toBeInTheDocument();
    expect(screen.getByText('Java 运行：未激活')).toBeInTheDocument();
    expect(screen.getByText('Java 插件包：未加载')).toBeInTheDocument();
    expect(screen.getByText('Java 运行代次：8')).toBeInTheDocument();
    expect(screen.getByText('Java 实际工具：无')).toBeInTheDocument();
    expect(mocks.success).toHaveBeenCalledWith('司法分析 已在 Java 执行引擎中禁用');
    await waitFor(() => expect(mocks.listPlugins).toHaveBeenCalledTimes(2));
    expect(screen.queryByText(/重新加载|重启后生效|下次任务/)).not.toBeInTheDocument();
  });

  it('reports a toggle mismatch instead of showing a success claim', async () => {
    const mismatch = pluginFixture({
      enabled: false,
      desiredEnabled: false,
      active: true,
      loaded: true,
      activationStatus: 'mismatch',
    });
    mocks.disablePlugin.mockResolvedValue({
      pluginId: mismatch.id,
      enabled: false,
      desiredEnabled: false,
      active: true,
      loaded: true,
      activationStatus: 'mismatch',
      toolNames: ['judicial_analysis'],
    });
    mocks.listPlugins
      .mockResolvedValueOnce([pluginFixture()])
      .mockResolvedValueOnce([mismatch]);
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByLabelText('禁用 司法分析'));

    expect(await screen.findByText('Java 运行：状态不一致')).toBeInTheDocument();
    expect(mocks.error).toHaveBeenCalledWith(
      '司法分析 配置已保存，但 Java 实际状态与配置期望不一致',
    );
    expect(mocks.success).not.toHaveBeenCalledWith(expect.stringContaining('已在 Java'));
  });

  it('does not hide an explicit mismatch when active happens to equal the desired state', async () => {
    const disabled = pluginFixture({
      enabled: false,
      desiredEnabled: false,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
      toolNames: [],
    });
    const mismatch = pluginFixture({
      activationStatus: 'mismatch',
    });
    mocks.listPlugins
      .mockResolvedValueOnce([disabled])
      .mockResolvedValueOnce([mismatch]);
    mocks.enablePlugin.mockResolvedValue({
      pluginId: mismatch.id,
      enabled: true,
      desiredEnabled: true,
      active: true,
      loaded: true,
      activationStatus: 'mismatch',
      toolNames: ['judicial_analysis'],
    });
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByLabelText('启用 司法分析'));

    expect(await screen.findByText('Java 运行：状态不一致')).toBeInTheDocument();
    expect(mocks.error).toHaveBeenCalledWith(
      '司法分析 配置已保存，但 Java 实际状态与配置期望不一致',
    );
    expect(mocks.success).not.toHaveBeenCalledWith(expect.stringContaining('已在 Java'));
  });

  it('keeps a pending toggle unconfirmed even when a stale active flag matches', async () => {
    const disabled = pluginFixture({
      enabled: false,
      desiredEnabled: false,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
      toolNames: [],
    });
    const pending = pluginFixture({ activationStatus: 'pending' });
    mocks.listPlugins
      .mockResolvedValueOnce([disabled])
      .mockResolvedValueOnce([pending]);
    mocks.enablePlugin.mockResolvedValue({
      pluginId: pending.id,
      enabled: true,
      desiredEnabled: true,
      active: true,
      loaded: true,
      activationStatus: 'pending',
      toolNames: ['judicial_analysis'],
    });
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByLabelText('启用 司法分析'));

    expect(await screen.findByText('Java 运行：待确认')).toBeInTheDocument();
    expect(mocks.success).toHaveBeenCalledWith(
      '司法分析 设置已保存，Java 运行状态请刷新确认',
    );
    expect(mocks.success).not.toHaveBeenCalledWith(expect.stringContaining('已在 Java'));
  });

  it('keeps a legacy toggle response unconfirmed after refresh', async () => {
    const refreshed = pluginFixture({
      enabled: false,
      desiredEnabled: false,
      active: undefined,
      loaded: undefined,
      activationStatus: 'pending_reload',
      generation: undefined,
      updatedAt: undefined,
    });
    mocks.listPlugins
      .mockResolvedValueOnce([pluginFixture()])
      .mockResolvedValueOnce([refreshed]);
    mocks.disablePlugin.mockResolvedValue({
      pluginId: refreshed.id,
      enabled: false,
      activation: 'pending_reload',
    });
    render(<PluginManager />);
    await screen.findByText('司法分析');

    fireEvent.click(screen.getByLabelText('禁用 司法分析'));

    expect(await screen.findByText('配置期望：禁用')).toBeInTheDocument();
    expect(screen.getByText('Java 运行：待确认')).toBeInTheDocument();
    expect(screen.getByText('Java 实际工具：不可确认')).toBeInTheDocument();
    expect(screen.queryByText('Java 运行：状态不一致')).not.toBeInTheDocument();
    expect(mocks.success).toHaveBeenCalledWith(
      '司法分析 设置已保存，Java 运行状态请刷新确认',
    );
  });

  it('loads the persisted Java snapshot when refresh is clicked', async () => {
    const refreshed = pluginFixture({
      enabled: false,
      desiredEnabled: false,
      active: false,
      loaded: false,
      activationStatus: 'inactive',
      generation: 12,
      toolNames: [],
    });
    mocks.listPlugins
      .mockResolvedValueOnce([pluginFixture()])
      .mockResolvedValueOnce([refreshed]);
    render(<PluginManager />);
    expect(await screen.findByText('Java 运行：已激活')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '刷新' }));

    expect(await screen.findByText('Java 运行：未激活')).toBeInTheDocument();
    expect(screen.getByText('Java 运行代次：12')).toBeInTheDocument();
    expect(screen.getByText('配置期望：禁用')).toBeInTheDocument();
    expect(mocks.listPlugins).toHaveBeenCalledTimes(2);
  });

  it('renders direct Java active state, actual tools, generation, and update time', async () => {
    mocks.listPlugins.mockResolvedValue([pluginFixture({
      generation: 4,
      toolNames: ['alpha', 'beta'],
      runtimeToolNames: ['alpha', 'beta'],
    })]);
    render(<PluginManager />);

    expect(await screen.findByText('配置期望：启用')).toBeInTheDocument();
    expect(screen.getByText('Java 运行：已激活')).toBeInTheDocument();
    expect(screen.getByText('Java 插件包：已加载')).toBeInTheDocument();
    expect(screen.getByText('Java 实际工具：alpha、beta')).toBeInTheDocument();
    expect(screen.getByText('Java 运行代次：4')).toBeInTheDocument();
    expect(screen.getByText(/^状态更新时间：/)).toBeInTheDocument();
    expect(screen.getByText('Java 已激活该插件，实际状态与配置期望一致。')).toBeInTheDocument();
  });

  it.each([
    {
      title: 'disabled but still active',
      overrides: {
        enabled: false,
        desiredEnabled: false,
        active: true,
        loaded: true,
        activationStatus: 'active',
      } as Partial<PluginInfo>,
      detail: 'Java 实际已激活，但配置期望为禁用；请刷新并检查执行引擎状态。',
    },
    {
      title: 'enabled but not active',
      overrides: {
        enabled: true,
        desiredEnabled: true,
        active: false,
        loaded: false,
        activationStatus: 'inactive',
        toolNames: [],
      } as Partial<PluginInfo>,
      detail: 'Java 实际未激活，但配置期望为启用；请检查插件包和执行引擎日志。',
    },
  ])('derives a readable mismatch when $title', async ({ overrides, detail }) => {
    mocks.listPlugins.mockResolvedValue([pluginFixture(overrides)]);
    render(<PluginManager />);

    expect(await screen.findByText('Java 运行：状态不一致')).toBeInTheDocument();
    expect(screen.getByText(detail)).toBeInTheDocument();
  });

  it.each(['pending', 'pending_reload'] as const)('makes %s explicitly unconfirmed', async (status) => {
    mocks.listPlugins.mockResolvedValue([pluginFixture({
      active: undefined,
      loaded: undefined,
      activationStatus: status,
      toolNames: [],
    })]);
    render(<PluginManager />);

    expect(await screen.findByText('Java 运行：待确认')).toBeInTheDocument();
    expect(screen.getByText(
      'Java 尚未确认最终运行状态，请稍后刷新；配置保存不代表已激活。',
    )).toBeInTheDocument();
    expect(screen.queryByText(/重新加载|重启后生效/)).not.toBeInTheDocument();
  });

  it('surfaces a failed Java activation and its diagnostic', async () => {
    mocks.listPlugins.mockResolvedValue([pluginFixture({
      active: false,
      loaded: false,
      activationStatus: 'failed',
      toolNames: [],
      runtimeError: 'PLUGIN_ACTIVATION_FAILED: node runtime unavailable',
    })]);
    render(<PluginManager />);

    expect(await screen.findByText('Java 运行：操作失败')).toBeInTheDocument();
    expect(screen.getByText(
      'Java 插件操作或激活失败，请根据错误信息检查执行引擎。',
    )).toBeInTheDocument();
    expect(screen.getByText('PLUGIN_ACTIVATION_FAILED: node runtime unavailable')).toBeInTheDocument();
    expect(screen.queryByText('Java 运行：未激活')).not.toBeInTheDocument();
  });

  it('does not promote legacy loaded or tool-intersection observations to Java truth', async () => {
    mocks.listPlugins.mockResolvedValue([pluginFixture({
      desiredEnabled: undefined,
      active: undefined,
      loaded: true,
      activationStatus: undefined,
      runtimeStatus: 'active',
      runtimeToolNames: ['judicial_analysis'],
    })]);
    render(<PluginManager />);

    expect(await screen.findByText('Java 运行：无法确认')).toBeInTheDocument();
    expect(screen.getByText('Java 实际工具：不可确认')).toBeInTheDocument();
    expect(screen.getByText(
      '未获取 Java 插件运行状态，不能根据配置、上传或对账结果推断已激活。',
    )).toBeInTheDocument();
    expect(screen.queryByText('Java 运行：已激活')).not.toBeInTheDocument();
  });
});
