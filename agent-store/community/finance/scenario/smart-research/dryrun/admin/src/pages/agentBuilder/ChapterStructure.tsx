import { Tag } from 'antd';
import type { SkillItem } from '../../types';
import type { WizardState } from './types';

/**
 * 章节结构扁平列表：章节编号 + 章节名 + 绑定技能——编号 = 章节编号（报告成稿章号，发布后运行时同源），
 * 按编号升序展示，与写作顺序解耦（写作顺序由「写作顺序」流程图/编排批次承担）。
 * 无 no 的旧状态回退按展平写作顺序（与旧行为一致）。
 * 实时预览与发布确认页共用，保证两处展示一致。
 * 技能 Tag 显示中文名（skillNameCn），技能不在列表中时回退英文名（运行时标识）。
 */

export default function ChapterStructure({ state, skills }: { state: WizardState; skills?: SkillItem[] }) {
  const flat = state.batches.flatMap((b) => b.chapters);
  // 按章节编号升序 = 报告目录顺序；编号与写作顺序已解耦
  const chapters = [...flat].sort((a, b) => (a.no ?? Number.MAX_SAFE_INTEGER) - (b.no ?? Number.MAX_SAFE_INTEGER));

  if (chapters.length === 0) {
    return <div style={{ fontSize: 12, color: 'var(--sem-text-tertiary)' }}>尚未添加章节</div>;
  }

  return (
    <div>
      {chapters.map((c, i) => {
        const bound = skills?.find((s) => s.name === c.skill);
        return (
          <div key={c.id} style={{
            display: 'flex', gap: 6, alignItems: 'center', padding: '4px 8px',
            background: '#fbfbfd', borderRadius: 6, marginBottom: 3,
          }}>
            <span style={{ fontSize: 11.5, color: 'var(--sem-text-tertiary)', flexShrink: 0 }}>第{c.no ?? i + 1}章</span>
            <span style={{ fontSize: 12.5, fontWeight: 500, flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
              {c.name || '未命名章节'}
            </span>
            {c.skill
              ? <Tag color="blue" style={{ marginInlineEnd: 0, fontSize: 11, lineHeight: '16px', paddingInline: 5, flexShrink: 0 }}>{bound?.skillNameCn || c.skill}</Tag>
              : <Tag color="red" style={{ marginInlineEnd: 0, fontSize: 11, lineHeight: '16px', paddingInline: 5, flexShrink: 0 }}>未绑技能</Tag>}
          </div>
        );
      })}
    </div>
  );
}
