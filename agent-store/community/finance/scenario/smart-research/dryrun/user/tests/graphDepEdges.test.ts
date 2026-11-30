import assert from 'node:assert/strict';
import { test } from 'node:test';

import { buildDepBus, DEP_COLOR } from '@/components/writingKit/graphDepEdges';

/** 账3 章间依赖汇流排（纯几何）：垂直短桩并列 + 水平母线 + 目标章竖桩向上箭头——
 *  不交叉拍板纪律（不扇开、不交叉）；解析不到的章不产坏边。 */

const COLS = [
  { chapterId: 'ch1', cx: 100 },
  { chapterId: 'ch2', cx: 200 },
  { chapterId: 'ch3', cx: 300 },
  { chapterId: 'ch4', cx: 400 },
  { chapterId: 'ch5', cx: 500 },
];

test('账3:单依赖边=短桩+母线+向上箭头三段,标签含端点章id', () => {
  const bus = buildDepBus([{ from: 'ch1', to: 'ch5' }], COLS, 400);
  assert.ok(bus);
  assert.equal(bus.paths.length, 3);
  assert.equal(bus.paths[0].d, 'M100,400 L100,418', 'dep 桩:地面线→母线');
  assert.equal(bus.paths[0].arrow, false);
  assert.equal(bus.paths[1].d, 'M100,418 L500,418', '母线:左桩cx→目标cx');
  assert.equal(bus.paths[2].d, 'M500,418 L500,398', '目标竖桩:母线→列脚上提2px');
  assert.equal(bus.paths[2].arrow, true, '仅最后一段带箭头(指入目标章)');
  assert.deepEqual(bus.labels, [{ text: 'depends_on：ch1 → ch5', x: 300, y: 428 }]);
  assert.equal(bus.extraH, 32, '桩深18+标签行14');
});

test('账3:ch1-4→ch5 四桩并列共母线,零交叉', () => {
  const edges = ['ch1', 'ch2', 'ch3', 'ch4'].map((from) => ({ from, to: 'ch5' }));
  const bus = buildDepBus(edges, COLS, 400);
  assert.ok(bus);
  assert.equal(bus.paths.length, 6, '4桩+1母线+1目标腿');
  // 四桩全部垂直(x 恒定)——「一条条画出来」拍板
  for (let i = 0; i < 4; i++) {
    assert.match(bus.paths[i].d, /^M\d+,\d+ L\d+,\d+$/, '桩=纯垂直段');
    const [x1] = bus.paths[i].d.match(/^M(\d+),/)!.slice(1);
    assert.equal(bus.paths[i].d.endsWith(` L${x1},418`), true, '桩 x 起讫一致=不扇开');
  }
  assert.equal(bus.paths[4].d, 'M100,418 L500,418');
  assert.equal(bus.paths[5].arrow, true);
  assert.equal(bus.labels[0].text, 'depends_on：ch1、ch2、ch3、ch4 → ch5');
});

test('账3:目标章居中时母线仍覆盖全部桩(不交叉)', () => {
  // 目标 ch3(cx=300) 依赖 ch1/ch5:母线 100→500 必须横跨目标两侧桩
  const bus = buildDepBus([{ from: 'ch1', to: 'ch3' }, { from: 'ch5', to: 'ch3' }], COLS, 400);
  assert.ok(bus);
  assert.equal(bus.paths.length, 4, '2桩+1母线+1目标腿');
  assert.equal(bus.paths[2].d, 'M100,418 L500,418');
  assert.equal(bus.paths[3].d, 'M300,418 L300,398');
  assert.equal(bus.labels[0].text, 'depends_on：ch1、ch5 → ch3');
});

test('账3:解析不到的章不产坏边,全不可解析=null', () => {
  const bus = buildDepBus(
    [{ from: 'ch9', to: 'ch5' }, { from: 'ch1', to: 'ch5' }], COLS, 400);
  assert.ok(bus);
  assert.equal(bus.paths.length, 3, 'ch9 无列剔除,只剩 ch1 桩+母线+腿');
  assert.equal(bus.labels[0].text, 'depends_on：ch1 → ch5');
  assert.equal(buildDepBus([{ from: 'ch9', to: 'ch5' }], COLS, 400), null);
  assert.equal(buildDepBus([{ from: 'ch1', to: 'ch1' }], COLS, 400), null, '自依赖不产边');
});

test('账3:空入参=null(EDD 无数据层不渲染,零 diff)', () => {
  assert.equal(buildDepBus(undefined, COLS, 400), null);
  assert.equal(buildDepBus([], COLS, 400), null);
  assert.equal(buildDepBus([{ from: 'ch1', to: 'ch5' }], [], 400), null);
});

test('账3:DEP_COLOR 独立于证据流灰(声明拓扑≠证据流)', () => {
  assert.equal(DEP_COLOR, '#5b8bd0');
});
