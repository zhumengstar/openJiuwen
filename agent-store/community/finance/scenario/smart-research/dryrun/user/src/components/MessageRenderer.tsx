import type { Message } from '../types';
import { getBubbleRenderer } from '@/fragmentRegistry';
import { ThinkingBubble } from './writingKit';
import DefaultBubble from './DefaultBubble';
import ErrorBoundary from './ErrorBoundary';

/**
 * 消息渲染调度 — 按 agentId + phase 选碎片渲染器,ErrorBoundary 包裹降级 DefaultBubble。
 *   - 用户消息 → DefaultBubble(纯文本)
 *   - 助手消息 phase==='thinking' → ThinkingBubble（批3 step3 思考流折叠，通用能力不走碎片调度）
 *   - 助手消息 → getBubbleRenderer(agentId, phase);无碎片/无该 phase → DefaultBubble
 *   - 碎片渲染器抛错 → ErrorBoundary 降级 DefaultBubble,不白屏
 *
 * agentId 取自 thread.agent_type(会话绑定),非 msg.agent(后者是 displayName)。
 */
export default function MessageRenderer({ msg, agentId }: { msg: Message; agentId?: string | null }) {
  if (msg.role === 'user') return <DefaultBubble msg={msg} />;
  if (msg.phase === 'thinking') return <ThinkingBubble msg={msg} />;
  const Renderer = agentId ? getBubbleRenderer(agentId, msg.phase) : DefaultBubble;
  return (
    <ErrorBoundary fallback={<DefaultBubble msg={msg} />}>
      <Renderer msg={msg} streaming={msg.streaming} />
    </ErrorBoundary>
  );
}
