// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

// =============================================================================
// DeepAnalyze - Agent Skills API Routes
// =============================================================================

import { Hono } from "hono";
import { mkdirSync, writeFileSync, rmSync, lstatSync, readFileSync, copyFileSync } from "node:fs";
import { join, resolve, sep, dirname } from "node:path";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";
import { getRepos } from "../../store/repos/index.js";
import type { AgentSkill, AgentSkillRepo } from "../../store/repos/interfaces.js";
import { tenantOf } from "../utils/tenant.js";
import { getRemoteSkillSyncWorker } from "../../services/skills/remote-skill-sync.js";
import { logWarn } from "../../utils/logger.js";
import {
  classifyTarget,
  getPackageLimits,
  realPathContained,
  sanitizeEntryName,
  walkPackageFiles,
  WALK_LIMIT,
} from "../../services/agent/skill-package.js";

export const agentSkillRoutes = new Hono();

// R6（Task 9）fork-on-write：跨租户写共享源技能包（POST 上传 / DELETE 包文件）
// 时自动创建租户本地副本 —— 行 name=「{原名}（副本）」、source="manual"、
// tenantId=请求租户，原包目录逐文件复制到 skills/<forkId>，后续写入只落副本。
// 安全底线（铁律）：builtin/plugin/hub 原件永不被跨租户写入 —— 原 packageDir/
// 计数不变、原包目录字节不变。原包 walk truncated → 先校验后建行/复制：抛错
//（500）时原件无任何变化、也不留孤儿副本行。原包缺失（packageDir 空 / 目录
// 不在盘上）→ fork 建为无包技能照常落位，不失败。
// Names are unique per tenant/source. Package forks use a bounded suffix within
// that tenant; editing a shared builtin creates a same-name private shadow.
const FORK_NAME_MAX_ATTEMPTS = 50;

async function reconcileRemoteSkills(tenantId: string, names?: string[]) {
  try {
    return await getRemoteSkillSyncWorker().reconcileTenant(tenantId, names);
  } catch {
    // The transaction trigger retains pending work even when the inline attempt fails.
    return {
      status: "pending" as const,
      mode: "compatibility" as const,
      reason: "engine_unreachable" as const,
      executionVerified: false as const,
    };
  }
}

function isUniqueViolation(err: unknown): boolean {
  const e = err as { code?: string; message?: string } | null;
  return !!e && (e.code === "23505" ||
    /duplicate key value violates unique constraint/i.test(String(e.message ?? "")));
}

async function forkSharedSkill(
  tenant: { agentSkill: AgentSkillRepo },
  tenantId: string,
  skill: AgentSkill,
  preferredName?: string,
): Promise<AgentSkill> {
  // 原包树先探（truncated 拒 fork 在任何落库/落盘之前）
  const tree = skill.packageDir
    ? walkPackageFiles(DEEPANALYZE_CONFIG.dataDir, skill.packageDir)
    : null;
  if (tree?.truncated) { throw new Error("skill package too large to fork"); }

  let forked: AgentSkill | null = null;
  for (let attempt = 1; attempt <= FORK_NAME_MAX_ATTEMPTS; attempt++) {
    const name = preferredName ?? (attempt === 1 ? `${skill.name}（副本）` : `${skill.name}（副本 ${attempt}）`);
    // 预检（happy path）：本租户可见的同名行直接跳过该候选名
    const existing = await tenant.agentSkill.getByName?.(name);
    if (existing && existing.tenantId === tenantId) {
      if (preferredName) { throw new Error("private skill already exists"); }
      continue;
    }
    try {
      forked = await tenant.agentSkill.create({
        ...skill, id: undefined, name, tenantId, source: "manual",
        packageDir: null, packageFileCount: null,
      });
      break;
    } catch (err) {
      // 竞态兜底：预检与 create 之间被插入同名行（含跨租户 manual）→ 23505 重试
      if (isUniqueViolation(err)) { continue; }
      throw err;
    }
  }
  if (!forked) { throw new Error("unable to generate unique fork skill name"); }
  if (tree) {
    const srcRoot = resolve(join(DEEPANALYZE_CONFIG.dataDir, skill.packageDir!));
    const dstDir = `skills/${forked.id}`;
    const dstRoot = resolve(join(DEEPANALYZE_CONFIG.dataDir, dstDir));
    mkdirSync(dstRoot, { recursive: true });
    for (const f of tree.files) {
      const clean = sanitizeEntryName(f.path);
      if (!clean) { continue; }
      const dst = resolve(dstRoot, clean);
      if (!dst.startsWith(dstRoot + sep)) { continue; }
      mkdirSync(dirname(dst), { recursive: true });
      copyFileSync(join(srcRoot, clean), dst);
    }
    // fork 行的包目录/计数维护走租户作用域（manual 本租户行，RLS WITH CHECK 放行）
    const updated = await tenant.agentSkill.update(forked.id, {
      packageDir: dstDir,
      packageFileCount: tree.files.length,
    });
    return updated ?? { ...forked, packageDir: dstDir, packageFileCount: tree.files.length };
  }
  return forked;
}

