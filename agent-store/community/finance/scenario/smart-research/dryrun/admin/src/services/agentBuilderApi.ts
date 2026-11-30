import { request } from './request';

const API_BASE = '/api/admin/agent-builder';

/** 平台搜索源条目（lead /api/platform-caps 聚合 fin-mcp-server /sources；domains=源支持事前定向） */
export interface SearchProviderCap {
  name: string;
  domains: boolean;
}

/** 平台契约常量（lead PlatformCapsController；拉取失败仅返回可用字段，前端自行降级） */
export async function getPlatformCaps(): Promise<{ searchProviders?: SearchProviderCap[] }> {
  const { data } = await request.get('/api/platform-caps');
  return data || {};
}

export interface AgentDefSummary {
  id: string;
  agentId: string;
  agentName: string;
  reportType: string;
  status: string;
  version: number;
  createdAt: string;
  /** 自由写作智能体标志（后端 toSummary 解析 definitionJson 得出）：列表页据此禁用「删除」。 */
  freeWriting?: boolean;
}

export interface AgentDefDetail extends AgentDefSummary {
  definitionJson: string;
  createdBy: string;
  updatedAt: string;
}

export interface BuildRequest {
  /** 手动编排：结构化溯源文本（仍随 entity 保存，供回看） */
  sopDescription?: string;
  /** 手动编排：前端 toDefinition 确定性构造的定义——零 LLM、秒级返回（推荐路径） */
  definitionJson?: string;
  agentName?: string;
  reportType?: string;
  createdBy?: string;
}

/** 生成 agent-def：带 definitionJson 走确定性路径（零 LLM），否则回落 LLM 编排（legacy/文档理解） */
export async function buildAgent(req: BuildRequest): Promise<AgentDefDetail> {
  const { data } = await request.post<AgentDefDetail>(`${API_BASE}/build`, req, { timeout: 120000 });
  return data;
}

export interface ReviewIssue {
  code: string;
  message: string;
}

export interface ReviewResult {
  /** blockers 为空即可发布；suggestions 为模型复核建议，不影响发布 */
  ok: boolean;
  blockers: ReviewIssue[];
  suggestions: ReviewIssue[];
}

/** 发布前检查：代码硬校验（名称重复/章节依赖顺序/技能存在）+ 模型语义复核（软提示，失败降级） */
export async function reviewAgent(req: { agentName: string; definitionJson: string }): Promise<ReviewResult> {
  const { data } = await request.post<ReviewResult>(`${API_BASE}/review`, req, { timeout: 90000 });
  return data;
}

/** 上传文档 + SOP 描述生成 agent-def */
export async function buildFromDoc(
  file: File,
  sopDescription?: string,
  agentName?: string,
  reportType?: string
): Promise<AgentDefDetail> {
  const form = new FormData();
  form.append('file', file);
  if (sopDescription) form.append('sopDescription', sopDescription);
  if (agentName) form.append('agentName', agentName);
  if (reportType) form.append('reportType', reportType);

  const { data } = await request.post<AgentDefDetail>(`${API_BASE}/build-from-doc`, form, {
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 120000,
  });
  return data;
}

/** 列出所有 agent 定义 */
export async function listAgents(): Promise<AgentDefSummary[]> {
  const { data } = await request.get<AgentDefSummary[]>(`${API_BASE}/list`);
  return data;
}

/** 获取单个 agent 定义 */
export async function getAgent(id: string): Promise<AgentDefDetail> {
  const { data } = await request.get<AgentDefDetail>(`${API_BASE}/${id}`);
  return data;
}

/** 更新 agent 定义 JSON */
export async function updateAgent(id: string, definitionJson: string): Promise<AgentDefDetail> {
  const { data } = await request.put<AgentDefDetail>(`${API_BASE}/${id}`, { definitionJson });
  return data;
}

/** 发布 agent。
 *  definitionJson 非空时后端先落库再发布——把可视化编辑（parallel toggle/outline_gate/章节增删等）
 *  随发布原子持久化，治"编辑不落库、发的是 AI 初版"P0。缺省时发库里现有 def（行为不变）。 */
export async function publishAgent(id: string, agentName?: string, definitionJson?: string): Promise<AgentDefDetail> {
  const { data } = await request.post<AgentDefDetail>(`${API_BASE}/${id}/publish`, { agentName, definitionJson });
  return data;
}

/** 删除 agent 定义（注销注册 + 删定义行） */
export async function deleteAgent(id: string): Promise<void> {
  await request.delete(`${API_BASE}/${id}`);
}
