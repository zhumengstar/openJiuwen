/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.AgentMessageQueue;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.RunState;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Regressions for the state round trip (L2 §4.6): non-Map member states survive the serialized
 * envelope wrapping, and a member whose {@code loadState} fails aborts the whole restore
 * (oracle parity — {@code JiuWenBaseException(-1, ...)}, only a missing member is skipped).
 *
 * @since 0.1.1
 */
class RunStateTest {
    private static MemberAgent echoState(AtomicReference<Object> lastRestored) {
        return new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                return List.of().iterator();
            }

            @Override
            public Object getState() {
                return lastRestored.get() == null ? "initial" : lastRestored.get();
            }

            @Override
            public void loadState(Object state) {
                lastRestored.set(state);
            }
        };
    }

    @Test
    void nonMapMemberStateRoundTripsThroughTheEnvelopeWrap() {
        record Checkpoint(String node, int turn) {
        }
        Checkpoint checkpoint = new Checkpoint("n1", 3);
        AtomicReference<Object> lastRestored = new AtomicReference<>();
        MemberAgent member = new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                return List.of().iterator();
            }

            @Override
            public Object getState() {
                return checkpoint;
            }

            @Override
            public void loadState(Object state) {
                lastRestored.set(state);
            }
        };
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> member).build());
        runner.start();
        runner.getMemberInstanceManager().getMemberInstance("main").orElseThrow().loadState("activate");

        // serialize → deserialize → restore: the {type,data} envelope must be unwrapped so the
        // member receives the original record, not the wrapper map
        RunState restored = RunState.fromDict(runner.getState().toDict());
        restored.restoreRunnerState(new AgentMessageQueue(), runner.getMemberInstanceManager());

        assertThat(lastRestored.get()).isEqualTo(checkpoint);
        runner.stop(true);
    }

    @Test
    void memberLoadStateFailureAbortsTheRestore() {
        MemberAgent broken = new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                return List.of().iterator();
            }

            @Override
            public Object getState() {
                return "saved-checkpoint";
            }

            @Override
            public void loadState(Object state) {
                throw new IllegalStateException("checkpoint incompatible after upgrade");
            }
        };
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> broken).build());
        runner.start();
        // activate the member WITHOUT calling loadState (the broken member always throws there);
        // a dispatch would also lazily instantiate it, but getState() needs it active
        runner.getMemberInstanceManager().getMemberInstance("main").orElseThrow();
        RunState state = runner.getState();
        runner.stop(true);

        StandaloneRunner restored = new StandaloneRunner();
        restored.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> broken).build());
        assertThatThrownBy(() -> restored.loadState(state))
                .isInstanceOf(BaseError.class)
                .satisfies(e -> {
                    assertThat(e).isInstanceOf(BaseError.class);
                    if (e instanceof BaseError baseError) {
                        assertThat(baseError.getParams().get("reason_code"))
                                .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.name());
                        assertThat(baseError.getMessage()).contains("main");
                    }
                });
    }
}
