import { useState, useEffect, Fragment } from 'react';
import type { FileAnalysisState, PipelineStep } from '../types';
import { Loader2, ChevronRight, ChevronDown } from 'lucide-react';

interface AnalysisPanelProps {
  fileState: FileAnalysisState;
}

const PIPELINE_STEP_DEFS: Record<'parallel' | 'serial', { step_id: string; label: string }[]> = {
  parallel: [
    { step_id: 'upload',     label: '上传图片' },
    { step_id: 'small_model', label: '小模型分析' },
    { step_id: 'llm_judge',   label: '大模型分析' },
    { step_id: 'summary',     label: '结果总结' },
  ],
  serial: [
    { step_id: 'upload',     label: '上传图片' },
    { step_id: 'paddle_ocr',   label: 'PaddleOCR 裁剪' },
    { step_id: 'small_model',  label: '小模型分析' },
    { step_id: 'vlm_first',    label: '一次后置处理（大模型）' },
    { step_id: 'post_filter',  label: '二次后置处理（策略）' },
    { step_id: 'summary',      label: '结果总结' },
  ],
};

// 从 final_business_verdict 推断篡改/非篡改
function isTampered(fbv: any): boolean {
  if (!fbv) return false;
  if (typeof fbv === 'string') {
    return fbv === 'fake' || fbv === 'tampered';
  }
  const level = fbv.risk_level;
  return level === 'high' || level === 'medium';
}

function tamperLabel(fbv: any): string {
  return isTampered(fbv) ? '篡改' : '非篡改';
}

// 在 pipelineSteps 前面补一个"上传图片"步骤（前端独有，不来自后端）
// 状态由 fileState.status 推断：
//   pending    → pending
//   uploading  → running
//   analyzing  → done
//   completed  → done
//   error      → done (上传已完成，后续步骤出错)
function withUploadStep(fileState: FileAnalysisState, steps: PipelineStep[]): PipelineStep[] {
  const uploadStatus: PipelineStep['status'] =
    fileState.status === 'pending' ? 'pending' :
    fileState.status === 'uploading' ? 'running' :
    'done';
  const uploadStep: PipelineStep = {
    step_id: 'upload',
    label: '上传图片',
    status: uploadStatus,
    elapsed_ms: null,
  };
  // 避免重复（后端理论上不会发 upload step，但防御一下）
  if (steps.some(s => s.step_id === 'upload')) return steps;
  return [uploadStep, ...steps];
}

