import type { BatchDraft, ChapterDraft } from './types';
import { nextId } from './types';

/**
 * 批次/章节不可变操作集：
 * 章节行内编辑（增删改/拖拽排序）与卡片视图共享同一组操作，保证单一数据流。
 * 语义：batches 数组顺序 = 写作顺序；batch.par = 批次内章节并行生成。
 */

export interface BatchOps {
  setChapter(chapterId: string, patch: Partial<ChapterDraft>): void;
  /** 修改章节编号（报告成稿章号）：与目标章号所在章节互换编号，保持 1..N 连续不重号 */
  setChapterNo(chapterId: string, newNo: number): void;
  removeChapter(chapterId: string): void;
  /** 新增章节（空名起步，名称框自动聚焦）；返回新章节 id */
  addChapter(batchId: string): string;
  setPar(batchId: string, par: boolean): void;
  addBatch(): void;
  /** 删除批次：章节并入相邻批次；至少保留一个批次 */
  removeBatch(batchId: string): void;
  /** 章节拖拽落点：移动到目标批次的插入下标 */
  moveChapter(chapterId: string, fromBatchId: string, toBatchId: string, insertAt: number): void;
  /** 批次拖拽落点：拖到目标批次位置完成排序 */
  reorderBatch(batchId: string, targetBatchId: string): void;
}

export function useBatchOps(
  batches: BatchDraft[],
  onChange: (batches: BatchDraft[]) => void,
): BatchOps {
  const update = (fn: (bs: BatchDraft[]) => BatchDraft[]) => {
    const cloned = batches.map((b) => ({ ...b, chapters: b.chapters.map((c) => ({ ...c })) }));
    onChange(fn(cloned));
  };

  return {
    setChapter: (chapterId, patch) =>
      update((bs) => {
        for (const b of bs) {
          const i = b.chapters.findIndex((c) => c.id === chapterId);
          if (i >= 0) { b.chapters[i] = { ...b.chapters[i], ...patch }; break; }
        }
        return bs;
      }),

    setChapterNo: (chapterId, newNo) =>
      update((bs) => {
        const flat = bs.flatMap((b) => b.chapters);
        if (flat.length === 0) return bs;
        // 旧状态无 no 的章节先物化成显式编号（按当前写作序），避免互换后出现隐形重号
        const eff = new Map<string, number>();
        flat.forEach((c, i) => eff.set(c.id, c.no ?? i + 1));
        const maxNo = Math.max(...eff.values());
        const target = Math.max(1, Math.min(Math.round(newNo) || 1, maxNo));
        const myNo = eff.get(chapterId);
        if (myNo === undefined || target === myNo) return bs;
        const otherId = flat.find((c) => c.id !== chapterId && eff.get(c.id) === target)?.id;
        return bs.map((b) => ({
          ...b,
          chapters: b.chapters.map((c) => {
            if (c.id === chapterId) return { ...c, no: target };
            if (otherId && c.id === otherId) return { ...c, no: myNo };
            return c;
          }),
        }));
      }),

    removeChapter: (chapterId) =>
      update((bs) => {
        const next = bs.map((b) => ({ ...b, chapters: b.chapters.filter((c) => c.id !== chapterId) }));
        // 删除后按原编号相对顺序重排成 1..N 连续（避免编号空洞）；顺带物化旧状态缺省的 no
        const flat = next.flatMap((b) => b.chapters);
        const sorted = [...flat].sort((a, b) => (a.no ?? Number.MAX_SAFE_INTEGER) - (b.no ?? Number.MAX_SAFE_INTEGER));
        const dense = new Map(sorted.map((c, i) => [c.id, i + 1]));
        return next.map((b) => ({ ...b, chapters: b.chapters.map((c) => ({ ...c, no: dense.get(c.id) })) }));
      }),

    addChapter: (batchId) => {
      const id = nextId('c');
      update((bs) => {
        const maxNo = bs.flatMap((b) => b.chapters).reduce((m, c) => Math.max(m, c.no || 0), 0);
        // 空名起步：名称行内输入框占位提示 + 自动聚焦，引导管理员直接输入（原预填「新章节」易被当纯文本）
        return bs.map((b) =>
          b.id === batchId
            ? { ...b, chapters: [...b.chapters, { id, name: '', desc: '', no: maxNo + 1 }] }
            : b);
      });
      return id;
    },

    setPar: (batchId, par) =>
      update((bs) => bs.map((b) => (b.id === batchId ? { ...b, par } : b))),

    // 新批次默认并行（par:true），与原「智能同时写」开关默认开启行为一致；可逐批次点 Tag 切换
    addBatch: () =>
      update((bs) => [...bs, { id: nextId('b'), par: true, chapters: [] }]),

    removeBatch: (batchId) =>
      update((bs) => {
        if (bs.length <= 1) return bs;
        const idx = bs.findIndex((b) => b.id === batchId);
        if (idx < 0) return bs;
        const orphans = bs[idx].chapters;
        const target = idx + 1 < bs.length ? idx + 1 : idx - 1;
        bs[target] = { ...bs[target], chapters: [...bs[target].chapters, ...orphans] };
        bs.splice(idx, 1);
        return bs;
      }),

    moveChapter: (chapterId, fromBatchId, toBatchId, insertAt) =>
      update((bs) => {
        const src = bs.find((b) => b.id === fromBatchId);
        if (!src) return bs;
        const ci = src.chapters.findIndex((c) => c.id === chapterId);
        if (ci < 0) return bs;
        const [moved] = src.chapters.splice(ci, 1);
        const at = fromBatchId === toBatchId && ci < insertAt ? insertAt - 1 : insertAt;
        const dst = bs.find((b) => b.id === toBatchId);
        if (!dst) return bs;
        dst.chapters.splice(Math.max(0, Math.min(at, dst.chapters.length)), 0, moved);
        return bs;
      }),

    reorderBatch: (batchId, targetBatchId) =>
      update((bs) => {
        const from = bs.findIndex((b) => b.id === batchId);
        const to = bs.findIndex((b) => b.id === targetBatchId);
        if (from < 0 || to < 0 || from === to) return bs;
        const [moved] = bs.splice(from, 1);
        bs.splice(to, 0, moved);
        return bs;
      }),
  };
}
