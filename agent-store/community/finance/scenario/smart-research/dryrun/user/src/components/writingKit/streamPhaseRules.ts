/**
 * 流式相位收口规则（纯函数，供 MainView 的流缓冲 / WritingAgentView 的完成判据与单测共用）。
 *
 * ## 2026-10-12 报障（123 灰度 demo_tenant_007）
 *
 * 现象：发起写作的瞬间、还在检索的时候，章节气泡就打勾了，过一会才转圈。
 * 截图实证：ch5 气泡**标题写「撰写中」、右侧图标却是绿勾**——同一消息、同一次渲染两处判据打架。
 * 标题走 progressTitle()（不看 streaming），图标走 WritingProgressBubble.isDone（多一条
 * `streaming===false`）→ 只有该条为真才会不一致。
 *
 * 而 `msg.streaming` 由 MainView 的 `streaming = !buf.closed.has(phase)` 写入，`buf.closed` 除
 * 「本相位收到 done/replace/reset」外，还会被下面这条启发式填充：**出现一个没见过的新相位 →
 * 此前前缀不同的相位视为已结束**。该启发式只豁免了写作家族(progress/chapter/chapter_outline/
 * retrieval)与 dialogue，**没豁免与写作全程交错的旁路相位**：
 *   - `thinking`：写手思考流（ReActChapterWriter → setThinkingSink → phase="thinking"），写作全程
 *     持续发；缓冲每轮 reset ⇒ 每轮都算「首次出现」⇒ 一出现就把正在写的 progress_chN / chapter_chN
 *     标成已结束（chapter_chN 被标结束还会让中栏/rail 提前判该章完成）；
 *   - `result`：可能中途出现（如「写作进行中，请勿重复提交」），且前端 chatMsgs 过滤不渲染 ⇒
 *     用户看到的是「凭空打勾」。
 *
 * 结论：这两者出现**都不代表写作序列的某相位已结束** ⇒ 不参与收口。写作序列的收口真值来源是后端
 * 自己的 done/replace/reset（章完成时发 progress_chN done + retrieval_chN done，见
 * OrchestratorController 章轮询；轮次结束由 onDone 兜底把全部消息标停）。
 */

/** 写作序列：同一章的「状态正文 / 章节正文 / 小节大纲 / 检索卡」交错到达，互不关闭。
 *  检索可视化起 retrieval 入族——retrieval_chN 卡片流与 chapter_chN 正文交错（写作期补检索），
 *  且检索卡自己的收口真值是后端章完成时补发的 retrieval_chN done，不靠"被后续相位顶掉"。 */
const WRITING_FAMILY = new Set(['progress', 'chapter', 'chapter_outline', 'retrieval']);
/** 旁路相位：与写作序列交错到达，出现它不代表既有相位结束 ⇒ 不关闭任何相位。 */
const SIDE_CHANNEL = new Set(['dialogue', 'thinking', 'result']);
/** 任何相位都不关闭它（对话气泡一问一答，独立于写作序列）。 */
const NEVER_CLOSED = new Set(['dialogue']);

const prefixOf = (phase: string) => phase.split('_')[0];

/**
 * 新相位首次出现时，缓冲里哪些既有相位应视为「已结束」。
 * @param newPhase 本帧首次出现的相位（如 progress_ch3 / thinking / dialogue）
 * @param existingPhases 缓冲里已有 token 的相位集合
 */
export function phasesClosedByNewPhase(newPhase: string, existingPhases: Iterable<string>): string[] {
  const prefix = prefixOf(newPhase);
  // 旁路相位（对话/思考/完成回执）不关闭任何相位——它们与写作全程交错，不代表谁结束
  if (SIDE_CHANNEL.has(prefix)) return [];
  const closed: string[] = [];
  for (const k of existingPhases) {
    const kPrefix = prefixOf(k);
    if (kPrefix === prefix) continue;                                          // 同前缀（并行节点）不互关
    if (WRITING_FAMILY.has(prefix) && WRITING_FAMILY.has(kPrefix)) continue;    // 写作序列内不互关
    if (NEVER_CLOSED.has(kPrefix)) continue;                                    // dialogue 不被任何相位关闭
    closed.push(k);
  }
  return closed;
}

/** 完成判据所需的章消息字段（与 types.Message 兼容，便于单测直接传字面量）。 */
export interface ChapterDoneProbe {
  phase?: string | null;
  content?: string | null;
  streaming?: boolean;
  stale?: boolean;
}

/**
 * 章节完成集合（progressDone）：驱动 `allChaptersDone` → 章气泡的「✓ 已完成」与中栏导出按钮。
 *
 * 判据 = 该章有正文 + 非流式 + **不是本轮待重写(stale)**。
 *
 * ⚠ `stale` 必须排除（2026-10-12 修）：后端 status=stale 时发 chapter_chN phase_event=stale，
 * 语义 =「上一轮的内容、本轮还没轮到」，中栏 rail 据此渲染成灰「待重写」（ReportPanel 的 done
 * 判据本就排除 stale）。旧实现这里不看 stale ⇒ 重写轮发起瞬间（还在检索、各章尚未开写）所有章
 * 都算完成 ⇒ allChaptersDone=true ⇒ 每个章气泡显示「✓ 已完成」，等各章真正开写（正文被 reset
 * 清空）才逐个变回转圈——正是「发起写作的瞬间就打勾，过一会才转圈」。
 */
export function progressDonePhases(messages: ChapterDoneProbe[]): Set<string> {
  const done = new Set<string>();
  for (const m of messages) {
    if (m.phase?.startsWith('chapter_ch') && m.stale !== true
        && (m.content || '').trim() && !m.streaming) {
      done.add(m.phase);
    }
  }
  return done;
}

/** 认领判定所需的既有消息字段（与 types.Message 兼容，便于单测直接传字面量）。 */
export interface ClaimProbe {
  phase?: string | null;
  roundClosed?: boolean;
  streaming?: boolean;
}

/**
 * 该 phase 是否「**按轮次分气泡**」：新轮次（前端每次发言的 started 事件会把既有气泡标
 * `roundClosed`）不认领上一轮的同 phase 气泡，而是新起一个。
 *
 * - `progress*`：一轮一套进度气泡（否则新报告/重写的进度会串进上一轮已完成的进度卡）；
 * - `thinking`：**2026-10-13 用户拍板「每轮的思考过程分开」**——此前 thinking 没有这个条件，
 *   新轮次直接覆盖上一轮思考气泡的内容，表现为「全局只有一个思考气泡、只留最新一轮」。
 */
export function isRoundScopedPhase(phase: string): boolean {
  return phase.startsWith('progress') || phase === 'thinking';
}

/**
 * 流缓冲累积时，既有的这条消息能否被本 phase **认领**（认领 = 内容原地增长；不认领 = 新建气泡）。
 *
 * 三种口径（对应 useStreamAccumulator.writeAccumulated 的 target 查找）：
 * - `progress*` / `thinking`：按轮次分——`roundClosed` 的旧气泡不认领（{@link isRoundScopedPhase}）；
 * - `dialogue`：一问一答——已停止流式（`streaming !== true`）的旧回复不认领，新回复开新气泡；
 * - 其余（`chapter_chN` / `chapter_outline_chN` 等）：找最后一条同 phase 覆盖（重写替换是期望行为）。
 */
export function canClaimMessage(curPhase: string, msg: ClaimProbe): boolean {
  if (msg.phase !== curPhase) return false;
  if (isRoundScopedPhase(curPhase) && msg.roundClosed) return false;
  if (curPhase === 'dialogue' && msg.streaming !== true) return false;
  return true;
}
