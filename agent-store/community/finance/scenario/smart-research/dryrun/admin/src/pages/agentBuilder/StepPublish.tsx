import type { ReactNode } from 'react';
import { Alert, Button, Spin } from 'antd';
import { CheckCircleFilled, EditOutlined } from '@ant-design/icons';
import type { WizardState, WizardResources } from './types';
import type { OrchestrateFocus } from './StepOrchestrate';
import { validateState } from './definition';
import { capSummaryLines, channelLabel, resourcesForChannel } from './capabilities';
import FlowDiagram from './FlowDiagram';
import ChapterStructure from './ChapterStructure';
import { SEM } from '../../design-tokens';

/**
 * 第 3 步 · 发布确认（校阅式汇总布局）：
 * 左侧核对清单（基本信息/章节结构/数据源/高级/模型，各区「修改」跳回第 2 步并选中对应画布节点）
 * + 右侧 360px 只读流程总览（与第 2 步画布镜像呼应）。
 * 顶部发布准备状态条（预热 build：准备中/就绪/失败重试）；保存草稿/确认发布在向导底部操作栏。
 */

export type PreparedStatus = 'idle' | 'building' | 'ready' | 'error';

interface ReviewIssue { code: string; message: string; }

interface Props {
  state: WizardState;
  resources: WizardResources;
  prepared: { status: PreparedStatus; error?: string };
  /** 发布前检查结果（index.tsx 自动触发 + 手动重查） */
  review: { status: 'idle' | 'checking' | 'done' | 'error'; result?: { ok: boolean; blockers: ReviewIssue[]; suggestions: ReviewIssue[] }; error?: string };
  onRecheck: () => void;
  onEdit: (focus: OrchestrateFocus) => void;
  onRetryPrepare: () => void;
}

function Section({ title, onEdit, children }: { title: string; onEdit: () => void; children: ReactNode }) {
  return (
    <div style={{ background: '#fff', border: `1px solid ${SEM.border}`, borderRadius: 10, padding: '12px 16px', marginBottom: 12 }}>
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 8 }}>
        <span style={{ fontWeight: 600, fontSize: 13.5 }}>{title}</span>
        <span style={{ flex: 1 }} />
        <Button size="small" type="text" icon={<EditOutlined />} onClick={onEdit}>修改</Button>
      </div>
      {children}
    </div>
  );
}

