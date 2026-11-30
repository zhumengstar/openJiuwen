/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.team;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaAgentTeamRepo;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * DaTeamBlueprintCompiler 单测：表定义→蓝图 YAML、mode 映射、
 * 依赖图、YAML 标量安全化（任意自由文本含引号/冒号/花括号不破形）。
 *
 * @since 0.1.4
 */
public class DaTeamBlueprintCompilerTest {
    /**
     * 两成员带依赖：id/type/members/steps 四段齐、mode 映射 graph→dag、
     * role 前缀进 instruction、depends_on 展开、member.id 为步骤 id 空间。
     */
    @Test
    void compile_twoMembersWithDependency() {
        DaAgentTeamRepo.TeamRow team = new DaAgentTeamRepo.TeamRow(
                "team-1", "调研组", "desc", "graph", true, false, true, null);
        List<DaAgentTeamRepo.MemberRow> members = List.of(
                new DaAgentTeamRepo.MemberRow("m-uuid-1", "team-1", "检索员",
                        "检索规范", "检索资料", null, "[]", null, "[]", 0),
                new DaAgentTeamRepo.MemberRow("m-uuid-2", "team-1", "撰写员",
                        null, "撰写报告", null, "[\"m-uuid-1\"]", null, "[]", 1));
        String yaml = new DaTeamBlueprintCompiler()
                .compileToYaml(new DaAgentTeamRepo.TeamWithMembers(team, members));
        assertThat(yaml).contains("id: \"调研组\"")
                .contains("type: dag")
                .contains("id: \"m-uuid-1\"")
                .contains("member: \"m-uuid-2\"")
                .contains("depends_on: [\"m-uuid-1\"]")
                .contains("instruction: \"检索员：检索规范；检索资料\"");
        // 序意图承载：步骤按 sort_order 展开（m-uuid-1 先于 m-uuid-2）；
        // 在场守卫先行——indexOf(-1) 会让小于比较空转
        assertThat(yaml).contains("member: \"m-uuid-1\"");
        assertThat(yaml.indexOf("member: \"m-uuid-1\""))
                .isLessThan(yaml.indexOf("member: \"m-uuid-2\""));
        // round-trip：编译产出可被 BlueprintLoader 解析（运行期装载契约）
        assertThat(com.openjiuwen.agents.orchestration.BlueprintLoader.load(yaml)).isNotNull();
    }

    /**
     * mode 映射词表：pipeline/parallel 直映，council 一期按 dag（声明限制）。
     */
    @Test
    void modeMapping_councilFallsBackToDag() {
        assertThat(yamlTypeOf("pipeline")).isEqualTo("pipeline");
        assertThat(yamlTypeOf("parallel")).isEqualTo("parallel");
        assertThat(yamlTypeOf("council")).isEqualTo("dag");
        assertThat(yamlTypeOf(null)).isEqualTo("dag");
    }

    /**
     * sanitize 空白分支：空串/纯空白同 null 走缺省值（DB '' 落形态）。
     */
    @Test
    void sanitize_blankFallsBackToDefault() {
        assertThat(DaTeamBlueprintCompiler.sanitize("")).isEqualTo("\"member\"");
        assertThat(DaTeamBlueprintCompiler.sanitize("   ")).isEqualTo("\"member\"");
    }

    /**
     * 标量安全化：自由文本含双引号/冒号/花括号/换行不破 YAML 形态。
     */
    @Test
    void sanitize_escapesYamlHostileText() {
        assertThat(DaTeamBlueprintCompiler.sanitize("含\"引号\"与: 冒号"))
                .isEqualTo("\"含\\\"引号\\\"与: 冒号\"");
        // 花括号原样保留，避免替换圆括号腐蚀含 JSON 示例的提示词
        assertThat(DaTeamBlueprintCompiler.sanitize("示例 {\"k\": 1}"))
                .isEqualTo("\"示例 {\\\"k\\\": 1}\"");
        assertThat(DaTeamBlueprintCompiler.sanitize(null)).isEqualTo("\"member\"");
    }

    /**
     * parallel 模式：steps 必须省略以满足 core validateParallel 校验，
     * members 全量在场。
     */
    @Test
    void parallelMode_omitsStepsForCoreValidation() {
        DaAgentTeamRepo.TeamRow team = new DaAgentTeamRepo.TeamRow(
                "t", "n", null, "parallel", true, false, false, null);
        String yaml = new DaTeamBlueprintCompiler()
                .compileToYaml(new DaAgentTeamRepo.TeamWithMembers(team, List.of(
                        new DaAgentTeamRepo.MemberRow("m-1", "t", "r", null, "任务",
                                null, "[]", null, "[]", 0))));
        assertThat(yaml).contains("type: parallel").contains("id: \"m-1\"");
        assertThat(yaml).doesNotContain("steps:");
        // round-trip：core 校验器全分支可解析（parallel 带 steps 即抛）
        assertThat(com.openjiuwen.agents.orchestration.BlueprintLoader.load(yaml)).isNotNull();
    }

    /**
     * parallel 非空 depends_on 丢弃 WARN 回归：静默拓扑变形可观测（日志
     * 捕获断言——WARN 块删除则红）。
     */
    @Test
    void parallelMode_nonEmptyDepends_warned() {
        ch.qos.logback.classic.Logger log = logbackLogger(DaTeamBlueprintCompiler.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        log.addAppender(appender);
        ch.qos.logback.classic.Level prior = log.getLevel();
        log.setLevel(ch.qos.logback.classic.Level.INFO);
        try {
            DaAgentTeamRepo.TeamRow team = new DaAgentTeamRepo.TeamRow(
                    "t", "n", null, "parallel", true, false, false, null);
            new DaTeamBlueprintCompiler().compileToYaml(new DaAgentTeamRepo.TeamWithMembers(team,
                    List.of(new DaAgentTeamRepo.MemberRow("m-1", "t", "r", null, "任务",
                            null, "[\"m-0\"]", null, "[]", 0))));
        } finally {
            log.setLevel(prior);
            log.detachAppender(appender);
        }
        assertThat(appender.list.stream()
                .anyMatch(e -> e.getFormattedMessage().contains("depends_on ignored in parallel mode")))
                .isTrue();
    }

    private String yamlTypeOf(final String mode) {
        DaAgentTeamRepo.TeamRow team = new DaAgentTeamRepo.TeamRow(
                "t", "n", null, mode, true, false, false, null);
        String yaml = new DaTeamBlueprintCompiler()
                .compileToYaml(new DaAgentTeamRepo.TeamWithMembers(team, List.of()));
        return yaml.split("type: ", 2)[1].split("\n", 2)[0].strip();
    }

    /**
     * 取 logback 具体 Logger（instanceof 守卫零 cast）。
     *
     * @param slf4jName 日志名类
     * @return logback Logger
     */
    private static ch.qos.logback.classic.Logger logbackLogger(final Class<?> slf4jName) {
        org.slf4j.Logger slf4j = org.slf4j.LoggerFactory.getLogger(slf4jName);
        if (slf4j instanceof ch.qos.logback.classic.Logger logback) {
            return logback;
        }
        throw new AssertionError("logback binding expected but got: " + slf4j.getClass());
    }
}
