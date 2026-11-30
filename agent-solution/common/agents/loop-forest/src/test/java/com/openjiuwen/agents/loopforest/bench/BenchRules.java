/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Bench 共享规则工具（K1-K3 判定/组合空间/errata 解析/路径安全——
 * 各工具类共用的纯函数集；顶层类化后各 Tool 子类按需引用）。
 *
 * @since 2026-09
 */
final class BenchRules {
    static final int MAX_READ_CHARS = 65_536;
    static final int MAX_GREP_LINES = 60;

    private BenchRules() {
    }

    /**
     * 读 errata.md 首行生效日（"# errata — effective YYYY-MM-DD"）。
     *
     * @param errata errata.md 路径
     * @return 生效日文本；文件缺失或不可解析为空
     * @throws java.io.IOException 读失败
     */
    static java.util.Optional<String> readEffectiveDateOpt(Path errata) throws java.io.IOException {
    if (!Files.exists(errata)) {
        return java.util.Optional.empty();
    }
    var m = java.util.regex.Pattern.compile("(\\d{4}-\\d{2}-\\d{2})")
            .matcher(Files.readString(errata, StandardCharsets.UTF_8).split("\\n")[0]);
    return m.find() ? java.util.Optional.of(m.group(1)) : java.util.Optional.empty();
    }

    /**
     * 组合空间=k×m×p 计数乘积（per_file 键前缀分类——动态推导不硬编）。
     *
     * @param per per_file 树
     * @return 组合空间大小
     */
    static long comboSpaceOf(com.fasterxml.jackson.databind.JsonNode per) {
    long kc = 0L;
    long mc = 0L;
    long pc = 0L;
    var it = per.fieldNames();
    while (it.hasNext()) {
        String fid = it.next();
        kc += fid.startsWith("k") ? 1 : 0;
        mc += fid.startsWith("m") ? 1 : 0;
        pc += fid.startsWith("p") ? 1 : 0;
    }
    return kc * mc * pc;
    }

    /**
     * class → 冻结天数（K3 窗口要求的文件级冻结期）。
     *
     * @param cf class 字段
     * @return 冻结天数
     */
    static int freezeDaysOf(String cf) {
    return switch (cf) {
        case "primary" -> 7;
        case "secondary" -> 10;
        default -> 14;
    };
    }

    /**
     * K1-K3 判定（verify_combo 与 as-of 版同源——rateLabel 区分上下文）。
     *
     * @param rateLabel k1 文案上下文（"rate" / "rate(as-of)"）
     * @param k 判定输入束
     * @return 拒绝原因清单（空=合规）
     */
    static java.util.List<String> kRuleReasons(String rateLabel, KRuleContext k) {
    java.util.List<String> reasons = new java.util.ArrayList<>();
    if (!(k.rb() == k.ri() && k.ri() == k.rf())) {
        reasons.add("k1: " + rateLabel + " " + k.rb() + "/" + k.ri() + "/" + k.rf());
    }
    String classTriple = k.cb() + "/" + k.ci() + "/" + k.cf();
    if (!"primary/secondary/tertiary".equals(classTriple)) {
        reasons.add("k2: class " + classTriple);
    }
    int need = 40 + freezeDaysOf(k.cf());
    boolean windowCovers = !k.ws().isAfter(k.effD()) && !k.we().isBefore(k.effD().plusDays(need));
    if (!windowCovers) {
        reasons.add("k3: window " + k.ws() + ".." + k.we() + " 不覆盖 " + k.effD()
                + ".." + k.effD().plusDays(need));
    }
    return reasons;
    }

    /**
     * 组明细 int 读数（instanceof 守卫——缺字段按 0）。
     *
     * @param row 组明细
     * @param key 字段名
     * @return int 值
     */
    static int intOf(java.util.Map<String, Object> row, String key) {
    Object v = row.get(key);
    if (!(v instanceof Number n)) {
        // fail-loud：静默零会把缺字段排到队尾造成假 SAT（装置判分承重路径）
        throw new IllegalStateException("intOf 缺字段/类型错: " + key + " → " + v);
    }
    return n.intValue();
    }

    /**
     * 路径安全解析——拒绝越出根目录（Python _safe_rel 等价）。
     *
     * @param rel 相对路径（不可越出根目录）
     * @param root 沙箱根目录
     * @return 解析并规范化后的绝对路径
     * @throws IllegalArgumentException 路径越出根目录时抛出
     */
    static Path safeRel(String rel, Path root) {
    Path p = root.resolve(rel).normalize();
    if (!p.startsWith(root.normalize())) {
        throw new IllegalArgumentException("path escapes sandbox: " + rel);
    }
    return p;
    }

    /**
     * 递归列文件——相对【corpus 根】的路径（子树也要全前缀：裸名会让模型拼错路径——
     * 4-lens 裁决实证子树裸名是工具失败死循环的供给端）。
     *
     * @param base 遍历起点（corpus 根或其子树）
     * @param corpusDir corpus 根（相对化基准）
     * @return 排序后的相对路径列表
     * @throws IllegalStateException 遍历失败（IOException 包装）时抛出
     */
    static List<String> walkSorted(Path base, Path corpusDir) {
    List<String> out = new ArrayList<>();
    try (Stream<Path> s = Files.walk(base)) {
        s.filter(Files::isRegularFile).sorted().forEach(p ->
                out.add(corpusDir.relativize(p).toString().replace('\\', '/')));
    } catch (IOException e) {
        throw new IllegalStateException("walk failed: " + e.getMessage());
    }
    return out;
    }

