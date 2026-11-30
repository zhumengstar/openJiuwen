import { Card } from 'antd';
import type { ReactNode } from 'react';

/** 统一页头 + 内容卡片包装。借原型 page-header 视觉。 */
export default function PageContainer({
  title, desc, extra, children,
}: {
  title: string;
  desc?: string;
  extra?: ReactNode;
  children: ReactNode;
}) {
  return (
    <div>
      {/* FRC UI A07：标题字级增大、说明加深、下方间距增加 */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', marginBottom: 20 }}>
        <div>
          <h2 style={{ margin: 0, fontSize: 22, fontWeight: 700, color: 'var(--sem-text-strong)' }}>{title}</h2>
          {desc && <div style={{ color: 'var(--sem-text-secondary)', fontSize: 13, marginTop: 6 }}>{desc}</div>}
        </div>
        {extra && <div>{extra}</div>}
      </div>
      {/* 白卡细边框（FRC UI 白卡体系） */}
      <Card bordered={false} style={{ borderRadius: 8, border: '1px solid var(--sem-border)' }}>
        {children}
      </Card>
    </div>
  );
}
