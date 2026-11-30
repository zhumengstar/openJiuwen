import test from 'node:test';
import assert from 'node:assert/strict';
import { FONT, TAG_STYLE, COUNT_CHIP_STYLE } from '@/design-tokens';

/**
 * 设计令牌锁值测试（质检/评分页签可读性统一 Phase 1）：
 *  - FONT 五档阶梯是三卡（EventFlowCard/QaCard/RatingCard）字号单源，值漂移=整版式漂移；
 *  - TAG_STYLE/COUNT_CHIP_STYLE 两族 chip 形状锁（描边签/底色签），禁回归手写散值。
 */
test('FONT 五档值锁定（半磅拍脑袋值禁复活）', () => {
  assert.deepEqual({ ...FONT }, { badge: 10.5, meta: 11, body: 12, strong: 12.5, title: 13 });
});

test('FONT 五档阶梯单调递增', () => {
  assert.ok(FONT.badge < FONT.meta, 'badge < meta');
  assert.ok(FONT.meta < FONT.body, 'meta < body');
  assert.ok(FONT.body < FONT.strong, 'body < strong');
  assert.ok(FONT.strong < FONT.title, 'strong < title');
});

test('TAG_STYLE 描边小签形状（fontSize=badge 档）', () => {
  assert.equal(TAG_STYLE.fontSize, FONT.badge);
  assert.equal(TAG_STYLE.color, 'var(--sem-text-secondary)');
  assert.equal(TAG_STYLE.border, '1px solid var(--sem-divider)');
  assert.equal(TAG_STYLE.borderRadius, 4);
  assert.equal(TAG_STYLE.padding, '0 4px');
});

test('COUNT_CHIP_STYLE 计数 chip 形状（fontSize=meta 档）', () => {
  assert.equal(COUNT_CHIP_STYLE.fontSize, FONT.meta);
  assert.equal(COUNT_CHIP_STYLE.fontWeight, 400);
  assert.equal(COUNT_CHIP_STYLE.color, 'var(--sem-text-secondary)');
  assert.equal(COUNT_CHIP_STYLE.background, 'var(--sem-divider)');
  assert.equal(COUNT_CHIP_STYLE.borderRadius, 8);
  assert.equal(COUNT_CHIP_STYLE.padding, '0 7px');
});
