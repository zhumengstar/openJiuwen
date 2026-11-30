import type { Agent } from '../types';
import { getAgentMeta } from '@/fragmentRegistry';

/**
 * 岗位色映射(role id → color_family)。与碎片无关,仅岗位级用。
 */
export const ROLE_COLOR: Record<string, string> = {
  credit_analyst: 'credit',
  research_analyst: 'invest',
  admin: 'data',
};

/**
 * DB agent → UI 合并视图(单一合并点)。
 *
 * fetchAgents 时对每个 DB agent 调一次:从碎片 getAgentMeta 取呈现元数据
 * (color_family/short_desc/starters/view),合并到 Agent 对象。
 * 之后 components 直接读 agent.xxx 字段,不在组件里调 getAgentMeta。
 *
 * DB 是存在性/路由/意图的唯一真源;呈现元数据来自碎片 manifest。两者按 agentId 关联。
 * 无碎片的 agent → getAgentMeta 返回内置默认(color_family='data', view='chat', 空 starters)。
 */
export function agentWithUi(dbAgent: any): Agent | null {
  if (!dbAgent) return null;
  const meta = getAgentMeta(dbAgent.agentId);
  return {
    agentId: dbAgent.agentId,
    displayName: dbAgent.displayName,
    role: dbAgent.role,
    status: dbAgent.status,
    description: dbAgent.description,
    tags: dbAgent.tags || [],
    capabilities: dbAgent.capabilities || [],
    dataSources: dbAgent.dataSources || [],
    agent_type: dbAgent.agentId,
    color_family: meta.color_family,
    short_desc: meta.short_desc,
    starters: meta.starters || [],
    view: meta.view,
  };
}
