import type { Agent, RouteResult } from '../types';

/**
 * 意图路由 — 关键词评分匹配（移植自 shared.js routeMessage L233-244）。
 * manualOverride（@提及）优先；否则对每个 agent 的 keywords 统计命中数取最大。
 */
export function routeMessage(message: string, agents: Agent[], manualOverride: string | null = null): RouteResult {
  if (manualOverride && agents.find((a) => a.agentId === manualOverride)) {
    const agent = agents.find((a) => a.agentId === manualOverride)!;
    return { agent_type: manualOverride, confidence: 1.0, reason: '@手动指定', should_switch: true, agent };
  }
  if (!agents.length) return { agent_type: 'none', confidence: 0, reason: '当前岗位无可用智能体', should_switch: false };

  const scores: Record<string, number> = {};
  for (const a of agents) scores[a.agentId] = (a.keywords || []).filter((k) => message.includes(k)).length;
  const maxType = Object.keys(scores).reduce((m, k) => (scores[k] > scores[m] ? k : m), agents[0].agentId);
  const max = scores[maxType];
  if (max === 0) return { agent_type: 'none', confidence: 0, reason: '无关键词命中', should_switch: false };
  const agent = agents.find((a) => a.agentId === maxType)!;
  return { agent_type: maxType, confidence: Math.min(0.6 + max * 0.15, 0.95), reason: `关键词命中 ${max} 个`, should_switch: true, agent };
}

/**
 * @提及解析（移植自 shared.js parseMention L556-575）。
 * 支持 @displayName / @agentId / 简写（去"报告/评估/顾问"后缀）。返回 {override, cleanText}。
 */
export function parseMention(text: string, agents: Agent[]): { override: string | null; cleanText: string } {
  const names = agents.flatMap((a) => {
    const alts = [a.displayName, a.agentId];
    const short = a.displayName.replace(/(报告|评估|顾问)$/, '');
    if (short !== a.displayName) alts.push(short);
    return alts;
  });
  const re = new RegExp('@(' + names.map((n) => n.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|') + ')\\s*');
  const m = text.match(re);
  if (!m) return { override: null, cleanText: text };
  const map: Record<string, string> = {};
  for (const a of agents) {
    map[a.displayName] = a.agentId;
    map[a.displayName.replace(/(报告|评估|顾问)$/, '')] = a.agentId;
    map[a.agentId] = a.agentId;
  }
  return { override: map[m[1]] || null, cleanText: text.replace(m[0], '').trimStart() };
}

/** 公司名实体提取（移植自 index.html L209）。 */
export function extractCompany(text: string): string | null {
  const m = text.match(/([一-龥]{2,8}(公司|股份|科技|生物|集团))/);
  return m ? m[1] : null;
}

/** 检查 agent 是否在岗位池（role.agentIds 或 admin 全部）。 */
export function isAgentInRole(agentId: string, roleAgentIds: string[], isAdmin: boolean): boolean {
  return isAdmin || roleAgentIds.includes(agentId);
}
