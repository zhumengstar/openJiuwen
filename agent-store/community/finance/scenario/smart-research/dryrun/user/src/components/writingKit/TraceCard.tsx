import { Empty } from 'antd';
import type { Message, Thread } from '@/types';
import TraceCardShell from '@/components/trace/TraceCardShell';
import { useWritingCitations } from './useWritingCitations';

/**
 * writingKit 溯源真实现卡(右栏「溯源」tab 内容)。
 *
 * 自动生成 writing 碎片在勾选溯源能力(capabilities.traceability)时经 manifest.cards.trace
 * 声明(hideUndeclaredCards 门控 tab 显隐)。数据链路复用四源溯源框架:取数统一走
 * useWritingCitations hook(与本包 CitedReportBody 正文角标共用,含 8s TTL 请求收敛),
 * 渲染走共享 TraceCardShell(分组/定位/统计条/空态二义性)。
 *
 * 挂载时机:WritingAgentView 按 activeCard 条件渲染,每次切到溯源页签重新挂载即重新
 * 拉取(超 8s TTL 即见生成期间的增量落库),与 EDD/IVR/DD 手写碎片行为一致。
 *
 * TracePlaceholderCard 保留为兼容别名(已生成碎片 import 旧名,下次构建即指向本组件),
 * 本组件即原占位卡注释预留的「真实现替换位」,props 契约(WritingCards.trace)不变。
 */
export default function TraceCard({
  messages,
  thread,
  focusCiteId,
}: {
  messages: Message[];
  thread: Thread;
  focusCiteId?: string | null;
}) {
  const { sessionId, ticketNo, loading, items, traceabilityKeys } = useWritingCitations(messages, thread);

  if (!sessionId) {
    return (
      <Centered>
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="无会话,无法溯源" />
      </Centered>
    );
  }

  // 场景标识：工单号场景(后端会话级持久化的 thread.ticket_no / TICKETxxx 前缀)显示「工单 XXX」,
  // 普通报告场景(会话id占位)不显示(随机 t_xxx 串对用户无意义,只徒增视觉噪音)。
  // 真实工单号是纯数字串(非 TICKET 前缀),靠 thread.ticket_no 判定而非正则猜格式。
  const isTicket = !!thread?.ticket_no || /^TICKET\d+$/i.test(ticketNo || '');
  const ticketLabel = thread?.ticket_no || ticketNo;
  const extra = isTicket ? `工单 ${ticketLabel}` : undefined;

  return (
    <TraceCardShell
      loading={loading}
      items={items}
      traceabilityKeys={traceabilityKeys}
      focusCiteId={focusCiteId}
      extra={extra}
      noKeyHint={isTicket ? `${extra} · 在编排页勾选检索渠道后可溯源` : '在编排页勾选检索渠道后可溯源'}
      pendingHint={isTicket ? `${extra} · 溯源能力已开启,报告生成后可查看检索来源` : '溯源能力已开启,报告生成后可查看检索来源'}
    />
  );
}

function Centered({ children }: { children: React.ReactNode }) {
  return (
    <div style={{ height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
      {children}
    </div>
  );
}
