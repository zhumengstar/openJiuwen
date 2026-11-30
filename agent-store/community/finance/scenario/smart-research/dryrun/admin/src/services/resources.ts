import type {
  SkillItem, McpService, ModelConfig, KnowledgeBase, ToolItem,
  FallbackScenario, SessionItem, OrchestratorConfig, SystemSettings,
  TokenStats, RoutingConfig, RoleItem, UserItem, RoleResources,
  DatabaseConfig, DatabaseStatus, RagConnection, ExternalDataset, ReportStats,
  ReportWritingSession, ReportWritingSummary, ReportWritingChapter,
} from '../types';
import { getOrFallback, mutate, request } from './request';
import { message } from 'antd';
import {
  MOCK_SKILLS, MOCK_MCPS, MOCK_MODELS, MOCK_KNOWLEDGE_BASES,
  MOCK_FALLBACKS, MOCK_SESSIONS, MOCK_ORCHESTRATOR_CONFIG, MOCK_SYSTEM_SETTINGS,
  MOCK_TOKEN_STATS, MOCK_ROUTING_CONFIG, MOCK_ROLES, MOCK_USERS,
  MOCK_RAG_CONNECTIONS,
} from './mock';

/** 后端 roles/agentIds 等存 JSON 字符串（MySQL TEXT），parse 成数组；已是数组或空则原样。 */
function safeParseArray(v: any): string[] {
  if (Array.isArray(v)) return v;
  if (typeof v === 'string' && v) {
    try { const p = JSON.parse(v); return Array.isArray(p) ? p : []; } catch { return []; }
  }
  return [];
}

/** 后端 headers/env 存 JSON 字符串，parse 成对象；已是对象或空则原样。 */
function safeParseObj(v: any): Record<string, any> {
  if (v && typeof v === 'object') return v;
  if (typeof v === 'string' && v) {
    try { const p = JSON.parse(v); return (p && typeof p === 'object') ? p : {}; } catch { return {}; }
  }
  return {};
}

// ── Skill（C15 中央存储，后端 /api/skills 已实现）──
// 后端 agentIds 存 JSON 字符串（MySQL TEXT），这里 normalize 成数组
export async function fetchSkills(): Promise<SkillItem[]> {
  const list = await getOrFallback<SkillItem[]>('/api/skills', MOCK_SKILLS);
  return list.map((s: any) => ({ ...s, agentIds: safeParseArray(s.agentIds) }));
}

/** skill-workbench 前端嵌入地址（后端 /api/skills/workbench-config，env SKILL_WORKBENCH_BASE_URL 可配）。 */
export async function fetchWorkbenchConfig(): Promise<{ baseUrl: string }> {
  return await getOrFallback<{ baseUrl: string }>('/api/skills/workbench-config', { baseUrl: '' });
}
// 更新元数据（PUT，不改文件）。agentIds 序列化为 JSON 字符串
export async function updateSkill(skill: SkillItem): Promise<any> {
  const body: any = { ...skill };
  if (Array.isArray(body.agentIds)) body.agentIds = JSON.stringify(body.agentIds);
  return mutate('put', `/api/skills/${skill.name}`, body);
}
// 上传压缩包（FormData：file + 元数据）
export async function uploadSkillFile(file: File, meta: { name: string; description: string; skillNameCn?: string; agentIds?: string[]; publishNow?: boolean }): Promise<any> {
  const fd = new FormData();
  fd.append('file', file);
  fd.append('name', meta.name);
  fd.append('description', meta.description);
  if (meta.skillNameCn) fd.append('skillNameCn', meta.skillNameCn);
  fd.append('agentIds', JSON.stringify(meta.agentIds || []));
  if (meta.publishNow) fd.append('publish', 'true');
  try {
    // 不手动设 Content-Type（axios 传 FormData 自动加 boundary）；timeout 300s 防大文件超时
    const { data } = await request.post('/api/skills', fd, { timeout: 300000 });
    return data;
  } catch (e: any) {
    console.error('[uploadSkillFile]', e?.response?.status, e?.response?.data, e?.message, e?.code);
    if (e?.response?.status !== 404) message.error(`上传失败（${e?.response?.status || e?.code || '网络'}）：${e?.response?.data?.message || e.message}`);
    return null;
  }
}
// 解析 Skill 压缩包的 SKILL.md frontmatter（POST /api/skills/parse，不落库），上传弹窗选 ZIP 后自动回填 name/description
export async function parseSkillFile(file: File): Promise<{ name: string; description: string } | null> {
  const fd = new FormData();
  fd.append('file', file);
  try {
    const { data } = await request.post<{ name: string; description: string }>('/api/skills/parse', fd, { timeout: 30000 });
    return data || null;
  } catch (e: any) {
    console.error('[parseSkillFile]', e?.response?.status, e?.response?.data, e?.message, e?.code);
    if (e?.response?.status !== 404) message.error(`解析失败：${e?.response?.data?.message || e?.message || '未知错误'}`);
    return null;
  }
}
export const deleteSkill = (name: string) => mutate('delete', `/api/skills/${name}`);
export const downloadSkillUrl = (name: string) => `/api/skills/${name}/download`;

