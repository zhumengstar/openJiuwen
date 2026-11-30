import { useCallback, useEffect, useState } from 'react';
import type { MutableRefObject, RefObject } from 'react';

export const CHAT_JUMP_TO_LATEST_EVENT = 'da:chat-jump-to-latest';
export const CHAT_SCROLL_STATE_EVENT = 'da:chat-scroll-state';

export function jumpToLatestChatEvent(): void {
  window.dispatchEvent(new Event(CHAT_JUMP_TO_LATEST_EVENT));
}

/**
 * The shortcut is scoped to the mounted chat view, not to the whole app.
 * Both the input button and Ctrl+End use the same event as the scroll owner.
 */
export function useJumpToLatestShortcut(): void {
  useEffect(() => {
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'End' || !event.ctrlKey || event.altKey || event.metaKey || event.shiftKey) { return; }
      event.preventDefault();
      jumpToLatestChatEvent();
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, []);
}

export function useMessageScrollPosition(
  scrollRef: RefObject<HTMLDivElement | null>,
  bottomRef: RefObject<HTMLDivElement | null>,
  isAtBottomRef: MutableRefObject<boolean>,
  enabled = true,
) {
  const [isNearBottom, setIsNearBottom] = useState(true);

  const updatePosition = useCallback(() => {
    const element = scrollRef.current;
    if (!element) { return; }
    const nearBottom = element.scrollHeight - element.scrollTop - element.clientHeight < 50;
    isAtBottomRef.current = nearBottom;
    setIsNearBottom(nearBottom);
    window.dispatchEvent(new CustomEvent(CHAT_SCROLL_STATE_EVENT, { detail: { nearBottom } }));
  }, [isAtBottomRef, scrollRef]);

  const jumpToLatest = useCallback(() => {
    if (enabled) {
      const element = scrollRef.current;
      if (element) {
        // A direct scroll avoids stale layout during a long streaming message.
        element.scrollTo({ top: element.scrollHeight, behavior: 'auto' });
      }
      bottomRef.current?.scrollIntoView({ behavior: 'auto', block: 'end' });
    }
    // The next session may still be loading, so its scroll element does not
    // exist yet. Reset the state now and let the message effect scroll later.
    isAtBottomRef.current = true;
    setIsNearBottom(true);
    window.dispatchEvent(new CustomEvent(CHAT_SCROLL_STATE_EVENT, { detail: { nearBottom: true } }));
  }, [bottomRef, enabled, isAtBottomRef, scrollRef]);

  useEffect(() => {
    if (!enabled) { return; }
    window.addEventListener(CHAT_JUMP_TO_LATEST_EVENT, jumpToLatest);
    return () => window.removeEventListener(CHAT_JUMP_TO_LATEST_EVENT, jumpToLatest);
  }, [jumpToLatest]);

  useEffect(() => {
    const element = scrollRef.current;
    if (!enabled || !element) { return; }
    updatePosition();
    // Images, markdown and collapsed timeline cards can change scrollHeight
    // without a scroll event. Re-evaluate the history affordance as well.
    if (typeof ResizeObserver !== 'undefined') {
      const observer = new ResizeObserver(updatePosition);
      observer.observe(element);
      if (element.firstElementChild) { observer.observe(element.firstElementChild); }
      return () => observer.disconnect();
    }
  }, [enabled, scrollRef, updatePosition]);

  return { isNearBottom, updatePosition, jumpToLatest };
}
