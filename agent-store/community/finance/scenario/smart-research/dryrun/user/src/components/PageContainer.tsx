import { Card } from 'antd';
import type { ReactNode } from 'react';

/** 统一页头 + 内容卡片包装（与管理后台同构）。 */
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
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', marginBottom: 16 }}>
        <div>
          <h2 style={{ margin: 0, fontSize: 20, fontWeight: 600 }}>{title}</h2>
          {desc && <div style={{ color: 'var(--sem-text-secondary)', fontSize: 13, marginTop: 4 }}>{desc}</div>}
        </div>
        {extra && <div>{extra}</div>}
      </div>
      <Card bordered={false} style={{ borderRadius: 8 }}>
        {children}
      </Card>
    </div>
  );
}
