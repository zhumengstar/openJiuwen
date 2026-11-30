// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// SEC-003 M2 — 租户作用域 repo 工厂。
// createTenantRepos 返回六张租户表（sessions / knowledge_bases / agent_skills /
// reports / cron_jobs / agent_tasks）的读过滤 repo 集：list/get 及幂等写均带
// tenant_id 谓词（agentSkill 为共享策略谓词）。HTTP 路由一律经
// repos.forTenant(tenantOf(c)) 取实例；无作用域 getRepos() 仅限系统/后台路径。

import type pg from "pg";
import type { TenantRepoSet } from "./interfaces.js";
import { PgSessionRepo } from "./session.js";
import { PgKnowledgeBaseRepo } from "./knowledge-base.js";
import { PgAgentSkillRepo } from "./agent-skill.js";
import { PgReportRepo } from "./report.js";
import { PgCronJobRepo } from "./cron-job.js";
import { PgAgentTaskRepo } from "./agent-task.js";

/**
 * 构造租户作用域 repo 集（SEC-003 M2）。
 * @param pool 共享 PG 连接池
 * @param tenantId 租户键（= orgId；单用户部署恒为 'default-user'）
 */
export function createTenantRepos(pool: pg.Pool, tenantId: string): TenantRepoSet {
  return {
    session: new PgSessionRepo(pool, tenantId),
    knowledgeBase: new PgKnowledgeBaseRepo(pool, tenantId),
    agentSkill: new PgAgentSkillRepo(pool, tenantId),
    report: new PgReportRepo(pool, tenantId),
    cronJob: new PgCronJobRepo(pool, tenantId),
    agentTask: new PgAgentTaskRepo(pool, tenantId),
  };
}
