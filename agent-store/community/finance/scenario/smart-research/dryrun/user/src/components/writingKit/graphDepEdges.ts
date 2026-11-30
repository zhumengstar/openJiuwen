/**
 * 账3（2026-09-19）章间依赖连线 —— 纯几何模块（graphSelection.ts 同款「纯模块可测」先例）。
 *
 * <p>视觉（沿用 2026-09-16 拍板纪律「线不要乱 不要交叉，一条条画出来」）：
 * 地面线下方每根依赖章一根<b>垂直短桩</b>并列下探 + 一条<b>水平母线</b>（覆盖全部桩与目标）
 * + 目标章<b>竖桩向上箭头</b>指入列脚。零扇开、零交叉；解析不到的章不产坏边（诚实）。</p>
 *
 * <p>数据源：后端 {@code chapters[].dependsOn}（schema depends_on_chapters → chapterId 映射）。
 * 绘制策略在调用方（拍板：只画左区目标边 ch1-4→ch5；ch6-8 并列区不画线）。
 * EDD 无依赖数据 → 入参 undefined → null → 层不渲染，图与历史零 diff。</p>
 */

export interface DepEdge { from: string; to: string }
export interface DepColRef { chapterId: string; cx: number }
export interface DepPath { d: string; arrow: boolean }
export interface DepBus {
  paths: DepPath[];
  labels: { text: string; x: number; y: number }[];
  /** 画布需额外增高（桩深+标签行，按目标章数累加） */
  extraH: number;
}

/** 依赖线专属色（蓝）：与证据流灰（EDGE #8a94a6）/结论紫区分——语义=声明拓扑，非评估证据流。 */
export const DEP_COLOR = '#5b8bd0';

const STUB_DROP = 18; // 桩深：地面线 → 母线
const LABEL_H = 14;   // 母线下方标签行

/**
 * 构建依赖汇流排几何。edges=依赖边（chapterId 对）；cols=图内列（chapterId→cx）；
 * groundY=列脚地面线 y。无可解析边返回 null（调用方不渲染）。
 */
export function buildDepBus(
  edges: DepEdge[] | undefined,
  cols: DepColRef[],
  groundY: number,
): DepBus | null {
  if (!edges || edges.length === 0 || cols.length === 0) return null;
  const cxById = new Map<string, number>(cols.map((c) => [c.chapterId, c.cx]));
  // 按目标章分组（保首个出现序；dep 去重保序）
  const byTarget = new Map<string, string[]>();
  for (const e of edges) {
    if (!e || e.from === e.to) continue;
    if (!cxById.has(e.from) || !cxById.has(e.to)) continue;
    const list = byTarget.get(e.to) ?? [];
    if (!list.includes(e.from)) list.push(e.from);
    byTarget.set(e.to, list);
  }
  if (byTarget.size === 0) return null;

  const paths: DepPath[] = [];
  const labels: { text: string; x: number; y: number }[] = [];
  let extraH = 0;
  for (const [target, deps] of byTarget) {
    const laneY = groundY + STUB_DROP + extraH;
    const tx = cxById.get(target)!;
    const xs = [...deps.map((d) => cxById.get(d)!), tx];
    const railL = Math.min(...xs);
    const railR = Math.max(...xs);
    for (const d of deps) {
      const dx = cxById.get(d)!;
      paths.push({ d: `M${dx},${groundY} L${dx},${laneY}`, arrow: false });
    }
    paths.push({ d: `M${railL},${laneY} L${railR},${laneY}`, arrow: false });
    paths.push({ d: `M${tx},${laneY} L${tx},${groundY - 2}`, arrow: true });
    labels.push({
      text: `depends_on：${deps.join('、')} → ${target}`,
      x: (railL + railR) / 2,
      y: laneY + LABEL_H - 4,
    });
    extraH += STUB_DROP + LABEL_H;
  }
  return { paths, labels, extraH };
}
