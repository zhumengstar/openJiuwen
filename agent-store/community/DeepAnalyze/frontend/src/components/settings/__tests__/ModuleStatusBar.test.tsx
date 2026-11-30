import { describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import { ModuleStatusBar } from '../ModuleStatusBar';

vi.mock('../../../api/client', () => ({
  api: {
    listModules: vi.fn(async () => ({
      modules: [{
        moduleId: 'mineru',
        status: 'unavailable',
        mode: 'local',
        gpuRequired: false,
        processType: 'docker',
        configVersion: 1,
      }],
    })),
  },
}));

describe('ModuleStatusBar', () => {
  it('renders an unknown status as its raw value', async () => {
    render(<ModuleStatusBar />);

    expect(await screen.findByText('unavailable')).toBeInTheDocument();
  });
});
