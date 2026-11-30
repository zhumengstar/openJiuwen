import { useState } from 'react';
import { BookOutlined, SafetyCertificateOutlined } from '@ant-design/icons';
import { Modal } from 'antd';
import type { Thread } from '@/types';
import EventFlowCard from './EventFlowCard';
import { QA_EVENT_TYPES } from './eventFlow';
import { useQaCatalog } from '@/hooks/useExplainability';
import { FONT, TAG_STYLE } from '@/design-tokens';

/**
 * 质检卡（右栏工作区「质检」页签内容，框架固定布局，接 event_log 真数据）。
 *
 * 独立质检页签 = QA gate 事件流（章级/报告级/规则判定）+ 判定依据表。
 * 严格白名单：只渲染 QA 三类事件，不做「其他事件」兜底（未知类型归属可解释性卡，
 * 防跨卡重复渲染）。空态场景中性（框架通用——standalone-report 未声明
 * hideUndeclaredCards 也会显示本页签，不能写 EDD 专用话术）。
 *
 * 质检透明化（spec 2026-10-08 PR-B；三层定名对齐 2026-10-09 二轮拍板）：顶部目录入口
 * 「本场景支撑 N 项检查 · X 类 · 生成期自动 Y 项 ▸」→ antd Modal 全目录，按<b>层</b>分组
 * （章级/报告级/语义通读+生成期旁路——FRC 对外定名，2026-10-12 用户拍板层名统一「语义通读」；层名/副标题后端单源下发），层内条目
 * 带六分类小签（categoryName）。数据源 GET /api/qa-catalog，前端零硬编码；目录拉取失败
 * → 入口不渲染，页签降级为原视图。目录同时以 {categories, layerByRuleType, layerNames}
 * 视图透传 EventFlowCard——面板三层分节的标题定名与 legacy 钻取行归层反查共用单源。
 */
/** 行内操作回调（P1 spec 2026-10-12 §6）——透传 EventFlowCard：面板行 ⚡修正/🙈忽略 与顶部
 *  「⚡ 生成优化清单」按钮经会话通道发送话术；返回 false=本轮未接受（连点闩不记录）。
 *  缺省（无回调方）纯展示，行为不变。 */
export default function QaCard({ thread, refreshKey, onFindingAction }: {
  thread: Thread | null; refreshKey?: number; onFindingAction?: (text: string) => boolean | void;
}) {
  const [catalogOpen, setCatalogOpen] = useState(false);
  const catalog = useQaCatalog(thread?.agent_type ?? undefined);
  const catalogView = catalog.loaded ? {
    categories: catalog.categories,
    layerByRuleType: catalog.layerByRuleType,
    layerNames: Object.fromEntries(catalog.layers.map((l): [string, string] => [l.key, l.name])),
    mechanismByRuleType: catalog.mechanismByRuleType,
    mechanismNames: catalog.mechanismNames,
  } : undefined;
  return (
    <div style={{ flex: 1, display: 'flex', flexDirection: 'column', minHeight: 0 }}>
      {catalog.loaded && (
        <div style={{ padding: '8px 16px 0', flexShrink: 0 }}>
          <div
            onClick={() => setCatalogOpen(true)}
            style={{
              display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: FONT.body,
              color: 'var(--sem-text-secondary)', border: '1px solid var(--sem-divider)',
              borderRadius: 8, padding: '4px 10px', cursor: 'pointer', background: '#fff',
            }}
          >
            <BookOutlined style={{ fontSize: FONT.body }} />
            <span>
              本场景支撑 {catalog.total} 项检查 · {catalog.categories.length} 类 · 生成期自动 {catalog.writeRail} 项
            </span>
            <span style={{ color: 'var(--sem-text-tertiary)' }}>▸</span>
          </div>
        </div>
      )}
      <EventFlowCard
        thread={thread}
        types={QA_EVENT_TYPES}
        groupByBatch
        refreshKey={refreshKey}
        catalog={catalogView}
        onFindingAction={onFindingAction}
        emptyIcon={<SafetyCertificateOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />}
        emptyTitle="暂无质检事件"
        emptyHint="生成期不自动质检；点「质检一下」运行三级质检（章级 / 报告级 / 语义通读），记录将在此展示"
      />
      <Modal
        open={catalogOpen}
        onCancel={() => setCatalogOpen(false)}
        footer={null}
        title="检查项目录"
        width={640}
      >
        <div style={{ maxHeight: '60vh', overflow: 'auto', fontSize: FONT.body }}>
          {catalog.layers.map((l) => (
            <div key={l.key} style={{ marginBottom: 12 }}>
              <div style={{ fontWeight: 600, fontSize: FONT.strong, marginBottom: 4 }}>
                {l.name}
                <span style={{ fontWeight: 400, fontSize: FONT.meta, color: 'var(--sem-text-secondary)', marginLeft: 6 }}>{l.subtitle}</span>
                <span style={{ fontWeight: 400, fontSize: FONT.meta, color: 'var(--sem-text-secondary)', marginLeft: 6 }}>{l.items.length} 项</span>
              </div>
              {l.items.map((it) => (
                <div key={it.ruleType} style={{ display: 'flex', gap: 8, alignItems: 'baseline', padding: '2px 0' }}>
                  <span style={{ flexShrink: 0, minWidth: 96 }}>{it.name}</span>
                  <span style={{ flex: 1, color: 'var(--sem-text-secondary)' }}>{it.desc}</span>
                  {/* 机制小签（Phase A D2：仅 LLM 研判条目显示——确定性不标降噪；名目录单源；
                      描边签与面板机制签同款，antd Tag 换装统一小签族） */}
                  {it.mechanism === 'llm_judge' && catalog.mechanismNames?.[it.mechanism] ? (
                    <span style={{ ...TAG_STYLE, flexShrink: 0 }}>{catalog.mechanismNames[it.mechanism]}</span>
                  ) : null}
                  <span style={{ ...TAG_STYLE, flexShrink: 0 }}>{it.categoryName}</span>
                </div>
              ))}
            </div>
          ))}
        </div>
      </Modal>
    </div>
  );
}
