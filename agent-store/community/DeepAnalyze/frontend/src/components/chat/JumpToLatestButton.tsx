import { ArrowDownToLine } from 'lucide-react';
import { useEffect, useState } from 'react';
import { CHAT_SCROLL_STATE_EVENT, jumpToLatestChatEvent } from './chat-navigation';

/** Compact action anchored above the message composer, visible only while reading history. */
export function JumpToLatestButton() {
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const handleScrollState = (event: Event) => {
      setVisible(!(event as CustomEvent<{ nearBottom: boolean }>).detail.nearBottom);
    };
    window.addEventListener(CHAT_SCROLL_STATE_EVENT, handleScrollState);
    return () => window.removeEventListener(CHAT_SCROLL_STATE_EVENT, handleScrollState);
  }, []);
  if (!visible) { return null; }
  return (
    <div style={styles.container}>
      <button
        type="button"
        aria-label="跳转至最新（Ctrl+End）"
        title="跳转至最新（Ctrl+End）"
        onClick={jumpToLatestChatEvent}
        style={styles.button}
      >
        <ArrowDownToLine size={14} />
        <span>跳转至最新（Ctrl+End）</span>
      </button>
    </div>
  );
}

const styles: Record<string, React.CSSProperties> = {
  container: {
    display: 'flex',
    justifyContent: 'center',
    marginBottom: 'var(--space-2)',
  },
  button: {
    display: 'inline-flex',
    alignItems: 'center',
    gap: 6,
    padding: '5px 10px',
    border: '1px solid var(--border-primary)',
    borderRadius: 'var(--radius-xl)',
    background: 'var(--surface-primary)',
    color: 'var(--text-secondary)',
    fontSize: 'var(--text-xs)',
    cursor: 'pointer',
    boxShadow: 'var(--shadow-sm)',
  },
};
