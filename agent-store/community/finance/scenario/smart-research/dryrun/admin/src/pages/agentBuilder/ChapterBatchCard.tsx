import { useState } from 'react';
import type { DragEvent } from 'react';
import { Button, Input, InputNumber, Popconfirm, Popover, Select, Tag, Tooltip } from 'antd';
import { DeleteOutlined, HolderOutlined, PlusOutlined } from '@ant-design/icons';
import type { BatchDraft, ChapterDraft } from './types';
import type { BatchOps } from './useBatchOps';
import { SEM, RADIUS } from '../../design-tokens';
import type { SkillItem } from '../../types';

/**
 * 卡片② · 章节与批次编排（行内直接编辑版，由画布工作台重构而来）：
 * 批次分组卡片纵向排布 = 写作顺序；每章节一行，行内直接编辑 章名 + 技能下拉，
 * 无需「点选节点 → 右面板编辑」的二次跳转。
 * - 拖拽：批次头手柄排序、章节手柄批内排序/跨批次移动（蓝色插入线定位）——HTML5 原生拖拽，逻辑沿用画布实现；
 * - 告警：未绑技能红框 Select（硬校验联动 validateState）、重复绑定 ⚠ 软告警、空批次提示；
 * - 「写法要点」默认收起，行尾「要点」文字链展开行内 TextArea。
 */

type DragInfo =
  | { kind: 'chapter'; chapterId: string; fromBatchId: string }
  | { kind: 'batch'; batchId: string };

function DropLine() {
  return <div style={{ height: 3, background: SEM.primary, borderRadius: 2, margin: '2px 0' }} />;
}

/** 鼠标 Y 相对章节行中点 → 插入下标（行 data-chapter-row） */
function chapterInsertIndex(container: HTMLElement, clientY: number): number {
  const rows = Array.from(container.querySelectorAll<HTMLElement>('[data-chapter-row]'));
  for (let i = 0; i < rows.length; i++) {
    const r = rows[i].getBoundingClientRect();
    if (clientY < r.top + r.height / 2) return i;
  }
  return rows.length;
}

const leftInside = (e: DragEvent<HTMLElement>) => {
  const next = e.relatedTarget as Node | null;
  return !!next && e.currentTarget.contains(next);
};

interface Props {
  batches: BatchDraft[];
  skills: SkillItem[];
  ops: BatchOps;
}

