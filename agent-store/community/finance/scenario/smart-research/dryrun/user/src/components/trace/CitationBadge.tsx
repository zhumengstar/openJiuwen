import { Tooltip } from 'antd';
import {
  ApiOutlined,
  DatabaseOutlined,
  FileTextOutlined,
  GlobalOutlined,
  LinkOutlined,
} from '@ant-design/icons';
import { parseCiteId, SOURCE_META, type CitationSourceKind } from './contract';

const SOURCE_ICONS: Record<CitationSourceKind, typeof DatabaseOutlined> = {
  db: DatabaseOutlined,
  kb: FileTextOutlined,
  web: GlobalOutlined,
  api: ApiOutlined,
};

/** 占位角标(「点不开的溯源」)的中性灰视觉:与四源角标同形,但无色相强调 */
const PLACEHOLDER_META = { label: '溯源', color: 'default', hex: 'var(--sem-text-tertiary)', bg: 'var(--sem-divider)' };

/**
 * 正文行内溯源角标(四源同构,统一交互规范:角标 → 证据卡)。
 *
 * 视觉:上标小胶囊,源色底 + 源图标,hover Tooltip 显示来源标签(label,来源注记
 * 回填时传注记原文)或 citeId,点击回调 onOpen(citeId)(由场景接 openTrace →
 * 溯源页签定位)。四源差异只在颜色/图标,交互完全一致——用户心智:「正文小标 = 可溯源」。
 *
 * 占位角标(placeholder,2026-09-23 用户定案「点不开的溯源」):溯源池拉取失败/为空
 * 时来源注记不裸显也不 hide——渲染成中性灰小胶囊,无合法 citeId,**不可点击**
 * (cursor 默认,onClick 不触发),hover 明示来源名 + 「溯源数据暂不可用」
 * (hover 文案非正文文字)。数据恢复后由 matchInline 换回真角标。
 */
export default function CitationBadge({
  citeId,
  label,
  preview,
  placeholder,
  href,
  onOpen,
}: {
  citeId: string;
  /** hover 展示的来源标签(如注记原文「示例网」);缺省显示 citeId */
  label?: string;
  /** hover 第二行:溯源记录内容摘要(缺省不显示) */
  preview?: string;
  /** true:占位角标——无合法 citeId 的中性灰不可点胶囊(池失败/为空时) */
  placeholder?: boolean;
  /** 外链角标(2026-10-08):注记自带 URL 但池未命中时降级——点击直接开原文,不走溯源卡。
   *  citeId 为空;视觉同 web 源角标(青色地球)。 */
  href?: string;
  onOpen?: (citeId: string) => void;
}) {
  const parsed = placeholder ? null : parseCiteId(citeId);
  if (!parsed && !placeholder && !href) return null;
  const meta = placeholder ? PLACEHOLDER_META : parsed ? SOURCE_META[parsed.source] : SOURCE_META.web;
  const Icon = placeholder ? LinkOutlined : parsed ? SOURCE_ICONS[parsed.source] : SOURCE_ICONS.web;
  const title = placeholder ? (
    <div style={{ maxWidth: 340 }}>
      <div>{label ? label : '溯源'}</div>
      <div style={{ marginTop: 4, fontSize: 11, opacity: 0.85, lineHeight: 1.5 }}>溯源数据暂不可用</div>
    </div>
  ) : href ? (
    <div style={{ maxWidth: 340 }}>
      <div>{label || href}</div>
      <div style={{ marginTop: 4, fontSize: 11, opacity: 0.85, lineHeight: 1.5 }}>网页原文 · 点击打开</div>
    </div>
  ) : (
    <div style={{ maxWidth: 340 }}>
      <div>{label ? `${label} · ${meta.label}溯源` : `${meta.label}溯源 · ${citeId}`}</div>
      {preview ? (
        <div style={{ marginTop: 4, fontSize: 11, opacity: 0.85, lineHeight: 1.5 }}>{preview}</div>
      ) : null}
    </div>
  );
  return (
    <Tooltip title={title} mouseEnterDelay={0.15}>
      <sup>
        <button
          type="button"
          aria-label={href ? `打开原文:${label || href}` : placeholder ? `溯源:${label || '数据暂不可用'}` : `溯源:${meta.label}`}
          onClick={(e) => {
            e.preventDefault();
            e.stopPropagation();
            if (href) {
              window.open(href, '_blank', 'noopener,noreferrer');
              return;
            }
            if (!placeholder) onOpen?.(citeId);
          }}
          style={{
            border: 'none',
            cursor: placeholder ? 'default' : 'pointer',
            padding: '0 3px',
            margin: '0 2px',
            height: 14,
            borderRadius: 7,
            // 轻描边:密集表格里小胶囊易淹没(6.24 角标沉在 930 字单元格行尾的实测教训)
            boxShadow: `0 0 0 1px ${meta.hex}26`,
            background: meta.bg,
            color: meta.hex,
            fontSize: 10,
            lineHeight: '14px',
            display: 'inline-flex',
            alignItems: 'center',
            verticalAlign: 'middle',
            transition: 'background 0.2s ease',
          }}
          onMouseEnter={(e) => {
            e.currentTarget.style.background = meta.hex;
            e.currentTarget.style.color = '#fff';
          }}
          onMouseLeave={(e) => {
            e.currentTarget.style.background = meta.bg;
            e.currentTarget.style.color = meta.hex;
          }}
        >
          {Icon ? <Icon style={{ fontSize: 9 }} /> : null}
        </button>
      </sup>
    </Tooltip>
  );
}
