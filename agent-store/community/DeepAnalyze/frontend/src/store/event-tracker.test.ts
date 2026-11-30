import { describe, expect, it } from "vitest";
import { EventTracker } from "./event-tracker";

describe("EventTracker turn usage", () => {
  it("records a complete usage event without inventing a price", () => {
    const tracker = new EventTracker();

    tracker.turnUsage(2, {
      inputTokens: 120,
      outputTokens: 80,
      cacheReadTokens: 40,
      cacheCreationTokens: 10,
    });

    const events = tracker.snapshot();
    expect(events).toHaveLength(1);
    expect(events[0].type).toBe("usage");
    expect(events[0].status).toBe("complete");
    expect(events[0].meta?.turn).toBe(2);
    expect(events[0].meta?.usage).toEqual({
      inputTokens: 120,
      outputTokens: 80,
      cacheReadTokens: 40,
      cacheCreationTokens: 10,
    });
  });

  it("preserves backend-provided estimated cost", () => {
    const tracker = new EventTracker();

    tracker.turnUsage(1, {
      inputTokens: 100,
      outputTokens: 50,
      estimatedCostUsd: 0.00042,
    });

    expect(tracker.snapshot()[0].meta?.usage?.estimatedCostUsd).toBe(0.00042);
  });
});
