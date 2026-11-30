/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.followup;

public record ServiceLeadOutOffer(String capabilityId, String title, String hint,
        String declineResponse, String sourceTask) {
    public ServiceLeadOutOffer(String capabilityId, String title, String hint) {
        this(capabilityId, title, hint, "", "");
    }
}