// 列表/详情响应的包文件计数（M3）：持久化列优先（上传/删除端点维护），列 null
// （存量行）walkPackageFiles 兜底；无包 = 0（M2 逐字不变 —— opt-in 铁律：
// packageDir-null 技能响应字节等价，tests/skill-package-file.test.ts 钉死）。
// 行已由租户作用域 repo 过滤
function packageFileCountOf(s: {
  packageDir?: string | null;
  packageFileCount?: number | null;
}): number {
  if (!s.packageDir) { return 0; }
  return s.packageFileCount ?? walkPackageFiles(DEEPANALYZE_CONFIG.dataDir, s.packageDir).files.length;
}

// GET / - List all agent skills
agentSkillRoutes.get("/", async (c) => {
  const repos = await getRepos();
  // SEC-003 M2：manual 按租户隔离，builtin/plugin/hub 共享 —— 经 forTenant 过滤
  const tenant = repos.forTenant(tenantOf(c));
  const skills = await tenant.agentSkill.list();
  return c.json(skills.map((s) => ({ ...s, packageFileCount: packageFileCountOf(s) })));
});

// GET /active - List only active skills
agentSkillRoutes.get("/active", async (c) => {
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const skills = await tenant.agentSkill.listActive();
  return c.json(skills.map((s) => ({ ...s, packageFileCount: packageFileCountOf(s) })));
});

// GET /:id - Get skill by ID
agentSkillRoutes.get("/sync-state", async (c) => {
  const worker = getRemoteSkillSyncWorker();
  const tenantId = tenantOf(c);
  const state = await worker.state(tenantId);
  return c.json({
    compatibilityMode: true,
    backgroundSyncEnabled: false,
    lastRequest: worker.lastRequest(tenantId) ?? { status: "idle", executionVerified: false },
    executionVerified: false,
    historicalState: state ? {
      desiredGeneration: String(state.desired_generation),
      appliedGeneration: String(state.applied_generation),
      appliedRevision: state.applied_revision ?? null,
      historicalOnly: true,
    } : null,
  });
});

agentSkillRoutes.get("/:id", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const skill = await tenant.agentSkill.get(id);
  if (!skill) {
    return c.json({ error: "Skill not found" }, 404);
  }
  return c.json({ ...skill, packageFileCount: packageFileCountOf(skill) });
});

