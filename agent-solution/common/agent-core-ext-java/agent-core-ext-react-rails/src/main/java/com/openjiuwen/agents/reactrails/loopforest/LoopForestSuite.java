/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.rail.BudgetRail;
import com.openjiuwen.agents.reactrails.loopforest.rail.GraphLoopConfig;
import com.openjiuwen.agents.reactrails.loopforest.rail.GraphLoopRails;
import com.openjiuwen.agents.reactrails.loopforest.rail.SteeringProvisionRail;
import com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.ContinuationRail;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.ReAnchorRail;
import com.openjiuwen.agents.reactrails.loopforest.search.WikipediaSearchTool;
import com.openjiuwen.agents.reactrails.loopforest.search.ZhipuWebSearchTool;
import com.openjiuwen.agents.reactrails.loopforest.verification.CompletionGateRail;
import com.openjiuwen.agents.reactrails.loopforest.verification.ConvergenceEvaluator;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.rail.AgentRail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Reusable loop-forest capability suite for an existing {@link BaseAgent}.
 *
 * <p>The suite owns capability assembly only. Callers remain responsible for creating the host,
 * configuring its model and invoking it. A built suite can be installed once on a host with
 * {@link #install(BaseAgent)}. Built-in tool IDs are process-global, so a second host cannot
 * install the same tools while an earlier installation is active.
 *
 * @since 2026-09
 */
public final class LoopForestSuite {
    private static final String RESOURCE_ROOT = "/com/openjiuwen/agents/reactrails/loopforest/prompts/";
    private static final Map<BaseAgent, Boolean> ACTIVE_INSTALLATIONS = new WeakHashMap<>();

    private final Config config;

    private LoopForestSuite(Builder config) {
        this.config = new Config(config.searchApiKey, config.searchBackend,
                List.copyOf(config.extraTools), config.executor,
                config.contract, config.evaluator, config.rejectionMessage, config.forkDescription,
                config.budgetWidth, config.budgetForks, config.budgetTokens, config.goalContract,
                config.continuation, config.contextBudget, config.governorCapTokens,
                config.searchEnabled, config.forkEnabled, config.completionGate);
    }

    /**
     * Returns a suite builder with the same defaults as the experimental loop-forest agent.
     *
     * @return a mutable suite builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Explicit built-in search backends. */
    public enum BuiltinSearchBackend {
        NONE,
        WIKIPEDIA,
        ZHIPU
    }

    /**
     * Installs search, fork, governance and optional continuation capabilities on a host.
     *
     * @param host initialized agent host
     * @return handles for telemetry and runtime inspection
     */
    public Installation install(BaseAgent host) {
        Objects.requireNonNull(host, "host");
        validateConfiguration(host);
        synchronized (ACTIVE_INSTALLATIONS) {
            if (ACTIVE_INSTALLATIONS.containsKey(host)) {
                throw new IllegalStateException("loop-forest suite already installed on host: "
                        + host.getCard().getId());
            }
            return installLocked(host);
        }
    }

    private Installation installLocked(BaseAgent host) {
        List<AgentRail> rails = new ArrayList<>();
        List<String> toolIds = new ArrayList<>();
        GraphLoopRails.RegistrationSummary graph = null;
        try {
            SteeringProvisionRail steering = new SteeringProvisionRail();
            host.registerRail(steering);
            rails.add(steering);
            installTools(host, toolIds);

            SubAgentExecutor executor = config.executor != null
                    ? config.executor
                    : (input, goal) -> "sub-task not configured";
            VetoContract contract = config.contract != null ? config.contract : new VetoContract(Map.of());
            String rejection = config.rejectionMessage != null
                    ? config.rejectionMessage
                    : loadResource("veto-rejection.txt");
            graph = GraphLoopRails.registerOnto(host,
                    new GraphLoopConfig(contract, rejection, config.evaluator, executor, config.forkDescription),
                    config.forkEnabled);
            rails.addAll(graph.rails());
            toolIds.addAll(graph.toolIds());

            BudgetRail budget = config.budgetWidth > 0
                    ? new BudgetRail(config.budgetWidth, config.budgetForks, config.budgetTokens)
                    : null;
            ReAnchorRail reAnchor = config.goalContract == null
                    ? null
                    : new ReAnchorRail(config.goalContract, graph.forest(), graph.orchestrator()::lastBranchId);
            TokenGovernorRail tokenGovernor = config.contextBudget
                    ? new TokenGovernorRail(config.governorCapTokens, 0.8, 5, 0.2, 160)
                    : null;
            ContinuationRail continuation = config.continuation
                    ? new ContinuationRail(
                            config.goalContract != null ? config.goalContract.artifactPath() : "the final artifact")
                    : null;
            CompletionGateRail completionGate = config.completionGate == null
                    ? null
                    : new CompletionGateRail(config.completionGate.verifierToolName,
                            config.completionGate.successResultKey, config.completionGate.artifactPath);

            register(host, rails, budget);
            register(host, rails, reAnchor);
            register(host, rails, tokenGovernor);
            register(host, rails, continuation);
            register(host, rails, completionGate);
            // Installation 是返回值移交上层持有（登记进 ACTIVE_INSTALLATIONS，由持有方 close()/uninstall；
            // 失败路径由下方 catch 内 uninstall 清理）——S2095 把「创建后返回」误判为未关闭的局部资源
            Installation installation = new Installation(host, toolIds, rails, // NOSONAR: java:S2095
                    new ComponentHandles(graph, budget, reAnchor, tokenGovernor, continuation, completionGate));
            ACTIVE_INSTALLATIONS.put(host, Boolean.TRUE);
            return installation;
        } catch (RuntimeException | Error failure) {
            LoopForestSuite.uninstall(host, toolIds, rails);
            throw failure;
        }
    }

    private void validateConfiguration(BaseAgent host) {
        if (config.searchEnabled && config.searchBackend == BuiltinSearchBackend.NONE) {
            throw new IllegalStateException("loop-forest searchEnabled=true requires an explicit search backend");
        }
        if (config.searchEnabled && config.searchBackend == BuiltinSearchBackend.ZHIPU
                && (config.searchApiKey == null || config.searchApiKey.isBlank())) {
            throw new IllegalStateException("ZHIPU search backend requires searchApiKey");
        }
        if (config.goalContract != null && config.goalContract.writeToolName() != null
                && !config.goalContract.writeToolName().isBlank()
                && host.getAbilityManager().get(config.goalContract.writeToolName()).isEmpty()
                && config.extraTools.stream().noneMatch(
                        tool -> config.goalContract.writeToolName().equals(tool.getCard().getId()))) {
            throw new IllegalStateException("GoalContract.writeToolName='"
                    + config.goalContract.writeToolName() + "' is not available; register it on the host, "
                    + "add it with extraTool, or use writeToolName(\"\") for inline mode");
        }
    }

    private void installTools(BaseAgent host, List<String> registeredToolIds) {
        if (config.searchEnabled) {
            Tool search;
            search = config.searchBackend == BuiltinSearchBackend.WIKIPEDIA
                    ? new WikipediaSearchTool()
                    : new ZhipuWebSearchTool(config.searchApiKey);
            registerTool(host, search);
            registeredToolIds.add(search.getCard().getId());
        }
        config.extraTools.forEach(tool -> {
            registerTool(host, tool);
            registeredToolIds.add(tool.getCard().getId());
        });
    }

    private static void registerTool(BaseAgent host, Tool tool) {
        String id = tool.getCard().getId();
        if (host.getAbilityManager().get(id).isPresent()) {
            throw new IllegalStateException("loop-forest tool already registered on host: " + id);
        }
        host.getAbilityManager().add(tool.getCard());
        var result = Runner.resourceMgr().addTool(tool, null);
        if (result.isError()) {
            host.getAbilityManager().remove(id);
            throw new IllegalStateException("loop-forest process-global tool registration failed: " + id,
                    Throwable.class.cast(result.getError()));
        }
    }

    private static void register(BaseAgent host, List<AgentRail> rails, AgentRail rail) {
        if (rail != null) {
            host.registerRail(rail);
            rails.add(rail);
        }
    }

    private static void uninstall(BaseAgent host, List<String> toolIds, List<AgentRail> rails) {
        for (int i = rails.size() - 1; i >= 0; i--) {
            host.unregisterRail(rails.get(i));
        }
        for (String toolId : toolIds) {
            host.getAbilityManager().remove(toolId);
            Runner.resourceMgr().removeTool(toolId, null, TagMatchStrategy.ALL, true);
        }
    }

    private static String loadResource(String name) {
        String path = RESOURCE_ROOT + name;
        try (var input = LoopForestSuite.class.getResourceAsStream(path)) {
            if (input == null) {
                throw new IllegalStateException("prompt resource missing: " + path);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new IllegalStateException("failed to read prompt resource: " + path, e);
        }
    }

    /** Installed component handles with idempotent lifecycle management. */
    public static final class Installation implements AutoCloseable {
        private final BaseAgent host;
        private final List<String> toolIds;
        private final List<AgentRail> rails;
        private final GraphLoopRails.RegistrationSummary graph;
        private final BudgetRail budget;
        private final ReAnchorRail reAnchor;
        private final TokenGovernorRail tokenGovernor;
        private final ContinuationRail continuation;
        private final CompletionGateRail completionGate;
        private boolean uninstalled;

        private Installation(BaseAgent host, List<String> toolIds, List<AgentRail> rails,
                ComponentHandles handles) {
            this.host = host;
            this.toolIds = List.copyOf(toolIds);
            this.rails = List.copyOf(rails);
            this.graph = handles.graph();
            this.budget = handles.budget();
            this.reAnchor = handles.reAnchor();
            this.tokenGovernor = handles.tokenGovernor();
            this.continuation = handles.continuation();
            this.completionGate = handles.completionGate();
        }

        public GraphLoopRails.RegistrationSummary graph() {
            return graph;
        }

        public BudgetRail budget() {
            return budget;
        }

        public ReAnchorRail reAnchor() {
            return reAnchor;
        }

        public TokenGovernorRail tokenGovernor() {
            return tokenGovernor;
        }

        public ContinuationRail continuation() {
            return continuation;
        }

        public CompletionGateRail completionGate() {
            return completionGate;
        }

        /**
         * Removes this installation's side effects; repeated calls are harmless.
         */
        public synchronized void uninstall() {
            if (uninstalled) {
                return;
            }
            uninstalled = true;
            LoopForestSuite.uninstall(host, toolIds, rails);
            synchronized (ACTIVE_INSTALLATIONS) {
                ACTIVE_INSTALLATIONS.remove(host);
            }
        }

        @Override
        public void close() {
            uninstall();
        }
    }

    private record ComponentHandles(GraphLoopRails.RegistrationSummary graph, BudgetRail budget,
            ReAnchorRail reAnchor, TokenGovernorRail tokenGovernor, ContinuationRail continuation,
            CompletionGateRail completionGate) {
    }

    private record Config(String searchApiKey, BuiltinSearchBackend searchBackend, List<Tool> extraTools,
            SubAgentExecutor executor,
            VetoContract contract, ConvergenceEvaluator evaluator, String rejectionMessage,
            String forkDescription, int budgetWidth, int budgetForks, long budgetTokens,
            GoalContract goalContract, boolean continuation, boolean contextBudget,
            long governorCapTokens, boolean searchEnabled, boolean forkEnabled,
            CompletionGateConfig completionGate) {
    }

    private record CompletionGateConfig(String verifierToolName, String successResultKey,
            String artifactPath) {
    }

    /** Fluent configuration for optional suite capabilities. */
    public static final class Builder {
        private String searchApiKey;
        private BuiltinSearchBackend searchBackend = BuiltinSearchBackend.NONE;
        private final List<Tool> extraTools = new ArrayList<>();
        private SubAgentExecutor executor;
        private VetoContract contract;
        private ConvergenceEvaluator evaluator;
        private String rejectionMessage;
        private String forkDescription = "Fork a sub-task to explore a different direction";
        private int budgetWidth;
        private int budgetForks = 5;
        private long budgetTokens;
        private GoalContract goalContract;
        private boolean continuation;
        private boolean contextBudget;
        private long governorCapTokens = 200_000L;
        private boolean searchEnabled;
        private boolean forkEnabled = true;
        private CompletionGateConfig completionGate;

        /**
         * Configures Zhipu search when a non-blank key is supplied. Without a key, built-in
         * search is disabled by default. Select {@link BuiltinSearchBackend#WIKIPEDIA} with
         * {@link #searchBackend(BuiltinSearchBackend)} to use Wikipedia explicitly, or call
         * {@link #searchEnabled(boolean)} with {@code false} to disable a selected backend.
         *
         * @param value Zhipu API key
         * @return this builder
         */
        public Builder searchApiKey(String value) {
            this.searchApiKey = value;
            if (value != null && !value.isBlank()) {
                this.searchBackend = BuiltinSearchBackend.ZHIPU;
                this.searchEnabled = true;
            }
            return this;
        }

        /**
         * Selects the built-in search backend explicitly.
         *
         * @param value search backend
         * @return this builder
         */
        public Builder searchBackend(BuiltinSearchBackend value) {
            this.searchBackend = Objects.requireNonNull(value, "searchBackend");
            this.searchEnabled = value != BuiltinSearchBackend.NONE;
            return this;
        }

        /**
         * Controls installation of the explicitly selected built-in web_search tool.
         *
         * @param value true to install web_search; a backend must be selected first
         * @return this builder
         */
        public Builder searchEnabled(boolean value) {
            this.searchEnabled = value;
            return this;
        }

        /**
         * Controls installation of the built-in fork_subtask tool.
         *
         * @param value true to install fork_subtask
         * @return this builder
         */
        public Builder forkEnabled(boolean value) {
            this.forkEnabled = value;
            return this;
        }

        /**
         * Disables both built-in tools while retaining configured rails and extra tools.
         *
         * @return this builder
         */
        public Builder withoutBuiltinTools() {
            this.searchEnabled = false;
            this.forkEnabled = false;
            return this;
        }

        /**
         * Adds a host tool alongside the search and fork tools.
         *
         * @param tool additional host tool
         * @return this builder
         */
        public Builder extraTool(Tool tool) {
            this.extraTools.add(Objects.requireNonNull(tool, "tool"));
            return this;
        }

        /**
         * Configures execution of forked sub-goals.
         *
         * @param value branch executor
         * @return this builder
         */
        public Builder executor(SubAgentExecutor value) {
            this.executor = value;
            return this;
        }

        /**
         * Configures allowed top-level fields for write tools.
         *
         * @param value write-tool contract
         * @return this builder
         */
        public Builder contract(VetoContract value) {
            this.contract = value;
            return this;
        }

        /**
         * Configures deterministic branch scoring.
         *
         * @param value branch evaluator
         * @return this builder
         */
        public Builder evaluator(ConvergenceEvaluator value) {
            this.evaluator = value;
            return this;
        }

        /**
         * Overrides the model-visible veto response.
         *
         * @param value rejection response
         * @return this builder
         */
        public Builder rejectionMessage(String value) {
            this.rejectionMessage = value;
            return this;
        }

        /**
         * Overrides the model-visible fork tool description.
         *
         * @param value fork description
         * @return this builder
         */
        public Builder forkDescription(String value) {
            this.forkDescription = Objects.requireNonNull(value, "forkDescription");
            return this;
        }

        /**
         * Enables branch width, fork count and token budgets when width is positive.
         *
         * @param width maximum branch width
         * @param forks maximum fork count
         * @param tokens token budget
         * @return this builder
         */
        public Builder budget(int width, int forks, long tokens) {
            this.budgetWidth = width;
            this.budgetForks = forks;
            this.budgetTokens = tokens;
            return this;
        }

        /**
         * Enables goal signaling and re-anchoring.
         *
         * @param value goal contract
         * @return this builder
         */
        public Builder goalContract(GoalContract value) {
            this.goalContract = value;
            return this;
        }

        /**
         * Enables continuation after non-terminal textual responses.
         *
         * @param value whether continuation is enabled
         * @return this builder
         */
        public Builder continuation(boolean value) {
            this.continuation = value;
            return this;
        }

        /**
         * Adds a one-shot completion instruction after a deterministic verifier succeeds.
         *
         * @param verifierToolName verifier tool id
         * @param successResultKey boolean result field that signals success
         * @param artifactPath     final artifact path shown to the model
         * @return this builder
         */
        public Builder completionGate(String verifierToolName, String successResultKey,
                String artifactPath) {
            this.completionGate = new CompletionGateConfig(verifierToolName, successResultKey, artifactPath);
            return this;
        }

        /**
         * Enables measured context token governance.
         *
         * @param value whether context governance is enabled
         * @return this builder
         */
        public Builder contextBudget(boolean value) {
            this.contextBudget = value;
            return this;
        }

        /**
         * Sets the positive context token cap used when governance is enabled.
         *
         * @param value positive context token cap
         * @return this builder
         * @throws IllegalArgumentException when the cap is not positive
         */
        public Builder governorCapTokens(long value) {
            if (value <= 0) {
                throw new IllegalArgumentException("governorCapTokens must be positive: " + value);
            }
            this.governorCapTokens = value;
            return this;
        }

        /**
         * Builds an immutable suite configuration.
         *
         * @return immutable suite configuration
         */
        public LoopForestSuite build() {
            return new LoopForestSuite(this);
        }
    }
}