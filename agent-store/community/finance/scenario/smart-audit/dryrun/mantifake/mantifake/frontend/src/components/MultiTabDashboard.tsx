import type { TaskState, RoutingScenario } from '../types';
import { AnalysisPanel } from './AnalysisPanel';

interface MultiTabDashboardProps {
  taskState: TaskState;
  onTabSwitch: (index: number) => void;
  onAddMore: () => void;
  onNewAnalysis?: () => void;
  onRetryFile?: (index: number) => void;
  onRetryAll?: () => void;
  onDeleteFile?: (index: number) => void;
  onBackToList?: () => void;
  activeScenarioName?: string;
  scenarios?: RoutingScenario[];
}

// 从 final_business_verdict 推断是否篡改。
// 串行 record: final_business_verdict 是字符串 "fake"/"real"
// 并行 record: final_business_verdict 是 { risk_level: "high"/"medium"/"low", ... }
function isTampered(fbv: any): boolean {
  if (!fbv) return false;
  if (typeof fbv === 'string') {
    return fbv === 'fake' || fbv === 'tampered';
  }
  const level = fbv.risk_level;
  return level === 'high' || level === 'medium';
}

export function MultiTabDashboard({ taskState, onTabSwitch, onAddMore, onNewAnalysis, onRetryFile, onRetryAll, onDeleteFile, onBackToList, activeScenarioName, scenarios }: MultiTabDashboardProps) {
  if (!taskState || taskState.files.length === 0) return null;

  // Calculate statistics
  const stats = {
    total: taskState.files.length,
    safe: 0,
    risk: 0,
    processing: 0,
    error: 0
  };

  taskState.files.forEach(fs => {
    if (fs.status === 'analyzing' || fs.status === 'pending' || fs.status === 'uploading') {
      stats.processing++;
    } else if (fs.status === 'error') {
      stats.error++;
    } else if (fs.status === 'completed' && fs.resultData) {
      if (isTampered(fs.resultData.final_business_verdict)) {
        stats.risk++;
      } else {
        stats.safe++;
      }
    }
  });

  // 当前文件的场景名和判定模式
  // - 优先用 scenario_id 从 scenarios 列表解析标准 name（与下拉列表一致）
  // - serial 记录有 scenario_id + scenario_name；parallel 记录只有 scenario（可能是 name 或 id fallback）
  // - loading 态：resultData 还没下来，用 activeScenarioName 兜底
  const currentFile = taskState.files[taskState.currentFileIndex];
  const rawScenarioKey =
    currentFile?.resultData?.scenario_id ||
    currentFile?.resultData?.scenario ||
    currentFile?.resultData?.scenario_name;
  const matchedScenario = scenarios?.find(s => s.id === rawScenarioKey || s.name === rawScenarioKey);
  const scenarioName =
    matchedScenario?.name ||
    currentFile?.resultData?.scenario_name ||
    currentFile?.resultData?.scenario ||
    activeScenarioName ||
    '未指定场景';
  const judgementMode: 'parallel' | 'serial' =
    currentFile?.pipelineMode ||
    (currentFile?.resultData?.judgement_mode === 'serial' ? 'serial' : 'parallel');
  const judgementModeLabel = judgementMode === 'serial' ? '串行判定' : '并行判定';

  return (
    <div className="preview-section active">
      <div className="preview-header" style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: '8px' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: '16px', flexWrap: 'wrap' }}>
          <h3>分析结果</h3>
          <div style={{ fontSize: '12px', color: 'var(--text-muted)', display: 'flex', gap: '12px', alignItems: 'center' }}>
            {scenarioName && (
              <span style={{ background: 'var(--bg-secondary)', padding: '3px 10px', borderRadius: '12px', whiteSpace: 'nowrap' }} title={scenarioName}>
                场景：<span style={{ color: 'var(--text-primary)', fontWeight: 500 }}>{scenarioName}</span>
              </span>
            )}
            <span style={{ background: 'var(--bg-secondary)', padding: '3px 10px', borderRadius: '12px' }}>
              判定：<span style={{ color: 'var(--text-primary)', fontWeight: 500 }}>{judgementModeLabel}</span>
            </span>
          </div>
          <div style={{ fontSize: '13px', color: 'var(--text-muted)', display: 'flex', gap: '12px', background: 'var(--bg-secondary)', padding: '4px 12px', borderRadius: '16px' }}>
            <span>总计: {stats.total}</span>
            {stats.safe > 0 && <span style={{ color: 'var(--green)' }}>非篡改: {stats.safe}</span>}
            {stats.risk > 0 && <span style={{ color: 'var(--red)' }}>篡改: {stats.risk}</span>}
            {stats.processing > 0 && <span>检测中: {stats.processing}</span>}
            {stats.error > 0 && <span style={{ color: 'var(--red)' }}>错误: {stats.error}</span>}
          </div>
        </div>
        <div style={{ display: 'flex', gap: '8px' }}>
          {onBackToList && (
            <button className="btn btn-ghost" style={{ color: 'var(--text-primary)', border: '1px solid var(--border)', fontSize: '13px', padding: '6px 12px' }} onClick={onBackToList} title="返回检测历史列表">
              ← 返回列表
            </button>
          )}
          {onNewAnalysis && (
            <button className="btn btn-ghost" style={{ color: 'var(--accent)', border: '1px solid var(--accent)', fontSize: '13px', padding: '6px 12px', fontWeight: 500 }} onClick={onNewAnalysis} title="清空当前结果，开始新的检测任务">
              新建检测
            </button>
          )}
          {onRetryFile && currentFile &&
           (currentFile.status === 'completed' || currentFile.status === 'error') && (
            <button className="btn btn-ghost" style={{ color: 'var(--text-primary)', border: '1px solid var(--border)', fontSize: '13px', padding: '6px 12px' }} onClick={() => onRetryFile(taskState.currentFileIndex)}>
              重试
            </button>
          )}
          {onDeleteFile && currentFile &&
           currentFile.resultData?.id &&
           (currentFile.status === 'completed' || currentFile.status === 'error') && (
            <button className="btn btn-ghost" style={{ color: 'var(--red)', border: '1px solid var(--border)', fontSize: '13px', padding: '6px 12px' }} onClick={() => onDeleteFile(taskState.currentFileIndex)}>
              删除此图
            </button>
          )}
          {(stats.error > 0 || stats.safe > 0 || stats.risk > 0) && onRetryAll && stats.total > 1 && (
            <button className="btn btn-ghost" style={{ color: 'var(--text-primary)', border: '1px solid var(--border)', fontSize: '13px', padding: '6px 12px' }} onClick={onRetryAll}>
              全部重试
            </button>
          )}
          <button className="btn btn-ghost" style={{ fontSize: '13px', padding: '6px 12px' }} onClick={onAddMore}>添加图片</button>
        </div>
      </div>

      <div className="tabs" style={{ margin: '0', padding: '0 20px', borderBottom: '1px solid var(--border)', display: 'flex', overflowX: 'auto', gap: '8px' }}>
        {taskState.files.map((fs, idx) => {
          let badge = null;
          if (fs.status === 'completed' && fs.resultData) {
            const tampered = isTampered(fs.resultData.final_business_verdict);
            const color = tampered ? 'var(--red)' : 'var(--green)';
            badge = <span style={{ display: 'inline-block', width: '7px', height: '7px', borderRadius: '50%', background: color }} />;
          } else if (fs.status === 'error') {
            badge = <span style={{ display: 'inline-block', width: '7px', height: '7px', borderRadius: '50%', background: 'var(--red)' }} />;
          } else if (fs.status === 'analyzing' || fs.status === 'uploading') {
            badge = <span className="spinner" style={{ width: '10px', height: '10px', borderWidth: '2px' }}></span>;
          } else {
            badge = <span style={{ display: 'inline-block', width: '7px', height: '7px', borderRadius: '50%', background: 'var(--text-muted)' }} />;
          }

          return (
            <button
              key={fs.fileId}
              className={`tab-btn ${idx === taskState.currentFileIndex ? 'active' : ''}`}
              onClick={() => onTabSwitch(idx)}
              style={{ whiteSpace: 'nowrap', padding: '12px 16px', display: 'flex', alignItems: 'center', gap: '8px' }}
            >
              {fs.file.name}
              {badge}
            </button>
          );
        })}
      </div>

      <div className="tab-content active" style={{ display: 'block' }}>
        {taskState.files[taskState.currentFileIndex] && (
          <AnalysisPanel
            fileState={taskState.files[taskState.currentFileIndex]}
          />
        )}
      </div>
    </div>
  );
}
