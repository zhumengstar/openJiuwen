/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema;

/**
 * {@code chat.swarmflow_reply} parameter contract.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.swarmflow_reply.SwarmflowReplyParams} TypedDict. In Python this
 * is a {@code TypedDict(total=False)} — all keys optional. The Java equivalent is a plain class with nullable fields.
 *
 * <p>A human replies to a swarmflow {@code human_session} round via these parameters. The reply travels through the
 * standard three-layer routing chain (TUI empty ack → message_handler forward → process_message dispatch) to
 * {@code handle_swarmflow_reply}, which constructs a {@code HumanAgentMessage(target="swarmflow:<run_id>:<corr>")}
 * and passes it to the server-owned Team conversation coordinator.
 *
 * <p>Key fields:
 * <ul>
 *   <li>{@code session_id} — team session id (handler uses this to locate the team runtime).</li>
 *   <li>{@code team_name} — team name (logging/debug only; handler does not consume it).</li>
 *   <li>{@code run_id} — workflow run id; constructs a run-scoped reply topic so concurrent runs don't interfere.</li>
 *   <li>{@code correlation_id} — human-machine round correlation id {@code {phase}:{label}:{turn}}, stable across resumes.</li>
 *   <li>{@code answer} — the human's raw reply body.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class SwarmflowReplyParams {
    private String sessionId;
    private String teamName;
    private String runId;
    private String correlationId;
    private String answer;

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getTeamName() {
        return teamName;
    }

    public void setTeamName(String teamName) {
        this.teamName = teamName;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public void setCorrelationId(String correlationId) {
        this.correlationId = correlationId;
    }

    public String getAnswer() {
        return answer;
    }

    public void setAnswer(String answer) {
        this.answer = answer;
    }
}
