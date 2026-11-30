// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Docling 模块下架，模块注册表仅保留 embedding/asr/mineru

import pg from 'pg';

export const MODULE_IDS = ['embedding', 'asr', 'mineru'] as const;
export type ModuleId = (typeof MODULE_IDS)[number];

export type ModuleStatus = 'not_installed' | 'installing' | 'installed' | 'running' | 'error' | 'disabled';
export type ModuleMode = 'local' | 'remote' | 'disabled';
export type ProcessType = 'subprocess' | 'docker';
export type RemoteProtocol = 'openai' | 'mineru-rest';

export interface ModuleState {
  moduleId: ModuleId;
  status: ModuleStatus;
  mode: ModuleMode;
  weightsPath?: string | null;
  weightsSizeMb?: number | null;
  gpuRequired: boolean;
  processType: ProcessType;
  remoteEndpoint?: string | null;
  remoteApiKey?: string | null;
  remoteProtocol?: RemoteProtocol | null;
  /** Historical Docling column retained for reading legacy database rows. */
  vlmBackend?: string | null;
  lastError?: string | null;
  installedAt?: Date | null;
  startedAt?: Date | null;
  configVersion: number;
}

export class PgModuleStatesRepo {
  constructor(private pool: pg.Pool) {}

  async get(moduleId: string): Promise<ModuleState | null> {
    const { rows } = await this.pool.query(
      'SELECT * FROM module_states WHERE module_id = $1',
      [moduleId],
    );
    return rows[0] ? this.mapRow(rows[0]) : null;
  }

  async list(): Promise<ModuleState[]> {
    const { rows } = await this.pool.query('SELECT * FROM module_states ORDER BY module_id');
    return rows.map((r) => this.mapRow(r));
  }

  async upsert(state: Partial<ModuleState> & { moduleId: ModuleId }): Promise<ModuleState> {
    const {
      moduleId,
      status,
      mode,
      weightsPath,
      weightsSizeMb,
      gpuRequired,
      processType,
      remoteEndpoint,
      remoteApiKey,
      remoteProtocol,
      vlmBackend,
      lastError,
      installedAt,
      startedAt,
      configVersion,
    } = state;
    const statusVal = status ?? 'not_installed';
    const modeVal = mode ?? 'disabled';
    const providedFields = Object.entries({
      status,
      mode,
      weightsPath,
      weightsSizeMb,
      gpuRequired,
      processType,
      remoteEndpoint,
      remoteApiKey,
      remoteProtocol,
      vlmBackend,
      lastError,
      installedAt,
      startedAt,
      configVersion,
    }).filter(([, value]) => value !== undefined).map(([key]) => key);
    const columnByField: Record<string, string> = {
      status: 'status',
      mode: 'mode',
      weightsPath: 'weights_path',
      weightsSizeMb: 'weights_size_mb',
      gpuRequired: 'gpu_required',
      processType: 'process_type',
      remoteEndpoint: 'remote_endpoint',
      remoteApiKey: 'remote_api_key',
      remoteProtocol: 'remote_protocol',
      vlmBackend: 'vlm_backend',
      lastError: 'last_error',
      installedAt: 'installed_at',
      startedAt: 'started_at',
      configVersion: 'config_version',
    };
    const updateAssignments = providedFields.length > 0
      ? providedFields.map((field) => `${columnByField[field]} = EXCLUDED.${columnByField[field]}`).join(', ')
      : 'module_id = module_states.module_id';
    const { rows } = await this.pool.query(
      `INSERT INTO module_states (
        module_id, status, mode, weights_path, weights_size_mb, gpu_required,
        process_type, remote_endpoint, remote_api_key, remote_protocol,
        vlm_backend, last_error, installed_at, started_at, config_version
      ) VALUES (
        $1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15
      )
      ON CONFLICT (module_id) DO UPDATE SET
        ${updateAssignments}
      RETURNING *`,
      [
        moduleId, statusVal, modeVal, weightsPath ?? null, weightsSizeMb ?? null,
        gpuRequired ?? false, processType ?? 'subprocess', remoteEndpoint ?? null, remoteApiKey ?? null,
        remoteProtocol ?? null, vlmBackend ?? null, lastError ?? null,
        installedAt ?? null, startedAt ?? null, configVersion ?? 0,
      ],
    );
    return this.mapRow(rows[0]);
  }

  async disable(moduleId: ModuleId): Promise<ModuleState> {
    const { rows } = await this.pool.query(
      `INSERT INTO module_states (
        module_id, status, mode, started_at, last_error
      ) VALUES (
        $1, 'disabled', 'disabled', NULL, NULL
      )
      ON CONFLICT (module_id) DO UPDATE SET
        status = 'disabled',
        mode = 'disabled',
        remote_endpoint = NULL,
        remote_api_key = NULL,
        remote_protocol = NULL,
        started_at = NULL,
        last_error = NULL
      RETURNING *`,
      [moduleId],
    );
    return this.mapRow(rows[0]);
  }

  async delete(moduleId: ModuleId): Promise<boolean> {
    const { rowCount } = await this.pool.query(
      'DELETE FROM module_states WHERE module_id = $1',
      [moduleId],
    );
    return (rowCount ?? 0) > 0;
  }

  private mapRow(r: any): ModuleState {
    return {
      moduleId: r.module_id,
      status: r.status,
      mode: r.mode,
      weightsPath: r.weights_path,
      weightsSizeMb: r.weights_size_mb,
      gpuRequired: r.gpu_required,
      processType: r.process_type,
      remoteEndpoint: r.remote_endpoint,
      remoteApiKey: r.remote_api_key,
      remoteProtocol: r.remote_protocol,
      vlmBackend: r.vlm_backend,
      lastError: r.last_error,
      installedAt: r.installed_at,
      startedAt: r.started_at,
      configVersion: r.config_version,
    };
  }
}
