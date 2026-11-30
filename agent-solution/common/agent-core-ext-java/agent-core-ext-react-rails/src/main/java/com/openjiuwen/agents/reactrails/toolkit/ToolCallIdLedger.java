/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Stable display ids for tool calls across the runs of one task. A run interrupted for a permission confirmation is
 * resumed with a fresh stream translator, and the core either re-emits the confirmed call or only streams its result;
 * the ledger keeps each core call id's display id, the per-tool numbering and the started calls, so a resumed run
 * skips re-announcements, pairs results with the original id and keeps numbering new calls.
 *
 * <p>Runs of a task are sequential, so one translator writes at a time; methods are synchronized for visibility.</p>
 *
 * @since 0.1.3
 */
public final class ToolCallIdLedger {
    private final Map<String, String> displayIdByCoreId = new HashMap<>();
    private final Map<String, Integer> nextSeqByTool = new HashMap<>();
    private final List<Map<String, Object>> finishedCalls = new ArrayList<>();
    private final Map<String, Map<String, Object>> pendingByCoreId = new HashMap<>();
    private int runs;

    /**
     * Next sequence number for a tool name within the task (starting at 0).
     *
     * @param toolName tool name
     * @return sequence number
     */
    public synchronized int nextSeq(final String toolName) {
        return nextSeqByTool.merge(toolName, 1, Integer::sum) - 1;
    }

    /**
     * Display id already given to a core tool call id.
     *
     * @param coreId core tool call id
     * @return display id, if registered
     */
    public synchronized Optional<String> displayIdOf(final String coreId) {
        return Optional.ofNullable(displayIdByCoreId.get(coreId));
    }

    /**
     * Records a finished tool call (host-defined fields, e.g. name, input, output) so later runs of the task can
     * look back at calls made before an interruption.
     *
     * @param call finished call (copied)
     */
    public synchronized void recordFinished(final Map<String, Object> call) {
        finishedCalls.add(new LinkedHashMap<>(call));
    }

    /**
     * Records a started, not yet finished tool call and the display id given to its core id (a resumed run that only
     * streams the call's result takes the call's name and input back from here).
     *
     * @param coreId core tool call id
     * @param displayId display id given to the call
     * @param call started call (copied)
     */
    public synchronized void recordStarted(final String coreId, final String displayId,
            final Map<String, Object> call) {
        displayIdByCoreId.put(coreId, displayId);
        pendingByCoreId.put(coreId, new LinkedHashMap<>(call));
    }

    /**
     * A started call that has not finished yet, removed from the pending set (also used to clear it once finished).
     *
     * @param coreId core tool call id
     * @return copy of the started call, if one is pending
     */
    public synchronized Optional<Map<String, Object>> takePending(final String coreId) {
        return Optional.ofNullable(pendingByCoreId.remove(coreId)).map(LinkedHashMap::new);
    }

    /**
     * Tool calls finished so far in this task, in finishing order.
     *
     * @return snapshot of the finished calls
     */
    public synchronized List<Map<String, Object>> finishedCalls() {
        return List.copyOf(finishedCalls);
    }

    /**
     * Marks the start of a run.
     *
     * @return number of earlier runs (0 for the first run)
     */
    public synchronized int beginRun() {
        return runs++;
    }
}
