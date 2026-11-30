import { useState } from 'react';
import { Segmented } from 'antd';
import { ApartmentOutlined, NodeIndexOutlined } from '@ant-design/icons';
import type { Thread } from '@/types';
import EventFlowCard from './EventFlowCard';
import ExplainabilityGraphCard from './ExplainabilityGraphCard';
import { NON_QA_EVENT_TYPES, QA_EVENT_TYPES } from './eventFlow';

/**
 * 可解释性卡（右栏工作区「可解释性」页签内容，框架固定布局）。
 *
 * 两种视图（Segmented 切换，默认推导图）：
 *   1. 推导图：事后反查可解释性分析（产物重建，非实时记录）——从 skill.schema 规则 +
 *      工单栏位值 + 报告正文反查「内容怎么生成/怎么提取/怎么得出结论」，渲染成分层泳道图，
 *      ch9 结论为根（结论树）。零新增埋点，诚实标注边界。
 *   2. 过程事件：event_log 真数据事件流（思维链阶段 THOUGHT_STAGE + 多源仲裁冲突
 *      ARBITRATION_CONFLICT）——QA gate 事件流已拆到独立「质检」页签（QaCard），
 *      reserveTypes=QA 三类保证绝不重复出现在本卡。
 *
 * 默认视图=推导图（用户 2026-09-16 拍板改）。!517 旧口径「无工单号默认过程事件」的前提
 * 已失效：当时 DD 未接推导、无票必空图；现推导图读回路由键已支持无票会话退 session key
 * （useExplainabilityGraph :171），DD 八章 107 链真数据出真图。拉取失败/零链时图卡
 * 自带诚实空态（提示可切「过程事件」+重试按钮），不再需要预防性默认事件流。
 *
 * 例外（2026-10-11 推导图支持面）：推导 spec 只认 due-diligence-* 与 edd-chapter-* 技能族，
 * 其余（投价 ivr-chapter-*、自由写作 consulting-analysis）推导图结构性为空——outline 下发
 * derivationSupported=false → manifest.explainabilityDefaultView='events' → defaultView
 * prop 让这类场景默认「过程事件」（event_log THOUGHT_STAGE 真数据都有）。用户手动切换
 * （Segmented）永远优先于默认值。
 */
export default function ExplainabilityCard({ thread, defaultView }: {
  thread: Thread | null;
  /** 该场景推导图不支持（derivationSupported=false）时的默认视图；undefined=推导图。 */
  defaultView?: 'graph' | 'events';
}) {
  const [userMode, setUserMode] = useState<'graph' | 'events' | null>(null);
  const mode = userMode ?? defaultView ?? 'graph';
  return (
    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
      <div style={{ padding: '8px 14px 2px' }}>
        <Segmented
          size="small"
          block
          value={mode}
          onChange={(v) => setUserMode(v as 'graph' | 'events')}
          options={[
            { label: '推导图', value: 'graph', icon: <ApartmentOutlined /> },
            { label: '过程事件', value: 'events', icon: <NodeIndexOutlined /> },
          ]}
        />
      </div>
      {mode === 'graph' ? (
        <ExplainabilityGraphCard thread={thread} />
      ) : (
        <EventFlowCard
          thread={thread}
          types={NON_QA_EVENT_TYPES}
          showOthers
          reserveTypes={QA_EVENT_TYPES}
          emptyIcon={<NodeIndexOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />}
          emptyTitle="暂无过程事件"
          emptyHint="思维链阶段与多源仲裁冲突的判定记录将在此展示"
        />
      )}
    </div>
  );
}
