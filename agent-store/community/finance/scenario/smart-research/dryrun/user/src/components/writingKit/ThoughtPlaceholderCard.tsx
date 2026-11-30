import { NodeIndexOutlined } from '@ant-design/icons';

/**
 * writingKit 思维链占位卡（右栏「思维链」tab 内容）。
 * 供自动生成的 writing 碎片在勾选思维链能力（capabilities.thought_chain）时声明为
 * writing.cards.thought —— 声明后 tab 显示（hideUndeclaredCards 过滤依赖 cards.thought 存在），
 * 内容为本占位卡。
 *
 * props 契约为 WritingCards.thought：{ messages, thread }（本占位实现不消费）。
 * 【真实现替换位】后续实现真实思维链时，替换本组件或让碎片自定义 cards.thought 即可，契约不变。
 */
export default function ThoughtPlaceholderCard() {
  return (
    <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', color: 'var(--sem-text-tertiary)', fontSize: 13 }}>
      <div style={{ textAlign: 'center' }}>
        <NodeIndexOutlined style={{ fontSize: 32, marginBottom: 12, display: 'block' }} />
        <div>敬请期待</div>
      </div>
    </div>
  );
}
