import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { useRef } from 'react';
import {
  CHAT_SCROLL_STATE_EVENT,
  useJumpToLatestShortcut,
  useMessageScrollPosition,
} from './chat-navigation';
import { JumpToLatestButton } from './JumpToLatestButton';

function ScrollFixture() {
  const scrollRef = useRef<HTMLDivElement>(null);
  const bottomRef = useRef<HTMLDivElement>(null);
  const atBottomRef = useRef(true);
  const { updatePosition } = useMessageScrollPosition(scrollRef, bottomRef, atBottomRef);
  useJumpToLatestShortcut();
  return (
    <>
      <div
        data-testid="scroll-container"
        ref={scrollRef}
        onScroll={updatePosition}
        style={{ height: 100, overflowY: 'auto' }}
      >
        <div style={{ height: 600 }} />
        <div data-testid="bottom" ref={bottomRef} />
      </div>
      <JumpToLatestButton />
    </>
  );
}

describe('jump to latest chat interaction', () => {
  it('shows the action while reading history and jumps on click', () => {
    const scrollTo = vi.fn();
    const scrollIntoView = vi.fn();
    Element.prototype.scrollTo = scrollTo;
    Element.prototype.scrollIntoView = scrollIntoView;
    render(<ScrollFixture />);
    const container = screen.getByTestId('scroll-container');
    Object.defineProperties(container, {
      scrollHeight: { configurable: true, value: 600 },
      clientHeight: { configurable: true, value: 100 },
    });

    fireEvent.scroll(container, { target: { scrollTop: 100 } });
    const button = screen.getByRole('button', { name: '跳转至最新（Ctrl+End）' });
    fireEvent.click(button);

    expect(scrollTo).toHaveBeenCalledWith({ top: 600, behavior: 'auto' });
    expect(scrollIntoView).toHaveBeenCalledWith({ behavior: 'auto', block: 'end' });
    expect(screen.queryByRole('button', { name: '跳转至最新（Ctrl+End）' })).not.toBeInTheDocument();
  });

  it('uses Ctrl+End without moving focus or inserting text', () => {
    const scrollTo = vi.fn();
    Element.prototype.scrollTo = scrollTo;
    Element.prototype.scrollIntoView = vi.fn();
    render(<ScrollFixture />);
    const container = screen.getByTestId('scroll-container');
    Object.defineProperties(container, {
      scrollHeight: { configurable: true, value: 600 },
      clientHeight: { configurable: true, value: 100 },
    });
    const input = document.createElement('textarea');
    document.body.appendChild(input);
    input.focus();
    const event = new KeyboardEvent('keydown', { key: 'End', ctrlKey: true, cancelable: true });
    window.dispatchEvent(event);

    expect(event.defaultPrevented).toBe(true);
    expect(scrollTo).toHaveBeenCalledWith({ top: 600, behavior: 'auto' });
    expect(document.activeElement).toBe(input);
    input.remove();
  });

  it('hides the action when the user is already near the latest interaction', () => {
    render(<ScrollFixture />);
    const container = screen.getByTestId('scroll-container');
    Object.defineProperties(container, {
      scrollHeight: { configurable: true, value: 600 },
      clientHeight: { configurable: true, value: 100 },
    });
    fireEvent.scroll(container, { target: { scrollTop: 480 } });

    expect(screen.queryByRole('button', { name: '跳转至最新（Ctrl+End）' })).not.toBeInTheDocument();
  });

  it('also accepts the shared scroll-state event used by the message list', async () => {
    render(<JumpToLatestButton />);
    fireEvent(window, new CustomEvent(CHAT_SCROLL_STATE_EVENT, { detail: { nearBottom: false } }));
    expect(await screen.findByRole('button', { name: '跳转至最新（Ctrl+End）' })).toBeInTheDocument();
    fireEvent(window, new CustomEvent(CHAT_SCROLL_STATE_EVENT, { detail: { nearBottom: true } }));
    expect(screen.queryByRole('button', { name: '跳转至最新（Ctrl+End）' })).not.toBeInTheDocument();
  });
});