// POST / - Create a new skill
agentSkillRoutes.post("/", async (c) => {
  const body = await c.req.json<{
    name: string;
    description?: string;
    prompt: string;
    tools?: string[];
    modelRole?: string;
    isActive?: boolean;
  }>();

  if (!body.name || !body.prompt) {
    return c.json({ error: "name and prompt are required" }, 400);
  }

  const tenantId = tenantOf(c);
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));

  // Check for duplicate name
  const existing = await tenant.agentSkill.getByName(body.name);
  if (existing && existing.tenantId !== null) {
    return c.json({ error: `Skill with name "${body.name}" already exists` }, 409);
  }

  // SEC-003 M2：manual 技能写认证租户（tenantOf 只取服务端上下文，body 字段不参与）
  // 预检与 create 之间仍可能并发撞名（含跨租户 manual 行），由唯一约束兜底转 409。
  let skill;
  try {
    skill = await tenant.agentSkill.create({
      name: body.name,
      description: body.description,
      prompt: body.prompt,
      tools: body.tools,
      modelRole: body.modelRole,
      isActive: body.isActive,
      tenantId,
    });
  } catch (err) {
    if (isUniqueViolation(err)) {
      return c.json({ error: `Skill with name "${body.name}" already exists` }, 409);
    }
    throw err;
  }

  const remoteSkillSync = await reconcileRemoteSkills(tenantId, [skill.name]);
  return c.json({ ...skill, ...(remoteSkillSync ? { remoteSkillSync } : {}) }, 201);
});

