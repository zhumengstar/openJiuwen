import { useEffect, useState } from 'react';
import type { ReactNode } from 'react';
import { Input, Alert } from 'antd';
import type { WizardState, WizardResources } from './types';
import { useBatchOps } from './useBatchOps';
import ChapterBatchCard from './ChapterBatchCard';
import CapabilityCard from './CapabilityCard';
import AdvancedCard from './AdvancedCard';
import PreviewPanel from './PreviewPanel';
import { qualitySkillCandidates } from './capabilities';
import { SEM } from '../../design-tokens';
import { fetchModelFormats } from '../../services/resources';
import type { ApiFormat, ModelParamsValue } from '../../components/modelParams';

/** 发布页「修改」跳转锚点 */
export type OrchestrateFocus = 'basic' | 'batch' | 'data' | 'advanced' | 'model';

interface Props {
  state: WizardState;
  resources: WizardResources;
  patch: (p: Partial<WizardState>) => void;
  focus?: OrchestrateFocus | null;
  /** 发布检查发现的依赖类 blocker 文案（回编排页时顶部提示，供参考修改） */
  depHints?: string[];
}

/** focus → 滚动目标锚点 / 高亮卡片（锚点 id 是 StepPublish「修改」跳转契约，勿改） */
const FOCUS_SCROLL_ID: Record<OrchestrateFocus, string> = {
  basic: 'ob-card-basic',
  batch: 'ob-card-batch',
  data: 'ob-data',            // CapabilityCard 内「数据源与检索」小节
  advanced: 'ob-card-advanced',
  model: 'ob-card-model',
};
const FOCUS_HL_ID: Record<OrchestrateFocus, string> = {
  basic: 'ob-card-basic',
  batch: 'ob-card-batch',
  data: 'ob-card-advanced',   // data 小节在高级配置卡内，高亮整卡
  advanced: 'ob-card-advanced',
  model: 'ob-card-model',
};

function ConfigCard({ id, title, hl, children }: { id: string; title: string; hl: boolean; children: ReactNode }) {
  return (
    <div
      id={id}
      style={{
        background: '#fff', borderRadius: 12, padding: '14px 18px', marginBottom: 12,
        border: `1px solid ${hl ? SEM.primary : SEM.border}`,
        boxShadow: hl ? `0 0 0 3px ${SEM.primaryRing}` : 'none',
        transition: 'border-color .2s, box-shadow .2s',
      }}
    >
      <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 10 }}>{title}</div>
      {children}
    </div>
  );
}

/**
 * 第 2 步 · 编排配置（卡片式配置流，由画布工作台重构而来）：
 * 中栏自上而下四张卡片 —— ① 基本信息（名称+一句话描述）② 章节与批次编排（行内直接编辑）
 * ③ 高级配置（数据源与检索→多源仲裁→可信网站→溯源→质检→可解释性）④ 模型配置；
 * 右栏 340px sticky 实时预览（与发布确认页同源组件）。
 * focus 指定时（发布页跳回）：滚动到对应卡片并短暂高亮描边。
 */
