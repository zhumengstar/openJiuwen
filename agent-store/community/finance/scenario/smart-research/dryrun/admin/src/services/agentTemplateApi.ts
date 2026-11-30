import { request } from './request';

const API_BASE = '/api/admin/agent-templates';

export interface AgentTemplateSummary {
  id: string;
  agentId: string;
  templateName: string;
  version: number;
  definitionJson: string;
  createdAt: string;
  updatedAt: string;
}

export interface ImportResult extends AgentTemplateSummary {
  /** 当前环境缺失的技能清单（软提示，不阻断导入；选用时需手选） */
  missingSkills: string[];
}

/** 列出所有模板（创建向导「自定义模板」画廊用） */
export async function listTemplates(): Promise<AgentTemplateSummary[]> {
  const { data } = await request.get<AgentTemplateSummary[]>(`${API_BASE}`);
  return data ?? [];
}

/** 获取单个模板 */
export async function getTemplate(id: string): Promise<AgentTemplateSummary> {
  const { data } = await request.get<AgentTemplateSummary>(`${API_BASE}/${id}`);
  return data;
}

/** 标记已发布定义为模板（同 agentId 覆盖为最新版本） */
export async function markTemplate(definitionId: string): Promise<AgentTemplateSummary> {
  const { data } = await request.post<AgentTemplateSummary>(`${API_BASE}/mark`, { definitionId });
  return data;
}

/** 删除模板（不动源智能体） */
export async function deleteTemplate(id: string): Promise<void> {
  await request.delete(`${API_BASE}/${id}`);
}

/** 导入模板文件（multipart） */
export async function importTemplate(file: File): Promise<ImportResult> {
  const form = new FormData();
  form.append('file', file);
  const { data } = await request.post<ImportResult>(`${API_BASE}/import`, form, {
    headers: { 'Content-Type': 'multipart/form-data' },
  });
  return data;
}

/** 导出模板：blob 下载（带 Authorization 走拦截器，不能 window.open） */
export async function exportTemplate(id: string, filename: string): Promise<void> {
  const resp = await request.get(`${API_BASE}/${id}/export`, { responseType: 'blob' });
  const blob = new Blob([resp.data], { type: 'application/json' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}
