// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render } from "@testing-library/react";
import { MessageList } from "./MessageList";

const chatState = vi.hoisted(() => ({
  currentSessionId: "session-a" as string | null,
  messages: [] as Array<{ id: string; role: string; content: string; createdAt: string }>,
  isStreaming: false,
  isSessionLoading: false,
}));

vi.mock("../../store/chat", () => ({
  useChatStore: (selector: (state: typeof chatState) => unknown) => selector(chatState),
}));

vi.mock("./MessageItem", () => ({
  MessageItem: ({ message }: { message: { id: string } }) => <div data-testid={`message-${message.id}`} />,
}));

function assistant(id: string) {
  return { id, role: "assistant", content: id, createdAt: "2026-11-24T00:00:00.000Z" };
}

function scrollContainer(container: HTMLElement): HTMLElement {
  const element = container.querySelector<HTMLElement>('div[style*="overflow-y: auto"]');
  if (!element) { throw new Error("message scroll container not found"); }
  return element;
}

describe("MessageList session navigation", () => {
  let scrollHeightDescriptor: PropertyDescriptor | undefined;
  let clientHeightDescriptor: PropertyDescriptor | undefined;

  beforeEach(() => {
    scrollHeightDescriptor = Object.getOwnPropertyDescriptor(Element.prototype, "scrollHeight");
    clientHeightDescriptor = Object.getOwnPropertyDescriptor(Element.prototype, "clientHeight");
    chatState.currentSessionId = "session-a";
    chatState.messages = [assistant("a1")];
    chatState.isStreaming = false;
    chatState.isSessionLoading = false;
    Element.prototype.scrollTo = vi.fn();
    Element.prototype.scrollIntoView = vi.fn();
  });

  afterEach(() => {
    if (scrollHeightDescriptor) { Object.defineProperty(Element.prototype, "scrollHeight", scrollHeightDescriptor); }
    if (clientHeightDescriptor) { Object.defineProperty(Element.prototype, "clientHeight", clientHeightDescriptor); }
  });

  it("forces the latest message on session switch without interrupting same-session reading", () => {
    const { container, rerender } = render(<MessageList />);
    const scroller = scrollContainer(container);
    Object.defineProperties(scroller, {
      scrollHeight: { configurable: true, value: 1200 },
      clientHeight: { configurable: true, value: 240 },
    });
    vi.mocked(Element.prototype.scrollIntoView).mockClear();
    vi.mocked(Element.prototype.scrollTo).mockClear();

    fireEvent.scroll(scroller, { target: { scrollTop: 0 } });
    chatState.messages = [assistant("a1"), assistant("a2")];
    rerender(<MessageList />);
    expect(Element.prototype.scrollIntoView).not.toHaveBeenCalled();

    chatState.currentSessionId = "session-b";
    chatState.messages = [assistant("b1")];
    rerender(<MessageList />);

    expect(Element.prototype.scrollTo).toHaveBeenCalledWith({ top: 1200, behavior: "auto" });
    expect(Element.prototype.scrollIntoView).toHaveBeenCalledWith({ behavior: "auto", block: "end" });
  });

  it("resets the bottom state while loading and scrolls after messages arrive", () => {
    chatState.currentSessionId = "session-b";
    chatState.messages = [];
    chatState.isSessionLoading = true;
    const { rerender } = render(<MessageList />);
    vi.mocked(Element.prototype.scrollIntoView).mockClear();

    chatState.messages = [assistant("b1")];
    chatState.isSessionLoading = false;
    Object.defineProperties(Element.prototype, {
      scrollHeight: { configurable: true, get: () => 1200 },
      clientHeight: { configurable: true, get: () => 240 },
    });
    rerender(<MessageList />);

    expect(Element.prototype.scrollTo).toHaveBeenCalledWith({ top: 1200, behavior: "auto" });
    expect(Element.prototype.scrollIntoView).toHaveBeenCalledWith({ behavior: "auto", block: "end" });
  });
});
