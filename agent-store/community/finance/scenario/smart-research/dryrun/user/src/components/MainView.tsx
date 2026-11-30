import { useState, useRef, useEffect, useCallback, type ComponentType } from 'react';
import { useNavigate } from 'react-router-dom';
import { Input, Button, Typography, Tag, Progress, message, Upload, Mentions, Dropdown } from 'antd';
import { SendOutlined, PaperClipOutlined, CloseOutlined, SettingOutlined, LoadingOutlined, RobotOutlined, LineChartOutlined, BankOutlined, PieChartOutlined, SafetyCertificateOutlined, DatabaseOutlined, FileTextOutlined } from '@ant-design/icons';
import type { Message, Thread } from '../types';
import type { AgentViewProps, UploadResult } from '../fragment-contract';
import { useConversationStore } from '../store/conversationStore';
import { useAppStore } from '../store/appStore';
import { useOptimizationCenterStore } from '../store/optimizationCenterStore';
import { streamChat } from '../services/chat';
import { cancelReport, queueMessage } from '../services/reportControl';
import { parseMention } from '../utils/router';
import { uploadFile } from '../services/upload';
import { fetchTopAgents } from '../services/resources';
import type { TopAgent } from '../services/resources';
import AgentChatView from './AgentChatView';
import WritingConfigModal from './WritingConfigModal';
import { listUserModels, getDefaultWriterModel } from '../services/userModels';
import type { UserModel } from '../services/userModels';
import { updateConversation } from '../services/conversations';
import { fetchUserKbs, uploadToKb } from '../services/userKb';
import KbSelector from './KbSelector';
import { Select } from 'antd';
import WritingAgentView from './WritingAgentView';
import ReportRecoveryBanner from './ReportRecoveryBanner';
import { useReportRecovery } from '../hooks/useReportRecovery';
import { getFragment } from '../fragmentRegistry';
import { getOrFallback } from '../services/request';
import type { WritingManifest, WritingChapter } from '../fragment-contract';
import { WritingProgressBubble, WritingResultBubble, WritingChapterBubble, TracePlaceholderCard } from './writingKit';
import { phasesClosedByNewPhase, canClaimMessage } from './writingKit/streamPhaseRules';
import { consumeQuickActionClick } from './QuickActions';

const { Title, Paragraph } = Typography;

/** 常用智能体卡片：color_family → 业务语义图标（每入口专属语义图标；manifest 无 icon 字段，family 是唯一语义维度） */
const FAMILY_ICON: Record<string, ComponentType> = {
  invest: LineChartOutlined,
  credit: BankOutlined,
  wealth: PieChartOutlined,
  risk: SafetyCertificateOutlined,
  data: DatabaseOutlined,
};

/** 自由写作智能体的 agentId。**全局唯一**（后端 `AgentBuilderService` 护栏保证），
 *  且在常用智能体行里**固定钉在第一位**——故渲染 topAgents 时必须把它滤掉，否则重复。
 *  ⚠ 为什么必须显式滤：`/api/user/top-agents` 的口径是「本人近 30 天 top3，不足回落全站 top」，
 *  而自由写作一旦被用得多就会进这个榜 —— 2026-10-09 实测：同事连测多轮后他的 top3 里有它，
 *  页面上就出现**两个「自由写作」**（一个固定芯片 + 一个 top 芯片）。全站回落那条意味着
 *  用的人一多，这个重复会落到所有人头上，不是个人数据问题。 */
const FREE_WRITING_AGENT_ID = 'free_report_v1';

/** 已上传文件(显示标签 + 发消息时后端按 sessionId 收集) */
interface UploadedFile { name: string; ref: string; }
/** 上传中文件(进度) */
interface UploadingFile { name: string; percent: number; }

/**
 * 流式累积器 — 框架只负责按 phase 归组数据，不管理气泡状态。
 * 碎片通过 msg.phase_event 自行决定渲染（打勾/转圈/收起）。
 */
