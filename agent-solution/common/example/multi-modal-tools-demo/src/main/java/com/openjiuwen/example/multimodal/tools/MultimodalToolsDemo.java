/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.tools;

import com.openjiuwen.core.runner.Runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.imageio.ImageIO;

/**
 * 多模态图片工具 demo 入口。
 *
 * <p>两种模式：</p>
 * <ul>
 *   <li>默认：装配 ReActAgent（视觉模型 + 七个多模态工具），对图片提问，由模型自行决定调用哪些工具；</li>
 *   <li>{@code --self-test}：不经过 Agent 直接调用各工具，检查工具链路；
 *       无 API Key 也能运行（跳过 document_extract 与 vote_answer）。</li>
 * </ul>
 *
 * <p>未指定 {@code --image} 时生成一张示例页面（小字号销售表 + 竖排批注）并使用内置问题，输出中附标准答案便于对照。</p>
 *
 * @since 2026-10-22
 */
public final class MultimodalToolsDemo {
    private static final Logger LOG = LoggerFactory.getLogger(MultimodalToolsDemo.class);

    /**
     * 入口类，不可实例化。
     */
    private MultimodalToolsDemo() {
    }

    /**
     * demo 入口。
     *
     * @param args 命令行参数，见 {@link #usage()}
     * @throws Exception 生成示例图片失败，或自测时工具调用抛出异常
     */
    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        if (opts.containsKey("--help")) {
            LOG.info("{}", usage());
            return;
        }
        DemoModelConfig config = DemoModelConfig.fromEnv();
        LOG.info("model config: {}", config);

        List<String> images = splitImages(opts.get("--image"));
        boolean isSample = images.isEmpty();
        String question = opts.get("--question");
        if (isSample) {
            Path sample = SampleImages.writeSamplePage(Files.createTempDirectory("multimodal-tools-demo"));
            images = List.of(sample.toString());
            question = question == null ? SampleImages.SAMPLE_QUESTION : question;
            LOG.info("no --image given, generated sample page: {}", sample);
        }
        if (question == null || question.isBlank()) {
            LOG.error("--question is required when --image is given");
            return;
        }

        if (opts.containsKey("--self-test")) {
            Map<String, Integer> region = isSample ? SampleImages.TABLE_REGION : centerRegion(images.get(0));
            new ToolSelfTest().run(images.get(0), region, question, config);
            printExpected(isSample, question);
            return;
        }
        if (!config.hasApiKey()) {
            LOG.warn("VISION_API_KEY is not set; set VISION_API_KEY / VISION_BASE_URL / VISION_MODEL, "
                    + "or run with --self-test to check the tools without a model");
            return;
        }
        runAgent(config, images, question);
        printExpected(isSample, question);
    }

    /**
     * 装配 Agent 并执行一次问答。
     *
     * @param config   模型配置
     * @param images   图片来源
     * @param question 问题
     */
    private static void runAgent(DemoModelConfig config, List<String> images, String question) {
        String query = buildQuery(images, question);
        LOG.info("query:\n{}", query);
        long start = System.nanoTime();
        try (MultimodalToolsAgent agent = MultimodalToolsAgent.create(config)) {
            LOG.info("mounted tools: {}", agent.toolIds());
            Object result = agent.ask(query, UUID.randomUUID().toString());
            LOG.info("agent finished in {} s", (System.nanoTime() - start) / 1_000_000_000L);
            LOG.info("answer:\n{}", outputOf(result));
        } finally {
            Runner.stop().toCompletableFuture().join();
        }
    }

    /**
     * 拼装用户消息：图片来源列表 + 问题。
     *
     * @param images   图片来源
     * @param question 问题
     * @return 用户消息
     */
    static String buildQuery(List<String> images, String question) {
        StringBuilder sb = new StringBuilder("图片：\n");
        for (int i = 0; i < images.size(); i++) {
            sb.append(i + 1).append(". ").append(images.get(i)).append('\n');
        }
        return sb.append("\n问题：").append(question).toString();
    }

    /**
     * 取 Agent 结果中的最终回复。
     *
     * @param result Agent 结果
     * @return 最终回复文本
     */
    static String outputOf(Object result) {
        if (result instanceof Map<?, ?> map && map.containsKey("output")) {
            Object output = map.get("output");
            if (output instanceof Map<?, ?> nested && nested.containsKey("output")) {
                return String.valueOf(nested.get("output"));
            }
            return String.valueOf(output);
        }
        return String.valueOf(result);
    }

    /**
     * 使用示例页面时打印标准答案。
     *
     * @param isSample 是否使用示例页面
     * @param question 实际问题
     */
    private static void printExpected(boolean isSample, String question) {
        if (isSample && SampleImages.SAMPLE_QUESTION.equals(question)) {
            LOG.info("expected answer: {}", SampleImages.SAMPLE_ANSWER);
        }
    }

    /**
     * 自测用裁剪区域：取本地图片中央一半。
     *
     * @param image 本地图片路径
     * @return 裁剪区域
     * @throws IOException 读图失败时抛出
     */
    private static Map<String, Integer> centerRegion(String image) throws IOException {
        BufferedImage decoded = ImageIO.read(Path.of(image).toFile());
        if (decoded == null) {
            throw new IOException("--self-test needs a local image file: " + image);
        }
        int width = Math.max(1, decoded.getWidth() / 2);
        int height = Math.max(1, decoded.getHeight() / 2);
        return Map.of("x", decoded.getWidth() / 4, "y", decoded.getHeight() / 4, "width", width, "height", height);
    }

    /**
     * 拆分逗号分隔的图片列表。
     *
     * @param raw 原始参数
     * @return 图片来源列表
     */
    static List<String> splitImages(String raw) {
        List<String> images = new ArrayList<>();
        if (raw == null) {
            return images;
        }
        for (String part : raw.split(",")) {
            if (!part.isBlank()) {
                images.add(part.trim());
            }
        }
        return images;
    }

    /**
     * 解析 {@code --key value} 与 {@code --flag} 形式的参数。
     *
     * @param args 命令行参数
     * @return 参数表
     */
    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                continue;
            }
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                opts.put(args[i], args[i + 1]);
                i++;
            } else {
                opts.put(args[i], "");
            }
        }
        return opts;
    }

    /**
     * 用法说明。
     *
     * @return 用法文本
     */
    private static String usage() {
        return String.join("\n", "usage: MultimodalToolsDemo [--image <p1,p2>] [--question <text>] [--self-test]",
                "  --image      image sources, comma separated (local path, http(s) URL or data URL);",
                "               omitted: a generated sample page and a built-in question are used",
                "  --question   question about the images (required with --image)",
                "  --self-test  call each tool directly without the agent;",
                "               document_extract and vote_answer only run with a key",
                "env: VISION_API_KEY, VISION_BASE_URL, VISION_MODEL, VISION_PROVIDER (default OpenAI),",
                "     VISION_TEMPERATURE (default 0), VOTE_TEMPERATURE (default 0.7),",
                "     VISION_MAX_TOKENS (default 4096),",
                "     VOTE_SAMPLES (default 3, max 9), VOTE_TIMEOUT_SECONDS (default 300),",
                "     DOCUMENT_EXTRACT_TIMEOUT_SECONDS (default 300)");
    }
}
