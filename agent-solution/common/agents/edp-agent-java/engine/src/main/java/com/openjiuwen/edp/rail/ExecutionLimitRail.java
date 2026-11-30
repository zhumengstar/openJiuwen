/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.rail;

import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具执行次数限制 Rail。
 *
 * <p>文件作用：</p>
 * <ul>
 *     <li>在工具调用前统计每个工具的调用次数。</li>
 *     <li>读取 actrule.yaml 中 tool_limits 的单工具调用上限。</li>
 *     <li>当工具调用次数超过限制时请求强制结束，避免工具循环失控。</li>
 *     <li>工具调用计数经统一 Redis 接口 HINCRBY 原子递增，支持多实例共享（FEAT-053）。</li>
 *     <li>定期清理僵尸会话 entry，防止内存泄漏。</li>
 * </ul>
 *
 * <p>对外提供的接口：</p>
 * <ul>
 *     <li>{@link #ExecutionLimitRail(ActRuleConfig)}：创建工具执行限制 Rail。</li>
 *     <li>{@link #beforeInvoke(AgentCallbackContext)}：会话开始，初始化活跃跟踪。</li>
 *     <li>{@link #beforeToolCall(AgentCallbackContext)}：工具调用前回调入口。</li>
 *     <li>{@link #afterInvoke(AgentCallbackContext)}：会话结束，清理本地跟踪。</li>
 * </ul>
 *
 * @since 2024-01-01
 */

public class ExecutionLimitRail extends AgentRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExecutionLimitRail.class);
    private static final int CLEANUP_INTERVAL = 100;
    private static final long STALE_THRESHOLD_MS = 3600000L;

    /**
     * Redis key 前缀与 TTL（常量，工具调用计数持久化到 edpa:toolcount:{sessionId}）。
     */
    private static final String REDIS_KEY_PREFIX = "edpa";
    private static final long TOOL_COUNT_TTL_SECONDS = 3600L;

    /**
     * 行为治理配置，提供 tool_limits 工具调用次数上限。
     */
    private final ActRuleConfig actrule;

    /**
     * 实例名（FEAT-042 多实例隔离用，单实例为 null）。
     * Redis key 格式在 instanceName 非空时插入实例段，单实例维持原 key 逐字节不变。
     */
    private final String instanceName;

    /**
     * 会话最后活跃时间：sessionId -> timestamp，用于定期清理僵尸 entry。
     */
    private final Map<String, Long> sessionLastActive = new ConcurrentHashMap<>();

    /**
     * 调用计数器，每 CLEANUP_INTERVAL 次触发一次清理。
     */
    private final AtomicInteger callCounter = new AtomicInteger(0);

    /**
     * 构造工具执行限制 Rail（单实例兼容，instanceName=null）。
     *
     * @param actrule 行为治理配置
     */
    public ExecutionLimitRail(ActRuleConfig actrule) {
        this(actrule, null);
    }

    /**
     * 构造工具执行限制 Rail（多实例隔离）。
     *
     * @param actrule      行为治理配置
     * @param instanceName 实例名（多实例非 null，单实例 null）
     */
    public ExecutionLimitRail(ActRuleConfig actrule, String instanceName) {
        this.actrule = actrule;
        this.instanceName = instanceName;
        setPriority(70);
    }

    /**
     * 会话开始回调：初始化会话活跃跟踪。
     * 计数通过 Redis HINCRBY 实时递增，无需从 Redis 恢复到本地。
     *
     * @param ctx OpenJiuwen 回调上下文
     */

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        String sid = resolveSid(ctx);

        // 初始化本地活跃跟踪（供僵尸会话清理使用）
        sessionLastActive.put(sid, System.currentTimeMillis());
    }

    /**
     * 工具调用前回调。
     *
     * @param ctx OpenJiuwen 回调上下文，包含工具调用信息
     */

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        int limit = getToolLimit(toolName);
        String sid = resolveSid(ctx);

        sessionLastActive.put(sid, System.currentTimeMillis());

        if (callCounter.incrementAndGet() % CLEANUP_INTERVAL == 0) {
            cleanupStaleEntries();
        }

        // 统一接口 HINCRBY 原子递增（FEAT-053：经统一装配实例，故障直接抛出）
        RuntimeRedisClient redisClient = EdpaRedisAccess.requireRedisClient();
        String key = redisKey(sid);
        long currentCount = redisClient.hincrBy(key, toolName, 1L);
        redisClient.expire(key, TOOL_COUNT_TTL_SECONDS);

        if (currentCount > limit) {
            LOGGER.info("ExecutionLimitRail: tool {} call count {} > limit {}, forcing finish", toolName, currentCount,
                    limit);
            ctx.requestForceFinish(Map.of("message", "工具调用次数已达上限"));
        }
    }

    /**
     * 会话结束回调：清理本地活跃跟踪。
     * 计数已在 beforeToolCall 中通过 Redis HINCRBY 实时写入，无需额外持久化。
     *
     * @param ctx OpenJiuwen 回调上下文
     */

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        sessionLastActive.remove(resolveSid(ctx));
    }

    /**
     * 定期清理僵尸 entry：移除超过 1 小时未活跃的会话。
     */

    private void cleanupStaleEntries() {
        long threshold = System.currentTimeMillis() - STALE_THRESHOLD_MS;
        int removed = 0;
        for (String sid : sessionLastActive.keySet()) {
            Long lastActive = sessionLastActive.get(sid);
            if (lastActive != null && lastActive < threshold) {
                sessionLastActive.remove(sid);
                removed++;
                LOGGER.warn("[ExecutionLimitRail] removed stale session: sid={}, lastActive={}", sid, lastActive);
            }
        }
        if (removed > 0) {
            LOGGER.debug("[ExecutionLimitRail] cleanup done, removed {} stale sessions, active={}",
                    removed, sessionLastActive.size());
        }
    }

    private String resolveSid(AgentCallbackContext ctx) {
        return ctx.getSession() != null ? ctx.getSession().getSessionId() : "_default";
    }

    private String redisKey(String sid) {
        // FEAT-042：多实例 instanceName 非空时插入实例段，单实例维持 "edpa:toolcount:{sid}" 逐字节不变
        return REDIS_KEY_PREFIX + ":toolcount:"
                + (instanceName != null ? instanceName + ":" : "") + sid;
    }

    /**
     * 获取指定工具的调用次数上限。
     *
     * @param toolName 工具名
     * @return 工具调用上限；未配置时返回默认值 100
     */

    private int getToolLimit(String toolName) {
        if (actrule != null && actrule.getToolLimits() != null) {
            Integer limit = actrule.getToolLimits().get(toolName);
            if (limit != null) {
                LOGGER.debug("[ExecutionLimitRail] tool '{}' limit from config: {}", toolName, limit);
                return limit;
            }
        }

        LOGGER.debug(
                "[ExecutionLimitRail] tool '{}' not configured in tool_limits, "
                        + "using default limit=100",
                toolName);
        return 100;
    }
}
