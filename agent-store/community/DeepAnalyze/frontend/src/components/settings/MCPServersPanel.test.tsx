import { render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { MCPServersPanel } from './MCPServersPanel';

const mocks = vi.hoisted(() => ({
  listMCPServers: vi.fn(),
  getMCPStatus: vi.fn(),
  addMCPServer: vi.fn(),
  connectMCPServer: vi.fn(),
  deleteMCPServer: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
}));

vi.mock('../../api/client', () => ({ api: mocks }));
vi.mock('../../hooks/useToast', () => ({ useToast: () => mocks }));

const server = {
  id: 'synthetic-mcp',
  name: 'Synthetic MCP',
  type: 'streamable-http' as const,
  url: 'http://mcp.internal/mcp',
  enabled: true,
};

describe('MCPServersPanel status reporting', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    mocks.listMCPServers.mockResolvedValue([server]);
  });

  it('describes a saved configuration as unverified until the next task', async () => {
    mocks.getMCPStatus.mockResolvedValue([{
      id: server.id,
      name: server.name,
      status: 'configured',
      toolCount: 0,
    }]);

    render(<MCPServersPanel />);

    expect(await screen.findByText('已保存（未验证连接，下次任务生效）')).toBeInTheDocument();
    expect(screen.queryByText('状态未知（查询失败）')).not.toBeInTheDocument();
  });

  it('does not misreport a failed status query as disconnected', async () => {
    mocks.getMCPStatus.mockRejectedValue(new Error('synthetic status outage'));

    render(<MCPServersPanel />);

    expect(await screen.findByText('状态未知（查询失败）')).toBeInTheDocument();
    expect(screen.getByText('状态查询失败：synthetic status outage')).toBeInTheDocument();
    expect(screen.getByText('Synthetic MCP')).toBeInTheDocument();
    expect(screen.queryByText('未连接')).not.toBeInTheDocument();
  });
});
