/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 一次待用户确认的工具调用（FEAT-041，L2 Feat-Func-041 §5.1）。
 *
 * <p>服务端安全护栏判定某次工具调用需要确认时挂起 Task，SDK 把随中断下发的确认内容整理成本对象，
 * 通过 {@link InvocationEvent.ToolConfirmationRequired} 投递给业务。四个区域分别是命令区
 * {@link #commandSummary()}、命中规则区 {@link #matchedRules()}、文件护栏检查区
 * {@link #fileGuardHits()} 与风险提示区 {@link #riskLevel()}。
 *
 * <p>SDK 不产出确认话术：业务按风险等级与命中规则自行组织给用户看的文字。
 * 业务回答时用 {@link #toolCallId()} 构造 {@link ToolConfirmationResponse}。
 *
 * @param toolCallId 工具调用标识，提交确认时的定位键
 * @param toolName 工具名
 * @param commandSummary 待执行命令或调用参数摘要，可为空串
 * @param matchedRules 命中的规则，可为空列表
 * @param fileGuardHits 文件护栏命中，可为空列表
 * @param decision 本次决策级别，确认场景为 {@code ask}
 * @param riskLevel 风险等级
 * @param actions 服务端声明的可选动作
 * @param receivedAt SDK 收到确认的时刻
 * @param deadline 启用确认超时时为自动拒绝的时刻，否则为空
 * @since 2026-09-17
 */
public record ToolConfirmation(
        String toolCallId,
        String toolName,
        String commandSummary,
        List<RuleHit> matchedRules,
        List<FileGuardHit> fileGuardHits,
        String decision,
        RiskLevel riskLevel,
        List<ConfirmAction> actions,
        Instant receivedAt,
        Optional<Instant> deadline) {
    public ToolConfirmation {
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(toolName, "toolName");
        matchedRules = (matchedRules == null) ? List.of() : List.copyOf(matchedRules);
        fileGuardHits = (fileGuardHits == null) ? List.of() : List.copyOf(fileGuardHits);
        actions = (actions == null) ? List.of() : List.copyOf(actions);
        riskLevel = (riskLevel == null) ? RiskLevel.UNKNOWN : riskLevel;
        deadline = Objects.requireNonNullElse(deadline, Optional.empty());
    }

    /**
     * 返回带自动拒绝时刻的副本。
     *
     * @param at 自动拒绝时刻，为 null 表示不启用
     * @return 新对象
     */
    public ToolConfirmation withDeadline(Instant at) {
        return new ToolConfirmation(toolCallId, toolName, commandSummary, matchedRules, fileGuardHits,
                decision, riskLevel, actions, receivedAt, Optional.ofNullable(at));
    }

    /**
     * 服务端是否提供了该动作。
     *
     * @param action 动作
     * @return 提供了返回 true
     */
    public boolean offers(ConfirmAction action) {
        return actions.contains(action);
    }

    /**
     * 一条命中规则。
     *
     * <p>{@code source} 保留服务端原值（如 {@code command_rule}、{@code builtin}、{@code tool}、
     * {@code default}），服务端新增来源时 SDK 不因不认识而解析失败。
     *
     * @param id 规则标识，可为空串
     * @param source 规则来源
     * @param raw 引擎原始命中串
     */
    public record RuleHit(String id, String source, String raw) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 一条文件护栏命中。
     *
     * @param path 命中的路径
     * @param match 匹配方式
     * @param raw 引擎原始命中串
     */
    public record FileGuardHit(String path, String match, String raw) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 风险等级。服务端只下发两档，其余取值映射为 {@link #UNKNOWN}。
     */
    public enum RiskLevel {
        /** 命中内置安全规则、命令规则或文件护栏。 */
        HIGH,
        /** 仅因工具级或缺省策略要求确认。 */
        MEDIUM,
        /** 服务端下发了 SDK 不认识的等级。 */
        UNKNOWN
    }

    /**
     * 用户可选的确认动作。
     */
    public enum ConfirmAction {
        /** 允许执行本次工具调用，任务继续。 */
        RESUME,
        /** 拒绝本次工具调用，模型收到拒绝说明后继续。 */
        REJECT,
        /** 取消整个任务。 */
        CANCEL
    }
}
