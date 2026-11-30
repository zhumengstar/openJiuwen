/**
 * 打字机动画点：当前进行中的步骤/检索右侧显示三个跳动的小点。
 * 抽自 ivr-investment-value/ProgressBubble 内联实现，供各碎片复用，避免多处复制 keyframes。
 */
export default function TypingIndicator() {
  return (
    <>
      <style>{`
        @keyframes typing-bounce {
          0%, 80%, 100% { transform: translateY(0); opacity: 0.4; }
          40% { transform: translateY(-3px); opacity: 1; }
        }
      `}</style>
      <span style={{ display: 'inline-flex', alignItems: 'center', gap: 2, marginLeft: 4 }}>
        {[0, 1, 2].map((i) => (
          <span
            key={i}
            style={{
              width: 4,
              height: 4,
              borderRadius: '50%',
              background: 'var(--sem-primary)',
              display: 'inline-block',
              animation: `typing-bounce 1s ease-in-out ${i * 0.15}s infinite`,
            }}
          />
        ))}
      </span>
    </>
  );
}
