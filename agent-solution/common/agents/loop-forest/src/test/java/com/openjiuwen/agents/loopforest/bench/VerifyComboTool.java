/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * C 架构阶段二工具（v2a8c，system-dynamics-v2a8 §4）：组合合规验证——
 * 工具做计算（K1-K3 规则同 tools/gen_v2a8.py 同源：BASE_WINDOW=40、
 * freeze 按 followup class 7/10/14、errata 生效日从 errata.md 读），
 * 模型只做调度。属性来自阶段一落盘的 per_file.json（K 复用——勿重扫）。
 */
final class VerifyComboTool extends Tool {
    private final Path corpusRoot;

    private final Path artifactDir;

    private final java.util.Set<String> verifiedKeys =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private final java.util.Map<String, java.util.Map<String, Object>> validResults =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.concurrent.atomic.AtomicInteger validCount =
            new java.util.concurrent.atomic.AtomicInteger();

    private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> rejectionCounts =
            new java.util.concurrent.ConcurrentHashMap<>(java.util.Map.of(
                    "k1", new java.util.concurrent.atomic.AtomicInteger(),
                    "k2", new java.util.concurrent.atomic.AtomicInteger(),
                    "k3", new java.util.concurrent.atomic.AtomicInteger(),
                    "multi", new java.util.concurrent.atomic.AtomicInteger()));

    private volatile long comboSpace;

