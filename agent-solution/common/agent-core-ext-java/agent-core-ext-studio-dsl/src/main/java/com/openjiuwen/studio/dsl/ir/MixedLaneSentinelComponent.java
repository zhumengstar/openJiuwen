/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.WorkflowComponent;

import java.util.Iterator;
import java.util.List;

/**
 * Mixed parallel-lane stream sentinel (Python {@code _LaneSentinelComponent}).
 *
 * <p>When a lane has both a streaming terminal and a non-stream terminal, the lane-done is wired as
 * TRANSFORM and expects stream data. If the non-stream branch runs, this sentinel emits one empty
 * stream frame so the lane-done does not hang / fail with "no stream data in".
 *
 * @since 0.1.1
 */
public final class MixedLaneSentinelComponent extends WorkflowComponent {
    @Override
    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        return "";
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        // One empty frame — matches Python ``yield ""``.
        return List.<Object>of("").iterator();
    }
}
