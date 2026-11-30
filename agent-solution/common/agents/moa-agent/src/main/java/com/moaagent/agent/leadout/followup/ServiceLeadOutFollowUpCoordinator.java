/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.followup;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.moaagent.agent.leadout.ServiceLeadOut;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * 管理服务带出快照的登记、过期校验与消费。
 *
 * @since 0.1.0
 */
public final class ServiceLeadOutFollowUpCoordinator {
    /**
     * 保存当前服务带出快照的会话状态键。
     */
    public static final String STATE_KEY = "__moa_service_lead_out_follow_up__";

    private final Settings settings;
    private final Clock clock;
    private final Object[] locks = IntStream.range(0, 64).mapToObj(index -> new Object()).toArray();

    public ServiceLeadOutFollowUpCoordinator(Settings settings) {
        this(settings, Clock.systemUTC());
    }

    public ServiceLeadOutFollowUpCoordinator(Settings settings, Clock clock) {
        this.settings = java.util.Objects.requireNonNull(settings);
        this.clock = java.util.Objects.requireNonNull(clock);
    }

    public record Settings(boolean enabled, Duration ttl) {
        public Settings {
            if (ttl == null || ttl.compareTo(Duration.ofSeconds(1)) < 0 || ttl.compareTo(Duration.ofDays(1)) > 0) {
                throw new IllegalArgumentException("Invalid service lead-out context lifetime");
            }
        }
    }

    public record State(String token, String sourceTask, long expiresAt, List<ServiceLeadOutOffer> offers,
            String displayedText) {
        public State {
            offers = List.copyOf(offers);
            boolean invalidIdentity = token == null || token.isBlank() || sourceTask == null;
            boolean invalidDisplay = displayedText == null || displayedText.length() > 4096;
            boolean invalidOffers = offers.size() > 16
                    || offers.stream().anyMatch(offer -> offer.capabilityId() == null || offer.title() == null
                            || offer.hint() == null || offer.sourceTask() == null);
            boolean duplicateOffers = offers.stream().map(ServiceLeadOutOffer::capabilityId).distinct().count()
                    != offers.size();
            if (invalidIdentity || invalidDisplay || invalidOffers || duplicateOffers) {
                throw new IllegalArgumentException("Invalid service lead-out context");
            }
        }
    }

    /**
     * 创建不启用服务带出承接的协调器。
     *
     * @return 禁用服务带出承接的协调器
     */
    public static ServiceLeadOutFollowUpCoordinator disabled() {
        return new ServiceLeadOutFollowUpCoordinator(new Settings(false, Duration.ofMinutes(5)));
    }

    /**
     * 记录已展示的服务带出内容及其来源任务。
     *
     * @param session 当前请求所属会话
     * @param sourceTask 产生服务带出的来源任务标识
     * @param displayed 已向用户展示的服务带出内容
     */
    public void register(AgentSessionApi session, String sourceTask, ServiceLeadOut displayed) {
        register(session, sourceTask, displayed, "");
    }

    /**
     * 记录已展示的服务带出内容及其来源任务。
     *
     * @param session 当前请求所属会话
     * @param sourceTask 产生服务带出的来源任务标识
     * @param displayed 已向用户展示的服务带出内容
     * @param displayedText 用户实际看到的服务带出文本
     */
    public void register(AgentSessionApi session, String sourceTask, ServiceLeadOut displayed, String displayedText) {
        if (!settings.enabled()) {
            return;
        }
        synchronized (lock(session)) {
            List<ServiceLeadOutOffer> offers = displayed.items().stream().map(item -> new ServiceLeadOutOffer(
                    item.capabilityId(), item.title(), item.hint(), item.declineResponse(),
                    item.sourceTask().isBlank() ? sourceTask : item.sourceTask())).toList();
            session.updateState(Map.of(STATE_KEY, Json.write(new State(UUID.randomUUID().toString(), sourceTask,
                    clock.millis() + settings.ttl().toMillis(), offers, displayedText))));
        }
    }

    /**
     * 清除当前会话中的服务带出状态。
     *
     * @param session 当前请求所属会话
     */
    public void clear(AgentSessionApi session) {
        synchronized (lock(session)) {
            session.updateState(Map.of(STATE_KEY, ""));
        }
    }

    /**
     * 读取当前未过期且可承接的服务带出快照。
     *
     * @param session 当前请求所属会话
     * @return 有效且未过期的服务带出快照；不可用时为空
     */
    public Optional<State> snapshot(AgentSessionApi session) {
        if (!settings.enabled()) {
            return Optional.empty();
        }
        synchronized (lock(session)) {
            Object raw = session.getState(STATE_KEY);
            if (raw == null || "".equals(raw)) {
                return Optional.empty();
            }
            if (!(raw instanceof String json) || json.length() > 65536) {
                throw new IllegalArgumentException("Invalid service lead-out context");
            }
            try {
                State state = Json.MAPPER.readValue(json, State.class);
                if (state == null || clock.millis() >= state.expiresAt()) {
                    clear(session);
                    return Optional.empty();
                }
                return Optional.of(state);
            } catch (JsonProcessingException exception) {
                throw new IllegalArgumentException("Invalid service lead-out context", exception);
            }
        }
    }

    /**
     * 校验并消费指定的服务带出快照，防止重复承接。
     *
     * @param session 当前请求所属会话
     * @param snapshot 待保存或消费的服务带出快照
     * @return 仅当快照有效且成功消费时返回 true
     */
    public boolean consume(AgentSessionApi session, State snapshot) {
        synchronized (lock(session)) {
            if (snapshot == null || !snapshot(session).filter(snapshot::equals).isPresent()) {
                return false;
            }
            clear(session);
            return true;
        }
    }

    /**
     * 构造包含服务带出展示内容与当前输入的交接上下文。
     *
     * @param state 当前服务带出的状态快照
     * @param query 本次用户输入原文
     * @return 包含展示快照、来源及当前用户输入的交接字段
     */
    public Map<String, Object> context(State state, String query) {
        return Map.of("token", state.token(), "expiresAt", state.expiresAt(), "sourceTask", state.sourceTask(),
                "displayedText", state.displayedText(), "reply", query,
                "offers", state.offers().stream().map(offer -> Map.of("capabilityId", offer.capabilityId(),
                        "title", offer.title(), "hint", offer.hint(), "declineResponse", offer.declineResponse(),
                        "sourceTask", offer.sourceTask())).toList());
    }

    private Object lock(AgentSessionApi session) {
        return locks[Math.floorMod(session.getSessionId().hashCode(), locks.length)];
    }
}
