/**
 * 设计 token — 与管理后台同源（oklch 色板）。
 * 5 个业务身份色 + 语义色，注入到 :root 作为 CSS 变量。
 */

/** 业务身份色 family → CSS 变量名 + 默认值 */
export const FAMILY_COLORS: Record<string, { var: string; fallback: string; label: string }> = {
  invest: { var: '--invest', fallback: 'oklch(0.55 0.18 255)', label: '投行' },
  credit: { var: '--credit', fallback: 'oklch(0.6 0.15 155)', label: '信贷' },
  wealth: { var: '--wealth', fallback: 'oklch(0.65 0.16 70)', label: '财富' },
  risk: { var: '--risk', fallback: 'oklch(0.58 0.2 25)', label: '风控' },
  data: { var: '--data', fallback: 'oklch(0.58 0.15 300)', label: '数据' },
};

/** family → hex（antd Tag/Badge 需要 hex） */
export const FAMILY_HEX: Record<string, string> = {
  invest: '#3b82f6',
  credit: '#10b981',
  wealth: '#f59e0b',
  risk: '#ef4444',
  data: '#a855f7',
};

/**
 * 语义化设计 token（FRC UI 优化 2026-10-08，与管理后台同源、与参阅版文档同源色板）。
 * 内联 style 用 SEM 常量，CSS 用 `var(--sem-*)`。文字色对白底对比度 ≥ 4.5:1（WCAG 2.1 AA）；
 * textQuaternary 仅用于装饰性元素，不承载信息。
 */
export const SEM = {
  textStrong: '#202A30',
  textSecondary: '#59636A',
  textTertiary: '#6E787D',
  textQuaternary: '#8A9499',
  border: '#DFE4E1',
  borderLight: '#E8ECE9',
  divider: '#EDF0ED',
  bgPage: '#FAF9F6',
  bgSubtle: '#F5F7F4',
  bgHover: '#EDF3F1',
  bandBg: '#FAF9F6',
  primary: '#176B75',
  primaryHover: '#1D7E8A',
  primaryActive: '#125A64',
  primaryTint: '#EDF3F1',
  primaryWash: 'rgba(23,107,117,.10)',
  primarySoft: 'rgba(23,107,117,.05)',
  primaryRing: 'rgba(23,107,117,.25)',
  success: '#2F7D4F',
  successDeep: '#24613C',
  successBg: '#EAF4EC',
  warning: '#8A5A08',
  warningDeep: '#6E4706',
  warningBg: '#F7F1E5',
  error: '#B42318',
  errorBg: '#FBEFED',
} as const;

/** 圆角三级：页面卡 12 / 控件 8 / 胶囊 980 */
export const RADIUS = { lg: 12, md: 8, pill: 980 } as const;

/** 字号五档（质检/评分页签可读性统一 2026-10-15）：badge 徽标/箭头 · meta 小签/时间/计数/
 *  F-id · body 正文/摘要 · strong 节标题/强调 · title 卡片头。大数字（评分 20/30）为显式
 *  特例不进档；writingKit 三卡（EventFlowCard/QaCard/RatingCard）内联 fontSize 一律引此单源。 */
export const FONT = { badge: 10.5, meta: 11, body: 12, strong: 12.5, title: 13 } as const;

/** 描边小签（已忽略/分类/机制——writingKit 最小签族；色变体用位覆盖 color，布局 margin 归用位） */
export const TAG_STYLE = {
  fontSize: FONT.badge, color: 'var(--sem-text-secondary)',
  border: '1px solid var(--sem-divider)', borderRadius: 4, padding: '0 4px',
} as const;

/** 计数 chip（组/层级/批头计数）——底色签族，与描边小签（TAG_STYLE）两族 */
export const COUNT_CHIP_STYLE = {
  fontSize: FONT.meta, fontWeight: 400, color: 'var(--sem-text-secondary)',
  background: 'var(--sem-divider)', borderRadius: 8, padding: '0 7px',
} as const;

/** 注入设计 token 到 :root */
export function injectDesignTokens() {
  const root = document.documentElement;
  Object.entries(FAMILY_COLORS).forEach(([family, conf]) => {
    root.style.setProperty(conf.var, conf.fallback);
  });
  root.style.setProperty('--radius', '0.5rem');
  root.style.setProperty('--radius-sm', '0.375rem');
  // 语义 token（与 SEM 常量一一对应）
  Object.entries(SEM).forEach(([k, v]) => {
    const name = k.replace(/[A-Z]/g, (m) => `-${m.toLowerCase()}`);
    root.style.setProperty(`--sem-${name}`, v);
  });
}
