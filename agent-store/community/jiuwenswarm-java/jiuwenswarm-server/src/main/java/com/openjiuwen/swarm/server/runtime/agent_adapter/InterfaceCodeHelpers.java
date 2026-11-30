/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.harness.subagents.SubAgentConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * Small free helpers at the bottom of Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface_code.py}
 * (1,729 lines). These compatibility helpers support the concrete
 * {@link JiuwenSwarmCodeAdapter}; new code should prefer typed public
 * Agent Runtime APIs when one is available instead of reflection.
 *
 * @since 0.2.5
 */
public final class InterfaceCodeHelpers {

    private InterfaceCodeHelpers() {
    }

    /**
     * Identity of a tool card for de-duplication. Mirrors Python's
     * {@code _tool_card_identity}.
     */
    public static java.util.Map.Entry<String, String> toolCardIdentity(Object card) {
        String id = cardId(card);
        String name = cardName(card);
        return java.util.Map.entry(id, name);
    }

    private static String cardId(Object card) {
        if (card == null) {
            return "";
        }
        Object v = invokeOrNull(card, "getId", "id");
        return v == null ? "" : String.valueOf(v);
    }

    private static String cardName(Object card) {
        if (card == null) {
            return "";
        }
        Object v = invokeOrNull(card, "getName", "name");
        return v == null ? "" : String.valueOf(v);
    }

    /**
     * Return the agent name encoded in a {@link SubAgentConfig} (or any
     * spec that exposes a {@code card} attribute). Mirrors Python's
     * {@code _subagent_name}.
     */
    public static String subagentName(Object spec) {
        if (spec instanceof SubAgentConfig sc) {
            return cardName(sc.getAgentCard());
        }
        Object card = invokeOrNull(spec, "getCard", "card");
        return cardName(card);
    }

    /**
     * Iterate the agent's pending + registered rail lists. Mirrors
     * Python's {@code _iter_agent_rails}.
     */
    public static List<Object> iterAgentRails(Object agent) {
        List<Object> rails = new ArrayList<>();
        for (String attr : List.of("_pending_rails", "_registered_rails")) {
            Object value = invokeOrNull(agent, "get" + capitalize(attr), attr);
            if (value instanceof List<?> l) {
                rails.addAll(l);
            }
        }
        return rails;
    }

