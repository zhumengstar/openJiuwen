import type { Message } from '../types';

/**
 * 聊天消息的稳定 React key（2026-10-13 报障修复）。
 *
 * **为什么不能用数组下标**：`refreshThread` / `loadThreadMessages` 会把 `thread.messages`
 * **整表替换**成 DB 版，而 DB 版比本地少若干条非持久化消息（thinking 只推 SSE 不落库）。
 * 条数一变，下标 i 指向的消息就变了 → React 按位置复用组件实例 → 挂在实例上的本地展开态
 * （气泡的 `expanded`/`manual`）被重置或错位：用户点开的气泡过一会儿又收起、或点了没反应。
 * 2026-10-13 用户报障「收起的对话/思考气泡点不开」即此。
 *
 * **键怎么取**：`role|phase|同 (role,phase) 的出现序号`。
 * - 重载只改条数、不改相对顺序（本地累积器与后端落库都是尾部追加）→ 序号恒稳定；
 * - 不用 `ts`：后端落库时重写 `ts=System.currentTimeMillis()`（ConversationService.msg），
 *   本地与 DB 两侧对不上，反而会让每条消息的 key 都变。
 * - 同一 (role,phase) 的多条（如多轮 dialogue、重写轮的多条 progress_chN）靠序号区分。
 */
export function stableMessageKeys(messages: Message[]): string[] {
  const counter = new Map<string, number>();
  return messages.map((m) => {
    const base = `${m.role}|${m.phase ?? ''}`;
    const n = counter.get(base) ?? 0;
    counter.set(base, n + 1);
    return `${base}|${n}`;
  });
}