export default function ChapterBatchCard({ batches, skills, ops }: Props) {
  const [dragging, setDragging] = useState<DragInfo | null>(null);
  const [chapterHint, setChapterHint] = useState<{ batchId: string; index: number } | null>(null);
  const [batchHint, setBatchHint] = useState<string | null>(null);
  /** 最近一次「添加章节」的新章 id：新行名称输入框 autoFocus 用（仅挂载时生效一次） */
  const [nameFocusId, setNameFocusId] = useState<string | null>(null);

  // ---- 拖拽事件 ----

  const startChapterDrag = (e: DragEvent, chapterId: string, batchId: string) => {
    e.dataTransfer.effectAllowed = 'move';
    e.dataTransfer.setData('text/plain', `chapter:${chapterId}`); // Firefox 需要非空 data
    setDragging({ kind: 'chapter', chapterId, fromBatchId: batchId });
  };
  const startBatchDrag = (e: DragEvent, batchId: string) => {
    e.dataTransfer.effectAllowed = 'move';
    e.dataTransfer.setData('text/plain', `batch:${batchId}`);
    setDragging({ kind: 'batch', batchId });
  };
  const endDrag = () => { setDragging(null); setChapterHint(null); setBatchHint(null); };

  // ---- 派生数据 ----

  /** 章节 id → 展平写作序（0-based，仅拖拽上下文用） */
  const orderMap = new Map<string, number>();
  batches.forEach((b) => b.chapters.forEach((c) => orderMap.set(c.id, orderMap.size)));
  /** 技能名 → 首次绑定章的章节编号（软告警/「已绑定第X章」Tag 用；编号=成稿章号，非写作序） */
  const firstUse = new Map<string, number>();
  batches.forEach((b) => b.chapters.forEach((c) => {
    if (c.skill && !firstUse.has(c.skill)) firstUse.set(c.skill, c.no ?? (orderMap.get(c.id) || 0) + 1);
  }));

  /** 技能下拉选项：中文名优先 + 搜索命中 英文名/中文名/描述 + 「已绑定第X章」Tag（逻辑迁自 ChapterProps） */
  const skillOptions = skills.map((s) => {
    const at = firstUse.get(s.name);
    const cn = s.skillNameCn || s.name;
    return {
      value: s.name,
      title: cn,
      search: `${s.name} ${s.skillNameCn || ''} ${s.description || ''}`,
      label: (
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
          <span>{cn}</span>
          {s.skillNameCn && s.skillNameCn !== s.name && (
            <span style={{ color: SEM.textTertiary, fontSize: 11.5 }}>{s.name}</span>
          )}
          {at !== undefined && (
            <Tag color="orange" style={{ marginInlineEnd: 0, fontSize: 11, lineHeight: '16px', paddingInline: 5 }}>
              已绑定第{at}章
            </Tag>
          )}
          {s.description && <span style={{ color: SEM.textTertiary, fontSize: 12 }}>{s.description}</span>}
        </span>
      ),
    };
  });

  const skillDropdownFooter = (menu: React.ReactElement) => (
    <>
      {menu}
      <div
        style={{ padding: '8px 12px', borderTop: `1px solid ${SEM.divider}`, fontSize: 12, color: SEM.textSecondary, background: '#fff' }}
        onMouseDown={(e) => e.stopPropagation()}
      >
        没有合适的？
        {/* 深链跳资源管理 → Skill 管理 → 自动打开「Skill 创建」弹窗（同 admin SPA，新标签页打开保住向导草稿） */}
        <a href="/agent-builder?tab=skills&create=1" target="_blank" rel="noreferrer">去创建写作技能</a>
      </div>
    </>
  );

  return (
    <div>
      {batches.map((b, bi) => (
        <div
          key={b.id}
          style={{
            border: `1px solid ${SEM.border}`, borderRadius: RADIUS.md, overflow: 'hidden',
            marginBottom: 10, transition: '.15s',
          }}
        >
          {/* 批次头：拖柄排序 + 同时写/依次写切换 + 章数 + 删除 */}
          <div
            onDragOver={(e) => {
              if (dragging?.kind !== 'batch') return;
              e.preventDefault();
              e.dataTransfer.dropEffect = 'move';
              setBatchHint(b.id);
            }}
            onDragLeave={(e) => { if (dragging?.kind === 'batch' && !leftInside(e)) setBatchHint(null); }}
            onDrop={(e) => { e.preventDefault(); e.stopPropagation(); if (dragging?.kind === 'batch') ops.reorderBatch(dragging.batchId, b.id); }}
            style={{
              display: 'flex', alignItems: 'center', gap: 8, padding: '8px 12px',
              background: SEM.bgSubtle, borderBottom: `1px solid ${SEM.borderLight}`,
              outline: batchHint === b.id ? '2px dashed var(--sem-primary)' : 'none', outlineOffset: '-2px',
            }}
          >
            <Tooltip title="拖动调整批次顺序">
              <span
                draggable
                onDragStart={(e) => startBatchDrag(e, b.id)}
                onDragEnd={endDrag}
                style={{ cursor: 'grab', color: SEM.textTertiary }}
              >
                <HolderOutlined />
              </span>
            </Tooltip>
            <span style={{ fontWeight: 600, fontSize: 13 }}>批次 {bi + 1}</span>
            <Tooltip title="点击切换 同时写 / 依次写">
              <Tag
                color={b.par ? 'green' : 'blue'}
                style={{ marginInlineEnd: 0, cursor: 'pointer', userSelect: 'none' }}
                onClick={() => ops.setPar(b.id, !b.par)}
              >
                {b.par ? '同时写' : '依次写'}
              </Tag>
            </Tooltip>
            <span style={{ fontSize: 12, color: SEM.textTertiary }}>
              {b.chapters.length} 章 · {b.par ? '批次内章节并行生成' : '按顺序逐章生成'}
            </span>
            {b.chapters.length === 0 && (
              <span style={{ fontSize: 11.5, color: SEM.warningDeep }}>空批次 · 发布时自动跳过</span>
            )}
            <span style={{ flex: 1 }} />
            <Popconfirm
              title="删除此批次？"
              description="批次内章节将并入相邻批次"
              okText="删除" okType="danger" cancelText="取消"
              onConfirm={() => ops.removeBatch(b.id)}
              disabled={batches.length <= 1}
            >
              <Button size="small" type="text" danger icon={<DeleteOutlined />} disabled={batches.length <= 1} />
            </Popconfirm>
          </div>

          {/* 章节区：行内编辑行，拖拽插入目标区 */}
          <div
            style={{ padding: '6px 12px', minHeight: 44 }}
            onDragOver={(e) => {
              if (dragging?.kind !== 'chapter') return;
              e.preventDefault();
              e.dataTransfer.dropEffect = 'move';
              const idx = chapterInsertIndex(e.currentTarget, e.clientY);
              setChapterHint((prev) => (prev && prev.batchId === b.id && prev.index === idx ? prev : { batchId: b.id, index: idx }));
            }}
            onDragLeave={(e) => { if (dragging?.kind === 'chapter' && !leftInside(e)) setChapterHint(null); }}
            onDrop={(e) => {
              e.preventDefault(); e.stopPropagation();
              if (dragging?.kind === 'chapter') ops.moveChapter(dragging.chapterId, dragging.fromBatchId, b.id, chapterInsertIndex(e.currentTarget, e.clientY));
            }}
          >
            {b.chapters.map((c, ci) => (
              <div key={c.id}>
                {chapterHint?.batchId === b.id && chapterHint.index === ci && <DropLine />}
                <ChapterEditRow
                  chapter={c}
                  flatIdx={orderMap.get(c.id) ?? 0}
                  autoFocusName={c.id === nameFocusId}
                  firstUse={firstUse}
                  skillOptions={skillOptions}
                  skillDropdownFooter={skillDropdownFooter}
                  ops={ops}
                  onDragStart={(e) => startChapterDrag(e, c.id, b.id)}
                  onDragEnd={endDrag}
                />
              </div>
            ))}
            {b.chapters.length > 0 && chapterHint?.batchId === b.id && chapterHint.index === b.chapters.length && <DropLine />}
            {b.chapters.length === 0 && (
              <div style={{ border: '1.5px dashed var(--sem-border)', borderRadius: 8, padding: '9px 12px', fontSize: 12, color: SEM.textTertiary, textAlign: 'center' }}>
                暂无章节：拖入其他批次的章节，或点击下方「添加章节」
              </div>
            )}
          </div>

          <div style={{ padding: '0 12px 10px' }}>
            <Button type="dashed" size="small" block icon={<PlusOutlined />} onClick={() => setNameFocusId(ops.addChapter(b.id))}>添加章节</Button>
          </div>
        </div>
      ))}

      <Button type="dashed" block icon={<PlusOutlined />} onClick={ops.addBatch}>
        添加批次
      </Button>
    </div>
  );
}

