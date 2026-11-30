/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * list_dir 工具——递归列文件（相对 corpus 根，排序）。
 *
 * @since 2026-09
 */
final class ListDirTool extends Tool {
    private final Path corpusDir;

    ListDirTool(Path corpusDir) {
        super(ToolCard.builder().id("list_dir").name("list_dir")
                .description("List files under the corpus (recursive, sorted). "
                        + "Optional path narrows the subtree.")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of("path", Map.of("type", "string",
                                "description", "Optional subdirectory path")),
                        "required", List.of()))
                .build());
        this.corpusDir = corpusDir;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        try {
            Path base = args.get("path") != null && !String.valueOf(args.get("path")).isBlank()
                    ? BenchRules.safeRel(String.valueOf(args.get("path")), this.corpusDir)
                    : this.corpusDir;
            return Map.of("entries", BenchRules.walkSorted(base, this.corpusDir));
        } catch (IllegalArgumentException | IllegalStateException e) {
            // S2-X2 变体 F（容错提示）：错误路径附语料根的实际顶层——qp-on r2 实证
            // 模型抄错路径（arm_a5 漏 corpus/ 前缀）后在错误堆上盲飞幻觉交卷；
            // 第一轮就把正确相对根喂回，阻断盲飞起点
            String roots;
            try {
                roots = BenchRules.walkSorted(this.corpusDir, this.corpusDir).stream()
                        .map(String::valueOf).filter(p -> p.startsWith("corpus/"))
                        .map(p -> p.split("/")[1]).distinct()
                        .collect(java.util.stream.Collectors.joining(", "));
            } catch (IllegalStateException | IllegalArgumentException suppressed) {
                roots = "";
            }
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage()
                    + (roots.isEmpty() ? "" : " — valid corpus roots: " + roots));
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
    }

final class ReadFileTool extends Tool {
    private final Path corpusDir;

    /**
     * S2-X2 P5 已读去重：重读返回结构化摘要而非全文——多工具批量读取下
     * 模型失忆导致的平均 5 遍重读（partial1 实证）直接断流。 */
    private final java.util.Set<String> readFiles = java.util.concurrent.ConcurrentHashMap.newKeySet();

    ReadFileTool(Path corpusDir) {
        super(ToolCard.builder().id("read_file").name("read_file")
                .description("Read a file's text content (up to 64k chars).")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of("path", Map.of("type", "string",
                                "description", "File path")),
                        "required", List.of("path")))
                .build());
        this.corpusDir = corpusDir;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String rel = String.valueOf(args.getOrDefault("path", ""));
        try {
            Path p = BenchRules.safeRel(rel, this.corpusDir);
            String text = Files.readString(p, StandardCharsets.UTF_8);
            // P5 作用域修正（写-读循环 bug）：去重只对不可变语料——模型自己
            // 写的 out/ 工件每次 read 都须返回全文（验证写入是合理行为，
            // already_read 拦截会造成"写了→读被拦→不确定→再写"的 13 次循环）
            if (readFiles.contains(rel) && !rel.startsWith("out/")) {
                String digest = BenchRules.csvDigest(text);
                return Map.of("already_read", true, "path", rel,
                        "summary", digest != null ? digest
                                : text.substring(0, Math.min(500, text.length())),
                        "hint", "already read before — summary above; "
                                + "use grep for specific lines instead of re-reading");
            }
            readFiles.add(rel);
            boolean truncated = text.length() >= BenchRules.MAX_READ_CHARS;
            if (truncated) {
                text = text.substring(0, BenchRules.MAX_READ_CHARS);
            }
            return Map.of("path", rel, "text", text, "truncated", truncated);
        } catch (IOException | IllegalArgumentException e) {
            // S2-X2 容错提示（4-lens 实战回灌）：错误路径附语料根顶层——read_file
            // 是 qp-on r2 盲飞的另一半坑（漏 corpus/ 前缀时同样无纠偏信息）
            String roots = BenchRules.corpusRootsHint(this.corpusDir);
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage()
                    + (roots.isEmpty() ? "" : " — valid corpus roots: " + roots));
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
    }

final class GrepTool extends Tool {
    private final Path corpusDir;