/** workbench 生成技能导入结果项（POST /api/skills/import-from-workbench 逐项返回）。 */
export interface WorkbenchImportResult {
  id: string;
  name?: string;
  ok: boolean;
  status?: string;
  message?: string;
}

/**
 * 从 skill-workbench 导入生成产物：lead 内网拉 zip → 重打包平铺 → 走上传同一管线。
 * skills 项 name 可省（后端取 SKILL.md frontmatter）；skillNameCn 仅单技能时有意义。
 */
export async function importSkillsFromWorkbench(body: {
  skills: { id: string; name?: string }[];
  skillNameCn?: string;
  agentIds?: string[];
  publish?: boolean;
}): Promise<WorkbenchImportResult[] | null> {
  try {
    const { data } = await request.post<WorkbenchImportResult[]>('/api/skills/import-from-workbench', {
      ...body,
      agentIds: JSON.stringify(body.agentIds || []),
    }, { timeout: 300000 });   // 逐个拉 zip+落 MinIO，批量时留足余量
    return data || [];
  } catch (e: any) {
    console.error('[importSkillsFromWorkbench]', e?.response?.status, e?.response?.data, e?.message);
    message.error(`导入失败（${e?.response?.status || '网络'}）：${e?.response?.data?.message || e?.message || '未知错误'}`);
    return null;
  }
}

/**
 * 下载 Skill 压缩包：走 axios 带 JWT（href 跳转浏览器不带 token → 401），拿 blob 后触发浏览器下载。
 * 后端 /api/skills/{name}/download 需 admin JWT。
 */
