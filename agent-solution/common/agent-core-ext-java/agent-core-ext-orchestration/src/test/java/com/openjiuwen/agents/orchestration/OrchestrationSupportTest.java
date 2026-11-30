/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static com.openjiuwen.agents.orchestration.JsonValues.asList;
import static com.openjiuwen.agents.orchestration.JsonValues.map;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DispatchHistory, OutputArchive, SkillSubAgents and BlueprintTemplates.
 */
class OrchestrationSupportTest {
    @TempDir
    Path root;

    @Test
    void dispatchHistoryFlagsRepeatedBatchPerOwnerWithinTtl() {
        AtomicLong now = new AtomicLong(1_000L);
        DispatchHistory history = new DispatchHistory(now::get);
        List<String> batch = List.of("第 1-6 章", "第 7-12 章", "第 13-18 章");

        assertThat(history.checkAndRecord("s1", batch)).isEmpty();
        assertThat(history.checkAndRecord("s2", batch)).as("other session").isEmpty();
        assertThat(history.checkAndRecord("s1", List.of("第 1-6 章", "第 19-24 章", "第 25-30 章")))
                .as("1 of 3 overlapping").isEmpty();
        assertThat(history.checkAndRecord("s1", batch)).get().asString().contains("重复派发检测").contains("3 个子Agent中有 3 个");
        now.addAndGet(DispatchHistory.TTL_MILLIS);
        assertThat(history.checkAndRecord("s1", batch)).as("expired").isEmpty();
        assertThat(history.checkAndRecord("s1", List.of("only one"))).isEmpty();
        assertThat(history.checkAndRecord("s1", List.of("only one"))).as("needs at least 2 overlapping").isEmpty();
    }

    @Test
    void failedDispatchIsForgottenSoTheSameBatchCanBeRetried() {
        // 成员模型调用失败后原样重试，不应被当成重复派发拦下
        DispatchHistory history = new DispatchHistory(() -> 1_000L);
        List<String> batch = List.of("技术视角", "成本视角", "政策视角");

        assertThat(history.checkAndRecord("s1", batch)).isEmpty();
        assertThat(history.checkAndRecord("s1", batch)).as("正在执行的那批仍算在内").isPresent();
        assertThat(history.forget("s1", batch)).isTrue();
        assertThat(history.checkAndRecord("s1", batch)).as("失败的那批撤销后，原样重试放行").isEmpty();
        assertThat(history.checkAndRecord("s1", batch)).as("重试那次跑完后照旧拦").get().asString()
                .contains("执行失败或被取消的派发不计入");
        assertThat(history.forget("s2", batch)).as("别的会话没有这条记录").isFalse();
    }

    @Test
    void blockedDuplicateIsNotRecorded() {
        DispatchHistory history = new DispatchHistory(() -> 1_000L);
        List<String> batch = List.of("第 1-6 章", "第 7-12 章");

        assertThat(history.checkAndRecord("s1", batch)).isEmpty();
        assertThat(history.checkAndRecord("s1", batch)).isPresent();
        assertThat(history.forget("s1", batch)).isTrue();
        assertThat(history.forget("s1", batch)).as("被拦下的那次没有派发出去，不留记录").isFalse();
        assertThat(history.checkAndRecord("s1", batch)).isEmpty();
    }

    @Test
    void outputViewSavesLongTextAndReturnsPreview() throws IOException {
        Map<String, Object> shortView = OutputArchive.view("short", root, "runs/a.md", 10, false);
        Map<String, Object> longView = OutputArchive.view("x".repeat(25), root, "runs/b.md", 10, false);
        Map<String, Object> alwaysView = OutputArchive.view("short", root, "runs/c.md", 10, true);
        Map<String, Object> noRoot = OutputArchive.view("y".repeat(25), null, "runs/d.md", 10, false);
        Map<String, Object> escaping = OutputArchive.view("z".repeat(25), root, "../escape.md", 10, true);

        assertThat(shortView).containsEntry("output", "short").doesNotContainKey("output_file");
        assertThat(longView).containsEntry("output_file", "runs/b.md").containsEntry("output_chars", 25);
        assertThat(String.valueOf(longView.get("output"))).startsWith("x".repeat(10) + "\n…[共 25 字，完整内容见 runs/b.md]");
        assertThat(Files.readString(root.resolve("runs/b.md"))).isEqualTo("x".repeat(25));
        assertThat(alwaysView).containsEntry("output_file", "runs/c.md").containsEntry("output", "short");
        assertThat(String.valueOf(noRoot.get("output"))).endsWith("已截断]");
        assertThat(escaping).doesNotContainKey("output_file");
        assertThat(OutputArchive.safeSegment("r1/b-2 x")).isEqualTo("r1_b-2_x");
        assertThat(OutputArchive.safeSegment("")).isEqualTo("_");
    }

