import type { CSSProperties, ReactNode } from 'react';

/**
 * 结果区容器 — 框架提供，碎片可选使用。
 *
 * 提供一个带标题栏的滚动区域外壳，碎片把报告/评分/图表等内容作为 children 传入。
 * 不使用时碎片可以直接用 div 替代。
 */
export interface ResultContainerProps {
  /** 标题栏文本 */
  title?: string;
  /** 结果内容 */
  children: ReactNode;
  /** 无内容时展示的占位 */
  empty?: ReactNode;
  /** 标题栏右侧额外内容 */
  headerExtra?: ReactNode;
  /** 外层容器 className */
  className?: string;
  /** 外层容器 style */
  style?: CSSProperties;
}

const titleBarStyle: CSSProperties = {
  height: 64, boxSizing: 'border-box', padding: '0 16px',
  borderBottom: '1px solid var(--sem-divider)',
  display: 'flex', alignItems: 'center', justifyContent: 'space-between',
  flexShrink: 0,
};

export default function ResultContainer({
  title,
  children,
  empty,
  headerExtra,
  className,
  style,
}: ResultContainerProps) {
  return (
    <div
      className={className}
      style={{
        display: 'flex', flexDirection: 'column', height: '100%',
        background: 'var(--sem-band-bg)', minWidth: 0,
        ...style,
      }}
    >
      {title && (
        <div style={titleBarStyle}>
          <span style={{ fontSize: 14, fontWeight: 600, color: 'var(--sem-text-strong)' }}>{title}</span>
          {headerExtra}
        </div>
      )}
      <div style={{ flex: 1, overflow: 'auto', padding: 16 }}>
        {children || (empty ?? (
          <div style={{ color: 'var(--sem-text-tertiary)', textAlign: 'center', marginTop: 80 }}>
            结果生成后此处展示
          </div>
        ))}
      </div>
    </div>
  );
}