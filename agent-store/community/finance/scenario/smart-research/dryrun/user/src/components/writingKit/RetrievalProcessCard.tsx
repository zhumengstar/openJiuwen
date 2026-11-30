import { useMemo, useState } from 'react';
import { memo } from 'react';
import { Collapse } from 'antd';
import { LoadingOutlined, CheckCircleFilled, SearchOutlined, ClockCircleOutlined, DownOutlined, RightOutlined, ExpandOutlined, WarningOutlined } from '@ant-design/icons';
import type { Message } from '../../types';

/**
 * 检索过程卡片流（检索可视化，doc/plans/retrieval-visibility-plan-2026-09-17.md §6.1）。
 *
 * 数据源：SSE phase=retrieval_chN，content 为 NDJSON（每行一个事件，后端每事件一个 token）：
 * - {t:"plan",needs:[{sid,need,kw,src}]}   取材计划整批（"以哪些主题搜"的真值源）
 * - {t:"search",st:"start",tool,q,sid}     一次检索开始（转圈）
 * - {t:"search",st:"done",tool,q,sid,n,srcs,ms}  检索结束（结果数+来源≤5条+耗时）
 *
 * 渲染两级：计划卡（逐节需求/关键词/来源偏好 + 状态机 待取材→检索中→已取材N条/无结果）
 * + 执行行（真实查询串 → 结果数，可展开来源列表）。无 plan 事件的章退化为"检索记录"平铺流。
 * 保序由后端保证（单章单生产者 + seq 差量 + SSE FIFO），本组件只按到达序渲染，不做重排。
 */

type NeedItem = { sid: string; need: string; kw?: string[]; src?: string };
type SearchEvent = {
  t: 'search';
  st: 'start' | 'done';
  tool: string;
  q?: string | null;
  sid?: string | null;
  n?: number;
  srcs?: { title: string; url?: string }[];
  ms?: number;
};
type RetrievalEvent = ({ t: 'plan'; needs: NeedItem[] } | SearchEvent) & { seq?: number };

/**
 * content → 事件数组。双保险解析（!589）：
 * 1. 正常态=NDJSON（后端每事件一 token 尾带 \n）；
 * 2. 防御态=相邻 token 被累积器直接拼接成 {...}{...} 单行（旧版本无换行/粘包）——
 *    按括号平衡逐个提取 JSON 对象（引号内花括号/转义不计深度），逐段 parse。
 * 坏段静默跳过，不拖垮整卡。
 */
function parseEvents(content: string): RetrievalEvent[] {
  const out: RetrievalEvent[] = [];
  const s = content || '';
  let i = 0;
  while (i < s.length) {
    const start = s.indexOf('{', i);
    if (start < 0) break;
    let depth = 0;
    let inStr = false;
    let esc = false;
    let end = -1;
    for (let j = start; j < s.length; j++) {
      const ch = s[j];
      if (inStr) {
        if (esc) esc = false;
        else if (ch === '\\') esc = true;
        else if (ch === '"') inStr = false;
      } else if (ch === '"') {
        inStr = true;
      } else if (ch === '{') {
        depth++;
      } else if (ch === '}') {
        depth--;
        if (depth === 0) { end = j; break; }
      }
    }
    if (end < 0) break;  // 尾部半截对象（理论不发生——后端整事件发送），丢弃
    try {
      const o = JSON.parse(s.slice(start, end + 1));
      if (o && (o.t === 'plan' || o.t === 'search')) out.push(o);
    } catch { /* 坏段跳过 */ }
    i = end + 1;
  }
  // seq 去重（2026-09-23 转圈修复）：lead 轮询失败重发会重复推事件（设计如此，"至多重复不倒序"），
  // 重复的 start 无新增 done 配对 → 计数式 running(starts>dones) 被永久拉真 = 写完后卡片仍转圈
  // （13:05 灰度实锤：DB 落库 4start/4done 平衡，直播累积消息因重发偏斜）。事件自带 seq，重复取先到者。
  const seenSeq = new Set<number>();
  return out.filter((e) => {
    const seq = (e as { seq?: number }).seq;
    if (typeof seq === 'number') {
      if (seenSeq.has(seq)) return false;
      seenSeq.add(seq);
    }
    return true;
  });
}