// POST /:id/package — 上传文件进技能包（multipart files[]，按扩展名归类）
agentSkillRoutes.post("/:id/package", async (c) => {
  let id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  let skill = await tenant.agentSkill.get(id);
  if (!skill) {
    return c.json({ error: "Skill not found" }, 404);
  }
  // R6（Task 9）fork-on-write：跨租户写共享源技能包不再 403 —— 自动创建租户
  // 副本「{原名}（副本）」（source=manual）并把原包复制到 skills/<forkId>，
  // 写入只落副本，原件零污染（安全底线）。本租户 manual 行（含既有 fork 副本）
  // 直接写、不二次 fork。行 tenantId 缺失按 default-user 归属判定（与 tenantOf
  // 回退及 repo 行映射的 ?? "default-user" 一致）。GET 读端点零变化（仍读共享
  // 原件）；PUT 零变化（M2 语义）。
  const form = await c.req.parseBody({ all: true });
  const raw = form["files"];
  const files = Array.isArray(raw) ? raw : raw ? [raw] : [];
  const uploads = files.filter((f): f is File => f instanceof File);
  if (uploads.length === 0) {
    return c.json({ error: "files[] is required" }, 400);
  }

  const limits = getPackageLimits();
  for(const file of uploads){
    if(!sanitizeEntryName(file.name ?? '')){return c.json({error:'illegal file name'},400);}
    if(file.size > limits.maxFileBytes){return c.json({error:'file exceeds size limit'},413);}
  }
  const initialTree=walkPackageFiles(DEEPANALYZE_CONFIG.dataDir,skill.packageDir ?? `skills/${id}`);
  if(initialTree.truncated || initialTree.files.length + uploads.length > WALK_LIMIT || initialTree.files.reduce((sum,file)=>sum+file.size,0)+uploads.reduce((sum,file)=>sum+file.size,0)>limits.maxTotalBytes){return c.json({error:'package exceeds limit'},413);}
  let forked = false;
  const tenantId = tenantOf(c);
  if ((skill.tenantId === null || (skill.tenantId ?? "default-user") !== tenantId)) {
    skill = await forkSharedSkill(tenant, tenantId, skill);
    id = skill.id;
    forked = true;
  }

  const { maxFileBytes, maxTotalBytes } = getPackageLimits();
  const packageDir = skill.packageDir ?? `skills/${id}`;
  const pkgRoot = resolve(join(DEEPANALYZE_CONFIG.dataDir, packageDir));

  // 校验全部通过后才落盘（validate-then-write）
  const planned: Array<{ dest: string; file: File }> = [];
  let newBytes = 0;
  for (const file of uploads) {
    const clean = sanitizeEntryName(file.name ?? "");
    if (!clean) {
      return c.json({ error: `illegal file name: ${file.name}` }, 400);
    }
    if (file.size > maxFileBytes) {
      return c.json({ error: `file exceeds size limit: ${file.name}` }, 413);
    }
    const dest = resolve(join(pkgRoot, classifyTarget(clean), clean));
    if (!dest.startsWith(pkgRoot + sep)) {
      return c.json({ error: `path escapes package: ${file.name}` }, 400);
    }
    planned.push({ dest, file });
    newBytes += file.size;
  }
  // 包文件数硬上限（终审 I-1）：现有树已截断（盘上 >WALK_LIMIT）或本次上传将超限 → 拒绝。
  // 否则 walk 截断会让存量字节少计，50MB 总量上限在 >500 文件后不可执行。
  // 单次 walk 复用：文件数校验与存量字节求和共用同一结果，不 walk 两次。
  const existingTree = walkPackageFiles(DEEPANALYZE_CONFIG.dataDir, packageDir);
  if (existingTree.truncated || existingTree.files.length + uploads.length > WALK_LIMIT) {
    return c.json({ error: "package file count exceeds limit" }, 413);
  }
  const existingBytes = existingTree.files.reduce((n, f) => n + f.size, 0);
  if (existingBytes + newBytes > maxTotalBytes) {
    return c.json({ error: "package total size exceeds limit" }, 413);
  }

  // Skill packages M3（PR #398 硬性跟进）：realpath 围栏 —— 先建目录再验 realpath，
  // 中间目录是指向包外的符号链接在此现形（lexical resolve 挡不住）；整个 planned
  // 列表校验完毕后才写任一文件（validate-then-write 保持）
  for (const { dest, file } of planned) {
    mkdirSync(dirname(dest), { recursive: true });
    if (!realPathContained(pkgRoot, dirname(dest))) {
      return c.json({ error: `path escapes package: ${file.name}` }, 400);
    }
  }

  for (const { dest, file } of planned) {
    writeFileSync(dest, Buffer.from(await file.arrayBuffer()));
  }
  // 计数维护（M3，终审修复）：持久化 post-write walk 真值 —— 写盘后 walk 一次，
  // 列值 = 磁盘实际文件数（walk 本就为响应体而做，无额外开销）。重传同名文件
  // （writeFileSync 覆盖，磁盘数不变）不再被增量公式累加上漂；列 null（存量行）
  // 或历史漂移的列值也在每次上传时以磁盘真值重对齐。post-write truncated 不可
  // 达（上传前已按 existing + uploads ≤ WALK_LIMIT 拒 413），响应仍原样回传
  // truncated 标志。首传同时回填 packageDir。共享源技能行更新走无作用域路径：
  // RLS WITH CHECK 只允许租户事务写本租户行，而共享行跨租户更新是 M2 既定
  // 行为（GUC 默认 '*' 放行）；manual 行保持租户作用域 —— 与 PUT /:id 同一
  // ternary，不另开路由分支
  const { files: tree, truncated } = walkPackageFiles(DEEPANALYZE_CONFIG.dataDir, packageDir);
  const nextCount = tree.length;
  await tenant.agentSkill.update(id,
    skill.packageDir ? { packageFileCount: nextCount } : { packageDir, packageFileCount: nextCount });
  // fork 时追加 forkedSkillId（前端据此提示副本语义）；非 fork 与既有响应逐字节一致
  const remoteSkillSync = await reconcileRemoteSkills(tenantId, [skill.name]);
  return c.json({ packageDir, files: tree, truncated, remoteSkillSync, ...(forked ? { forkedSkillId: id } : {}) });
});

// GET /:id/package — 列包内文件树（无包 → packageDir null + 空列表）
agentSkillRoutes.get("/:id/package", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const skill = await tenant.agentSkill.get(id);
  if (!skill) {
    return c.json({ error: "Skill not found" }, 404);
  }
  if (!skill.packageDir) {
    return c.json({ packageDir: null, files: [], truncated: false });
  }
  const { files, truncated } = walkPackageFiles(DEEPANALYZE_CONFIG.dataDir, skill.packageDir);
  return c.json({ packageDir: skill.packageDir, files, truncated });
});

