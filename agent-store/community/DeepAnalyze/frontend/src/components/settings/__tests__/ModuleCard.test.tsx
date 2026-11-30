// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { ModuleCard, MODULE_META } from '../ModuleCard';

// Mock API client
vi.mock('../../../api/client', () => ({
  api: {
    getModule: vi.fn(),
    installModule: vi.fn(),
    uninstallModule: vi.fn(),
    startModule: vi.fn(),
    stopModule: vi.fn(),
    updateModuleConfig: vi.fn(),
    detectGpu: vi.fn(),
  },
}));

import { api, type ModuleState } from '../../../api/client';

beforeEach(() => {
  vi.clearAllMocks();
  (api.detectGpu as ReturnType<typeof vi.fn>).mockResolvedValue({
    tier: 'high', hasNvidia: true, vramMB: 24576, deviceName: 'RTX 4090',
  });
  // Stub window.confirm to auto-accept
  window.confirm = vi.fn(() => true);
});

describe('ModuleCard', () => {
  it('renders not_installed state with install button', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'embedding', status: 'not_installed', mode: 'disabled',
        gpuRequired: false, processType: 'subprocess', configVersion: 0,
      },
    });
    render(<ModuleCard moduleId="embedding" />);
    await waitFor(() => expect(screen.queryByText(/嵌入模型/)).toBeInTheDocument());
    // Should show local/remote/disabled tabs
    expect(screen.getByText('本地部署')).toBeInTheDocument();
    expect(screen.getByText('远端 API')).toBeInTheDocument();
  });

  it('shows running badge when module is running', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'embedding', status: 'running', mode: 'local',
        gpuRequired: true, processType: 'subprocess',
        weightsPath: 'data/models/bge-m3', configVersion: 1,
      },
    });
    render(<ModuleCard moduleId="embedding" />);
    await waitFor(() => expect(screen.getByText('运行中')).toBeInTheDocument());
    expect(screen.getByText(/停止/)).toBeInTheDocument();
  });

  it('shows disabled badge when a legacy module row is running but disabled', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'running',
        mode: 'disabled',
        gpuRequired: false,
        processType: 'docker',
        configVersion: 1,
      },
    });
    render(<ModuleCard moduleId="mineru" />);
    expect(await screen.findByText('已禁用')).toBeInTheDocument();
    expect(screen.queryByText('运行中')).not.toBeInTheDocument();
  });

  it('calls installModule when install button clicked', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'embedding', status: 'not_installed', mode: 'local',
        gpuRequired: false, processType: 'subprocess', configVersion: 0,
      },
    });
    (api.installModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'embedding', status: 'installed', mode: 'local',
        gpuRequired: true, processType: 'subprocess', configVersion: 1,
      },
    });
    render(<ModuleCard moduleId="embedding" />);
    await waitFor(() => expect(screen.getByText('本地部署')).toBeInTheDocument());

    const installBtn = screen.getByRole('button', { name: /下载部署/ });
    fireEvent.click(installBtn);

    await waitFor(() => {
      expect(api.installModule).toHaveBeenCalledWith('embedding', { gpuRequired: true });
    });
  });

  it('shows remote config draft when MinerU endpoint is missing', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'not_installed',
        mode: 'disabled',
        gpuRequired: false,
        processType: 'docker',
        remoteEndpoint: null,
        remoteApiKey: null,
        configVersion: 0,
      },
    });
    (api.updateModuleConfig as ReturnType<typeof vi.fn>).mockResolvedValueOnce({
        module: {
          moduleId: 'mineru',
          status: 'running',
          mode: 'remote',
          gpuRequired: false,
          processType: 'docker',
          remoteEndpoint: 'http://mineru.example.com:8001',
          remoteApiKey: '',
          configVersion: 1,
        },
      });

    render(<ModuleCard moduleId="mineru" />);
    await waitFor(() => expect(screen.getByRole('button', { name: /外部 MinerU API/ })).toBeInTheDocument());

    fireEvent.click(screen.getByRole('button', { name: /^外部 MinerU API$/ }));
    expect(screen.getByRole('button', { name: /^外部 MinerU API$/ })).toHaveClass('active');
    expect(screen.queryByText('请先填写远端 Endpoint 后再启用远端 API')).not.toBeInTheDocument();
    expect(api.updateModuleConfig).not.toHaveBeenCalled();

    expect(await screen.findByLabelText(/Endpoint/)).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText(/Endpoint/), {
      target: { value: 'http://mineru.example.com:8001' },
    });
    fireEvent.click(screen.getByRole('button', { name: /保存并启用外部 MinerU API/ }));

    await waitFor(() => {
      expect(api.updateModuleConfig).toHaveBeenLastCalledWith('mineru', {
        remoteEndpoint: 'http://mineru.example.com:8001',
        remoteApiKey: '',
        mode: 'remote',
      });
    });
  });

  it('uses the bound provider for ASR remote mode without duplicate endpoint fields', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'asr', status: 'disabled', mode: 'disabled',
        gpuRequired: false, processType: 'subprocess', configVersion: 0,
      },
    });
    (api.updateModuleConfig as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'asr', status: 'installed', mode: 'remote',
        gpuRequired: false, processType: 'subprocess', configVersion: 1,
      },
    });

    render(<ModuleCard moduleId="asr" />);
    fireEvent.click(await screen.findByRole('button', { name: '远端 API' }));

    await waitFor(() => expect(api.updateModuleConfig).toHaveBeenCalledWith('asr', { mode: 'remote' }));
    expect(screen.queryByLabelText(/Endpoint/)).not.toBeInTheDocument();
    expect(screen.queryByLabelText(/API Key/)).not.toBeInTheDocument();
    expect(screen.getByText('远端 ASR 使用下方已绑定的 ASR Provider。')).toBeInTheDocument();
  });

  it('notifies parent after module mode changes', async () => {
    const onConfigChange = vi.fn();
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'installed',
        mode: 'remote',
        remoteEndpoint: 'http://mineru.example.com:8001',
        gpuRequired: false,
        processType: 'docker',
        configVersion: 1,
      },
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

    render(<ModuleCard moduleId="mineru" onConfigChange={onConfigChange} />);
    await waitFor(() => expect(screen.getByText('已就绪')).toBeInTheDocument());

    fireEvent.click(screen.getByRole('button', { name: '禁用' }));

    await waitFor(() => expect(onConfigChange).toHaveBeenCalled());
    expect(api.updateModuleConfig).toHaveBeenCalledWith('mineru', { mode: 'disabled' });
  });

  it('MODULE_META has entries for all runtime modules', () => {
    expect(Object.keys(MODULE_META).sort()).toEqual(['asr', 'embedding', 'mineru']);
  });

  it('renders an unknown module status without crashing', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'unavailable' as ModuleState['status'],
        mode: 'local',
        gpuRequired: false,
        processType: 'docker',
        configVersion: 1,
      },
    });

    render(<ModuleCard moduleId="mineru" />);

    expect(await screen.findByText('unavailable')).toBeInTheDocument();
  });

  it('renders the MinerU-specific local deployment label and image', async () => {
    (api.getModule as ReturnType<typeof vi.fn>).mockResolvedValue({
      module: {
        moduleId: 'mineru',
        status: 'not_installed',
        mode: 'local',
        gpuRequired: true,
        processType: 'docker',
        configVersion: 0,
      },
    });

    render(<ModuleCard moduleId="mineru" />);

    expect(await screen.findByRole('button', { name: /服务器内置 MinerU/ })).toBeInTheDocument();
    expect(screen.getByText('da/mineru:0.7.6-gpu')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /部署镜像/ })).toBeInTheDocument();
  });
});
