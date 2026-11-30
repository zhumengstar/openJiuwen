/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.util.List;
import java.util.Set;

/**
 * SkillDev module data models — public enums + suspension-point set.
 *
 * <p>Mirrors the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/schema.py}
 * (669 lines). The dataclass-based records (SkillDevEvent,
 * SkillDevState, EvalCase, EvalSet, ...) and the suspension-config
 * pull helpers are left for follow-up commits because the
 * stateful fields interlock with the SkillDev pipeline body.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Enums: migrated.</li>
 *   <li>{@code SUSPENSION_POINTS} set: migrated.</li>
 *   <li>Data records: {@code blocked-by-implementation}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevEnums {

    private SkillDevEnums() {
    }

    /**
     * Pipeline stages. Mirrors Python's
     * {@code class SkillDevStage(str, Enum)}.
     */
    public enum SkillDevStage {
        INIT,
        PLAN,
        PLAN_CONFIRM,
        GENERATE,
        VALIDATE,
        TEST_DESIGN,
        TEST_RUN,
        EVALUATE,
        REVIEW,
        IMPROVE,
        PACKAGE,
        DESC_OPTIMIZE_CONFIRM,
        DESC_OPTIMIZE,
        COMPLETED,
        ERROR;

        /** The string form of the stage (Python: {@code str(self)}). */
        public String stageName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** True for the three suspension points that wait on user input. */
        public boolean isSuspension() {
            return this == PLAN_CONFIRM || this == REVIEW || this == DESC_OPTIMIZE_CONFIRM;
        }
    }

    /**
     * Task entry mode. Mirrors Python's
     * {@code class SkillDevTaskMode(str, Enum)}.
     */
    public enum SkillDevTaskMode {
        CREATE,
        CREATE_WITH_RESOURCES,
        MODIFY,
        IMPROVE;

        public String modeName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * Event type. Mirrors Python's
     * {@code class SkillDevEventType(str, Enum)} with all 12 values
     * grouped by purpose.
     */
    public enum SkillDevEventType {
        // Flow control
        STAGE_CHANGED,
        PROGRESS,
        ERROR,
        // Conversation-stream interaction
        AGENT_THINKING,
        TEST_PROGRESS,
        // Structured UI drivers
        CONFIRM_REQUEST,
        TODOS_UPDATE,
        ARTIFACT_READY,
        // Data carriers
        EVAL_READY,
        VALIDATE_RESULT,
        DESC_OPT_READY;

        public String typeName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * Set of stages that pause the pipeline and wait on user input.
     * Mirrors Python's {@code SUSPENSION_POINTS = frozenset({...})}.
     */
    public static final Set<SkillDevStage> SUSPENSION_POINTS = Set.of(
            SkillDevStage.PLAN_CONFIRM,
            SkillDevStage.REVIEW,
            SkillDevStage.DESC_OPTIMIZE_CONFIRM);

    /**
     * Ordered list of pipeline stages for documentation. Mirrors the
     * order in the Python docstring.
     */
    public static final List<SkillDevStage> MAIN_FLOW = List.of(
            SkillDevStage.INIT,
            SkillDevStage.PLAN,
            SkillDevStage.PLAN_CONFIRM,
            SkillDevStage.GENERATE,
            SkillDevStage.VALIDATE,
            SkillDevStage.TEST_DESIGN,
            SkillDevStage.TEST_RUN,
            SkillDevStage.EVALUATE,
            SkillDevStage.REVIEW,
            SkillDevStage.IMPROVE);
}