export default function StepPublish({ state, resources, prepared, review, onRecheck, onEdit, onRetryPrepare }: Props) {
  const v = validateState(state);
  const emptyBatches = state.batches.filter((b) => b.chapters.length === 0);
  const modelName = resources.models.find((m) => m.id === state.modelId)?.name;

  return (
    <div style={{ padding: '4px 0 8px' }}>
      {/* 发布准备状态条（预热 build）——就绪后不展示（去掉「发布环境就绪」提示） */}
      {prepared.status !== 'ready' && (
        <div style={{
          display: 'flex', alignItems: 'center', gap: 10, borderRadius: 10, padding: '10px 14px',
          marginBottom: 14, border: `1px solid ${SEM.border}`, background: '#fff', fontSize: 13,
        }}>
          {prepared.status === 'building' && (
            <>
              <Spin size="small" />
              <span>正在创建编排草稿（通常几秒内完成），完成前发布按钮暂不可用…</span>
            </>
          )}
          {prepared.status === 'error' && (
            <>
              <Alert
                type="error" showIcon banner style={{ flex: 1, padding: 0 }}
                message={`发布准备失败：${prepared.error || '未知错误'}`}
              />
              <Button size="small" onClick={onRetryPrepare}>重试</Button>
            </>
          )}
          {prepared.status === 'idle' && (
            <>
              <span style={{ color: SEM.textTertiary }}>尚未启动发布准备</span>
              <span style={{ flex: 1 }} />
              <Button size="small" type="primary" onClick={onRetryPrepare}>开始准备</Button>
            </>
          )}
        </div>
      )}

      {/* 发布前检查：基础校验（代码，硬性）+ 模型语义复核（建议性，不阻断） */}
      <div style={{
        borderRadius: 10, padding: '10px 14px',
        marginBottom: 14, border: `1px solid ${SEM.border}`, background: '#fff', fontSize: 13,
      }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
          {review.status === 'checking' && (
            <><Spin size="small" />
              <span>正在检查编排配置（名称重复、章节依赖顺序、技能绑定），并请模型做业务合理性复核…</span></>
          )}
          {review.status === 'error' && (
            <>
              <Alert type="warning" showIcon banner style={{ flex: 1, padding: 0 }}
                message={`检查未完成：${review.error || '未知错误'}——可直接发布，但建议稍后重查`} />
              <Button size="small" onClick={onRecheck}>重新检查</Button>
            </>
          )}
          {review.status === 'done' && review.result && review.result.ok && (
            <>
              <CheckCircleFilled style={{ color: SEM.success }} />
              <span>基础校验通过：名称无重复、章节依赖顺序正确、技能绑定有效</span>
              <span style={{ flex: 1 }} />
              <Button size="small" onClick={onRecheck}>重新检查</Button>
            </>
          )}
          {review.status === 'done' && review.result && !review.result.ok && (
            <>
              <Alert type="error" showIcon banner style={{ flex: 1, padding: 0 }}
                message={`发现 ${review.result.blockers.length} 个必须处理的问题，处理后才能发布`} />
              <Button size="small" onClick={onRecheck}>重新检查</Button>
            </>
          )}
        </div>
        {review.status === 'done' && review.result && review.result.blockers.length > 0 && (
          <ul style={{ margin: '8px 0 0', paddingLeft: 20, color: SEM.error }}>
            {review.result.blockers.map((b, i) => <li key={i}>{b.message}</li>)}
          </ul>
        )}
        {review.status === 'done' && review.result && review.result.suggestions.length > 0 && (
          <Alert type="info" showIcon style={{ marginTop: 8 }}
            message={`模型复核有 ${review.result.suggestions.length} 条建议（不影响发布，仅供参考）`}
            description={
              <ul style={{ margin: '4px 0 0', paddingLeft: 18 }}>
                {review.result.suggestions.map((s, i) => <li key={i}>{s.message}</li>)}
              </ul>
            } />
        )}
        {review.status === 'done' && review.result && review.result.ok
          && review.result.suggestions.length === 0 && (
          <div style={{ marginTop: 6, color: SEM.textTertiary, fontSize: 12 }}>
            模型复核也未发现风险，可以放心发布。
          </div>
        )}
      </div>

      <div style={{ display: 'flex', gap: 16, alignItems: 'flex-start' }}>
        {/* 左：核对清单 */}
        <div style={{ flex: 1, minWidth: 0, maxWidth: 720 }}>
          {/* 基本信息 */}
          <Section title="基本信息" onEdit={() => onEdit('basic')}>
            <div style={{ fontSize: 13.5 }}>
              <b>{state.name || '未命名智能体'}</b>
              {state.desc && <span style={{ color: SEM.textSecondary, marginLeft: 10 }}>{state.desc}</span>}
            </div>
          </Section>

          {/* 章节结构（写作顺序总览由右侧画布承担，不再上下堆叠） */}
          <Section title="章节结构" onEdit={() => onEdit('batch')}>
            <ChapterStructure state={state} skills={resources.skills} />
          </Section>

          {/* 数据源 */}
          <Section title="数据源" onEdit={() => onEdit('data')}>
            <div style={{ fontSize: 12.5, lineHeight: 2 }}>
              {state.cap.retrieval.length === 0 ? (
                <div>
                  <span style={{ color: SEM.textTertiary }}>检索渠道：未启用</span>
                </div>
              ) : state.cap.retrieval.map((c) => {
                const res = resourcesForChannel(c, resources.kbs, state.kbNames, resources.mcps, state.mcpNames);
                return (
                  <div key={c}>
                    <span style={{ color: SEM.textTertiary }}>{channelLabel(c)}：</span>
                    {res.length > 0 ? res.join('、') : <span style={{ color: SEM.textTertiary }}>未选择（可选）</span>}
                  </div>
                );
              })}
              <div style={{ fontSize: 12, color: SEM.textTertiary }}>
                运行时将合并注册中心全部健康 MCP 服务与岗位绑定的知识库，此处勾选作为该智能体的推荐组合与兜底。
              </div>
            </div>
          </Section>

          {/* 高级配置（扩展能力） */}
          <Section title="高级配置（扩展能力与 SDK 能力对齐）" onEdit={() => onEdit('advanced')}>
            <div style={{ fontSize: 12.5, lineHeight: 2 }}>
              {capSummaryLines(state.cap, state.qualitySkill
                ? resources.skills.find((s) => s.name === state.qualitySkill)?.skillNameCn || state.qualitySkill
                : undefined).map(({ label, value }) => (
                <div key={label}>
                  <span style={{ color: SEM.textTertiary }}>{label}：</span>{value}
                </div>
              ))}
            </div>
          </Section>

          {/* 写作模型 */}
          <Section title="写作模型" onEdit={() => onEdit('model')}>
            <div style={{ fontSize: 12.5, lineHeight: 2 }}>
              <div>
                <span style={{ color: SEM.textTertiary }}>整份报告统一使用：</span>{modelName || '系统默认'}
              </div>
            </div>
          </Section>

          {/* 警示 */}
          {!v.ok && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 12 }}
              message={`还缺：${v.missing.join('、')}，请补全后发布`}
            />
          )}
          {v.ok && emptyBatches.length > 0 && (
            <Alert type="warning" showIcon style={{ marginBottom: 12 }} message={`${emptyBatches.length} 个空批次将在发布时自动跳过`} />
          )}
          {prepared.status === 'error' && (
            <div style={{ fontSize: 12, color: SEM.textTertiary, lineHeight: 1.7 }}>
              发布准备失败时，可先「重试」准备，或直接「保存草稿」（草稿保存也需要准备完成）。
            </div>
          )}
        </div>

        {/* 右：只读流程总览（与第 2 步画布镜像呼应） */}
        <div style={{ width: 360, flexShrink: 0, position: 'sticky', top: 16 }}>
          <div style={{ background: '#fff', border: `1px solid ${SEM.border}`, borderRadius: 12, padding: '14px 16px' }}>
            <div style={{ fontSize: 12.5, fontWeight: 600, color: SEM.textSecondary, marginBottom: 10 }}>写作顺序总览</div>
            <FlowDiagram batches={state.batches} />
          </div>
        </div>
      </div>
    </div>
  );
}
