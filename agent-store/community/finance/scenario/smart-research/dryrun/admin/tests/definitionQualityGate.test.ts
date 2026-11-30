import test from 'node:test';
import assert from 'node:assert/strict';
import { fromDefinition } from '../src/pages/agentBuilder/definition';
import { defaultCapabilities } from '../src/pages/agentBuilder/capabilities';

/**
 * MAJOR1 quality_gate 三处默认一致（质检四问题后续 spec §7，AC③ 前端侧测试锁）：
 *  ① runner（LeadDeepAgentRunner.qualityGateEnabled）——显式 false 才关，缺省开
 *    （Java 侧由 LeadDeepAgentRunnerQualityGateTest 锁，此处注释锚定）
 *  ② definition.ts fromDefinition 读回——缺键=开（对齐 runner；修前 ??false 老 def 假显示关）
 *  ③ capabilities.ts defaultCapabilities——新建 UI 起点=关（toDefinition 恒写显式值，无歧义）
 *
 * 危害链（修的动机）：老 def 缺键 → runner 真开 / UI 假显示关 → 用户保存一次即恒写
 * quality_gate:false → 下次 runner 不注册质检工具 = 静默关掉质检。
 */

const emptyResources = { mcps: [], models: [], skills: [] };

/** 最小 def JSON（无 workflow/template → batches 空兜底，capabilities 逐例注入）。 */
function defJsonWithCaps(caps: unknown): string {
  return JSON.stringify({ agentId: 'a1', agentName: 't', ...(caps === undefined ? {} : { capabilities: caps }) });
}

test('缺键读回=开（对齐 runner 缺省开口径）', () => {
  const r = fromDefinition(defJsonWithCaps({}), emptyResources);
  assert.ok(r, 'fromDefinition 应成功解析');
  assert.equal(r.state.cap.qualityCheck, true, 'capabilities 无 quality_gate 键 → 读回开（修前 ??false 假显示关）');
});

test('显式 false 读回=关（显式关闭不被翻动）', () => {
  const r = fromDefinition(defJsonWithCaps({ quality_gate: false }), emptyResources);
  assert.ok(r);
  assert.equal(r.state.cap.qualityCheck, false);
});

test('显式 true 读回=开', () => {
  const r = fromDefinition(defJsonWithCaps({ quality_gate: true }), emptyResources);
  assert.ok(r);
  assert.equal(r.state.cap.qualityCheck, true);
});

test('无 capabilities 字段整体回落 defaultCapabilities（新建 UI 起点=关，恒写显式值无歧义）', () => {
  const r = fromDefinition(defJsonWithCaps(undefined), emptyResources);
  assert.ok(r);
  assert.equal(r.state.cap.qualityCheck, defaultCapabilities().qualityCheck,
    '无 capabilities 字段 → defaultCapabilities 整体回落（与缺键分键读回是两条不同路径）');
});
