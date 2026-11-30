import { getOrFallback, request } from './request';
import { agentWithUi } from '../constants/agentUi';
import type { Role, Agent } from '../types';

/** 岗位列表（GET /api/user/roles，无需认证）。 */
export async function fetchRoles(): Promise<Role[]> {
  const raw = await getOrFallback<any[]>('/api/user/roles', []);
  return raw.map((r) => ({
    id: r.id,
    name: r.name,
    desc: r.desc,
    icon: r.icon,
    agentIds: r.agentIds || [],
    isSystem: r.isSystem,
    display_name: r.name,
    role_desc: r.desc,
    color_family: r.color_family || 'data',
  }));
}

/** 智能体列表（GET /api/user/agents）。不按岗位过滤——所有用户看全部智能体。 */
export async function fetchAgents(): Promise<Agent[]> {
  const raw = await getOrFallback<any[]>('/api/user/agents', []);
  return raw.map(agentWithUi).filter(Boolean) as Agent[];
}

/** 调用次数最多智能体（GET /api/user/top-agents）——欢迎页常用智能体卡片数据源。 */
export interface TopAgent {
  agentId: string;
  displayName: string;
  callCount: number;
}
export async function fetchTopAgents(limit = 3): Promise<TopAgent[]> {
  try {
    const { data } = await request.get<TopAgent[]>('/api/user/top-agents', { params: { limit } });
    return data || [];
  } catch {
    return [];  // 端点异常不阻塞欢迎页
  }
}

/** 技能列表（GET /api/user/skills）。不按岗位过滤——所有用户看全部。 */
export async function fetchSkills() {
  return getOrFallback<any[]>('/api/user/skills', []);
}

/** MCP 列表（GET /api/user/mcps）。不按岗位过滤——所有用户看全部。 */
export async function fetchMcps() {
  return getOrFallback<any[]>('/api/user/mcps', []);
}

/** 知识库列表（GET /api/user/kbs）。不按岗位过滤——所有用户看全部。 */
export async function fetchKbs() {
  return getOrFallback<any[]>('/api/user/kbs', []);
}

/** 工具列表（GET /api/user/tools）— 全部可见，工具不绑岗位/智能体，给人下载。 */
export async function fetchTools() {
  return getOrFallback<any[]>('/api/user/tools', []);
}

/** 平台统计（GET /api/user/platform-stats，PUBLIC 无需登录）。登录页左栏展示五类资源计数。 */
export interface PlatformStats {
  agents: { count: number; names: string[] };
  skills: { count: number; names: string[] };
  mcps: { count: number; names: string[] };
  kbs: { count: number; names: string[] };
  tools: { count: number; names: string[] };
}
export async function fetchPlatformStats(): Promise<PlatformStats | null> {
  try {
    const { data } = await request.get<PlatformStats>('/api/user/platform-stats');
    return data;
  } catch {
    return null;  // 接口不可用不阻塞登录页
  }
}
