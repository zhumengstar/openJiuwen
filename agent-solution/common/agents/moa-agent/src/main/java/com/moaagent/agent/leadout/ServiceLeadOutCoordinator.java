/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.interaction.EventEmitters;
import com.moaagent.agent.interaction.FrontendEventType;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.support.Json;
import com.moaagent.agent.support.LogFields;
import com.moaagent.agent.support.RequestContextAccessor;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;

/**
 * 管理服务带出结果的构造、确定性过滤、会话保存和前端事件发送。
 *
 * @since 0.1.0
 */
public final class ServiceLeadOutCoordinator {
    /** 服务带出会话状态键。 */
    public static final String STATE_KEY = "__moa_service_lead_out__";

    private static final Logger LOGGER = LoggerFactory.getLogger(ServiceLeadOutCoordinator.class);
    private static final String EMPTY_JSON = "{\"items\":[]}";

    private final CandidatePack pack;
    private final ServiceLeadOutResolver resolver;
    private final boolean enabled;
    private final ProgressNarrationCoordinator progress;
    private final Delivery delivery;
    private final ServiceLeadOutTextProvider textProvider;
    private final ServiceLeadOutPolicy.Options policy;
    private final ServiceLeadOutFollowUpCoordinator followUp;

    public ServiceLeadOutCoordinator(CandidatePack pack, ServiceLeadOutResolver resolver) {
        this(pack, resolver, ProgressNarrationCoordinator.disabled());
    }

    public ServiceLeadOutCoordinator(CandidatePack pack, ServiceLeadOutResolver resolver,
            ProgressNarrationCoordinator progress) {
        this(pack, resolver, progress, Delivery.FRONTEND, new ServiceLeadOutTextProvider() { });
    }

    public ServiceLeadOutCoordinator(CandidatePack pack, ServiceLeadOutResolver resolver,
            ProgressNarrationCoordinator progress, Delivery delivery, ServiceLeadOutTextProvider textProvider) {
        this(pack, resolver, progress, delivery, textProvider, ServiceLeadOutPolicy.Options.DEFAULT);
    }

    public ServiceLeadOutCoordinator(CandidatePack pack, ServiceLeadOutResolver resolver,
            ProgressNarrationCoordinator progress, Delivery delivery, ServiceLeadOutTextProvider textProvider,
            ServiceLeadOutPolicy.Options policy) {
        this(pack, resolver, progress, delivery, textProvider, policy,
                ServiceLeadOutFollowUpCoordinator.disabled());
    }

    public ServiceLeadOutCoordinator(CandidatePack pack, ServiceLeadOutResolver resolver,
            ProgressNarrationCoordinator progress, Delivery delivery, ServiceLeadOutTextProvider textProvider,
            ServiceLeadOutPolicy.Options policy,
            ServiceLeadOutFollowUpCoordinator followUp) {
        this(pack, resolver, true, progress, delivery, textProvider, policy, followUp);
    }

    private ServiceLeadOutCoordinator(CandidatePack pack, ServiceLeadOutResolver resolver, boolean enabled,
            ProgressNarrationCoordinator progress, Delivery delivery, ServiceLeadOutTextProvider textProvider,
            ServiceLeadOutPolicy.Options policy,
            ServiceLeadOutFollowUpCoordinator followUp) {
        if (enabled) {
            this.pack = Objects.requireNonNull(pack, "pack");
            this.resolver = Objects.requireNonNull(resolver, "resolver");
        } else {
            this.pack = pack;
            this.resolver = resolver;
        }
        this.enabled = enabled;
        this.progress = Objects.requireNonNull(progress);
        this.delivery = Objects.requireNonNull(delivery);
        this.textProvider = Objects.requireNonNull(textProvider);
        this.policy = Objects.requireNonNull(policy);
        this.followUp = Objects.requireNonNull(followUp);
    }

    /**
     * Delivery
     *
     * @since 2026-10-06
     */
    public enum Delivery {
        FRONTEND, RESPONSE_METADATA
    }

    /**
     * 返回旧构造路径使用的空协调器。
     *
     * @return 不产生事件、不保存结果的协调器
     */
    public static ServiceLeadOutCoordinator disabled() {
        return new ServiceLeadOutCoordinator(null, context -> Optional.empty(), false,
                ProgressNarrationCoordinator.disabled(), Delivery.FRONTEND, new ServiceLeadOutTextProvider() { },
                ServiceLeadOutPolicy.Options.DEFAULT,
                ServiceLeadOutFollowUpCoordinator.disabled());
    }

