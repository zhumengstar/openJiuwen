import type { ExplainabilityEvent } from '@/hooks/useExplainability';
import type { RatingEventView } from '@/hooks/useRatingResult';
import type { QaTabBadgeState } from '@/components/writingKit/QaTabBadge';
import { createdAtMs, REAL_QA_EVENT_TYPES } from '@/components/writingKit/eventFlow';

/**
 * 「接下来」行动作状态机（spec《接下来行合并》v3 §2.1，纯函数零 React 依赖——
 * shouldFetchIdleSuggestions 先例）。
 *
 * 生成隔离拍板②：动作 chips 全部由本函数从现成信号（qaTabState / useExplainability
 * events / useRatingResult events）派生，LLM 永不生成动作（后端 exclusion+stage 协议
 * 只管问句）。10 行状态表覆盖质检→优化→复检→评分→修订→复评全生命周期；发送词≠文案
 * 契约（执行映射见 WritingAgentView handleNextAction，锚 spec §2.3）。
 */

/** 动作 key 十一枚（v3 九枚+S2 rewriteNow 镜像 chip+S3 execList 清单确认期执行；v3：optCenter
 *  面板导航；P3② 起双文案——qa_pending 行带计数「待处理问题(N)」常驻、其余态随消息组追加
 *  通用「优化中心」，执行同 openPanel）。执行类型混合：发消息（qa/optimize/rate/reRate/reQa/
 *  revise/rewriteNow/execList）/纯前端导航（ratingTab/optCenter/export）——上游
 *  request_upload 先例。 */
export type NextStepActionKey =
  | 'qa' | 'optimize' | 'rate' | 'reRate' | 'reQa'
  | 'revise' | 'ratingTab' | 'optCenter' | 'export'
  | 'rewriteNow' | 'execList';

export interface NextStepAction {
  key: NextStepActionKey;
  label: string;
}

/** 报告阶段枚举（与后端 SuggestionController.STAGE_GUIDANCE 白名单六档逐一对应——
 *  跨栈契约，改枚举两侧同步）。 */
export type NextStepStage = 'draft_done' | 'qa_pending' | 'qa_clean' | 'rated' | 'revised' | 'optimized';

export interface NextStepArgs {
  writingStarted: boolean;
  isStreaming: boolean;
  /** qaTabState() 现成输出（badge 单源：never/running/done+pending） */
  qa: QaTabBadgeState;
  /** useExplainability 现成输出 events（QA_OPTIMIZE/REAL_QA 批在此流） */
  qaEvents: ExplainabilityEvent[];
  /** rated = result != null（hook 已归一空占位） */
  rating: { enabled: boolean; rated: boolean; events: RatingEventView[] };
  /** 消息流存在 anchor=optimization_center 组（quickActions 渲染态，刷新即失——与今日
   *  正文按钮同寿命，v3 §2.7；不新增持久化挂未决#6） */
  optCenterAvailable: boolean;
  /** S2《猜你想问与接下来行全链状态联动》（#42 P6）：定向重写意见在场未消费——
   *  rewritePlanFresh(rating.events) 派生（REWRITE_PLAN_CREATED 晚于 REWRITE_EXECUTED，
   *  与后端 RewriteRunLinkage「最新计划未被消费才受理」同构语义），刷新不失。 */
  rewritePlanAvailable: boolean;
  /** S3《猜你想问与接下来行全链状态联动》（P2-①）：optimize_list 组在场=清单已生成待
   *  确认——渲染态探测即可（执行入口时效短=清单快照 30 分钟 TTL，不要求持久），行 9 主
   *  行动随之变体。 */
  optimizeListAvailable: boolean;
}

const ms = (events: Array<{ createdAt?: string }>): number =>
  events.reduce((max, e) => Math.max(max, createdAtMs(e)), 0);

/**
 * 统一内容变更信号（v3，取代 v2 revisedAfterRating 单源——optimize/rewrite 两态并入单函数）：
 *
 * - **optimize**：QA_OPTIMIZE 晚于最后真质检批（REAL_QA_EVENT_TYPES）→ 已按优化清单修正、
 *   真身门复检未走。时序锚（WriteChapterTool 阶段2）：内嵌收敛复检非真身门不发 REAL_QA 事件、
 *   QA_OPTIMIZE 恒最后发——优化后信号必成立；手动重新质检后新 REAL_QA 批更晚，信号过期。
 * - **rewrite**：QA_REFRESHED 晚于最后 RATING_COMPLETED → 修订后质检事实已自动刷新
 *   （RewriteQaRefresher）。无 RATING_COMPLETED 而有 QA_REFRESHED → 保守 null（v2 边界延续）。
 * - 两分支并陈 → 较晚者胜（同时刻取 optimize，实测不可能）。
 */
