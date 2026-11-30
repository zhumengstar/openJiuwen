/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.deepagent.IntentDeepAgentBinder;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.agents.intent.spi.TaskCountRecognizer;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Explicit, idempotent installation; the legacy Binder remains independently usable.
 *
 * @since 0.1.1
 */
public final class FastIntentDeepAgentBinder {
    // Binding metadata only: no request, query, continuation, or session state is stored here.
    private static final Map<DeepAgent, Binding> BINDINGS = new WeakHashMap<>();

    private final IntentDeepAgentBinder slowBinder;

    public FastIntentDeepAgentBinder() {
        this(new IntentDeepAgentBinder());
    }

    public FastIntentDeepAgentBinder(IntentDeepAgentBinder slowBinder) {
        this.slowBinder = Objects.requireNonNull(slowBinder, "slowBinder");
    }

    /**
     * Registers fast-intent routing around the supplied DeepAgent model and intent suite.
     *
     * @param agent DeepAgent receiving the fast-intent integration
     * @param binding explicit suite, model and routing dependencies
     */
    public void bind(DeepAgent agent, FastIntentBinding binding) {
        Objects.requireNonNull(binding, "binding");
        FastIntentConfig config = Objects.requireNonNull(binding.config(), "config");
        if (!config.enabled()) {
            return;
        }
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(binding.suite(), "suite");
        Objects.requireNonNull(binding.delegateModel(), "delegateModel");
        Objects.requireNonNull(binding.recognizer(), "recognizer");
        Objects.requireNonNull(binding.matcher(), "matcher");
        var suite = binding.suite();
        var delegate = binding.delegateModel();
        var recognizer = binding.recognizer();
        var matcher = binding.matcher();
        Binding requested = new Binding(suite, config, delegate, recognizer, matcher);
        synchronized (BINDINGS) {
            Binding previous = BINDINGS.get(agent);
            if (previous != null) {
                if (!previous.sameAs(requested)) {
                    throw new IllegalStateException("DeepAgent already has a different fast intent binding");
                }
                return;
            }
            if (agent.getAgent().getAbilityManager().get("a2a_delegate").isEmpty()) {
                throw new IllegalStateException("Declare a2a_delegate and install its execution Rail before binding");
            }
            FastIntentModelBridge bridge = new FastIntentModelBridge(delegate);
            slowBinder.bind(agent, suite);
            agent.getAgent().registerRail(new FastIntentRail(suite, config, recognizer, matcher));
            agent.getAgent().registerRail(new FastIntentResultRail(config.syntheticToolCallPrefix()));
            agent.getAgent().setLlm(bridge);
            BINDINGS.put(agent, requested);
        }
    }

    private record Binding(IntentSuite suite, FastIntentConfig config, Model delegate, TaskCountRecognizer recognizer,
            IntentMatcher matcher) {
        boolean sameAs(Binding other) {
            return suite == other.suite && config.equals(other.config) && delegate == other.delegate
                    && recognizer == other.recognizer && matcher == other.matcher;
        }
    }
}