// GET /:id/package/file — 读包内单文件内容（M2）：围栏 + 拒符号链接 + 单文件上限
agentSkillRoutes.get("/:id/package/file", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const skill = await tenant.agentSkill.get(id);
  if (!skill) {
    return c.json({ error: "Skill not found" }, 404);
  }
  const packageDir = skill.packageDir ?? null;
  if (!packageDir) {
    return c.json({ error: "Skill has no package" }, 404);
  }
  // Skill packages M3（Task 2）：Hono query 已解码一次（100%25.md → 100%.md），
  // 不再显式 decodeURIComponent —— 双层解码会让含 % 的合法文件名（"100%.md"）在
  // 第二层抛 URIError 误报 400，与 DELETE 的单次解码语义统一。穿越拦截不依赖
  // 第二层解码：%2F 解一层成 "/" 后 ".." 段即被 sanitize 现形
  const decoded = c.req.query("path") ?? "";
  const safe = sanitizeEntryName(decoded);
  if (!safe) {
    return c.json({ error: "Invalid file path" }, 400);
  }
  const dataDir = DEEPANALYZE_CONFIG.dataDir;
  const pkgRoot = resolve(dataDir, packageDir);
  const target = resolve(pkgRoot, safe);
  if (!target.startsWith(pkgRoot + sep)) {
    return c.json({ error: "Invalid file path" }, 400);
  }
  const st = lstatSync(target, { throwIfNoEntry: false }); // lstat：符号链接 isFile()=false → 404
  if (!st || !st.isFile()) {
    return c.json({ error: "File not found" }, 404);
  }
  // Skill packages M3（PR #398 硬性跟进）：realpath 围栏 —— 文件本体存在（lstat 已
  // 过）但路径中途经指向包外的符号链接目录 → realpath 出根 → 拒。realpath 抛错
  //（目标不存在等）归入 404，与上一分支语义一致
  try {
    if (!realPathContained(pkgRoot, target)) {
      return c.json({ error: "Invalid file path" }, 400);
    }
  } catch {
    return c.json({ error: "File not found" }, 404);
  }
  const { maxFileBytes } = getPackageLimits();
  if (st.size > maxFileBytes) {
    return c.json({ error: "File too large" }, 413);
  }
  // Skill packages M3（Task 2）：nosniff 阻浏览器把 text/plain 嗅探成可执行类型；
  // Content-Disposition inline + RFC 5987 filename* 保留原文件名（含非 ASCII/特殊
  // 字符），ASCII filename= 回退供不支持 filename* 的客户端
  const asciiName = safe.replace(/[^\x20-\x7E]/g, "_").replace(/"/g, "'");
  return c.body(readFileSync(target), 200, {
    "Content-Type": contentTypeFor(safe),
    "X-Content-Type-Options": "nosniff",
    "Content-Disposition": `inline; filename="${asciiName}"; filename*=UTF-8''${encodeURIComponent(safe)}`,
  });
});

// 按扩展名给 Content-Type（未知扩展名回落 text/plain）
function contentTypeFor(name: string): string {
  const lower = name.toLowerCase();
  if (lower.endsWith(".md") || lower.endsWith(".txt")) { return "text/markdown; charset=utf-8"; }
  if (lower.endsWith(".json")) { return "application/json; charset=utf-8"; }
  if (lower.endsWith(".png")) { return "image/png"; }
  if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) { return "image/jpeg"; }
  return "text/plain; charset=utf-8";
}