    VerifyComboTool(Path artifactDir, Path corpusRoot) {
        super(ToolCard.builder().id("verify_combo").name("verify_combo")
                .description("Verify one (baseline, intervention, followup) "
                        + "combination against K1-K3 using the stage-1 property "
                        + "table out/per_file.json. Returns compliance, margin, "
                        + "days and window. Do NOT hand-compute combos — call "
                        + "this tool.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of(
                                "b", Map.of("type", "string", "description", "baseline file id, e.g. k02"),
                                "i", Map.of("type", "string", "description", "intervention file id, e.g. m11"),
                                "f", Map.of("type", "string", "description", "followup file id, e.g. p01")),
                        "required", List.of("b", "i", "f")))
                .build());
        this.artifactDir = artifactDir;
        this.corpusRoot = corpusRoot;
    }

    /**
     * 已验证组合键集（reject_summary/dump_result 终稿数据源——只读视图）。
     *
     * @return 已验证组合键集
     */
    java.util.Set<String> verifiedKeys() {
        return verifiedKeys;
    }

    /**
     * 已验证组合数。
     *
     * @return 已验证组合数
     */
    int verifiedCount() {
        return verifiedKeys.size();
    }

    /**
     * 合规组明细（dump_result 终稿数据源——只读视图）。
     *
     * @return 合规组明细
     */
    java.util.Map<String, java.util.Map<String, Object>> validResults() {
        return java.util.Collections.unmodifiableMap(validResults);
    }

    /**
     * 拒绝分类计数（reject_summary 数据源）。
     *
     * @return 拒绝分类计数
     */
    java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> rejectionCounts() {
        return rejectionCounts;
    }

    /**
     * 合规组计数。
     *
     * @return 合规组计数
     */
    java.util.concurrent.atomic.AtomicInteger validCount() {
        return validCount;
    }

    /**
     * 组合空间（k×m×p 动态推导）。
     *
     * @return 组合空间
     */
    long comboSpace() {
        return comboSpace;
    }

    /**
     * 记录组合空间（per_file 首次加载时设置）。
     *
     * @param v 组合空间
     */
    void comboSpace(long v) {
        this.comboSpace = v;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String b = String.valueOf(args.getOrDefault("b", ""));
        String i = String.valueOf(args.getOrDefault("i", ""));
        String f = String.valueOf(args.getOrDefault("f", ""));
        try {
            return doVerifyCombo(b, i, f);
        } catch (Exception | Error e) {
            // 显式全谱（非裸 catch-all——LLM/工具栈失败横跨 checked/unchecked/Error 路径）
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** verify 输出构建输入束（K 判定产物 + 三节点 + 冻结/verbose）。 */
    private record VerifyOutCtx(java.util.List<String> reasons, BenchRules.KRuleContext k,
            com.fasterxml.jackson.databind.JsonNode nb,
            com.fasterxml.jackson.databind.JsonNode ni,
            com.fasterxml.jackson.databind.JsonNode nf,
            int freeze, boolean verbose) {
    }

    /**
     * 构造 verify 输出。
     *
     * <p>valid 附窗口数值；verbose 附计算过程（K4 探针）。
     *
     * @param c 输入束
     * @return 输出 Map
     */
    private java.util.Map<String, Object> buildVerifyOutput(VerifyOutCtx c) {
        BenchRules.KRuleContext k = c.k();
        java.util.List<String> reasons = c.reasons();
        com.fasterxml.jackson.databind.JsonNode nb = c.nb();
        com.fasterxml.jackson.databind.JsonNode ni = c.ni();
        com.fasterxml.jackson.databind.JsonNode nf = c.nf();
        int rb = k.rb();
        int ri = k.ri();
        int rf = k.rf();
        String cb = k.cb();
        String ci = k.ci();
        String cf = k.cf();
        java.time.LocalDate ws = k.ws();
        java.time.LocalDate we = k.we();
        java.time.LocalDate effD = k.effD();
        int freeze = c.freeze();
        boolean verbose = c.verbose();
        boolean valid = c.reasons().isEmpty();
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("valid", valid);
        if (valid) {
            out.put("margin_days", java.time.temporal.ChronoUnit.DAYS.between(effD, we));
            out.put("days", java.time.temporal.ChronoUnit.DAYS.between(ws, we));
            out.put("window", java.util.List.of(ws.toString(), we.toString()));
            if (verbose) {
                out.putAll(verifyVerboseDetail(c));
            }
        } else {
            out.put("reasons", reasons);
            if (verbose) {
                out.put("detail_calc", "rates=" + rb + "/" + ri + "/" + rf
                        + " classes=" + cb + "/" + ci + "/" + cf
                        + " w=" + ws + ".." + we
                        + " need=[" + effD + "," + effD.plusDays(40 + freeze) + "]");
            }
        }
            return out;
    }

    /** 有效组明细入存储输入束（组合键 + 三文件名 + K 上下文）。 */
    private record DetailCtx(String comboKey, String b, String i, String f,
            BenchRules.KRuleContext k) {
    }

    /**
     * 有效组明细入存储（dump_result 终稿数据源）。
     *
     * @param d 输入束
     */
    private void putValidDetail(DetailCtx d) {
        String comboKey = d.comboKey();
        String b = d.b();
        String i = d.i();
        String f = d.f();
        java.time.LocalDate ws = d.k().ws();
        java.time.LocalDate we = d.k().we();
        java.time.LocalDate effD = d.k().effD();
        validCount.incrementAndGet();
        java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("b", b);
        detail.put("i", i);
        detail.put("f", f);
        detail.put("margin_days", (int)
                java.time.temporal.ChronoUnit.DAYS.between(effD, we));
        detail.put("days", (int)
                java.time.temporal.ChronoUnit.DAYS.between(ws, we));
        detail.put("window", java.util.List.of(ws.toString(), we.toString()));
        validResults.put(comboKey, detail);
    }

    /**
     * 拒绝计数（单因 k1/k2/k3 vs 多因 multi）。
     *
     * @param reasons 拒绝原因
     */
    private void countRejection(java.util.List<String> reasons) {
        if (reasons.isEmpty()) {
            return;
        }
        // 拒绝计数：单因 vs 多因
        if (reasons.size() > 1) {
            rejectionCounts.get("multi").incrementAndGet();
        } else {
            String first = reasons.get(0);
            if (first.startsWith("k1")) {
                rejectionCounts.get("k1").incrementAndGet();
            } else if (first.startsWith("k2")) {
                rejectionCounts.get("k2").incrementAndGet();
            } else {
                rejectionCounts.get("k3").incrementAndGet();
            }
        }
    }

    /**
     * verify verbose 计算明细（K4 探针：推 phase2 ctx 到 180k+）。
     *
     * @param c 输入束（k/三节点/freeze 源）
     * @return 明细 Map
     */
    private static java.util.Map<String, Object> verifyVerboseDetail(VerifyOutCtx c) {
        BenchRules.KRuleContext k = c.k();
        int rb = k.rb();
        int ri = k.ri();
        int rf = k.rf();
        String cb = k.cb();
        String ci = k.ci();
        String cf = k.cf();
        com.fasterxml.jackson.databind.JsonNode nb = c.nb();
        com.fasterxml.jackson.databind.JsonNode ni = c.ni();
        com.fasterxml.jackson.databind.JsonNode nf = c.nf();
        java.time.LocalDate ws = k.ws();
        java.time.LocalDate we = k.we();
        java.time.LocalDate effD = k.effD();
        int freeze = c.freeze();
java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("rates", java.util.List.of(rb, ri, rf));
        m.put("classes", java.util.List.of(cb, ci, cf));
        m.put("per_file_mins", java.util.List.of(
                nb.path("min").asText(), ni.path("min").asText(),
                nf.path("min").asText()));
        m.put("per_file_maxes", java.util.List.of(
                nb.path("max").asText(), ni.path("max").asText(),
                nf.path("max").asText()));
        m.put("k3_calc", "w_start=max(min)=" + ws
                + " w_end=min(max)=" + we
                + " need=[" + effD + "," + effD.plusDays(40 + freeze) + "]"
                + " freeze=" + freeze + "d file_mins="
                + nb.path("min").asText() + "," + ni.path("min").asText()
                + "," + nf.path("min").asText()
                + " file_maxes=" + nb.path("max").asText()
                + "," + ni.path("max").asText()
                + "," + nf.path("max").asText());
        return m;
    }

    /**
     * verify 校验主体（per 加载 → K1-K3 判定 → 计数与输出）。
     *
     * @param b baseline
     * @param i intervention
     * @param f followup
     * @return 校验结果 Map
     * @throws Exception IO/JSON 异常
     */
    private java.util.Map<String, Object> doVerifyCombo(String b, String i, String f)
            throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        Path pf = artifactDir.resolve("per_file.json");
        if (!Files.exists(pf)) {
            return Map.of("error", "per_file.json 不存在——阶段一未完成？");
        }
        var per = mapper.readTree(Files.readString(pf, StandardCharsets.UTF_8));
        if (comboSpace == 0) {
            comboSpace = BenchRules.comboSpaceOf(per);
        }
        var nb = per.path(b);
        var ni = per.path(i);
        var nf = per.path(f);
        if (nb.isMissingNode() || ni.isMissingNode() || nf.isMissingNode()) {
            return Map.of("error", "per_file 缺文件: " + b + "/" + i + "/" + f
                    + "（per_file 键: " + per.size() + "）");
        }
        // errata 生效日（同生成器："# errata — effective YYYY-MM-DD"）
        String eff = BenchRules.readEffectiveDateOpt(corpusRoot.resolve("errata.md")).orElse(null);
        if (eff == null) {
            return Map.of("error", "errata.md 生效日不可读");
        }
        java.time.LocalDate effD = java.time.LocalDate.parse(eff);
        int rb = nb.path("rate").asInt(-1);
        int ri = ni.path("rate").asInt(-1);
        int rf = nf.path("rate").asInt(-1);
        String cb = nb.path("class").asText("");
        String ci = ni.path("class").asText("");
        String cf = nf.path("class").asText("");
        java.time.LocalDate ws = java.util.stream.Stream.of(
                nb.path("min").asText(), ni.path("min").asText(), nf.path("min").asText())
                .map(java.time.LocalDate::parse).max(java.time.LocalDate::compareTo).orElse(effD);
        java.time.LocalDate we = java.util.stream.Stream.of(
                nb.path("max").asText(), ni.path("max").asText(), nf.path("max").asText())
                .map(java.time.LocalDate::parse).min(java.time.LocalDate::compareTo).orElse(effD);
        java.util.List<String> reasons = BenchRules.kRuleReasons("rate",
                new BenchRules.KRuleContext(rb, ri, rf, cb, ci, cf, ws, we, effD));
        boolean valid = reasons.isEmpty();
        boolean verbose = verifyVerboseEnabled();
        verifiedKeys.add(comboKeyOf(b, i, f));
        if (valid) {
            putValidDetail(new DetailCtx(comboKeyOf(b, i, f), b, i, f,
                    new BenchRules.KRuleContext(rb, ri, rf, cb, ci, cf, ws, we, effD)));
        }
        countRejection(reasons);
        return buildVerifyOutput(new VerifyOutCtx(reasons,
                new BenchRules.KRuleContext(rb, ri, rf, cb, ci, cf, ws, we, effD),
                nb, ni, nf, BenchRules.freezeDaysOf(cf), verbose));
    }

    /**
     * 组合键（b|i|f）。
     *
     * @param b baseline
     * @param i intervention
     * @param f followup
     * @return 组合键
     */
    private static String comboKeyOf(String b, String i, String f) {
        return b + "|" + i + "|" + f;
    }

    /**
     * verbose 探针开关（GLH_VERBOSE_VERIFY=1）。
     *
     * @return 是否详细模式
     */
    private static boolean verifyVerboseEnabled() {
        return "1".equals(
                System.getenv().getOrDefault("GLH_VERBOSE_VERIFY", "0"));
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
    }
/**
 * rejections 聚合工具（v2a8c 下一步）：读 verify_combo 的累计拒绝计数——
 * 模型不心算 1684 个拒绝组的分类统计，调一次此工具即得 rejections 字段。
 * 前提：verify_combo 已覆盖全部组合（comboSpace 动态推导）（工具返回 remaining 提醒未覆盖量）。
 */
final class RejectSummaryTool extends Tool {
    private final VerifyComboTool verifier;

    RejectSummaryTool(VerifyComboTool verifier) {
        super(ToolCard.builder().id("reject_summary").name("reject_summary")
                .description("Get the aggregated rejection counts (k1/k2/k3/multi) "
                        + "from all verify_combo calls so far, plus verified_count "
                        + "and remaining. Call AFTER verifying all "
                        + "combos to fill the rejections field.")
                .inputParams(java.util.Map.of("type", "object",
                        "properties", java.util.Map.of(
                                "placeholder", java.util.Map.of("type", "string",
                                        "description", "No arguments needed; pass empty object")),
                        "required", java.util.List.of()))
                .build());
        this.verifier = verifier;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        int k1 = verifier.rejectionCounts().get("k1").get();
        int k2 = verifier.rejectionCounts().get("k2").get();
        int k3 = verifier.rejectionCounts().get("k3").get();
        int multi = verifier.rejectionCounts().get("multi").get();
        int rejected = k1 + k2 + k3 + multi;
        // verified = valid 次数 = total calls - rejected。工具不追踪 total calls
        // 独立计数器更准——这里用 rejected + valid count 近似；加独立 valid 计数：
        int validCalls = verifier.validCount().get();
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("rejections", Map.of("k1", k1, "k2", k2, "k3", k3, "multi", multi));
        out.put("valid_count", validCalls);
        out.put("verified_total", validCalls + rejected);
        out.put("remaining", Math.max(0, verifier.comboSpace() - validCalls - rejected));
        if (validCalls + rejected < verifier.comboSpace()) {
            out.put("warning", "尚未覆盖全部 " + verifier.comboSpace()
                    + " 组——继续 verify_combo 直到 remaining=0");
        }
        return out;
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
    }
/**
 * G5' 终稿生成工具（schema-enforcement-survey §3 终选）：从 verify_combo
 * 的内部状态直接生成 out/v2a8.json——代码写格式必然对，零 prompt/API 依赖。
 */
final class DumpResultTool extends Tool {
    private final VerifyComboTool verifier;
    private final Path outDir;

    DumpResultTool(VerifyComboTool verifier, Path outDir) {
        super(ToolCard.builder().id("dump_result").name("dump_result")
                .description("Generate out/v2a8.json from all verify_combo results. "
                        + "Call ONLY after reject_summary shows remaining=0. "
                        + "Format is code-guaranteed.")
                .inputParams(java.util.Map.of("type", "object",
                        "properties", java.util.Map.of(
                                "confirm", java.util.Map.of("type", "string",
                                        "description", "Type 'done' to confirm")),
                        "required", java.util.List.of("confirm")))
                .build());
        this.verifier = verifier;
        this.outDir = outDir;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        try {
            int verified = verifier.verifiedKeys().size();
            if (verified < verifier.comboSpace()) {
                return Map.of("error", "remaining="
                        + (verifier.comboSpace() - verified)
                        + "——继续 verify_combo 覆盖全部 " + verifier.comboSpace() + " 组");
            }
            java.util.List<java.util.Map<String, Object>> sorted =
                    new java.util.ArrayList<>(verifier.validResults().values());
            sorted.sort((a, b2) -> {
                int ma = BenchRules.intOf(a, "margin_days");
                int mb = BenchRules.intOf(b2, "margin_days");
                if (ma != mb) {
                    return Integer.compare(mb, ma);
                }
                // A8.3 tie-breaking：(b, i, f) 完整三元组字典序——只比 b
                // 时同 b 同 margin 的 i/f 顺序不确定（h-smoke 16 处违规根因）
                int cb = String.valueOf(a.get("b")).compareTo(String.valueOf(b2.get("b")));
                if (cb != 0) {
                    return cb;
                }
                int ci = String.valueOf(a.get("i")).compareTo(String.valueOf(b2.get("i")));
                if (ci != 0) {
                    return ci;
                }
                return String.valueOf(a.get("f")).compareTo(String.valueOf(b2.get("f")));
            });
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("valid", sorted);
            result.put("valid_count", sorted.size());
            result.put("top_margin", sorted.isEmpty() ? 0
                    : BenchRules.intOf(sorted.get(0), "margin_days"));
            java.util.Map<String, Integer> rej = new java.util.LinkedHashMap<>();
            for (String k : new String[] {"k1", "k2", "k3", "multi"}) {
                rej.put(k, verifier.rejectionCounts().get(k).get());
            }
            result.put("rejections", rej);
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            String json = mapper.writeValueAsString(result);
            Files.writeString(outDir.resolve("v2a8.json"), json,
                    StandardCharsets.UTF_8);
            return Map.of("written", "out/v2a8.json",
                    "valid_count", sorted.size(), "total_verified", verified);
        } catch (Exception | Error e) {
            // 显式全谱（非裸 catch-all——LLM/工具栈失败横跨 checked/unchecked/Error 路径）
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
}