// ---------- 章节行内编辑行 ----------

interface SkillOption {
  value: string;
  title: string;
  search: string;
  label: React.ReactNode;
}

function ChapterEditRow({ chapter, flatIdx, autoFocusName, firstUse, skillOptions, skillDropdownFooter, ops, onDragStart, onDragEnd }: {
  chapter: ChapterDraft;
  flatIdx: number;
  /** 新章节行首挂载时名称框自动聚焦（引导直接输入章名） */
  autoFocusName?: boolean;
  firstUse: Map<string, number>;
  skillOptions: SkillOption[];
  skillDropdownFooter: (menu: React.ReactElement) => React.ReactElement;
  ops: BatchOps;
  onDragStart: (e: DragEvent) => void;
  onDragEnd: () => void;
}) {
  const [descOpen, setDescOpen] = useState(false);
  const [noOpen, setNoOpen] = useState(false);
  const [noDraft, setNoDraft] = useState<number | null>(null);
  const chapterNo = chapter.no ?? flatIdx + 1;   // 章节编号（成稿章号）；旧状态无 no 回退写作序
  const dupWarnAt = chapter.skill !== undefined && firstUse.get(chapter.skill) !== undefined && firstUse.get(chapter.skill) !== chapterNo
    ? firstUse.get(chapter.skill) : undefined;

  return (
    <div data-chapter-row style={{ padding: '4px 0', borderBottom: `1px solid ${SEM.borderLight}` }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <Tooltip title="拖动调整写作顺序 / 跨批次移动（只改写作顺序，不改章节编号）">
          <span draggable onDragStart={onDragStart} onDragEnd={onDragEnd} style={{ cursor: 'grab', color: SEM.textTertiary, flexShrink: 0 }}>
            <HolderOutlined />
          </span>
        </Tooltip>
        <Popover
          open={noOpen}
          onOpenChange={(o) => { setNoOpen(o); if (o) setNoDraft(chapterNo); }}
          trigger="click"
          placement="bottomLeft"
          content={
            <div style={{ width: 220 }}>
              <div style={{ fontSize: 11.5, color: SEM.textTertiary, marginBottom: 6 }}>
                章节编号 = 报告成稿章号（发布后运行时同源），与写作顺序无关。修改会与目标章号的章节互换编号，保持连续不重号。
              </div>
              <div style={{ display: 'flex', gap: 6 }}>
                <InputNumber
                  min={1} max={999} precision={0}
                  value={noDraft}
                  onChange={(v) => setNoDraft(v)}
                  style={{ flex: 1 }}
                  onPressEnter={() => { if (noDraft && noDraft !== chapterNo) ops.setChapterNo(chapter.id, noDraft); setNoOpen(false); }}
                />
                <Button size="small" type="primary"
                  onClick={() => { if (noDraft && noDraft !== chapterNo) ops.setChapterNo(chapter.id, noDraft); setNoOpen(false); }}>
                  确定
                </Button>
              </div>
            </div>
          }
        >
          <Tag
            color={noOpen ? 'blue' : 'default'}
            style={{ marginInlineEnd: 0, flexShrink: 0, fontSize: 11, lineHeight: '16px', paddingInline: 5, cursor: 'pointer' }}
          >
            第{chapterNo}章
          </Tag>
        </Popover>
        <Input
          value={chapter.name}
          placeholder="请输入章节名称"
          variant="borderless"
          autoFocus={autoFocusName}
          onChange={(e) => ops.setChapter(chapter.id, { name: e.target.value })}
          style={{ flex: 1, minWidth: 120, fontWeight: 500, paddingInline: 4 }}
        />
        <Select
          value={chapter.skill}
          placeholder="选择写作技能"
          showSearch allowClear
          optionLabelProp="title"
          status={chapter.skill ? '' : 'error'}
          style={{ width: 240, flexShrink: 0 }}
          options={skillOptions}
          filterOption={(input, option) => String((option as { search?: string })?.search || '').toLowerCase().includes(input.toLowerCase())}
          onChange={(v) => ops.setChapter(chapter.id, { skill: v || undefined })}
          dropdownRender={skillDropdownFooter}
        />
        {dupWarnAt !== undefined && (
          <Tooltip title={`该技能已绑定第 ${dupWarnAt} 章。运行时按「draft_技能名」回查章节，同技能多章可能解析错位，建议不同章节绑定不同技能。`}>
            <span style={{ color: SEM.warning, fontSize: 12, flexShrink: 0, cursor: 'help' }}>⚠</span>
          </Tooltip>
        )}
        <Tooltip title={descOpen ? '收起写法要点' : '写法要点（可选）'}>
          <Button
            size="small" type="text"
            style={{ flexShrink: 0, fontSize: 12, color: descOpen || chapter.desc ? SEM.primary : SEM.textTertiary, paddingInline: 4 }}
            onClick={() => setDescOpen((v) => !v)}
          >
            要点
          </Button>
        </Tooltip>
        <Tooltip title="删除章节">
          <Button size="small" type="text" danger icon={<DeleteOutlined />} style={{ flexShrink: 0 }} onClick={() => ops.removeChapter(chapter.id)} />
        </Tooltip>
      </div>
      {descOpen && (
        <div style={{ margin: '4px 0 4px 46px' }}>
          <Input.TextArea
            value={chapter.desc}
            rows={2}
            placeholder="写法要点（可选），例：收入拆分、毛利率预测、费用与利润预测"
            onChange={(e) => ops.setChapter(chapter.id, { desc: e.target.value })}
          />
        </div>
      )}
    </div>
  );
}
