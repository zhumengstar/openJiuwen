import type { AgentEntry } from '../types';
import { getOrFallback, mutate } from './request';

/** Agent 是动态注册的，实时从 /registry/agents 拉取（已实现）。 */
export async function fetchAgents(): Promise<AgentEntry[]> {
  const list = await getOrFallback<AgentEntry[]>('/registry/agents', []);
  return Array.isArray(list) ? list : [];
}

/** 注销 Agent（DELETE /registry/agents/{agentId}?endpoint=——后端是路径变量映射，
 *  旧实现把参数全放 query 打到 /registry/agents → 404，删除按钮"假成功"实删不掉）。 */
export async function deregisterAgent(agentId: string, endpoint: string): Promise<boolean> {
  const params = new URLSearchParams({ endpoint });
  return (await mutate('delete', `/registry/agents/${encodeURIComponent(agentId)}?${params}`)) !== null;
}
