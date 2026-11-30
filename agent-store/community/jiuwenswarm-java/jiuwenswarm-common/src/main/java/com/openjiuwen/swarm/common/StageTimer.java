/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Per-stage timing for a linear sequence of steps on a hot path, mirroring
 * {@code jiuwenswarm/common/stage_timer.py}.
 *
 * <p>Written for the places where a single log line reports one aggregate number
 * ({@code "prepare_ms=136.1"}) and the next question is always "which step".
 * Marking each step turns that one number into a breakdown without scattering
 * timestamp bookkeeping through the code being measured.
 *
 * <p>The renderer emits stages in execution order and keeps the whole breakdown
 * on one line, so a slow turn can be read straight out of the log stream.
 *
 * <p>Not thread-safe and not reusable across passes: construct one per pass, at
 * the point where the measured work begins.
 *
 * @since 0.3.0
 */
public final class StageTimer {

    private final long startedAt;
    private long stageStartedAt;
    private final List<Stage> stages = new ArrayList<>();

    /** Start the clock for the first stage. */
    public StageTimer() {
        this.startedAt = System.nanoTime();
        this.stageStartedAt = this.startedAt;
    }

    /**
     * Close the current stage and open the next one.
     *
     * @param stage name of the stage that just finished; repeat names are kept
     *             as separate entries rather than merged, so a loop that marks
     *             the same name shows each pass
     */
    public void mark(String stage) {
        long now = System.nanoTime();
        double elapsedMs = (now - this.stageStartedAt) / 1_000_000.0;
        this.stages.add(new Stage(stage, elapsedMs));
        this.stageStartedAt = now;
    }

    /**
     * Return milliseconds elapsed since construction.
     *
     * @return total elapsed time, including any work after the last {@link #mark}
     */
    public double totalMs() {
        return (System.nanoTime() - this.startedAt) / 1_000_000.0;
    }

    /**
     * Render the recorded stages as a single-line {@code name=ms} breakdown.
     *
     * @param slowestFirst order stages by descending duration instead of
     *                     execution order
     * @return space-separated {@code name=ms} pairs, empty when nothing was marked
     */
    public String render(boolean slowestFirst) {
        List<Stage> copy = new ArrayList<>(this.stages);
        if (slowestFirst) {
            copy.sort(Comparator.comparingDouble((Stage s) -> s.elapsedMs).reversed());
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < copy.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            Stage s = copy.get(i);
            sb.append(s.name).append('=').append(String.format("%.1f", s.elapsedMs));
        }
        return sb.toString();
    }

    /** Convenience overload — render in execution order. */
    public String render() {
        return render(false);
    }

    private record Stage(String name, double elapsedMs) {
    }
}
