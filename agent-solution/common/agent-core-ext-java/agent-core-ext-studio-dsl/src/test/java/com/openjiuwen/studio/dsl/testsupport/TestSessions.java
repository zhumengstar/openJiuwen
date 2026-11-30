/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.testsupport;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;

/**
 * Minimal real node sessions for node-level tests. Core 0.1.17 components
 * (BranchRouter / LoopComponentImpl / intent executables) no longer tolerate a
 * {@code null} session the way 0.1.16 did, so node invoke/stream calls that used
 * to pass {@code null} now pass one of these.
 *
 * @since 0.1.2 (2026)
 */
public final class TestSessions {
    private TestSessions() {
    }

    /**
     * A minimal node session rooted at a fresh in-memory workflow session.
     *
     * @return node session, never null
     */
    public static NodeSessionApi node() {
        return new NodeSessionApi(new NodeSession(new WorkflowSession("test-wf"), "node_under_test"));
    }
}
