import dayjs from 'dayjs';

/** 表格时间列统一「月-日 时:分」单行格式（FRC UI 优化 A06/A09/A13/A16 标注：替代完整 ISO 两行显示）。 */
export function fmtTime(v?: string | null): string {
  if (!v) return '—';
  const d = dayjs(v);
  return d.isValid() ? d.format('MM-DD HH:mm') : String(v);
}