export function lastContentChange(
  qaEvents: ExplainabilityEvent[],
  ratingEvents: RatingEventView[],
): 'optimize' | 'rewrite' | null {
  const lastOptimizeRaw = ms(qaEvents.filter((e) => e.eventType === 'QA_OPTIMIZE'));
  const lastRealQa = ms(qaEvents.filter((e) => REAL_QA_EVENT_TYPES.has(e.eventType ?? '')));
  const optimize = lastOptimizeRaw > lastRealQa ? lastOptimizeRaw : 0;

  const lastCompleted = ms(ratingEvents.filter((e) => e.action === 'RATING_COMPLETED'));
  const lastRefreshed = ms(ratingEvents.filter((e) => e.action === 'QA_REFRESHED'));
  const rewrite = lastCompleted > 0 && lastRefreshed > lastCompleted ? lastRefreshed : 0;

  if (optimize === 0 && rewrite === 0) return null;
  if (rewrite === 0) return 'optimize';
  if (optimize === 0) return 'rewrite';
  return rewrite > optimize ? 'rewrite' : 'optimize';
}

/** 评分新鲜度（行 8 门控，同函数族派生）：最后 RATING_COMPLETED 晚于 max(最后 QA_OPTIMIZE,
 *  最后 QA_REFRESHED)——评分后正文未变。真质检批不参比（重新质检不改正文，评分仍新鲜）。 */
export function ratingFresh(ratingEvents: RatingEventView[], qaEvents: ExplainabilityEvent[]): boolean {
  const lastCompleted = ms(ratingEvents.filter((e) => e.action === 'RATING_COMPLETED'));
  if (lastCompleted === 0) return false;
  const lastBodyChange = Math.max(
    ms(qaEvents.filter((e) => e.eventType === 'QA_OPTIMIZE')),
    ms(ratingEvents.filter((e) => e.action === 'QA_REFRESHED')),
  );
  return lastCompleted > lastBodyChange;
}

/** 定向重写意见在场（S2 镜像 chip 门控，与 lastContentChange 同族派生）：最后
 *  REWRITE_PLAN_CREATED 晚于最后 REWRITE_EXECUTED → 意见清单已生成且未被定向重写
 *  消费（多轮循环取最新，ms() 语义天然覆盖）；首份意见未执行（无 EXECUTED）亦在场。 */
export function rewritePlanFresh(ratingEvents: RatingEventView[]): boolean {
  const lastPlan = ms(ratingEvents.filter((e) => e.action === 'REWRITE_PLAN_CREATED'));
  const lastExecuted = ms(ratingEvents.filter((e) => e.action === 'REWRITE_EXECUTED'));
  return lastPlan > 0 && lastPlan > lastExecuted;
}

/**
 * 10 行状态表（spec v3 §2.1）派生动作+阶段。优先级链：
 * !writingStarted > isStreaming/qa running > contentChange(optimize>rewrite) >
 * rated·ratingFresh > qa done > qa never。optCenterAvailable 时所有非空行尾追加「优化中心」；
 * rewritePlanAvailable 时 rated/optimized/qa_clean 三行尾追加「按意见定向重写」镜像 chip（S2）；
 * optimizeListAvailable 时行 9 主行动变体「执行优化清单」（S3，清单确认期不再重复生成）。
 */
