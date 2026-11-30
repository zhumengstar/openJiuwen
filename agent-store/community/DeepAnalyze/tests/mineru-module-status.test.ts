import { describe, expect, it } from 'vitest';
import { observeMinerULocalState } from '../src/server/routes/modules.ts';
import type { MinerULocalInfo } from '../src/server/mineru-local-manager.ts';
import type { ModuleState, ModuleStatus } from '../src/store/repos/module-states.ts';

const MODULE_STATUSES: ModuleStatus[] = [
  'not_installed',
  'installing',
  'installed',
  'running',
  'error',
  'disabled',
];

const LIVE_STATUSES: MinerULocalInfo['status'][] = [
  'running',
  'stopped',
  'unavailable',
  'error',
];

function moduleState(status: ModuleStatus): ModuleState {
  return {
    moduleId: 'mineru',
    status,
    mode: 'local',
    gpuRequired: false,
    processType: 'docker',
    configVersion: 1,
    startedAt: status === 'running' ? new Date('2026-10-27T00:00:00Z') : null,
  };
}

function liveState(
  status: MinerULocalInfo['status'],
  error?: string,
): MinerULocalInfo {
  return {
    status,
    port: 8001,
    healthUrl: 'http://127.0.0.1:8001/health',
    error,
  };
}

describe('observeMinerULocalState', () => {
  it('never returns a container-only status', () => {
    for (const stateStatus of MODULE_STATUSES) {
      for (const liveStatus of LIVE_STATUSES) {
        const observed = observeMinerULocalState(
          moduleState(stateStatus),
          liveState(liveStatus),
        );

        expect(MODULE_STATUSES).toContain(observed.status);
      }
    }
  });

  it('keeps installing while a start job is pending', () => {
    const state = moduleState('installing');

    expect(observeMinerULocalState(state, liveState('stopped')).status).toBe('installing');
    expect(observeMinerULocalState(state, liveState('unavailable')).status).toBe('installing');
  });

  it('keeps the stored state when Docker is unavailable', () => {
    const state = moduleState('not_installed');

    expect(observeMinerULocalState(state, liveState('unavailable'))).toBe(state);
  });

  it('downgrades stale running state to installed when the container is stopped', () => {
    const observed = observeMinerULocalState(moduleState('running'), liveState('stopped'));

    expect(observed.status).toBe('installed');
    expect(observed.startedAt).toBeNull();
  });

  it('maps a running container and health errors', () => {
    expect(observeMinerULocalState(moduleState('installed'), liveState('running')).status)
      .toBe('running');

    const errorState = observeMinerULocalState(
      moduleState('running'),
      liveState('error', 'health check failed'),
    );
    expect(errorState.status).toBe('error');
    expect(errorState.lastError).toBe('health check failed');
  });

  it('keeps the stored state when observation fails', () => {
    const state = moduleState('installed');

    expect(observeMinerULocalState(state, null)).toBe(state);
  });
});