/** 工具显示名（口径同检索规则：search_kb 语义检索 / fetch_section 章节全文 / web_search* 联网 / api 接口）。 */
function toolLabel(tool: string): string {
  if (!tool) return '检索';
  if (tool === 'search_kb' || /_search$/.test(tool)) return '知识库检索';
  if (tool === 'fetch_section' || /_fetch$/.test(tool)) return '章节全文';
  if (/web.?search/i.test(tool)) return '联网检索';
  if (/api/i.test(tool)) return '接口调用';
  return tool;
}

/** 来源偏好显示名（MaterialNeed.preferredSource 值域 kb|db|web|user_input|any）。 */
function srcLabel(src?: string): string {
  switch (src) {
    case 'kb': return '知识库';
    case 'db': return '数据库';
    case 'web': return '联网';
    case 'user_input': return '用户提供';
    default: return '不限';
  }
}

function needState(sid: string, searches: SearchEvent[]): { running: boolean; total: number; zero: boolean } {
  let starts = 0;
  let dones = 0;
  let total = 0;
  for (const e of searches) {
    if (e.st === 'start') starts++;
    else { dones++; total += e.n || 0; }
  }
  return { running: starts > dones, total, zero: dones > 0 && total === 0 };
}

/** 单条执行行（可展开来源）。idx=全局序号（openSrcs 键），闭包在组件内构建——
 *  修复：此前 onToggle 闭包捕获组件体里累加的 let execIdx 变量绑定，点击时恒为最后一条
 *  的下标 → 只有最后一行能收起/展开（验收实锤）。 */