function useStreamAccumulator() {
  // 按 tid（会话）隔离的累积缓冲，支持多会话并发 stream 互不串台。
  // 每个 tid 一份：text(phase→text)、events(phase→phaseEvent)、closed(已结束 phase 集合)、stale(待重写 phase 集合)、
  // sections(phase→(sectionId→节文本)，2026-09-22 按节渲染协议)。
  // 旧实现是组件级单 Map，两个会话并发写相同 phase（如 chapter_ch1）会互相覆盖 → 内容串台。
  const buffersRef = useRef<Map<string, {
    text: Map<string, string>; events: Map<string, string>; closed: Set<string>; stale: Set<string>;
    sections: Map<string, Map<string, string>>;
  }>>(new Map());
  const rafRef = useRef<Map<string, number | null>>(new Map());  // 按 tid 的 RAF 句柄
  // 差量写台账（2026-09-23 渲染风暴治理）：tid → phase → 上次写入的 (text, phaseEvent, streaming)
  // 三元组。writeAccumulated 每 50ms flush 对缓冲区里【所有】phase 生成新消息对象——历史会话重放后
  // 20+ phase 每次 flush 全量换身份 → React 全量 diff + 全树 memo 比对。三元组不变=渲染输出不变，跳过写。
  const lastWrittenRef = useRef<Map<string, Map<string, { text: string; ev: string | null; streaming: boolean }>>>(new Map());
  // 当前活跃 stream 的 tid（发起 streamChat 时由 applyToken 记录）。
  // flush() 用它而非 currentThreadId：stream 结束时用户可能已切到别的会话，
  // 若用 currentThreadId 会把残留累积写到错误的会话（EDD 内容串到投价）。
  const activeTidRef = useRef<string | null>(null);

  /** 取/建指定 tid 的缓冲。 */
  const bufOf = (tid: string) => {
    let b = buffersRef.current.get(tid);
    if (!b) { b = { text: new Map(), events: new Map(), closed: new Set(), stale: new Set(), sections: new Map() }; buffersRef.current.set(tid, b); }
    return b;
  };

  /** 按节渲染排序（2026-09-22）：_preamble（章标题/引言）最前，编号节按数字分段比较
   *  （"1.3" < "1.3.1" < "1.4"），非编号节排后（保持插入序）。 */
  const sectionOrder = (a: string, b: string): number => {
    if (a === '_preamble') return -1;
    if (b === '_preamble') return 1;
    const numeric = (s: string) => /^(\d+)(\.\d+)*$/.test(s);
    if (!numeric(a) || !numeric(b)) {
      if (numeric(a)) return -1;
      if (numeric(b)) return 1;
      return 0;
    }
    const pa = a.split('.').map(Number);
    const pb = b.split('.').map(Number);
    for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
      const va = pa[i] ?? -1, vb = pb[i] ?? -1;
      if (va !== vb) return va - vb;
    }
    return 0;
  };

  /** 节缓冲 → 整章 markdown（按大纲节序拼装；空节跳过）。Message.content 仍是单字符串，
   *  下游渲染组件（ReportPanel/气泡/溯源）零改动——"打在正确位置"由拼装顺序保证。 */
  const joinSections = (m: Map<string, string>): string => {
    const keys = [...m.keys()].sort(sectionOrder);
    const parts: string[] = [];
    for (const k of keys) {
      const v = m.get(k);
      if (v && v.trim()) parts.push(v);
    }
    return parts.join('\n\n');
  };

  /** 把指定 tid 的所有 phase 累积文本批量写入 store。phaseEvent 非空时一并写入对应 phase 的 phase_event。 */
  const writeAccumulated = (tid: string) => {
    const buf = buffersRef.current.get(tid);
    if (!buf || (buf.text.size === 0 && buf.events.size === 0 && buf.stale.size === 0 && buf.sections.size === 0)) return;
    const phaseMap = new Map(buf.text);
    const eventMap = new Map(buf.events);
    const staleSet = new Set(buf.stale);
    const sectionsMap = new Map(buf.sections);
    let lwMap = lastWrittenRef.current.get(tid);
    if (!lwMap) { lwMap = new Map(); lastWrittenRef.current.set(tid, lwMap); }
    useConversationStore.setState((s) => {
      const t = s.threads[tid];
      if (!t) return s;
      let msgs = [...(t.messages || [])];

      for (const [curPhase, rawText] of phaseMap) {
        // 按节渲染（2026-09-22）：该 phase 有节缓冲时，正文=按大纲节序拼装的单字符串——
        // 位置正确性由拼装顺序保证，下游渲染单字符串的组件全部零改动
        const secMap = sectionsMap.get(curPhase);
        const curText = secMap ? joinSections(secMap) : rawText;
        const phaseEvent = eventMap.get(curPhase) || null;
        // 已结束的 phase 不再 streaming（done 信号或被后续 phase 接替）。否则缓冲区里历史 phase
        // 每次重写都被标记 streaming:true，章节写完后状态栏仍不显示完成。
        const streaming = !buf.closed.has(curPhase);
        // 差量写：与上次写入完全一致 → 跳过（store 消息保持旧身份，React/memo 零工作量）。
        // 注意 phaseEvent 生命周期写入后即从 buf.events 删除（:applyToken flush 段），下一帧
        // phaseEvent=null 与台账 'done' 不一致会多写一帧——语义无害（spread 不带 phase_event 不清旧值）。
        const lw = lwMap.get(curPhase);
        if (lw && lw.text === curText && lw.ev === phaseEvent && lw.streaming === streaming) continue;
        // 纯进度气泡(phase='progress'/'progress_chN')只认领本轮(!roundClosed)——同会话第二次写报告/
        // 重写章节时新起进度气泡（含章节状态卡），不追加到上一轮已完成的进度气泡（否则写示例科技公司的进度
        // 会串到示例会话已完成气泡，重写第一章时旧"ch1 已完成"卡被原地改写、无新气泡）。
        // chapter_chN/chapter_outline_chN 等保持找最后一条同 phase 覆盖（写示例科技公司/重写第一章替换中间栏
        // 章节，期望行为——重写清空旧正文流式新内容，中栏替换）。
        // 认领规则统一在 writingKit/streamPhaseRules.canClaimMessage（纯函数 + 单测）：
        //   · progress* / thinking 按轮次分气泡（2026-10-13 用户拍板「每轮的思考过程分开」——
        //     thinking 此前无此条件，新轮次直接覆盖上一轮思考内容，全局只有一个思考气泡）；
        //   · dialogue 一问一答（已停止流式的不认领，新回复开新气泡）；
        //   · chapter_chN/chapter_outline_chN 等仍找最后一条同 phase 覆盖（重写替换是期望行为）。
        let targetIdx = -1;
        for (let i = msgs.length - 1; i >= 0; i--) {
          if (msgs[i].role === 'assistant' && canClaimMessage(curPhase, msgs[i])) { targetIdx = i; break; }
        }
        const isDialogue = curPhase === 'dialogue';
        if (targetIdx >= 0) {
          // dialogue 已 done（closed）：不把同帧累积的 content 追加到旧气泡——
          // 否则 done 和下一轮首 token 同帧时，新回复会追到旧气泡（重复显示）。
          // done 只标停旧气泡，新内容（若 buf.text 有残留）走 else 新建独立气泡。
          if (isDialogue && buf.closed.has(curPhase)) {
            msgs[targetIdx] = { ...msgs[targetIdx], streaming: false, stale: false, ...(phaseEvent ? { phase_event: phaseEvent } : {}) };
          } else {
            // 有真实内容更新 → 清 stale（该章开始重写/已产出新内容，不再是"待重写"）
            msgs[targetIdx] = { ...msgs[targetIdx], content: curText, streaming, stale: false, ...(phaseEvent ? { phase_event: phaseEvent } : {}) };
          }
        } else {
          const last = msgs[msgs.length - 1];
          if (last && last.role === 'assistant' && last.phase == null && !last.content) {
            msgs[msgs.length - 1] = { ...last, content: curText, phase: curPhase, streaming, stale: false, roundClosed: false, ...(phaseEvent ? { phase_event: phaseEvent } : {}) };
          } else {
            // dialogue 是独立对话气泡，不标停其它 streaming 消息（否则会把正在写的 chapter 标停）
            if (last && last.role === 'assistant' && last.streaming && last.phase !== curPhase
                && curPhase !== 'dialogue') {
              msgs[msgs.length - 1] = { ...last, streaming: false };
            }
            msgs.push({ role: 'assistant', content: curText, agent: last?.agent, ts: Date.now(), streaming, stale: false, phase: curPhase, roundClosed: false, ...(phaseEvent ? { phase_event: phaseEvent } : {}) });
          }
        }
        lwMap.set(curPhase, { text: curText, ev: phaseEvent, streaming });
      }
      // 重写轮"待重写"标记：不碰内容，仅把对应 chapter 消息标 stale（绿✓ → 灰"待重写"）
      for (const sp of staleSet) {
        for (let i = msgs.length - 1; i >= 0; i--) {
          if (msgs[i].role === 'assistant' && msgs[i].phase === sp) {
            msgs[i] = { ...msgs[i], stale: true };
            break;
          }
        }
      }
      return { threads: { ...s.threads, [tid]: { ...t, messages: msgs } } };
    });
    buf.stale.clear();  // stale 标记已消费
  };

  const applyToken = (tid: string, token: string, phase: string | null, phaseEvent: string | null) => {
    // 记录当前活跃 stream 的 tid，供 flush() 用（而非 currentThreadId，防切会话后串台）
    activeTidRef.current = tid;
    const buf = bufOf(tid);
    const phaseKey = phase ?? '';
    // 重写轮"待重写"标记（2026-09-09）：不碰正文内容，只打 stale 标记（writeAccumulated 里 set stale=true）。
    // 该章真正开写时其内容更新（phaseMap 分支）会自动清 stale。
    if (phaseEvent === 'stale') {
      buf.stale.add(phaseKey);
      const raf = rafRef.current.get(tid);
      if (raf != null) { clearTimeout(raf); rafRef.current.set(tid, null); }
      writeAccumulated(tid);
      buf.stale.delete(phaseKey);
      return;
    }
    // 新 phase 出现 → 此前缓冲区里【不同前缀】的 phase 视为已结束（被后续阶段接替）。
    // 收口规则统一在 writingKit/streamPhaseRules.phasesClosedByNewPhase（纯函数 + 单测），
    // 2026-10-12 修：thinking/result 这类与写作全程交错的旁路相位不再关闭写作序列
    // （否则正在写的 progress_chN/chapter_chN 被标成"已结束"→ 章气泡提前打勾，报障见该文件头注）。
    // done 信号 → 该 phase 已结束。两者共同维护 buf.closed。
    if (!buf.text.has(phaseKey)) {
      for (const k of phasesClosedByNewPhase(phaseKey, buf.text.keys())) {
        buf.closed.add(k);
      }
    }
    // done 或 replace → 该 phase 已结束。replace 是 IVR 章节落盘完整正文补全/终稿整段替换，章节已写完，
    // 同样应关闭（否则流式期间 streaming 一直 true，章节完成态不闭环）。
    // reset（2026-09-16）：重写清空/骨架清除信号——只清内容并恢复 streaming，不关卡片。
    // 旧实现重写清空发 replace，被"replace=写完"语义误关 → 重写全程显示"已完成"+骨架占位，
    // 正文直到章末才一把出（新开会话不发该信号，故仅重写场景可见）。
    // 按节渲染（2026-09-22）：该章已进入按节模式（收到过 chapter_section 事件）时，
    // legacy chapter_chN 正文增量被忽略（后端 sections=1 会话也不再发正文流——双保险防降级会话双写）。
    // 生命周期信号照常：reset 清节缓冲、replace 退出按节模式按整段处理（恢复语义）、done 关卡片。
    if (!phaseEvent && buf.sections.has(phaseKey)) return;
    if (phaseEvent === 'done' || phaseEvent === 'replace') buf.closed.add(phaseKey);
    // 累积到对应 phase。replace 信号（IVR chapter_done 拉落盘 body 补 [ivr_xxx]）整段替换，
    // reset 清空重开（后续骨架/正文追加走打字机），其余追加保留打字机效果。
    if (phaseEvent === 'reset') {
      buf.closed.delete(phaseKey);
      buf.text.set(phaseKey, '');
      buf.sections.delete(phaseKey);  // 按节缓冲一并清（重写清屏后由后续 section set 重建）
    } else if (phaseEvent === 'replace') {
      buf.text.set(phaseKey, token);
      buf.sections.delete(phaseKey);  // 整段替换覆盖按节内容（断线恢复快照语义），退出按节模式
    } else {
      const existing = buf.text.get(phaseKey) || '';
      buf.text.set(phaseKey, existing + token);
    }

    if (phaseEvent) {
      buf.events.set(phaseKey, phaseEvent);
      // 生命周期信号：立即 flush（取消该 tid 的待执行 RAF）
      const raf = rafRef.current.get(tid);
      if (raf != null) { clearTimeout(raf); rafRef.current.set(tid, null); }
      writeAccumulated(tid);
      // flush 后清除已处理的 phaseEvent（内容保留在 store 中）
      buf.events.delete(phaseKey);
      // dialogue done 后从缓冲删除该 phase——防止后续 RAF flush（progress/chapter 推送触发）
      // 重复处理已 closed 的 dialogue（dialogueNewMsg=true）反复新建同内容消息（重复 N 次 bug）
      if (phaseKey === 'dialogue' && phaseEvent === 'done') {
        buf.text.delete(phaseKey);
        buf.closed.delete(phaseKey);
      }
    } else if (rafRef.current.get(tid) == null) {
      // setTimeout 而非 requestAnimationFrame（2026-09-22 后台标签页修复）：RAF 在后台 tab 被
      // 浏览器冻结——块级重写场景里清屏（立即 flush）生效而保留区回填/流式正文（RAF）全部
      // 停摆，用户看到"整章清空"直到终稿 replace 才恢复。setTimeout 后台限流 ≥1s 但仍会
      // 执行；前台 50ms 对正文流式渲染足够平滑。writeAccumulated 幂等（整缓冲重写）。
      rafRef.current.set(tid, setTimeout(() => {
        rafRef.current.set(tid, null);
        writeAccumulated(tid);
      }, 50));
    }
  };

  /** 按节正文（2026-09-22 按节渲染协议，chapter_section 命名事件）：
   *  delta=该节缓冲追加（打字机，与后端伪流式节拍配合）；set=整节替换（保留区基线/骨架占位/终稿校正）；
   *  reset=清空该节（重写目标区/占位让位）。拼装发生在 writeAccumulated（joinSections）。
   *  set/reset 即时 flush（保留区"立即可见"，v6.6 形态语义），delta 走 50ms 批量。 */
  const applySection = (tid: string, phase: string | null, sectionId: string, text: string, signal: string) => {
    activeTidRef.current = tid;
    const buf = bufOf(tid);
    const phaseKey = phase ?? '';
    let secMap = buf.sections.get(phaseKey);
    if (!secMap) { secMap = new Map(); buf.sections.set(phaseKey, secMap); }
    // phase 首次进入缓冲（保证 writeAccumulated 的 phase 循环认领到该章）
    if (!buf.text.has(phaseKey)) buf.text.set(phaseKey, '');
    if (signal === 'reset') {
      secMap.set(sectionId, '');
    } else if (signal === 'set') {
      secMap.set(sectionId, text);
    } else {
      secMap.set(sectionId, (secMap.get(sectionId) || '') + text);
    }
    if (signal === 'set' || signal === 'reset') {
      // 生命周期级：立即 flush（取消该 tid 的待执行定时器）
      const raf = rafRef.current.get(tid);
      if (raf != null) { clearTimeout(raf); rafRef.current.set(tid, null); }
      writeAccumulated(tid);
    } else if (rafRef.current.get(tid) == null) {
      rafRef.current.set(tid, setTimeout(() => {
        rafRef.current.set(tid, null);
        writeAccumulated(tid);
      }, 50));
    }
  };

  const flush = () => {
    // 取消所有 tid 的待执行 RAF
    for (const raf of rafRef.current.values()) {
      if (raf != null) clearTimeout(raf);
    }
    rafRef.current.clear();
    // flush 时把剩余的累积写入 store
    // 用 activeTidRef（发起 stream 的 tid）而非 currentThreadId：stream 结束时用户可能已切会话，
    // 用 currentThreadId 会把残留累积写到错误的会话（EDD 内容串到投价）。
    const tid = activeTidRef.current || useConversationStore.getState().currentThreadId;
    if (tid) writeAccumulated(tid);
    // 清空所有会话的累积缓冲（refreshThread 会从后端重载完整数据）
    buffersRef.current.clear();
  };

  /** 新轮次开始时清空当前 tid 的累积器，避免新轮次 phase token 串到旧气泡 */
  const reset = () => {
    const tid = activeTidRef.current;
    if (tid) buffersRef.current.delete(tid);
  };

  return { applyToken, applySection, flush, reset };
}

/** 功能开关：写作配置入口显示与否。
 *  2026-09-06 用户反馈先隐藏（功能保留，WritingConfigModal 仍在，置 true 即恢复）：
 *  ① 标题栏「写作配置」按钮 ② onOpenConfig 下发（WritingAgentView 工作区按钮按此条件渲染）。 */
const SHOW_WRITING_CONFIG = false;

/**
 * 主区 — 欢迎页 + 对话流一体(按 currentThreadId 切换,不跳页)。
 *
 * - 无 currentThreadId:欢迎页模式(欢迎语 + 输入框 + 典型任务)
 * - 有 currentThreadId:对话流模式(消息气泡 + 输入框,streamChat SSE)
 *
 * 点「聊天」菜单 = 清空 currentThreadId → 回欢迎页(不建空会话)。
 * 发消息时才 createThread(首条消息触发创建)。
 *
 * 渲染委托:消息气泡由 MessageRenderer 按 agentId+phase 选碎片渲染器,无碎片走 DefaultBubble。
 * 左侧外壳不变,仅右侧气泡样式随子智能体变化。
 */
/** /api/report-outline 响应（运行时写作结构探测 + 能力勾选门控用） */
interface ReportOutlineResp {
  agentId?: string;
  agentName?: string;
  /** DB 是否存在该 agentId 的已发布定义：false = 勾选字段不可信（全 false 可能只是定义缺失），手写碎片不门控 */
  defFound?: boolean;
  traceability?: boolean;
  thoughtChain?: boolean;
  qa?: boolean;
  rating?: boolean;
  chapters?: WritingChapter[];
  /** 自由写作（v5 §3.2 L3）：会话大纲状态。'draft'=L2 草案待确认，'frozen'=L3 已冻结。
   *  存量 def 不返回该字段（undefined）。 */
  outlineStatus?: 'draft' | 'frozen';
  /** def 是否勾选了知识库（rag）检索渠道（统一知识库多选 2026-10-09）：true 才显示选库器。
   *  fail-closed——undefined（旧后端/请求失败）一律不显示。 */
  kbEnabled?: boolean;
  /** 推导图支持面（2026-10-11）：def 技能族是否被 ExplainabilityController 推导 spec 覆盖
   *  （due-diligence-* 与 edd-chapter-*）。false = 推导图结构性为空（投价/自由写作等）→
   *  可解释性默认视图切「过程事件」。undefined（旧后端）= 维持默认推导图（fail-open）。 */
  derivationSupported?: boolean;
}

/**
 * 按会话 agent 现取 report-outline（2026-09-13 从 useRuntimeWritingManifest 抽出共享）：
 * lead 现读 DB 已发布定义的 capabilities + 章节结构。
 * 返回 null = 未加载/切换会话那一帧 → 调用方一律按"勾选未知"处理（fail-open）。
 */