// 从 resultData 提取每一步的执行结果摘要
function getStepDetail(step_id: string, data: any, mode: 'parallel' | 'serial'): {
  summary: string;
  fields: { label: string; value: string }[];
  raw?: any;
} {
  if (!data) return { summary: '暂无数据', fields: [] };

  const results: any[] = data.results || [];
  const judgement: any = data.judgement;
  const finalVerdict: any = data.final_business_verdict;

  switch (step_id) {
    case 'upload': {
      const filename = data.original_filename || data.filename || '—';
      return {
        summary: `图片已上传：${filename}`,
        fields: [
          { label: '文件名', value: filename },
          { label: '场景', value: data.scenario || data.scenario_name || data.scenario_id || '—' },
          { label: '判定模式', value: data.judgement_mode === 'serial' ? '串行判定' : (data.judgement_mode === 'parallel' ? '并行判定' : '—') },
        ],
      };
    }
    case 'paddle_ocr': {
      const aide = results.find(r => r.detector && r.detector.includes('AIDE'));
      const crops = aide?.field_details?.length ?? 0;
      const detail = aide?.detail || '';
      const cropsMatch = detail.match(/crops=(\d+)/);
      const cropsNum = crops || (cropsMatch ? parseInt(cropsMatch[1]) : 0);
      return {
        summary: `PaddleOCR 共裁剪出 ${cropsNum} 个文字字段`,
        fields: [
          { label: '裁剪字段数', value: `${cropsNum}` },
          { label: '原始明细', value: detail || '—' },
        ],
        raw: aide ? { field_details: aide.field_details } : null,
      };
    }
    case 'small_model': {
      if (mode === 'serial') {
        const aide = results.find(r => r.detector && r.detector.includes('AIDE'));
        const fieldMean = aide?.field_mean;
        const fieldMax = aide?.field_max;
        const decision = aide?.decision || aide?.verdict || '—';
        const top = (aide?.field_details || [])
          .slice()
          .sort((a: any, b: any) => (b.prob || 0) - (a.prob || 0))
          .slice(0, 5);
        return {
          summary: `AIDE 字段级检测：均值 ${(fieldMean * 100).toFixed(1)}%、最大值 ${(fieldMax * 100).toFixed(1)}%、决策 ${decision}`,
          fields: [
            { label: '检测器', value: aide?.detector || 'AIDE' },
            { label: '字段均值', value: fieldMean != null ? fieldMean.toFixed(4) : '—' },
            { label: '字段最大值', value: fieldMax != null ? fieldMax.toFixed(4) : '—' },
            { label: '决策', value: decision },
            { label: '前5字段概率', value: top.map((t: any) => `#${t.crop_idx}=${(t.prob * 100).toFixed(1)}%`).join('  ') || '—' },
          ],
          raw: aide,
        };
      }
      const lines = results.map(r => {
        if (r.status === 'bypassed' || r.status === 'error' || r.status === 'not_ready') {
          return `${r.detector}: ${r.status === 'bypassed' ? '已旁路' : r.status === 'error' ? '报错' : '未就绪'}${r.error ? '（' + r.error + '）' : ''}`;
        }
        return `${r.detector}: 篡改概率=${(r.prob_fake * 100).toFixed(1)}%, 结论=${r.verdict === 'fake' ? '篡改' : r.verdict === 'real' ? '真实' : '不确定'}`;
      });
      return {
        summary: `${results.length} 个检测器并行执行（AI生成 + 篡改检测）`,
        fields: lines.map((line, i) => ({ label: `检测器 ${i + 1}`, value: line })),
        raw: results,
      };
    }
    case 'vlm_first':
    case 'llm_judge': {
      if (!judgement) {
        return {
          summary: data.vlm_used === false ? '未触发大模型（非灰区，跳过）' : '大模型未返回结构化结论',
          fields: [
            { label: '大模型触发', value: data.vlm_used ? '是' : '否' },
            { label: '大模型风险', value: data.vlm_risk || '—' },
          ],
        };
      }
      return {
        summary: `大模型判定：${judgement.risk_level || 'unknown'}（${tamperLabel(judgement.risk_level === 'high' ? 'fake' : 'real')}）`,
        fields: [
          { label: '风险等级', value: judgement.risk_level || '—' },
          { label: '大模型触发', value: data.vlm_used ? '是' : '否' },
          { label: '大模型风险', value: data.vlm_risk || '—' },
          { label: '判定解释', value: judgement.explanation || '—' },
        ],
        raw: judgement,
      };
    }
    case 'post_filter': {
      return {
        summary: `后置过滤：${data.post_filter === 'kept' ? '保留' : data.post_filter === 'killed' ? '剔除' : data.post_filter || '未启用'}（字段均值=${(data.field_mean * 100).toFixed(1)}%, 字段最大值=${(data.field_max * 100).toFixed(1)}%）`,
        fields: [
          { label: '后置过滤', value: data.post_filter === 'kept' ? '保留' : data.post_filter === 'killed' ? '剔除' : (data.post_filter || '未启用') },
          { label: 'AIDE决策', value: data.aide_decision || '—' },
          { label: '字段均值', value: data.field_mean != null ? data.field_mean.toFixed(4) : '—' },
          { label: '字段最大值', value: data.field_max != null ? data.field_max.toFixed(4) : '—' },
          { label: '最终决策', value: tamperLabel(data.final_business_verdict) },
        ],
      };
    }
    case 'summary': {
      const verdictLabel = tamperLabel(finalVerdict);
      return {
        summary: `业务结论：${verdictLabel}`,
        fields: [
          { label: '最终结论', value: verdictLabel },
          { label: '业务判定', value: typeof finalVerdict === 'string' ? finalVerdict : (finalVerdict?.risk_level || '—') },
          { label: 'AI结论', value: data.ai_verdict?.verdict || '—' },
          { label: '篡改结论', value: data.tamper_verdict?.verdict || '—' },
          { label: '总耗时', value: `${data.elapsed_ms || 0} 毫秒` },
          ...(typeof finalVerdict === 'object' && finalVerdict ? [{ label: '摘要', value: finalVerdict.summary || '—' }] : []),
        ],
        raw: finalVerdict,
      };
    }
    default:
      return { summary: '未知步骤', fields: [] };
  }
}