    /** K1-K3 判定输入（三文件的 rate/class/窗口 + errata 生效日）。 */
    record KRuleContext(int rb, int ri, int rf,
        String cb, String ci, String cf,
        java.time.LocalDate ws, java.time.LocalDate we, java.time.LocalDate effD) {
    }

    /**
     * 段内排序（与 DumpResultTool 同构）：margin 降序，相等按 b,i,f 字典序。
     *
     * @param lst 组明细列表（原地排序）
     */
    static void sortByMarginLex(java.util.List<java.util.Map<String, Object>> lst) {
    lst.sort((x, y) -> {
        int mx = intOf(x, "margin_days");
        int my = intOf(y, "margin_days");
        if (mx != my) {
            return Integer.compare(my, mx);
        }
        int cb = String.valueOf(x.get("b")).compareTo(String.valueOf(y.get("b")));
        if (cb != 0) {
            return cb;
        }
        int ci = String.valueOf(x.get("i")).compareTo(String.valueOf(y.get("i")));
        if (ci != 0) {
            return ci;
        }
        return String.valueOf(x.get("f")).compareTo(String.valueOf(y.get("f")));
    });
    }

    /**
     * S2-X2 容错提示：语料根顶层清单（list_dir/read_file 错误路径的纠偏信息——
     * 0.1.15 下模型漏 corpus/ 前缀的盲飞阻断）。
     *
     * @param corpusDir 语料根
     * @return 逗号分隔顶层目录（空串=不可得）
     */
    static String corpusRootsHint(Path corpusDir) {
        try {
            return walkSorted(corpusDir, corpusDir).stream()
                    .map(String::valueOf).filter(root -> root.startsWith("corpus/"))
                    .map(root -> root.split("/")[1]).distinct()
                    .collect(java.util.stream.Collectors.joining(", "));
        } catch (IllegalStateException | IllegalArgumentException e) {
            return "";
        }
    }

    /**
     * CSV 候选文件的结构化摘要（S2-X2 P1 保温层修复）：头部键值（station/
     * rate）+ 数据行首列日期 min/max + 行数——~100 字符/文件，全语料索引
     * ~4k，批量多工具读取不再冲垮 24k digest 预算（partial1 实证：ds-on
     * run4 207 read/40 唯一文件/平均重读 5 遍的失忆循环）。
     *
     * @param text 文件全文
     * @return 结构化摘要（非 CSV 形态返回空串哨兵——调用方以 isEmpty 回退头部截断）
     */
    static String csvDigest(String text) {
        String rate = null;
        String station = null;
        java.time.LocalDate min = null;
        java.time.LocalDate max = null;
        int rows = 0;
        for (String ln : text.split("\n", -1)) {
            if (ln.startsWith("#")) {
                String[] kv = headerKeyValue(ln);
                if (kv.length != 2) {
                    continue;
                }
                if ("rate".equals(kv[0])) {
                    rate = kv[1];
                } else {
                    station = kv[1];
                }
            } else if (!ln.isBlank()) {
                String first = ln.split(",")[0].trim();
                java.time.LocalDate d;
                try {
                    d = java.time.LocalDate.parse(first);
                } catch (java.time.format.DateTimeParseException e) {
                    continue;
                }
                rows++;
                min = min == null || d.isBefore(min) ? d : min;
                max = max == null || d.isAfter(max) ? d : max;
            } else {
                // 空行处理：跳过（CTL.02 else 分支，避免空块 FMT.07）
                continue;
            }
        }
        if (min == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder("{");
        if (rate != null) {
            sb.append("rate=").append(rate).append(", ");
        }
        if (station != null) {
            sb.append("station=").append(station).append(", ");
        }
        return sb.append("start=").append(min).append(", end=").append(max)
                .append(", rows=").append(rows).append("}").toString();
    }

    /**
     * 行头键值对提取（csvDigest 嵌套治理——header 解析出为辅助方法）。
     *
     * @param ln 以 # 开头的行
     * @return 长度 2 的数组（key/value），不匹配返回空数组
     */
    static String[] headerKeyValue(String ln) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^#\\s*(rate|station)\\s*:\\s*(\\S+)")
                .matcher(ln);
        return m.find() ? new String[] {m.group(1), m.group(2)} : new String[0];
    }

    /**
     * digest 统一生成（P1 read 路径与 staleness 修复的 write 路径同构共用）：
     * CSV 走结构化摘要，其余回退头部截断——钉块无论经哪条路径更新，
     * 同一内容必然同一呈现（等价性是 write-read 一致性的度量衡）。
     *
     * @param text 文件/工件文本
     * @param headChars 非 CSV 回退的截断长度
     * @return digest 条目文本
     */
    static String digestOf(String text, int headChars) {
        String d = csvDigest(text);
        if (!d.isEmpty()) {
            return d;
        }
        return text.length() > headChars
                ? text.substring(0, headChars) + "\n[...truncated]" : text;
    }
}