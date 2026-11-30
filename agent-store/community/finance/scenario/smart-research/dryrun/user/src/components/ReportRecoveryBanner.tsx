import type { ReportRecovery } from '../hooks/useReportRecovery';

/**
 * §10.6 断线恢复横幅：SSE 断后编排器后台仍 RUNNING 时显示。
 *
 * 告诉用户两件事：①报告没丢，后台还在写（刷新不是终点）②当前进度。
 * 配合 useReportRecovery 的周期 refreshThread，已完成章会持续出现在报告面板。
 */
export default function ReportRecoveryBanner({ recovery }: { recovery: ReportRecovery }) {
  const paused = recovery.controlState === 'PAUSED';
  return (
    <div
      role="status"
      style={{
        flexShrink: 0,
        padding: '8px 16px',
        background: paused ? 'var(--sem-warning-bg)' : 'var(--sem-primary-tint)',
        borderBottom: `1px solid ${paused ? 'rgba(138,90,8,0.35)' : 'rgba(23,107,117,0.35)'}`,
        display: 'flex',
        alignItems: 'center',
        gap: 8,
        fontSize: 13,
        color: paused ? 'var(--sem-warning)' : 'var(--sem-primary)',
      }}
    >
      <span
        style={{
          width: 8,
          height: 8,
          borderRadius: '50%',
          background: paused ? 'var(--sem-warning)' : 'var(--sem-primary)',
          display: 'inline-block',
          flexShrink: 0,
          animation: 'ivr-recovery-pulse 1.2s ease-in-out infinite',
        }}
      />
      <style>{`@keyframes ivr-recovery-pulse {0%,100%{opacity:0.4}50%{opacity:1}}`}</style>
      <span style={{ fontWeight: 600 }}>{paused ? '报告已暂停' : '报告后台进行中'}</span>
      <span style={{ color: 'var(--sem-text-secondary)' }}>
        刷新后 SSE 已断，编排器仍在后台写作；已完成章节会自动出现，无需重新发起
      </span>
      {recovery.eta && (
        <span style={{ marginLeft: 'auto', display: 'flex', gap: 12, flexShrink: 0 }}>
          {recovery.eta.chapterRemainingText && !paused && (
            <span style={{ color: 'var(--sem-primary)' }}>本章 {recovery.eta.chapterRemainingText}</span>
          )}
          {recovery.eta.reportRemainingText && !paused && (
            <span style={{ fontWeight: 600, color: 'var(--sem-primary)' }}>报告 {recovery.eta.reportRemainingText}</span>
          )}
          {recovery.progress && (
            <span style={{ color: 'var(--sem-text-secondary)' }}>
              进度 {recovery.progress}
              {recovery.failedCount > 0 && <span style={{ color: 'var(--sem-error)', marginLeft: 8 }}>失败 {recovery.failedCount}</span>}
            </span>
          )}
        </span>
      )}
      {!recovery.eta && recovery.progress && (
        <span style={{ marginLeft: 'auto', fontWeight: 600 }}>
          进度 {recovery.progress}
          {recovery.failedCount > 0 && <span style={{ color: 'var(--sem-error)', marginLeft: 8 }}>失败 {recovery.failedCount}</span>}
        </span>
      )}
    </div>
  );
}
