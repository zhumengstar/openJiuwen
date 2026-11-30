/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import com.openjiuwen.core.controller.modules.EventHandler;
import com.openjiuwen.core.controller.modules.EventHandlerInput;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Protects queued DeepAgent tasks and their business callbacks, including after outer timeout. */
final class SkillDeepAgentExecution {
    private static final WeakIdentityMap<DeepAgent, DispatchTracker> DISPATCHES = new WeakIdentityMap<>();

    private SkillDeepAgentExecution() {
    }

    static Runnable protect(Object actual, SkillInvocationGuard.InvocationContext invocation) {
        if (!(actual instanceof DeepAgent deep)) {
            return () -> {
            };
        }
        deep.ensureInitialized();
        if (deep.getEventQueue() == null || deep.getEventHandler() == null) {
            return () -> {
            };
        }
        DispatchTracker tracker = DISPATCHES.computeIfAbsent(deep, DispatchTracker::new);
        keepCompletionLast(deep, tracker);
        tracker.invocation(invocation);
        // EventQueue subscriptions resolve the mutable handler at dispatch time. Runtime setup
        // keeps its queue, but refresh this decorator for a recreated public task-loop runtime.
        deep.getEventQueue().setEventHandler(new DispatchHandler(deep.getEventHandler(), tracker, deep));
        int baseline = tracker.active();
        return () -> tracker.awaitChildren(baseline);
    }

    private static void keepCompletionLast(DeepAgent deep, DispatchTracker tracker) {
        // Core iterates task-iteration rails in registration order. Keep this final after every
        // configured business rail; neither the tracker nor the global map owns the DeepAgent.
        for (DeepAgentRail old : deep.findRailsByType(CompletionRail.class)) {
            deep.unregisterRail(old).join();
        }
        deep.registerRail(new CompletionRail(tracker)).join();
    }

    private record Round(String sessionId, int round) {
        private static Round input(EventHandlerInput input) {
            if (input == null || input.getSession() == null || input.getEvent() == null) {
                throw new IllegalStateException("Protected DeepAgent dispatch requires a session and round");
            }
            return of(input.getSession(), input.getEvent().getMetadata().get("_handler_round_id"));
        }

        private static Round of(AgentSessionApi session, Object round) {
            if (session == null || session.getSessionId() == null || !(round instanceof Number number)) {
                throw new IllegalStateException("Protected DeepAgent dispatch requires a session and round");
            }
            return new Round(session.getSessionId(), number.intValue());
        }
    }

    private static final class DispatchTracker {
        private final Map<Round, SkillInvocationGuard.InvocationUsage> pending = new HashMap<>();
        private volatile SkillInvocationGuard.InvocationContext invocation;

        void invocation(SkillInvocationGuard.InvocationContext value) {
            this.invocation = Objects.requireNonNull(value, "value");
        }

        SkillInvocationGuard.InvocationContext invocation() {
            SkillInvocationGuard.InvocationContext value = invocation;
            if (value == null) {
                throw new IllegalStateException("DeepAgent dispatch has no active invocation protection");
            }
            return value;
        }

        synchronized int active() {
            return pending.size();
        }

        synchronized void add(Round round, SkillInvocationGuard.InvocationUsage usage) {
            if (pending.putIfAbsent(round, usage) != null) {
                usage.close();
                throw new IllegalStateException("DeepAgent round is already protected");
            }
        }

        synchronized void complete(Round round) {
            SkillInvocationGuard.InvocationUsage usage = pending.remove(round);
            if (usage != null) {
                try {
                    usage.close();
                } finally {
                    notifyAll();
                }
            }
        }

        void awaitChildren(int baseline) {
            synchronized (this) {
                while (pending.size() > baseline) {
                    try {
                        wait();
                    } catch (InterruptedException cancellation) {
                        // Cancellation remains a request; completion is still required.
                    }
                }
            }
        }
    }

    private static final class CompletionRail extends DeepAgentRail {
        private final DispatchTracker tracker;

        private CompletionRail(DispatchTracker tracker) {
            this.tracker = tracker;
        }

        @Override
        public void afterTaskIteration(CallbackContext context) {
            Object session = context.get("session");
            if (!(session instanceof AgentSessionApi api)) {
                throw new IllegalStateException("Protected DeepAgent completion requires its session");
            }
            Object round = context.get("_handler_round_id");
            if (round == null) {
                round = context.get("round");
            }
            tracker.complete(Round.of(api, round));
        }
    }

    private static final class DispatchHandler extends EventHandler {
        private final EventHandler delegate;
        private final DispatchTracker tracker;
        private final DeepAgent deep;

        private DispatchHandler(EventHandler delegate, DispatchTracker tracker, DeepAgent deep) {
            this.delegate = delegate;
            this.tracker = tracker;
            this.deep = deep;
        }

        @Override
        public Map<String, Object> handleInput(EventHandlerInput input) {
            // DeepAgent.stream drains queued harness configurations after protect(). Their newly
            // loaded business rails must also finish before this dispatch token is released.
            keepCompletionLast(deep, tracker);
            Round round = Round.input(input);
            var usage = tracker.invocation().retain(deep.getAgent());
            tracker.add(round, usage);
            boolean hasTaskManager = delegate.getTaskManager() != null;
            // Unknown exceptions may happen after submission; keep the token failclosed.
            Map<String, Object> result = delegate.handleInput(input);
            if (!hasTaskManager && result != null && "failed".equals(result.get("status"))) {
                // With no TaskManager the stock handler cannot add a task. Other failures may
                // happen after addTask's notification, so their unknown lifetime stays protected.
                tracker.complete(round);
            }
            return result;
        }

        @Override
        public Map<String, Object> handleTaskInteraction(EventHandlerInput input) {
            return delegate.handleTaskInteraction(input);
        }

        @Override
        public Map<String, Object> handleTaskCompletion(EventHandlerInput input) {
            return delegate.handleTaskCompletion(input);
        }

        @Override
        public Map<String, Object> handleTaskFailed(EventHandlerInput input) {
            return delegate.handleTaskFailed(input);
        }

        @Override
        public Map<String, Object> handleFollowUp(EventHandlerInput input) {
            return delegate.handleFollowUp(input);
        }

        @Override
        public int prepareRound() {
            return delegate.prepareRound();
        }

        @Override
        public Map<String, Object> waitCompletion(Double timeout) {
            return delegate.waitCompletion(timeout);
        }

        @Override
        public void onAbort() {
            delegate.onAbort();
        }
    }
}
