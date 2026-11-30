import type { WizardState, BatchDraft, ChapterDraft } from './types';
import type { KnowledgeBase, McpService, SkillItem, ModelConfig } from '../../types';
import { nextId } from './types';
import { defaultCapabilities, TRUSTED_SITE_OPTIONS } from './capabilities';

/**
 * 报告模板常量（对应 v14 原型 TPL）。
 * 后台无模板 API，模板为前端常量；kbHints/mcpHints/skillHints 是预绑定意图，
 * buildInitialState 时对后台真实资源做「精确 → 包含 → 丢弃」三级降级匹配。
 */

export interface TplChapter {
  name: string;
  desc: string;
  skillHints: string[];      // 对 SkillItem.name/description 小写包含匹配
  vars?: string[];           // fill 型填空变量（仅模板预览展示，不落 def）
}

export interface TplBatch {
  par: boolean;
  chapters: TplChapter[];
}

export interface TplMeta {
  key: string;
  type: 'fixed' | 'fill';    // fixed=大纲固定型 / fill=模板填空型
  brief: string;
  name: string;              // 默认智能体名
  desc: string;              // 默认一句话描述
  kbHints: string[];
  mcpHints: string[];
  batches: TplBatch[];
}

export const TPL_TYPE_DESC: Record<TplMeta['type'], string> = {
  fixed: '大纲固定型 · 章节大纲固定，按既定结构逐章撰写',
  fill: '模板填空型 · 模板预留填空变量，按变量填充内容',
};

export const TPL_META: TplMeta[] = [
];

/** hint → 资源名三级降级匹配：精确 → 包含（双向） → 放弃。命中多个取第一个。 */
function matchName(hint: string, names: string[]): string | undefined {
  const h = hint.toLowerCase();
  const exact = names.find((n) => n === hint);
  if (exact) return exact;
  const hit = names.find((n) => n.toLowerCase().includes(h) || h.includes(n.toLowerCase()));
  return hit;
}

/** hint 组 → 技能名：对 name+description 小写包含匹配，命中首个。 */
function matchSkill(hints: string[], skills: SkillItem[]): string | undefined {
  for (const hint of hints) {
    const h = hint.toLowerCase();
    const hit = skills.find(
      (s) => s.name.toLowerCase().includes(h) || (s.description || '').toLowerCase().includes(h)
    );
    if (hit) return hit.name;
  }
  return undefined;
}

export function blankState(): WizardState {
  return {
    startMode: 'blank',
    name: '',
    desc: '',
    batches: [{ id: nextId('b'), par: true, chapters: [] }],
    kbNames: [],
    mcpNames: [],
    cap: defaultCapabilities(),
    trustedSiteOptions: [...TRUSTED_SITE_OPTIONS],
  };
}

/** 模板起点 → 初始 WizardState。技能/知识库/MCP/模型按真实资源降级匹配，未命中留空由用户手选。 */
export function tplState(tpl: TplMeta, resources: { skills: SkillItem[]; kbs: KnowledgeBase[]; mcps: McpService[]; models: ModelConfig[] }): WizardState {
  const kbNames = tpl.kbHints
    .map((h) => matchName(h, resources.kbs.map((k) => k.name)))
    .filter((n): n is string => !!n);
  const mcpNames = tpl.mcpHints
    .map((h) => matchName(h, resources.mcps.map((m) => m.name)))
    .filter((n): n is string => !!n);
  let tplNo = 0;
  const batches: BatchDraft[] = tpl.batches.map((b) => ({
    id: nextId('b'),
    par: b.par,
    chapters: b.chapters.map((c): ChapterDraft => ({
      id: nextId('c'),
      no: ++tplNo,           // 模板章节顺序 = 报告成稿章号（与后续拖拽出的写作顺序解耦）
      name: c.name,
      desc: c.desc,
      skill: matchSkill(c.skillHints, resources.skills),
    })),
  }));
  const defaultModel = resources.models.find((m) => m.isDefault) || resources.models[0];
  return {
    startMode: 'tpl',
    templateKey: tpl.key,
    name: tpl.name,
    desc: tpl.desc,
    batches,
    kbNames,
    mcpNames,
    modelId: defaultModel?.id,
    cap: defaultCapabilities(),
    trustedSiteOptions: [...TRUSTED_SITE_OPTIONS],
  };
}
