// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；Phase 6.5: enable/disable 改用 engine.reloadPlugin() 统一委托；Phase 7.2: unregister/updateConfig/resolveSkill 改用 engine 统一委托；Phase 8: 插件/技能读取与安装发现改用 engine 统一委托，DB CRUD 保留 TS；Phase 10: 插件与技能错误按 openJiuwen 契约透传

// =============================================================================
// DeepAnalyze - Plugin and Skill API Routes
// =============================================================================
// Hono routes for plugin lifecycle management and skill CRUD. Plugin reads,
// installation, discovery, and lifecycle actions delegate to AgentEngine;
// only skill create/delete remains in the TS data layer.
// =============================================================================

import { Hono, type Context } from "hono";
import { bodyLimit } from "hono/body-limit";
import { randomUUID } from "node:crypto";
import type {
  PluginAgentDefinition,
  PluginManifest,
  SkillDefinition,
} from "../../services/plugins/types.js";
import { getRepos } from "../../store/repos/index.js";
import {
  MAX_PLUGIN_ZIP_BYTES,
  PluginPackageError,
} from "../../services/agent/engine/plugin-package-installer.js";
import { tenantOf } from "../utils/tenant.js";
import { errorMessage } from "../../utils/errors.ts";

// ---------------------------------------------------------------------------
import {
  AGENT_ENGINE_ERROR_CODES,
  AgentEngineError,
  type AgentEngineErrorInfo,
  getAgentEngineErrorInfo,
} from "../../services/agent/engine/agent-engine-errors.js";

// Request types
// ---------------------------------------------------------------------------

/** Body for POST /plugins/register. */
interface RegisterPluginRequest {
  id: string;
  name: string;
  version: string;
  description: string;
  author?: string;
  agents?: PluginAgentDefinition[];
  defaultConfig?: Record<string, unknown>;
}

/** Body for PUT /plugins/:pluginId/config. */
interface UpdateConfigRequest {
  config: Record<string, unknown>;
}

/** Body for POST /skills. */
interface CreateSkillRequest {
  name: string;
  description: string;
  pluginId?: string;
  systemPrompt: string;
  tools: string[];
  variables?: SkillDefinition["variables"];
  modelRole?: string;
  maxTurns?: number;
}

/** Body for POST /skills/:skillId/resolve. */
interface ResolvePromptRequest {
  variables: Record<string, string>;
}

export const MAX_PLUGIN_UPLOAD_REQUEST_BYTES = MAX_PLUGIN_ZIP_BYTES + 1024 * 1024;

function pluginUploadTooLarge(c: Context) {
  return c.json({
    error: '插件上传请求不能超过 33MB',
    code: AGENT_ENGINE_ERROR_CODES.validation,
  }, 413);
}

// ---------------------------------------------------------------------------
// Route factory
// ---------------------------------------------------------------------------

/**
 * Create plugin and skill API routes.
 *
 * Plugin routes:
 *   GET    /plugins                    - List saved and manifest-backed plugin state
 *   GET    /plugins/:pluginId          - Get a single plugin's state
 *   POST   /plugins/register           - Register a new plugin
 *   POST   /plugins/:pluginId/enable   - Enable a plugin
 *   POST   /plugins/:pluginId/disable  - Disable a plugin
 *   DELETE /plugins/:pluginId          - Unregister a plugin
 *   PUT    /plugins/:pluginId/config   - Update plugin configuration
 *
 * Skill routes:
 *   GET    /skills                     - List all skills
 *   GET    /skills/:skillId            - Get a single skill
 *   POST   /skills                     - Create a new skill
 *   DELETE /skills/:skillId            - Delete a skill
 *   POST   /skills/:skillId/resolve    - Resolve a skill prompt with variables
 */
/** Resolve the active AgentEngine without importing the engine pipeline at module load. */
async function getEngine() {
  const { getAgentEngine } = await import(
    "../../services/agent/engine/agent-engine-factory.js"
  );
  return getAgentEngine();
}


function pluginErrorInfo(err: unknown): AgentEngineErrorInfo {
  if (err instanceof PluginPackageError) {
    return { code: AGENT_ENGINE_ERROR_CODES.validation, message: err.message, httpStatus: err.httpStatus };
  }
  if (err instanceof AgentEngineError) { return getAgentEngineErrorInfo(err); }
  return {
    code: AGENT_ENGINE_ERROR_CODES.internal,
    message: errorMessage(err),
    httpStatus: 500,
  };
}