function useReportOutline(agentType: string | null | undefined, sessionId?: string | null): ReportOutlineResp | null {
  // 数据带 key 存储而非裸数据：切换会话的那一帧（effect 尚未重跑）若直接复用旧 state，
  // 会把上一个 agent 的三栏/章节闪现到当前会话（多智能体切换串台）——渲染期按 key 比对，
  // 不匹配一律按"未探测"处理（null），保证任何一帧都只用当前 agent 的数据。
  const [state, setState] = useState<{ key: string | null; outline: ReportOutlineResp | null }>({ key: null, outline: null });
  // F2（v5 §3.3）：自由写作章节在 confirm 后才定 → 请求须带会话 id。key 一并带 sessionId，
  // 同一 agent 换会话时按 key 失配重取（否则沿用上一会话的章节 = 串台）。
  const reqKey = agentType ? `${agentType}::${sessionId ?? ''}` : null;
  useEffect(() => {
    if (!agentType || !reqKey) {
      setState({ key: null, outline: null });
      return;
    }
    let alive = true;
    // 请求失败回落 {}：全字段 undefined → 勾选"未知"→ 手写碎片不门控（fail-open）
    getOrFallback<ReportOutlineResp>(
      `/api/report-outline/${encodeURIComponent(agentType)}`
        + (sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : ''),
      {},
    ).then((d) => {
      if (!alive) return;
      setState({ key: reqKey, outline: d });
    });
    return () => { alive = false; };
  }, [agentType, reqKey, sessionId]);
  return state.key === reqKey ? state.outline : null;
}

/** 无碎片 agent 的框架三栏兜底 manifest（新发布智能体免部署立即三栏；非写作 agent 无章节 → null）。 */
function buildRuntimeManifest(outline: ReportOutlineResp | null, thread?: Thread | null): WritingManifest | null {
  if (!outline) return null;
  const chs = (outline.chapters ?? []).filter((c) => !!c && typeof c.id === 'string' && typeof c.label === 'string');
  if (chs.length === 0) return null;
  return {
    chapters: chs,
    renderers: {
      progress: WritingProgressBubble,
      result: WritingResultBubble,
      // 右栏章节气泡角标化（2026-09-16 报障修复）：勾选溯源且有 thread 时缺省 chapter
      // 气泡接 CitedReportBody（与中栏同口径）；未勾溯源 → 维持 DefaultBubble 零变化。
      ...(outline.traceability && thread ? { chapter: WritingChapterBubble } : {}),
    },
    cards: {
      ...(outline.traceability ? { trace: TracePlaceholderCard } : {}),
    },
    // 思维链并入可解释性（thought_chain 勾选驱动 explainability 页签）；质检页签跟随
    // capabilities.quality_gate；评分页签跟随 capabilities.rating
    ...(outline.thoughtChain ? { explainability: true } : {}),
    ...(outline.qa ? { qa: true } : {}),
    ...(outline.rating ? { rating: true } : {}),
    // 推导图不支持的场景（derivationSupported=false，投价/自由写作等）：可解释性默认视图
    // 切「过程事件」——event_log THOUGHT_STAGE 真数据都有，推导图只出空态卡。
    ...(outline.derivationSupported === false ? { explainabilityDefaultView: 'events' as const } : {}),
    hideUndeclaredCards: true,
    export: { filename: `${outline.agentName || '报告'}.pdf` },
  };
}

/**
 * 能力∧声明 合并（2026-09-13 手写碎片页签接编排勾选）：碎片声明仍是必要条件，勾选成为第二必要条件。
 * 只有勾选<b>显式 false</b> 才摘页签/卡；undefined（未加载/请求失败/旧后端缺字段/defFound=false）一律
 * 保留声明（fail-open）——EDD 存量 def 勾选缺失或 outline 抖动时页签不消失。
 * cards 与开关两条路径都要处理：CARD_VISIBLE 是 `||` 语义（!!w.explainability || !!w.cards?.explainability），
 * 只降级开关会漏掉定制卡。浅拷贝 cards 防污染 fragmentRegistry 的 manifest 单例。
 */
function mergeWritingCapabilities(w: WritingManifest, o: ReportOutlineResp): WritingManifest {
  const cards = w.cards ? { ...w.cards } : w.cards;
  if (cards) {
    if (cards.trace && o.traceability === false) cards.trace = undefined;
    if (cards.explainability && o.thoughtChain === false) cards.explainability = undefined;
    if (cards.qa && o.qa === false) cards.qa = undefined;
    if (cards.rating && o.rating === false) cards.rating = undefined;
  }
  return {
    ...w,
    cards,
    explainability: w.explainability ? o.thoughtChain !== false : w.explainability,
    qa: w.qa ? o.qa !== false : w.qa,
    rating: w.rating ? o.rating !== false : w.rating,
    // 推导图支持面（2026-10-11）：outline 明说 false（投价/自由写作等技能族）→ 默认视图
    // 切「过程事件」；undefined（旧后端）保留碎片自声明。碎片 manifest 是单例，只在返回
    // 新对象上写字段，不污染 registry（与上方 cards 浅拷贝同理）。
    explainabilityDefaultView: o.derivationSupported === false ? 'events' : w.explainabilityDefaultView,
  };
}

