/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 用户回答等待注册表（taskId 键控，进程内）——wait-user-answer 长轮询端点
 * 与 /answer 端点的配对面。
 *
 * <p>语义：等待方按 taskId 登记/加入等待；回答端点认领成功后以回答文本完成
 * 等待；取消端点以空串释放等待（与 TS client 的 "" 兜底语义对齐）；超时由等待方
 * 自行解除并返回空串（可识别 timeout 标记随响应携带）。同一 taskId 多等待方
 * 共享同一等待（回答广播给全部等待方——同一问题的答案对它们相同）。</p>
 *
 * <p>泄漏边界：等待以超时为上限自解除；任务取消/回答后条目即移除；任务 TTL
 * 到期后条目随注册表记录一并失去引用路径（等待方已超时退出）。</p>
 *
 * @since 0.1.4
 */
public class DaAnswerWaitRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaAnswerWaitRegistry.class);

    private final ConcurrentHashMap<String, CompletableFuture<String>> waits = new ConcurrentHashMap<>();

    /**
     * 等待指定任务的回答（超时返回空）。
     *
     * @param taskId 任务 id
     * @param timeoutMs 超时毫秒数
     * @return 回答文本；超时/取消/释放为空串
     */
    public WaitOutcome await(String taskId, long timeoutMs) {
        CompletableFuture<String> future = waits.computeIfAbsent(taskId, k -> new CompletableFuture<>());
        try {
            return new WaitOutcome(future.get(timeoutMs, TimeUnit.MILLISECONDS), false);
        } catch (java.util.concurrent.TimeoutException timeout) {
            // 超时自解除：仅当仍是当前等待时移除（回答已到的并发窗口不抢删）
            waits.remove(taskId, future);
            return new WaitOutcome("", true);
        } catch (InterruptedException interrupted) {
            // 门禁纪律：不 re-interrupt，按释放处理（容器关停路径）
            waits.remove(taskId, future);
            LOGGER.debug("answer wait interrupted for task {}", taskId);
            return new WaitOutcome("", true);
        } catch (java.util.concurrent.ExecutionException failure) {
            waits.remove(taskId, future);
            LOGGER.warn("answer wait failed for task {}: {}", taskId, failure.getMessage());
            return new WaitOutcome("", true);
        }
    }

    /**
     * 回答到达（/answer 认领成功后调用）：完成全部等待方并移除条目。
     *
     * @param taskId 任务 id
     * @param answer 回答文本
     */
    public void complete(String taskId, String answer) {
        CompletableFuture<String> future = waits.remove(taskId);
        if (future != null) {
            future.complete(answer == null ? "" : answer);
        }
    }

    /**
     * 释放等待（任务取消/终态兜底）：等待方按空串解除。
     *
     * @param taskId 任务 id
     */
    public void release(String taskId) {
        complete(taskId, "");
    }

    /**
     * 当前是否有等待方（观测与测试用）。
     *
     * @param taskId 任务 id
     * @return 有等待方为 true
     */
    public boolean isWaiting(String taskId) {
        return waits.containsKey(taskId);
    }

    /**
     * 等待结果（回答文本 + 是否超时/释放标记）。
     *
     * @param answer 回答文本（超时/释放为空串）
     * @param timedOut 是否超时或被动释放
     */
    public record WaitOutcome(String answer, boolean timedOut) {
    }
}
