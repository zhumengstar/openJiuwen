// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：空值判断统一使用严格等值；为单语句分支补充花括号

import { randomUUID } from "node:crypto";
import pg from "pg";
import type {
  AgentSkillRepo,
  AgentSkill,
  NewAgentSkill,
  UpdateAgentSkill,
} from "./interfaces.js";
import { rlsQuery } from "./rls-query.js";

// Explicit tenant rows are private. Only NULL-owner builtin rows are shared.
// A private row (including inactive) shadows a shared row with the same name.
export class PgAgentSkillRepo implements AgentSkillRepo {
  constructor(private pool: pg.Pool, private tenantId?: string) {}

  /** 共享策略谓词片段；placeholder 形如 "$2"（索引由调用方按参数顺序追加）。 */
  private tenantPred(placeholder: string): string {
    return `(tenant_id = ${placeholder} OR (tenant_id IS NULL AND source = 'builtin'
      AND NOT EXISTS (SELECT 1 FROM agent_skills own WHERE own.tenant_id = ${placeholder}
        AND own.name = agent_skills.name)))`;
  }

  async create(data: NewAgentSkill): Promise<AgentSkill> {
    const id = data.id ?? randomUUID();
    const tools = data.tools ?? ["*"];
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      `INSERT INTO agent_skills (id, name, description, prompt, tools, model_role, is_active,
         anti_hallucination_level, test_scenarios, source, plugin_id, hub_slug, hub_url,
         triggers, requires, tags, install, homepage, version, author, emoji, package_dir,
         package_file_count, tenant_id)
       VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18, $19, $20, $21, $22, $23, $24)
       RETURNING *`,
      [
        id,
        data.name,
        data.description ?? "",
        data.prompt,
        tools,
        data.modelRole ?? "main",
        data.isActive !== false,
        data.antiHallucinationLevel ?? null,
        data.testScenarios ? JSON.stringify(data.testScenarios) : null,
        data.source ?? "manual",
        data.pluginId ?? null,
        data.hubSlug ?? null,
        data.hubUrl ?? null,
        data.triggers ?? null,
        data.requires ? JSON.stringify(data.requires) : null,
        data.tags ?? null,
        data.install ? JSON.stringify(data.install) : null,
        data.homepage ?? null,
        data.version ?? null,
        data.author ?? null,
        data.emoji ?? null,
        data.packageDir ?? null,
        data.packageFileCount ?? null,
        this.tenantId ?? (data.tenantId === null ? null : data.tenantId ?? "default-user"),
      ],
    );
    return this.mapRow(rows[0]);
  }

  async get(id: string): Promise<AgentSkill | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `SELECT * FROM agent_skills WHERE id = $1 AND ${this.tenantPred("$2")}`
        : "SELECT * FROM agent_skills WHERE id = $1",
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async getByName(name: string): Promise<AgentSkill | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `SELECT * FROM agent_skills WHERE name = $1 AND ${this.tenantPred("$2")} ORDER BY (tenant_id = $2) DESC NULLS LAST, created_at DESC LIMIT 1`
        : "SELECT * FROM agent_skills WHERE name = $1",
      this.tenantId ? [name, this.tenantId] : [name],
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async getByNameAndSource(name: string, source: string): Promise<AgentSkill | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `SELECT * FROM agent_skills WHERE name = $1 AND source = $2 AND ${this.tenantPred("$3")} ORDER BY (tenant_id = $3) DESC NULLS LAST, created_at DESC LIMIT 1`
        : "SELECT * FROM agent_skills WHERE name = $1 AND source = $2 ORDER BY (tenant_id IS NULL) DESC, created_at DESC LIMIT 1",
      this.tenantId ? [name, source, this.tenantId] : [name, source],
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async listBySource(source: string): Promise<AgentSkill[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `SELECT * FROM agent_skills WHERE source = $1 AND ${this.tenantPred("$2")} ORDER BY created_at DESC`
        : "SELECT * FROM agent_skills WHERE source = $1 ORDER BY created_at DESC",
      this.tenantId ? [source, this.tenantId] : [source],
    );
    return rows.map((r) => this.mapRow(r));
  }

  async listByName(name: string): Promise<AgentSkill[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `SELECT * FROM agent_skills WHERE name = $1 AND ${this.tenantPred("$2")} ORDER BY source ASC, created_at DESC`
        : "SELECT * FROM agent_skills WHERE name = $1 ORDER BY source ASC, created_at DESC",
      this.tenantId ? [name, this.tenantId] : [name],
    );
    return rows.map((r) => this.mapRow(r));
  }

  async list(): Promise<AgentSkill[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `SELECT * FROM agent_skills WHERE ${this.tenantPred("$1")} ORDER BY created_at DESC`
        : "SELECT * FROM agent_skills ORDER BY created_at DESC",
      this.tenantId ? [this.tenantId] : [],
    );
    return rows.map((r) => this.mapRow(r));
  }

  async listActive(): Promise<AgentSkill[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `SELECT * FROM agent_skills WHERE is_active = true AND ${this.tenantPred("$1")} ORDER BY created_at DESC`
        : "SELECT * FROM agent_skills WHERE is_active = true ORDER BY created_at DESC",
      this.tenantId ? [this.tenantId] : [],
    );
    return rows.map((r) => this.mapRow(r));
  }

  async update(id: string, data: UpdateAgentSkill): Promise<AgentSkill | undefined> {
    const sets: string[] = [];
    const params: unknown[] = [];
    let idx = 1;

    if (data.name !== undefined) { sets.push(`name = $${idx++}`); params.push(data.name); }
    if (data.description !== undefined) { sets.push(`description = $${idx++}`); params.push(data.description); }
    if (data.prompt !== undefined) { sets.push(`prompt = $${idx++}`); params.push(data.prompt); }
    if (data.tools !== undefined) { sets.push(`tools = $${idx++}`); params.push(data.tools); }
    if (data.modelRole !== undefined) { sets.push(`model_role = $${idx++}`); params.push(data.modelRole); }
    if (data.isActive !== undefined) { sets.push(`is_active = $${idx++}`); params.push(data.isActive); }
    if (data.antiHallucinationLevel !== undefined) { sets.push(`anti_hallucination_level = $${idx++}`); params.push(data.antiHallucinationLevel); }
    if (data.testScenarios !== undefined) { sets.push(`test_scenarios = $${idx++}`); params.push(JSON.stringify(data.testScenarios)); }
    if (data.source !== undefined) { sets.push(`source = $${idx++}`); params.push(data.source); }
    if (data.pluginId !== undefined) { sets.push(`plugin_id = $${idx++}`); params.push(data.pluginId); }
    if (data.hubSlug !== undefined) { sets.push(`hub_slug = $${idx++}`); params.push(data.hubSlug); }
    if (data.hubUrl !== undefined) { sets.push(`hub_url = $${idx++}`); params.push(data.hubUrl); }
    if (data.triggers !== undefined) { sets.push(`triggers = $${idx++}`); params.push(data.triggers); }
    if (data.requires !== undefined) { sets.push(`requires = $${idx++}`); params.push(JSON.stringify(data.requires)); }
    if (data.tags !== undefined) { sets.push(`tags = $${idx++}`); params.push(data.tags); }
    if (data.install !== undefined) { sets.push(`install = $${idx++}`); params.push(JSON.stringify(data.install)); }
    if (data.homepage !== undefined) { sets.push(`homepage = $${idx++}`); params.push(data.homepage); }
    if (data.version !== undefined) { sets.push(`version = $${idx++}`); params.push(data.version); }
    if (data.author !== undefined) { sets.push(`author = $${idx++}`); params.push(data.author); }
    if (data.emoji !== undefined) { sets.push(`emoji = $${idx++}`); params.push(data.emoji); }
    if (data.packageDir !== undefined) { sets.push(`package_dir = $${idx++}`); params.push(data.packageDir); }
    if (data.packageFileCount !== undefined) { sets.push(`package_file_count = $${idx++}`); params.push(data.packageFileCount); }
    if (data.tenantId !== undefined && !this.tenantId) { sets.push(`tenant_id = $${idx++}`); params.push(data.tenantId); }

    if (sets.length === 0) { return this.get(id); }

    sets.push(`updated_at = now()`);
    params.push(id);

    // Shared builtins are read-only here; tenant edits create a private shadow.
    const tenantPred = this.tenantId ? ` AND tenant_id = $${idx + 1}` : "";
    if (this.tenantId) { params.push(this.tenantId); }

    const { rows } = await rlsQuery(this.pool, this.tenantId,
      `UPDATE agent_skills SET ${sets.join(", ")} WHERE id = $${idx}${tenantPred} RETURNING *`,
      params,
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async delete(id: string): Promise<boolean> {
    const { rowCount } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? `DELETE FROM agent_skills WHERE id = $1 AND tenant_id = $2`
        : "DELETE FROM agent_skills WHERE id = $1",
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return (rowCount ?? 0) > 0;
  }

  private mapRow(row: Record<string, unknown>): AgentSkill {
    return {
      id: row.id as string,
      name: row.name as string,
      description: (row.description as string) ?? "",
      prompt: row.prompt as string,
      tools: Array.isArray(row.tools) ? row.tools as string[] : ["*"],
      modelRole: (row.model_role as string) ?? "main",
      isActive: row.is_active as boolean,
      antiHallucinationLevel: (row.anti_hallucination_level as string) ?? undefined,
      testScenarios: row.test_scenarios !== null && row.test_scenarios !== undefined ? (row.test_scenarios as Record<string, unknown>[]) : undefined,
      source: (row.source as string) ?? "manual",
      pluginId: (row.plugin_id as string | null) ?? null,
      hubSlug: (row.hub_slug as string | null) ?? null,
      hubUrl: (row.hub_url as string | null) ?? null,
      triggers: Array.isArray(row.triggers) ? row.triggers as string[] : undefined,
      requires: row.requires !== null && row.requires !== undefined ? (row.requires as Record<string, unknown>) : undefined,
      tags: Array.isArray(row.tags) ? row.tags as string[] : undefined,
      install: Array.isArray(row.install) ? row.install as Record<string, unknown>[] : undefined,
      homepage: (row.homepage as string | null) ?? null,
      version: (row.version as string | null) ?? null,
      author: (row.author as string | null) ?? null,
      emoji: (row.emoji as string | null) ?? null,
      packageDir: (row.package_dir as string | null) ?? null,
      packageFileCount: (row.package_file_count as number | null) ?? null,
      tenantId: row.tenant_id === null ? null : (row.tenant_id as string) ?? "default-user",
      createdAt: row.created_at instanceof Date ? (row.created_at as Date).toISOString() : String(row.created_at),
      updatedAt: row.updated_at instanceof Date ? (row.updated_at as Date).toISOString() : String(row.updated_at),
    };
  }
}