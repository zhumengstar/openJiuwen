/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.da.ownstore.DaAgentTeamRepo;

import java.util.ArrayList;
import java.util.List;

/**
 * 团队蓝图编译器（FEAT-069 §3.7/§4.7）——agent_teams/agent_team_members
 * 行 → 蓝图 YAML 文本（与 workflow-templates/*.yaml 同形态，
 * BlueprintLoader 可解析）。
 *
 * <p>mode 映射：pipeline→pipeline、graph→dag、parallel→parallel；
 * parallel 省略 steps（core 校验要求）；single 不在 agent_teams.mode
 * CHECK 词表（TS 004：pipeline/graph/council/parallel）——团队路径不可达，
 * 缺省 dag 兜底。council 一期按 dag 形态执行（声明限制——互审拓扑未编译，见 sanitize
 * javadoc 与 L2 裁减记录）。成员
 * 按 sort_order 序展开为 members/steps；depends_on/condition_config →
 * DAG 步骤依赖。</p>
 *
 * @since 0.1.4
 */
public class DaTeamBlueprintCompiler {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 编译团队定义为蓝图 YAML。
     *
     * @param teamWithMembers 团队与成员（sort_order 序）
     * @return 蓝图 YAML 文本
     */
    public String compileToYaml(final DaAgentTeamRepo.TeamWithMembers teamWithMembers) {
        DaAgentTeamRepo.TeamRow team = teamWithMembers.team();
        List<DaAgentTeamRepo.MemberRow> members = teamWithMembers.members();
        StringBuilder yaml = new StringBuilder();
        yaml.append("blueprint:\n");
        yaml.append("  id: ").append(sanitize(team.name())).append('\n');
        yaml.append("  type: ").append(mapMode(team.mode())).append('\n');
        yaml.append("  members:\n");
        for (DaAgentTeamRepo.MemberRow member : members) {
            yaml.append("    - {id: ").append(sanitize(member.id()))
                    .append(", instruction: ").append(instruction(member)).append("}\n");
        }
        // core validateParallel：parallel 必须**省略 steps**（成员并发拓扑由
        // members 推导，steps 非空即 BlueprintException）——仅 DAG 型展开步骤
        boolean parallel = "parallel".equals(mapMode(team.mode()));
        if (parallel) {
            for (DaAgentTeamRepo.MemberRow member : members) {
                List<String> ignored = parseDepends(member.dependsOnJson());
                if (!ignored.isEmpty()) {
                    // parallel＝全并发（core validateParallel steps 省略）——依赖边
                    // 静默丢弃即静默拓扑变形（与 parseDepends 空依赖 WARN 同哲学）
                    org.slf4j.LoggerFactory.getLogger(DaTeamBlueprintCompiler.class)
                            .warn("depends_on ignored in parallel mode: team={} member={} edges={}",
                                    team.name(), member.id(), ignored);
                }
            }
        } else {
            yaml.append("  steps:\n");
            for (DaAgentTeamRepo.MemberRow member : members) {
                yaml.append("    - {id: ").append(sanitize(member.id()))
                        .append(", member: ").append(sanitize(member.id()));
                List<String> depends = parseDepends(member.dependsOnJson());
                if (!depends.isEmpty()) {
                    yaml.append(", depends_on: [").append(String.join(", ", depends)).append(']');
                }
                yaml.append("}\n");
            }
        }
        return yaml.toString();
    }

    private static String instruction(final DaAgentTeamRepo.MemberRow member) {
        String task = member.task() == null ? "" : member.task();
        String prompt = member.systemPrompt() == null ? "" : member.systemPrompt();
        // role 是人类可读身份（TS 引擎日志/简报全按 role 呈现——member.id 是
        // randomUUID）；instruction 前缀 role 保住展示面
        String role = member.role() == null ? "" : member.role();
        String combined = prompt.isBlank() ? task : prompt + "；" + task;
        return sanitize(role.isBlank() ? combined : role + "：" + combined);
    }

    private static List<String> parseDepends(final String dependsJson) {
        List<String> depends = new ArrayList<>();
        if (dependsJson == null || dependsJson.isBlank()) {
            return depends;
        }
        try {
            JsonNode node = MAPPER.readTree(dependsJson);
            if (!node.isArray()) {
                // 静默空依赖＝静默拓扑变形（依赖边消失执行序错）——WARN 留痕，
                // 降级语义维持（单成员数据腐化不阻断整团队执行）
                org.slf4j.LoggerFactory.getLogger(DaTeamBlueprintCompiler.class)
                        .warn("depends_on is not a JSON array, treated as empty: {}",
                                dependsJson.length() > 80
                                        ? dependsJson.substring(0, 80) + "..." : dependsJson);
                return depends;
            }
            node.forEach(item -> depends.add(sanitize(item.asText())));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            org.slf4j.LoggerFactory.getLogger(DaTeamBlueprintCompiler.class)
                    .warn("depends_on parse failed, treated as empty: {} — {}",
                            dependsJson.length() > 80
                                    ? dependsJson.substring(0, 80) + "..." : dependsJson,
                            ex.getMessage());
        }
        return depends;
    }

    private static String mapMode(final String mode) {
        return switch (mode == null ? "" : mode) {
            case "pipeline" -> "pipeline";
            case "graph" -> "dag";
            case "parallel" -> "parallel";
            case "council" -> "dag";
            default -> "dag";
        };
    }

    /**
     * YAML 流式标量安全化（双引号转义——任意自由文本含 {@code ": "}/{@code #}/
     * 逗号/花括号等均安全；内部双引号与反斜杠转义。花括号原样保留——
     * 双引号标量内合法，替换圆括号会腐蚀含 JSON 示例的提示词，issue 454）。
     *
     * <p>一期声明限制（L2 §3.7 减面）：council 完整互审拓扑与成员级
     * {@code condition_config}/{@code perspective}/{@code cross_review}/
     * {@code model_config}/{@code tools} 未编译（council 暂按 dag 形态执行，
     * 条件门控留后续迭代）。</p>
     *
     * @param value 原值
     * @return 安全标量
     */
    static String sanitize(final String value) {
        if (value == null || value.isBlank()) {
            return "\"member\"";
        }
        String escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").strip();
        return '"' + escaped + '"';
    }
}
