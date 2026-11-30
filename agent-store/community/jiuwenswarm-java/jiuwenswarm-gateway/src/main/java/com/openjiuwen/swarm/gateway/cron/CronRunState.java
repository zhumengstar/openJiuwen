/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * In-memory run-state for a single cron job execution.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.cron.models.CronRunState} dataclass (in-memory only, not persisted).
 * Mutable POJO (the Python dataclass is mutable).
 *
 * @since 0.2.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CronRunState {

    @JsonProperty("run_id")
    private String runId;
    @JsonProperty("job_id")
    private String jobId;
    @JsonProperty("wake_at_iso")
    private String wakeAtIso;
    @JsonProperty("push_at_iso")
    private String pushAtIso;
    private String status = "pending";
    @JsonProperty("placeholder_sent")
    private boolean placeholderSent;
    @JsonProperty("pushed_final")
    private boolean pushedFinal;
    @JsonProperty("started_at")
    private Double startedAt;
    @JsonProperty("finished_at")
    private Double finishedAt;
    @JsonProperty("result_text")
    private String resultText;
    private String error;
    @JsonProperty("job_name")
    private String jobName;
    private String targets;
    @JsonProperty("session_id")
    private String sessionId;
    @JsonProperty("chat_type")
    private String chatType;
    private String timezone;
    @JsonProperty("exec_channel_id")
    private String execChannelId;
    @JsonProperty("exec_session_id")
    private String execSessionId;

    public CronRunState() {
    }

    public CronRunState(String runId, String jobId, String wakeAtIso, String pushAtIso) {
        this.runId = runId;
        this.jobId = jobId;
        this.wakeAtIso = wakeAtIso;
        this.pushAtIso = pushAtIso;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getJobId() {
        return jobId;
    }

    public void setJobId(String jobId) {
        this.jobId = jobId;
    }

    public String getWakeAtIso() {
        return wakeAtIso;
    }

    public void setWakeAtIso(String wakeAtIso) {
        this.wakeAtIso = wakeAtIso;
    }

    public String getPushAtIso() {
        return pushAtIso;
    }

    public void setPushAtIso(String pushAtIso) {
        this.pushAtIso = pushAtIso;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public boolean isPlaceholderSent() {
        return placeholderSent;
    }

    public void setPlaceholderSent(boolean placeholderSent) {
        this.placeholderSent = placeholderSent;
    }

    public boolean isPushedFinal() {
        return pushedFinal;
    }

    public void setPushedFinal(boolean pushedFinal) {
        this.pushedFinal = pushedFinal;
    }

    public Double getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Double startedAt) {
        this.startedAt = startedAt;
    }

    public Double getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Double finishedAt) {
        this.finishedAt = finishedAt;
    }

    public String getResultText() {
        return resultText;
    }

    public void setResultText(String resultText) {
        this.resultText = resultText;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public String getJobName() {
        return jobName;
    }

    public void setJobName(String jobName) {
        this.jobName = jobName;
    }

    public String getTargets() {
        return targets;
    }

    public void setTargets(String targets) {
        this.targets = targets;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getChatType() {
        return chatType;
    }

    public void setChatType(String chatType) {
        this.chatType = chatType;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public String getExecChannelId() {
        return execChannelId;
    }

    public void setExecChannelId(String execChannelId) {
        this.execChannelId = execChannelId;
    }

    public String getExecSessionId() {
        return execSessionId;
    }

    public void setExecSessionId(String execSessionId) {
        this.execSessionId = execSessionId;
    }
}
