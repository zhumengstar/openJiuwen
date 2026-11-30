import { useEffect, useState } from 'react';
import { Button, Tag, Typography } from 'antd';
import {
  AimOutlined,
  ApiOutlined,
  CopyOutlined,
  DatabaseOutlined,
  FileTextOutlined,
  GlobalOutlined,
} from '@ant-design/icons';
import { parseCiteId, SOURCE_META, type CitationItem } from './contract';

/**
 * 统一证据卡(四源同构,溯源页签基本单元)。
 *
 * 骨架固定:头(源徽标 + citeId 缩略 + 时间)/ 体(源插槽)/ 尾(操作区)。
 * 四源差异只存在于"体"插槽(plan「统一交互规范」)。focused 时蓝框选中态常驻
 * (2s 强调脉冲渐入稳态),由 TracePanel 的 focusCiteId 定位联动触发(Task 8)。
 */
const { Text } = Typography;

const SOURCE_ICONS = {
  db: DatabaseOutlined,
  kb: FileTextOutlined,
  web: GlobalOutlined,
  api: ApiOutlined,
} as const;

function fmtTime(item: CitationItem): string {
  const t = item.createdAt || item.fetchedAt || '';
  // ISO 长串(2026-09-07T02:22:15.328…) → 「09-07 02:22」短格式,完整时间戳无阅读价值
  return /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(t) ? t.slice(5, 16).replace('T', ' ') : t;
}

/**
 * web 摘要瘦身(仅展示层,存量已落库数据不动):剥掉老 MCP 结果包装壳
 * ({result={content=[{text=…}}]}),压平换行,截一句话——卡片只要"这是哪篇"的辨识度,
 * 全文可点「打开网页 ↗」看。
 */
function briefSnippet(s: string): string {
  let t = s || '';
  const wrapped = t.match(/^\{result=\{content=\[\{text=/);
  if (wrapped) {
    t = t.slice(wrapped[0].length).replace(/\}\}+\]*\}?$/, '');
  }
  t = t.replace(/\s+/g, ' ').trim();
  return t.length > 64 ? `${t.slice(0, 64)}…` : t;
}

function briefCiteId(citeId: string): string {
  return citeId.length > 26 ? `${citeId.slice(0, 26)}…` : citeId;
}

/** 体插槽:DB —— 表.列 + 行值 + 定位要素。 */
function DbBody({ item }: { item: CitationItem }) {
  return (
    <div>
      <div style={{ fontSize: 13, marginBottom: 4 }}>
        <Text strong>值:</Text>
        <Text>{item.snippet || '(空)'}</Text>
      </div>
      <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>
        {`${item.table || '?'}.${item.column || '?'}`}
        {item.ticketNo ? ` · 工单 ${item.ticketNo}` : ''}
        {item.sectionId ? ` · 栏位 ${item.sectionId}` : ''}
      </div>
    </div>
  );
}

/** 体插槽:KB —— 文档定位 + chunk 原文。 */
function KbBody({ item }: { item: CitationItem }) {
  return (
    <div>
      {(item.docName || item.breadcrumb) && (
        <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>
          {[item.docName, item.breadcrumb, item.page != null ? `P${item.page}` : '']
            .filter(Boolean)
            .join(' · ')}
        </div>
      )}
      <div
        style={{
          fontSize: 12,
          color: 'var(--sem-text-strong)',
          borderLeft: '3px solid var(--sem-border)',
          paddingLeft: 8,
          lineHeight: 1.7,
          wordBreak: 'break-word',
        }}
      >
        {item.snippet}
      </div>
    </div>
  );
}

/** 体插槽:WEB —— 标题 + 域名 + 一句话摘要(外链在尾部操作区)。 */
function WebBody({ item }: { item: CitationItem }) {
  return (
    <div>
      {item.title && (
        <div style={{ fontSize: 13, marginBottom: 2 }}>
          <Text strong>{item.title}</Text>
        </div>
      )}
      {item.domain && <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)', marginBottom: 4 }}>{item.domain}</div>}
      <div style={{ fontSize: 12, color: 'var(--sem-text-strong)', lineHeight: 1.7, wordBreak: 'break-word' }}>
        {briefSnippet(item.snippet)}
      </div>
    </div>
  );
}

