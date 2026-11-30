/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SKILL.md frontmatter 的最小 YAML 子集解析/重建。
 *
 * <p>解析逐字移植 Python backend/app/api/admin_skills.py 的 {@code _parse_frontmatter}：
 * 仅识别 {@code --- ... ---} 头部的单行 KV 与块标量（{@code >} / {@code >-} / {@code >+} /
 * {@code |} / {@code |-} / {@code |+}）；折叠标量（&gt;）按空格拼接、字面量（|）按换行拼接，
 * 缩进块行 strip 后拼接且丢弃空行；无冒号行 / 空键 / 空值行跳过；头部缺失或无闭合 ---
 * 时按「无 frontmatter」处理（meta 空、正文=全文）；正文仅剥前导 \n（Python lstrip("\n") 同款）。</p>
 *
 * <p>重建移植 {@code _build_skill_md}：单行 description 内联（与 Python f-string 逐字一致）；
 * 多行 description 按实施计划改写为 {@code >-} 折叠块（Python 原版会把换行原样内联产出非法
 * YAML，且与本解析器往返不一致——见 Phase 5 deviations），保证 parse(rebuild(x)) 语义幂等。</p>
 *
 * @since 0.1.0
 */
public final class SkillFrontmatter {
    /**
     * Python _parse_frontmatter 识别的块标量标记集合
     */
    private static final Set<String> BLOCK_SCALARS = Set.of(">", ">-", ">+", "|", "|-", "|+");

    private SkillFrontmatter() {
    }

    /**
     * 解析结果。
     *
     * @param name        frontmatter 的 name 键（缺失时 null，调用方回落目录名/slug）
     * @param description frontmatter 的 description 键（缺失时 ""，Python meta.get("description","") 同款）
     * @param body        去掉头部后的正文（仅剥前导 \n）
     * @return result
     * @since 0.1.0
     */
    public record Frontmatter(String name, String description, String body) {
    }

    /**
     * 移植 Python admin_skills.py _parse_frontmatter（失败按无 frontmatter 处理）
     *
     * @param md md
     * @return result
     */
    public static Frontmatter parse(String md) {
        String text = md == null ? "" : md;
        if (!text.startsWith("---")) {
            return new Frontmatter(null, "", text);
        }

        // Python: parts = text.split("---", 2)；len(parts) < 3 → ({}, text)
        int second = text.indexOf("---", 3);
        if (second < 0) {
            return new Frontmatter(null, "", text);
        }
        String headerBlock = text.substring(3, second);
        String rest = text.substring(second + 3);

        Map<String, String> meta = new LinkedHashMap<>();

        // Python: lines = parts[1].strip().splitlines()
        String header = headerBlock.strip();
        List<String> lines = splitLines(header);
        int i = 0;
        while (i < lines.size()) {
            String line = lines.get(i);
            int colon = line.indexOf(':');
            if (colon < 0) { // 无冒号行跳过（Python: ":" not in line）
                i++;
                continue;
            }

            // Python: key, _, value = line.partition(":")，两侧 strip
            String key = line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            if (key.isEmpty() || value.isEmpty()) { // Python: if not key or not value
                i++;
                continue;
            }
            if (BLOCK_SCALARS.contains(value)) {
                // 块标量：取后续以空格/Tab 开头的缩进行，strip 后丢弃空行；
                // "|" 前缀按 \n 拼接（字面量），">" 前缀按空格拼接（折叠）
                List<String> block = new ArrayList<>();
                i++;
                while (i < lines.size() && (lines.get(i).startsWith(" ") || lines.get(i).startsWith("\t"))) {
                    block.add(lines.get(i).strip());
                    i++;
                }
                String joiner = value.startsWith("|") ? "\n" : " ";
                meta.put(key, String.join(joiner, block.stream().filter(b -> !b.isEmpty()).toList()));
                continue;
            }
            meta.put(key, value);
            i++;
        }

        // Python: parts[2].lstrip("\n")——只剥前导换行符，\r 与其他空白保留
        int from = 0;
        while (from < rest.length() && rest.charAt(from) == '\n') {
            from++;
        }
        String name = meta.get("name");
        String description = meta.getOrDefault("description", "");
        return new Frontmatter(name, description, rest.substring(from));
    }

    /**
     * 重建 SKILL.md（移植 Python admin_skills.py _build_skill_md，正文 strip 后统一以单个换行收尾）。
     * 单行 description 内联；多行 description 输出 {@code >-} 折叠块（每行缩进 2 空格、丢弃空行，
     * 与 {@link #parse} 的折叠语义往返一致）。
     *
     * @param name name
     * @param description description
     * @param body body
     * @return result
     */
    public static String rebuild(String name, String description, String body) {
        String content = body == null ? "" : body.strip();
        String desc = description == null ? "" : description;
        StringBuilder sb = new StringBuilder("---\n");
        sb.append("name: ").append(name == null ? "" : name).append("\n");
        if (desc.indexOf('\n') >= 0 || desc.indexOf('\r') >= 0) {
            sb.append("description: >-\n");
            for (String line : desc.split("\\R", -1)) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty()) {
                    sb.append("  ").append(trimmed).append("\n");
                }
            }
        } else {
            sb.append("description: ").append(desc).append("\n");
        }
        sb.append("---\n\n").append(content).append("\n");
        return sb.toString();
    }

    /**
     * Python str.splitlines() 的常用子集：按 \r\n / \n / \r 切分（空串 → 空列表）
     *
     * @param s s
     * @return result
     */
    private static List<String> splitLines(String s) {
        if (s.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        int start = 0;
        int len = s.length();
        while (start < len) {
            int i = start;
            while (i < len && s.charAt(i) != '\n' && s.charAt(i) != '\r') {
                i++;
            }
            out.add(s.substring(start, i));
            if (i >= len) {
                break;
            }

            // \r\n 作为一个分隔符（Python splitlines 同款）
            start = (s.charAt(i) == '\r' && i + 1 < len && s.charAt(i + 1) == '\n') ? i + 2 : i + 1;
        }
        return out;
    }
}
