/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.tools.ImageObserveTool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * demo 装配与工具链路测试，不调用真实模型。
 *
 * @since 2026-10-22
 */
class MultimodalToolsDemoTest {
    private static final List<String> ALL_TOOLS = List.of("image_observe", "image_crop", "image_rotate",
            "image_resize", "desktop_screenshot", "document_extract", "vote_answer");

    @Test
    void mountsAllSevenToolsAndUninstallsThem() {
        DemoModelConfig config = DemoModelConfig.from(
                Map.of("VISION_API_KEY", "test-key", "VISION_BASE_URL", "http://127.0.0.1:9/v1"));
        MultimodalToolsAgent agent = MultimodalToolsAgent.create(config);
        try {
            assertThat(agent.toolIds()).containsExactlyElementsOf(ALL_TOOLS);
            assertThat(agent.agent().getAbilityManager().getTools()).containsKeys(ALL_TOOLS.toArray(String[]::new));
            assertThat(Runner.resourceMgr().getTool("vote_answer")).isNotNull();
        } finally {
            agent.close();
        }
        assertThat(agent.agent().getAbilityManager().getTools()).doesNotContainKeys(ALL_TOOLS.toArray(String[]::new));
        for (String id : ALL_TOOLS) {
            assertThat(Runner.resourceMgr().getTool(id)).as(id).isNull();
        }
    }

    @Test
    void selfTestRunsImageToolsAndPassesDerivedAssets(@TempDir Path dir) throws Exception {
        Path page = SampleImages.writeSamplePage(dir);
        List<ToolSelfTest.Step> steps = new ToolSelfTest().run(page.toString(), SampleImages.TABLE_REGION,
                SampleImages.SAMPLE_QUESTION, DemoModelConfig.from(Map.of()));

        assertThat(steps).extracting(ToolSelfTest.Step::tool).containsExactly("image_observe", "image_crop",
                "image_rotate", "image_resize", "desktop_screenshot");
        assertThat(steps.subList(0, 4)).allMatch(ToolSelfTest.Step::success);
        Map<?, ?> crop = (Map<?, ?>) steps.get(1).data();
        Map<?, ?> asset = (Map<?, ?>) crop.get("asset");
        assertThat(asset.get("width")).isEqualTo(660);
        assertThat(asset.get("height")).isEqualTo(200);
        assertThat(ToolSelfTest.assetSource(steps.get(1))).hasValueSatisfying(
                ref -> assertThat(ref).startsWith("asset:img-"));
        assertThat(String.valueOf(crop)).doesNotContain("iVBORw0KGgo");
        // 单测按 headless 运行，截图显式失败而不是返回占位成功
        assertThat(steps.get(4).success()).isFalse();
        assertThat(String.valueOf(steps.get(4).data())).contains("ENVIRONMENT_UNAVAILABLE");
    }

    @Test
    void extractTextFeedsVoteContextOnlyOnSuccess() {
        assertThat(ToolSelfTest.extractText(new ToolSelfTest.Step("document_extract", true,
                Map.of("extract", "TABLES: East Q3 4,286", "images_used", 1)))).contains("TABLES: East Q3 4,286");
        assertThat(ToolSelfTest.extractText(new ToolSelfTest.Step("document_extract", true, Map.of("extract", " "))))
                .isEmpty();
        assertThat(ToolSelfTest.extractText(new ToolSelfTest.Step("document_extract", false,
                Map.of("reason", "IMAGE_PROCESS_FAILED")))).isEmpty();
    }

    @Test
    void toolMessageCarriesNoBase64(@TempDir Path dir) throws Exception {
        Path page = SampleImages.writeSamplePage(dir);
        Object output = new ImageObserveTool(ObservationToolServices.createDefault())
                .invoke(Map.of("images", List.of(Map.of("source", page.toString()))), Map.of());

        assertThat(output).isInstanceOf(ToolOutput.class);
        String message = AbilityManager.buildToolMessageContent(output);
        // 图片走独立的多模态消息，工具消息里只有摘要，不含 PNG 的 base64 正文
        assertThat(message).doesNotContain("iVBORw0KGgo").hasSizeLessThan(4096);
    }

    @Test
    void configHidesApiKeyAndAppliesDefaults() {
        DemoModelConfig config = DemoModelConfig.from(Map.of("VISION_API_KEY", "secret-value",
                "VOTE_TEMPERATURE", "bad", "VISION_MAX_TOKENS", "-1"));

        assertThat(config.toString()).doesNotContain("secret-value");
        assertThat(config.provider()).isEqualTo("OpenAI");
        assertThat(config.voteTemperature()).isEqualTo(0.7);
        assertThat(config.maxTokens()).isEqualTo(4096);
        assertThat(DemoModelConfig.from(Map.of("VISION_API_KEY", " ")).hasApiKey()).isFalse();
    }

    @Test
    void buildsQueryAndParsesArguments() {
        assertThat(MultimodalToolsDemo.buildQuery(List.of("/a.png", "/b.png"), "q"))
                .isEqualTo("图片：\n1. /a.png\n2. /b.png\n\n问题：q");
        assertThat(MultimodalToolsDemo.parseArgs(new String[] {"--self-test", "--image", "a.png, b.png"}))
                .containsEntry("--self-test", "").containsEntry("--image", "a.png, b.png");
        assertThat(MultimodalToolsDemo.splitImages("a.png, ,b.png")).containsExactly("a.png", "b.png");
        assertThat(MultimodalToolsDemo.outputOf(Map.of("output", "42"))).isEqualTo("42");
    }
}
