import type {
  SkillItem, McpService, ModelConfig, KnowledgeBase, RagConnection,
  FallbackScenario, SessionItem, OrchestratorConfig, SystemSettings,
} from '../types';

/**
 * Mock 数据源 — 后端管理 API（/api/skills, /admin/* 等）未实现时的兜底。
 * 示例 MCP 服务，仅用于本地联调兜底。
 * 后端 API 就绪后逐项替换为真实请求。
 */

export const MOCK_SKILLS: SkillItem[] = [
  { name: 'financial_analysis', description: '财务报表分析', agentIds: ['credit_report_v1', 'investment_report_v1'], fileSize: 4280, updatedAt: '2026-08-04', status: 'published' },
  { name: 'credit_risk_rating', description: '信用风险评级', agentIds: ['credit_report_v1'], fileSize: 3120, updatedAt: '2026-08-03', status: 'published' },
  { name: 'industry_research', description: '行业研究分析', agentIds: ['investment_report_v1'], fileSize: 5640, updatedAt: '2026-08-04', status: 'published' },
  { name: 'valuation_modeling', description: '估值建模', agentIds: ['investment_report_v1'], fileSize: 6720, updatedAt: '2026-08-02', status: 'published' },
  { name: 'macro_analysis', description: '宏观经济分析', agentIds: ['investment_report_v1'], fileSize: 3880, updatedAt: '2026-08-01', status: 'draft' },
];

export const MOCK_MCPS: McpService[] = [
  {
    name: 'demo-traceability', enabled: true, transport: 'sse', url: 'http://example.internal:__YOUR_PORT__/mcp',
    roles: ['credit_analyst', 'research_analyst'], shared: true,
    description: '溯源记录（引用链路）', timeoutS: 30,
  },
  {
    name: 'demo-memory', enabled: true, transport: 'sse', url: 'http://example.internal:__YOUR_PORT__/mcp',
    roles: ['credit_analyst', 'research_analyst'], shared: true,
    description: '长期记忆（agent-memory MCP）', timeoutS: 30,
  },
  {
    name: 'demo-market', enabled: true, transport: 'http', url: 'http://example.internal:__YOUR_PORT__/mcp',
    headers: { Authorization: 'Bearer __YOUR_TOKEN__' },
    roles: [], shared: false,
    description: '示例行情数据', timeoutS: 15,
  },
  {
    name: 'pdf-parse', enabled: false, transport: 'stdio', command: 'python',
    args: ['-m', 'example.mcp.server'], env: { OPENAI_API_KEY: '__YOUR_API_KEY__' },
    roles: ['research_analyst'], shared: false,
    description: 'PDF 结构化解析（示例）', timeoutS: 60,
  },
];

export const MOCK_MODELS: ModelConfig[] = [
  { id: 'm1', name: '示例语言模型A', provider: 'openai', model: 'demo-llm-a', apiBase: '__YOUR_BASE_URL__', apiKeyMasked: '__YOUR_API_KEY__', roles: ['credit_analyst', 'research_analyst'], isDefault: true, status: 'active', category: 'llm' },
  { id: 'm2', name: '示例语言模型B', provider: 'openai', model: 'demo-llm-b', apiBase: '__YOUR_BASE_URL__', apiKeyMasked: '__YOUR_API_KEY__', roles: [], isDefault: false, status: 'inactive', category: 'llm' },
  { id: 'm3', name: '示例多模态模型A', provider: 'openai', model: 'demo-vlm-a', apiBase: '__YOUR_BASE_URL__', apiKeyMasked: '__YOUR_API_KEY__', roles: ['research_analyst'], isDefault: false, status: 'active', category: 'multimodal' },
  { id: 'm4', name: '示例向量模型A', provider: 'openai', model: 'demo-embedding-a', apiBase: '__YOUR_BASE_URL__', apiKeyMasked: '__YOUR_API_KEY__', roles: [], isDefault: true, status: 'active', category: 'embedding' },
];

