/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.handlers;

import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.WorkflowProgress;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** Process-local bounded workflow event source for coordinator and engine adapters. */
public final class BoundedWorkflowEventSource implements WorkflowEventSource {
    public static final int DEFAULT_CAPACITY = 64;

    private static final WorkflowProgress END = new WorkflowProgress();
    private final ArrayBlockingQueue<WorkflowProgress> events;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();

    public BoundedWorkflowEventSource() {
        this(DEFAULT_CAPACITY);
    }

    public BoundedWorkflowEventSource(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.events = new ArrayBlockingQueue<>(capacity);
    }

    @Override
    public void start() {
        if (stopped.get()) {
            throw new IllegalStateException("Workflow event source is already stopped");
        }
        started.set(true);
    }

    /** Publish one event without allowing an unbounded producer backlog. */
    public void publish(WorkflowProgress event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        if (!started.get() || stopped.get()) {
            throw new IllegalStateException("Workflow event source is not active");
        }
        if (!events.offer(event)) {
            events.poll();
            if (!events.offer(event)) {
                throw new IllegalStateException("Unable to enqueue workflow event");
            }
        }
    }

    @Override
    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        started.set(false);
        while (!events.offer(END)) {
            events.poll();
        }
    }

    @Override
    public Iterable<WorkflowProgress> events() {
        return () -> new Iterator<>() {
            private WorkflowProgress next;
            private boolean complete;

            @Override
            public boolean hasNext() {
                if (complete) {
                    return false;
                }
                if (next == null) {
                    try {
                        next = events.take();
                    } catch (InterruptedException ignored) {
                        complete = true;
                        return false;
                    }
                }
                if (next == END) {
                    next = null;
                    complete = true;
                    return false;
                }
                return true;
            }

            @Override
            public WorkflowProgress next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                WorkflowProgress current = next;
                next = null;
                return current;
            }
        };
    }
}
