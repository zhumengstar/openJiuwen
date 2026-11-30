/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Caps the progress events of one run before they reach a client stream.
 *
 * <p>Start and end events of every member always pass (their number is bounded by the member count). Tool calls
 * pass while the member has reported fewer than {@link #TOOL_CALLS_PER_MEMBER}, the run fewer than
 * {@link #EVENTS_PER_RUN} and the current second fewer than {@link #EVENTS_PER_SECOND}; the result of a call passes
 * exactly when its call passed, so calls and results stay paired. Model reply chunks pass under the same run and
 * per-second budget, at most {@link #CHUNKS_PER_MEMBER} per member. Dropped events are counted and the count is
 * added to the member's end event as {@code suppressedEvents}. The member records themselves are not affected:
 * transcripts still list every kept tool call.</p>
 *
 * @since 0.1.3
 */
public final class MemberEventGate implements MemberActivity.Listener {
    /** Tool calls reported per member run. */
    public static final int TOOL_CALLS_PER_MEMBER = 30;

    /** Model reply chunks reported per member run. */
    public static final int CHUNKS_PER_MEMBER = 10;

    /** Run budget of tool-call and chunk events; results of passed calls always pass but are counted in it too. */
    public static final int EVENTS_PER_RUN = 240;

    /** Tool-call and chunk events reported per second. */
    public static final int EVENTS_PER_SECOND = 10;

    private static final long WINDOW_MS = 1000L;

    private final MemberActivity.Listener downstream;
    private final LongSupplier clock;
    private final Map<MemberActivity, Counters> counters = new IdentityHashMap<>();
    private int runEvents;
    private long windowStart = Long.MIN_VALUE;
    private int windowEvents;

    /**
     * Creates the gate.
     *
     * @param downstream receiver of the events that pass
     */
    public MemberEventGate(final MemberActivity.Listener downstream) {
        this(downstream, System::currentTimeMillis);
    }

    /**
     * Creates the gate with a clock (tests).
     *
     * @param downstream receiver of the events that pass
     * @param clock millisecond clock
     */
    MemberEventGate(final MemberActivity.Listener downstream, final LongSupplier clock) {
        this.downstream = Objects.requireNonNull(downstream, "downstream");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void onActivity(final MemberActivity activity, final MemberActivity.Kind kind,
            final Map<String, Object> payload) {
        if (admit(activity, kind, payload)) {
            downstream.onActivity(activity, kind, payload);
        }
    }

    private synchronized boolean admit(final MemberActivity activity, final MemberActivity.Kind kind,
            final Map<String, Object> payload) {
        Counters member = counters.computeIfAbsent(activity, key -> new Counters());
        switch (kind) {
            case TOOL_CALL:
                return count(member, member.toolCalls < TOOL_CALLS_PER_MEMBER && takeBudget(), () -> {
                    member.toolCalls++;
                    member.passedCalls.add(payload.get("seq"));
                });
            case TOOL_RESULT:
                return count(member, member.passedCalls.remove(payload.get("seq")), () -> runEvents++);
            case CHUNK:
                return count(member, member.chunks < CHUNKS_PER_MEMBER && takeBudget(), () -> member.chunks++);
            case COMPLETE:
                if (member.suppressed > 0) {
                    payload.put("suppressedEvents", member.suppressed);
                }
                return true;
            default:
                return true;
        }
    }

    private static boolean count(final Counters member, final boolean isAdmitted, final Runnable onAdmit) {
        if (isAdmitted) {
            onAdmit.run();
        } else {
            member.suppressed++;
        }
        return isAdmitted;
    }

    private boolean takeBudget() {
        if (runEvents >= EVENTS_PER_RUN) {
            return false;
        }
        long now = clock.getAsLong();
        if (windowStart == Long.MIN_VALUE || now - windowStart >= WINDOW_MS) {
            windowStart = now;
            windowEvents = 0;
        }
        if (windowEvents >= EVENTS_PER_SECOND) {
            return false;
        }
        windowEvents++;
        runEvents++;
        return true;
    }

    /** Per-member counters. */
    private static final class Counters {
        private final Set<Object> passedCalls = new HashSet<>();
        private int toolCalls;
        private int chunks;
        private int suppressed;
    }
}
