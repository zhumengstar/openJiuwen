/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.Graph;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.BranchRouter;
import com.openjiuwen.core.workflow.component.BranchComponent;
import com.openjiuwen.core.workflow.condition.AlwaysTrue;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.util.ConditionEvaluator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Public branch node — bridges core {@link BranchComponent} conditional edges
 * (Python {@code BranchComponent} / IRConverter {@code add_branch}).
 *
 * <p>Hosts must {@link #registerRoute(String, List)} from IR connections before
 * {@code workflow.addWorkflowComp}, and must <strong>not</strong> add ordinary
 * {@code addConnection} edges from this node to every branch target (that causes
 * fan-out / problem 1).
 *
 * @since 0.1.1
 */
public final class FlowBranchNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.branch";

    /** Payload branchId for default-tier lanes — Python {@code BranchComponent.invoke}. */
    private static final String DEFAULT_OUTPUT_ID = "default";

    private final BranchComponent component;
    private final List<BranchDef> defs;
    private final Map<String, List<String>> wiredTargets = new LinkedHashMap<>();

    /** Route evaluators in router registration order — 1:1 with the core router branches. */
    private final Map<String, BooleanSupplier> routeEvaluators = new LinkedHashMap<>();

    /** Route id → payload branchId (Python {@code BranchComponent.invoke} result semantics). */
    private final Map<String, String> routeOutputIds = new LinkedHashMap<>();

    /** Per-invoke evaluation cache shared by {@code selectRoute} and the router suppliers. */
    private final Map<String, Boolean> routeEvaluations = new ConcurrentHashMap<>();
    private volatile Map<String, Object> lastUserFields = Map.of();
    private boolean routesRegistered;

    /**
     * Construct a branch node wrapping a core {@link BranchComponent}.
     *
     * @param nodeId workflow vertex id
     * @param component core branch component
     * @param defs parsed Studio branch definitions
     */
    public FlowBranchNode(String nodeId, BranchComponent component, List<BranchDef> defs) {
        super(nodeId, IR_TYPE);
        this.component = component;
        this.defs = defs;
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowBranchNode fromConfigs(String nodeId, Map<String, Object> configs) {
        BranchComponent component = new BranchComponent();
        List<BranchDef> defs = parse(configs);
        FlowBranchNode node = new FlowBranchNode(nodeId, component, defs);
        node.applyExceptionProcess(configs);
        // Only auto-wire when IR branch defs already list concrete target node ids.
        // Connection-based targets are registered later via {@link #registerRoute}.
        for (BranchDef d : defs) {
            if (!d.targets.isEmpty()) {
                node.registerRoute(d.branchId, d.targets);
            }
        }
        return node;
    }

    /**
     * Register one IR branch edge (target = real component id). Callers must register
     * in {@code BranchRouteWiring.registrationOrder} — declared conditionals first,
     * then error lanes, then default lanes, then unrecognized ids (Python
     * {@code _add_branch_connections_with_default_last} / #406 M3 full order).
     *
     * <p>Registration is idempotent per branch id: the first registration wins, keeping
     * the evaluator registry 1:1 with the core router branches. Declared conditional
     * branches get a shared-cache supplier (one evaluation feeds both
     * {@code doInvoke.select} and the router); declared defaults and every undeclared
     * id (error lane, default lane, unrecognized) carry the default-tier marker — an
     * unconditional lane that can only fire after all real conditions.
     *
     * @param branchId IR branch id
     * @param targets downstream component id(s)
     */
    public void registerRoute(String branchId, List<String> targets) {
        if (branchId == null || branchId.isBlank() || targets == null || targets.isEmpty()) {
            return;
        }
        List<String> cleaned = new ArrayList<>();
        for (String t : targets) {
            if (t != null && !t.isBlank()) {
                cleaned.add(t);
            }
        }
        if (cleaned.isEmpty()) {
            return;
        }
        if (wiredTargets.containsKey(branchId)) {
            return;
        }
        Optional<BranchDef> def = findDef(branchId);
        if (def.isPresent() && !def.get().isDefault) {
            BranchDef d = def.get();
            routeEvaluators.put(branchId, () -> ConditionEvaluator.matches(d.condition, lastUserFields(), nodeId));
            // Python branch.py:69 — a matching boolExpression branch reports branch["id"].
            routeOutputIds.put(branchId, d.branchId);
            component.addBranch((BooleanSupplier) () -> evaluateRoute(branchId), cleaned, branchId);
        } else {
            routeEvaluators.put(branchId, () -> true);
            // Python branch.py:72/76 — default-tier lanes report the literal "default"
            // (declared defaults, undeclared error/default/unrecognized ids alike).
            routeOutputIds.put(branchId, DEFAULT_OUTPUT_ID);
            component.addBranch(new AlwaysTrue(), cleaned, branchId);
        }
        wiredTargets.put(branchId, List.copyOf(cleaned));
        routesRegistered = true;
    }

    /**
     * addBranch — assembler / intent-style API.
     *
     * <p>The condition is normalized onto the shared evaluator registry so
     * {@code doInvoke.select} and the router consume one evaluation
     * ({@link BooleanSupplier} passthrough, {@link AlwaysTrue} → true, anything else
     * via {@link ConditionEvaluator} against the last invoke userFields).
     *
     * @param condition condition
     * @param target target node or list
     * @param branchId branchId
     */
    public void addBranch(Object condition, Object target, String branchId) {
        List<String> targets;
        if (target instanceof String s) {
            targets = List.of(s);
        } else if (target instanceof List<?> list) {
            targets = new ArrayList<>();
            for (Object x : list) {
                targets.add(String.valueOf(x));
            }
        } else {
            targets = List.of();
        }
        if (branchId != null && !targets.isEmpty() && wiredTargets.containsKey(branchId)) {
            return;
        }
        if (branchId == null || targets.isEmpty()) {
            component.addBranch(condition, target, branchId);
            return;
        }
        routeEvaluators.put(branchId, evaluatorFor(condition));
        // No declared def to map onto — report the route id, except unconditional lanes
        // which follow the Python default literal.
        routeOutputIds.put(branchId, condition instanceof AlwaysTrue ? DEFAULT_OUTPUT_ID : branchId);
        component.addBranch((BooleanSupplier) () -> evaluateRoute(branchId), targets, branchId);
        wiredTargets.put(branchId, List.copyOf(targets));
        routesRegistered = true;
    }

    /**
     * Normalize a caller-supplied condition into the shared evaluator shape.
     *
     * @param condition caller condition (supplier / AlwaysTrue / Studio condition)
     * @return evaluator for the shared registry
     */
    private BooleanSupplier evaluatorFor(Object condition) {
        if (condition instanceof BooleanSupplier supplier) {
            return supplier;
        }
        if (condition instanceof AlwaysTrue) {
            return () -> true;
        }
        return () -> ConditionEvaluator.matches(condition, lastUserFields(), nodeId);
    }

    /**
     * router.
     *
     * @return core branch router used for conditional edges
     */
    public BranchRouter router() {
        return component.router();
    }

    @Override
    public void addComponent(Graph graph, String nodeId, boolean waitForAll) {
        graph.addNode(nodeId, this, waitForAll);
        graph.addConditionalEdges(nodeId, component.router());
    }

    /**
     * Select the fired route — one evaluation shared with the core router (#406 M3).
     *
     * <p>Iterates the registration-ordered route registry (exactly the order the routes
     * were registered onto the router) and takes the first true entry — the router's
     * first-match-wins semantics. Returns the <em>fired route id</em> (used for the
     * {@code routeTargets} payload and shared-cache lookup); {@code doInvoke} maps it
     * onto the payload {@code branchId} via Python {@code BranchComponent.invoke}
     * result semantics (declared id / literal {@code "default"}). With no routes
     * registered the declared defs are evaluated directly (legacy shape).
     *
     * @param uf invoke userFields
     * @return fired branch route id
     */
    String selectRoute(Map<String, Object> uf) {
        if (routeEvaluators.isEmpty()) {
            return select(nodeId, defs, uf);
        }
        for (String branchId : routeEvaluators.keySet()) {
            if (evaluateRoute(branchId)) {
                return branchId;
            }
        }
        throw noMatchError(nodeId);
    }

    /**
     * Evaluate one route through the shared per-invoke cache — both {@code selectRoute}
     * and the router's condition suppliers call this, so a route is evaluated at most
     * once per invoke.
     *
     * @param branchId registered branch id
     * @return whether the route fires
     */
    private boolean evaluateRoute(String branchId) {
        Boolean cached = routeEvaluations.get(branchId);
        if (cached != null) {
            return cached;
        }
        BooleanSupplier evaluator = routeEvaluators.get(branchId);
        boolean result = evaluator == null || evaluator.getAsBoolean();
        routeEvaluations.put(branchId, result);
        return result;
    }

    /**
     * No-match failure shared by {@code selectRoute} and the legacy {@code select}.
     *
     * @param nodeId branch node id
     * @return exception to throw
     */
    static NodeExecutionException noMatchError(String nodeId) {
        return new NodeExecutionException(
                nodeId == null ? "branch" : nodeId,
                IR_TYPE,
                NodeCauseCode.NODE_CONFIG_INVALID,
                "no branch matched and no default branch configured");
    }

    /**
     * Last invoke userFields snapshot for router BooleanSupplier evaluation.
     *
     * @return userFields map
     */
    Map<String, Object> lastUserFields() {
        return lastUserFields;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> uf = enrichUserFieldsWithMemory(userFieldsOf(inputs), session);
        lastUserFields = uf;
        routeEvaluations.clear();
        String fired = selectRoute(uf);
        // Payload contract (Python BranchComponent.invoke result): a matching
        // boolExpression branch reports its declared id, default-tier lanes the
        // literal "default" — routing itself still follows the fired route id.
        String selected = routeOutputIds.getOrDefault(fired, fired);
        Map<String, Object> outUf = new LinkedHashMap<>(uf);
        outUf.put("__branchId__", selected);
        Map<String, Object> wrap = new LinkedHashMap<>();
        wrap.put("userFields", outUf);
        wrap.put("branchId", selected);
        List<String> routeTargets = wiredTargets.getOrDefault(fired, List.of(fired));
        wrap.put("routeTargets", routeTargets);
        // Keep BranchComponent session in sync for ExpressionCondition evaluation on the router.
        // core 0.1.17：ComponentExecutable 三参桥对 null session 的 getInner() 不再容忍 ——
        // 无会话时跳过同步，保持默认路由（0.1.16 语义）
        if (session != null) {
            component.invoke(inputs, session, context);
        }
        return NodePayload.ofFields(wrap);
    }

    /**
     * Drop the last invoke snapshot so a retry does not route on stale userFields.
     */
    @Override
    protected void resetForRetry() {
        lastUserFields = Map.of();
    }

    /**
     * Expose {@code MEMORY_VARIABLE.*} / {@code node_start.memory.*} and flatten nested
     * {@code node_*.userFields} bags so Studio boolExpression paths resolve via
     * {@link ConditionEvaluator}.
     *
     * @param uf invoke userFields
     * @param session node session
     * @return enriched copy when memory or nested node bags are present
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> enrichUserFieldsWithMemory(
            Map<String, Object> uf, NodeSessionApi session) {
        Map<String, Object> base = uf == null ? new LinkedHashMap<>() : new LinkedHashMap<>(uf);
        flattenNestedNodeFieldBags(base);
        if (session == null) {
            return base;
        }
        Object raw;
        try {
            raw = session.getGlobalState("MEMORY_VARIABLE");
        } catch (IllegalStateException | ClassCastException | NullPointerException ignored) {
            return base;
        }
        if (!(raw instanceof Map<?, ?> memRaw) || memRaw.isEmpty()) {
            return base;
        }
        Map<String, Object> memory = new LinkedHashMap<>();
        memRaw.forEach((k, v) -> memory.put(String.valueOf(k), v));
        base.put("MEMORY_VARIABLE", memory);
        Map<String, Object> nodeStart =
                base.get("node_start") instanceof Map<?, ?> existing
                        ? new LinkedHashMap<>((Map<String, Object>) existing)
                        : new LinkedHashMap<>();
        Object existingMem = nodeStart.get("memory");
        Map<String, Object> startMemory =
                existingMem instanceof Map<?, ?> em
                        ? new LinkedHashMap<>((Map<String, Object>) em)
                        : new LinkedHashMap<>();
        startMemory.putAll(memory);
        nodeStart.put("memory", startMemory);
        base.put("node_start", nodeStart);
        memory.forEach(base::putIfAbsent);
        flattenNestedNodeFieldBags(base);
        return base;
    }

    /**
     * Copy nested {@code node_*.userFields} / {@code node_*.systemFields} entries onto the flat
     * evaluation map (putIfAbsent) so stripped Studio paths still resolve.
     *
     * @param base mutable userFields evaluation map
     */
    static void flattenNestedNodeFieldBags(Map<String, Object> base) {
        if (base == null || base.isEmpty()) {
            return;
        }
        List<Map.Entry<String, Object>> snapshot = List.copyOf(base.entrySet());
        for (Map.Entry<String, Object> e : snapshot) {
            String key = e.getKey();
            if (key == null || !(key.startsWith("node_") || "node_start".equals(key) || "start".equals(key))) {
                continue;
            }
            if (!(e.getValue() instanceof Map<?, ?> nodeBag)) {
                continue;
            }
            Object uf = nodeBag.get("userFields");
            if (uf instanceof Map<?, ?> ufm) {
                ufm.forEach((k, v) -> base.putIfAbsent(String.valueOf(k), v));
            }
            Object sf = nodeBag.get("systemFields");
            if (sf instanceof Map<?, ?> sfm) {
                sfm.forEach((k, v) -> base.putIfAbsent(String.valueOf(k), v));
            }
        }
    }

    /**
     * Underlying core branch component.
     *
     * @return branch component
     */
    public BranchComponent branchComponent() {
        return component;
    }

    /**
     * Whether at least one route was registered onto the core router.
     *
     * @return true when routes are registered
     */
    public boolean routesRegistered() {
        return routesRegistered;
    }

    /**
     * Resolve a branch definition by IR branch id (exact or suffix match).
     *
     * @param branchId IR branch id
     * @return matching def when present
     */
    Optional<BranchDef> findDef(String branchId) {
        if (branchId == null) {
            return Optional.empty();
        }
        for (BranchDef d : defs) {
            if (branchId.equals(d.branchId)) {
                return Optional.of(d);
            }
        }
        // IR often uses "{nodeId}-{suffix}" while configs use short ids.
        int dash = branchId.lastIndexOf('-');
        if (dash >= 0 && dash + 1 < branchId.length()) {
            String maybe = branchId.substring(branchId.indexOf('-') + 1);
            for (BranchDef d : defs) {
                if (branchId.endsWith(d.branchId) || d.branchId.equals(maybe) || d.branchId.equals(branchId)) {
                    return Optional.of(d);
                }
            }
        }
        return Optional.empty();
    }

    static final class BranchDef {
        final String branchId;
        final Object condition;
        final boolean isDefault;
        final List<String> targets;

        BranchDef(String branchId, Object condition, boolean isDefault, List<String> targets) {
            this.branchId = branchId;
            this.condition = condition;
            this.isDefault = isDefault;
            this.targets = targets;
        }
    }

    static String select(String nodeId, List<BranchDef> defs, Map<String, Object> uf) {
        boolean hasDefault = false;
        for (BranchDef d : defs) {
            if (d.isDefault) {
                hasDefault = true;
                continue;
            }
            if (ConditionEvaluator.matches(d.condition, uf, nodeId)) {
                return d.branchId;
            }
        }
        if (hasDefault) {
            // Python branch.py:72/76 — default lanes report the literal "default".
            return DEFAULT_OUTPUT_ID;
        }
        throw noMatchError(nodeId);
    }

    static List<BranchDef> parse(Map<String, Object> configs) {
        List<BranchDef> out = new ArrayList<>();
        Object branches = configs == null ? null : configs.get("branches");
        if (branches instanceof List<?> list) {
            for (Object item : list) {
                addParsed(out, item);
            }
        }
        if (out.isEmpty()) {
            out.add(new BranchDef("default", null, true, List.of()));
        }
        return out;
    }

    private static void addParsed(List<BranchDef> out, Object item) {
        if (!(item instanceof Map<?, ?> m)) {
            return;
        }
        String id = String.valueOf(first(m, "branchId", "id", "default"));
        Object cond = firstObj(m, "boolExpression", "condition");
        if (cond == null) {
            cond = firstObj(m, "conditions", "expression");
        }
        boolean isDefault =
                Boolean.TRUE.equals(m.get("isDefault"))
                        || "default".equalsIgnoreCase(id)
                        || id.toLowerCase(Locale.ROOT).endsWith("-default")
                        || id.toLowerCase(Locale.ROOT).endsWith("_default")
                        || cond == null;
        out.add(new BranchDef(id, cond, isDefault, targetIds(m.get("targets"))));
    }

    private static List<String> targetIds(Object t) {
        List<String> targets = new ArrayList<>();
        if (t instanceof List<?> tl) {
            for (Object x : tl) {
                targets.add(String.valueOf(x));
            }
        }
        return targets;
    }

    private static Object firstObj(Map<?, ?> m, String a, String b) {
        Object v = m.get(a);
        return v != null ? v : m.get(b);
    }

    private static Object first(Map<?, ?> m, String a, String b, Object def) {
        Object v = firstObj(m, a, b);
        return v != null ? v : def;
    }
}
