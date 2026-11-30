/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.config;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Global intent configuration of a controller agent, mirroring the Python
 * {@code jiuwen/controller/common/config.py:IntentConfig} dataclass — the entries of
 * {@code ControllerConfig.global_intents}.
 *
 * @since 0.1.1
 */
public class GlobalIntentConfig {
    private String name;
    private String intentId;
    private String description;
    private HandlerType handlerType;
    private Object handler;
    private boolean termination;
    private ActionAfterCompletionType actionAfterCompletion = ActionAfterCompletionType.WAITING_USER_INPUT;

    /**
     * Python {@code IntentConfig} parity.
     *
     * @param name intent name
     * @param intentId intent id
     * @param description intent description
     * @param handlerType handler type
     * @param handler handler instance (workflow config, ...), may be null
     * @param termination whether the intent terminates the task
     * @param actionAfterCompletion action after completion
     * @since 0.1.1
     */
    public GlobalIntentConfig(String name, String intentId, String description, HandlerType handlerType,
            Object handler, boolean termination, ActionAfterCompletionType actionAfterCompletion) {
        this.name = name;
        this.intentId = intentId;
        this.description = description;
        this.handlerType = handlerType;
        this.handler = handler;
        this.termination = termination;
        this.actionAfterCompletion = actionAfterCompletion;
    }

    /**
     * name.
     *
     * @return intent name
     * @since 0.1.1
     */
    public String getName() {
        return name;
    }

    /**
     * intentId.
     *
     * @return intent id
     * @since 0.1.1
     */
    public String getIntentId() {
        return intentId;
    }

    /**
     * description.
     *
     * @return intent description
     * @since 0.1.1
     */
    public String getDescription() {
        return description;
    }

    /**
     * handlerType.
     *
     * @return handler type
     * @since 0.1.1
     */
    public HandlerType getHandlerType() {
        return handlerType;
    }

    /**
     * handler.
     *
     * @return handler instance, may be null
     * @since 0.1.1
     */
    public Object getHandler() {
        return handler;
    }

    /**
     * termination.
     *
     * @return whether the intent terminates the task
     * @since 0.1.1
     */
    public boolean isTermination() {
        return termination;
    }

    /**
     * actionAfterCompletion.
     *
     * @return action after completion
     * @since 0.1.1
     */
    public ActionAfterCompletionType getActionAfterCompletion() {
        return actionAfterCompletion;
    }

    /**
     * Serialize to a map (Python dict shape, snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", name);
        map.put("intent_id", intentId);
        map.put("description", description);
        map.put("handler_type", handlerType == null ? null : handlerType.getValue());
        map.put("termination", termination);
        map.put("action_after_completion",
                actionAfterCompletion == null ? null : actionAfterCompletion.getValue());
        return map;
    }

    /**
     * Deserialize from a map.
     *
     * @param map serialized intent config
     * @return restored config, or empty when the map is null
     * @since 0.1.1
     */
    public static Optional<GlobalIntentConfig> fromDict(Map<String, Object> map) {
        if (map == null) {
            return Optional.empty();
        }
        String handlerTypeValue = map.get("handler_type") == null ? null : String.valueOf(map.get("handler_type"));
        HandlerType handlerType = null;
        for (HandlerType candidate : HandlerType.values()) {
            if (candidate.getValue().equals(handlerTypeValue)) {
                handlerType = candidate;
                break;
            }
        }
        return Optional.of(new GlobalIntentConfig(
                map.get("name") == null ? null : String.valueOf(map.get("name")),
                map.get("intent_id") == null ? null : String.valueOf(map.get("intent_id")),
                map.get("description") == null ? null : String.valueOf(map.get("description")),
                handlerType,
                map.get("handler"),
                Boolean.TRUE.equals(map.get("termination")),
                ActionAfterCompletionType.fromString(
                        map.get("action_after_completion") == null
                                ? null : String.valueOf(map.get("action_after_completion"))).orElse(null)));
    }

    /**
     * Copy a list of intent configs.
     *
     * @param source source list, may be null
     * @return shallow copy, never null
     * @since 0.1.1
     */
    public static List<GlobalIntentConfig> copyOf(List<GlobalIntentConfig> source) {
        if (source == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(source);
    }
}
