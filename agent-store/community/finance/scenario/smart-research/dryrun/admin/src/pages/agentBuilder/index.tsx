import { useCallback, useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { Button, Spin, Steps, Tooltip, message } from 'antd';
import {
  ApiOutlined, AppstoreOutlined, CloudUploadOutlined, DatabaseOutlined,
  ExperimentOutlined, FileTextOutlined, HistoryOutlined, InfoCircleOutlined, ReloadOutlined, ThunderboltOutlined,
} from '@ant-design/icons';
import PageContainer from '../../components/PageContainer';
import { buildAgent, getAgent, publishAgent, reviewAgent, updateAgent } from '../../services/agentBuilderApi';
import { getTemplate } from '../../services/agentTemplateApi';
import type { AgentDefDetail, ReviewResult } from '../../services/agentBuilderApi';
import type { WizardState } from './types';
import { TPL_META, blankState, tplState } from './templates';
import { buildSopText, fromDefinition, toDefinition, validateState } from './definition';
import { useWizardResources } from './useResources';
import StepStart from './StepStart';
import StepOrchestrate from './StepOrchestrate';
import type { OrchestrateFocus } from './StepOrchestrate';
import StepPublish from './StepPublish';
import type { PreparedStatus } from './StepPublish';
import StepSuccess from './StepSuccess';
import HistoryDrawer from './HistoryDrawer';
import { SEM } from '../../design-tokens';

/**
 * 报告智能体「三步手动编排向导」（编排工作台布局）：
 * 选择起点 → 编排配置（画布工作台）→ 发布确认 → 成功页。
 * 页面骨架三段式：A 步骤条带（当前步引导文案）→ B 主工作区 → C 底部固定操作栏（校验摘要 + 导航按钮）。
 *
 * 发布链路（不改后端）：publish 前必须有 AgentDefinitionEntity 行（唯一入口 POST /build，内部跑 LLM），
 * 故进入第 2 步时后台预热一次 build 拿 entityId（Promise 缓存，PREWARM_ENABLED 可关），
 * 发布时 publishAgent(entityId, name, definitionJson) 原子落库+注册。历史「继续编排」复用已有行 id 绕过 build。
 */

/** 步骤标题：圆圈数字徽章 + 文字（currentColor 继承 Steps 标题着色：进行中/已完成=深色、未到达=灰） */
function StepTitle({ n, text }: { n: number; text: string }) {
  return (
    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
      <span style={{
        width: 18, height: 18, borderRadius: '50%', border: '1px solid currentColor',
        display: 'inline-flex', alignItems: 'center', justifyContent: 'center',
        fontSize: 11, fontWeight: 600, flexShrink: 0,
      }}>{n}</span>
      <span>{text}</span>
    </span>
  );
}

const STEPS = [
  { title: <StepTitle n={1} text="选择起点" />, icon: <FileTextOutlined /> },
  { title: <StepTitle n={2} text="编排配置" />, icon: <AppstoreOutlined /> },
  { title: <StepTitle n={3} text="发布确认" />, icon: <CloudUploadOutlined /> },
];

/** 当前步一句话引导（步骤条带右侧） */
const STEP_HINTS: Record<number, string> = {
  1: '自上而下完成名称、章节技能与资源配置，右侧实时预览',
  2: '核对配置，确认发布',
  3: '已发布并注册路由',
};

/** 资源准备横幅单项（胶囊式）：图标 + 名称 + 数量徽章（绿=就绪/橙=缺失） + 「去管理」跳转 */
function ResItem({ icon, label, count, onManage }: { icon: ReactNode; label: string; count: number; onManage: () => void }) {
  const ready = count > 0;
  return (
    <span style={{
      display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12.5,
      border: `1px solid ${SEM.border}`, borderRadius: 980, padding: '3px 10px',
      background: SEM.bgSubtle, color: SEM.textSecondary,
    }}>
      <span style={{ display: 'inline-flex', color: 'var(--sem-text-tertiary)' }}>{icon}</span>
      <span>{label}</span>
      <span style={{
        minWidth: 18, height: 18, borderRadius: 980, fontSize: 11, paddingInline: 5,
        display: 'inline-flex', alignItems: 'center', justifyContent: 'center',
        background: ready ? SEM.success : 'rgba(250,140,22,.15)',
        color: ready ? '#fff' : SEM.warning, fontWeight: 600,
      }}>{count}</span>
      <a onClick={onManage} style={{ fontSize: 12 }}>去管理</a>
    </span>
  );
}

const PREWARM_ENABLED = true;

/** 预热 build 结果：entityId = AgentDefinitionEntity 行 id；agentId = def.agentId（与注册一致） */
interface Prepared {
  status: PreparedStatus;
  entityId?: string;
  agentId?: string;
  error?: string;
}

export default function AgentBuilderWizard() {
  const nav = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const [step, setStep] = useState(0);
  const [maxReached, setMaxReached] = useState(0);
  const [state, setState] = useState<WizardState>(blankState());
  const [startChoice, setStartChoice] = useState<string | 'blank' | null>(null);
  /** 用户在第 1 步交互过后不再用 state 回显（防止 Tab 切换取消选中后被 state.templateKey 回显复活） */
  const [echoConsumed, setEchoConsumed] = useState(false);
  const [focusKey, setFocusKey] = useState<OrchestrateFocus | null>(null);
  const [publishing, setPublishing] = useState(false);
  const [saving, setSaving] = useState(false);
  const [published, setPublished] = useState<{ name: string; agentId?: string } | null>(null);
  const [historyOpen, setHistoryOpen] = useState(false);

  const resources = useWizardResources();
  const resourcesRef = useRef(resources);
  resourcesRef.current = resources;  // 闭包（launchBuild/runReview）始终取最新资源

  // 单一事实源 WizardState 的 ref 镜像：供异步回调（预热 build）取最新值
  const stateRef = useRef(state);
  stateRef.current = state;

  // 预热 build 的 Promise 缓存 + 渲染镜像
  const preparedRef = useRef<{ view: Prepared; promise: Promise<{ entityId: string; agentId: string }> | null }>({
    view: { status: 'idle' },
    promise: null,
  });
  const [preparedView, setPreparedView] = useState<Prepared>({ status: 'idle' });

  const goStep = (s: number) => {
    setStep(s);
    setMaxReached((m) => Math.max(m, s));
  };

  /** 现场发起 build（120s 超时）；成功落 ready，失败落 error 且清 promise 允许重试 */
  const launchBuild = useCallback((): Promise<{ entityId: string; agentId: string }> => {
    const s = stateRef.current;
    setPreparedView({ status: 'building' });
    const p = (async () => {
      const detail = await buildAgent({
        sopDescription: buildSopText(s),
        // 手动编排确定性路径：定义由 toDefinition 构造（与发布同一份），后端零 LLM 秒级返回，
        // 仅 agentId 由后端生成——LLM 只在发布前做语义复核（见 runReview）
        definitionJson: JSON.stringify(toDefinition(s, '', resourcesRef.current.mcps, resourcesRef.current.models)),
        agentName: s.name || '未命名报告',
        reportType: 'report',
      });
      let agentId = detail.agentId || '';
      if (!agentId && detail.definitionJson) {
        try { agentId = JSON.parse(detail.definitionJson)?.agentId || ''; } catch { /* 保持空 */ }
      }
      return { entityId: detail.id, agentId };
    })();
    preparedRef.current.promise = p;
    p.then(
      ({ entityId, agentId }) => {
        preparedRef.current.view = { status: 'ready', entityId, agentId };
        setPreparedView({ status: 'ready', entityId, agentId });
      },
      (err: any) => {
        preparedRef.current.promise = null; // 允许重试
        const error = err?.message || String(err);
        preparedRef.current.view = { status: 'error', error };
        setPreparedView({ status: 'error', error });
      },
    );
    return p;
  }, []);

  /** 进入第 2 步时静默预热（每次挂载仅一次；失败不阻塞编辑） */
  const startPrewarm = useCallback(() => {
    if (!PREWARM_ENABLED) return;
    if (preparedRef.current.promise || preparedRef.current.view.status === 'ready') return;
    launchBuild();
  }, [launchBuild]);

  /** 发布/存草稿前确保有 entityId：ready 直接返回 → 等待进行中的预热 → 现场再 build */
  const ensurePrepared = useCallback((): Promise<{ entityId: string; agentId: string }> => {
    const cur = preparedRef.current;
    if (cur.view.status === 'ready' && cur.view.entityId && cur.view.agentId) {
      return Promise.resolve({ entityId: cur.view.entityId, agentId: cur.view.agentId });
    }
    if (cur.promise) return cur.promise;
    return launchBuild();
  }, [launchBuild]);

  useEffect(() => {
    if (step === 1) startPrewarm();
  }, [step, startPrewarm]);

  // ---- 发布前检查（进入发布确认页自动跑一次）----
  const [review, setReview] = useState<{
    status: 'idle' | 'checking' | 'done' | 'error';
    result?: ReviewResult;
    error?: string;
  }>({ status: 'idle' });

  const runReview = useCallback(async () => {
    setReview({ status: 'checking' });
    try {
      const s = stateRef.current;
      const agentId = (preparedRef.current.view.status === 'ready' ? preparedRef.current.view.agentId : '') || '';
      const def = toDefinition(s, agentId, resourcesRef.current.mcps, resourcesRef.current.models);
      const result = await reviewAgent({
        agentName: s.name || '未命名报告',
        definitionJson: JSON.stringify(def, null, 2),
      });
      setReview({ status: 'done', result });
    } catch (err: any) {
      setReview({ status: 'error', error: err?.message || String(err) });
    }
  }, []);

  useEffect(() => {
    if (step === 2 && preparedView.status === 'ready') runReview();
  }, [step, preparedView.status, runReview]);

  // ---- 各步动作 ----

  const patch = (p: Partial<WizardState>) => setState((prev) => ({ ...prev, ...p }));

  const applyStart = (key: string | 'blank') => {
    if (key === 'blank') {
      setState(blankState());
      goStep(1);
      return;
    }
    if (key.startsWith('user:')) {
      void applyUserTemplate(key.slice('user:'.length));
      return;
    }
    const tpl = TPL_META.find((t) => t.key === key);
    setState(tpl ? tplState(tpl, resources) : blankState());
    goStep(1);
  };

  /** 选用「自定义模板」：fromDefinition 反向灌入 + 清空预热缓存（重新 build 生成新 agentId）+ 清理缺失技能 */
  const applyUserTemplate = async (templateId: string) => {
    try {
      const tpl = await getTemplate(templateId);
      if (!tpl?.definitionJson) {
        message.error('模板无定义数据，无法使用');
        return;
      }
      const res = fromDefinition(tpl.definitionJson, { mcps: resources.mcps, models: resources.models, skills: resources.skills });
      if (!res) {
        message.error('模板定义解析失败，无法使用');
        return;
      }
      // 清理当前环境不存在的技能（导入跨环境场景），避免发布时才被 checkSkills 拦截；
      // 质检技能与公共技能透传项同口径清理（无 UI 可改，残留在重发布时会写入无效 commonSkills）
      const validSkills = new Set(resources.skills.map((s) => s.name));
      res.state.batches = res.state.batches.map((b) => ({
        ...b,
        chapters: b.chapters.map((c) =>
          c.skill && !validSkills.has(c.skill) ? { ...c, skill: undefined } : c,
        ),
      }));
      if (res.state.qualitySkill && !validSkills.has(res.state.qualitySkill)) {
        res.state.qualitySkill = undefined;
      }
      if (res.state.commonSkillsPassthrough) {
        res.state.commonSkillsPassthrough = res.state.commonSkillsPassthrough.filter((n) => validSkills.has(n));
      }
      res.state.startMode = 'tpl';
      res.state.templateKey = 'user:' + templateId;
      setState(res.state);
      // 清空预热缓存：进入第 2 步时重新预热 build 生成新 agentId（不复用模板源 agentId）
      preparedRef.current = { view: { status: 'idle' }, promise: null };
      setPreparedView({ status: 'idle' });
      goStep(1);
    } catch (err: any) {
      message.error(err?.response?.data?.error || err?.message || '载入模板失败');
    }
  };

  /** 第 1 步「下一步」：未选择时不可点；选择后应用起点并进入编排工作台（含返回上一步的回显选择） */
  const handleStartNext = () => {
    const choice = startChoice ?? startEcho;
    if (!choice) return;
    applyStart(choice);
  };

  const editAt = (focus: OrchestrateFocus) => {
    setFocusKey(focus);
    goStep(1);
  };

  const handleRetryPrepare = () => {
    launchBuild().catch((err: any) => message.error(err?.message || '发布准备失败'));
  };

  const handlePublish = async () => {
    if (!validateState(state).ok) {
      message.warning('编排不完整，无法发布');
      return;
    }
    setPublishing(true);
    try {
      const { entityId, agentId } = await ensurePrepared();
      const def = toDefinition(state, agentId, resources.mcps, resources.models);
      await publishAgent(entityId, state.name || '未命名报告', JSON.stringify(def, null, 2));
      setPublished({ name: state.name || '未命名报告', agentId });
      goStep(3);
    } catch (err: any) {
      message.error(err?.message || '发布失败');
    } finally {
      setPublishing(false);
    }
  };

  const handleSaveDraft = async () => {
    setSaving(true);
    try {
      const { entityId, agentId } = await ensurePrepared();
      const def = toDefinition(state, agentId, resources.mcps, resources.models);
      await updateAgent(entityId, JSON.stringify(def, null, 2));
      message.success('草稿已保存，可在「历史编排」中继续编辑');
    } catch (err: any) {
      message.error(err?.message || '保存失败');
    } finally {
      setSaving(false);
    }
  };

  /** 创建新的：清空向导与预热缓存 */
  const handleNew = () => {
    setState(blankState());
    preparedRef.current = { view: { status: 'idle' }, promise: null };
    setPreparedView({ status: 'idle' });
    setPublished(null);
    setFocusKey(null);
    setStartChoice(null);
    setEchoConsumed(false);
    setStep(0);
    setMaxReached(0);
  };

  /** 历史「继续编排」：反向灌入 + 复用已有 entity 行（绕过预热 build） */
  const handleResume = (detail: AgentDefDetail) => {
    const res = fromDefinition(detail.definitionJson || '', { mcps: resources.mcps, models: resources.models, skills: resources.skills });
    if (!res) {
      message.error('定义 JSON 解析失败，无法继续编排');
      return;
    }
    let agentId = res.agentId || detail.agentId || '';
    if (!agentId && detail.definitionJson) {
      try { agentId = JSON.parse(detail.definitionJson)?.agentId || ''; } catch { /* 保持空 */ }
    }
    setState(res.state);
    preparedRef.current = {
      view: { status: 'ready', entityId: detail.id, agentId },
      promise: null,
    };
    setPreparedView({ status: 'ready', entityId: detail.id, agentId });
    setPublished(null);
    setHistoryOpen(false);
    setStartChoice(null);
    setEchoConsumed(false);
    goStep(1);
    message.success('已载入历史编排，可继续编辑');
  };

  // 「智能体列表-编辑」深链（/agents?edit=<definitionId>）：等资源加载完再回灌
  // （fromDefinition 依赖 mcps/models 做名称映射），随后清参避免刷新重复回灌。
  useEffect(() => {
    if (resources.loading) return;
    const editId = searchParams.get('edit');
    if (!editId) return;
    setSearchParams({}, { replace: true });
    getAgent(editId)
      .then(handleResume)
      .catch((err: any) => message.error(err?.message || '载入智能体定义失败'));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [resources.loading]);

  // ---- 渲染 ----

  // 发布检查的依赖类提示 → 带回编排页顶部作参考（dep_order 硬性 blocker + skill_dep_order 软建议，都带回）
  const depHints: string[] = review.status === 'done' && review.result
    ? [
        ...review.result.blockers.filter((b) => b.code === 'dep_order').map((b) => b.message),
        ...review.result.suggestions.filter((s) => s.code === 'skill_dep_order').map((s) => s.message),
      ]
    : [];

  const v = validateState(state);

  /** 返回第 1 步时回显当前起点选择（历史编排跳入等场景为 null；用户交互过后不再从 state 回显） */
  const startEcho: string | 'blank' | null =
    startChoice ?? (step === 0 && !echoConsumed
      ? (state.startMode === 'tpl' && state.templateKey ? state.templateKey : state.startMode === 'blank' ? 'blank' : null)
      : null);

  /** StepStart 受控变更：记录选择并消费掉 state 回显资格 */
  const handleStartChange = (v: string | 'blank' | null) => {
    setStartChoice(v);
    setEchoConsumed(true);
  };

  /** 底部操作栏左侧状态摘要（预热状态只在第 3 步横幅，操作栏只显示编排校验） */
  const statusSummary = () => {
    if (step === 1) {
      return v.ok
        ? <span style={{ color: SEM.successDeep }}>✓ 编排完整，可进入发布确认</span>
        : <span style={{ color: SEM.warning }}>⚠ 还缺：{v.missing.join('、')}</span>;
    }
    if (step === 2) {
      const emptyBatches = state.batches.filter((b) => b.chapters.length === 0).length;
      return v.ok && emptyBatches > 0
        ? <span style={{ color: SEM.warningDeep }}>{emptyBatches} 个空批次将在发布时自动跳过</span>
        : <span style={{ color: SEM.successDeep }}>✓ 编排完整，可发布</span>;
    }
    if (step === 3) {
      return <span style={{ color: SEM.successDeep }}>✓ 已发布并注册路由</span>;
    }
    return null;
  };

  return (
    <PageContainer
      title="智能体创建"
      desc="三步完成报告智能体创建：① 选择起点 → ② 编排配置 → ③ 发布确认"
      extra={<Button icon={<HistoryOutlined />} onClick={() => setHistoryOpen(true)}>历史编排</Button>}
    >
      {/* A. 步骤条带 */}
      <div style={{
        display: 'flex', alignItems: 'center', gap: 16, padding: '14px 20px',
        background: SEM.bandBg, borderRadius: 12, marginBottom: 16,
      }}>
        <Steps
          current={step}
          size="small"
          items={STEPS}
          onChange={(s) => { if (s <= maxReached) goStep(s); }}
          style={{ flex: 1, minWidth: 0 }}
        />
        {STEP_HINTS[step] && (
          <span style={{ fontSize: 12.5, color: SEM.textSecondary, flexShrink: 0 }}>{STEP_HINTS[step]}</span>
        )}
      </div>

      {/* B. 主工作区 */}
      <div style={{ minHeight: 360, paddingBottom: 4 }}>
        {step === 0 && (
          <>
            <div style={{
              background: '#fff', border: `1px solid ${SEM.border}`, borderRadius: 10,
              padding: '10px 16px', marginBottom: 14,
            }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap', paddingBottom: 10 }}>
                <span style={{ fontSize: 13, fontWeight: 600, display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                  <span style={{ width: 3, height: 14, borderRadius: 2, background: 'var(--sem-success-deep)', display: 'inline-block' }} />
                  资源准备
                </span>
                <ResItem icon={<ThunderboltOutlined />} label="写作技能" count={resources.skills.length} onManage={() => nav('/agent-builder?tab=skills')} />
                <ResItem icon={<DatabaseOutlined />} label="知识库" count={resources.kbs.length} onManage={() => nav('/agent-builder?tab=knowledge')} />
                <ResItem icon={<ApiOutlined />} label="MCP 服务" count={resources.mcps.length} onManage={() => nav('/agent-builder?tab=mcp')} />
                <ResItem icon={<ExperimentOutlined />} label="模型" count={resources.models.length} onManage={() => nav('/agent-builder?tab=models')} />
                <span style={{ flex: 1 }} />
                {resources.loading
                  ? <Spin size="small" />
                  : <Button size="small" type="text" icon={<ReloadOutlined />} onClick={resources.refresh}>刷新</Button>}
              </div>
              <div style={{
                fontSize: 12, color: SEM.textSecondary, display: 'flex', alignItems: 'center', gap: 6,
                borderTop: `1px solid ${SEM.divider}`, paddingTop: 8, marginTop: 2,
              }}>
                <InfoCircleOutlined />
                注意：请提前准备好智能体创建所依赖的资源
              </div>
            </div>
            <StepStart value={startEcho} onChange={handleStartChange} />
          </>
        )}

        {step === 1 && (
          <StepOrchestrate state={state} resources={resources} patch={patch} focus={focusKey} depHints={depHints} />
        )}

        {step === 2 && (
          <StepPublish
            state={state}
            resources={resources}
            prepared={preparedView}
            review={review}
            onRecheck={runReview}
            onEdit={editAt}
            onRetryPrepare={handleRetryPrepare}
          />
        )}

        {step === 3 && (
          <StepSuccess
            name={published?.name || state.name || '未命名智能体'}
            agentId={published?.agentId}
          />
        )}
      </div>

      {/* C. 底部固定操作栏（sticky）：左状态摘要 + 右导航按钮 */}
      <div style={{
        position: 'sticky', bottom: 0, zIndex: 10, display: 'flex', alignItems: 'center', gap: 12,
        background: '#fff', borderTop: `1px solid ${SEM.border}`, borderRadius: '0 0 8px 8px',
        margin: '12px -24px -24px', padding: '12px 24px', boxShadow: '0 -2px 8px rgba(0,0,0,.04)',
        fontSize: 12.5,
      }}>
        {statusSummary()}
        <span style={{ flex: 1 }} />

        {step === 0 && (
          <>
            <Button type="primary" disabled={!startEcho} onClick={handleStartNext}>下一步</Button>
          </>
        )}

        {step === 1 && (
          <>
            <Button onClick={() => goStep(0)}>上一步</Button>
            <Tooltip title={v.ok ? '' : `还缺：${v.missing.join('、')}`}>
              <Button type="primary" disabled={!v.ok} onClick={() => goStep(2)}>
                下一步：发布确认
              </Button>
            </Tooltip>
          </>
        )}

        {step === 2 && (
          <>
            <Button onClick={() => goStep(1)}>上一步</Button>
            <Button onClick={handleSaveDraft} loading={saving} disabled={publishing}>保存草稿</Button>
            <Tooltip title={
              review.status === 'checking' ? '发布前检查进行中，请稍候…'
                : (review.status === 'done' && review.result && review.result.blockers.length > 0)
                  ? '存在必须处理的问题（见检查结果），处理后才能发布' : ''}>
              <Button
                type="primary"
                disabled={!v.ok || preparedView.status === 'building' || preparedView.status === 'error'
                  || review.status === 'checking'
                  || (review.status === 'done' && !!review.result && review.result.blockers.length > 0)}
                loading={publishing}
                onClick={handlePublish}
              >
                确认发布
              </Button>
            </Tooltip>
          </>
        )}

        {step === 3 && (
          <>
            <Button onClick={() => goStep(1)}>返回修改</Button>
            <Button onClick={handleNew}>创建新的智能体</Button>
            {/* 带参跳转：用户面识别 startAgent 后新开三栏写作会话直绑该智能体（同 AgentManage「对话」跳法）；
                裸跳 /user/ 会被 persist 恢复成最近会话（!295 已修过的同源问题），agentId 空时退化为裸跳兜底 */}
            <Button type="primary" onClick={() => window.open(`/user/?startAgent=${encodeURIComponent(published?.agentId || '')}&startAgentName=${encodeURIComponent(published?.name || '')}`, '_blank')}>去对话页试用</Button>
          </>
        )}
      </div>

      <HistoryDrawer open={historyOpen} onClose={() => setHistoryOpen(false)} onResume={handleResume} />
    </PageContainer>
  );
}
