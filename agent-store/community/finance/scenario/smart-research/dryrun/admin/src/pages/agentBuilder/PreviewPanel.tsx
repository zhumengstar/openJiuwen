import type { ReactNode } from 'react';
import type { WizardState, WizardResources } from './types';
import { RETRIEVAL_CHANNELS, TRACE_MAP, arbitrationSummary, channelLabel, resourcesForChannel } from './capabilities';
import FlowDiagram from './FlowDiagram';
import ChapterStructure from './ChapterStructure';
import { SEM } from '../../design-tokens';

/**
 * 右栏 · 实时预览（340px sticky）：
 * 头部（头像+名称+描述）→ 章节结构 → 写作顺序 → 高级配置摘要 → 写作模型。
 * 「高级配置摘要」与高级配置卡 1:1 对齐：同 6 个小节、同标题、同顺序、只读——
 * 数据源与检索逐渠道展示已选资源、可信网站展示站点名（与发布确认页同一套数据源函数）。
 */

function PreviewSection({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div style={{ borderTop: `1px solid ${SEM.divider}`, padding: '10px 0 2px' }}>
      <div style={{ fontSize: 12.5, fontWeight: 600, color: SEM.textSecondary, marginBottom: 6 }}>{title}</div>
      {children}
    </div>
  );
}

/** 摘要行：标题灰 + 值（与发布确认页 label：value 风格一致） */
function SummaryLine({ label, value, muted }: { label: string; value: ReactNode; muted?: boolean }) {
  return (
    <div style={{ fontSize: 12.5, lineHeight: 2, color: muted ? SEM.textTertiary : undefined }}>
      <span style={{ color: SEM.textTertiary }}>{label}：</span>{value}
    </div>
  );
}

export default function PreviewPanel({ state, resources }: { state: WizardState; resources: WizardResources }) {
  const { cap } = state;
  const modelName = resources.models.find((m) => m.id === state.modelId)?.name;
  /** 可信网站勾选集（domain）→ 站点名（候选列表查不到时回退域名） */
  const trustedNames = cap.trustedSites.map(
    (d) => state.trustedSiteOptions.find((s) => s.domain === d)?.name || d,
  );

  return (
    <div style={{ background: '#fff', border: `1px solid ${SEM.border}`, borderRadius: 12, padding: '14px 16px' }}>
      {/* 头部：名称首字头像 + 名称 + 描述 */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
        <div style={{
          width: 36, height: 36, borderRadius: 10, flexShrink: 0,
          background: SEM.primaryWash, color: SEM.primary,
          display: 'flex', alignItems: 'center', justifyContent: 'center',
          fontSize: 15, fontWeight: 600,
        }}>
          {state.name.trim().charAt(0) || '报'}
        </div>
        <div style={{ minWidth: 0 }}>
          <div style={{ fontSize: 14, fontWeight: 600, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {state.name || <span style={{ color: SEM.textTertiary }}>未命名智能体</span>}
          </div>
          <div style={{ fontSize: 12, color: SEM.textTertiary, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {state.desc || '一句话描述将显示在这里'}
          </div>
        </div>
      </div>

      <PreviewSection title="章节结构">
        <ChapterStructure state={state} skills={resources.skills} />
      </PreviewSection>

      <PreviewSection title="写作顺序">
        <FlowDiagram batches={state.batches} />
      </PreviewSection>

      {/* 高级配置摘要：与高级配置卡 6 节对齐（数据源与检索 → 多源仲裁 → 可信网站 → 溯源 → 质检 → 可解释性） */}
      <PreviewSection title="高级配置">
        <div style={{ marginBottom: 4 }}>
          <div style={{ fontSize: 12, fontWeight: 600, color: SEM.textSecondary, lineHeight: 2 }}>数据源与检索</div>
          {RETRIEVAL_CHANNELS.map((ch) => {
            const enabled = cap.retrieval.includes(ch.key);
            if (!enabled) return <SummaryLine key={ch.key} label={ch.label} value="未启用" muted />;
            const res = resourcesForChannel(ch.key, resources.kbs, state.kbNames, resources.mcps, state.mcpNames);
            return (
              <SummaryLine
                key={ch.key}
                label={channelLabel(ch.key)}
                value={res.length > 0 ? res.join('、') : <span style={{ color: SEM.textTertiary }}>未选择</span>}
              />
            );
          })}
        </div>
        <SummaryLine
          label="多源仲裁"
          value={arbitrationSummary(cap)}
        />
        <SummaryLine
          label="可信网站"
          value={cap.trustedSites.length > 0 ? `开（${trustedNames.join('、')}）` : '关'}
        />
        <SummaryLine
          label="溯源"
          value={
            !cap.traceability
              ? '已关闭'
              : cap.retrieval.length > 0
                ? cap.retrieval.map((c) => TRACE_MAP[c].label).join('、')
                : '未启用检索，无溯源'
          }
        />
        <SummaryLine
          label="质检"
          value={
            !cap.qualityCheck
              ? '关'
              : state.qualitySkill
                ? `开（技能：${resources.skills.find((s) => s.name === state.qualitySkill)?.skillNameCn || state.qualitySkill}）`
                : '开'
          }
        />
        <SummaryLine label="可解释性" value={cap.thoughtChain ? '开' : '关'} />
      </PreviewSection>

      <PreviewSection title="写作模型">
        <SummaryLine label="整份报告统一使用" value={modelName || '系统默认'} />
      </PreviewSection>
    </div>
  );
}