export default function StepOrchestrate({ state, resources, patch, focus, depHints }: Props) {
  const [hl, setHl] = useState<string | null>(null);
  // 接口格式能力目录（批2：高级卡滑杆范围/思考区显隐数据源；加载失败静默→通用范围）
  const [formats, setFormats] = useState<ApiFormat[]>([]);
  useEffect(() => { fetchModelFormats().then((f) => setFormats(f || [])).catch(() => setFormats([])); }, []);

  // 智能体级参数覆盖（批2）：WizardState model* 字段 ⇄ ModelParamsFields 受控值
  const agentParams: ModelParamsValue = {
    temperature: state.modelTemperature,
    topP: state.modelTopP,
    maxTokens: state.modelMaxTokens,
    thinkingMode: state.modelThinkingMode,
    thinkingEffort: state.modelThinkingEffort,
    thinkingBudget: state.modelThinkingBudget,
  };

  const ops = useBatchOps(state.batches, (batches) => patch({ batches }));

  // 发布页「修改」锚点 → 滚动到对应卡片 + 1.2s 高亮描边（组件因步骤切换重新挂载，同值也会重触发）
  useEffect(() => {
    if (!focus) return;
    setHl(FOCUS_HL_ID[focus]);
    const scrollTimer = window.setTimeout(() => {
      document.getElementById(FOCUS_SCROLL_ID[focus])?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }, 60);
    const clearTimer = window.setTimeout(() => setHl(null), 1400);
    return () => { window.clearTimeout(scrollTimer); window.clearTimeout(clearTimer); };
  }, [focus]); // eslint-disable-line react-hooks/exhaustive-deps

  return (
    <div>
      {depHints && depHints.length > 0 && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          message="发布检查发现以下章节依赖顺序问题，请按提示调整章节批次顺序"
          description={
            <ul style={{ margin: '4px 0 0', paddingLeft: 18 }}>
              {depHints.map((h, i) => <li key={i}>{h}</li>)}
            </ul>
          }
        />
      )}
      <div style={{ display: 'flex', gap: 16, alignItems: 'flex-start' }}>
        {/* 中栏：四张卡片自上而下 */}
        <div style={{ flex: 1, minWidth: 0, maxWidth: 760 }}>
          {/* ① 基本信息 */}
        <ConfigCard id="ob-card-basic" title="基本信息" hl={hl === 'ob-card-basic'}>
          <div style={{ marginBottom: 10 }}>
            <div style={{ fontSize: 12.5, color: SEM.textSecondary, marginBottom: 4 }}>
              <span style={{ color: SEM.error, marginRight: 4 }}>*</span>名称
            </div>
            <Input
              value={state.name}
              maxLength={40}
              showCount
              placeholder="例：投价报告智能体"
              onChange={(e) => patch({ name: e.target.value })}
              style={{ maxWidth: 420 }}
            />
          </div>
          <div>
            <div style={{ fontSize: 12.5, color: SEM.textSecondary, marginBottom: 4 }}>一句话描述</div>
            <Input.TextArea
              value={state.desc}
              maxLength={200}
              showCount
              rows={2}
              placeholder="用一句话说明这个智能体生成的报告用途与使用对象"
              onChange={(e) => patch({ desc: e.target.value })}
            />
          </div>
        </ConfigCard>

        {/* ② 章节与批次编排（卡片头仅标题；技能候选排除已绑质检技能，防误绑出假章节节点）
            —— **自由写作例外**：它没有固定章节（章 + 小节在会话里由对话确定后冻结），
            这套编排对它不适用，整块换成说明。质检技能绑定走「高级配置 → 质检」单入口
            （通用质检 skill 上线后该处已可见可勾，此处不再放重复入口）。 */}
        {state.freeWriting ? (
          <ConfigCard id="ob-card-batch" title="章节编排" hl={false}>
            <div style={{ fontSize: 12.5, color: SEM.textSecondary, lineHeight: 1.9 }}>
              自由写作智能体没有固定章节 —— 报告骨架（章 + 小节）在会话中由用户与 AI 对话确定，
              确认后冻结，写作时逐章展开。此处无需编排章节。质检技能绑定在下方「高级配置 → 质检」。
            </div>
          </ConfigCard>
        ) : (
          <ConfigCard id="ob-card-batch" title="章节与批次编排" hl={hl === 'ob-card-batch'}>
            <ChapterBatchCard
              batches={state.batches}
              skills={state.qualitySkill ? resources.skills.filter((s) => s.name !== state.qualitySkill) : resources.skills}
              ops={ops}
            />
          </ConfigCard>
        )}

        {/* ③ 高级配置（数据源与检索并入，节内锚点 ob-data 在 CapabilityCard 内） */}
        <ConfigCard id="ob-card-advanced" title="高级配置" hl={hl === 'ob-card-advanced'}>
          <CapabilityCard
            cap={state.cap}
            kbs={resources.kbs}
            kbNames={state.kbNames}
            mcpNames={state.mcpNames}
            mcps={resources.mcps}
            skills={resources.skills}
            qualitySkill={state.qualitySkill}
            onQualitySkillChange={(name) => patch({ qualitySkill: name })}
            dbStatus={resources.dbStatus}
            trustedOptions={state.trustedSiteOptions}
            onTrustedOptionsChange={(sites) => patch({ trustedSiteOptions: sites })}
            onChange={(cap) => patch({ cap })}
            onToggleKb={(name) => patch({
              kbNames: state.kbNames.includes(name)
                ? state.kbNames.filter((n) => n !== name)
                : [...state.kbNames, name],
            })}
            onClearKbs={() => patch({ kbNames: [] })}
            onToggleMcp={(name) => patch({
              mcpNames: state.mcpNames.includes(name)
                ? state.mcpNames.filter((n) => n !== name)
                : [...state.mcpNames, name],
            })}
          />
        </ConfigCard>

        {/* ④ 模型配置 */}
        <ConfigCard id="ob-card-model" title="模型配置" hl={hl === 'ob-card-model'}>
          <AdvancedCard
            models={resources.models}
            modelId={state.modelId}
            onModelChange={(id) => patch({ modelId: id })}
            formats={formats}
            params={agentParams}
            onParamsChange={(v) => patch({
              modelTemperature: v.temperature,
              modelTopP: v.topP,
              modelMaxTokens: v.maxTokens,
              modelThinkingMode: v.thinkingMode,
              modelThinkingEffort: v.thinkingEffort,
              modelThinkingBudget: v.thinkingBudget,
            })}
            timeout={state.modelTimeout}
            onTimeoutChange={(v) => patch({ modelTimeout: v })}
          />
        </ConfigCard>
      </div>

      {/* 右栏：实时预览（sticky，随编辑即时刷新） */}
      <div style={{ width: 340, flexShrink: 0, position: 'sticky', top: 16, maxHeight: 'calc(100vh - 32px)', overflowY: 'auto' }}>
        <PreviewPanel state={state} resources={resources} />
      </div>
      </div>
    </div>
  );
}