export const MOCK_KNOWLEDGE_BASES: KnowledgeBase[] = [
  { id: 'kb1', name: '招股书知识库', storeType: 'elasticsearch', docCount: 128, roles: ['research_analyst'], ragConnectionId: 'rc1', externalKbId: '__YOUR_KNOWLEDGE_BASE_ID__', status: 'active', description: 'IPO 招股书（示例知识库接入）' },
  { id: 'kb2', name: '征信报告知识库', storeType: 'milvus', docCount: 56, roles: ['credit_analyst'], ragConnectionId: 'rc1', externalKbId: '__YOUR_KNOWLEDGE_BASE_ID__', status: 'active', description: '企业征信报告' },
  { id: 'kb3', name: '市场行情知识库', storeType: 'in_memory', docCount: 12, roles: [], ragConnectionId: undefined, status: 'active', description: '大类资产行情（未接入外部 RAG）' },
];

// ── RAG 接入配置（mock 兜底，后端 /admin/rag-connections 未实现时用）──
export const MOCK_RAG_CONNECTIONS: RagConnection[] = [
  { id: 'rc1', name: '示例 RAG 接入A', provider: 'fastgpt', apiBase: '__YOUR_BASE_URL__', apiKeyMasked: '__YOUR_API_KEY__', status: 'active', description: '示例知识库服务' },
  { id: 'rc2', name: '示例 RAG 接入B', provider: 'demo_rag', apiBase: 'http://example.internal:__YOUR_PORT__', apiKeyMasked: '__YOUR_API_KEY__', status: 'inactive', description: '示例 RAG 接入（适配未实现）' },
];

export const MOCK_FALLBACKS: FallbackScenario[] = [
  { key: 'no_intent_matched', name: '意图未识别', template: '抱歉，我暂时无法理解您的需求「{user_message}」。您可以尝试更明确的表述，或 @ 选择具体的智能体。', variables: ['user_message'] },
  { key: 'no_available_agent', name: '无可用 Agent', template: '当前「{capability}」能力暂无在线智能体，预计恢复时间 {estimated_wait}。已为您记录需求，恢复后将主动通知。', variables: ['capability', 'estimated_wait'] },
  { key: 'agent_timeout', name: 'Agent 超时', template: '智能体「{agent_name}」响应超时（已等待 {elapsed_seconds}s）。正在为您重试或切换至备用智能体。', variables: ['agent_name', 'elapsed_seconds'] },
  { key: 'rate_limited', name: '限流', template: '当前请求过于频繁，请稍候 {retry_after}s 再试。', variables: ['retry_after'] },
  { key: 'service_error', name: '服务异常', template: '服务出现临时异常（{error_code}）。工程师已收到告警，预计 {estimated_wait} 恢复。', variables: ['error_code', 'estimated_wait'] },
];

export const MOCK_SESSIONS: SessionItem[] = [
  { sessionId: 'sess_fd50e736', userId: 'u1', role: 'credit_analyst', createdAt: '2026-08-05T10:30:00', lastActiveAt: '2026-08-05T10:35:00', status: 'active', agentEndpoint: 'http://__YOUR_IP_ADDRESS__:__YOUR_PORT__' },
  { sessionId: 'sess_fe7af12a', userId: 'u1', role: 'credit_analyst', createdAt: '2026-08-04T14:00:00', lastActiveAt: '2026-08-04T14:10:00', status: 'expired', agentEndpoint: 'http://__YOUR_IP_ADDRESS__:__YOUR_PORT__' },
  { sessionId: 'sess_a3c8b901', userId: 'u2', role: 'research_analyst', createdAt: '2026-08-05T09:00:00', lastActiveAt: '2026-08-05T09:20:00', status: 'active', agentEndpoint: 'http://__YOUR_IP_ADDRESS__:__YOUR_PORT__' },
];