    /**
     * True if the agent already has a rail of the same type. Mirrors
     * Python's {@code _agent_has_rail_type}.
     */
    public static boolean agentHasRailType(Object agent, Object rail) {
        if (agent == null || rail == null) {
            return false;
        }
        Class<?> targetType = rail.getClass();
        for (Object existing : iterAgentRails(agent)) {
            if (targetType.isInstance(existing)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Invoke {@code agent.add_rail(rail)} when no rail of the same
     * type is present. Mirrors Python's {@code _queue_rail_if_missing}.
     */
    public static boolean queueRailIfMissing(Object agent, Object rail) {
        if (rail == null || agentHasRailType(agent, rail)) {
            return false;
        }
        Object addRail = invokeOrNull(agent, "addRail", "add_rail");
        if (!(addRail instanceof java.util.function.Consumer)) {
            return false;
        }
        try {
            ((java.util.function.Consumer<Object>) addRail).accept(rail);
            return true;
        } catch (ClassCastException ex) {
            return false;
        }
    }

    /**
     * Merge new tool cards into the agent's ability manager, skipping
     * duplicates (by {@code (id, name)}). Mirrors Python's
     * {@code _merge_tool_cards}.
     */
    public static int mergeToolCards(Object agent, List<?> toolCards) {
        if (agent == null || toolCards == null) {
            return 0;
        }
        Object abilityManager = invokeOrNull(agent, "getAbilityManager",
                "ability_manager");
        Object addAbility = invokeOrNull(abilityManager, "add");
        Object listAbilities = invokeOrNull(abilityManager, "list");

        java.util.Set<java.util.Map.Entry<String, String>> existingKeys =
                new java.util.HashSet<>();
        if (listAbilities instanceof java.util.function.Supplier) {
            try {
                Object listed = ((java.util.function.Supplier<?>) listAbilities).get();
                if (listed instanceof Iterable<?> iter) {
                    for (Object card : iter) {
                        existingKeys.add(toolCardIdentity(card));
                    }
                }
            } catch (Exception ex) {
                // ignore
            }
        }

        int added = 0;
        for (Object card : toolCards) {
            java.util.Map.Entry<String, String> key = toolCardIdentity(card);
            if (!existingKeys.add(key)) {
                continue;
            }
            if (addAbility instanceof java.util.function.Consumer) {
                try {
                    ((java.util.function.Consumer<Object>) addAbility).accept(card);
                } catch (ClassCastException ex) {
                    // ignore — best-effort
                }
            }
            added++;
        }
        return added;
    }

    /**
     * Merge new subagents into the agent's deep_config.subagents list,
     * skipping duplicates (by agent name). Mirrors Python's
     * {@code _merge_subagents}.
     */
    public static int mergeSubagents(Object agent, List<?> subagents) {
        if (subagents == null || subagents.isEmpty()) {
            return 0;
        }
        Object deepConfig = invokeOrNull(agent, "getDeepConfig", "deep_config");
        if (deepConfig == null) {
            return 0;
        }
        List<Object> configuredSubagents = new ArrayList<>();
        Object existing = invokeOrNull(deepConfig, "getSubagents", "subagents");
        if (existing instanceof List<?> l) {
            configuredSubagents.addAll(l);
        }
        java.util.Set<String> configuredNames = new java.util.HashSet<>();
        for (Object s : configuredSubagents) {
            String n = subagentName(s);
            if (n != null && !n.isEmpty()) {
                configuredNames.add(n);
            }
        }
        int added = 0;
        for (Object s : subagents) {
            String n = subagentName(s);
            if (n == null || n.isEmpty() || configuredNames.contains(n)) {
                continue;
            }
            configuredSubagents.add(s);
            configuredNames.add(n);
            added++;
        }
        invokeSetter(deepConfig, "subagents", configuredSubagents);
        return added;
    }

    /**
     * Return the agent's deep_config.workspace.root_path, or null.
     * Mirrors Python's {@code _resolve_member_workspace_root}.
     */
    public static String resolveMemberWorkspaceRoot(Object agent) {
        Object deepConfig = invokeOrNull(agent, "getDeepConfig", "deep_config");
        Object workspace = invokeOrNull(deepConfig, "getWorkspace", "workspace");
        Object rootPath = invokeOrNull(workspace, "getRootPath", "root_path");
        if (rootPath == null) {
            return null;
        }
        String s = String.valueOf(rootPath);
        return s.isEmpty() ? null : s;
    }

    // ─── Reflection helpers ─────────────────────────────────────────────

    /** Try a getter first, then a field. Two-arg form. */
    private static Object invokeOrNull(Object target, String getter) {
        return invokeOrNull(target, getter, null);
    }

    /** Try a getter first, then a field. Three-arg form (field may be null). */
    private static Object invokeOrNull(Object target, String getter, String field) {
        if (target == null) {
            return null;
        }
        try {
            java.lang.reflect.Method m = target.getClass().getMethod(getter);
            return m.invoke(target);
        } catch (ReflectiveOperationException ignored) {
            // try field
        }
        if (field != null) {
            try {
                java.lang.reflect.Field f = target.getClass().getField(field);
                return f.get(target);
            } catch (ReflectiveOperationException ignored) {
                return null;
            }
        }
        return null;
    }

    private static void invokeSetter(Object target, String field, Object value) {
        if (target == null) {
            return;
        }
        try {
            java.lang.reflect.Field f = target.getClass().getField(field);
            f.set(target, value);
        } catch (ReflectiveOperationException ignored) {
            // ignore
        }
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