/** 体插槽:API —— method+endpoint + 状态/耗时 + 请求/响应摘要。 */
function ApiBody({ item }: { item: CitationItem }) {
  return (
    <div style={{ fontSize: 12, lineHeight: 1.8 }}>
      <div>
        <Text strong>{`${item.method || 'GET'} ${item.endpoint || '?'}`}</Text>
        {item.status != null && (
          <Text type="secondary" style={{ marginLeft: 8 }}>
            {item.status}
            {item.durationMs != null ? ` · ${item.durationMs}ms` : ''}
          </Text>
        )}
      </div>
      {item.reqDigest && (
        <div style={{ color: 'var(--sem-text-secondary)', wordBreak: 'break-all' }}>请求:{item.reqDigest}</div>
      )}
      {item.respDigest && (
        <div style={{ color: 'var(--sem-text-secondary)', wordBreak: 'break-all' }}>响应:{item.respDigest}</div>
      )}
      <div style={{ color: 'var(--sem-text-strong)', wordBreak: 'break-word' }}>{item.snippet}</div>
    </div>
  );
}

const BODY_BY_SOURCE = { db: DbBody, kb: KbBody, web: WebBody, api: ApiBody } as const;

export default function EvidenceCard({
  item,
  focused,
  onLocate,
}: {
  item: CitationItem;
  focused?: boolean;
  onLocate?: (citeId: string) => void;
}) {
  const meta = SOURCE_META[item.source] || { label: item.source, color: 'default' };
  const Icon = SOURCE_ICONS[item.source];
  const Body = BODY_BY_SOURCE[item.source];
  const parsed = parseCiteId(item.citeId);
  const [flash, setFlash] = useState(false);

  useEffect(() => {
    if (!focused) return;
    setFlash(true);
    const t = setTimeout(() => setFlash(false), 2000);
    return () => clearTimeout(t);
  }, [focused]);

  const time = fmtTime(item);

  // 选中态持续保留(focused 期间蓝框+浅蓝底常驻,跳转定位后"选择框"不消失——
  // 卡片多且像,渐隐后无法辨认定位的是哪条);flash 只做 2s 到场强调脉冲
  const lit = focused || flash;

  return (
    <div
      data-cite-id={item.citeId}
      style={{
        border: `1px solid ${lit ? 'var(--sem-primary)' : 'var(--sem-divider)'}`,
        borderRadius: 6,
        padding: '10px 12px',
        marginBottom: 8,
        background: flash ? 'var(--sem-primary-tint)' : focused ? 'var(--sem-primary-soft)' : 'var(--sem-band-bg)',
        transition: 'background 1.2s ease, border-color 0.3s ease',
      }}
    >
      {/* 头:源徽标 + citeId + 时间 */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 6 }}>
        <Tag color={meta.color} icon={Icon ? <Icon /> : undefined} style={{ marginRight: 0 }}>
          {meta.label}
        </Tag>
        <Text type="secondary" style={{ fontSize: 11, fontFamily: 'monospace' }}>
          {briefCiteId(item.citeId)}
        </Text>
        {time && (
          <Text type="secondary" style={{ fontSize: 11, marginLeft: 'auto' }}>
            {time}
          </Text>
        )}
      </div>

      {/* 体:源插槽 */}
      {Body ? <Body item={item} /> : <Text type="secondary">{item.snippet}</Text>}

      {/* 尾:操作区(有回调/有链接才显示,避免空操作行) */}
      {(onLocate || item.link || parsed) && (
        <div style={{ display: 'flex', gap: 4, marginTop: 8, alignItems: 'center' }}>
          {onLocate && (
            <Button
              size="small"
              type="link"
              icon={<AimOutlined />}
              onClick={() => onLocate(item.citeId)}
              style={{ padding: '0 4px', fontSize: 12 }}
            >
              定位报告
            </Button>
          )}
          {item.link && (
            <a href={item.link} target="_blank" rel="noreferrer" style={{ fontSize: 12 }}>
              打开网页 ↗
            </a>
          )}
          <Button
            size="small"
            type="text"
            icon={<CopyOutlined />}
            onClick={() => navigator.clipboard?.writeText(item.citeId)}
            style={{ marginLeft: 'auto', fontSize: 11, color: 'var(--sem-text-secondary)' }}
            aria-label="复制溯源 ID"
          />
        </div>
      )}
    </div>
  );
}
