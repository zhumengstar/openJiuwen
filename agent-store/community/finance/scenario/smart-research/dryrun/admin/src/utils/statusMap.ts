/**
 * 状态中文映射工具
 */

// Agent 状态
export const AGENT_STATUS_MAP: Record<string, string> = {
  online: '在线',
  suspect: '可疑',
  dead: '死亡',
  offline: '离线',
};

// 通用启用状态
export const ACTIVE_STATUS_MAP: Record<string, string> = {
  active: '启用',
  inactive: '禁用',
  disabled: '禁用',
  enabled: '启用',
};

// Skill 发布状态
export const SKILL_STATUS_MAP: Record<string, string> = {
  published: '已发布',
  draft: '草稿',
};

// 会话状态
export const SESSION_STATUS_MAP: Record<string, string> = {
  active: '活跃',
  expired: '已过期',
  interrupted: '中断',
};

// MCP 状态
export const MCP_STATUS_MAP: Record<string, string> = {
  active: '启用',
  inactive: '禁用',
};

// 知识库状态
export const KB_STATUS_MAP: Record<string, string> = {
  active: '启用',
  inactive: '禁用',
};

/**
 * 获取 Agent 状态中文
 */
export function agentStatusText(status: string): string {
  return AGENT_STATUS_MAP[status] || status;
}

/**
 * 获取启用状态中文
 */
export function activeStatusText(status: string): string {
  return ACTIVE_STATUS_MAP[status] || status;
}

/**
 * 获取 Skill 状态中文
 */
export function skillStatusText(status: string): string {
  return SKILL_STATUS_MAP[status] || status;
}

/**
 * 获取会话状态中文
 */
export function sessionStatusText(status: string): string {
  return SESSION_STATUS_MAP[status] || status;
}