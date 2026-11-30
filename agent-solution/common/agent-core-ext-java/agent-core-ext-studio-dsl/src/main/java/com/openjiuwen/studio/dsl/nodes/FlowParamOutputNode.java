/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public param-output node (EI.ParamOutput).
 *
 * @since 0.1.1
 */
public final class FlowParamOutputNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "EI.ParamOutput";

    /** User fields key. */
    public static final String USER_FIELDS = "userFields";

    /** System fields key. */
    public static final String SYSTEM_FIELDS = "systemFields";

    public FlowParamOutputNode(String nodeId) {
        super(nodeId, IR_TYPE);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowParamOutputNode fromConfigs(String nodeId, Map<String, Object> configs) {
        FlowParamOutputNode node = new FlowParamOutputNode(nodeId);
        node.applyExceptionProcess(configs);
        return node;
    }

    /**
     * passthrough.
     *
     * @param inputs inputs
     * @return result
     */
    public static Map<String, Object> passthrough(Object inputs) {
        return ParamOutputPayload.from(inputs).fields();
    }

    @Override
    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        return ParamOutputPayload.from(inputs).fields();
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        return ParamOutputPayload.from(inputs).streamChunks();
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.ofFields(ParamOutputPayload.from(inputs).fields());
    }

    private static final class ParamOutputPayload {
        private final Map<String, Object> fields;

        private ParamOutputPayload(Map<String, Object> fields) {
            this.fields = fields;
        }

        static ParamOutputPayload from(Object raw) {
            if (!(raw instanceof Map<?, ?> mapInput)) {
                return new ParamOutputPayload(Map.of(USER_FIELDS, raw));
            }
            return fromStructuredMap(mapInput);
        }

        private static ParamOutputPayload fromStructuredMap(Map<?, ?> mapInput) {
            int capacity = mapInput.containsKey(SYSTEM_FIELDS) && mapInput.get(SYSTEM_FIELDS) != null ? 2 : 1;
            Map<String, Object> built = new LinkedHashMap<>(capacity);
            Object user = mapInput.containsKey(USER_FIELDS) ? mapInput.get(USER_FIELDS) : Map.of();
            built.put(USER_FIELDS, user);
            Object system = mapInput.get(SYSTEM_FIELDS);
            if (system != null) {
                built.put(SYSTEM_FIELDS, system);
            }
            return new ParamOutputPayload(built);
        }

        Map<String, Object> fields() {
            return fields;
        }

        Iterator<Object> streamChunks() {
            return Collections.singletonList((Object) fields).iterator();
        }
    }
}
