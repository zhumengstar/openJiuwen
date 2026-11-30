/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import com.openjiuwen.core.multiagent.BaseTeam;
import com.openjiuwen.core.multiagent.TeamConfig;
import com.openjiuwen.core.multiagent.schema.TeamCard;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import java.io.Closeable;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Group abstraction base (L2 §4.2 row 2, Python
 * {@code agent_group/base_agent_group.py:BaseAgentGroup}) — holds the group state, derives the
 * core {@link TeamCard}/{@link TeamConfig} from {@link AgentGroupConfig}, and implements the
 * {@code BaseGroup} agent-like surface ({@code invoke}/{@code stream}) required by FEAT-002.
 *
 * <p>The module entry is the Python-parity {@link #astream(Object, AgentGroupSession, Map)};
 * the {@code BaseGroup} abstract {@code stream(Object, AgentGroupSession)} delegates to it.
 * {@code invoke} drains the stream and returns the last frame (agent-like semantics for
 * FEAT-002).</p>
 *
 * @since 0.1.1
 */
public abstract class BaseAgentGroup extends BaseTeam {
    /**
     * Group configuration (L2 D14 — caller-provided, not an assembly artifact).
     *
     * @since 0.1.1
     */
    protected final AgentGroupConfig groupConfig;

    /**
     * Registered member ids (main agent + sub agents).
     *
     * @since 0.1.1
     */
    protected final Set<String> agents = new LinkedHashSet<>();

    /**
     * Dispatch runtime created on start.
     *
     * @since 0.1.1
     */
    protected StandaloneRunner runner;

    /**
     * Group state holder saved/restored across restarts.
     *
     * @since 0.1.1
     */
    protected AgentGroupState groupState;

    /**
     * Control agent created on start.
     *
     * @since 0.1.1
     */
    protected HierarchicalControlAgent controlAgent;

    /**
     * Running flag guarded by the start/stop lifecycle.
     *
     * @since 0.1.1
     */
    protected volatile boolean running;

    /**
     * Derives the team card/config from the group config (L2 §4.2).
     *
     * @param config group configuration
     * @since 0.1.1
     */
    protected BaseAgentGroup(AgentGroupConfig config) {
        super(buildTeamCard(config), buildTeamConfig(config));
        this.groupConfig = config;
    }

    /**
     * Python {@code _build_team_card} parity — {@code TeamCard(id=group_id, name=group_name,
     * description=description or "")}.
     *
     * @param config group configuration
     * @return derived team card
     * @since 0.1.1
     */
    protected static TeamCard buildTeamCard(AgentGroupConfig config) {
        TeamCard card = new TeamCard();
        card.setId(config.getGroupId());
        card.setName(config.getGroupName());
        card.setDescription(config.getDescription() == null ? "" : config.getDescription());
        return card;
    }

    /**
     * Python {@code _build_team_config} parity — {@code max_agents = 1 + len(agents)},
     * {@code max_concurrent_messages = group_settings.max_concurrent_agents},
     * {@code message_timeout = group_settings.timeout}.
     *
     * @param config group configuration
     * @return derived team config
     * @since 0.1.1
     */
    protected static TeamConfig buildTeamConfig(AgentGroupConfig config) {
        TeamConfig teamConfig = new TeamConfig();
        teamConfig.setMaxAgents(1 + (config.getAgents() == null ? 0 : config.getAgents().size()));
        teamConfig.setMaxConcurrentMessages(config.getGroupSettings().getMaxConcurrentAgents());
        teamConfig.setMessageTimeout(config.getGroupSettings().getTimeout());
        return teamConfig;
    }

    /**
     * Python {@code start(state=None)} parity — guarded lifecycle start.
     *
     * @param state restored group state, may be null for a fresh start
     * @since 0.1.1
     */
    public abstract void start(AgentGroupState state);

    /**
     * Fresh start without restored state.
     *
     * @since 0.1.1
     */
    public void start() {
        start(null);
    }

    /**
     * Python {@code stop} parity — terminates runner/run-space/queue.
     *
     * @since 0.1.1
     */
    public abstract void stop();

    /**
     * Python {@code astream} parity — the group streaming entry (L2 §2.2).
     *
     * @param inputs user input or message payload
     * @param session session, may be null
     * @param kwargs extra loop kwargs ({@code reset_count}, {@code runtime_context}, ...)
     * @return stream data frame iterator
     * @since 0.1.1
     */
    public abstract Iterator<Object> astream(Object inputs, AgentGroupSession session,
            Map<String, Object> kwargs);

    /**
     * Two-argument convenience overload.
     *
     * @param inputs user input or message payload
     * @param session session, may be null
     * @return stream data frame iterator
     * @since 0.1.1
     */
    public final Iterator<Object> astream(Object inputs, AgentGroupSession session) {
        return astream(inputs, session, Map.of());
    }

    /**
     * Python {@code get_state} parity — save then return the group state.
     *
     * @return saved group state
     * @since 0.1.1
     */
    public abstract AgentGroupState getState();

    /**
     * Python {@code load_state} parity — restore queue/member/control-agent state from the given
     * state (L2 §2.4 uses the argument, fixing the oracle's ignore-argument quirk).
     *
     * @param state group state to restore
     * @since 0.1.1
     */
    public abstract void loadState(AgentGroupState state);

    /**
     * Python {@code create_control_agent} parity.
     *
     * @since 0.1.1
     */
    public abstract void createControlAgent();

    /**
     * Python {@code _register_agents} parity — registers main + sub agents as members
     * (idempotent: the main agent is typically also present in {@code agents}).
     *
     * @since 0.1.1
     */
    protected abstract void registerAgents();

    /**
     * Python {@code get_task_end} parity — serve layers use it to decide delete-vs-save for the
     * persisted state.
     *
     * @return true once a FINISH signal ended the task
     * @since 0.1.1
     */
    public boolean isTaskEnd() {
        return controlAgent != null && controlAgent.isTaskEnd();
    }

    /**
     * controlAgent.
     *
     * @return the control agent, null before start
     * @since 0.1.1
     */
    public HierarchicalControlAgent getControlAgent() {
        return controlAgent;
    }

    /**
     * runner.
     *
     * @return the dispatch runner, null before start
     * @since 0.1.1
     */
    public StandaloneRunner getRunner() {
        return runner;
    }

    /**
     * groupConfig.
     *
     * @return the group configuration
     * @since 0.1.1
     */
    public AgentGroupConfig getGroupConfig() {
        return groupConfig;
    }

    /**
     * isRunning.
     *
     * @return true while started
     * @since 0.1.1
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * {@code BaseGroup} agent-like surface — drains the group stream and returns the last data
     * frame (FEAT-002 invoke semantics; {@code JiuwenCoreAgentHandler#runAgent} parity).
     *
     * @param message message payload
     * @param session session, may be null
     * @return last stream data frame, null when the group produced nothing
     * @since 0.1.1
     */
    @Override
    public CompletionStage<Object> invoke(Object message, AgentSessionApi session) {
        Object last = null;
        Iterator<Object> frames = astream(message, asGroupSession(session), Map.of());
        try {
            while (frames.hasNext()) {
                last = frames.next();
            }
        } finally {
            if (frames instanceof Closeable closeable) {
                try {
                    closeable.close();
                } catch (IOException | RuntimeException e) {
                    // best-effort cleanup; the group's finally parity already stopped the group
                }
            }
        }
        return CompletableFuture.completedFuture(last);
    }

    /**
     * {@code BaseGroup} agent-like surface — the group stream data frame iterator
     * ({@code JiuwenCoreAgentHandler#runAgentStreaming} parity).
     *
     * @param message message payload
     * @param session session, may be null
     * @return stream data frame iterator
     * @since 0.1.1
     */
    @Override
    public Stream<Object> stream(Object message, AgentSessionApi session) {
        Iterator<Object> frames = astream(message, asGroupSession(session), Map.of());
        return StreamSupport.stream(
                java.util.Spliterators.spliteratorUnknownSize(frames, 0), false);
    }

    /**
     * Narrows the runner-provided session to the group session shape this group drives
     * ({@code astream} contract). Mirrors the core runner's group-session fallback: a foreign
     * session id seeds a fresh group session, {@code null} keeps the caller-supplied absence.
     *
     * @param session runner session, may be null
     * @return group session, never null when the input carried an id
     * @since 0.1.2
     */
    private static AgentGroupSession asGroupSession(AgentSessionApi session) {
        if (session instanceof AgentGroupSession groupSession) {
            return groupSession;
        }
        return AgentGroupSession.create(session != null ? session.getSessionId() : null, null);
    }

    /**
     * Shared not-initialized guard (L2 §2.2 — Python {@code MULTI_AGENT_GROUP_NOT_INITIALIZED}).
     *
     * @since 0.1.1
     */
    protected void ensureInitialized() {
        if (!running || controlAgent == null) {
            throw MultiAgentReasonCode.MULTI_AGENT_GROUP_NOT_INITIALIZED.buildError(null);
        }
    }

    /**
     * Python {@code astream} finally parity — stop the group when the dispatch iterator is
     * exhausted (covers the full-drain and interrupt paths).
     *
     * @since 0.1.1
     */
    protected final void finishStream() {
        if (running) {
            stop();
        }
    }
}