    /**
     * 在完整规划成功时解析、过滤并发布服务带出。
     *
     * @param session 当前会话
     * @param plan 已完成规划
     */
    public void publish(AgentSessionApi session, StagePlan plan) {
        if (!enabled) {
            return;
        }
        if (plan.getPhase() != StagePlan.Phase.COMPLETED) {
            clear(session);
            return;
        }
        try {
            ServiceLeadOutContext context = context(session, plan);
            Optional<ServiceLeadOut> resolved;
            try (var narration = progress.start(session, NarrationStage.SERVICE_LEAD_OUT, Map.of())) {
                resolved = resolver.resolve(context);
            }
            ServiceLeadOut result = ServiceLeadOutPolicy.filter(resolved.orElse(null), context, policy);
            LOGGER.info("[MOA-LEAD-OUT] session={} action=filter delivery={} resolvedItems={} acceptedItems={}"
                            + " resolved={} accepted={}",
                    LogFields.session(session), delivery, resolved.map(value -> value.items().size()).orElse(0),
                    result.items().size(), ServiceLeadOutDiagnostics.summary(resolved.orElse(null)),
                    ServiceLeadOutDiagnostics.summary(result));
            if (result.items().isEmpty()) {
                clear(session);
                return;
            }
            save(session, result);
            if (delivery == Delivery.RESPONSE_METADATA) {
                ResponseMetadataAccessor.put(session, ServiceLeadOutMetadata.KEY, Json.object(Json.write(result)));
                LOGGER.info("[MOA-LEAD-OUT] session={} action=metadata_published items={} collected={}",
                        LogFields.session(session), result.items().size(), ServiceLeadOutDiagnostics.summary(
                                ResponseMetadataAccessor.snapshot(session).get(ServiceLeadOutMetadata.KEY)));
            } else {
                present(session, context, result);
            }
        } catch (CancellationException exception) {
            throw exception;
        } catch (IllegalArgumentException | IllegalStateException exception) {
            clear(session);
            LOGGER.warn("[MOA-LEAD-OUT] session={} action=reject kind=invalid_result errorType={}",
                    LogFields.session(session), exception.getClass().getSimpleName());
        } catch (RuntimeException exception) {
            // 未知扩展异常也必须隔离，避免推荐失败覆盖已完成的主业务。
            clear(session);
            LOGGER.warn("[MOA-LEAD-OUT] session={} action=reject kind=unexpected errorType={}",
                    LogFields.session(session),
                    exception.getClass().getSimpleName());
        }
    }

    /**
     * 清理上一轮带出结果，避免失败、取消或新请求复用旧建议。
     *
     * @param session 当前会话
     */
    public void clear(AgentSessionApi session) {
        if (enabled) {
            followUp.clear(session);
            session.updateState(Map.of(STATE_KEY, EMPTY_JSON));
            ResponseMetadataAccessor.remove(session, ServiceLeadOutMetadata.KEY);
        }
    }

    private void present(AgentSessionApi session, ServiceLeadOutContext context, ServiceLeadOut result) {
        ServiceLeadOut display = result;
        String content = "";
        try {
            var items = result.items().stream().map(item -> new ServiceLeadOutItem(item.capabilityId(), item.title(),
                    bounded(textProvider.hint(context, item), 512), item.interaction(), item.risk(),
                    item.declineResponse(), item.sourceTask())).toList();
            String customized = bounded(textProvider.content(context, result), 2048);
            display = new ServiceLeadOut(result.schema(), result.source(), result.trigger(), items);
            content = customized;
        } catch (IllegalArgumentException | IllegalStateException exception) {
            LOGGER.warn("[MOA-LEAD-OUT] action=text_fallback errorType={}", exception.getClass().getSimpleName());
        } catch (RuntimeException exception) {
            LOGGER.warn("[MOA-LEAD-OUT] action=text_failed errorType={}", exception.getClass().getSimpleName());
        }
        var items = display.items().stream().map(item -> Map.of("capabilityId", item.capabilityId(),
                "title", item.title(), "hint", item.hint(), "interaction", item.interaction())).toList();
        if (content.isBlank()) {
            content = display.items().stream().map(item -> item.hint().isBlank() ? item.title() : item.hint())
                    .filter(text -> !text.isBlank()).collect(java.util.stream.Collectors.joining("\n"));
        }
        followUp.register(session, context.taskId(), display, content);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("items", items);
        followUp.snapshot(session).ifPresent(snapshot -> data.put("serviceLeadOut", followUp.context(snapshot, "")));
        EventEmitters.emit(AgentCallbackContext.builder().session(session).build(),
                com.moaagent.agent.interaction.OutputEvent.of(FrontendEventType.SERVICE_LEAD_OUT,
                        Map.of("content", content, "data", data)), "message");
        LOGGER.info("[MOA-LEAD-OUT] session={} action=frontend_published items={} followUpPresent={} snapshot={}",
                LogFields.session(session), items.size(), data.containsKey("serviceLeadOut"),
                ServiceLeadOutDiagnostics.summary(data.get("serviceLeadOut")));
    }

    private static String bounded(String text, int maxLength) {
        if (text != null && text.length() > maxLength) {
            throw new IllegalArgumentException("服务带出展示文案超限");
        }
        return text == null ? "" : text;
    }

    private ServiceLeadOutContext context(AgentSessionApi session, StagePlan plan) {
        StagePlan.Todo trigger = plan.getTodos().stream()
                .filter(todo -> todo.getStatus() == StagePlan.Status.SUCCEEDED)
                .reduce((first, second) -> second)
                .orElseThrow();
        CandidateCard binding = trigger.getBinding();
        List<CompletedTask> completed = plan.getTodos().stream()
                .filter(todo -> todo.getStatus() == StagePlan.Status.SUCCEEDED)
                .map(todo -> new CompletedTask(todo.getId(), todo.getQuery(),
                        todo.getBinding() == null ? "" : todo.getBinding().id(),
                        todo.getBinding() == null ? "" : todo.getBinding().name(), todo.getStatus().name(),
                        todo.getResult(), todo.getResponseMetadata()))
                .toList();
        List<String> planned = plan.getTodos().stream()
                .map(StagePlan.Todo::getBinding)
                .filter(java.util.Objects::nonNull)
                .map(CandidateCard::id)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        return new ServiceLeadOutContext(session.getSessionId(), plan.getRequest(), trigger.getId(), trigger.getQuery(),
                binding == null ? "" : binding.id(), binding == null ? "" : binding.name(), trigger.getResult(),
                completed, planned, pack.cards(), RequestContextAccessor.metadata(session), "",
                delivery == Delivery.RESPONSE_METADATA ? "L2" : "L1",
                trigger.getCompletionFacts());
    }

    private static void save(AgentSessionApi session, ServiceLeadOut result) {
        session.updateState(Map.of(STATE_KEY, Json.write(result)));
    }
}