// DELETE /:id/package/* — 删除包内单文件（路径经净化 + containment 复验）
agentSkillRoutes.delete("/:id/package/*", async (c) => {
  let id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  let skill = await tenant.agentSkill.get(id);
  if (!skill) {
    return c.json({ error: "Skill not found" }, 404);
  }
  // 无包 404 判定先于 fork：共享行本就无包时不建副本（避免孤儿 fork 行）
  if (!skill.packageDir) {
    return c.json({ error: "skill has no package" }, 404);
  }
  // R6（Task 9）fork-on-write：与 POST /:id/package 同法 —— 跨租户删共享包文件
  // 自动 fork 租户副本，删除只作用于副本，原包目录字节不变（安全底线）；
  // 本租户 manual 行（含既有 fork 副本）直接删、不二次 fork。GET 不加（M2 语义）
  let forked = false;
  const tenantId = tenantOf(c);


  let raw: string;
  try {
    raw = decodeURIComponent(c.req.path.split("/package/")[1] ?? "");
  } catch {
    return c.json({ error: "invalid path" }, 400);
  }
  const rel = sanitizeEntryName(raw);
  if (!rel) {
    return c.json({ error: "invalid path" }, 400);
  }
  let pkgRoot = resolve(join(DEEPANALYZE_CONFIG.dataDir, skill.packageDir));
  let target = resolve(join(pkgRoot, rel));
  if (target !== pkgRoot && !target.startsWith(pkgRoot + sep)) {
    return c.json({ error: "path escapes package" }, 400);
  }
  // Skill packages M3（PR #398 硬性跟进）：realpath 围栏 —— rmSync 会跟随路径中的
  // 符号链接目录真删包外文件，realpath 出根先拒；抛错（目标不存在）→ 404
  try {
    if (!realPathContained(pkgRoot, target)) {
      return c.json({ error: "Invalid file path" }, 400);
    }
  } catch {
    return c.json({ error: "File not found" }, 404);
  }
  if(!lstatSync(target,{throwIfNoEntry:false})?.isFile()){return c.json({error:'File not found'},404);}
  if ((skill.tenantId === null || (skill.tenantId ?? "default-user") !== tenantId)) {
    skill = await forkSharedSkill(tenant, tenantId, skill);
    id = skill.id;
    forked = true;
  }
  pkgRoot=resolve(join(DEEPANALYZE_CONFIG.dataDir,skill.packageDir!));
  target=resolve(join(pkgRoot,rel));
  if(!target.startsWith(pkgRoot+sep) || !realPathContained(pkgRoot,target)){return c.json({error:'Invalid file path'},400);}
  rmSync(target, { force: true });
  // 计数维护（M3）：列值优先，存量行（列 null）按 1 起算（该路径仅 M2 时期行
  // 触达），减 1 下限 0。如实说明：对 legacy null 列，这里写入的是非 null 计数，
  // GET 的 walk 兜底（??）自此不再对该行生效；重对齐发生在下次上传 —— POST
  // 持久化 post-write walk 真值，列值被磁盘实际文件数覆盖。共享源行更新走无
  // 作用域路径（同 POST 回填 / PUT /:id 的 ternary 约定）
  await tenant.agentSkill.update(id, {
    packageFileCount: Math.max(0, (skill.packageFileCount ?? 1) - 1),
  });
  // fork 时追加 forkedSkillId；非 fork 与既有响应逐字节一致
  const remoteSkillSync = await reconcileRemoteSkills(tenantId, [skill.name]);
  return c.json({ success: true, remoteSkillSync, ...(forked ? { forkedSkillId: id } : {}) });
});