export default function MainView() {
  const [input, setInput] = useState('');
  const [sending, setSending] = useState(false);
  const [uploadedFiles, setUploadedFiles] = useState<UploadedFile[]>([]);
  const [uploadingFiles, setUploadingFiles] = useState<UploadingFile[]>([]);
  // 写作配置弹窗
  const [showConfigModal, setShowConfigModal] = useState(false);
  // M3 写作模型卡：用户模型列表（我的模型页维护）+ 会话覆盖切换 + 系统默认写作模型（placeholder 展示）
  const [userModels, setUserModels] = useState<UserModel[]>([]);
  const [defaultWriterModel, setDefaultWriterModel] = useState('');
  // 未命中业务智能体时,欢迎页闲聊气泡列表(多轮,用户输入+AI回复,落库到独立会话不切视图)
  const [chatBubbles, setChatBubbles] = useState<{ role: 'user' | 'assistant'; content: string; streaming?: boolean }[]>([]);
  // 欢迎页滚动容器 ref：闲聊气泡更新时滚到底（外层是唯一滚动源——气泡区不再内滚，治双滚动条 2026-10-08）
  const welcomeScrollRef = useRef<HTMLDivElement | null>(null);
  useEffect(() => {
    const el = welcomeScrollRef.current;
    if (el && chatBubbles.length > 0) el.scrollTop = el.scrollHeight;
  }, [chatBubbles]);
  // 欢迎页意图识别中:发消息后等 lead 路由(started/smalltalk)期间,留在欢迎页显示 loading,
  // 不立即弹气泡(避免先跳到"临时聊天页"再跳三栏)。started→跳三栏;smalltalk→才弹气泡。
  const [routing, setRouting] = useState(false);
  // 闲聊会话 tid(落库用,同一闲聊会话续聊;命中业务后清空)
  const smalltalkTidRef = useRef<string | null>(null);
  // 欢迎页「调用次数最多 top3 智能体」卡片（点击在输入框插 @xxx，发消息走 @提及路由）
  const [topAgents, setTopAgents] = useState<TopAgent[]>([]);
  // 欢迎页**待上传**文件（2026-10-12 修「附件没带进会话」）：欢迎页不再立即上传——
  // 那时还没有会话 id，后端 /api/upload 无 sessionId 会 ensureSession **建一个孤儿会话**，
  // 首条消息随后又建另一个会话 → 附件引用留在孤儿会话里，自由写作 read_template 报「未上传模板」
  // （实测：上传落到孤儿会话，实际会话不一致，导致附件引用错位）。
  // 改为暂存 File，等 doSend 定下 tid 再上传，附件必然落在真正的会话里。
  const [pendingFiles, setPendingFiles] = useState<File[]>([]);
  const abortRef = useRef<AbortController | null>(null);  // 流式终止
  // 统一知识库多选（2026-10-09，原公司库·会话级隔离 D1/D2）：待绑定选择 ref+state 双轨——
  // ref 供 useCallback 的 sendConversation 发送时读最新值（不进 dep 数组、不重建回调），
  // state 供选择器渲染。选择随首条携带它的消息"消费"（consumePendingKbs），不跨会话滞留，
  // 防上一会话选了 A 知识库、新会话忘改导致 B 报告绑上 A 库资料。
  const [pendingKbs, setPendingKbsState] = useState<string[]>([]);
  const pendingKbsRef = useRef<string[]>([]);
  const setPendingKbs = useCallback((v: string[]) => {
    pendingKbsRef.current = v;
    setPendingKbsState(v);
  }, []);
  /** 发送时应携带的知识库集（KB 路由名）：会话已绑定 → []（D2 禁换，后端 bindIfAbsent 幂等拒绝）；
   *  未绑定 → 当前待选（[]=不绑定，仅智能体自带库）。 */
  const kbsForSend = useCallback((tid: string): string[] => {
    const t = useConversationStore.getState().threads[tid];
    return t?.selected_kb && t.selected_kb.length > 0 ? [] : pendingKbsRef.current;
  }, []);
  /** 待选已随本条消息消费：清待选 + 乐观标记本地会话（流中即显 🔒 锁定 Tag，不闪回空选择器）；
   *  refreshThread 后与 DB 对齐——后端剔除非法/失效值（越权、库已删）时回显刷新会纠正回选择器。 */
  const consumePendingKbs = useCallback((tid: string, kbs: string[]) => {
    if (!kbs.length) return;
    pendingKbsRef.current = [];
    setPendingKbsState([]);
    useConversationStore.setState((s) => {
      const t = s.threads[tid];
      if (!t || (t.selected_kb && t.selected_kb.length > 0)) return s;
      return { threads: { ...s.threads, [tid]: { ...t, selected_kb: kbs } } };
    });
  }, []);
  // 报告写作 Agent：从欢迎页进入时暂存消息，弹窗配置后点"开始写作"才发送
  const pendingReportMsgRef = useRef<{ tid: string; text: string; agentType: string; agentName: string | null } | null>(null);
  // 指令队列 fallback 防重入：queueMessage 返回 queued=false 时回退正常发送，
  // 用此 ref 跳过 isReportWriting 分支，避免递归 sendConversation 导致同消息无限 appendMessage 刷屏
  const skipQueueRef = useRef(false);
  const { applyToken, applySection, flush, reset } = useStreamAccumulator();

  // 用户模型列表（写作模型卡选项；失败静默——选项空则卡片只显示系统默认）
  useEffect(() => {
    listUserModels().then((ms) => setUserModels(ms)).catch(() => setUserModels([]));
    getDefaultWriterModel().then((d) => setDefaultWriterModel(d?.model || '')).catch(() => setDefaultWriterModel(''));
  }, []);

  /** 会话覆盖切换：写 conversation.model_config_id（后端校验可用性），本地 thread 同步回显 */
  const handleModelOverrideChange = async (modelId?: string) => {
    const tid = currentThreadId;
    if (!tid) return;
    try {
      await updateConversation(tid, { modelConfigId: modelId ?? null });
      const t = useConversationStore.getState().getThread(tid);
      if (t) upsertThread({ ...t, model_config_id: modelId ?? null });
      message.success(modelId ? '写作模型已切换，下一章生效' : '已恢复系统默认，下一章生效');
    } catch (err: any) {
      message.error(err?.response?.data?.message || err?.message || '切换失败');
    }
  };

  const navigate = useNavigate();
  const { session, agents } = useAppStore();
  const threads = useConversationStore((s) => s.threads);
  const currentThreadId = useConversationStore((s) => s.currentThreadId);
  const createThread = useConversationStore((s) => s.createThread);
  const setCurrentThread = useConversationStore((s) => s.setCurrentThread);
  const appendMessage = useConversationStore((s) => s.appendMessage);
  const upsertThread = useConversationStore((s) => s.upsertThread);
  const patchThreadLocal = useConversationStore((s) => s.patchThreadLocal);  // 仅本地 cache（SSE 即时字段）
  const loadThreadMessages = useConversationStore((s) => s.loadThreadMessages);
  const refreshThread = useConversationStore((s) => s.refreshThread);
  // M3 A2A 碎片：Agent 自定义 SSE 命名事件（interaction_pending 确认卡 / report_charts 图表 /
  // stage_* 进度等）线程级列表——渲染态不落库（刷新即清，恢复走重发），经 agentViewProps.events
  // 透传碎片 AgentView。事件频率低（单轮 ~30 条），整对象订阅的重渲染开销可忽略。
  const agentEventsMap = useConversationStore((s) => s.agentEvents);

  // ── 动线按钮（quick_actions，qa-rating-quick-actions-spec §3）──
  // 事件到达即挂到"最新 assistant 气泡"下（流式中即时可见）；pending 区与重挂逻辑在
  // conversationStore（2026-09-12 迁入）：loadThreadMessages 整表换 DB 消息后统一非消费式重挂，
  // 覆盖 useReportRecovery 5s 轮询/终态刷新等全部路径（旧实现只在 onDone 重挂且消费 pending，
  // 轮询一刷新按钮即消失——"按钮出现几秒后没了"的根因）。按钮仅渲染态不落库，刷新页面后消失。
  // 同 anchor 新事件替换旧组（后端同 anchor 重发=刷新按钮组）；
  // 用户发出新消息时统一清除（示例对话框架的 suggested actions 语义）。
  const applyQuickActions = useConversationStore((s) => s.applyQuickActions);
  const reattachQuickActions = useConversationStore((s) => s.reattachQuickActions);
  const clearQuickActions = useConversationStore((s) => s.clearQuickActions);

  /** P0 写回门禁 rail 播报（chapter_write_check 命名事件，质检写回门禁rail与闭环收口-spec
   *  2026-09-25 T2）：章写回自动检查 finding 以独立瞬时气泡插入（phase='write_check'，
   *  WritingAgentView 未知 phase 落 DefaultBubble 渲染 message 原文）；轮结束 refreshThread
   *  后消失——轮内瞬态提示，权威记录在后续质检批次（rail V1 findings 不落库）。干净章
   *  零播报不刷屏。appendMessage 不支持 phase 字段，故 setState 直插。 */
  const applyWriteCheck = useCallback((tid: string, data: { chapter: number; message: string }) => {
    if (!data?.message) return;
    useConversationStore.setState((s) => {
      const t = s.threads[tid];
      if (!t) return s;
      const msg: Message = { role: 'assistant', content: data.message, phase: 'write_check', ts: Date.now(), streaming: false };
      return { threads: { ...s.threads, [tid]: { ...t, messages: [...(t.messages || []), msg] } } };
    });
  }, []);

  const thread = currentThreadId ? threads[currentThreadId] : undefined;
  const threadsLoaded = useConversationStore((s) => s.loaded);

  // 运行时写作兜底探测：无碎片 agent → 已发布定义含章节结构则套三栏（碎片路径不受影响）
  const outline = useReportOutline(thread?.agent_type ?? null, thread?.id);
  const runtimeWriting = buildRuntimeManifest(outline, thread);

  // 管理面「对话」跳转入口（/user/?startAgent=<agentId>&startAgentName=<名称>）：
  // 新开该智能体的会话直接绑定（等同智能体菜单「对话」/欢迎页@agent 直绑），
  // 覆盖 persist 恢复的最近会话；随后立即清掉 URL 参数，刷新/回退不会重复建会话。
  // （!295 原为裸跳 /user/，被 persist 恢复成最近会话而非写作页，2026-09-07 修正）
  // 须等 threadsLoaded：管理面跳转是全新页面加载，AppLayout 挂载即异步 initThreads，
  // 完成时 set({threads: map}) 整表替换——先建的本地 thread（PUT 未落库）会被冲掉，
  // threads[newTid]=undefined 且欢迎页判定含 !thread → 退回欢迎页（!298 竞态实证）。
  useEffect(() => {
    if (!threadsLoaded) return;
    const sp = new URLSearchParams(window.location.search);
    const agentId = sp.get('startAgent');
    if (!agentId) return;
    window.history.replaceState(null, '', window.location.pathname + window.location.hash);
    const t = createThread();
    t.agent_type = agentId;
    t.agent_name = sp.get('startAgentName') || agents.find((a) => a.agentId === agentId)?.displayName || t.agent_name;
    t.title = t.agent_name || null;
    upsertThread(t);
    setCurrentThread(t.id);
  }, [threadsLoaded, agents, createThread, upsertThread, setCurrentThread]);

  // 当前会话变化：加载完整消息历史（列表接口不含 messages）。
  // deps 含 threadsLoaded：刷新后 currentThreadId 经 persist 恢复，但 threads cache 空，
  // 须等 initThreads 填充 threads（loaded=true）后才触发 loadThreadMessages 拉回该会话消息。
  useEffect(() => {
    if (currentThreadId && threadsLoaded) {
      const t = threads[currentThreadId];
      if (t && !t.messages?.length) loadThreadMessages(currentThreadId);
    }
  }, [currentThreadId, threadsLoaded, threads]);

  // 组件卸载：清理 rAF
  useEffect(() => { return () => flush(); }, []);

  // §10.6 断线恢复：SSE 断后编排器后台仍可能在写，轮询 control/status 恢复"后台进行中"可见性。
  // 仅当 SSE 不活跃且会话含报告章节内容时轮询（纯聊天会话/流式进行中不轮询）。
  const hasChapterContent = !!(thread?.messages || []).some((m) => m.phase?.startsWith('chapter_ch'));
  const reportRecovery = useReportRecovery(thread?.id, sending, hasChapterContent);

  // 欢迎页「常用智能体」行 = **固定芯片（自由写作，钉第一位）+ 榜单 top3**。
  // 过滤出当前用户可用(在 agents 列表里)的取前3。
  //
  // ⚠ 必须在 **slice 之前** 滤掉 FREE_WRITING_AGENT_ID：它已占固定位，而 /api/user/top-agents
  //   的口径（本人近 30 天 top3，不足回落全站）会把它算进来。若先 slice(0,3) 再在渲染时滤，
  //   它已占掉一个名额 → 行里只剩 2 个其它芯片（用户要求是「剩下三个选 top3」，即固定+3）。
  //   ——2026-10-09 实测：同事连测多轮后它进了他的个人 top3，页面上出现两个「自由写作」。
  useEffect(() => {
    if (!agents.length) return;
    let cancelled = false;
    fetchTopAgents(8).then((list) => {
      if (cancelled) return;
      const available = list
        .filter((t) => t.agentId !== FREE_WRITING_AGENT_ID)
        .filter((t) => agents.some((a) => a.agentId === t.agentId))
        .slice(0, 3);
      setTopAgents(available);
    }).catch(() => {});
    return () => { cancelled = true; };
  }, [agents]);

  /** 欢迎页选文件：**只暂存，不上传**（会话 id 未定，立即上传会建孤儿会话 → 附件丢）。
   *  真正上传在 doSend 定下 tid 之后（见 doSend 里的 pendingFiles 段）。 */
  function onUploadFile(file: File) {
    setPendingFiles((f) => [...f, file]);
  }

  /** 对话流模式下发送消息（简化版 doSend，不处理欢迎页逻辑）。
   *  用 useCallback 确保引用稳定，且必须在欢迎页 return 之前调用（hooks 规则）。 */
  const sendConversation = useCallback(async (text: string) => {
    if (!text.trim()) return;
    const tid = currentThreadId!;
    const curThread = useConversationStore.getState().threads[tid];
    if (!curThread) return;

    // §10.4 指令队列：报告写作中（hold 期 SSE 活跃 + 有章节内容=报告会话）发新消息，
    // 不 abort 当前流、不开新轮——排队由 holdLoop 章边界 flush（DeepAgent 解析意图）。
    // 消灭"必须等写完才能说话"。非报告会话/非 hold 态仍走原 abort+新轮逻辑。
    // reportRecovery 非空=刷新后编排器仍在 RUNNING（!206/!209 恢复检测）——此时也走队列
    // （刷新后 sending=false 但编排器后台仍在写，走正常 streamChat 会开新轮打断编排器）。
    const isReportWriting = (sending || !!reportRecovery)
      && !!(curThread.messages || []).some((m) => m.phase?.startsWith('chapter_ch'));
    if (isReportWriting && !skipQueueRef.current) {
      const cleanTextQ = text.trim();
      const fromActionQ = consumeQuickActionClick();  // 动线按钮点击标记同步消费（⚡操作气泡）
      appendMessage(tid, 'user', cleanTextQ, null, fromActionQ);  // 用户消息立即显示
      clearQuickActions(tid);  // 用户发新消息 → 清本会话未消费按钮组（spec §3 生命周期）
      queueMessage(tid, cleanTextQ).then((r) => {
        if (!r?.queued) {
          // 无进行中编排器（可能恰好完成）→ 回退正常发送。
          // 防重入：skipQueueRef 跳过 isReportWriting 分支，直接走下方 streamChat 正常发送
          // （不 appendMessage——上面已 append，避免递归 sendConversation 导致无限 append 刷屏）
          skipQueueRef.current = true;
          sendConversation(cleanTextQ).finally(() => { skipQueueRef.current = false; });
        }
        // queued=true：静默排队，不弹"已排队"提示（用户反馈不好），回复到达即反馈
      }).catch(() => { /* 静默，下条消息再试 */ });
      return;  // 不走下面的 abort+streamChat 逻辑
    }

    // 写作中发新消息（非报告 hold，如闲聊流式）：打断旧 hold 流，开新轮次。
    // 旧 streaming 气泡标记完成（防残留"进行中"）；abort 触发旧流 onError，但轮次令牌会拦它 no-op。
    if (sending && abortRef.current) {
      useConversationStore.setState((s) => {
        const t = s.threads[tid];
        if (!t) return s;
        return { threads: { ...s.threads, [tid]: { ...t, messages: (t.messages || []).map((m) => m.streaming ? { ...m, streaming: false } : m) } } };
      });
      try { abortRef.current.abort(); } catch (ignored) { }
      abortRef.current = null;
    }

    const { override: mentionOverride, cleanText } = parseMention(text, agents);
    // 2026-09-07 会话直连：已绑定智能体的会话（智能体菜单"对话"新开 / 欢迎页 @绑定 / 历史 started
    // 绑定）发消息带 agentType 直连该 agent，不走意图识别——"智能体菜单新开对话"的首条消息必须
    // 落到被点开的智能体，而不是被能力路由改派。未绑定会话（纯欢迎页闲聊）仍走能力路由+闲聊拦截；
    // @提及显式指定优先（会话中切 agent）。
    const agentType = mentionOverride || curThread.agent_type || null;
    const agentName = curThread.agent_name || (mentionOverride ? agents.find((a) => a.agentId === mentionOverride)?.displayName : null) || null;

    // @ 提及切 agent 时更新 thread
    if (mentionOverride && mentionOverride !== curThread.agent_type) {
      useConversationStore.setState((s) => {
        const t = s.threads[tid];
        if (!t) return s;
        return { threads: { ...s.threads, [tid]: { ...t, agent_type: mentionOverride, agent_name: agentName || t.agent_name } } };
      });
    }

    const fromAction = consumeQuickActionClick();  // 动线按钮点击标记同步消费（⚡操作气泡）
    appendMessage(tid, 'user', cleanText, null, fromAction);
    clearQuickActions(tid);
    if (!curThread.title) {
      useConversationStore.setState((s) => {
        const t = s.threads[tid];
        if (!t || t.title) return s;
        return { threads: { ...s.threads, [tid]: { ...t, title: cleanText.slice(0, 24) } } };
      });
    }

    // 用户消息 + 占位 assistant 一次性写入，确保占位始终在最后
    const assistantMsg: Message = { role: 'assistant', content: '', agent: agentName, ts: Date.now(), streaming: true, phase: null };
    useConversationStore.setState((s) => {
      const t = s.threads[tid];
      if (!t) return s;
      const msgs = [...(t.messages || [])];
      // 确保用户消息已存在（appendMessage 可能异步），若不存在则补上
      const lastMsg = msgs[msgs.length - 1];
      if (!lastMsg || lastMsg.role !== 'user' || lastMsg.content !== cleanText) {
        msgs.push({ role: 'user', content: cleanText, ts: Date.now() });
      }
      msgs.push(assistantMsg);
      return { threads: { ...s.threads, [tid]: { ...t, messages: msgs } } };
    });

    setSending(true);
    const ac = new AbortController();
    abortRef.current = ac;
    // 知识库集随首条携带它的消息绑定（未绑会话补绑 fill-if-empty）；已绑会话 kbsForSend 返 []（D2 禁换）
    const kbsToSend = kbsForSend(tid);
    consumePendingKbs(tid, kbsToSend);
    await streamChat(tid, cleanText, agentType, session,
      (_token, _fullText, phase, phaseEvent) => applyToken(tid, _token, phase, phaseEvent),
      async () => {
        // 轮次令牌：若被新轮次取代（hold 期间用户又发消息），旧流 onDone 不再动 sending 状态
        if (abortRef.current !== ac) return;
        // stream 结束：把当前 thread 所有 streaming 消息显式标停（兜底，防 narration 气泡未收到
        // phase_event=done 而一直显示"进行中"——对话回答场景后端只发 result done，progress 气泡没自己的 done 信号）。
        useConversationStore.setState((s) => {
          const t = s.threads[tid];
          if (!t) return s;
          return { threads: { ...s.threads, [tid]: { ...t, messages: (t.messages || []).map((m) => m.streaming ? { ...m, streaming: false } : m) } } };
        });
        flush(); await refreshThread(tid); reattachQuickActions(tid); setSending(false); abortRef.current = null;
      },
      (err) => {
        if (abortRef.current !== ac) return;  // 轮次令牌：旧流被打断的 onError 不抢新轮次
        useConversationStore.setState((s) => {
          const t = s.threads[tid];
          if (!t) return s;
          const msgs = [...(t.messages || [])];
          const last = msgs[msgs.length - 1];
          if (last && last.role === 'assistant') msgs[msgs.length - 1] = { ...last, content: err, streaming: false };
          return { threads: { ...s.threads, [tid]: { ...t, messages: msgs } } };
        });
        setSending(false);
        abortRef.current = null;
      },
      // onStarted：已绑定 agent 的会话续发，后端仍发 started 事件。这里标记上一轮写作气泡
      // roundClosed=true + reset 累积器，让本轮 DeepAgent narration(phase=progress) 起新气泡，
      // 不串到上一轮已完成的进度气泡（否则用户每发一条消息的回复都堆进旧进度气泡、不产新气泡）。
      (agentId, startedAgentName) => {
        reset();
        useConversationStore.setState((s) => {
          const t = s.threads[tid];
          if (!t) return s;
          // 把已有写作气泡(phase 非空且非本轮新建)标记旧轮次(roundClosed=true)。
          // 用 !roundClosed 而非 ===undefined：progress 气泡被认领后 roundClosed 为 false，
          // ===undefined 永远标不到它，导致新轮次仍认领旧气泡。本轮新建的 phase:null 占位不标。
          const msgs = (t.messages || []).map((m) =>
            m.phase && !m.roundClosed ? { ...m, roundClosed: true } : m
          );
          return { threads: { ...s.threads, [tid]: { ...t,
            agent_type: agentId || t.agent_type,
            agent_name: startedAgentName || t.agent_name,
            messages: msgs } } };
        });
      },
      undefined,
      (g) => applyQuickActions(tid, g),
      ac.signal,
      useConversationStore.getState().threads[tid]?.model_config_id,
      (sectionId, text, signal, chapter) => applySection(tid, 'chapter_ch' + chapter, sectionId, text, signal),
      (wc) => applyWriteCheck(tid, wc),
      kbsToSend,
      // 报告名定/改名即时生效（2026-10-13）：只改本地 cache（后端已落库），
      // WritingAgentView 既有的 threadReportSubject effect 会自动重取 report-outline → 中栏标题刷新。
      (subject) => patchThreadLocal(tid, { report_subject: subject }),
      // M3：白名单外命名事件 / interaction_pending 载荷 → store 线程级 events（碎片确认卡/图表管道）
      (ev, data) => useConversationStore.getState().appendAgentEvent(tid, ev, data),
    );
  }, [currentThreadId, sending, session, agents, appendMessage, applyToken, applySection, flush, reset, refreshThread, reportRecovery, applyQuickActions, applyWriteCheck, reattachQuickActions, clearQuickActions, kbsForSend, consumePendingKbs]);

  // C7-T7.3 优化中心面板批执行通道：注册本视图会话发送（同用户手敲路径，不造新通道、
  // 不新增免确认执行）。必须声明在此处——sendConversation 定义之后、组件首条早退 return
  // 之前（React#310 教训：欢迎页早退 return 后禁加 hook）。卸载时注销防旧闭包滞留。
  useEffect(() => {
    useOptimizationCenterStore.getState().registerSender((text) => { void sendConversation(text); });
    return () => useOptimizationCenterStore.getState().registerSender(null);
  }, [sendConversation]);

  /** 对话流模式下上传文件。
   *  绑定私有知识库的会话（D6，统一知识库多选 2026-10-09）：📎 直接入库，不走会话附件通道——
   *  后端解析建索引，下一章写作即可检索（次章生效）；多选绑定时入绑定集第一个私有库；
   *  进度/成败如实透传（对齐 #838 管理面交互）。
   *  未绑私有库/仅绑平台库：保持既有会话附件通道（MinIO 挂会话）。 */
  const uploadConversationFile = useCallback(async (file: File, onProgress?: (p: number) => void): Promise<UploadResult> => {
    const tid = currentThreadId!;
    const boundKbs = useConversationStore.getState().threads[tid]?.selected_kb || [];
    const userKbRouting = boundKbs.find((k) => k.startsWith('user:'));
    if (userKbRouting) {
      const kbName = userKbRouting.slice('user:'.length);
      const kbs = await fetchUserKbs();
      const kb = kbs.find((k) => k.name === kbName);
      if (!kb) {
        message.error(`知识库「${kbName}」不存在或已删除，文件未上传`);
        return { ref: '', name: file.name, error: '知识库不存在' };
      }
      const r = await uploadToKb(kb.id, file, onProgress);
      if (r.ok) {
        message.success(`已入库「${kbName}」，本会话下一章写作生效`);
        return { ref: '', name: file.name };
      }
      const err = r.message || r.error || '入库失败';
      message.error(err);
      return { ref: '', name: file.name, error: err };
    }
    setUploadingFiles((u) => [...u, { name: file.name, percent: 0 }]);
    const result = await uploadFile(file, tid, (percent) => {
      setUploadingFiles((u) => u.map((it) => it.name === file.name ? { ...it, percent } : it));
      onProgress?.(percent);
    });
    setUploadingFiles((u) => u.filter((it) => it.name !== file.name));
    if (result.error) return { ref: '', name: file.name, error: result.error };
    setUploadedFiles((f) => [...f, { name: file.name, ref: result.ref! }]);
    return { ref: result.ref!, name: file.name };
  }, [currentThreadId]);

  /** 终止当前流式响应 + 终止后台报告编排器（§12.6-① 控制面直达）。
   *  仅 abort 对话流→报告后台继续烧 token（设计缺陷）；现在同步 cancel 编排器（无编排器=404静默 no-op）。 */
  const stopConversation = useCallback(() => {
    abortRef.current?.abort();
    abortRef.current = null;
    setSending(false);
    setRouting(false);  // 中断识别,退出欢迎页 loading
    flush();
    const tid = currentThreadId;
    if (tid) {
      // 终止后台报告编排器（报告写作中才有实例，纯聊天/闲聊无编排器→404→cancelReport 静默 no-op）
      cancelReport(tid, '用户停止').catch(() => { /* 无编排器或已结束，静默 */ });
      useConversationStore.setState((s) => {
        const t = s.threads[tid];
        if (!t) return s;
        const msgs = (t.messages || []).map((m) =>
          m.streaming && !m.roundClosed ? { ...m, streaming: false, stopped: true } : m
        );
        return { threads: { ...s.threads, [tid]: { ...t, messages: msgs } } };
      });
    }
  }, [currentThreadId, flush]);

  /** 发送消息。
   *  已有会话(对话流中):原地追加消息,保持当前视图。
   *  欢迎页发消息(无 currentThreadId):不立即切视图,先发消息等后端判定——
   *    命中业务智能体(started 事件)才 setCurrentThread 切两栏对话流;
   *    未命中(error 事件)留在欢迎页,输入框上方临时气泡显示追问引导,不建会话不落库。 */
  async function doSend(textArg?: string) {
    const raw = (textArg ?? input).trim();
    if (!raw || sending) return;
    if (!textArg) setInput('');

    // 欢迎页判定须与渲染闸门（含 !thread）一致：currentThreadId 有值但 threads 查不到时
    // （普通刷新的 initThreads 加载窗口 / 幽灵 tid——persist 只存 currentThreadId，
    // threads 重建后该会话可能已不在），渲染层按欢迎页显示，这里若仍按"对话流中"处理，
    // 会在下方 curThread 空守卫处静默 return——@智能体点发送无任何反应（2026-09-07 实证）。
    // 本地归一化不写 state：普通刷新的加载窗口内 threads 尚未填充，清 currentThreadId 会丢恢复会话。
    const curTid = currentThreadId && threads[currentThreadId] ? currentThreadId : null;
    const isWelcomeSend = !curTid;  // 欢迎页发消息(无当前可用会话)

    // 欢迎页 @智能体 但没输入任何需求(query 为空)：新开该智能体的全新会话并绑定，
    // 直接进其视图（writing 碎片=三栏式写作页），不走意图识别（2026-09-07 调整）。
    // 不复用闲聊 tid——闲聊会话后端已有闲聊消息，绑给写作 agent 会污染上下文。
    // （欢迎页附件不预建会话，统一在下方 pendingFiles 段落到本会话，故此处无需采纳上传 tid。）
    if (isWelcomeSend) {
      const pre = parseMention(raw, agents);
      if (pre.override && !pre.cleanText) {
        const t = createThread();
        t.agent_type = pre.override;
        t.agent_name = agents.find((a) => a.agentId === pre.override)?.displayName || t.agent_name;
        if (!t.title) t.title = t.agent_name || null;  // 无消息可作标题，用智能体名兜底
        upsertThread(t);  // 同 AgentsPage 惯例：本地 + 异步 PUT 后端绑定 agentType
        setChatBubbles([]);  // 清闲聊气泡
        smalltalkTidRef.current = null;
        setCurrentThread(t.id);
        return;
      }
    }

    // 无当前会话 → 优先用闲聊 tid(续聊同一会话);否则懒创建
    // （用归一化的 curTid：幽灵 tid 透传下去会在 curThread 空守卫静默 return）
    let tid = curTid || smalltalkTidRef.current;
    if (!tid) {
      const t = createThread();
      tid = t.id;
    }
    // 欢迎页发消息不立即切视图(等 started 才切);对话流中续聊保持当前
    if (!isWelcomeSend) setCurrentThread(tid);

    const curThread = useConversationStore.getState().threads[tid];
    if (!curThread) return;

    const { override: mentionOverride, cleanText } = parseMention(raw, agents);
    // 显式指定智能体仅来自 @提及（欢迎页 top3 卡片点击 = 在输入框插 @xxx，走同一机制）
    const override = mentionOverride;
    // 显式选 agent(override)才带 agentType 直连;不显式选时不传 thread.agent_type,走 lead 能力路由+闲聊拦截
    const agentType = override || null;
    const agentName = curThread.agent_name || (override ? agents.find((a) => a.agentId === override)?.displayName : null) || null;

    // @智能体 但没输入任何需求(query 为空)：对话流中静默忽略本次发送（与 sendConversation
    // 空文本守卫一致），不打断当前会话。欢迎页场景已在 doSend 开头新开会话直绑并 return。
    if (override && !cleanText) {
      return;
    }

    // 欢迎页暂存的附件：会话 id 已定，**此刻才上传**——附件必然落在本会话（见 pendingFiles 声明处）。
    // 必须在上报消息前传完：后端发消息时从会话上下文收集 doc: 引用（自由写作 read_template 据此取模板）。
    if (pendingFiles.length > 0) {
      const files = pendingFiles;
      setPendingFiles([]);
      for (const f of files) {
        setUploadingFiles((u) => [...u, { name: f.name, percent: 0 }]);
        const r = await uploadFile(f, tid, (percent) => {
          setUploadingFiles((u) => u.map((it) => it.name === f.name ? { ...it, percent } : it));
        });
        setUploadingFiles((u) => u.filter((it) => it.name !== f.name));
        if (r.error) message.error(`上传失败：${r.error}`);
      }
    }

    // 乐观渲染用户消息
    const fromAction = consumeQuickActionClick();  // 动线按钮点击标记同步消费（⚡操作气泡）
    appendMessage(tid, 'user', cleanText, null, fromAction);
    clearQuickActions(tid);
    // 临时标题：首条用户消息截断（后端 ensureConversation 也会设，refreshThread 后对齐）
    if (!curThread.title) {
      useConversationStore.setState((s) => {
        const t = s.threads[tid!];
        if (!t || t.title) return s;
        return { threads: { ...s.threads, [tid!]: { ...t, title: cleanText.slice(0, 24) } } };
      });
    }

    // 欢迎页模式:选了智能体→直接设 agent_type 切两栏;没选→闲聊气泡乐观显示
    if (isWelcomeSend) {
      if (override) {
        // 显式选了 agent:设 thread.agent_type/agent_name,切两栏对话流(不等后端 started)
        useConversationStore.setState((s) => {
          const t = s.threads[tid!];
          if (!t) return s;
          return { threads: { ...s.threads, [tid!]: { ...t, agent_type: override, agent_name: agentName || t.agent_name } } };
        });
        setChatBubbles([]);  // 清闲聊气泡
        smalltalkTidRef.current = null;
        setCurrentThread(tid);  // 切两栏对话流
        // 报告写作 Agent：直接走正常发送流程（不弹配置弹窗）。
        // 配置弹窗仅作可选入口（标题栏"写作配置"按钮 / 三栏页内按钮手动打开），
        // 欢迎页首次进入不再强制弹出。下方正常发送（插入占位 + streamChat）。
      } else {
        // 未选智能体:走 lead 意图路由。乐观显示用户气泡+assistant streaming 占位(标准聊天 UX,
        // 不让用户等意图识别完才看到自己的消息)。命中业务→跳三栏时清空 chatBubbles;闲聊→保留并填充。
        // 多轮闲聊:追加而非整体替换(旧实现每轮丢掉上一轮气泡=永远只显示最新一轮,2026-10-08 用户实测)
        setChatBubbles((bs) => [...bs, { role: 'user', content: cleanText }, { role: 'assistant', content: '', streaming: true }]);
        setRouting(true);
      }
    }

    // 插入 streaming 占位 assistant 消息（phase:null,首 token 原地认领,不产空气泡）
    const assistantMsg: Message = { role: 'assistant', content: '', agent: agentName, ts: Date.now(), streaming: true, phase: null };
    useConversationStore.setState((s) => {
      const t = s.threads[tid!];
      if (!t) return s;
      return { threads: { ...s.threads, [tid!]: { ...t, messages: [...(t.messages || []), assistantMsg] } } };
    });

    setSending(true);
    // 创建 AbortController 用于在 onStarted 检测到报告写作 agent 时中止当前流(否则两个流并发)
    const ac = new AbortController();
    abortRef.current = ac;
    // 公司库随首条携带它的消息绑定（新建会话即绑 / 已建未绑补绑；已绑返 null，D2 禁换）
    const kbsToSend = kbsForSend(tid);
    consumePendingKbs(tid, kbsToSend);
    // 闲聊模式标志:onSmallTalk 置 true,token 进 chatBubbles 而非 thread.messages
    let smallTalkMode = false;
    // routing 期间(意图未定)缓冲的 progress token:业务命中后 flush 到对话流,闲聊则丢弃(避免欢迎页留孤立进度气泡)
    const bufferedProgress: { token: string; phase: string | null; phaseEvent: string | null }[] = [];
    await streamChat(
      tid, cleanText, agentType, session,
      (_token, _fullText, phase, phaseEvent) => {
        if (smallTalkMode) {
          // 闲聊:token 累加到 chatBubbles 最后一个 assistant 气泡;
          // thinking 不进闲聊文本(批3 思考流,闲聊气泡无折叠挂点,直接丢弃)
          if (phase === 'thinking') return;
          setChatBubbles((bs) => {
            const last = bs[bs.length - 1];
            if (last && last.role === 'assistant' && last.streaming) {
              return [...bs.slice(0, -1), { ...last, content: last.content + _token }];
            }
            return bs;
          });
        } else if (phase === 'progress') {
          // routing/未定阶段:progress 步骤 token 先缓冲,不立即渲染(避免欢迎页留进度气泡,闲聊时丢弃)
          bufferedProgress.push({ token: _token, phase, phaseEvent });
        } else {
          // 业务写作 token(chapter_chN 等):flush 缓冲的 progress 到对话流,再渲染本 token
          for (const b of bufferedProgress) applyToken(tid!, b.token, b.phase, b.phaseEvent);
          bufferedProgress.length = 0;
          applyToken(tid!, _token, phase, phaseEvent);
        }
      },
      async () => {
        flush();
        setRouting(false);  // 兜底:流结束无论是否命中都退出 loading(started/smalltalk 未触发时)
        if (smallTalkMode) {
          // 闲聊结束:标记最后气泡非 streaming,记录 tid 供续聊
          setChatBubbles((bs) => {
            const last = bs[bs.length - 1];
            if (last && last.role === 'assistant') return [...bs.slice(0, -1), { ...last, streaming: false }];
            return bs;
          });
          smalltalkTidRef.current = tid;
        } else {
          await refreshThread(tid!);
          reattachQuickActions(tid!);
        }
        setSending(false);
      },
      (err) => {
        setRouting(false);  // 出错退出 loading
        if (smallTalkMode) {
          // 闲聊出错:更新最后气泡为错误
          setChatBubbles((bs) => {
            const last = bs[bs.length - 1];
            if (last && last.role === 'assistant') return [...bs.slice(0, -1), { ...last, content: err, streaming: false }];
            return bs;
          });
        } else if (isWelcomeSend) {
          // 欢迎页未命中且非闲聊(如无可用 agent):清临时 thread,提示
          useConversationStore.setState((s) => {
            const threads = { ...s.threads };
            delete threads[tid!];
            return { threads };
          });
          setChatBubbles((bs) => [...bs, { role: 'assistant', content: err, streaming: false }]);
        } else {
          useConversationStore.setState((s) => {
            const t = s.threads[tid!];
            if (!t) return s;
            const msgs = [...(t.messages || [])];
            const last = msgs[msgs.length - 1];
            if (last && last.role === 'assistant') msgs[msgs.length - 1] = { ...last, content: err, streaming: false };
            return { threads: { ...s.threads, [tid!]: { ...t, messages: msgs } } };
          });
        }
        setSending(false);
      },
      // 命中业务智能体：后端 started 事件带 agentId，立即切两栏对话流。
      // 仅 agentId 非空才跳页（后端只在已确定路由到某 agent 时发 started，闲聊不发 started 走 smalltalk）。
      (agentId, agentName) => {
        const isBizHit = !!agentId;  // 非空 = 路由到业务智能体;空串(未绑定)不跳页
        if (isBizHit) setRouting(false);  // 识别完成:退出欢迎页 loading,直接跳三栏(不显气泡)
        // 新轮次开始：清空上一轮的累积器，避免新轮次的 phase token 串到旧气泡
        reset();
        useConversationStore.setState((s) => {
          const t = s.threads[tid!];
          if (!t) return s;
          // 允许 agent 切换：超范围时 lead 自动切换会话绑定，started 带新 agentId，
          // 前端更新 thread.agent_type 触发 fragment 重新加载（投价→信贷等）。
          // 新轮次写作开始：把已有写作气泡(phase 非空)标记旧轮次(roundClosed)。
          // 本轮 phase='progress' 只认领新气泡(useStreamAccumulator 逻辑)，不串到上一轮已完成的进度气泡。
          // phase:null 的空占位(本轮的 streaming 占位)不标，供本轮认领。
          // 用 !roundClosed 标记：progress 气泡被认领写入后 roundClosed=false，===undefined 永远标不到它，
          // 致上一轮进度气泡关不掉、新轮次 narration 仍串进旧气泡。报告写作(streamInternalPregel)不二次发
          // started（line 663 注释），无 A2A 二次 started 误标本轮气泡的风险。
          const msgs = (t.messages || []).map((m) =>
            m.phase && !m.roundClosed ? { ...m, roundClosed: true } : m
          );
          return { threads: { ...s.threads, [tid!]: { ...t,
            agent_type: agentId || t.agent_type,
            agent_name: agentName || t.agent_name,
            messages: msgs } } };
        });
        if (isBizHit && isWelcomeSend) {
          // 欢迎页命中业务:直接切两栏对话流,让写作流继续（不弹配置弹窗、不重发）。
          // 配置弹窗仅在欢迎页「显式选了报告 agent」时弹（override 分支，那时还没发送，无重复）。
          // 这里若 abort+重发会重复落库（用户消息在 started 后已立即落库，abort 拦不住第一次）。
          useConversationStore.setState((s) => {
            const t = s.threads[tid!];
            if (!t) return s;
            return { threads: { ...s.threads, [tid!]: { ...t } } };
          });
          setChatBubbles([]);  // 清闲聊气泡(切对话流后不再显示)
          smalltalkTidRef.current = null;
          setCurrentThread(tid);  // 切对话流(两栏)
        }
      },
      // 未命中业务智能体:默认助手闲聊,标记闲聊模式。
      (agentName) => {
        smallTalkMode = true;
        setRouting(false);  // 识别完成:退出欢迎页 loading
        // 用户气泡+assistant 占位已在 doSend 乐观补入 chatBubbles,这里只确保有 streaming assistant 占位
        // (若 onSmallTalk 触发时占位被清/覆盖则补回,避免 token 无处写入)。
        setChatBubbles((bs) => {
          const last = bs[bs.length - 1];
          if (last && last.role === 'assistant' && last.streaming) return bs;  // 已有占位
          return [...bs, { role: 'assistant', content: '', streaming: true }];
        });
        // 清掉 thread 里的乐观占位(闲聊不进 thread.messages)
        useConversationStore.setState((s) => {
          const t = s.threads[tid!];
          if (!t) return s;
          const msgs = (t.messages || []).filter((m) => !(m.role === 'user' && m.content === cleanText) && !(m.role === 'assistant' && m.streaming && !m.content));
          return { threads: { ...s.threads, [tid!]: { ...t, messages: msgs } } };
        });
      },
      (g) => applyQuickActions(tid!, g),
      ac.signal,
      useConversationStore.getState().threads[tid!]?.model_config_id,
      (sectionId, text, signal, chapter) => {
        // 业务章节事件到达：先 flush 缓冲的 routing progress（与 onToken 的 chapter 分支同规则）
        for (const b of bufferedProgress) applyToken(tid!, b.token, b.phase, b.phaseEvent);
        bufferedProgress.length = 0;
        applySection(tid!, 'chapter_ch' + chapter, sectionId, text, signal);
      },
      (wc) => {
        // 写回检查播报到达（rail 只在写章后触发=业务已命中）：flush 缓冲 progress 后插瞬时气泡
        for (const b of bufferedProgress) applyToken(tid!, b.token, b.phase, b.phaseEvent);
        bufferedProgress.length = 0;
        applyWriteCheck(tid!, wc);
      },
      kbsToSend,
      // 报告名定/改名即时生效（2026-10-13）：只改本地 cache（后端已落库），
      // WritingAgentView 既有的 threadReportSubject effect 会自动重取 report-outline → 中栏标题刷新。
      (subject) => patchThreadLocal(tid!, { report_subject: subject }),
      // M3：白名单外命名事件 / interaction_pending 载荷 → store 线程级 events（碎片确认卡/图表管道）
      (ev, data) => useConversationStore.getState().appendAgentEvent(tid!, ev, data),
    );
  }

  /** 发送暂存的报告写作消息（弹窗点"开始写作"时调用） */
  async function handleStartWriting() {
    setShowConfigModal(false);
    const pending = pendingReportMsgRef.current;
    if (!pending) return;
    pendingReportMsgRef.current = null;

    const { tid, text, agentType, agentName } = pending;

    // 插入 streaming 占位 assistant 消息
    const assistantMsg: Message = { role: 'assistant', content: '', agent: agentName, ts: Date.now(), streaming: true, phase: null };
    useConversationStore.setState((s) => {
      const t = s.threads[tid];
      if (!t) return s;
      return { threads: { ...s.threads, [tid]: { ...t, messages: [...(t.messages || []), assistantMsg] } } };
    });

    setSending(true);
    const ac = new AbortController();
    abortRef.current = ac;
    // 公司库随本条写作指令绑定（写作配置弹窗路径同样携带；已绑返 null，D2 禁换）
    const kbsToSend = kbsForSend(tid);
    consumePendingKbs(tid, kbsToSend);
    await streamChat(tid, text, agentType, session,
      (_token, _fullText, phase, phaseEvent) => applyToken(tid, _token, phase, phaseEvent),
      async () => {
        // stream 结束：把当前 thread 所有 streaming 消息显式标停（兜底，防 narration 气泡未收到
        // phase_event=done 而一直显示"进行中"——对话回答场景后端只发 result done，progress 气泡没自己的 done 信号）。
        useConversationStore.setState((s) => {
          const t = s.threads[tid];
          if (!t) return s;
          return { threads: { ...s.threads, [tid]: { ...t, messages: (t.messages || []).map((m) => m.streaming ? { ...m, streaming: false } : m) } } };
        });
        flush(); await refreshThread(tid); reattachQuickActions(tid); setSending(false); abortRef.current = null;
      },
      (err) => {
        useConversationStore.setState((s) => {
          const t = s.threads[tid];
          if (!t) return s;
          const msgs = [...(t.messages || [])];
          const last = msgs[msgs.length - 1];
          if (last && last.role === 'assistant') msgs[msgs.length - 1] = { ...last, content: err, streaming: false };
          return { threads: { ...s.threads, [tid]: { ...t, messages: msgs } } };
        });
        setSending(false);
        abortRef.current = null;
      },
      undefined,
      undefined,
      (g) => applyQuickActions(tid, g),
      ac.signal,
      useConversationStore.getState().threads[tid]?.model_config_id,
      (sectionId, text, signal, chapter) => applySection(tid, 'chapter_ch' + chapter, sectionId, text, signal),
      (wc) => applyWriteCheck(tid, wc),
      kbsToSend,
      // 报告名定/改名即时生效（2026-10-13）：只改本地 cache（后端已落库），
      // WritingAgentView 既有的 threadReportSubject effect 会自动重取 report-outline → 中栏标题刷新。
      (subject) => patchThreadLocal(tid, { report_subject: subject }),
      // M3：白名单外命名事件 / interaction_pending 载荷 → store 线程级 events（碎片确认卡/图表管道）
      (ev, data) => useConversationStore.getState().appendAgentEvent(tid, ev, data),
    );
  }

  // 输入框组件（欢迎页和对话流共用）— 含文件上传按钮 + 已上传文件标签 + 上传进度
  // welcome=true：欢迎页大输入框（紧凑卡片：minRows 4 自动长高 + 16px 圆角 + 聚焦高亮
  //              + 圆形发送钮；.welcome-input-card 聚焦样式见 index.css）
  // welcome=false：对话流小输入框（minRows 1，紧凑，不喧宾夺主）
  const renderInputBox = (welcome: boolean) => (
    <div
      className={welcome ? 'welcome-input-card' : undefined}
      style={{
        background: '#fff', border: '1px solid var(--sem-border)', borderRadius: welcome ? 12 : 12,
        padding: welcome ? 16 : 8,
        boxShadow: 'none',
      }}
    >
      {/* 已上传文件标签 + 上传进度(输入框上方)。
          pendingFiles = 欢迎页选了但还没上传的（会话 id 未定，发送时才传）——× 真能取消（尚未上传）。 */}
      {(pendingFiles.length > 0 || uploadedFiles.length > 0 || uploadingFiles.length > 0) && (
        <div style={{ marginBottom: 6, display: 'flex', flexWrap: 'wrap', gap: 4 }}>
          {pendingFiles.map((f, i) => (
            <Tag key={`${f.name}-${i}`} color="green" closable closeIcon={<CloseOutlined />}
                 onClose={() => setPendingFiles((x) => x.filter((_, j) => j !== i))}>
              <PaperClipOutlined /> {f.name}
            </Tag>
          ))}
          {uploadedFiles.map((f) => (
            <Tag key={f.ref} color="green" closable closeIcon={<CloseOutlined />} onClose={() => setUploadedFiles((x) => x.filter((x) => x.ref !== f.ref))}>
              <PaperClipOutlined /> {f.name}
            </Tag>
          ))}
          {uploadingFiles.map((f) => (
            <div key={f.name} style={{ width: 160, padding: '2px 8px', background: 'var(--sem-primary-soft)', borderRadius: 4 }}>
              <div style={{ fontSize: 11, color: 'var(--sem-primary)', display: 'flex', justifyContent: 'space-between' }}>
                <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{f.name}</span>
                <span>{f.percent}%</span>
              </div>
              <Progress percent={f.percent} size="small" showInfo={false} />
            </div>
          ))}
        </div>
      )}
      {/* 输入区:Mentions 支持 @ 联想平台所有智能体（@ 后下拉选，选定插 @displayName） */}
      <Mentions
        value={input}
        onChange={(val) => setInput(val)}
        placeholder="输入消息… @ 选择智能体，Enter 发送，Shift+Enter 换行"
        autoSize={{ minRows: welcome ? 4 : 1, maxRows: welcome ? 12 : 6 }}
        variant="borderless"
        onPressEnter={(e) => { if (!e.shiftKey) { e.preventDefault(); doSend(); } }}
        options={agents.map((a) => ({ value: a.displayName, label: a.displayName }))}
      />
      <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 8, flexWrap: 'wrap', rowGap: 4 }}>
        <Upload
          beforeUpload={(file) => { onUploadFile(file); return false; }}
          showUploadList={false}
          multiple
        >
          <Button type="text" icon={<PaperClipOutlined />} title="上传文件(报告/财报/招股书等)" disabled={sending} />
        </Upload>
        {/* 智能体下拉：选了在输入框插 @displayName（仅欢迎页，对话流已有 agent 上下文） */}
        {welcome && agents.length > 0 && (
          <Dropdown menu={{
            items: agents.map((a) => ({ key: a.agentId, label: a.displayName })),
            onClick: ({ key }) => {
              const a = agents.find((x) => x.agentId === key);
              if (a) setInput((input ? input.replace(/@\S*\s?$/, '') : '') + '@' + a.displayName + ' ');
            },
          }} trigger={['click']}>
            <Button type="text" icon={<RobotOutlined />} title="选择智能体" disabled={sending}>
              智能体
            </Button>
          </Dropdown>
        )}
        {/* 知识库选择器：欢迎页不放（多数智能体不需要选库，投价报告等勾了知识库能力的
            智能体进对话页再选——2026-10-09 用户拍板）；智能体下拉保留 */}
        <div style={{ flex: 1 }} />
        {/* 欢迎页：圆形发送钮；对话流：默认方形 icon 钮（原样） */}
        <Button type="primary" shape={welcome ? 'circle' : 'default'} icon={<SendOutlined />} onClick={() => doSend()} loading={sending} />
      </div>
    </div>
  );

  // ========== 欢迎页模式（无当前会话）==========
  if (!currentThreadId || !thread) {
    return (
      <div ref={welcomeScrollRef} style={{ padding: '40px 48px', maxWidth: 820, margin: '0 auto', height: '100%', boxSizing: 'border-box', overflow: 'auto', display: 'flex', flexDirection: 'column', justifyContent: chatBubbles.length > 0 ? 'flex-start' : 'center' }}>
        {/* 问候区（FRC UI 2026-10-08：左对齐 + 青绿工作台眉题，标题与正文分层） */}
        <div style={{ fontSize: 13, fontWeight: 600, color: 'var(--sem-primary)', letterSpacing: 1, marginBottom: 8 }}>WORKBENCH · 工作台</div>
        <Title level={3} style={{ marginBottom: 8, textAlign: 'left', fontSize: 28, fontWeight: 600 }}>你好，{session?.username}</Title>
        <Paragraph style={{ color: 'var(--sem-text-secondary)', marginBottom: 28, textAlign: 'left', fontSize: 14, maxWidth: 640 }}>
          我是你的金融研调助手：说出企业名称，即可生成信贷、投研、尽调、融资方案等分析报告；也可以上传报告，我来评估写作质量。点击下方常用智能体快速@使用，或直接描述你的需求。
        </Paragraph>

        {/* 闲聊气泡区(未命中业务智能体时,默认助手多轮对话,不切视图)——不内滚,整页只留外层一根滚动条 */}
        {chatBubbles.length > 0 && (
          <div style={{ marginBottom: 20, display: 'flex', flexDirection: 'column', gap: 12, flex: '0 0 auto' }}>
            {chatBubbles.map((b, i) => (
              // routing 期间（意图未定）由下面那条居中指示器承担「正在思考」——这里不能再画那条空的
              // assistant 占位气泡，否则同屏出现两个「正在思考…」（2026-10-10 用户实测截图）。
              // 占位仍留在 state 里（首 token 要往它身上写），只是不渲染——删 state 会丢 token。
              (routing && b.role === 'assistant' && !b.content) ? null : (
              <div key={i} style={{
                alignSelf: b.role === 'user' ? 'flex-end' : 'flex-start',
                maxWidth: '80%', padding: '12px 16px', borderRadius: 14,
                background: b.role === 'user' ? 'var(--sem-primary-tint)' : '#fff',
                color: 'var(--sem-text-strong)',
                border: b.role === 'assistant' ? '1px solid var(--sem-border)' : 'none',
                boxShadow: b.role === 'user' ? 'none' : '0 2px 8px rgba(0,0,0,0.04)',
                fontSize: 14, whiteSpace: 'pre-wrap', wordBreak: 'break-word', textAlign: 'left',
              }}>
                {b.content || (b.streaming ? <span style={{ color: 'var(--sem-text-secondary)' }}><LoadingOutlined spin style={{ marginRight: 6 }} />正在思考…</span> : '')}
              </div>
              )
            ))}
          </div>
        )}

        {/* 意图识别中:留在欢迎页显示 loading,不弹气泡,识别完直接跳三栏(或闲聊弹气泡) */}
        {routing && (
          <div style={{ marginBottom: 20, display: 'flex', alignItems: 'center', justifyContent: 'center', gap: 8, color: 'var(--sem-text-secondary)', fontSize: 14, flex: '0 0 auto' }}>
            <LoadingOutlined spin /> 正在思考…
          </div>
        )}

        {/* 聊天输入框（含智能体下拉+上传+发送，直接发消息开聊）— 居中占据主版面 */}
        <div style={{ marginBottom: 16, flex: '0 0 auto' }}>{renderInputBox(true)}</div>

        {/* 常用智能体(仅欢迎页):快捷入口芯片——本人近30天调用 top3(不足全局兜底),
            业务语义图标+名称单行(去简介精简),点击在输入框插 @xxx → 走 @提及路由。
            严格等宽三列:容器 maxWidth 640 居中(窄于输入框 724,层级递减),grid 等分;
            minmax(160px,1fr) 保证窄屏降列而非过度挤压。

            ⚠ 2026-10-09 由 flex 改 grid：原 flex+{flex:'1 1 0'} 只在「芯片数刚好填满一行」
            时等宽——自由写作入口加进来变成 4 个后换行，末行那个独占一行就撑满 640，
            宽度是第一行三个之和（用户实测截图：太丑）。grid 的末行单元只占一列，
            与其它芯片等宽，才是注释里写的「严格等宽三列」。 */}
        {(topAgents.length > 0 || agents.some((a) => a.agentId === FREE_WRITING_AGENT_ID)) && (
          <div style={{ marginBottom: 32, flex: '0 0 auto' }}>
            <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 8, textAlign: 'left' }}>常用智能体</div>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(160px, 1fr))', gap: 10, maxWidth: 640 }}>
              {/* 自由写作入口（v5 §3.3 F4）：与常用智能体同款芯片、固定排第一位。
                  ⚠ 按 free_report_v1 是否已发布自门控——def 未装配时点了也路由不到任何智能体。
                  点击插「@自由写作 」走既有 @提及路由，与其它芯片一致；**不预设 prompt 模板**
                  （原实现填「深入浅出的研究一下[主题]，并总结发现。」，那句话会被 propose_outline
                  当成课题原话 → 报告主题变成整句模板）。 */}
              {agents.some((a) => a.agentId === FREE_WRITING_AGENT_ID) && (
                <div
                  key={FREE_WRITING_AGENT_ID}
                  onClick={() => setInput((prev) => (prev ? prev.replace(/@\S*\s?$/, '') + ' ' : '') + '@自由写作 ')}
                  onMouseEnter={(e) => { const el = e.currentTarget; el.style.borderColor = 'var(--sem-primary)'; el.style.transform = 'translateY(-1px)'; }}
                  onMouseLeave={(e) => { const el = e.currentTarget; el.style.borderColor = 'var(--sem-border)'; el.style.transform = 'none'; }}
                  style={{ display: 'flex', alignItems: 'center', gap: 8, background: '#fff', border: '1px solid var(--sem-border)', borderRadius: 10, padding: '6px 12px', minWidth: 0, cursor: 'pointer', transition: 'all .15s' }}
                >
                  <div style={{ width: 30, height: 30, borderRadius: 6, background: 'var(--sem-primary-tint)', color: 'var(--sem-primary)', display: 'flex', alignItems: 'center', justifyContent: 'center', fontSize: 15, flexShrink: 0 }}>
                    <FileTextOutlined />
                  </div>
                  <div style={{ minWidth: 0, fontSize: 13, fontWeight: 600, color: 'var(--sem-text-strong)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>自由写作</div>
                </div>
              )}
              {/* 只渲染榜单 top3（已在上面的取数处滤掉 FREE_WRITING_AGENT_ID —— 它占固定位，
                  滤必须发生在 slice 之前，否则会少一个名额。见那个 effect 的注释）。 */}
              {topAgents.map((t) => {
                const a = agents.find((x) => x.agentId === t.agentId);
                const family = a?.color_family || '';
                const Icon = FAMILY_ICON[family] || RobotOutlined;
                return (
                  <div
                    key={t.agentId}
                    onClick={() => setInput((prev) => (prev ? prev.replace(/@\S*\s?$/, '') + ' ' : '') + '@' + t.displayName + ' ')}
                    onMouseEnter={(e) => { const el = e.currentTarget; el.style.borderColor = 'var(--sem-primary)'; el.style.transform = 'translateY(-1px)'; }}
                    onMouseLeave={(e) => { const el = e.currentTarget; el.style.borderColor = 'var(--sem-border)'; el.style.transform = 'none'; }}
                    style={{ display: 'flex', alignItems: 'center', gap: 8, background: '#fff', border: '1px solid var(--sem-border)', borderRadius: 10, padding: '6px 12px', minWidth: 0, cursor: 'pointer', transition: 'all .15s' }}
                  >
                    {/* FRC UI 2026-10-08：三卡统一浅青绿图标底（不再按 family 取蓝/红/绿三色） */}
                    <div style={{ width: 30, height: 30, borderRadius: 6, background: 'var(--sem-primary-tint)', color: 'var(--sem-primary)', display: 'flex', alignItems: 'center', justifyContent: 'center', fontSize: 15, flexShrink: 0 }}>
                      <Icon />
                    </div>
                    <div style={{ minWidth: 0, fontSize: 13, fontWeight: 600, color: 'var(--sem-text-strong)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{t.displayName}</div>
                  </div>
                );
              })}
            </div>
            {/* L4 模板上传提示（2026-10-12「模板文件上传」）：自由写作可按上传的模板文件排章节。
                仅在自由写作可用（芯片在场）时出现，常驻一行，不随上传状态变化。 */}
            {agents.some((a) => a.agentId === FREE_WRITING_AGENT_ID) && (
              <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', marginTop: 10, textAlign: 'left' }}>
                自由写作也可以先上传一份现成的报告模板（Word / PDF / Markdown），按它的章节结构来写。
              </div>
            )}
          </div>
        )}
      </div>
    );
  }

  // ========== 对话流模式（有当前会话）==========
  // 碎片 AgentView 优先；无碎片走默认 AgentChatView（单栏 + MessageRenderer 按 phase 选气泡）
  const fragment = thread.agent_type ? getFragment(thread.agent_type) : null;
  const AgentViewComp = fragment?.AgentView;
  const agentInfo = thread.agent_type ? agents.find((a) => a.agentId === thread.agent_type) : null;

  // M3 写作模型卡（聊天输入框附件按钮右侧）：选平台共享或自建模型，写入会话覆盖，下一章生效
  // 模型参数编辑不在此（统一收进「我的模型」，形态对齐管理面）
  const writingModelBar = (
    <div style={{ display: 'flex', alignItems: 'center', gap: 2 }}>
      <Select
        size="small"
        variant="borderless"
        style={{ minWidth: 150, maxWidth: 240 }}
        placeholder={defaultWriterModel ? `默认：${defaultWriterModel}` : '默认：跟随管理面'}
        value={(thread as any)?.model_config_id || undefined}
        allowClear
        options={userModels.map((m) => ({
          label: `${m.name}（${m.model}）${m.shared ? ' · 管理员发布' : ''}`,
          value: m.id,
        }))}
        onChange={(v) => handleModelOverrideChange(v)}
        popupMatchSelectWidth={false}
      />
      {/* 模型参数不在此编辑（统一收进「我的模型」编辑弹框，形态对齐管理面）——
          选中模型后其 model_config.params 在写作链自动生效（RouteService.routeOf 带出） */}
    </div>
  );

  // 知识库选择器（统一知识库多选 2026-10-09）：仅 def 勾了知识库（rag）能力的智能体显示
  // （outline.kbEnabled 门控，fail-closed）；未绑定会话在输入栏多选，随首条携带它的消息
  // 绑定（fill-if-empty）；已绑定=🔒 只读 Tag 集（D2 换库组合=新开对话，私有库 Tag 可点开
  // 看文档抽屉）。与写作模型选择器并排注入写作视图输入栏（单栏聊天视图不放）。
  const kbBar = outline?.kbEnabled === true ? (
    <KbSelector
      boundKbs={thread.selected_kb || []}
      pendingKbs={pendingKbs}
      onPendingChange={setPendingKbs}
      disabled={sending}
    />
  ) : null;

  const agentViewProps: AgentViewProps = {
    thread,
    messages: thread.messages || [],
    isStreaming: sending,
    session: session!,
    agent: agentInfo || null,
    // M3：线程累计自定义命名事件（碎片确认卡/图表数据源；无事件的会话为 undefined）
    events: agentEventsMap[thread.id],
    send: sendConversation,
    stop: stopConversation,
    uploadFile: uploadConversationFile,
    onOpenConfig: SHOW_WRITING_CONFIG ? () => setShowConfigModal(true) : undefined,
  };

  // 标题栏（写作配置按钮受 SHOW_WRITING_CONFIG 开关控制，默认隐藏）
  const agentDisplayName = agentInfo?.displayName || thread.agent_name || thread.agent_type || '对话';
  const titleBar = (
    <div style={{
      height: 64, boxSizing: 'border-box', padding: '0 16px',
      borderBottom: '1px solid var(--sem-divider)',
      display: 'flex', alignItems: 'center', justifyContent: 'space-between',
      flexShrink: 0, background: '#fff',
    }}>
      <span style={{ fontSize: 14, fontWeight: 600, color: 'var(--sem-text-strong)' }}>{agentDisplayName}</span>
      {SHOW_WRITING_CONFIG && (
        <Button icon={<SettingOutlined />} size="small" onClick={() => setShowConfigModal(true)}>
          写作配置
        </Button>
      )}
    </div>
  );

  // v2: 碎片提供 AgentView → 碎片全权控制布局（含标题栏）
  if (AgentViewComp) {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
        {reportRecovery && <ReportRecoveryBanner recovery={reportRecovery} />}
        <div style={{ flex: 1, overflow: 'hidden' }}>
          <AgentViewComp {...agentViewProps} />
        </div>
        <WritingConfigModal
          open={showConfigModal}
          onClose={() => setShowConfigModal(false)}
          isWriting={sending}
          onStartWriting={handleStartWriting}
        />
      </div>
    );
  }

  // v3: 三栏写作布局——两路数据源：
  //   ① 碎片声明 view='writing'（编译期注册，可带定制渲染器/卡片）；
  //   ② 无碎片时运行时探测已发布定义含章节结构 → 框架三栏兜底（新发布智能体免部署立即三栏）。
  //   碎片优先：声明了定制渲染器/正文渲染的碎片（如 EDD）行为零变化。
  //   2026-09-13 能力门：手写碎片（hideUndeclaredCards）按编排勾选做"能力∧声明"合并——
  //   勾选显式 false 才摘页签；outline 未到/失败/defFound=false 一律原样（fail-open，防存量 def 页签消失）。
  //   ⚠ 此处不得用 useMemo：:1037 欢迎页早退 return 在前面，会话/欢迎两帧 hooks 数量不一致
  //   （React #310 "Rendered more hooks than during the previous render"）——保持普通调用。
  const fragmentWriting = (() => {
    const w = fragment?.view === 'writing' ? fragment.writing : null;
    if (!w) return null;
    if (!outline || !w.hideUndeclaredCards) return w;
    if (outline.defFound === false) return w;
    return mergeWritingCapabilities(w, outline);
  })();
  const writingManifest = fragmentWriting ?? runtimeWriting;
  if (writingManifest) {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
        {reportRecovery && <ReportRecoveryBanner recovery={reportRecovery} />}
        <div style={{ flex: 1, overflow: 'hidden' }}>
          <WritingAgentView {...agentViewProps} writing={writingManifest} modelBar={writingModelBar} kbBar={kbBar} />
        </div>
        <WritingConfigModal
          open={showConfigModal}
          onClose={() => setShowConfigModal(false)}
          isWriting={sending}
          onStartWriting={handleStartWriting}
        />
      </div>
    );
  }

  // 默认视图：单栏聊天（MessageRenderer 按 agentId+phase 选气泡，无碎片走 DefaultBubble）
  // 写作模型选择器同样注入（M3：用户侧可在对话框选/切管理面开放的写作模型，会话覆盖只影响写作链）
  // 知识库选库只在写作视图（kbBar 门控 kbEnabled）——单栏聊天为非写作智能体，不放选库
  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
      {reportRecovery && <ReportRecoveryBanner recovery={reportRecovery} />}
      {titleBar}
      <div style={{ flex: 1, overflow: 'hidden' }}>
        <AgentChatView {...agentViewProps} modelBar={writingModelBar} />
      </div>
      <WritingConfigModal
        open={showConfigModal}
        onClose={() => setShowConfigModal(false)}
        isWriting={sending}
        onStartWriting={handleStartWriting}
      />
    </div>
  );
}
