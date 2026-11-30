import { useEffect, useMemo, useRef, useState } from 'react';
import { Collapse, Tag, Typography } from 'antd';
import {
  ApiOutlined,
  DatabaseOutlined,
  FileTextOutlined,
  GlobalOutlined,
} from '@ant-design/icons';
import { SOURCE_META, SOURCE_ORDER, type CitationItem, type CitationSourceKind } from './contract';
import EvidenceCard from './EvidenceCard';

/**
 * 统一溯源面板(四源同构,框架级)。
 *
 * 顶部统计条(四源计数徽标)+ 按源分组 Collapse(组序固定 db→kb→web→api,
 * 组内 sectionId 数字感知排序)+ EvidenceCard 列表。focusCiteId 由正文角标
 * 跳转(openTrace)驱动:展开对应组 + 滚动定位 + 卡片高亮 2s 渐隐。
 *
 * 场景差异(工单号标识/空态文案)通过 extra/emptyState 插槽注入,面板不感知场景。
 */
const { Text } = Typography;

const SOURCE_ICONS = {
  db: DatabaseOutlined,
  kb: FileTextOutlined,
  web: GlobalOutlined,
  api: ApiOutlined,
} as const;

/** 章节号数字感知排序键:"1.10" → [1,10](字典序会排成 1.1<1.10<1.2,数字序才对)。 */
function sectionKey(s?: string): number[] | null {
  if (!s) return null;
  const parts = s.split('.').map((n) => Number(n));
  return parts.every((n) => !Number.isNaN(n)) ? parts : null;
}

function compareSection(a: CitationItem, b: CitationItem): number {
  const ka = sectionKey(a.sectionId);
  const kb = sectionKey(b.sectionId);
  if (!ka || !kb) return 0;
  const len = Math.max(ka.length, kb.length);
  for (let i = 0; i < len; i++) {
    const d = (ka[i] || 0) - (kb[i] || 0);
    if (d !== 0) return d;
  }
  return 0;
}

export default function TracePanel({
  items,
  loading,
  focusCiteId,
  onLocate,
  emptyState,
  extra,
  skeleton,
}: {
  items: CitationItem[];
  loading?: boolean;
  focusCiteId?: string | null;
  /** 「定位报告」回调(有才显示该操作;当前各场景报告中报告侧定位未通,暂可不给) */
  onLocate?: (citeId: string) => void;
  /** 全空时的场景空态(如 EDD 区分「未勾选/报告未生成」) */
  emptyState?: React.ReactNode;
  /** 统计条右侧场景标识(如「工单 TICKET001」) */
  extra?: React.ReactNode;
  /** loading 时的场景骨架(缺省用通用灰块) */
  skeleton?: React.ReactNode;
}) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [openKeys, setOpenKeys] = useState<string[]>([]);

  const groups = useMemo(() => {
    const bySource = new Map<CitationSourceKind, CitationItem[]>();
    for (const it of items) {
      const list = bySource.get(it.source);
      if (list) list.push(it);
      else bySource.set(it.source, [it]);
    }
    // 组内:全部带 sectionId 时按章节号排序(DB 源对齐报告结构);否则保持数据序
    for (const list of bySource.values()) {
      if (list.length > 1 && list.every((it) => it.sectionId)) {
        list.sort(compareSection);
      }
    }
    return SOURCE_ORDER.filter((s) => bySource.has(s)).map(
      (s) => [s, bySource.get(s) as CitationItem[]] as const,
    );
  }, [items]);

  // 默认展开第一组;分组变化(切换会话)时重置
  useEffect(() => {
    setOpenKeys(groups.length > 0 ? [groups[0][0]] : []);
  }, [groups]);

  // 定位:展开 focus 组 + 滚动到卡片(高亮渐隐在 EvidenceCard 内部)。
  // 依赖含 loading/items:溯源卡条件挂载 → 每次从正文点入都重挂载重拉数据,首帧 DOM 无
  // [data-cite-id] 节点,单次 120ms 定时器会永远落空(数据到达后 deps 不变、effect 不重跑)
  // → 改轮询至命中(120ms×25≈3s 上限);已命中过的 citeId 不重复滚(防 items 刷新重定位)。
  const scrolledRef = useRef<string | null>(null);
  const focusedSource = focusCiteId ? (focusCiteId.split(':')[0] as CitationSourceKind) : null;
  useEffect(() => {
    if (!focusCiteId) return;
    if (focusedSource) {
      setOpenKeys((keys) => (keys.includes(focusedSource) ? keys : [...keys, focusedSource]));
    }
    if (scrolledRef.current === focusCiteId) return;
    let tries = 0;
    let timer: ReturnType<typeof setTimeout>;
    const tryLocate = () => {
      const node = containerRef.current?.querySelector(
        `[data-cite-id="${CSS.escape(focusCiteId)}"]`,
      );
      if (node) {
        scrolledRef.current = focusCiteId;
        node.scrollIntoView({ behavior: 'smooth', block: 'center' });
        return;
      }
      if (++tries <= 25) timer = setTimeout(tryLocate, 120);
    };
    timer = setTimeout(tryLocate, 120);
    return () => clearTimeout(timer);
  }, [focusCiteId, focusedSource, loading, items]);

  if (loading) {
    return (
      <div style={{ height: '100%', overflowY: 'auto', padding: 12 }} aria-busy="true">
        {skeleton ?? (
          <>
            {[0, 1, 2].map((i) => (
              <div
                key={i}
                style={{
                  height: 64,
                  borderRadius: 6,
                  background: 'var(--sem-divider)',
                  marginBottom: 8,
                  animation: 'trace-pulse 1.4s ease-in-out infinite',
                  animationDelay: `${i * 0.15}s`,
                }}
              />
            ))}
            <style>{`@keyframes trace-pulse { 0%,100% { opacity: .55 } 50% { opacity: 1 } }`}</style>
          </>
        )}
      </div>
    );
  }

  if (items.length === 0) {
    return <div style={{ height: '100%' }}>{emptyState}</div>;
  }

  return (
    <div ref={containerRef} style={{ height: '100%', overflowY: 'auto', padding: 12 }}>
      {/* 统计条:四源计数徽标 */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', marginBottom: 4 }}>
        {groups.map(([source, list]) => {
          const Icon = SOURCE_ICONS[source];
          return (
            <Tag key={source} color={SOURCE_META[source].color} icon={Icon ? <Icon /> : undefined} style={{ marginRight: 0 }}>
              {`${SOURCE_META[source].label} ${list.length}`}
            </Tag>
          );
        })}
        {extra && <span style={{ marginLeft: 'auto' }}>{extra}</span>}
      </div>

      {/* 按源分组 */}
      <Collapse
        ghost
        size="small"
        activeKey={openKeys}
        onChange={(keys) => setOpenKeys(Array.isArray(keys) ? keys : [keys])}
        items={groups.map(([source, list]) => {
          const meta = SOURCE_META[source];
          const Icon = SOURCE_ICONS[source];
          return {
            key: source,
            label: (
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <Text strong style={{ fontSize: 13 }}>
                  {meta.label}
                </Text>
                <Tag style={{ fontSize: 11, marginRight: 0 }}>{`${list.length} 条`}</Tag>
              </div>
            ),
            children: (
              <div>
                {list.map((it) => (
                  <EvidenceCard
                    key={it.citeId}
                    item={it}
                    focused={focusCiteId === it.citeId}
                    onLocate={onLocate}
                  />
                ))}
              </div>
            ),
          };
        })}
      />
    </div>
  );
}
