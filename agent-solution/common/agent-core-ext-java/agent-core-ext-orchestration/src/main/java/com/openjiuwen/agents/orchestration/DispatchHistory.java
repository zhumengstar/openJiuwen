/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 重复派发检测：同一会话里，本次派发的子任务与之前某次大面积重合时给出提示，而不是再跑一遍。
 *
 * <p>与原版 workflow_run 一致：每个会话保留最近 {@value #MAX_PER_OWNER} 次派发（30 分钟内）；
 * 本次任务描述有 70% 以上、且至少 2 条与之前某次完全相同，判为重复（常见于模型想派第二批，
 * 实际参数却复制了第一批）。</p>
 *
 * <p>偏离原版（原版派发时就记下，失败的那次也算，原样重试要改写任务描述才放行）：只有真正派发出去、没有失败的那次才留在
 * 记录里。被判为重复而拦下的那次不记（之前那次还在记录里，原样重试照样被拦）；派发后执行失败或被取消的，调用方用
 * {@link #forget} 撤销记录。正在执行的派发仍算在内，同时发出的两批相同任务照旧被拦。</p>
 *
 * @since 0.1.3
 */
public final class DispatchHistory {
    static final int MAX_PER_OWNER = 10;

    static final long TTL_MILLIS = 30L * 60 * 1000;

    private static final double OVERLAP_RATIO = 0.7;

    private static final int MIN_OVERLAP = 2;

    private final Map<String, Deque<Dispatch>> byOwner = new ConcurrentHashMap<>();

    private final LongSupplier clock;

    /**
     * 以系统时钟构造。
     */
    public DispatchHistory() {
        this(System::currentTimeMillis);
    }

    /**
     * 指定时钟构造（测试用）。
     *
     * @param clock 毫秒时钟
     */
    public DispatchHistory(final LongSupplier clock) {
        this.clock = clock;
    }

    private record Dispatch(List<String> tasks, long at) {
    }

    /**
     * 检查并记录一次派发：判为重复时返回提示、不记录（这次没有派发出去）；否则记下这次派发。
     *
     * @param owner 会话键
     * @param tasks 本次各子任务的描述
     * @return 判为重复时的提示文本
     */
    public Optional<String> checkAndRecord(final String owner, final List<String> tasks) {
        List<String> current = normalized(tasks);
        long now = clock.getAsLong();
        Deque<Dispatch> history = byOwner.computeIfAbsent(owner == null ? "" : owner, ignored -> new ArrayDeque<>());
        synchronized (history) {
            history.removeIf(dispatch -> now - dispatch.at() >= TTL_MILLIS);
            for (Dispatch previous : history) {
                long overlap = current.stream().filter(previous.tasks()::contains).count();
                if (overlap >= MIN_OVERLAP && overlap >= OVERLAP_RATIO * current.size()) {
                    return Optional.of(warningText(current.size(), overlap));
                }
            }
            history.addLast(new Dispatch(List.copyOf(current), now));
            while (history.size() > MAX_PER_OWNER) {
                history.removeFirst();
            }
            return Optional.empty();
        }
    }

    /**
     * 撤销一次派发的记录（派发后执行失败或被取消时调用）：去掉本会话最近一条任务描述完全相同的记录，
     * 模型原样重试不再被判为重复。
     *
     * @param owner 会话键
     * @param tasks 那次派发的各子任务描述（与 {@link #checkAndRecord} 传入的相同）
     * @return 找到并撤销了记录为 true
     */
    public boolean forget(final String owner, final List<String> tasks) {
        List<String> current = normalized(tasks);
        Deque<Dispatch> history = byOwner.get(owner == null ? "" : owner);
        if (history == null) {
            return false;
        }
        synchronized (history) {
            Iterator<Dispatch> newestFirst = history.descendingIterator();
            while (newestFirst.hasNext()) {
                if (newestFirst.next().tasks().equals(current)) {
                    newestFirst.remove();
                    return true;
                }
            }
            return false;
        }
    }

    private static List<String> normalized(final List<String> tasks) {
        List<String> current = new ArrayList<>();
        for (String task : tasks == null ? List.<String>of() : tasks) {
            if (task != null && !task.isBlank()) {
                current.add(task.trim());
            }
        }
        return current;
    }

    private static String warningText(final int total, final long overlap) {
        return "重复派发检测：当前 " + total + " 个子Agent中有 " + overlap
                + " 个的任务描述与之前同一会话中已派发的子Agent完全相同。\n\n"
                + "这通常是因为参数传递错误：模型的文本输出描述了不同的子任务范围，但实际的 agents 参数复制了之前批次的定义。\n\n"
                + "请执行以下检查：\n"
                + "1. 回顾本批次应负责的子任务范围（与之前已派发的批次应不同）\n"
                + "2. 确认每个子Agent的 task 描述正确反映了本批次的范围，而非之前批次的\n"
                + "3. 修正 agents 参数后重新提交\n"
                + "4. 执行失败或被取消的派发不计入本检测，可以原样重试；如果确实需要重做之前已完成的任务，"
                + "请在 task 描述中明确标注（如\"重做：...\"）";
    }
}