    GrepTool(Path corpusDir) {
        super(ToolCard.builder().id("grep").name("grep")
                .description("Regex search across corpus files. Returns matching lines "
                        + "with file and line number (capped at 60).")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "pattern", Map.of("type", "string",
                                        "description", "Regex pattern"),
                                "path", Map.of("type", "string",
                                        "description", "Optional subtree path")),
                        "required", List.of("pattern")))
                .build());
        this.corpusDir = corpusDir;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        try {
            Pattern rx = Pattern.compile(String.valueOf(args.getOrDefault("pattern", "")));
            Path base = args.get("path") != null && !String.valueOf(args.get("path")).isBlank()
                    ? BenchRules.safeRel(String.valueOf(args.get("path")), this.corpusDir)
                    : this.corpusDir;
            List<Map<String, Object>> hits = new ArrayList<>();
            for (Path p : BenchRules.walkSorted(base, this.corpusDir).stream()
                    .map(rel -> this.corpusDir.resolve(rel))
                    .toList()) {
                if (hits.size() >= BenchRules.MAX_GREP_LINES) {
                    break;
                }
                List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size() && hits.size() < BenchRules.MAX_GREP_LINES; i++) {
                    if (rx.matcher(lines.get(i)).find()) {
                        String t = lines.get(i);
                        hits.add(Map.of(
                                "file", this.corpusDir.relativize(p).toString().replace('\\', '/'),
                                "line", i + 1,
                                "text", t.length() > 200 ? t.substring(0, 200) : t));
                    }
                }
            }
            return Map.of("matches", hits, "capped", hits.size() >= BenchRules.MAX_GREP_LINES);
        } catch (IOException | IllegalArgumentException | IllegalStateException e) {
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
    }

final class WriteArtifactTool extends Tool {
    private final Path artifactDir;

    WriteArtifactTool(Path artifactDir) {
        // 深轮勘误（信封家族四例的根因）：旧卡 schema 声明 content
        // type:"object" 而描述括号补"OR the full text as a string"——
        // schema-守法模型（qf）依类型把整篇报告包成 JSON 信封是守法行为
        // 非违规（ds 听描述、qf 听类型，四例同族由此而生）。修复：类型
        // 改诚实联合 ["object","string"]，描述按工件种类分流；invoke 对
        // 文本后缀路径收 Map/List 时拒绝+纠正回喂（不静默重写，
        // 保"落盘=模型原始输出"）。
        super(ToolCard.builder().id("write_artifact").name("write_artifact")
                .description("Write an artifact file under out/. Call this EARLY "
                        + "with a partial draft, then call it again to revise.")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "path", Map.of("type", "string",
                                        "description", "Artifact path, e.g. out/v2a5.json"),
                                "content", Map.of(
                                        "type", List.of("object", "string"),
                                        "description", "For Markdown/plain-text "
                                        + "artifacts (.md/.txt): the FULL text "
                                        + "as ONE string value (never a wrapped "
                                        + "JSON object). For structured "
                                        + "artifacts (.json): the fields as a "
                                        + "JSON object.")),
                        "required", List.of("path", "content")))
                .build());
        this.artifactDir = artifactDir;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String rel = String.valueOf(args.getOrDefault("path", ""));
        Object content = args.get("content");
        // S2-X2 装置修复（首跑 bugged1 实证）：agent-core 0.1.15 下模型偶发
        // 裸文件名（漏 out/ 前缀）→ 工件落 work 根、V2Checker 读不到（CA1.1 全灭
        // 假象）。裸名归一到 out/<name>；空 path 诚实报错提示（不猜任务名）
        if (rel.isBlank()) {
            return Map.of("error", "path is required (e.g. out/v2a5.json) — "
                    + "content was NOT written, retry with path");
        }
        if (!rel.contains("/")) {
            rel = "out/" + rel;
        }
        // 文本工件收到结构化 content → 拒绝+纠正（信封家族治本；V2 的
        // .json 工件不受影响——仍走对象序列化）
        if ((rel.endsWith(".md") || rel.endsWith(".txt"))
                && (content instanceof Map || content instanceof List)) {
            return Map.of("error", "for Markdown/text artifacts, content "
                    + "must be the full text as ONE string value (you passed "
                    + "a wrapped JSON object). Resubmit with content as a "
                    + "plain string.");
        }
        try {
            Path target = BenchRules.safeRel(rel, this.artifactDir);
            Files.createDirectories(target.getParent() != null
                    ? target.getParent() : this.artifactDir);
            String text;
            if (content == null) {
                text = "{}";
            } else if (content instanceof Map || content instanceof List) {
                text = new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(content);
            } else {
                text = String.valueOf(content);
            }
            Files.writeString(target, text, StandardCharsets.UTF_8);
            return Map.of("path", rel, "bytes", text.length());
        } catch (IOException | IllegalArgumentException e) {
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
}