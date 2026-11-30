import { describe, expect, it, vi, beforeEach } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MinerUConfig } from '../MinerUConfig';

vi.mock('../../../api/client', () => ({
  api: {
    getModule: vi.fn(),
    updateModuleConfig: vi.fn(),
    installModule: vi.fn(),
    uninstallModule: vi.fn(),
    startModule: vi.fn(),
    stopModule: vi.fn(),
    detectGpu: vi.fn(),
    getMinerUConfig: vi.fn(),
    checkMinerUStatus: vi.fn(),
    saveMinerUConfig: vi.fn(),
  },
}));

vi.mock('../../../hooks/useConfirm', () => ({
  useConfirm: () => vi.fn(async () => true),
}));

vi.mock('../../../hooks/useToast', () => ({
  useToast: () => ({
    info: vi.fn(),
    error: vi.fn(),
    success: vi.fn(),
    warning: vi.fn(),
  }),
}));

import { api } from '../../../api/client';

const remoteConfig = {
  mode: 'remote',
  apiUrl: 'http://mineru.example.com:8001',
  enabled: true,
};

const disabledConfig = {
  mode: 'disabled',
  apiUrl: '',
  enabled: false,
};

describe('MinerUConfig', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    window.confirm = vi.fn(() => true);
    (api.detectGpu as ReturnType<typeof vi.fn>).mockResolvedValue({
      tier: 'high',
      hasNvidia: true,
      vramMB: 24576,
      deviceName: 'RTX 4090',
    });
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'running',
        mode: 'remote',
        remoteEndpoint: 'http://mineru.example.com:8001',
        gpuRequired: false,
        processType: 'docker',
        configVersion: 1,
      },
    });
    (api.getMinerUConfig as ReturnType<typeof vi.fn>).mockResolvedValue(remoteConfig);
    (api.saveMinerUConfig as ReturnType<typeof vi.fn>).mockResolvedValue({
      success: true,
      config: remoteConfig,
    });
    (api.checkMinerUStatus as ReturnType<typeof vi.fn>).mockResolvedValue({
      connected: true,
      enabled: true,
      version: '3.4.5',
    });
    (api.updateModuleConfig as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'disabled',
        mode: 'disabled',
        gpuRequired: false,
        processType: 'docker',
        configVersion: 2,
      },
    });
  });

  it('refreshes advanced options immediately after disabling the module', async () => {
    (api.getMinerUConfig as ReturnType<typeof vi.fn>)
      .mockResolvedValueOnce(remoteConfig)
      .mockResolvedValueOnce(disabledConfig);

    render(<MinerUConfig />);

    expect(await screen.findByText(/已连接/)).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '禁用' }));

    await waitFor(() => expect(screen.getAllByText(/已禁用/).length).toBeGreaterThanOrEqual(3));
    expect(screen.getByText('默认后端')).toBeInTheDocument();
    expect(screen.queryByText(/已连接/)).not.toBeInTheDocument();
    expect(api.updateModuleConfig).toHaveBeenCalledWith('mineru', { mode: 'disabled' });
    expect(api.getMinerUConfig).toHaveBeenCalledTimes(2);
  });

  it('saves advanced options without rewriting deployment lifecycle fields', async () => {
    render(<MinerUConfig />);
    expect(await screen.findByText(/已连接/)).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));

    await waitFor(() => expect(api.saveMinerUConfig).toHaveBeenCalled());
    expect(api.saveMinerUConfig).toHaveBeenCalledWith({
      defaultBackend: 'hybrid-auto-engine',
      defaultLang: 'ch',
      formulaEnable: true,
      tableEnable: true,
      imageAnalysis: true,
      timeout: 300,
    });
  });

  it('recovers immediately after switching from disabled to a saved remote endpoint', async () => {
    (api.getModule as ReturnType<typeof vi.fn>)
      .mockResolvedValueOnce({
        module: {
          moduleId: 'mineru',
          status: 'disabled',
          mode: 'disabled',
          remoteEndpoint: null,
          remoteApiKey: null,
          gpuRequired: false,
          processType: 'docker',
          configVersion: 0,
        },
      })
      .mockResolvedValue({
        module: {
          moduleId: 'mineru',
          status: 'running',
          mode: 'remote',
          remoteEndpoint: 'http://mineru.example.com:8001',
          remoteApiKey: null,
          gpuRequired: false,
          processType: 'docker',
          configVersion: 1,
        },
      });
    (api.getMinerUConfig as ReturnType<typeof vi.fn>)
      .mockResolvedValueOnce(disabledConfig)
      .mockResolvedValue(remoteConfig);
    (api.updateModuleConfig as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'running',
        mode: 'remote',
        remoteEndpoint: 'http://mineru.example.com:8001',
        remoteApiKey: null,
        gpuRequired: false,
        processType: 'docker',
        configVersion: 1,
      },
    });

    render(<MinerUConfig />);

    fireEvent.click(screen.getByRole('button', { name: /^外部 MinerU API$/ }));
    fireEvent.change(screen.getByLabelText(/Endpoint/), {
      target: { value: 'http://mineru.example.com:8001' },
    });
    fireEvent.click(screen.getByRole('button', { name: /保存并启用外部 MinerU API/ }));

    expect(await screen.findByText(/已连接/)).toBeInTheDocument();
    expect(screen.queryByText(/请先填写远端 Endpoint 后再启用远端 API/)).not.toBeInTheDocument();
    expect(api.updateModuleConfig).toHaveBeenCalledWith('mineru', {
      remoteEndpoint: 'http://mineru.example.com:8001',
      remoteApiKey: '',
      mode: 'remote',
    });
  });
});