// 紧凑版流程节点：横向单行
function CompactPipelineFlow({
  steps,
  currentStepElapsed,
}: {
  steps: PipelineStep[];
  currentStepElapsed: number;
}) {
  return (
    <div style={{ display: 'flex', alignItems: 'center', gap: '3px', overflowX: 'auto', paddingBottom: '1px' }}>
      {steps.map((s, idx) => {
        const icon = s.status === 'done' ? '✓' : s.status === 'running' ? '⏳' : s.status === 'skipped' ? '—' : '○';
        const color = s.status === 'done' ? 'var(--green)' :
                      s.status === 'running' ? 'var(--accent)' :
                      s.status === 'skipped' ? 'var(--text-muted)' : 'var(--text-muted)';
        const elapsedText = s.status === 'done' && s.elapsed_ms != null
          ? `${(s.elapsed_ms / 1000).toFixed(1)}s`
          : s.status === 'running'
          ? `${currentStepElapsed.toFixed(1)}s`
          : s.status === 'skipped'
          ? '跳过'
          : '—';
        return (
          <Fragment key={s.step_id}>
            <div style={{
              display: 'flex',
              alignItems: 'center',
              gap: '4px',
              padding: '2px 6px',
              borderRadius: '3px',
              background: 'var(--bg-primary)',
              border: `1px solid ${s.status === 'pending' || s.status === 'skipped' ? 'var(--border)' : color}`,
              whiteSpace: 'nowrap',
              fontSize: '10px',
              opacity: s.status === 'pending' || s.status === 'skipped' ? 0.65 : 1,
              flexShrink: 0,
            }}>
              <span style={{ color, fontWeight: 700 }}>{icon}</span>
              <span style={{ color: 'var(--text-primary)', fontWeight: 500 }}>{s.label}</span>
              <span style={{ color: 'var(--text-muted)', fontSize: '9px' }}>{elapsedText}</span>
            </div>
            {idx < steps.length - 1 && (
              <span style={{ color: 'var(--text-muted)', fontSize: '9px', flexShrink: 0 }}>→</span>
            )}
          </Fragment>
        );
      })}
    </div>
  );
}