export const MOCK_ORCHESTRATOR_CONFIG: OrchestratorConfig = {
  routeConfig: {
    factors: [
      { name: '能力匹配', weight: 0.3 },
      { name: '标签匹配', weight: 0.1 },
      { name: '负载', weight: 0.3 },
      { name: '延迟', weight: 0.2 },
      { name: '成功率', weight: 0.1 },
    ],
    layers: ['全匹配', '标签匹配', '意图匹配'],
  },
  healthConfig: { suspectThresholdMs: 3000, deadThresholdMs: 10000, probeIntervalSeconds: 15 },
  sessionTtlSeconds: 1800,
  canaryConfig: { enabled: false, defaultWeight: 100 },
};

export const MOCK_SYSTEM_SETTINGS: SystemSettings = {
  runtime: { maxConcurrency: 5, timeoutSeconds: 600, checkpointerType: 'in_memory' },
  tenant: { mode: 'single', defaultTenantId: 'default' },
};

// ── Token 消耗统计（多维度，后端待实现）──
export const MOCK_TOKEN_STATS = {
  totalTokens: 1284500,
  byModel: [
    { model: 'demo-llm-a', tokens: 982300 },
    { model: 'demo-vlm-a', tokens: 182000 },
    { model: 'demo-embedding-a', tokens: 120200 },
  ],
  byAgent: [
    { agentId: 'credit_report_v1', tokens: 452000, totalCalls: 120, successCalls: 118, failedCalls: 2 },
    { agentId: 'investment_report_v1', tokens: 512500, totalCalls: 95, successCalls: 93, failedCalls: 2 },
  ],
  byBusinessAgent: [
    { agentId: 'credit_report_v1', displayName: '信贷报告', tokens: 452000, totalCalls: 120, successCalls: 118, failedCalls: 2 },
    { agentId: 'investment_report_v1', displayName: '投研报告', tokens: 512500, totalCalls: 95, successCalls: 93, failedCalls: 2 },
  ],
  byDate: [
    { date: '2026-08-01', tokens: 142000 },
    { date: '2026-08-02', tokens: 188000 },
    { date: '2026-08-03', tokens: 210000 },
    { date: '2026-08-04', tokens: 365000 },
    { date: '2026-08-05', tokens: 379500 },
  ],
};

// ── 路由配置（多实例加权）──
export const MOCK_ROUTING_CONFIG = {
  routeFactors: [
    { name: '能力匹配', weight: 0.3 },
    { name: '标签匹配', weight: 0.1 },
    { name: '负载', weight: 0.3 },
    { name: '延迟', weight: 0.2 },
    { name: '成功率', weight: 0.1 },
  ],
  routeLayers: ['意图+角色+标签全匹配', '意图+标签匹配', '仅意图匹配'],
  suspectThresholdMs: 3000,
  deadThresholdMs: 10000,
  probeIntervalSeconds: 15,
  sessionTtlSeconds: 1800,
  canaryEnabled: false,
  defaultTrafficWeight: 100,
};

// ── 角色（系统设置内管理）──
export const MOCK_ROLES = [
  { id: 'credit_analyst', name: '信贷分析师', icon: '', desc: '贷前/贷中/贷后', agentIds: ['credit_report_v1'], isSystem: true },
  { id: 'research_analyst', name: '投研分析师', icon: '', desc: '投价报告/IPO 研究', agentIds: ['investment_report_v1'], isSystem: true },
  { id: 'admin', name: '管理员', icon: '', desc: '管理全部资源', agentIds: [], isSystem: true },
];

// ── 用户（系统设置内管理，C11 预留）──
export const MOCK_USERS = [
  { id: 'u1', username: '演示信贷', roleIds: ['credit_analyst'], status: 'active', createdAt: '2026-07-20' },
  { id: 'u2', username: '演示投研', roleIds: ['research_analyst', 'credit_analyst'], status: 'active', createdAt: '2026-07-21' },
  { id: 'u4', username: 'admin', roleIds: ['admin'], status: 'active', createdAt: '2026-07-01' },
];
