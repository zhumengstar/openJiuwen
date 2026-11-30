import { useEffect, useState } from 'react';
import { Table, Tag, Button, Input, Space } from 'antd';
import { ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import { fetchSessions } from '../services/resources';
import type { SessionItem } from '../types';
import { fmtTime } from '../utils/fmtTime';

const STATUS_COLOR: Record<string, string> = { active: 'green', expired: 'default', interrupted: 'orange' };

export default function SessionList() {
  const [sessions, setSessions] = useState<SessionItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [q, setQ] = useState('');

  const load = async () => { setLoading(true); setSessions(await fetchSessions()); setLoading(false); };
  useEffect(() => { load(); }, []);

  const filtered = sessions.filter((s) => !q || s.sessionId.includes(q) || s.userId?.includes(q));

  return (
    <PageContainer title="会话列表" extra={<Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>}>
      <Space style={{ marginBottom: 16 }}>
        <Input placeholder="搜索 sessionId / userId" prefix={<SearchOutlined />} value={q} onChange={(e) => setQ(e.target.value)} style={{ width: 280 }} />
      </Space>
      <Table loading={loading} dataSource={filtered} rowKey="sessionId" pagination={{ pageSize: 15 }}
        columns={[
          // FRC UI A16：标识/用户列扩宽，ID 单行显示；时间「月日 时分」单行
          { title: 'Session ID', dataIndex: 'sessionId', width: 190, render: (v: string) => <code style={{ fontSize: 12, whiteSpace: 'nowrap' }}>{v}</code> },
          { title: '用户', dataIndex: 'userId', width: 100 },
          { title: 'Agent 端点', dataIndex: 'agentEndpoint', render: (v?: string) => <span style={{ fontSize: 12 }}>{v || '—'}</span> },
          { title: '创建时间', dataIndex: 'createdAt', width: 110, render: (v: string) => fmtTime(v) },
          { title: '最后活跃', dataIndex: 'lastActiveAt', width: 110, render: (v: string) => fmtTime(v) },
          { title: '状态', dataIndex: 'status', width: 100, render: (s: string) => <Tag color={STATUS_COLOR[s]}>{s}</Tag> },
          { title: '文档', dataIndex: 'docRefs', width: 60, render: (v?: string[]) => v?.length || 0 },
        ]}
      />
    </PageContainer>
  );
}
