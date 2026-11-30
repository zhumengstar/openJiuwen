/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning;

import com.moaagent.agent.planning.StagePlan.Status;
import com.moaagent.agent.planning.StagePlan.Todo;
import com.moaagent.agent.planning.condition.ConditionDecision.Action;
import com.moaagent.agent.planning.condition.ConditionDecision;
import com.moaagent.agent.planning.condition.ConditionEvaluationRequest;
import com.moaagent.agent.planning.condition.ConditionEvaluator;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

/**
 * 校验任务依赖与自然语言条件，并保存只读判断结果；不解释业务字段或计算业务表达式。
 *
 * @since 0.1.0
 */
public final class TaskConditions {
    private TaskConditions() {
    }

    /**
     * 返回规划工具所用的自然语言条件定义。
     *
     * @return 不接受旧表达式或额外字段的条件契约
     */
    public static Map<String, Object> definitions() {
        return Map.of("condition", Map.of("type", "object", "properties", Map.of("condition",
                Map.of("type", "string", "minLength", 1, "maxLength", 4000,
                        "description", "用户要求的完整自然语言执行条件；只依赖 depends_on 中前序任务的实际结果")),
                "required", List.of("condition"), "additionalProperties", false));
    }

    /**
     * 为任务配置稳定标识、显式依赖与自然语言条件。
     *
     * @param todo 待配置任务
     * @param input 模型提交的任务定义
     * @param previous 本计划已登记的前序任务
     * @throws IllegalArgumentException 定义不合法或依赖不是前序任务
     */
    public static void configure(Todo todo, Map<?, ?> input, List<Todo> previous) {
        Object key = input.get("key");
        require(key == null || key instanceof String, "key 必须为字符串");
        todo.setKey(key == null ? "task-" + (previous.size() + 1) : (String) key);
        require(todo.getKey().matches("[A-Za-z][A-Za-z0-9_-]{0,63}"), "key 必须为稳定 ASCII 标识");
        require(previous.stream().noneMatch(item -> todo.getKey().equals(item.getKey())), "任务 key 重复");
        Set<String> dependencies = new LinkedHashSet<>();
        if (input.containsKey("depends_on")) {
            require(input.get("depends_on") instanceof List<?>, "depends_on 必须为数组");
            List<?> items = (List<?>) input.get("depends_on");
            require(items.size() <= 32, "依赖数量超过限制");
            for (Object item : items) {
                require(item instanceof String, "依赖必须使用任务 key");
                find(previous, (String) item);
                require(dependencies.add((String) item), "依赖不得重复");
            }
        }
        todo.setDependsOn(List.copyOf(dependencies));
        if (input.containsKey("when")) {
            require(input.get("when") instanceof Map<?, ?>, "when 必须包含自然语言 condition");
            Map<?, ?> when = (Map<?, ?>) input.get("when");
            require(when.keySet().equals(Set.of("condition")) && when.get("condition") instanceof String,
                    "when 仅支持自然语言 condition；旧表达式不可执行，请重新发起请求");
            todo.setWhen(Map.of("condition", when.get("condition")));
            condition(todo);
        }
    }

    /**
     * 校验依赖引用及其可执行候选绑定。
     *
     * @param todo 待校验任务
     * @param previous 本计划前序任务
     * @throws IllegalArgumentException 条件、依赖或绑定不合法
     */
    public static void validateBindings(Todo todo, List<Todo> previous) {
        require(todo.getDependsOn() != null && todo.getWhen() != null, "依赖及条件缺失");
        if (!todo.getWhen().isEmpty()) {
            condition(todo);
        }
        require(todo.getDependsOn().size() <= 32
                && todo.getDependsOn().stream().distinct().count() == todo.getDependsOn().size(), "依赖非法");
        for (String key : todo.getDependsOn()) {
            require(find(previous, key).getBinding() != null, "前置任务无可执行候选");
        }
    }

