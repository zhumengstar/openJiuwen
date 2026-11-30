/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.instance;

import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;

import java.util.function.Function;

/**
 * Factory building the underlying {@link MemberAgent} from its {@link AgentConfig} — the Java
 * equivalent of the Python oracle's {@code member_class(config)} constructor call.
 *
 * <p>Node execution semantics are OUT of this slice: hosts (or the §4 assembly layer, once it
 * lands) supply the factory; the runtime only calls it lazily on first dispatch. {@code
 * AgentConfig#factory} carries the same shape as a JDK {@link Function}; this interface extends
 * it so both registration paths share one type.</p>
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface MemberFactory extends Function<AgentConfig, MemberAgent> {
    /**
     * Creates the underlying agent instance for a member.
     *
     * @param config member agent config
     * @return agent instance to wrap in a {@code Member}
     * @since 0.1.1
     */
    MemberAgent create(AgentConfig config);

    @Override
    default MemberAgent apply(AgentConfig config) {
        return create(config);
    }
}
