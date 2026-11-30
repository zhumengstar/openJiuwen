/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * A thin tool backed by a function: card id equals the name, the input schema is an object with the given
 * properties, and the handler receives the arguments and the session from the call's kwargs.
 *
 * <p>An IllegalStateException from the handler becomes an {@code {"error": ...}} result the model can read,
 * instead of a failed call.</p>
 *
 * @since 0.1.3
 */
public final class FunctionTool extends Tool {
    private final BiFunction<Map<String, Object>, Object, Object> handler;

    /**
     * Creates the tool.
     *
     * @param name tool name (also the card id)
     * @param description tool description
     * @param properties JSON schema properties of the input object
     * @param required required property names
     * @param handler (arguments, session) to result
     */
    public FunctionTool(final String name, final String description, final Map<String, Object> properties,
            final List<String> required, final BiFunction<Map<String, Object>, Object, Object> handler) {
        super(ToolCard.builder().id(name).name(name).description(description)
                .inputParams(Map.of("type", "object", "properties", properties, "required", required)).build());
        this.handler = handler;
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        try {
            return handler.apply(args == null ? Map.of() : args, kwargs == null ? null : kwargs.get("session"));
        } catch (IllegalStateException exception) {
            return Map.of("error", String.valueOf(exception.getMessage()));
        }
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }
}
