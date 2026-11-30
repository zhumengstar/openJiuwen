import { Tag, Typography } from 'antd';
import { FileSearchOutlined } from '@ant-design/icons';
import TracePanel from './TracePanel';
import type { CitationItem } from './contract';
import { TRACE_KEY_LABELS } from './backendSources';

/**
 * 溯源页签场景薄壳(EDD/IVR 共用,样式统一任务收编)。
 *
 * 收敛两份漂移的 TraceCard 场景包装:统一空态二义性拆分——
 *   无任何勾选 key → 「未在编排页勾选溯源能力」(门控未开) + noKeyHint
 *   有勾选 key 但无记录 → 「报告生成后可溯源」(门控已开,数据未落) + pendingHint + 已勾源标签
 * 分组/定位/统计条全部委托 TracePanel,场景差异只通过 hint/extra 文案注入。
 */
const { Text } = Typography;

function Centered({ children }: { children: React.ReactNode }) {
  return (
    <div style={{ height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
      {children}
    </div>
  );
}

export default function TraceCardShell({
  loading,
  items,
  traceabilityKeys,
  focusCiteId,
  hasFetched = true,
  extra,
  noKeyHint,
  pendingHint,
}: {
  loading: boolean;
  items: CitationItem[];
  traceabilityKeys: string[];
  focusCiteId?: string | null;
  /** 首拉是否完成(EDD 传 useEddCitations.hasFetched;缺省 true 兼容旧调用方)。
   *  false=请求在途:按 loading 渲染骨架,防止首帧 keys=0 被误判成「未勾选溯源能力」 */
  hasFetched?: boolean;
  /** 统计条右侧场景标识(如「工单 TICKET001」「会话 xxxxxxxx」) */
  extra?: React.ReactNode;
  /** 「未勾选」空态的副行(如「工单 TICKET001 · 勾选检索渠道后可溯源」) */
  noKeyHint?: string;
  /** 「待数据」空态的副行(如「溯源能力已开启 · 联网检索结果生成期间自动落库」) */
  pendingHint?: string;
}) {
  // 已勾选的溯源源标签(编排页勾选可见区分)
  const keyTags = traceabilityKeys.length > 0 && (
    <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap', justifyContent: 'center', marginTop: 8 }}>
      {traceabilityKeys.map((k) => (
        <Tag key={k} style={{ fontSize: 11 }}>{TRACE_KEY_LABELS[k] || k}</Tag>
      ))}
    </div>
  );

  // 空态二义性拆分:任何溯源 key 未勾 vs 已勾但报告未落数据
  let emptyState: React.ReactNode;
  if (traceabilityKeys.length === 0) {
    emptyState = (
      <Centered>
        <div style={{ textAlign: 'center', color: 'var(--sem-text-secondary)' }}>
          <FileSearchOutlined style={{ fontSize: 24, marginBottom: 8 }} />
          <div>未在编排页勾选溯源能力</div>
          {noKeyHint && <div style={{ fontSize: 12, marginTop: 4 }}>{noKeyHint}</div>}
        </div>
      </Centered>
    );
  } else if (items.length === 0) {
    emptyState = (
      <Centered>
        <div style={{ textAlign: 'center', color: 'var(--sem-text-secondary)' }}>
          <FileSearchOutlined style={{ fontSize: 24, marginBottom: 8 }} />
          <div>报告生成后可溯源</div>
          {pendingHint && <div style={{ fontSize: 12, marginTop: 4 }}>{pendingHint}</div>}
          {keyTags}
        </div>
      </Centered>
    );
  }

  return (
    <TracePanel
      items={items}
      loading={loading || !hasFetched}
      focusCiteId={focusCiteId}
      emptyState={emptyState}
      extra={extra}
    />
  );
}
