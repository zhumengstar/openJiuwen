package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fake-timer harness (SKILL §4.3). Advances a virtual clock; due tasks run
 * <em>synchronously on the calling thread</em> so fiber-state sequencing is
 * deterministic. {@code vi.advanceTimersByTimeAsync} flushes microtasks
 * automatically; here we run inline.
 */
public final class FakeScheduler implements Scheduler {

    private final AtomicLong clock = new AtomicLong(0);
    private final PriorityQueue<Task> queue = new PriorityQueue<>(
            Comparator.comparingLong(t -> t.dueAt));

    @Override
    public Cancellable setTimeout(Runnable task, long delayMillis) {
        Task t = new Task(clock.get() + delayMillis, task, 0);
        queue.add(t);
        return new FakeCancellable(t);
    }

    @Override
    public Cancellable setInterval(Runnable task, long delayMillis) {
        Task t = new Task(clock.get() + delayMillis, task, delayMillis);
        queue.add(t);
        return new FakeCancellable(t);
    }

    @Override
    public CompletableFuture<Void> delay(long delayMillis) {
        CompletableFuture<Void> fut = new CompletableFuture<>();
        Task t = new Task(clock.get() + delayMillis, () -> fut.complete(null), 0);
        queue.add(t);
        fut.whenComplete((v, e) -> t.cancelled = true);
        return fut;
    }

    @Override
    public long now() {
        return clock.get();
    }

    /**
     * TS {@code vi.runAllTimersAsync()} — run due and all future tasks until empty.
     */
    public void runAllTimers() {
        while (!queue.isEmpty()) {
            Task t = queue.poll();
            if (t.cancelled) continue;
            clock.set(t.dueAt);
            t.runnable.run();
            if (t.period > 0 && !t.cancelled) {
                Task next = new Task(t.dueAt + t.period, t.runnable, t.period);
                queue.offer(next);
            }
        }
    }

    public void advance(long millis) {
        long target = clock.get() + millis;
        while (!queue.isEmpty() && queue.peek().dueAt <= target) {
            Task t = queue.poll();
            if (t.cancelled) continue;
            clock.set(t.dueAt);
            t.runnable.run();
            if (t.period > 0 && !t.cancelled) {
                Task next = new Task(t.dueAt + t.period, t.runnable, t.period);
                queue.add(next);
            }
        }
        clock.set(target);
    }

    /**
     * Advance the virtual clock by {@code millis}, running any tasks that come
     * due in order. Re-schedules interval tasks at their next period.
     */

    public void runAll() {
        while (!queue.isEmpty()) {
            Task t = queue.poll();
            if (t.cancelled) continue;
            clock.set(t.dueAt);
            t.runnable.run();
            if (t.period > 0 && !t.cancelled) {
                queue.add(new Task(t.dueAt + t.period, t.runnable, t.period));
            }
        }
    }

    public void setNow(long now) {
        clock.set(now);
    }

    public int pendingCount() {
        return queue.size();
    }

    private static final class Task {
        final long dueAt;
        final Runnable runnable;
        final long period; // 0 = one-shot
        boolean cancelled;

        Task(long dueAt, Runnable runnable, long period) {
            this.dueAt = dueAt;
            this.runnable = runnable;
            this.period = period;
        }
    }

    private record FakeCancellable(Task task) implements Cancellable {

        @Override
            public void cancel() {
                task.cancelled = true;
            }
        }
}
