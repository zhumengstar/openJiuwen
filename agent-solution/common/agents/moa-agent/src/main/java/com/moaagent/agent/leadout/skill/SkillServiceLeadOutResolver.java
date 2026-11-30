/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.skill;

import com.moaagent.agent.leadout.ServiceLeadOut;
import com.moaagent.agent.leadout.ServiceLeadOutContext;
import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Cancellations;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * SkillServiceLeadOutResolver
 *
 * @since 2026-10-06
 */
public final class SkillServiceLeadOutResolver implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SkillServiceLeadOutResolver.class);

    private final Model model;
    private final String systemPrompt;
    private final SkillAssets assets;
    private final LeadOutModelContext projection;
    private final Settings settings;
    private final ThreadPoolExecutor executor;

    public SkillServiceLeadOutResolver(Model model, SkillAssets assets, LeadOutModelContext projection,
            Settings settings) {
        this(model, assets, projection, settings,
                com.moaagent.agent.support.PromptTemplates.defaultPrompt("service-lead-out"));
    }

    public SkillServiceLeadOutResolver(Model model, SkillAssets assets, LeadOutModelContext projection,
            Settings settings, String systemPrompt) {
        this.model = model;
        this.systemPrompt = com.moaagent.agent.support.PromptTemplates.requireText(systemPrompt);
        this.assets = assets;
        this.projection = projection;
        this.settings = settings;
        executor = new ThreadPoolExecutor(0, settings.concurrency(), 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "moa-lead-out");
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((worker, failure) ->
                            LOG.error("[MOA-LEAD-OUT] action=worker_failed thread={}", worker.getName(), failure));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * resolve
     *
     * @param context context
     * @return {@code Optional<ServiceLeadOut>}
     */
    public Optional<ServiceLeadOut> resolve(ServiceLeadOutContext context) {
        Future<Optional<ServiceLeadOut>> future = null;
        try {
            future = executor.submit(() -> run(projection.project(context)));
            return future.get(settings.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            throw Cancellations.propagate("MOA-LEAD-OUT resolve interrupted", exception);
        } catch (TimeoutException | RejectedExecutionException | ExecutionException exception) {
            LOG.warn("[MOA-LEAD-OUT] action=skill_unavailable errorType={}", exception.getClass().getSimpleName());
            return Optional.empty();
        } finally {
            if (future != null && !future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private Optional<ServiceLeadOut> run(String input) throws Exception {
        String id = settings.agentId() + "-" + UUID.randomUUID();
        String sessionId = "moa-lead-out:" + id;
        String workspace = Path.of(settings.workspace(), id).toString();
        try (DeepAgent agent = create(id, workspace)) {
            AgentSession child = AgentSessions.create(sessionId, Map.of(), agent.getCard());
            var inputs = Map.<String, Object>of("query", input, "conversation_id", sessionId);
            child.preRun(Map.of("inputs", inputs));
            try {
                agent.invoke(inputs, child);
            } finally {
                child.postRun();
            }
            Object raw = child.getState(LeadOutSkillRail.RESULT_KEY);
            if (!(raw instanceof String result)) {
                LOG.info("[MOA-LEAD-OUT] action=skill_result submitted=false");
                return Optional.empty();
            }
            ServiceLeadOut leadOut = Json.MAPPER.convertValue(Json.object(result).get("leadOut"),
                    ServiceLeadOut.class);
            LOG.info("[MOA-LEAD-OUT] action=skill_result submitted=true items={}", leadOut.items().size());
            return Optional.of(leadOut);
        } finally {
            Runner.release(sessionId);
        }
    }

    private DeepAgent create(String id, String workspace) {
        var submit = new LocalFunction(ToolCard.builder().name(LeadOutSkillRail.SUBMIT)
                .description("提交最多两项后续服务建议；没有建议提交空 items，不执行业务")
                .inputParams(LeadOutSkillRail.SCHEMA).build(), input -> {
                    throw new IllegalStateException("建议提交必须经过只读边界 Rail");
                });
        var config = DeepAgentConfig.builder().model(model)
                .systemPrompt(systemPrompt.stripTrailing() + "\n入口 Skill：\n" + assets.entry()).tools(List.of(submit))
                .rails(List.of(new LeadOutSkillRail(assets),
                        new SkillUseRail(List.of(assets.root()), "all", List.of(), List.of(), List.of(), true, false)))
                .maxIterations(settings.iterations()).maxParallelToolCalls(1)
                .enableTaskLoop(true).enableTaskPlanning(false).addGeneralPurposeAgent(false)
                .restrictToWorkDir(true).workspacePath(workspace).language("zh-CN").build();
        return HarnessFactory.createDeepAgent(AgentCard.builder().id(id).name(id).build(), config,
                Workspace.builder().rootPath(workspace).language("zh-CN").build());
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    public record Settings(String agentId, String workspace, int iterations, Duration timeout, int concurrency) {
        public Settings {
            if (!validIdentity(agentId, workspace) || !validBudget(iterations, timeout, concurrency)) {
                throw new IllegalArgumentException("服务带出 Skill 执行预算无效");
            }
        }

        private static boolean validIdentity(String agentId, String workspace) {
            return agentId != null && agentId.matches("[A-Za-z0-9_-]+")
                    && workspace != null && !workspace.isBlank();
        }

        private static boolean validBudget(int iterations, Duration timeout, int concurrency) {
            return iterations >= 1 && iterations <= 20 && timeout != null && !timeout.isNegative()
                    && timeout.toMillis() >= 1 && timeout.compareTo(Duration.ofSeconds(60)) <= 0
                    && concurrency >= 1 && concurrency <= 16;
        }
    }
}