// PUT /:id - Update a skill
agentSkillRoutes.put("/:id", async (c) => {
  let id = c.req.param("id");
  const body = await c.req.json<{
    name?: string;
    description?: string;
    prompt?: string;
    tools?: string[];
    modelRole?: string;
    isActive?: boolean;
    /** 仅声明用于剥离：package_dir 由上传/删除接口管理，不接受客户端直写 */
    packageDir?: string | null;
    /** 仅声明用于剥离（M3）：计数列同样由上传/删除端点维护，不接受客户端直写 */
    packageFileCount?: number | null;
    /** 仅声明用于剥离（SEC-003 M2）：租户由服务端上下文决定，任何 body 字段不得改写 */
    tenantId?: string | null;
  }>();

  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const tenantId = tenantOf(c);
  const affectsRemoteSkills = body.name !== undefined ||
    body.description !== undefined ||
    body.prompt !== undefined ||
    body.tools !== undefined ||
    body.modelRole !== undefined ||
    body.isActive !== undefined;

  // If renaming, check for duplicate
  if (body.name) {
    const existing = await tenant.agentSkill.getByName(body.name);
    if (existing && existing.tenantId !== null && existing.id !== id) {
      return c.json({ error: `Skill with name "${body.name}" already exists` }, 409);
    }
  }

  // 可见性判定走租户作用域 get（跨租户 manual → 404）；source 决定下方 UPDATE 路由
  let skill = await tenant.agentSkill.get(id);
  if (!skill) {
    return c.json({ error: "Skill not found" }, 404);
  }

  // SEC-003 M2 fix：不 rest 展开 body —— 未声明键不得进 update 载荷。source 是
  // repo 可写字段，rest 转发会让租户把自己的 manual 行自提权为平台共享源
  // （shared predicate 下全租户可见）；pluginId/hubSlug 等血缘字段同理。
  // 可更新字段收敛为路由声明的编辑集；tenantId/packageDir 仅声明用于剥离
  // （租户由服务端上下文决定，packageDir 由上传/删除接口管理）。
  if (affectsRemoteSkills && skill.tenantId === null) {
    skill = await forkSharedSkill(tenant, tenantId, skill, skill.name);
    id = skill.id;
  }

  const updatable: Partial<Pick<
    typeof body,
    "name" | "description" | "prompt" | "tools" | "modelRole" | "isActive"
  >> = {};
  if (body.name !== undefined) { updatable.name = body.name; }
  if (body.description !== undefined) { updatable.description = body.description; }
  if (body.prompt !== undefined) { updatable.prompt = body.prompt; }
  if (body.tools !== undefined) { updatable.tools = body.tools; }
  if (body.modelRole !== undefined) { updatable.modelRole = body.modelRole; }
  if (body.isActive !== undefined) { updatable.isActive = body.isActive; }
  // All request writes remain tenant-scoped, including private hub/plugin rows.
  const updated = await tenant.agentSkill.update(id, updatable);
  if (!updated) {
    return c.json({ error: "Skill not found" }, 404);
  }

  const remoteSkillSync = affectsRemoteSkills
    ? await reconcileRemoteSkills(tenantId, [skill.name, updated.name])
    : undefined;
  return c.json({ ...updated, ...(remoteSkillSync ? { remoteSkillSync } : {}) });
});

// DELETE /:id - Delete a skill
agentSkillRoutes.delete("/:id", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const tenant = repos.forTenant(tenantOf(c));
  const tenantId = tenantOf(c);
  const skill = await tenant.agentSkill.get(id);
  if (!skill) {
    return c.json({ error: "Skill not found" }, 404);
  }
  if (skill.tenantId === null) { return c.json({ error: "Shared builtin skills cannot be deleted" }, 403); }
  // Delete the row first so a locked package directory cannot leave a stale DB row.
  const deleted = await tenant.agentSkill.delete(id);
  if (!deleted) {
    return c.json({ error: "Skill not found" }, 404);
  }
  if (skill.packageDir) {
    try {
      rmSync(join(DEEPANALYZE_CONFIG.dataDir, skill.packageDir), { recursive: true, force: true });
    } catch (err) {
      logWarn(
        `[agent-skills] skill ${id} deleted but package dir cleanup failed:`,
        err instanceof Error ? err.message : String(err),
      );
    }
  }
  const remoteSkillSync = await reconcileRemoteSkills(tenantId, [skill.name]);
  return c.json({ success: true, ...(remoteSkillSync ? { remoteSkillSync } : {}) });
});
