/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.context;

import com.openjiuwen.studio.dsl.store.ConversationValsStore;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Global variable store of a controller agent, mirroring the Python
 * {@code ContextManager.set_global_variables / get_global_variables} short-term memory
 * ({@code engine.add_short_term_memory("globalVariables", key, variable)}).
 *
 * <p>Deviation: Python keeps global variables in the context engine's short-term memory; this
 * port scopes them per controller context. When a {@link ConversationValsStore} is wired by the
 * host, variables persist under the {@code controller.globalVariables} key prefix (deviation #2:
 * pickle/AsyncStateManager → ConversationValsStore).</p>
 *
 * @since 0.1.1
 */
public class GlobalVariableStore {
    private static final String STORE_KEY = "controller.globalVariables";

    private final Map<String, Object> variables = new LinkedHashMap<>();
    private final ConversationValsStore persistentStore;

    /**
     * Create an in-memory global variable store.
     *
     * @since 0.1.1
     */
    public GlobalVariableStore() {
        this(null);
    }

    /**
     * Create a global variable store optionally backed by a persistent store.
     *
     * @param persistentStore persistent store, may be null (in-memory only)
     * @since 0.1.1
     */
    public GlobalVariableStore(ConversationValsStore persistentStore) {
        this.persistentStore = persistentStore;
        if (persistentStore != null) {
            Map<String, Object> loaded = persistentStore.getMap(STORE_KEY);
            if (loaded != null) {
                variables.putAll(loaded);
            }
        }
    }

    /**
     * Python {@code set_global_variables(key, variable)} parity.
     *
     * @param key variable key
     * @param variable variable value
     * @since 0.1.1
     */
    public void set(String key, Object variable) {
        variables.put(key, variable);
        if (persistentStore != null) {
            persistentStore.setMap(STORE_KEY, new LinkedHashMap<>(variables), 0);
        }
    }

    /**
     * Python {@code get_global_variables(key, default)} parity.
     *
     * @param key variable key
     * @param defaultValue default when missing
     * @return variable value or default
     * @since 0.1.1
     */
    public Object get(String key, Object defaultValue) {
        return variables.containsKey(key) ? variables.get(key) : defaultValue;
    }

    /**
     * All variables as a snapshot map.
     *
     * @return snapshot copy
     * @since 0.1.1
     */
    public Map<String, Object> snapshot() {
        return new LinkedHashMap<>(variables);
    }

    /**
     * Load variables from a state snapshot (Python
     * {@code load_controller_global_variables} parity).
     *
     * @param source source map, may be null
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public void loadAll(Map<String, Object> source) {
        if (source == null) {
            return;
        }
        variables.putAll(source);
        if (persistentStore != null) {
            persistentStore.setMap(STORE_KEY, new LinkedHashMap<>(variables), 0);
        }
    }

    /**
     * Clear all variables.
     *
     * @since 0.1.1
     */
    public void clear() {
        variables.clear();
        if (persistentStore != null) {
            persistentStore.setMap(STORE_KEY, Map.of(), 0);
        }
    }
}
