/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

/**
 * Watches the steps of one blueprint run ({@link BlueprintScheduler}): gives each step that is about to run a
 * {@link MemberActivity} record and hears when the step's branch is registered.
 *
 * @since 0.1.3
 */
public interface StepObserver {
    /**
     * A step is submitted for execution (called on the scheduling thread, before the member starts).
     *
     * @param step step about to run
     * @return the step's record (null: the step is not observed)
     */
    MemberActivity open(StepSpec step);

    /**
     * A step ended (ran or was skipped) and its trace branch is registered.
     *
     * @param outcome step outcome with its branch id
     */
    void closed(StepOutcome outcome);

    /**
     * A step failed with an exception (the run is aborted after this).
     *
     * @param step failed step
     * @param message failure text
     */
    default void failed(StepSpec step, String message) {
    }
}