    /**
     * 根据前序执行结果判断是否继续，并缓存条件判断以避免重复求值。
     *
     * @param todo 当前任务
     * @param previous 本计划前序任务
     * @param originalRequest 用户原始请求
     * @param evaluator 只读条件判断实现
     * @param session 当前执行会话
     * @return 执行、跳过或需要澄清的决定；异常时不授权执行
     */
    public static ConditionDecision evaluate(Todo todo, List<Todo> previous, String originalRequest,
            ConditionEvaluator evaluator, AgentSessionApi session) {
        try {
            validateBindings(todo, previous);
            for (String key : todo.getDependsOn()) {
                Todo source = find(previous, key);
                if (source.getStatus() == Status.SKIPPED) {
                    return new ConditionDecision(Action.SKIP, "DEPENDENCY_SKIPPED");
                }
                if (source.getStatus() != Status.SUCCEEDED) {
                    return ConditionDecision.blocked("DEPENDENCY_NOT_SUCCEEDED");
                }
            }
            if (todo.getWhen().isEmpty()) {
                return new ConditionDecision(Action.PROCEED, "DEPENDENCIES_SATISFIED");
            }
            List<ConditionEvaluationRequest.DependencyResult> results = todo.getDependsOn().stream()
                    .map(key -> find(previous, key)).map(source -> new ConditionEvaluationRequest.DependencyResult(
                            source.getKey(), source.getQuery(), source.getResult())).toList();
            var request = new ConditionEvaluationRequest(originalRequest, todo.getKey(), todo.getQuery(),
                    condition(todo), results);
            String hash = fingerprint(request);
            if (todo.getConditionEvaluation() != null) {
                return hash.equals(todo.getConditionInputHash()) ? todo.getConditionEvaluation()
                        : ConditionDecision.blocked("CONDITION_INPUT_CHANGED");
            }
            ConditionDecision decision = evaluateCondition(request, evaluator, session);
            todo.setConditionInputHash(hash);
            todo.setConditionEvaluation(decision);
            return decision;
        } catch (IllegalArgumentException exception) {
            return ConditionDecision.blocked("INVALID_CONDITION_CONTRACT");
        }
    }

    /**
     * 生成确认清单中展示的依赖及条件说明。
     *
     * @param todo 当前任务
     * @return 依赖及条件说明；无约束时为空字符串
     */
    public static String describe(Todo todo) {
        String dependencies = todo.getDependsOn().isEmpty() ? ""
                : "；前置任务成功：" + String.join("、", todo.getDependsOn());
        return dependencies + (todo.getWhen().isEmpty() ? "" : "；仅当 " + condition(todo)
                + " 才执行；不满足则跳过，无法判断则停止后续执行");
    }

    private static ConditionDecision evaluateCondition(ConditionEvaluationRequest request,
            ConditionEvaluator evaluator, AgentSessionApi session) {
        if (request.dependencies().stream().anyMatch(result -> result.result() == null || result.result().isBlank())) {
            return ConditionDecision.blocked("DEPENDENCY_RESULT_MISSING");
        }
        try {
            ConditionDecision decision = evaluator.evaluate(request, session);
            return decision == null ? ConditionDecision.blocked("EVALUATOR_RETURNED_NULL") : decision;
        } catch (CancellationException exception) {
            throw exception;
        } catch (IllegalArgumentException exception) {
            return ConditionDecision.blocked("EVALUATOR_INVALID_INPUT");
        } catch (IllegalStateException exception) {
            return ConditionDecision.blocked("EVALUATOR_UNAVAILABLE");
        } catch (RuntimeException exception) {
            // 已处理输入及状态异常；未知 SPI 异常仍须失败关闭，不能当作条件成立。
            return ConditionDecision.blocked("EVALUATOR_UNAVAILABLE");
        }
    }

    private static String condition(Todo todo) {
        require(todo.getWhen().keySet().equals(Set.of("condition"))
                && todo.getWhen().get("condition") instanceof String,
                "when 仅支持自然语言 condition；旧表达式不可执行，请重新发起请求");
        String text = (String) todo.getWhen().get("condition");
        require(!text.isBlank() && text.length() <= 4000, "自然语言条件必须非空且不超过4000字符");
        require(!todo.getDependsOn().isEmpty(), "条件必须通过 depends_on 显式指定前序结果来源");
        return text;
    }

    private static Todo find(List<Todo> previous, String key) {
        return previous.stream().filter(todo -> todo.getKey().equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("依赖必须引用本计划前序任务"));
    }

    private static String fingerprint(ConditionEvaluationRequest request) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Json.write(request).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new IllegalArgumentException(message);
        }
    }
}
