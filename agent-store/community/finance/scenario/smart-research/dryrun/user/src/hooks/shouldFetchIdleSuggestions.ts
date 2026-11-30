/**
 * 闲时联想触发谓词（纯函数，spec《闲时联想建议通道》§2.1/§5——测试锚，无 React 依赖）。
 *
 * 五条件全部 AND（任一假即不联想）：
 *   1. isStreaming true→false 下降沿（流刚结束）；
 *   2. 无未消费 quick_actions 动线气泡（L1 抑制 L2，上游 §10-9 对齐）；
 *   3. 轮次去重——最后一条 assistant 消息 ts ≠ 上次已生成 ts（防重渲染/轮询重复 fetch）；
 *   4. 会话 ≥2 条消息（冷会话不联想）；
 *   5. 无在途写作任务（断流兜底场景 daemon 保底写作中 isStreaming 假性归零，防误触发）。
 */
export function shouldFetchIdleSuggestions(args: {
  wasStreaming: boolean;
  isStreaming: boolean;
  pendingGroups: number;
  latestAiTs: number | null;
  lastFetchedAiTs: number | null;
  messageCount: number;
  writingInProgress: boolean;
}): boolean {
  if (!args.wasStreaming || args.isStreaming) return false; // 仅下降沿
  if (args.pendingGroups > 0) return false; // L1 抑制 L2
  if (args.latestAiTs == null || args.latestAiTs === args.lastFetchedAiTs) return false; // 轮次去重
  if (args.messageCount < 2) return false; // 冷会话
  if (args.writingInProgress) return false; // 在途写作不联想
  return true;
}