// 可折叠的步骤明细行
function CollapsibleStepRow({
  step,
  stepNumber,
  total,
  detail,
  defaultExpanded = false,
}: {
  step: PipelineStep;
  stepNumber: number;
  total: number;
  detail: { summary: string; fields: { label: string; value: string }[]; raw?: any };
  defaultExpanded?: boolean;
}) {
  const [expanded, setExpanded] = useState(defaultExpanded);
  const icon = step.status === 'done' ? '✓' : step.status === 'running' ? '⏳' : step.status === 'skipped' ? '—' : '○';
  const color = step.status === 'done' ? 'var(--green)' :
                step.status === 'running' ? 'var(--accent)' :
                step.status === 'skipped' ? 'var(--text-muted)' : 'var(--text-muted)';
  const elapsedText = step.status === 'done' && step.elapsed_ms != null
    ? `${(step.elapsed_ms / 1000).toFixed(1)}s`
    : step.status === 'running'
    ? '运行中'
    : step.status === 'skipped'
    ? '跳过'
    : '待执行';

  const hasDetail = detail && (detail.fields.length > 0 || detail.summary);

  return (
    <div style={{
      border: '1px solid var(--border)',
      borderRadius: '6px',
      marginBottom: '5px',
      background: 'var(--bg-primary)',
      overflow: 'hidden',
    }}>
      <div
        onClick={() => hasDetail && setExpanded(e => !e)}
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: '8px',
          padding: '6px 10px',
          cursor: hasDetail ? 'pointer' : 'default',
          background: step.status === 'running' ? 'var(--bg-secondary)' : 'transparent',
        }}
      >
        <span style={{ color: 'var(--text-muted)', fontSize: '10px', fontFamily: 'ui-monospace, monospace', minWidth: '30px' }}>
          [{stepNumber}/{total}]
        </span>
        <span style={{ color, fontWeight: 700, fontSize: '12px', minWidth: '14px' }}>{icon}</span>
        <span style={{ color: 'var(--text-primary)', fontWeight: 500, fontSize: '12px', flex: 1 }}>
          {step.label}
        </span>
        <span style={{ color: 'var(--text-muted)', fontSize: '10px', fontFamily: 'ui-monospace, monospace' }}>
          {elapsedText}
        </span>
        {hasDetail && (
          <span style={{ color: 'var(--text-muted)', display: 'flex', alignItems: 'center' }}>
            {expanded ? <ChevronDown size={12} /> : <ChevronRight size={12} />}
          </span>
        )}
      </div>
      {expanded && hasDetail && (
        <div style={{
          padding: '8px 10px',
          borderTop: '1px solid var(--border)',
          background: 'var(--bg-secondary)',
          fontSize: '11px',
        }}>
          {detail.summary && (
            <div style={{ color: 'var(--text-primary)', marginBottom: '6px', fontWeight: 500 }}>
              {detail.summary}
            </div>
          )}
          {detail.fields.length > 0 && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: '3px', fontFamily: 'ui-monospace, SFMono-Regular, monospace' }}>
              {detail.fields.map((f, i) => (
                <div key={i} style={{ display: 'flex', gap: '8px', alignItems: 'flex-start' }}>
                  <span style={{ color: 'var(--text-muted)', minWidth: '130px', flexShrink: 0 }}>{f.label}</span>
                  <span style={{ color: 'var(--text-primary)', whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>{f.value}</span>
                </div>
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
}

export function AnalysisPanel({ fileState }: AnalysisPanelProps) {
  const [currentStepElapsed, setCurrentStepElapsed] = useState(0);
  const [sliderValue, setSliderValue] = useState(50);

  useEffect(() => {
    let interval: any;
    if (fileState.status === 'analyzing' || fileState.status === 'uploading') {
      const startTime = fileState.lastStepStartTime || Date.now();
      setCurrentStepElapsed((Date.now() - startTime) / 1000);
      interval = setInterval(() => {
        setCurrentStepElapsed((Date.now() - startTime) / 1000);
      }, 100);
    } else {
      setCurrentStepElapsed(0);
    }
    return () => clearInterval(interval);
  }, [fileState.status, fileState.lastStepStartTime]);

  const renderLoadingState = () => {
    const historicalElapsed = fileState.stepTimings.reduce((acc, step) => acc + parseFloat(step.duration), 0);
    const totalElapsed = (historicalElapsed + currentStepElapsed).toFixed(1);

    const liveMode = fileState.pipelineMode;
    const liveSteps = withUploadStep(fileState, fileState.pipelineSteps || []);

    return (
      <div className="result-loading" style={{ display: 'flex', flexDirection: 'column', gap: '6px' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: '6px', fontWeight: 500, fontSize: '12px' }}>
          <Loader2 className="spinner" size={14} />
          <span className="loadingMsg">{fileState.progressMsg || '等待分析中...'}</span>
        </div>
        <div style={{
          fontSize: '11px',
          color: 'var(--text-muted)',
          background: 'var(--bg-secondary)',
          padding: '5px 8px',
          borderRadius: '4px',
          width: '100%',
          textAlign: 'left',
        }}>
          <div style={{ marginBottom: '2px', fontWeight: 500, color: 'var(--text-primary)', fontSize: '10px' }}>
            处理流程{liveMode ? ` · ${liveMode === 'serial' ? '串行判定' : '并行判定'}` : ''}
          </div>
          <CompactPipelineFlow steps={liveSteps} currentStepElapsed={currentStepElapsed} />
        </div>
        <div style={{ fontSize: '11px', color: 'var(--text-muted)', background: 'var(--bg-secondary)', padding: '5px 8px', borderRadius: '4px', width: '100%', textAlign: 'left' }}>
          <div style={{ marginBottom: '4px', fontWeight: 500, color: 'var(--text-primary)', display: 'flex', justifyContent: 'space-between', fontSize: '10px' }}>
            <span>执行明细</span>
            <span>总耗时: <span style={{ color: 'var(--accent)' }}>{totalElapsed}</span>s</span>
          </div>
          <div style={{ display: 'flex', flexDirection: 'column', gap: '2px', fontFamily: 'ui-monospace, SFMono-Regular, monospace', fontSize: '10px' }}>
            {fileState.stepTimings.map((step, idx) => (
              <div key={idx} style={{ display: 'flex', justifyContent: 'space-between' }}>
                <span>{step.step}</span>
                <span style={{ color: 'var(--text-muted)' }}>{step.duration}s</span>
              </div>
            ))}
          </div>
          {(fileState.status === 'analyzing' || fileState.status === 'uploading') && (
            <div style={{ color: 'var(--accent)', marginTop: '3px', fontFamily: 'ui-monospace, SFMono-Regular, monospace', fontSize: '10px' }}>
              <span>{fileState.progressMsg.replace(/\[\d+\/\d+\]\s*/, '')}</span>
              <span style={{ opacity: 0.8, marginLeft: '4px' }}>({currentStepElapsed.toFixed(1)}s)</span>
            </div>
          )}
        </div>
      </div>
    );
  };

  const renderResults = () => {
    if (!fileState.resultData) return null;
    const data = fileState.resultData;
    const finalBusinessVerdict = data.final_business_verdict;

    const mode: 'parallel' | 'serial' =
      fileState.pipelineMode ||
      (data.judgement_mode === 'serial' ? 'serial' : 'parallel');
    const modeLabel = mode === 'serial' ? '串行判定' : '并行判定';

    const stepDefs = PIPELINE_STEP_DEFS[mode];
    let steps: PipelineStep[];
    if (fileState.pipelineSteps && fileState.pipelineSteps.length > 0) {
      steps = withUploadStep(fileState, fileState.pipelineSteps);
    } else {
      steps = stepDefs.map(d => ({
        step_id: d.step_id,
        label: d.label,
        status: 'done' as const,
        elapsed_ms: null,
      }));
    }

    const tampered = isTampered(finalBusinessVerdict);
    const verdictLabel = tampered ? '篡改' : '非篡改';
    const verdictColor = tampered ? 'var(--red)' : 'var(--green)';
    const verdictBg = tampered ? 'var(--red-bg)' : 'var(--green-bg)';
    const verdictBorder = tampered ? '#ef444440' : '#22c55e40';

    // 当前进行中的步骤序号（用于折叠面板默认展开）
    const runningIdx = steps.findIndex(s => s.status === 'running');
    const defaultExpandedIdx = runningIdx >= 0 ? runningIdx : steps.length - 1;

    return (
      <>
        {/* 紧凑处理流程图：标题+流程图合并在一个小卡片 */}
        <div style={{
          fontSize: '11px',
          color: 'var(--text-muted)',
          background: 'var(--bg-secondary)',
          padding: '5px 8px',
          borderRadius: '4px',
          width: '100%',
          textAlign: 'left',
          marginBottom: '8px',
        }}>
          <div style={{ marginBottom: '2px', fontWeight: 500, color: 'var(--text-primary)', fontSize: '10px', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span>处理流程 · {modeLabel}</span>
            <span style={{ color: 'var(--text-muted)', fontSize: '9px' }}>{data.elapsed_ms ? `总耗时 ${(data.elapsed_ms / 1000).toFixed(1)}s` : ''}</span>
          </div>
          <CompactPipelineFlow steps={steps} currentStepElapsed={currentStepElapsed} />
        </div>

        {/* 综合业务结论（篡改/非篡改） */}
        {finalBusinessVerdict && (
          <div className="judgement-banner" style={{ borderColor: verdictBorder, background: verdictBg, marginBottom: '8px' }}>
            <div className="judgement-content" style={{ paddingLeft: '4px' }}>
              <h4 style={{ color: verdictColor, display: 'flex', alignItems: 'center', gap: '8px' }}>
                <span style={{ display: 'inline-block', width: '10px', height: '10px', borderRadius: '50%', background: verdictColor }} />
                综合业务结论：{verdictLabel}
              </h4>
              {typeof finalBusinessVerdict === 'object' && finalBusinessVerdict.summary && (
                <p>{finalBusinessVerdict.summary}</p>
              )}
              <div className="judgement-score">
                最终判定：<span style={{ color: verdictColor, fontWeight: 600 }}>{verdictLabel}</span>
                {data.elapsed_ms ? ` | 总耗时：${(data.elapsed_ms / 1000).toFixed(1)}s` : ''}
              </div>
            </div>
          </div>
        )}

        {/* 可折叠执行明细（workflow 调试风格） */}
        <div style={{ marginBottom: '8px' }}>
          <div style={{ marginBottom: '4px', fontWeight: 500, color: 'var(--text-primary)', fontSize: '11px' }}>
            执行明细（点击展开查看每步结果）
          </div>
          {steps.map((s, idx) => (
            <CollapsibleStepRow
              key={s.step_id}
              step={s}
              stepNumber={idx + 1}
              total={steps.length}
              detail={getStepDetail(s.step_id, data, mode)}
              defaultExpanded={idx === defaultExpandedIdx}
            />
          ))}
        </div>
      </>
    );
  };

  const renderPreviewImage = () => {
    let heatmapSrc = null;
    let noticeHtml = null;

    if (fileState.resultData && fileState.resultData.results) {
      const results = fileState.resultData.results;
      const heatmapResult = [...results]
          .filter(r => r.heatmap_url)
          .sort((a, b) => {
              if (a.verdict === 'fake' && b.verdict !== 'fake') return -1;
              if (b.verdict === 'fake' && a.verdict !== 'fake') return 1;
              return (b.prob_fake || 0) - (a.prob_fake || 0);
          })[0];

      if (heatmapResult) {
        heatmapSrc = heatmapResult.heatmap_url;
        noticeHtml = (
          <div style={{ textAlign: 'center', width: '100%', fontSize: '13px', fontWeight: 600, color: 'var(--accent-light)', padding: '12px', background: 'var(--bg-secondary)', borderRadius: '8px', marginBottom: '12px', border: '1px solid var(--border-glow)' }}>
            👈 检测到局部篡改嫌疑，请拖动下方滑块进行比对 👉<br/><span style={{ fontSize: '11px', fontWeight: 400, color: 'var(--text-muted)' }}>左侧：热力图预警 | 右侧：原始凭证</span>
          </div>
        );
      }
    }

    if (heatmapSrc) {
      return (
        <div className="preview-image-wrap" style={{ display: 'flex', flexDirection: 'column' }}>
          {noticeHtml}
          <div className="slider-wrapper" style={{ position: 'relative', width: '100%', flex: 1, minHeight: '400px', background: '#0a0a0f', overflow: 'hidden', display: 'flex', justifyContent: 'center', alignItems: 'center', borderRadius: '8px' }}>
            <div style={{ position: 'relative', display: 'inline-block', maxWidth: '100%', maxHeight: '70vh' }}>
                <img src={fileState.previewUrl} style={{ display: 'block', maxWidth: '100%', maxHeight: '70vh', pointerEvents: 'none' }} alt="Original Image" />
                <img src={heatmapSrc} style={{ position: 'absolute', top: 0, left: 0, width: '100%', height: '100%', pointerEvents: 'none', clipPath: `inset(0 ${100 - sliderValue}% 0 0)` }} alt="Heatmap" />
                <input type="range" min="0" max="100" value={sliderValue} onChange={(e) => setSliderValue(Number(e.target.value))} style={{ position: 'absolute', top: 0, left: 0, width: '100%', height: '100%', opacity: 0, cursor: 'ew-resize', zIndex: 10, margin: 0 }} />
                <div className="slider-line" style={{ position: 'absolute', top: 0, bottom: 0, left: `${sliderValue}%`, width: '2px', background: 'rgba(255,255,255,0.8)', pointerEvents: 'none', zIndex: 5, boxShadow: '0 0 4px rgba(0,0,0,0.5)' }}></div>
            </div>
          </div>
        </div>
      );
    }

    return (
      <div className="preview-image-wrap">
        <img src={fileState.previewUrl} alt="Preview" />
      </div>
    );
  };

  // 保留 sliderValue state 以兼容热力图 slider
  return (
    <div className="preview-body" style={{ display: 'flex', width: '100%' }}>
      {renderPreviewImage()}
      <div className="preview-results">
        {fileState.status === 'error' && (
          <div className="result-card">
            <p style={{ color: 'var(--red)', margin: 0 }}>分析失败: {fileState.error}</p>
          </div>
        )}
        {(fileState.status === 'pending' || fileState.status === 'analyzing' || fileState.status === 'uploading') && renderLoadingState()}
        {fileState.status === 'completed' && renderResults()}
      </div>
    </div>
  );
}
