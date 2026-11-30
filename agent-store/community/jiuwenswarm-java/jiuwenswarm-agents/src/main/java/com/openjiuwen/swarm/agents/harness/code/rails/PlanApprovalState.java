/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.rails;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pending-approval state for one session.
 *
 * <p>Stored on the agent instance after {@code exit_plan_mode} and consumed by the
 * server layer on the next user request.
 *
 * <p>Translation of {@code PlanApprovalState} dataclass from
 * {@code jiuwenswarm/agents/harness/code/rails/code_plan_approval_rail.py}.
 */
public class PlanApprovalState {
    private boolean pending;
    private String planSlug = "";
    private String planContent = "";
    private String planPath = "";

    public PlanApprovalState() {
    }

    public PlanApprovalState(boolean pending, String planSlug, String planContent, String planPath) {
        this.pending = pending;
        this.planSlug = planSlug != null ? planSlug : "";
        this.planContent = planContent != null ? planContent : "";
        this.planPath = planPath != null ? planPath : "";
    }

    public boolean isPending() {
        return pending;
    }

    public void setPending(boolean pending) {
        this.pending = pending;
    }

    public String getPlanSlug() {
        return planSlug;
    }

    public void setPlanSlug(String planSlug) {
        this.planSlug = planSlug;
    }

    public String getPlanContent() {
        return planContent;
    }

    public void setPlanContent(String planContent) {
        this.planContent = planContent;
    }

    public String getPlanPath() {
        return planPath;
    }

    public void setPlanPath(String planPath) {
        this.planPath = planPath;
    }

    /**
     * Serialize to a JSON-friendly dict.
     *
     * @return map representation
     */
    public Map<String, Object> toDict() {
        Map<String, Object> dict = new LinkedHashMap<>();
        dict.put("pending", pending);
        dict.put("plan_slug", planSlug);
        dict.put("plan_content", planContent);
        dict.put("plan_path", planPath);
        return dict;
    }
}