export function nextStepActions(args: NextStepArgs): { actions: NextStepAction[]; stage: NextStepStage | null } {
  const { writingStarted, isStreaming, qa, qaEvents, rating, optCenterAvailable, rewritePlanAvailable,
          optimizeListAvailable } = args;

  // 行 1：纯对话（写作未开始）→ 零动作零 stage，行退化为纯问句（现状不变）
  if (!writingStarted) return { actions: [], stage: null };

  // 行 3：流式/质检运行中 → 空（整行由渲染层隐藏；返回空做防御——qa running 仅流式中可达）
  if (isStreaming || qa.kind === 'running') return { actions: [], stage: null };

  const change = lastContentChange(qaEvents, rating.events);
  // 评分 chip 双文案单 key：已评分出「复评一下」（发送词同「评一下分」，#25 先例）
  const rateChip: NextStepAction = rating.rated
    ? { key: 'reRate', label: '复评一下' }
    : { key: 'rate', label: '评一下分' };
  // 定向重写镜像 chip（S2，#42 P6）：承接正文 rewrite_plan 组实例按钮的持久镜像——
  // 发送词≠文案（执行见 WritingAgentView case 'rewriteNow'：优先复用组内 action.message
  // 保留意见清单指纹 RP-xxx，组退场后回退模板话术）
  const rewriteNowChip: NextStepAction = { key: 'rewriteNow', label: '按意见定向重写' };

  let actions: NextStepAction[];
  let stage: NextStepStage;

  if (change === 'optimize') {
    // 行 4-6（v3 新增，解 v2 未决#1）：优化已执行——镜像后端 optimize_done 组 {再质检,再评分}，
    // 不再误导「生成优化清单(N)」重复优化；覆盖用户示例链「优化之后→评分」
    stage = 'optimized';
    actions = [{ key: 'reQa', label: '重新质检' }];
    if (rating.enabled) actions.push(rateChip);
    if (rewritePlanAvailable) actions.push(rewriteNowChip);
  } else if (change === 'rewrite') {
    // 行 7：修订后质检事实已自动刷新——复评看分数变化 + 导出交付
    stage = 'revised';
    actions = [
      { key: 'reRate', label: '复评一下' },
      { key: 'export', label: '导出报告' },
    ];
  } else if (rating.rated && ratingFresh(rating.events, qaEvents)) {
    // 行 8：已评分且评分新鲜（门控 v3 从「未修订」升级 ratingFresh——评分后优化过不误导
    // 生成修改意见，落行 9/10 带复评一下）
    stage = 'rated';
    actions = [
      { key: 'revise', label: '按评分建议生成修改意见' },
      { key: 'ratingTab', label: '查看评分卡' },
      { key: 'export', label: '导出报告' },
    ];
    if (rewritePlanAvailable) actions.push(rewriteNowChip);
  } else if (qa.kind === 'done') {
    if (qa.pending > 0) {
      // 行 9：质检有待处理项（未评分或评分过期）——优化主行动 + 面板常驻入口 +（启用）评分。
      // 「待处理问题(N)」（Phase 3 收编 P3②）：N=qa.pending 与页签 badge 同源；chip 复用
      // optCenter key（执行=openPanel 同映射零接线改动）——qaTabState 是 events 流派生的
      // 持久信号，刷新不失，顺带解接下来行 spec 未决#6（消息组渲染态入口刷新即失）。
      stage = 'qa_pending';
      actions = [
        // 清单确认期变体（S3，P2-①）：optimize_list 组在场=清单已生成待执行——主行动从
        // 「生成优化清单(N)」（点击只是再生成一遍清单，用户重复点实录）变体「执行优化清单」
        //（发 confirm_all 全序号 message 命中确定性路由 executeDeterministicOptimize，零新
        // 执行体）；组是渲染态刷新即失，退场后自然回落常规优化。不带 (N)：N 两可语义
        //（qa.pending=问题数 vs confirm_all=可批执行数），不误导。
        // 2026-10-16 文案改口径（1016问题4-B）：原「按质检结果优化(N)」——N=问题数、点击零修改
        // 只生成清单，用户实录「点了(23)怎么什么都没优化」；改「生成优化清单(N)」名副其实。
        // **发送词不变**（仍发「按质检结果优化」命中 QualityOptimizeTool 阶段1 确定性路由）。
        optimizeListAvailable
          ? { key: 'execList', label: '执行优化清单' }
          : { key: 'optimize', label: `生成优化清单(${qa.pending})` },
        { key: 'optCenter', label: `待处理问题(${qa.pending})` },
      ];
      if (rating.enabled) actions.push(rateChip);
    } else {
      // 行 10：质检无待处理项——（启用）评分；未启用给导出（交付出口）
      stage = 'qa_clean';
      actions = rating.enabled ? [rateChip] : [{ key: 'export', label: '导出报告' }];
      if (rewritePlanAvailable) actions.push(rewriteNowChip);
    }
  } else {
    // 行 2：写作已开始、从未质检——首质检引导
    stage = 'draft_done';
    actions = [{ key: 'qa', label: '质检一下' }];
  }

  // 拍板⑧：优化中心入口随行（optCenterAvailable=消息流有 optimization_center 组），
  // 只追加非空行（空行=纯问句行，不挂动作）。P3② 去重：qa_pending 行已带「待处理问题(N)」
  // 常驻入口（同 openPanel 执行），不再重复追加通用「优化中心」。
  if (optCenterAvailable && actions.length > 0
      && !actions.some((a) => a.key === 'optCenter')) {
    actions.push({ key: 'optCenter', label: '优化中心' });
  }
  return { actions, stage };
}