    @Test
    void workflowDataListsStepsWithFiles() throws IOException {
        LinkedHashMap<String, StepOutcome> outcomes = new LinkedHashMap<>();
        outcomes.put("s1", new StepOutcome("s1", "m1", false, "long ".repeat(400), "b-1"));
        outcomes.put("s2", new StepOutcome("s2", "m2", true, "", "b-2"));
        BlueprintResult result = new BlueprintResult("bp", outcomes, "final answer");

        Map<String, Object> data = OutputArchive.workflowData("wf-42", result, root);

        assertThat(data).containsEntry("status", "completed").containsEntry("workflow_id", "wf-42")
                .containsEntry("final_output", "final answer").containsKey("files");
        List<?> steps = asList(data.get("steps"));
        assertThat(map(steps.get(0))).containsEntry("output_file", "workflows/wf-42/s1_output.md");
        assertThat(map(steps.get(1))).containsEntry("skipped", true).containsEntry("branch_id", "b-2")
                .doesNotContainKey("output_file");
        assertThat(Files.readString(root.resolve("workflows/wf-42/s1_output.md"))).isEqualTo("long ".repeat(400));
    }

    @Test
    void skillDocParsesFrontmatterAndDeclaredTools() {
        SkillSubAgents.SkillDoc doc = SkillSubAgents.parse(
                "---\r\nname: s\r\ndescription: d\r\nallowed-tools: read_file, grep bash\r\n---\r\n\r\n# 正文\r\n做事\r\n");
        SkillSubAgents.SkillDoc listTools = SkillSubAgents.parse("---\nname: s\ntools: [kb_search, '*']\n---\nbody");
        SkillSubAgents.SkillDoc plain = SkillSubAgents.parse("没有 frontmatter 的正文");
        SkillSubAgents.SkillDoc broken = SkillSubAgents.parse("---\nname: [unclosed\n---\nbody");

        assertThat(doc.body()).isEqualTo("# 正文\n做事");
        assertThat(doc.declaredTools()).containsExactly("read_file", "grep", "bash");
        assertThat(listTools.declaredTools()).containsExactly("kb_search", "*");
        assertThat(plain.frontmatter()).isEmpty();
        assertThat(plain.body()).isEqualTo("没有 frontmatter 的正文");
        assertThat(broken.frontmatter()).isEmpty();
        assertThat(broken.body()).isEqualTo("body");
    }

    @Test
    void skillToolsIntersectWithAllowedSet() {
        List<String> allowed = List.of("read_file", "grep", "kb_search");

        assertThat(SkillSubAgents.toolsFor(List.of("grep", "bash", "read_file"), allowed))
                .containsExactly("grep", "read_file");
        assertThat(SkillSubAgents.toolsFor(List.of(), allowed)).isEqualTo(allowed);
        assertThat(SkillSubAgents.toolsFor(List.of("*"), allowed)).isEqualTo(allowed);
        assertThat(SkillSubAgents.unavailableTools(List.of("grep", "bash", "*"), allowed)).containsExactly("bash");
    }

    @Test
    void skillTextsCarrySkillAndTask() {
        assertThat(SkillSubAgents.guidance("deep", "BODY")).startsWith("# 技能指导（Skill Guidance）")
                .contains("「deep」").endsWith("BODY");
        assertThat(SkillSubAgents.inlineText("deep", "BODY", "TASK")).contains("<skill name=\"deep\">\nBODY\n</skill>")
                .endsWith("Task: TASK");
    }

    @Test
    void forkInputRendersRecentDialogueBeforeTask() {
        String input = SkillSubAgents.forkInput("任务 T", List.of(new UserMessage("问 1"), new AssistantMessage("答 1"),
                new UserMessage("问 2")));
        StringBuilder huge = new StringBuilder();
        List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> many = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(new UserMessage("m" + i + " " + "长".repeat(1500)));
            huge.append(i);
        }
        String capped = SkillSubAgents.forkInput("T", many);

        assertThat(input).isEqualTo("[父对话（最近 3 条）]\n用户：问 1\n\n助手：答 1\n\n用户：问 2\n\n---\n\n[任务]\n任务 T");
        assertThat(SkillSubAgents.forkInput("T", List.of())).isEqualTo("T");
        assertThat(capped).contains("m29 ").doesNotContain("m0 ")
                .hasSizeLessThan(SkillSubAgents.FORK_MAX_TOTAL_CHARS + 500);
    }

    @Test
    void templatesResolveByNameOrTeamName() {
        assertThat(BlueprintTemplates.resolve(OrchestrationSupportTest.class, "demo-team")).hasValue("demo-team");
        assertThat(BlueprintTemplates.resolve(OrchestrationSupportTest.class, "演示团队")).hasValue("demo-team");
        assertThat(BlueprintTemplates.resolve(OrchestrationSupportTest.class, "../secrets")).isEmpty();
        assertThat(BlueprintTemplates.load(OrchestrationSupportTest.class, "演示团队")).get().asString()
                .contains("id: demo-team");
        assertThat(BlueprintTemplates.load(OrchestrationSupportTest.class, "动态团队")).as("marker, not a file").isEmpty();
        assertThat(BlueprintTemplates.load(OrchestrationSupportTest.class, "a/b")).isEmpty();
        assertThat(BlueprintTemplates.teamNames(OrchestrationSupportTest.class))
                .containsEntry("演示团队", "demo-team").containsEntry("动态团队", "@dynamic");
    }
}