function ExecLine({ ev, idx, open, onToggle }: { ev: SearchEvent; idx: number; open: boolean; onToggle: (i: number) => void }) {
  const label = toolLabel(ev.tool);
  const done = ev.st === 'done';
  const q = ev.q ? `「${ev.q}」` : '';
  const suffix = ev.sid ? ` ${ev.sid}` : '';
  const hasSrcs = done && (ev.srcs?.length ?? 0) > 0;
  return (
    <div style={{ paddingLeft: 14, fontSize: 12.5, lineHeight: 1.7, color: 'var(--sem-text-secondary)' }}>
      <span style={{ color: 'var(--sem-text-tertiary)' }}>↳</span>{' '}
      以{q || ` ${label}`}检索（{label}{suffix}）{' '}
      {done ? (
        (ev.n ?? 0) > 0 ? (
          <span style={{ color: 'var(--sem-success)' }}>✓ {ev.n} 条结果</span>
        ) : (
          <span style={{ color: 'var(--sem-warning)' }}>无结果</span>
        )
      ) : (
        <LoadingOutlined style={{ color: 'var(--sem-primary)', fontSize: 11 }} />
      )}
      {typeof ev.ms === 'number' && ev.ms >= 0 && done && (
        <span style={{ color: 'var(--sem-text-tertiary)', marginLeft: 4 }}>{ev.ms}ms</span>
      )}
      {hasSrcs && (
        <span
          onClick={() => onToggle(idx)}
          style={{ cursor: 'pointer', color: 'var(--sem-primary)', marginLeft: 8, userSelect: 'none', fontSize: 12 }}
        >
          {open ? <><DownOutlined /> 收起来源</> : <><RightOutlined /> 来源</>}
        </span>
      )}
      {open && hasSrcs && (
        <div style={{ margin: '2px 0 4px', padding: '4px 8px', background: 'var(--sem-band-bg)', borderRadius: 4, border: '1px solid var(--sem-divider)' }}>
          {(ev.srcs || []).map((s, i) => (
            <div key={i} style={{ fontSize: 12, lineHeight: 1.6 }}>
              {s.url ? (
                <a href={s.url} target="_blank" rel="noreferrer" style={{ color: 'var(--sem-primary)', wordBreak: 'break-all' }}>
                  {s.title || s.url}
                </a>
              ) : (
                <span>{s.title}</span>
              )}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

function RetrievalProcessCard({ msg, embedded, onExpandRequest }: { msg: Message; embedded?: boolean; onExpandRequest?: (text: string) => void }) {
  // parseEvents 按内容 memo（渲染风暴治理）：卡流 NDJSON 单卡可达 13.7KB+（几十个事件逐个
  // JSON.parse），此前挂在组件体里每次父渲染都全量重扫——50ms flush × 历史会话多卡 = 主渲染成本源。
  // 内容不变零解析；流式增长时每事件只解析一次增量后的全量（NDJSON 追加式，代价可摊）。
  const events = useMemo(() => parseEvents(msg.content || ''), [msg.content]);
  const streaming = !!msg.streaming;
  const [manual, setManual] = useState<boolean | null>(null);
  const [openSrcs, setOpenSrcs] = useState<Set<number>>(new Set());

  // W1.5-FixD 扩搜入口（2026-09-18 用户拍板：对话为唯一处理入口，按钮降级为预填）：
  // 点击只把扩搜请求预填进聊天输入框（不执行）——用户补充主题后发送，DeepAgent 调工具走编排器链路
  //（写作中→report_control expand_search / 已结束→start_report expand），修掉历史会话 404 与
  // 前端直调 REST 的入口碎片化。章号取 phase=retrieval_chN。
  const chapterNum = (() => {
    const m = /retrieval_ch(\d+)/.exec(msg.phase || '');
    return m ? parseInt(m[1], 10) : 0;
  })();
  // 扩搜按钮暂时隐藏（2026-09-20 用户实测：受理后进展/结果不可见，感知上与普通重写无差别）。
  // 工具链路与对话入口保留——用户明确说"扩大搜索"仍可用；等跨章一致性第7波（7.2 公共检索收编 /
  // 7.1 前情提要）落地、补上受理回执+完成播报+新执行行标注后再重开此开关。
  const EXPAND_ENTRY_VISIBLE = false;
  const canExpand = EXPAND_ENTRY_VISIBLE && chapterNum > 0 && !!onExpandRequest;
  const prefillExpand = () => {
    onExpandRequest?.(`第${chapterNum}章资料不够，请扩大搜索，补充主题：`);
  };

  // 无事件（消息刚建/内容空）不渲染——避免空壳卡（中间态短暂存在，事件到达即出）
  if (events.length === 0) return null;

  // 多轮安全（!593）：重写轮事件会追加进同一条消息（live 合并/落库重放），取**最后一个** plan
  // 及其之后的搜索事件 = 只展示最新一轮；无 plan（检索记录模式）则全取。
  const planEvents = events.filter((e): e is Extract<RetrievalEvent, { t: 'plan' }> => e.t === 'plan');
  const plan = planEvents.length > 0 ? planEvents[planEvents.length - 1] : undefined;
  const tailStart = plan ? events.lastIndexOf(plan) + 1 : 0;
  // 同 (tool+q+sid) 键折叠保留最新态。!738 改"按键配对"取代 !592 的"只合并相邻"：并行检索
  // 交错到达（start1,start2,done1,done2），相邻合并配不上对 → 孤儿 start 永久转圈（18:12 截图
  // 实锤：转圈行与打勾行同查询文本）。规则：start→start（重发冗余）与 start→done（配对）取新态；
  // done→start/done = 真实第二次检索，另起新行保留历史。
  const searches: SearchEvent[] = [];
  const lastIdx = new Map<string, number>();
  for (const e of events.slice(tailStart).filter((e): e is SearchEvent => e.t === 'search')) {
    const k = `${e.tool}|${e.q || ''}|${e.sid || ''}`;
    const li = lastIdx.get(k);
    if (li != null && searches[li].st === 'start') {
      searches[li] = e;
    } else {
      lastIdx.set(k, searches.length);
      searches.push(e);
    }
  }
  /** 有在飞检索行（start 未被 done 配对；折叠规则已把 start→done 收敛成 done）。 */
  const hasInFlight = searches.some((e) => e.st === 'start');
  const expanded = manual != null ? manual : streaming || hasInFlight;

  // 计划卡状态聚合：sid → 该节执行事件
  const bySid = new Map<string, SearchEvent[]>();
  const orphans: SearchEvent[] = [];
  for (const e of searches) {
    const key = e.sid || '';
    if (plan && key && plan.needs.some((n) => n.sid === key)) {
      if (!bySid.has(key)) bySid.set(key, []);
      bySid.get(key)!.push(e);
    } else {
      orphans.push(e);
    }
  }
  const totalResults = searches.reduce((s, e) => s + (e.st === 'done' ? e.n || 0 : 0), 0);
  const doneCount = searches.filter((e) => e.st === 'done').length;
  // 头部状态（2026-10-12 修）：按数据判，不再只看"相位是否还在流"。
  //   ① 进行中：相位仍在流 或 有在飞检索行 → 转圈；
  //   ② 有缺口：计划里的主题一条材料都没取到（待取材 / 无结果）→ ⚠；
  //   ③ 否则 → ✓。
  // 旧实现是 `streaming || 有在飞行 ? 转圈 : ✓`——而 `streaming = !!msg.streaming`，DB 回灌的消息
  // **没有**该字段（undefined → false）⇒ 刷新后取材卡凭空打勾（与进度气泡结论相反，!923 起进度气泡
  // 已不用该字段判完成）；且相位收口（章写完）≠ 取材完成，缺料时照样 ✓。两条都归到"按数据判"。
  const pendingNeeds = plan
    ? plan.needs.filter((n) => {
        const evs = bySid.get(n.sid) || [];
        const st = needState(n.sid, evs);
        return !st.running && (evs.length === 0 || st.zero);   // 待取材 或 无结果
      })
    : [];

  // 有计划时计划卡下的执行行总数（补充检索执行行的 idx 基址，跨渲染稳定——openSrcs 键）。
  // 此前用组件体里 let execIdx 自增+闭包捕获，点击时恒为最后一条下标 → 只有最后一行能收起（实锤）。
  const plannedExecCount = plan ? plan.needs.reduce((s, m) => s + (bySid.get(m.sid)?.length || 0), 0) : 0;
  const toggle = (i: number) => {
    setOpenSrcs((prev) => {
      const next = new Set(prev);
      if (next.has(i)) next.delete(i); else next.add(i);
      return next;
    });
  };

  const header = (
    <span style={{ fontSize: 13, color: 'var(--sem-text-secondary)', display: 'inline-flex', alignItems: 'center', gap: 6, width: '100%' }}>
      <SearchOutlined />
      <span style={{ flex: 1 }}>
        {plan
          ? `本章取材计划（${plan.needs.length} 个主题）`
          : '检索记录'}
        {doneCount > 0 && (
          <span style={{ color: 'var(--sem-text-tertiary)', marginLeft: 8, fontSize: 12 }}>
            检索 {doneCount} 次 · 材料 {totalResults} 条
          </span>
        )}
      </span>
      {canExpand && (
        <span
          onClick={(e) => {
            e.stopPropagation();
            prefillExpand();
          }}
          title="填入对话框——补充主题后发送，由智能体扩大搜索"
          style={{ cursor: 'pointer', color: 'var(--sem-primary)', flexShrink: 0, fontSize: 12, userSelect: 'none' }}
        >
          <ExpandOutlined /> 扩大搜索
        </span>
      )}
      {hasInFlight || streaming ? (
        <LoadingOutlined style={{ color: 'var(--sem-primary)', flexShrink: 0 }} />
      ) : pendingNeeds.length > 0 ? (
        <span
          title={`未取到材料：${pendingNeeds.map((n) => n.sid).join('、')}`}
          style={{ color: 'var(--sem-warning)', flexShrink: 0, display: 'inline-flex', alignItems: 'center', gap: 4, fontSize: 12, userSelect: 'none' }}
        >
          <WarningOutlined /> {pendingNeeds.length} 个主题未取到材
        </span>
      ) : (
        <CheckCircleFilled style={{ color: 'var(--sem-success)', flexShrink: 0 }} />
      )}
    </span>
  );

  const body = (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 8, paddingTop: 2 }}>
      {plan?.needs.map((n) => {
        const evs = bySid.get(n.sid) || [];
        const st = needState(n.sid, evs);
        const stateNode = st.running ? (
          <span style={{ color: 'var(--sem-primary)' }}><LoadingOutlined style={{ fontSize: 11 }} /> 检索中</span>
        ) : evs.length === 0 ? (
          <span style={{ color: 'var(--sem-text-tertiary)' }}><ClockCircleOutlined /> 待取材</span>
        ) : st.zero ? (
          <span style={{ color: 'var(--sem-warning)' }}>无结果</span>
        ) : (
          <span style={{ color: 'var(--sem-success)' }}>✓ 已取材 {st.total} 条</span>
        );
        // 该卡执行行的全局 idx 基址 = 之前所有计划卡执行行数之和（跨渲染稳定，openSrcs 键）
        const base = plan.needs.slice(0, plan.needs.indexOf(n))
          .reduce((s, m) => s + (bySid.get(m.sid)?.length || 0), 0);
        return (
          <div key={n.sid} style={{ border: '1px solid var(--sem-divider)', borderRadius: 6, padding: '6px 10px', background: 'var(--sem-band-bg)' }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <span style={{ fontWeight: 600, fontSize: 13, color: 'var(--sem-text-strong)' }}>
                {n.sid} {n.need}
              </span>
              <span style={{ flex: 1 }} />
              {stateNode}
            </div>
            <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)', marginTop: 2 }}>
              {n.kw && n.kw.length > 0 && <span>关键词：{n.kw.join(' · ')}</span>}
              {n.kw && n.kw.length > 0 && <span style={{ margin: '0 6px', color: 'var(--sem-border)' }}>｜</span>}
              <span>来源：{srcLabel(n.src)}</span>
            </div>
            {evs.map((e, ei) => {
              const idx = base + ei;
              return <ExecLine key={idx} ev={e} idx={idx} open={openSrcs.has(idx)} onToggle={toggle} />;
            })}
          </div>
        );
      })}
      {/* 无计划匹配的执行行（writer 补检索 / 无 plan 事件的章）：独立小卡或平铺 */}
      {orphans.length > 0 && !plan && (
        <div style={{ border: '1px solid var(--sem-divider)', borderRadius: 6, padding: '6px 10px', background: 'var(--sem-band-bg)' }}>
          {orphans.map((e, oi) => {
            return <ExecLine key={oi} ev={e} idx={oi} open={openSrcs.has(oi)} onToggle={toggle} />;
          })}
        </div>
      )}
      {plan && orphans.length > 0 && (
        <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>补充检索：</div>
      )}
      {plan && orphans.map((e, oi) => {
        const idx = plannedExecCount + oi;
        return <ExecLine key={idx} ev={e} idx={idx} open={openSrcs.has(idx)} onToggle={toggle} />;
      })}
    </div>
  );

  // 嵌入态（物理整合）：渲染在章节进展气泡展开体内部——无外层折叠，细字标题+卡体。
  // 折叠交给宿主气泡（气泡收起=卡片一起收起）。
  if (embedded) {
    return (
      <div style={{ marginTop: 8, padding: '8px 10px', background: '#fff', border: '1px dashed var(--sem-border)', borderRadius: 6 }}>
        <div style={{ marginBottom: 6 }}>{header}</div>
        {body}
      </div>
    );
  }

  return (
    <div style={{ marginBottom: 8 }}>
      <Collapse
        size="small"
        activeKey={expanded ? ['retrieval'] : []}
        onChange={(keys) => setManual(Array.isArray(keys) && keys.length > 0)}
        style={{ background: '#fff', borderRadius: 8, border: '1px solid var(--sem-divider)' }}
        items={[
          {
            key: 'retrieval',
            label: header,
            children: body,
          },
        ]}
      />
    </div>
  );
}

/**
 * 按值 memo（2026-09-23 渲染风暴治理）：50ms 流式 flush 下历史会话有多张检索卡（含 13.7KB+
 * 大卡），未变的卡必须跳过重渲染。比较器只比渲染输出相关字段——msg 对象身份会被重放/落库回填
 * 换新但内容相同；onExpandRequest 为 useCallback 稳定引用（WritingAgentView）。
 */
export default memo(RetrievalProcessCard, (p, n) =>
  p.msg.content === n.msg.content
  && !!p.msg.streaming === !!n.msg.streaming
  && p.msg.phase === n.msg.phase
  && !!p.embedded === !!n.embedded
  && p.onExpandRequest === n.onExpandRequest);