export async function downloadSkillFile(name: string): Promise<void> {
  try {
    const resp = await request.get(`/api/skills/${name}/download`, { responseType: 'blob', timeout: 60000 });
    const url = window.URL.createObjectURL(resp.data);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${name}.zip`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    window.URL.revokeObjectURL(url);
  } catch (e: any) {
    message.error(`下载失败：${e?.message || '未知错误'}`);
  }
}
export const publishSkill = (name: string) => mutate('post', `/api/skills/${name}/publish`);
export const unpublishSkill = (name: string) => mutate('post', `/api/skills/${name}/unpublish`);

// ── 工具(给人下载的独立资源,不绑 Agent/岗位,任意文件,上传即可见。后端 /api/tools)──
export async function fetchTools(): Promise<ToolItem[]> {
  return getOrFallback<ToolItem[]>('/api/tools', []);
}
export async function uploadToolFile(
  file: File,
  meta: { name: string; description: string },
  onProgress?: (percent: number) => void,
): Promise<any> {
  const fd = new FormData();
  fd.append('file', file);
  fd.append('name', meta.name);
  fd.append('description', meta.description);
  try {
    // 不手动设 Content-Type（axios 传 FormData 自动加 boundary）。
    // timeout 0 = 无超时：大文件经 SSH 隧道上传可能很久，靠 onUploadProgress 反馈进度，不靠 timeout 判死。
    const { data } = await request.post('/api/tools', fd, {
      timeout: 0,
      onUploadProgress: (e: any) => {
        if (onProgress && e.total) onProgress(Math.round((e.loaded / e.total) * 100));
      },
    });
    return data;
  } catch (e: any) {
    console.error('[uploadToolFile]', e?.response?.status, e?.response?.data, e?.message, e?.code);
    message.error(`上传失败（${e?.response?.status || e?.code || '网络'}）：${e?.response?.data?.message || e.message}`);
    return null;
  }
}
export const updateTool = (name: string, body: { description?: string }) => mutate('put', `/api/tools/${name}`, body);
export const deleteTool = (name: string) => mutate('delete', `/api/tools/${name}`);
export const downloadToolUrl = (name: string) => `/api/tools/${name}/download`;

// ── MCP（C9，后端 /registry/mcp-services 已实现）──
export async function fetchMcps(): Promise<McpService[]> {
  const list = await getOrFallback<McpService[]>('/registry/mcp-services', MOCK_MCPS);
  return list.map((m: any) => ({
    ...m,
    roles: safeParseArray(m.roles),
    headers: typeof m.headers === 'string' ? safeParseObj(m.headers) : (m.headers || {}),
    env: typeof m.env === 'string' ? safeParseObj(m.env) : (m.env || {}),
    args: typeof m.args === 'string' ? safeParseArray(m.args) : (m.args || []),
  }));
}
// 新增 POST / 更新 PUT（后端按 name upsert）
export async function saveMcp(mcp: McpService): Promise<any> {
  const body: any = { ...mcp };
  // headers/env/args/roles 序列化（后端 fromBody 兼容字符串和对象，发字符串更稳）
  if (body.headers && typeof body.headers === 'object') body.headers = JSON.stringify(body.headers);
  if (body.env && typeof body.env === 'object') body.env = JSON.stringify(body.env);
  if (body.args && Array.isArray(body.args)) body.args = JSON.stringify(body.args);
  if (body.roles && Array.isArray(body.roles)) body.roles = JSON.stringify(body.roles);
  const method = mcp.name && (await fetchMcps()).some((m) => m.name === mcp.name) ? 'put' : 'post';
  const url = method === 'put' ? `/registry/mcp-services/${mcp.name}` : '/registry/mcp-services';
  return mutate(method as any, url, body);
}
export const deleteMcp = (name: string) => mutate('delete', `/registry/mcp-services/${name}`);
export const toggleMcpEnabled = (name: string, enabled: boolean) =>
  mutate('put', `/registry/mcp-services/${name}/enabled`, { enabled });
export const testMcp = (name: string) =>
  mutate<{ ok: boolean; message?: string }>('post', `/registry/mcp-services/${name}/test`);

// ── 模型路由（MR-1：对话/写作用途绑定，改绑定即生效，无需重启）──
export interface ModelRoute { routeKey: string; modelConfigId: string; modelName?: string }
export const fetchModelRoutes = () => getOrFallback<ModelRoute[]>('/admin/model-routes', []);
export async function saveModelRoutes(routes: { conversation?: string; writer?: string }): Promise<any> {
  return mutate('put', '/admin/model-routes', routes);
}

// ── 模型（C14，后端 /admin/models 已实现）──
// 后端 roles 存 JSON 字符串（MySQL TEXT），这里 normalize 成数组
export async function fetchModels(): Promise<ModelConfig[]> {
  const list = await getOrFallback<ModelConfig[]>('/admin/models', MOCK_MODELS);
  return list.map((m: any) => ({
    ...m,
    roles: typeof m.roles === 'string' ? safeParseArray(m.roles) : (m.roles || []),
  }));
}
// 保存模型：POST 新增 / PUT 更新。字段对齐后端 ModelConfigEntity（roles 转 JSON 字符串，apiKey → apiKeyEncrypted）
export async function saveModel(m: ModelConfig): Promise<any> {
  const body: any = {
    name: m.name, provider: m.provider, model: m.model, apiBase: m.apiBase,
    category: m.category || 'llm',
    roles: Array.isArray(m.roles) ? JSON.stringify(m.roles) : (m.roles || '[]'),
    isDefault: !!m.isDefault,
    userSelectable: !!m.userSelectable,   // 「开放给用户选用」开关（后端 update 无条件覆盖，缺失即写 false）
    status: m.status || 'active',
  };
  // apiKey：非空且非脱敏值才发（避免脱敏值覆盖密文）
  const apiKey = (m as any).apiKey;
  if (apiKey && !String(apiKey).includes('****')) body.apiKeyEncrypted = apiKey;
  // 编辑表单用 apiKey 字段，兼容
  if ((m as any).apiKeyMasked && !(m as any).apiKeyMasked.includes('****')) body.apiKeyEncrypted = (m as any).apiKeyMasked;
  // 批2：采样/思考参数 JSON（model_config.params 列；null=清空）
  if ((m as any).params) body.params = (m as any).params;
  const url = m.id ? `/admin/models/${m.id}` : '/admin/models';
  const method = m.id ? 'put' : 'post';
  return mutate<any>(method as any, url, body);
}
export const deleteModel = (id: string) => mutate('delete', `/admin/models/${id}`);
export const testModel = (id: string, prompt?: string) => mutate<{ ok: boolean; reply?: string; message?: string; payload?: any; warnings?: string[] }>('post', `/admin/models/${id}/test`, prompt ? { prompt } : {});

// 接口格式能力目录（批2）：滑杆范围/思考区显隐/effort 档/关思考置灰数据源（后端 ApiFormatRegistry.ALL）
export const fetchModelFormats = () => getOrFallback<any[]>('/admin/model-formats', []);

// ── 知识库（C13，后端 /admin/knowledge-bases 已实现）──
// 后端 roles 存 JSON 字符串，这里 normalize 成数组
export async function fetchKnowledgeBases(): Promise<KnowledgeBase[]> {
  const list = await getOrFallback<KnowledgeBase[]>('/admin/knowledge-bases', MOCK_KNOWLEDGE_BASES);
  return list.map((k: any) => ({ ...k, roles: safeParseArray(k.roles) }));
}
// 保存：POST 新增 / PUT 更新。roles 序列化为 JSON 字符串（与 mcp.roles 同模式）
export async function saveKnowledgeBase(kb: KnowledgeBase): Promise<any> {
  const body: any = {
    id: kb.id,
    name: kb.name,
    storeType: kb.storeType || 'in_memory',
    docCount: kb.docCount || 0,
    description: kb.description || '',
    status: kb.status || 'active',
    ragConnectionId: kb.ragConnectionId || null,
    externalKbId: kb.externalKbId || '',
    roles: Array.isArray(kb.roles) ? JSON.stringify(kb.roles) : (kb.roles || '[]'),
  };
  const url = kb.id ? `/admin/knowledge-bases/${kb.id}` : '/admin/knowledge-bases';
  const method = kb.id ? 'put' : 'post';
  return mutate(method as any, url, body);
}
export const deleteKnowledgeBase = (id: string) => mutate('delete', `/admin/knowledge-bases/${id}`);
// 知识库召回测试
export const testKnowledgeBaseRetrieve = (name: string, query: string, topK: number = 5) =>
  request.post<{ results: Array<{ text: string; score: number; metadata?: any }>; kbName: string; count: number; error?: string }>(
    `/registry/knowledge-bases/${name}/retrieve`, { query, topK }
  ).then((r) => r.data).catch((e: any) => ({ results: [], kbName: name, count: 0, error: e?.message || '检索失败' }));

// 知识库文档管理（后端 /registry/knowledge-bases/{name}/documents|upload，2026-10 admin 文档 Modal）
// 响应形状与用户侧 /api/user/knowledge-bases/{id}/docs 对齐（跨栈同一份字段名）
export interface KbDocInfo { docId: string; name: string; type: string; chunkCount: number; createdAt: string; }
export async function fetchKbDocuments(name: string): Promise<KbDocInfo[]> {
  return getOrFallback<KbDocInfo[]>(`/registry/knowledge-bases/${name}/documents`, []);
}
export async function uploadKbDocument(
  name: string,
  file: File,
  onProgress?: (percent: number) => void,
): Promise<{ ok: boolean; docId?: string; message?: string; error?: string } | null> {
  const fd = new FormData();
  fd.append('file', file);
  try {
    // timeout 0 = 无超时：服务端在 upload 端点内同步消化异步管线（解析+切块+embedding+ES 轮询至终态，
    // 实测小文件 ~15s、大文件可达数分钟），同 uploadToolFile 模式靠 onUploadProgress 反馈，不靠 timeout 判死。
    const { data } = await request.post(`/registry/knowledge-bases/${name}/upload`, fd, {
      timeout: 0,
      onUploadProgress: (e: any) => {
        if (onProgress && e.total) onProgress(Math.round((e.loaded / e.total) * 100));
      },
    });
    return data;
  } catch (e: any) {
    message.error(`上传失败（${e?.response?.status || e?.code || '网络'}）：${e?.response?.data?.message || e.message}`);
    return null;
  }
}

// ── 兜底话术（后端 /admin/fallback-messages 待实现）──
export const fetchFallbacks = () => getOrFallback<FallbackScenario[]>('/admin/fallback-messages', MOCK_FALLBACKS);
export const saveFallbacks = (list: FallbackScenario[]) => mutate('put', '/admin/fallback-messages', list);

// ── 会话（后端 /admin/sessions 待实现）──
export const fetchSessions = () => getOrFallback<SessionItem[]>('/admin/sessions', MOCK_SESSIONS);

// ── 编排引擎配置（后端 /admin/intent-rules 等待实现）──
export const fetchOrchestratorConfig = () => getOrFallback<OrchestratorConfig>('/admin/orchestrator-config', MOCK_ORCHESTRATOR_CONFIG);
export const saveOrchestratorConfig = (cfg: OrchestratorConfig) => mutate('put', '/admin/orchestrator-config', cfg);

// ── 系统设置 ──
export const fetchSystemSettings = () => getOrFallback<SystemSettings>('/admin/system-settings', MOCK_SYSTEM_SETTINGS);
export const saveSystemSettings = (s: SystemSettings) => mutate('put', '/admin/system-settings', s);

// ── 数据库配置（文件型 config/database.yml，/admin/database-config，重启生效）──
export interface DatabaseConfigResp { config: DatabaseConfig; status: DatabaseStatus; }
export const fetchDatabaseConfig = () =>
  getOrFallback<DatabaseConfigResp>('/admin/database-config', {
    config: {
      db: { enabled: false, url: '', username: '', password: '' },
      minio: { endpoint: 'http://localhost:9010', accessKey: '__YOUR_API_KEY__', secretKey: '__YOUR_PASSWORD__', bucket: 'skills' },
      redis: { enabled: false, host: 'localhost', port: 6379, password: '' },
    },
    status: { mode: 'h2', connected: false, url: '', dbProduct: '' },
  });
export const saveDatabaseConfig = (cfg: DatabaseConfig) => mutate('put', '/admin/database-config', cfg);
export const testMysql = (body: { url: string; username: string; password: string }) =>
  request.post<{ ok: boolean; message?: string; dbProduct?: string }>('/admin/database-config/test-mysql', body)
    .then((r) => r.data).catch((e: any) => ({ ok: false, message: e?.message || '测试失败' }));
export const testMinio = (body: { endpoint: string; accessKey: string; secretKey: string; bucket: string }) =>
  request.post<{ ok: boolean; message?: string }>('/admin/database-config/test-minio', body)
    .then((r) => r.data).catch((e: any) => ({ ok: false, message: e?.message || '测试失败' }));
export const testRedis = (body: { host: string; port: number; password?: string }) =>
  request.post<{ ok: boolean; message?: string }>('/admin/database-config/test-redis', body)
    .then((r) => r.data).catch((e: any) => ({ ok: false, message: e?.message || '测试失败' }));

// ── RAG 接入配置（/admin/rag-connections，独立实体）──
export async function fetchRagConnections(): Promise<RagConnection[]> {
  return getOrFallback<RagConnection[]>('/admin/rag-connections', MOCK_RAG_CONNECTIONS);
}
export async function saveRagConnection(rc: RagConnection, apiKey?: string): Promise<any> {
  const body: any = {
    id: rc.id, name: rc.name, provider: rc.provider || 'none',
    apiBase: rc.apiBase || '', status: rc.status || 'active', description: rc.description || '',
  };
  // 优先用调用方显式传入的明文 apiKey（表单字段）；否则回退到对象上的脱敏值。
  // 仅当值非空且非脱敏（不含 ****）才发，避免脱敏回显值覆盖后端密文。
  const raw = apiKey ?? rc.apiKeyMasked;
  if (raw && !String(raw).includes('****')) body.apiKey = raw;
  const url = rc.id ? `/admin/rag-connections/${rc.id}` : '/admin/rag-connections';
  const method = rc.id ? 'put' : 'post';
  return mutate(method as any, url, body);
}
export const deleteRagConnection = (id: string) => mutate('delete', `/admin/rag-connections/${id}`);
export const testRagConnection = (body: { provider: string; apiBase: string; apiKey?: string; id?: string }) =>
  request.post<{ ok: boolean; message?: string; datasetCount?: number }>('/admin/rag-connections/test', body)
    .then((r) => r.data).catch((e: any) => ({ ok: false, message: e?.message || '测试失败' }));
export const testRagConnectionById = (id: string) =>
  request.post<{ ok: boolean; message?: string; datasetCount?: number }>(`/admin/rag-connections/${id}/test`, {})
    .then((r) => r.data).catch((e: any) => ({ ok: false, message: e?.message || '测试失败' }));
export const listExternalDatasets = (connId: string) =>
  getOrFallback<ExternalDataset[]>(`/admin/rag-connections/${connId}/datasets`, []);

// ── 公司库默认接入配置（2026-10 公司库·会话级隔离）──
// 键 userKbDefaultConnectionId（GET/PUT /admin/kb-settings，DB 存储运行时热读）：
// 用户侧「新建公司库」自动挂的 RAG 连接。未配置=内置优先级（外部知识库服务→内置解析管线）；
// 配置失效（删/停用）后端自动回落内置，不报错。
export async function fetchKbSettings(): Promise<{ userKbDefaultConnectionId: string | null }> {
  try {
    const { data } = await request.get<{ userKbDefaultConnectionId?: string | null }>('/admin/kb-settings');
    return { userKbDefaultConnectionId: data?.userKbDefaultConnectionId ?? null };
  } catch {
    return { userKbDefaultConnectionId: null };
  }
}
export async function saveKbSettings(connId: string | null): Promise<boolean> {
  try {
    await request.put('/admin/kb-settings', { userKbDefaultConnectionId: connId });
    return true;
  } catch {
    return false;
  }
}

// ── Token 统计（概览页用）──
export const fetchTokenStats = (range?: string) => getOrFallback<TokenStats>(`/admin/token-stats${range ? `?range=${range}` : ''}`, MOCK_TOKEN_STATS);

// 报告统计（报告会话维度）：报告生成数 + 报告平均生成时间。后端 /admin/report-stats
export const fetchReportStats = (range?: string): Promise<ReportStats> =>
  getOrFallback<ReportStats>(`/admin/report-stats${range ? `?range=${range}` : ''}`,
    { reportCount: 0, avgDurationMin: 0, sampleCount: 0, byAgent: [] });

// ── 报告写作全链路统计（report_writing_stats，MR-2）：按会话聚合 5 项指标 ──
const EMPTY_RWS_SUMMARY: ReportWritingSummary = {
  totalTokens: 0, promptTokens: 0, completionTokens: 0, reasoningTokens: 0,
  modelCalls: 0, modelDurationMs: 0, toolCalls: 0, toolDurationMs: 0, totalDurationMs: 0,
};
export const fetchReportWritingSessions = (range?: string): Promise<ReportWritingSession[]> =>
  getOrFallback<ReportWritingSession[]>(`/api/report-writing-stats/sessions${range ? `?range=${range}` : ''}`, []);
export const fetchReportWritingSummary = (sessionId: string): Promise<ReportWritingSummary> =>
  getOrFallback<ReportWritingSummary>(`/api/report-writing-stats/summary?sessionId=${encodeURIComponent(sessionId)}`, EMPTY_RWS_SUMMARY);
export const fetchReportWritingChapters = (sessionId: string): Promise<ReportWritingChapter[]> =>
  getOrFallback<ReportWritingChapter[]>(`/api/report-writing-stats/chapters?sessionId=${encodeURIComponent(sessionId)}`, []);

// ── 路由配置（多实例加权；意图规则层已退役，路由归 LLM+注册表）──
export const fetchRoutingConfig = async (): Promise<RoutingConfig> => ({
  routeFactors: MOCK_ROUTING_CONFIG.routeFactors,
  routeLayers: MOCK_ROUTING_CONFIG.routeLayers,
  suspectThresholdMs: MOCK_ROUTING_CONFIG.suspectThresholdMs,
  deadThresholdMs: MOCK_ROUTING_CONFIG.deadThresholdMs,
  probeIntervalSeconds: MOCK_ROUTING_CONFIG.probeIntervalSeconds,
  sessionTtlSeconds: MOCK_ROUTING_CONFIG.sessionTtlSeconds,
  canaryEnabled: MOCK_ROUTING_CONFIG.canaryEnabled,
  defaultTrafficWeight: MOCK_ROUTING_CONFIG.defaultTrafficWeight,
});

// ── 角色（系统设置内，后端 /admin/roles 已实现）──
// 后端 agentIds 存 JSON 字符串（MySQL TEXT），这里 normalize 成数组
export async function fetchRoles(): Promise<RoleItem[]> {
  const list = await getOrFallback<RoleItem[]>('/admin/roles', MOCK_ROLES);
  return list.map((r: any) => ({ ...r, agentIds: safeParseArray(r.agentIds) }));
}
// 保存：agentIds 序列化为 JSON 字符串（与 model.roles 同模式），POST 按 id upsert
export async function saveRole(r: RoleItem): Promise<any> {
  const body: any = {
    id: r.id,
    name: r.name,
    icon: r.icon || '',
    desc: r.desc || '',
    agentIds: Array.isArray(r.agentIds) ? JSON.stringify(r.agentIds) : (r.agentIds || '[]'),
    isSystem: !!r.isSystem,
  };
  return mutate('post', '/admin/roles', body);
}
export const deleteRole = (id: string) => mutate('delete', `/admin/roles/${id}`);

// ── 岗位资源聚合/编辑（岗位管理页，/admin/roles/{id}/resources）──
export const fetchRoleResources = (id: string) =>
  getOrFallback<RoleResources>(`/admin/roles/${id}/resources`, { agents: [], skills: [], mcps: [], kbs: [] });
export const saveRoleResources = (id: string, body: { agentIds: string[]; mcpNames: string[]; kbNames: string[] }) =>
  mutate('put', `/admin/roles/${id}/resources`, body);

// ── 用户（系统设置内，C11 预留，后端 /admin/users 已实现）──
export async function fetchUsers(): Promise<UserItem[]> {
  const list = await getOrFallback<UserItem[]>('/admin/users', MOCK_USERS);
  // 后端 roleIds 存 JSON 字符串（TEXT），前端 normalize 成数组（同 fetchRoles.agentIds 模式）
  return list.map((u: any) => ({ ...u, roleIds: safeParseArray(u.roleIds) }));
}
// 保存：POST 按 id upsert，字段对齐后端 UserEntity
export async function saveUser(u: UserItem): Promise<any> {
  const body: any = {
    id: u.id,
    username: u.username,
    roleIds: Array.isArray(u.roleIds) ? JSON.stringify(u.roleIds) : (u.roleIds || '[]'),
    status: u.status || 'active',
  };
  return mutate('post', '/admin/users', body);
}
export const deleteUser = (id: string) => mutate('delete', `/admin/users/${id}`);

// 改密码：POST /admin/users/{id}/password（admin 可调，BCrypt 哈希后存库）
export const changeUserPassword = (id: string, newPassword: string) =>
  mutate<{ ok: boolean; message?: string }>('post', `/admin/users/${id}/password`, { newPassword });
