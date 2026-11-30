/**
 * streamPhaseRules 相位收口规则回归测试（node --test 版，经 esbuild bundle 后执行）。
 *
 * 锁 2026-10-12 报障（123 灰度 demo_tenant_007「发起写作的瞬间、还在检索的时候章节气泡就打勾」）
 * 的两条判据，红绿锚：
 *   ① phasesClosedByNewPhase：thinking/result 这类与写作全程交错的旁路相位**不关闭**写作序列
 *      （旧实现会关 → 正在写的 progress_chN/chapter_chN 被标 streaming=false → 气泡提前打勾）；
 *      同时不得放走原有强度——新前缀的非旁路相位仍要关闭旧相位、同前缀不关、
 *      thinking 自身仍可被写作相位关闭（思考卡收尾依赖它）。
 *   ② progressDonePhases：stale（本轮待重写）不计入完成——重写轮发起瞬间不得让
 *      allChaptersDone 变真（旧实现把上一轮正文算成本轮完成 → 全章气泡「✓ 已完成」）。
 * 运行：npm run test:progressbubble
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { phasesClosedByNewPhase, progressDonePhases, canClaimMessage } from '@/components/writingKit/streamPhaseRules';

test('thinking_首次出现不关闭任何相位_正在写的章气泡不被标已结束', () => {
  // 写作中途写手思考流首次到达：缓冲里正有 ch3 的状态卡/正文/检索卡
  const closed = phasesClosedByNewPhase('thinking', ['progress_ch3', 'chapter_ch3', 'retrieval_ch3', 'progress']);
  assert.deepEqual(closed, []);
});

test('result_回执出现不关闭写作序列_凭空打勾的根因之一', () => {
  // 「写作进行中，请勿重复提交」这类 result 回执可能落在写作中途，且前端不渲染它
  assert.deepEqual(phasesClosedByNewPhase('result', ['progress_ch5', 'chapter_ch5']), []);
});

test('dialogue_不关闭任何相位_原行为不回归', () => {
  assert.deepEqual(phasesClosedByNewPhase('dialogue', ['progress_ch2', 'chapter_ch2', 'thinking']), []);
});

test('写作序列内互不关闭_同族交错不误判完成', () => {
  // progress_chN 出现不能关掉正在写的 chapter_chN（原注释：章节提前显示"完成"）
  assert.deepEqual(phasesClosedByNewPhase('progress_ch4', ['chapter_ch4', 'chapter_outline_ch4', 'retrieval_ch4']), []);
  // 反向同样
  assert.deepEqual(phasesClosedByNewPhase('chapter_outline_ch4', ['progress_ch4', 'chapter_ch4']), []);
  // 通用 progress（narration 人话）与章相位同族
  assert.deepEqual(phasesClosedByNewPhase('progress', ['progress_ch4', 'chapter_ch4']), []);
});

test('同前缀并行节点不互关_原行为不回归', () => {
  assert.deepEqual(phasesClosedByNewPhase('retrieval_industry', ['retrieval_area', 'retrieval_holder']), []);
});

test('新前缀的非旁路相位仍关闭旧相位_启发式强度不放走', () => {
  // 真·阶段接替（非写作家族、非旁路）：新 chat 相位出现 → 旧的非写作相位视为已结束
  assert.deepEqual(phasesClosedByNewPhase('chat', ['retrieval_holder']), ['retrieval_holder']);
});

test('thinking_自身仍可被写作相位关闭_思考卡收尾依赖', () => {
  assert.deepEqual(phasesClosedByNewPhase('progress_ch3', ['thinking', 'dialogue']), ['thinking']);
});

test('progressDonePhases_有正文且非流式才算完成', () => {
  const done = progressDonePhases([
    { phase: 'chapter_ch1', content: '### 1.1 …正文', streaming: false },
    { phase: 'chapter_ch2', content: '', streaming: false },          // 空占位不算
    { phase: 'chapter_ch3', content: '正文', streaming: true },        // 正在写不算
    { phase: 'progress_ch1', content: '已完成 100 字' },               // 非章相位忽略
  ]);
  assert.deepEqual([...done], ['chapter_ch1']);
});

test('progressDonePhases_待重写章不算完成_重写轮发起瞬间不打勾', () => {
  // 重写轮：ch1/ch2 已标 stale（上一轮内容、本轮还没轮到），ch3 正在写
  const done = progressDonePhases([
    { phase: 'chapter_ch1', content: '上一轮正文', streaming: false, stale: true },
    { phase: 'chapter_ch2', content: '上一轮正文', streaming: false, stale: true },
    { phase: 'chapter_ch3', content: '正文', streaming: false },
  ]);
  assert.deepEqual([...done], ['chapter_ch3']);
  // 全章待重写 ⇒ 完成集合为空 ⇒ allChaptersDone=false（旧实现会全绿）
  const allStale = progressDonePhases([
    { phase: 'chapter_ch1', content: '上一轮正文', streaming: false, stale: true },
    { phase: 'chapter_ch2', content: '上一轮正文', streaming: false, stale: true },
  ]);
  assert.equal(allStale.size, 0);
});

/* ─── 2026-10-13 用户拍板「每轮的思考过程分开」：canClaimMessage 认领规则 ───
 * 锁「新轮次起新气泡」的三条口径（旧实现 thinking 无轮次条件 → 新轮次覆盖上一轮思考内容，
 * 全局只有一个思考气泡、只留最新一轮）。started 事件（每次用户发言）会把既有气泡标 roundClosed。 */

