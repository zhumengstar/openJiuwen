/**
 * 账本（token_usage）→ **业务智能体**维度的归集。
 *
 * <p>后端 2026-10-15 起给 `token_usage.agent_id` 加了**执行角色前缀**（`writer-` / `deepagent-` /
 * `collector-`，见 `AgentRoles.java`）：一份报告由写作 / 取材 / 协调三个角色分摊记账，账本里因此
 * 一个智能体会拆成 `writer-report_xxx`、`collector-report_xxx`、`deepagent-report_xxx` 三行。
 *
 * <p>概览页「业务智能体 Token 消耗 Top5」要的是**智能体**维度，所以先把三个角色归集回父智能体：
 * 否则同一个智能体会以两三条独立行挤进榜单，而且名字查不到（`agents.find(x => x.agentId === a.agentId)`
 * 拿带前缀的 id 永远匹配不上注册表）→ 榜单上只剩 `writer-report_1791508303284` 这种原始 id。
 *
 * <p>⚠️ 前缀清单与后端 `AgentRoles.ALL_PREFIXES` **必须一致**（改一边要同步另一边；
 * 同 `pages/callChain/MetricPanel.tsx` 的 `ROLE_SLOTS`）。
 *
 * <p>⚠️ **只认「父 id 确实是已注册智能体」的前缀**：`collector-__common__`（公共取材）、
 * 历史脏行 `collector-ivr-chapter-3` 这类父 id 不在注册表里，原样保留 —— 免得剥出一个
 * 更看不懂的半截 id，也免得把本该独立成行的东西合并进去。
 */

/** 执行角色前缀（与后端 `AgentRoles` 同步）。 */
export const ROLE_PREFIXES = ['deepagent-', 'writer-', 'collector-'];

/** 账本行（与 `types.ts` 的 `TokenStats.byAgent` 元素同形）。 */
export interface LedgerRow {
  agentId: string;
  tokens: number;
  totalCalls: number;
  successCalls: number;
  failedCalls: number;
}

/**
 * 账本 `agent_id` → 业务智能体 id。
 * 带角色前缀且父 id 已注册 → 剥前缀；否则（无前缀 / 父 id 未注册 / 空）原样返回。
 */
export function toBusinessAgentId(agentId: string, knownAgentIds: ReadonlySet<string>): string {
  for (const prefix of ROLE_PREFIXES) {
    if (agentId.startsWith(prefix)) {
      const parent = agentId.slice(prefix.length);
      if (parent && knownAgentIds.has(parent)) return parent;
    }
  }
  return agentId;
}

/**
 * 按业务智能体归集账本行（同一智能体的写作 / 取材 / 协调合并成一行），并按 token 降序。
 * 无前缀的行（`lead-intent`、未注册的历史行）各自成行，与归集前一致。
 */
export function aggregateByBusinessAgent(
  rows: readonly LedgerRow[],
  knownAgentIds: ReadonlySet<string>,
): LedgerRow[] {
  const acc = new Map<string, LedgerRow>();
  for (const r of rows) {
    const id = toBusinessAgentId(r.agentId || '', knownAgentIds);
    const cur = acc.get(id) || { agentId: id, tokens: 0, totalCalls: 0, successCalls: 0, failedCalls: 0 };
    cur.tokens += r.tokens || 0;
    cur.totalCalls += r.totalCalls || 0;
    cur.successCalls += r.successCalls || 0;
    cur.failedCalls += r.failedCalls || 0;
    acc.set(id, cur);
  }
  return [...acc.values()].sort((a, b) => b.tokens - a.tokens);
}

/**
 * 「业务智能体」**榜单**行：归集之后再**只保留已注册智能体**。
 *
 * <p>归集（{@link aggregateByBusinessAgent}）解决的是「同一智能体按角色拆成多行」，它会
 * **原样保留**父 id 未注册的行——那对「按 id 查表」的场景是对的（`AgentManage` 的
 * 「消耗 Token」列就是拿归集结果当 Map 查，未注册的行躺在 Map 里没人查，不会显示）。
 *
 * <p>但**榜单是「列出」而不是「查表」**：内部记账桶会以原始 id 直接混进
 * 「业务智能体 Token 消耗 Top5」，看着像业务智能体、其实不是——
 * `lead-intent`（lead 自己的意图识别调用，见 `LlmClient`）、
 * `collector-__common__`（公共取材，`CollectorAgent` 在父 report agent id 缺失时的兜底）。
 *
 * <p>口径与同页 KPI「总会话调用」对齐：那个本来就是 `agents.reduce(...)`，只统计已注册智能体。
 * ⇒ **榜单只展示智能体层面的消耗，内部链路不展示**（它们的 token 仍计入「Token 总消耗」KPI，
 * 所以百分比分母保持为全部 token，不做换算）。
 */
export function businessAgentRows(
  rows: readonly LedgerRow[],
  knownAgentIds: ReadonlySet<string>,
): LedgerRow[] {
  return aggregateByBusinessAgent(rows, knownAgentIds)
    .filter((r) => knownAgentIds.has(r.agentId));
}