function pluginErrorBody(info: AgentEngineErrorInfo) {
  return {
    error: info.message,
    ...(info.code ? { code: info.code } : {}),
    ...(info.engineCode ? { engineCode: info.engineCode } : {}),
  };
}

export function createPluginRoutes(): Hono {
  const router = new Hono();

  // =====================================================================
  // GET /plugins - List saved and manifest-backed plugin state
  // =====================================================================

  router.get("/plugins", async (c) => {
    try {
      const engine = await getEngine();
      const plugins = await engine.listPlugins();
      return c.json({ plugins });
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // GET /plugins/:pluginId - Get a single plugin's state
  // =====================================================================

  router.get("/plugins/:pluginId", async (c) => {
    try {
      const pluginId = c.req.param("pluginId");
      const engine = await getEngine();
      const state = await engine.getPlugin(pluginId);

      if (!state) {
        return c.json({ error: `Plugin "${pluginId}" not found.` }, 404);
      }

      return c.json(state);
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // POST /plugins/register - Register a new plugin
  // =====================================================================

  router.post("/plugins/register", async (c) => {
    try {
      const body = await c.req.json<RegisterPluginRequest>();

      if (!body.id || !body.name || !body.version || !body.description) {
        return c.json(
          { error: "id, name, version, and description are required" },
          400,
        );
      }

      const engine = await getEngine();

      // Build a manifest from the request body. Tools cannot be registered
      // over HTTP (they need executable functions), so only agent definitions
      // are accepted via the API.
      const manifest: PluginManifest = {
        id: body.id,
        name: body.name,
        version: body.version,
        description: body.description,
        author: body.author,
        agents: body.agents,
        defaultConfig: body.defaultConfig,
      };

      const state = await engine.registerPlugin(manifest);
      return c.json(state, 201);
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // POST /plugins/:pluginId/enable - Enable a plugin
  // =====================================================================

  router.post("/plugins/:pluginId/enable", async (c) => {
    try {
      const pluginId = c.req.param("pluginId");
      const engine = await getEngine();
      const result = await engine.reloadPlugin(pluginId, "enable", tenantOf(c));

      return c.json(result);
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // POST /plugins/:pluginId/disable - Disable a plugin
  // =====================================================================

  router.post("/plugins/:pluginId/disable", async (c) => {
    try {
      const pluginId = c.req.param("pluginId");
      const engine = await getEngine();
      const result = await engine.reloadPlugin(pluginId, "disable", tenantOf(c));

      return c.json(result);
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // DELETE /plugins/:pluginId - Unregister a plugin
  // =====================================================================

  router.delete("/plugins/:pluginId", async (c) => {
    try {
      const pluginId = c.req.param("pluginId");
      const engine = await getEngine();
      const result = await engine.unregisterPlugin(pluginId, tenantOf(c));

      return c.json(result);
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // PUT /plugins/:pluginId/config - Update plugin configuration
  // =====================================================================

  router.put("/plugins/:pluginId/config", async (c) => {
    try {
      const pluginId = c.req.param("pluginId");
      const body = await c.req.json<UpdateConfigRequest>();

      if (!body.config || typeof body.config !== "object") {
        return c.json(
          { error: "config object is required" },
          400,
        );
      }

      // Delegate to engine — in remote-only mode this calls the Java service.
      const engine = await getEngine();
      const result = await engine.updatePluginConfig(pluginId, body.config);

      return c.json(result);
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // GET /skills - List all skills
  // =====================================================================

  router.get("/skills", async (c) => {
    try {
      const pluginId = c.req.query("pluginId");
      const engine = await getEngine();
      const skills = await engine.listSkills(pluginId || undefined);
      return c.json({ skills });
    } catch (err) {
      const info = getAgentEngineErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // GET /skills/:skillId - Get a single skill
  // =====================================================================

  router.get("/skills/:skillId", async (c) => {
    try {
      const skillId = c.req.param("skillId");
      const engine = await getEngine();
      const skill = await engine.getSkill(skillId);

      if (!skill) {
        return c.json({ error: `Skill "${skillId}" not found.` }, 404);
      }

      return c.json(skill);
    } catch (err) {
      const info = getAgentEngineErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // POST /skills - Create a new skill
  // =====================================================================

  router.post("/skills", async (c) => {
    try {
      const body = await c.req.json<CreateSkillRequest>();

      if (!body.name || !body.description || !body.systemPrompt || !body.tools) {
        return c.json(
          { error: "name, description, systemPrompt, and tools are required" },
          400,
        );
      }

      const id = randomUUID();
      const skill: SkillDefinition = {
        id,
        name: body.name,
        pluginId: body.pluginId ?? null,
        description: body.description,
        systemPrompt: body.systemPrompt,
        tools: body.tools,
        variables: body.variables,
        modelRole: body.modelRole,
        maxTurns: body.maxTurns,
        config: {},
      };

      const repos = await getRepos();
      await repos.skill.create({
        id,
        name: skill.name,
        pluginId: skill.pluginId ?? null,
        description: skill.description,
        config: {
          systemPrompt: skill.systemPrompt,
          tools: skill.tools,
          variables: skill.variables,
          modelRole: skill.modelRole,
          maxTurns: skill.maxTurns,
          config: skill.config,
        },
      });

      return c.json(skill, 201);
    } catch (err) {
      const info = getAgentEngineErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // DELETE /skills/:skillId - Delete a skill
  // =====================================================================

  router.delete("/skills/:skillId", async (c) => {
    try {
      const skillId = c.req.param("skillId");
      const repos = await getRepos();
      const deleted = await repos.skill.delete(skillId);
      if (!deleted) {
        throw new Error(`Skill "${skillId}" not found.`);
      }

      return c.json({ skillId, deleted: true });
    } catch (err) {
      const info = getAgentEngineErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // POST /skills/:skillId/resolve - Resolve a skill prompt with variables
  // =====================================================================

  router.post("/skills/:skillId/resolve", async (c) => {
    try {
      const skillId = c.req.param("skillId");
      const body = await c.req.json<ResolvePromptRequest>();

      if (!body.variables || typeof body.variables !== "object") {
        return c.json(
          { error: "variables object is required" },
          400,
        );
      }

      // Delegate to engine — in remote-only mode this calls the Java service.
      const engine = await getEngine();
      const result = await engine.resolveSkill(skillId, body.variables);

      return c.json({ prompt: result.resolvedPrompt });
    } catch (err) {
      const info = getAgentEngineErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // Uploading is deliberately a separate multipart endpoint: app.ts clones
  // multipart bodies as bytes and strips content headers for sub-apps.
  router.post('/plugins/upload', bodyLimit({
    maxSize: MAX_PLUGIN_UPLOAD_REQUEST_BYTES,
    onError: pluginUploadTooLarge,
  }), async (c) => {
    try {
      const contentType = c.req.header('content-type') ?? '';
      if (!contentType.includes('multipart/form-data')) {
        return c.json({ error: '请使用 multipart/form-data 上传插件 ZIP' }, 415);
      }
      const body = await c.req.parseBody();
      const file = body.file;
      if (!(file instanceof File)) {
        return c.json({ error: '请选择要上传的插件 ZIP 文件' }, 400);
      }
      if (!file.name.toLowerCase().endsWith('.zip')) {
        return c.json({ error: '只支持 ZIP 格式的插件包' }, 400);
      }
      const engine = await getEngine();
      const result = await engine.installPluginZip(
        new Uint8Array(await file.arrayBuffer()),
        tenantOf(c),
      );
      return c.json(result, 201);
    } catch (err) {
      if (err instanceof Error && err.name === 'BodyLimitError') {
        return pluginUploadTooLarge(c);
      }
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // POST /plugins/install - Install a plugin from a directory
  // =====================================================================

  router.post("/plugins/install", async (c) => {
    try {
      const body = await c.req.json<{ package?: string; dirPath?: string }>();
      const packagePath = body.package ?? body.dirPath;

      if (!packagePath) {
        return c.json({ error: "package is required" }, 400);
      }

      const engine = await getEngine();
      const result = await engine.installPlugin(packagePath);
      return c.json(result, 201);
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  // =====================================================================
  // POST /plugins/discover - Discover plugins in search directories
  // =====================================================================

  router.post("/plugins/discover", async (c) => {
    try {
      const body = await c.req.json<{ searchPaths?: string[] }>();

      if (
        body.searchPaths !== undefined &&
        (!Array.isArray(body.searchPaths) ||
          body.searchPaths.some((path) => typeof path !== "string"))
      ) {
        return c.json({ error: "searchPaths must be a string[]" }, 400);
      }

      const engine = await getEngine();
      const plugins = await engine.discoverPlugins(body.searchPaths);
      return c.json({ plugins });
    } catch (err) {
      const info = pluginErrorInfo(err);
      return c.json(pluginErrorBody(info), info.httpStatus);
    }
  });

  return router;
}
