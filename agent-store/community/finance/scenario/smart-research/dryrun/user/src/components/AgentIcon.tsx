/**
 * 智能体图标 — 统一蓝色配色（不按 color_family 红绿区分）。
 * 品牌蓝底 + 首字，视觉统一。color_family 参数保留兼容但不再影响颜色。
 */
export default function AgentIcon({
  displayName,
  size = 28,
}: {
  displayName: string;
  color_family?: string;
  size?: number;
}) {
  const firstChar = (displayName || '?').slice(0, 1);
  return (
    <span
      style={{
        display: 'inline-flex',
        alignItems: 'center',
        justifyContent: 'center',
        width: size,
        height: size,
        borderRadius: 6,
        background: 'var(--sem-primary)',
        color: '#fff',
        fontSize: size * 0.5,
        fontWeight: 600,
        flexShrink: 0,
      }}
    >
      {firstChar}
    </span>
  );
}
