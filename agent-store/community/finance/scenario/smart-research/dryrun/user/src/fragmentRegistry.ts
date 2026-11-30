import type { ComponentType } from 'react';
import type { FragmentManifest, FragmentMeta, BubbleProps, AgentViewProps } from './fragment-contract';
import DefaultBubble from './components/DefaultBubble';

/**
 * 碎片注册表 — 编译期自动扫描注册（import.meta.glob）。
 *
 * 碎片目录位于宿主上一级（dryrun/<agent>/，含 manifest.ts），由 vite 别名 @fragments 指向 dryrun/。
 * vite 编译期静态扫描并 eager 打包全部碎片：新增碎片目录即自动注册，无需改动本文件；
 * 碎片目录缺失时不报错（注册表为空），不阻断构建。
 *
 * 注：旧版硬编码了 xindai-credit/ivr-investment-value/standalone-report/edd-report 四条 import，
 * 但这些碎片目录未随交付包下发，导致 `tsc -b` TS2307 编译失败；现统一收敛为 glob 单一来源。
 * 排除 _template / _quarantine / node_modules（非可运行碎片）。
 */
const globbed = import.meta.glob<{ default: FragmentManifest }>(
  [
    '../../*/manifest.ts',
    '!../../_template/**',
    '!../../_quarantine/**',
    '!../../node_modules/**',
  ],
  { eager: true },
);

// 按 agentId 去重（glob 已按目录唯一，此处兜底防同一 agentId 多目录）。
const FRAGMENTS: FragmentManifest[] = [];
const registered = new Set<string>();
for (const mod of Object.values(globbed)) {
  const m = mod.default;
  if (!m?.agentId || registered.has(m.agentId)) continue;
  FRAGMENTS.push(m);
  registered.add(m.agentId);
}

const byId: Record<string, FragmentManifest> = {};
const aliasToId: Record<string, string> = {};
for (const f of FRAGMENTS) {
  byId[f.agentId] = f;
  for (const a of f.aliases || []) aliasToId[a] = f.agentId;
}

/** alias → 主 agentId(非 alias 原样返回)。用于兼容旧 agentId 会话。 */
export const resolveAgentId = (id: string): string => aliasToId[id] || id;

/** 取碎片 manifest(无碎片返回 null)。 */
export const getFragment = (id: string): FragmentManifest | null => byId[resolveAgentId(id)] || null;

/** 取呈现元数据(无碎片返回内置默认 color_family='data', view='chat')。fetchAgents 合并用。 */
export const getAgentMeta = (id: string): FragmentMeta =>
  getFragment(id) || { agentId: id, color_family: 'data', view: 'chat' };

/** 取碎片 AgentView 组件（v2 模式）。无碎片/无 AgentView 返回 null。 */
export const getAgentView = (id: string): ComponentType<AgentViewProps> | null =>
  getFragment(id)?.AgentView ?? null;

/** 按 agentId + phase 选气泡渲染器;无碎片/无该 phase → DefaultBubble(兜底)。
 *
 *  匹配顺序:① 精确匹配 renderers[phase] ② 前缀匹配(phase 含 `_` 时取 split('_')[0] 查 renderers,
 *  如 retrieval_工商注册信息摘要 → retrieval)③ renderers.default ④ DefaultBubble。
 *  前缀匹配支持并行节点 phase(retrieval_{node} 各自独立气泡,渲染器统一用 retrieval)。
 *
 *  @deprecated 迁移到 v2 AgentView 内自行管理气泡渲染，此函数仅保留供 AgentChatView（默认视图）使用 */
export const getBubbleRenderer = (id: string, phase?: string | null): ComponentType<BubbleProps> => {
  const f = getFragment(id);
  if (!f || !f.renderers) return DefaultBubble;
  // ① 精确匹配
  if (phase && f.renderers[phase]) return f.renderers[phase];
  // ② 前缀匹配:phase 含 _ 时取前缀(如 retrieval_xxx → retrieval)
  if (phase && phase.includes('_')) {
    const prefix = phase.split('_')[0];
    if (f.renderers[prefix]) return f.renderers[prefix];
  }
  // ③ default,④ DefaultBubble
  return f.renderers.default || DefaultBubble;
};
