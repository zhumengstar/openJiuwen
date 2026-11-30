/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema;

import java.util.List;
import java.util.Map;

/**
 * {@code chat.send} parameter contract.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.chat_send.ChatSendParams} TypedDict. In Python this is a
 * {@code TypedDict(total=False)} — all keys optional. The Java equivalent is a plain class with nullable fields;
 * callers read values via the getters, defaulting as appropriate.
 *
 * <p>Key fields:
 * <ul>
 *   <li>{@code content} — user message body (primary field; preserves {@code /skill} markers).</li>
 *   <li>{@code query} — deprecated historical dual-send field, currently same value as {@code content}.</li>
 *   <li>{@code skills} — user-selected skill names.</li>
 *   <li>{@code mode} — run mode (e.g. {@code agent.plan} / {@code code.normal} / {@code team}).</li>
 *   <li>{@code attachments} — attachment list ({@code @file} etc.).</li>
 *   <li>{@code files} — legacy file-update dict (migrating to {@code attachments}).</li>
 *   <li>{@code trusted_dirs} — trusted directory whitelist.</li>
 *   <li>{@code project_dir} / {@code cwd} / {@code workspace_dir} — directory context.</li>
 *   <li>{@code supports_user_interaction} — whether the client handles {@code ask_user} interactions.</li>
 *   <li>{@code answers} — user interaction Q&amp;A (interrupt resume scenario).</li>
 *   <li>{@code request_id} — request id (interrupt resume / answer reply correlation).</li>
 *   <li>{@code source} — source label (e.g. {@code permission_interrupt}).</li>
 *   <li>{@code is_supplement} / {@code supplement_input} — supplement request scenario.</li>
 *   <li>{@code plan_approval_kind} / {@code plan_content} / {@code plan_language} — team.plan approval.</li>
 *   <li>{@code approval_schema} / {@code evolution_meta} — evolution interrupt scenario.</li>
 *   <li>{@code activate_response} — auto_harness activation response.</li>
 *   <li>{@code team} — team-mode boolean flag.</li>
 *   <li>{@code run} / {@code cron} — run context / cron task info (Gateway-injected).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class ChatSendParams {
    private String content;
    private String query;
    private List<String> skills;
    private String mode;
    private List<Map<String, Object>> attachments;
    private Map<String, Object> files;
    private List<String> trustedDirs;
    private String projectDir;
    private String cwd;
    private String workspaceDir;
    private Boolean supportsUserInteraction;
    private String planEntrySource;
    private List<Object> answers;
    private String originalRequest;
    private String sessionId;
    private String modelName;
    private String requestId;
    private String source;
    private Boolean isSupplement;
    private String supplementInput;
    private String planApprovalKind;
    private String planContent;
    private String planLanguage;
    private String approvalSchema;
    private Map<String, Object> evolutionMeta;
    private Map<String, Object> activateResponse;
    private Boolean team;
    private Map<String, Object> run;
    private Map<String, Object> cron;

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getQuery() {
        return query;
    }

    public void setQuery(String query) {
        this.query = query;
    }

    public List<String> getSkills() {
        return skills;
    }

    public void setSkills(List<String> skills) {
        this.skills = skills;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public List<Map<String, Object>> getAttachments() {
        return attachments;
    }

    public void setAttachments(List<Map<String, Object>> attachments) {
        this.attachments = attachments;
    }

    public Map<String, Object> getFiles() {
        return files;
    }

    public void setFiles(Map<String, Object> files) {
        this.files = files;
    }

    public List<String> getTrustedDirs() {
        return trustedDirs;
    }

    public void setTrustedDirs(List<String> trustedDirs) {
        this.trustedDirs = trustedDirs;
    }

    public String getProjectDir() {
        return projectDir;
    }

    public void setProjectDir(String projectDir) {
        this.projectDir = projectDir;
    }

    public String getCwd() {
        return cwd;
    }

    public void setCwd(String cwd) {
        this.cwd = cwd;
    }

    public String getWorkspaceDir() {
        return workspaceDir;
    }

    public void setWorkspaceDir(String workspaceDir) {
        this.workspaceDir = workspaceDir;
    }

    public Boolean getSupportsUserInteraction() {
        return supportsUserInteraction;
    }

    public void setSupportsUserInteraction(Boolean supportsUserInteraction) {
        this.supportsUserInteraction = supportsUserInteraction;
    }

    public String getPlanEntrySource() {
        return planEntrySource;
    }

    public void setPlanEntrySource(String planEntrySource) {
        this.planEntrySource = planEntrySource;
    }

    public List<Object> getAnswers() {
        return answers;
    }

    public void setAnswers(List<Object> answers) {
        this.answers = answers;
    }

    public String getOriginalRequest() {
        return originalRequest;
    }

    public void setOriginalRequest(String originalRequest) {
        this.originalRequest = originalRequest;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public Boolean getIsSupplement() {
        return isSupplement;
    }

    public void setIsSupplement(Boolean isSupplement) {
        this.isSupplement = isSupplement;
    }

    public String getSupplementInput() {
        return supplementInput;
    }

    public void setSupplementInput(String supplementInput) {
        this.supplementInput = supplementInput;
    }

    public String getPlanApprovalKind() {
        return planApprovalKind;
    }

    public void setPlanApprovalKind(String planApprovalKind) {
        this.planApprovalKind = planApprovalKind;
    }

    public String getPlanContent() {
        return planContent;
    }

    public void setPlanContent(String planContent) {
        this.planContent = planContent;
    }

    public String getPlanLanguage() {
        return planLanguage;
    }

    public void setPlanLanguage(String planLanguage) {
        this.planLanguage = planLanguage;
    }

    public String getApprovalSchema() {
        return approvalSchema;
    }

    public void setApprovalSchema(String approvalSchema) {
        this.approvalSchema = approvalSchema;
    }

    public Map<String, Object> getEvolutionMeta() {
        return evolutionMeta;
    }

    public void setEvolutionMeta(Map<String, Object> evolutionMeta) {
        this.evolutionMeta = evolutionMeta;
    }

    public Map<String, Object> getActivateResponse() {
        return activateResponse;
    }

    public void setActivateResponse(Map<String, Object> activateResponse) {
        this.activateResponse = activateResponse;
    }

    public Boolean getTeam() {
        return team;
    }

    public void setTeam(Boolean team) {
        this.team = team;
    }

    public Map<String, Object> getRun() {
        return run;
    }

    public void setRun(Map<String, Object> run) {
        this.run = run;
    }

    public Map<String, Object> getCron() {
        return cron;
    }

    public void setCron(Map<String, Object> cron) {
        this.cron = cron;
    }
}