test('thinking_新轮次不认领上一轮气泡_起新思考气泡', () => {
  // 上一轮（已被 started 标 roundClosed）与本轮新建（roundClosed=false）各一条 thinking
  assert.equal(canClaimMessage('thinking', { phase: 'thinking', roundClosed: true }), false,
    'roundClosed 的旧思考气泡不得被认领（否则内容被本轮覆盖，全局只剩一个气泡）');
  assert.equal(canClaimMessage('thinking', { phase: 'thinking', roundClosed: false }), true,
    '本轮气泡继续原地增长');
  assert.equal(canClaimMessage('thinking', { phase: 'thinking' }), true,
    'roundClosed 缺省（DB 回灌消息）视为可认领，与原实现一致');
});

test('progress_新轮次不认领上一轮气泡_原行为不回归', () => {
  assert.equal(canClaimMessage('progress_ch3', { phase: 'progress_ch3', roundClosed: true }), false);
  assert.equal(canClaimMessage('progress_ch3', { phase: 'progress_ch3', roundClosed: false }), true);
  assert.equal(canClaimMessage('progress', { phase: 'progress', roundClosed: true }), false);
});

test('dialogue_一问一答_已停止的不认领_新回复开新气泡', () => {
  assert.equal(canClaimMessage('dialogue', { phase: 'dialogue', streaming: true }), true);
  assert.equal(canClaimMessage('dialogue', { phase: 'dialogue', streaming: false }), false);
  assert.equal(canClaimMessage('dialogue', { phase: 'dialogue' }), false, 'DB 回灌无 streaming 字段 → 不认领');
});

test('chapter_重写替换_仍认领最后一条同 phase_不按轮次分', () => {
  // 章正文重写是「替换中栏该章」的期望行为 → 即使标了 roundClosed 也照样认领覆盖
  assert.equal(canClaimMessage('chapter_ch1', { phase: 'chapter_ch1', roundClosed: true }), true);
  assert.equal(canClaimMessage('chapter_outline_ch1', { phase: 'chapter_outline_ch1', roundClosed: true }), true);
});

test('phase 不同一律不认领', () => {
  assert.equal(canClaimMessage('thinking', { phase: 'progress_ch1' }), false);
  assert.equal(canClaimMessage('thinking', { phase: null }), false);
  assert.equal(canClaimMessage('thinking', {}), false);
});
