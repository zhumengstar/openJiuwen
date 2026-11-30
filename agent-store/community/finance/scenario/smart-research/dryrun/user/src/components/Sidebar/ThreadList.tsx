import { useMemo, useState, useEffect } from 'react';
import { Empty, Select } from 'antd';
import type { Thread, Agent } from '../../types';
import { useConversationStore } from '../../store/conversationStore';
import ThreadItem from './ThreadItem';

/** 历史会话分组列表(移植自 shared.js renderRecentThreads L658-699)。
 * 支持按智能体筛选(全部 / 各 agent)。 */
export default function ThreadList({ currentId, agents }: { currentId: string | null; agents: Agent[] }) {
  const threads = useConversationStore((s) => s.threads);
  const setCurrentThread = useConversationStore((s) => s.setCurrentThread);
  const [filterAgent, setFilterAgent] = useState<string | undefined>(undefined);  // undefined=全部

  const groups = useMemo(() => {
    let all = Object.values(threads)
      .filter((t) => !t._deleted_at)
      .sort((a, b) => (b.created_at || 0) - (a.created_at || 0));
    // 按智能体筛选
    if (filterAgent) {
      all = all.filter((t) => t.agent_type === filterAgent);
    }

    const pinned = all.filter((t) => t.pinned);
    const others = all.filter((t) => !t.pinned);

    const startOfToday = new Date();
    startOfToday.setHours(0, 0, 0, 0);
    const dayMs = 86400000;
    const today: Thread[] = [];
    const yesterday: Thread[] = [];
    const earlier: Thread[] = [];
    for (const t of others) {
      const d = new Date(t.created_at || 0);
      if (d >= startOfToday) today.push(t);
      else if (d >= new Date(startOfToday.getTime() - dayMs)) yesterday.push(t);
      else earlier.push(t);
    }
    return { pinned, today, yesterday, earlier, firstId: (pinned[0] || today[0] || yesterday[0] || earlier[0])?.id || null };
  }, [threads, filterAgent]);

  // 筛选智能体后，自动选中第一个会话展示（无会话则清空选中回欢迎页）
  useEffect(() => {
    if (filterAgent) {
      setCurrentThread(groups.firstId);
    }
  }, [filterAgent, groups.firstId]);

  const renderGroup = (label: string, items: Thread[]) => {
    if (!items.length) return null;
    return (
      <div key={label}>
        <div style={{ padding: '8px 12px 4px', fontSize: 11, color: 'var(--sem-text-secondary)', fontWeight: 600 }}>{label}</div>
        {items.map((t) => <ThreadItem key={t.id} thread={t} active={t.id === currentId} />)}
      </div>
    );
  };

  const total = groups.pinned.length + groups.today.length + groups.yesterday.length + groups.earlier.length;

  return (
    <div style={{ padding: '0 4px' }}>
      {/* 智能体筛选(有会话绑定的 agent 才显示选项) */}
      {agents.length > 0 && (
        <div style={{ padding: '4px 12px 8px' }}>
          <Select
            size="small"
            allowClear
            placeholder="全部智能体"
            value={filterAgent}
            onChange={(v) => setFilterAgent(v)}
            style={{ width: '100%' }}
            options={agents.map((a) => ({ label: a.displayName || a.agentId, value: a.agentId }))}
          />
        </div>
      )}
      {!total ? (
        <Empty description={filterAgent ? '该智能体暂无会话' : '暂无会话'} image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ margin: '24px 0' }} />
      ) : (
        <>
          {renderGroup('置顶', groups.pinned)}
          {renderGroup('今天', groups.today)}
          {renderGroup('昨天', groups.yesterday)}
          {renderGroup('更早', groups.earlier)}
        </>
      )}
    </div>
  );
}
