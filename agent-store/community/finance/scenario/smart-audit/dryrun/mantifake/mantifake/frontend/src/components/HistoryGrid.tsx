import { useState } from 'react';
import type { HistoryRecord } from '../types';

interface HistoryGridProps {
  history: HistoryRecord[];
  loading?: boolean;
  onSelect: (groupId: string, records: HistoryRecord[]) => void;
  onDelete?: (groupId: string) => void;
  onLoadAll?: () => void;
}

// 从 final_business_verdict 推断篡改/非篡改
function isTampered(fbv: any): boolean {
  if (!fbv) return false;
  if (typeof fbv === 'string') {
    return fbv === 'fake' || fbv === 'tampered';
  }
  const level = fbv.risk_level;
  return level === 'high' || level === 'medium';
}

export function HistoryGrid({ history, loading, onSelect, onDelete, onLoadAll }: HistoryGridProps) {
  const [currentPage, setCurrentPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);

  if (loading && (!history || history.length === 0)) {
    return (
      <div className="history-section">
        <h3 className="section-title">
          检测历史 <span>...</span>
        </h3>
        <div className="empty-state">
          <p style={{ color: 'var(--text-muted)' }}>正在加载历史记录...</p>
        </div>
      </div>
    );
  }

  if (!history || history.length === 0) {
    return (
      <div className="history-section">
        <h3 className="section-title">
          检测历史 <span>(0)</span>
        </h3>
        <div className="empty-state">
          <p style={{ color: 'var(--text-muted)' }}>还没有检测记录</p>
        </div>
      </div>
    );
  }

  // Group history by batch_id
  const groupedHistoryMap = new Map<string, HistoryRecord[]>();
  history.forEach(record => {
    const groupId = record.batch_id || record.id || Math.random().toString();
    if (!groupedHistoryMap.has(groupId)) {
      groupedHistoryMap.set(groupId, []);
    }
    groupedHistoryMap.get(groupId)!.push(record);
  });
  const groupedHistoryList = Array.from(groupedHistoryMap.values());

  const totalPages = Math.max(1, Math.ceil(groupedHistoryList.length / pageSize));
  const safePage = Math.min(currentPage, totalPages);
  const startIdx = (safePage - 1) * pageSize;
  const currentHistoryGroups = groupedHistoryList.slice(startIdx, startIdx + pageSize);

  // 数据量达到缓存上限（200）→ 可能还有更老记录被截断，显示"查看全部"入口
  const reachedCacheLimit = history.length >= 200;

  // 窗口化分页器：最多显示 7 个页码按钮，避免溢出
  const maxVisible = 7;
  let startPage = Math.max(1, safePage - Math.floor(maxVisible / 2));
  let endPage = startPage + maxVisible - 1;
  if (endPage > totalPages) {
    endPage = totalPages;
    startPage = Math.max(1, endPage - maxVisible + 1);
  }
  const pageButtons: number[] = [];
  for (let i = startPage; i <= endPage; i++) pageButtons.push(i);

  const formatDate = (ts: any) => {
    if (!ts) return '—';
    const d = typeof ts === 'number' ? new Date(ts) : new Date(ts);
    if (isNaN(d.getTime())) return '—';
    return d.toLocaleString('zh-CN', { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });
  };

  return (
    <div className="history-section">
      <h3 className="section-title">
        检测历史 <span>({history.length})</span>
        {loading && <span style={{ fontSize: '12px', color: 'var(--text-muted)', fontWeight: 'normal', marginLeft: '8px' }}>刷新中...</span>}
      </h3>

      <div style={{
        border: '1px solid var(--border)',
        borderRadius: '8px',
        overflow: 'hidden',
        background: 'var(--bg-card)',
      }}>
        {/* 表头 */}
        <div style={{
          display: 'grid',
          gridTemplateColumns: '60px 1.5fr 1fr 80px 1.4fr 90px 140px 50px',
          gap: '12px',
          padding: '10px 14px',
          background: 'var(--bg-secondary)',
          fontSize: '12px',
          fontWeight: 600,
          color: 'var(--text-muted)',
          borderBottom: '1px solid var(--border)',
        }}>
          <span>缩略图</span>
          <span>文件名</span>
          <span>场景</span>
          <span>判定模式</span>
          <span>时间</span>
          <span>耗时</span>
          <span>结论</span>
          <span></span>
        </div>

        {/* 行 */}
        {currentHistoryGroups.map((group) => {
          const mainRecord = group[0];
          const hasMultiple = group.length > 1;
          const mainImage = mainRecord.image_url || '';
          const groupId = mainRecord.batch_id || mainRecord.id || '';
          const totalElapsedMs = group.reduce((sum, r) => sum + (r.elapsed_ms || 0), 0);
          const scenarioName = mainRecord.scenario || mainRecord.scenario_name || mainRecord.scenario_id || '未指定';
          const judgementMode = mainRecord.judgement_mode === 'serial' ? '串行' : (mainRecord.judgement_mode === 'parallel' ? '并行' : '—');
          const tamperedCount = group.filter(r => isTampered(r.final_business_verdict)).length;
          const safeCount = group.length - tamperedCount;
          let verdictLabel: string;
          let verdictColor: string;
          if (hasMultiple) {
            verdictLabel = `${tamperedCount}篡改 / ${safeCount}非篡改`;
            verdictColor = tamperedCount > 0 ? 'var(--red)' : 'var(--green)';
          } else {
            const tampered = isTampered(mainRecord.final_business_verdict);
            verdictLabel = tampered ? '篡改' : '非篡改';
            verdictColor = tampered ? 'var(--red)' : 'var(--green)';
          }

          const filename = hasMultiple ? `批量检测 (${group.length}张)` : (mainRecord.original_filename || mainRecord.filename || '—');

          return (
            <div
              key={groupId}
              className="history-row"
              onClick={() => onSelect(groupId, group)}
              style={{
                display: 'grid',
                gridTemplateColumns: '60px 1.5fr 1fr 80px 1.4fr 90px 140px 50px',
                gap: '12px',
                padding: '8px 14px',
                alignItems: 'center',
                cursor: 'pointer',
                borderBottom: '1px solid var(--border)',
                fontSize: '13px',
                color: 'var(--text-primary)',
                transition: 'background 0.1s',
              }}
              onMouseEnter={(e) => { e.currentTarget.style.background = 'var(--bg-secondary)'; }}
              onMouseLeave={(e) => { e.currentTarget.style.background = 'transparent'; }}
            >
              {/* 缩略图 */}
              <div style={{ position: 'relative', width: '48px', height: '48px', borderRadius: '4px', overflow: 'hidden', background: 'var(--bg-secondary)' }}>
                <img
                  src={mainImage}
                  alt=""
                  style={{ width: '100%', height: '100%', objectFit: 'cover' }}
                  onError={(e) => { (e.target as HTMLImageElement).src = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7'; }}
                />
                {hasMultiple && (
                  <span style={{ position: 'absolute', top: '2px', right: '2px', background: 'var(--accent)', color: 'white', fontSize: '9px', padding: '1px 4px', borderRadius: '6px', fontWeight: 700 }}>
                    +{group.length}
                  </span>
                )}
              </div>

              {/* 文件名 */}
              <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }} title={filename}>
                {filename}
              </span>

              {/* 场景 */}
              <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', color: 'var(--text-muted)' }} title={scenarioName}>
                {scenarioName}
              </span>

              {/* 判定模式 */}
              <span style={{ color: 'var(--text-muted)' }}>{judgementMode}</span>

              {/* 时间 */}
              <span style={{ color: 'var(--text-muted)', fontSize: '12px' }}>{formatDate(mainRecord.timestamp)}</span>

              {/* 耗时 */}
              <span style={{ color: 'var(--text-muted)' }}>{totalElapsedMs ? `${(totalElapsedMs / 1000).toFixed(1)}s` : '—'}</span>

              {/* 结论 */}
              <span style={{ color: verdictColor, fontWeight: 600 }}>{verdictLabel}</span>

              {/* 删除按钮 */}
              <span style={{ display: 'flex', justifyContent: 'flex-end' }}>
                {onDelete && (
                  <button
                    onClick={(e) => {
                      e.stopPropagation();
                      onDelete(groupId);
                    }}
                    title="删除记录"
                    style={{
                      background: 'transparent',
                      color: 'var(--text-muted)',
                      border: 'none',
                      cursor: 'pointer',
                      fontSize: '13px',
                      padding: '4px 8px',
                      borderRadius: '4px',
                    }}
                    onMouseEnter={(e) => { e.currentTarget.style.color = 'var(--red)'; }}
                    onMouseLeave={(e) => { e.currentTarget.style.color = 'var(--text-muted)'; }}
                  >
                    删除
                  </button>
                )}
              </span>
            </div>
          );
        })}
      </div>

      {/* 分页器：窗口化避免溢出 */}
      <div style={{
        display: 'flex',
        justifyContent: 'center',
        alignItems: 'center',
        gap: '6px',
        marginTop: '16px',
        flexWrap: 'nowrap',
        maxWidth: '100%',
        overflowX: 'auto',
        padding: '4px 0',
      }}>
        <select
          value={pageSize}
          onChange={(e) => {
            setPageSize(Number(e.target.value));
            setCurrentPage(1);
          }}
          style={{ padding: '4px 6px', borderRadius: '4px', border: '1px solid var(--border)', background: 'var(--bg-card)', color: 'var(--text-primary)', fontSize: '12px', cursor: 'pointer', flexShrink: 0 }}
        >
          <option value={20}>20 条/页</option>
          <option value={50}>50 条/页</option>
          <option value={100}>100 条/页</option>
        </select>

        <button
          className="btn btn-ghost"
          disabled={safePage === 1}
          onClick={() => setCurrentPage(p => Math.max(1, p - 1))}
          style={{ padding: '4px 10px', fontSize: '12px', flexShrink: 0 }}
        >
          上一页
        </button>

        {startPage > 1 && (
          <>
            <button
              className="btn btn-ghost"
              onClick={() => setCurrentPage(1)}
              style={{ padding: '4px 10px', fontSize: '12px', minWidth: '32px', flexShrink: 0 }}
            >
              1
            </button>
            {startPage > 2 && <span style={{ color: 'var(--text-muted)', fontSize: '12px', flexShrink: 0 }}>…</span>}
          </>
        )}

        {pageButtons.map(pageNum => (
          <button
            key={pageNum}
            className="btn btn-ghost"
            onClick={() => setCurrentPage(pageNum)}
            style={{
              padding: '4px 10px',
              fontSize: '12px',
              minWidth: '32px',
              background: safePage === pageNum ? 'var(--accent)' : 'transparent',
              color: safePage === pageNum ? 'white' : 'var(--text-primary)',
              border: safePage === pageNum ? 'none' : '1px solid var(--border)',
              borderRadius: '4px',
              flexShrink: 0,
            }}
          >
            {pageNum}
          </button>
        ))}

        {endPage < totalPages && (
          <>
            {endPage < totalPages - 1 && <span style={{ color: 'var(--text-muted)', fontSize: '12px', flexShrink: 0 }}>…</span>}
            <button
              className="btn btn-ghost"
              onClick={() => setCurrentPage(totalPages)}
              style={{ padding: '4px 10px', fontSize: '12px', minWidth: '32px', flexShrink: 0 }}
            >
              {totalPages}
            </button>
          </>
        )}

        <button
          className="btn btn-ghost"
          disabled={safePage === totalPages}
          onClick={() => setCurrentPage(p => Math.min(totalPages, p + 1))}
          style={{ padding: '4px 10px', fontSize: '12px', flexShrink: 0 }}
        >
          下一页
        </button>

        <span style={{ color: 'var(--text-muted)', fontSize: '12px', flexShrink: 0, marginLeft: '4px' }}>
          {safePage}/{totalPages}
        </span>

        {reachedCacheLimit && onLoadAll && (
          <button
            className="btn btn-ghost"
            onClick={onLoadAll}
            title="加载磁盘上的全部历史记录（可能需要数秒）"
            style={{ padding: '4px 10px', fontSize: '12px', flexShrink: 0, marginLeft: '8px' }}
          >
            查看全部历史
          </button>
        )}
      </div>
    </div>
  );
}
