import { getOrFallback, mutate } from './request';
import type { Thread, Message } from '../types';

/**
 * selected_kb 读侧归一（统一知识库多选 2026-10-09）：后端新形态=string[]（未绑=空数组）；
 * 部署间隙的旧后端仍回 string（legacy 单值）→ 包成单元素数组；null/undefined → null。
 */
function normalizeSelectedKb(raw: unknown): string[] | null {
  if (Array.isArray(raw)) return raw.length > 0 ? raw : null;
  if (typeof raw === 'string' && raw.trim()) return [raw.trim()];
  return null;
}

/** 会话列表（不含 messages，GET /api/conversations?userId=）。 */
export async function listConversations(userId: string): Promise<Thread[]> {
  const raw = await getOrFallback<any[]>(`/api/conversations?userId=${encodeURIComponent(userId)}`, []);
  return raw.map((c) => ({
    id: c.id,
    agent_type: c.agent_type || null,
    agent_name: c.agent_name || null,
    title: c.title || null,
    report_subject: c.report_subject || null,    // 报告名（侧栏列表显示它，优先于 title=用户原话）
    pinned: c.pinned || false,
    created_at: c.created_at,
    model_config_id: c.model_config_id || null,  // M3 会话覆盖模型（写作模型卡回显）
    params: c.params || null,                    // 批2 会话级参数（写作模型卡高级参数折叠区回显）
    ticket_no: c.ticket_no || null,              // 业务场景键（EDD 工单号，溯源页签按它反查）
    selected_kb: normalizeSelectedKb(c.selected_kb),  // 统一知识库多选：绑定集回显（锁定 Tag）
    messages: [],
  }));
}

/** 单会话完整 messages（GET /api/conversations/{id}）。 */
export async function getConversation(id: string): Promise<Thread | null> {
  try {
    const c = await getOrFallback<any>(`/api/conversations/${encodeURIComponent(id)}`, null);
    if (!c) return null;
    return {
      id: c.id,
      agent_type: c.agent_type || null,
      agent_name: c.agent_name || null,
      title: c.title || null,
      report_subject: c.report_subject || null,    // 报告名（refreshThread 后侧栏/中栏同源）
      pinned: c.pinned || false,
      created_at: c.created_at,
      model_config_id: c.model_config_id || null,
      params: c.params || null,  // 批2 会话级参数回显
      ticket_no: c.ticket_no || null,  // 业务场景键（EDD 工单号，溯源页签按它反查）
      selected_kb: normalizeSelectedKb(c.selected_kb),  // 统一知识库多选：绑定集回显（refreshThread 后锁定 Tag）
      messages: (c.messages || []) as Message[],
    };
  } catch {
    return null;
  }
}

/** 更新会话（PUT /api/conversations/{id}，部分更新）。 */
export async function updateConversation(id: string, body: Record<string, any>): Promise<Thread | null> {
  return mutate<Thread>('put', `/api/conversations/${encodeURIComponent(id)}`, body);
}

/** 软删除（DELETE /api/conversations/{id}）。 */
export async function deleteConversation(id: string): Promise<boolean> {
  const r = await mutate<any>('delete', `/api/conversations/${encodeURIComponent(id)}`);
  return !!r;
}

/** 生成前端会话 id（后端 ensureConversation 用此 id 自动建会话）。 */
export function genThreadId(): string {
  return 't_' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
}
