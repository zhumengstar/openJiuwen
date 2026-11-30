import { getOrFallback, mutate } from './request';

/**
 * 报告编排器控制面 API（§12.6-① 双入口的 UI 直达侧）。
 *
 * 对应后端 ReportControlController：GET status + POST pause/resume/cancel/skip-block/modify-plan/inject-material。
 * 编排器不在 registry（未走编排器链路/已结束清理）→ 404 → getOrFallback 静默回 null（无 toast 噪音）。
 * 控制动词 UI 直达：省一轮 LLM 往返、不被对话层故障连坐（§12.6-① 双入口汇聚）。
 */

/** 编排器节点状态（章状态快照）。 */
export interface ReportNodeStatus {
  nodeId: string;
  type: string;       // draft / retrieve / assemble
  skill?: string;
  state: string;      // PENDING / RUNNING / COMPLETED / FAILED / SKIPPED
  phase?: string | null;
  summary?: string;
  skippedBlocks?: string[];
}

/** 编排器全景状态。controlState=RUNNING/PAUSED 表示报告后台仍在写。 */
export interface ReportStatus {
  sessionId: string;
  controlState: string;   // RUNNING / PAUSED / COMPLETED / CANCELLED / ...
  progress: string;       // 进度文本（如 "3/7"）
  nodes: ReportNodeStatus[];
  failedCount: number;
}

/** 控制动作受理结果。 */
export interface ControlResult {
  accepted: boolean;
  controlState: string;
  message: string;
}

/** 查编排器状态。无编排器（404）或异常 → null。 */
export async function getReportStatus(sessionId: string): Promise<ReportStatus | null> {
  return getOrFallback<ReportStatus | null>(
    `/api/report/${encodeURIComponent(sessionId)}/control/status`,
    null,
  );
}

/** 暂停：不再派发新章，进行中的章写完即停（协作式，§12.6-①）。无编排器→null。 */
export async function pauseReport(sessionId: string): Promise<ControlResult | null> {
  return mutate<ControlResult>('post', `/api/report/${encodeURIComponent(sessionId)}/control/pause`);
}

/** 恢复：暂停点续跑，已完成内容零重算。 */
export async function resumeReport(sessionId: string): Promise<ControlResult | null> {
  return mutate<ControlResult>('post', `/api/report/${encodeURIComponent(sessionId)}/control/resume`);
}

/** 终止：未启动章不再派发，已完成内容保留；停止报告后台（治"停止钮只停对话、报告继续烧 token"）。
 *  reason 可选，描述取消原因。 */
export async function cancelReport(sessionId: string, reason?: string): Promise<ControlResult | null> {
  return mutate<ControlResult>('post', `/api/report/${encodeURIComponent(sessionId)}/control/cancel`,
    reason ? { reason } : {});
}

/** 指令队列：写作中（hold）用户消息排队（§10.4 有事可做）。
 *  返回 {queued: true/false}。queued=false=无进行中编排器，应走正常 chat/stream。
 *  message 不 abort 当前 SSE 流，由 holdLoop 章边界 flush——DeepAgent 解析意图。 */
export async function queueMessage(sessionId: string, message: string): Promise<{ queued: boolean; message: string } | null> {
  return mutate<{ queued: boolean; message: string }>('post',
    `/api/report/${encodeURIComponent(sessionId)}/queue-message`, { message });
}

/** 扩搜（W1.5 检索计划卡「扩大搜索」）：取材前并入本章取材计划；已取材→预算受理（每章≤2次/
 *  单次≤3主题/每节≤1次）后自动单章重取重写（报告进行中则章末队列）。无编排器→null。 */
export async function expandSearchReport(
  sessionId: string,
  chapter: number,
  topics: string[],
): Promise<ControlResult | null> {
  return mutate<ControlResult>('post',
    `/api/report/${encodeURIComponent(sessionId)}/control/expand-search`, { chapter, topics });
}

/** ETA 估算（§10.5 有数可期）。无编排器/已终态→null。首次运行无历史用规则估算。 */
export interface ReportEta {
  controlState: string;
  totalChapters: number;
  completedChapters: number;
  currentChapterSkill: string | null;
  medianChapterSeconds: number;
  chapterRemainingText: string;   // "约 1 分钟"
  reportRemainingText: string;   // "约 5 分钟"
}

export async function getReportEta(sessionId: string): Promise<ReportEta | null> {
  return getOrFallback<ReportEta | null>(
    `/api/report/${encodeURIComponent(sessionId)}/control/eta`,
    null,
  );
}

