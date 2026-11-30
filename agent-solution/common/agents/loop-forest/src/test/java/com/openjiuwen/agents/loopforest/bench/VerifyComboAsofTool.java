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
 * v2a9c 阶段二工具（复用 v2a8 的 verify_combo 架构 +
 * as-of 回滚——从 errata-history.md 解析勘误链，对生效日 > as_of 的
 * 勘误回滚属性值后再验 K1-K3）。
 */
final class VerifyComboAsofTool extends Tool {
    private final Path corpusRoot;

    private final Path artifactDir;

    private final java.util.Map<String, Boolean> asofValid =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.Map<String, java.util.Map<String, Object>> asofDetail =
            new java.util.concurrent.ConcurrentHashMap<>();

    VerifyComboAsofTool(Path artifactDir, Path corpusRoot) {
        super(ToolCard.builder().id("verify_combo_asof").name("verify_combo_asof")
                .description("Verify a combination against K1-K3 at a specific "
                        + "as-of date. Automatically rolls back errata whose "
                        + "effective date is after the as-of date. Returns "
                        + "valid/margin/days/window or rejection reasons.")
                .inputParams(java.util.Map.of("type", "object",
                        "properties", java.util.Map.of(
                                "b", java.util.Map.of("type", "string"),
                                "i", java.util.Map.of("type", "string"),
                                "f", java.util.Map.of("type", "string"),
                                "as_of", java.util.Map.of("type", "string",
                                        "description", "A1|A2|A3")),
                        "required", java.util.List.of("b", "i", "f", "as_of")))
                .build());
        this.artifactDir = artifactDir;
        this.corpusRoot = corpusRoot;
    }

    /**
     * as-of 段有效组明细（dump_result as_of 段数据源）。
     *
     * @return as-of 段有效组明细
     */
    java.util.Map<String, java.util.Map<String, Object>> asofDetail() {
        return asofDetail;
    }

    @Override
    public Object invoke(java.util.Map<String, Object> args,
            java.util.Map<String, Object> kwargs) {
        String b = String.valueOf(args.getOrDefault("b", ""));
        String i = String.valueOf(args.getOrDefault("i", ""));
        String f = String.valueOf(args.getOrDefault("f", ""));
        String asOf = String.valueOf(args.getOrDefault("as_of", ""));
        String cacheKey = b + "|" + i + "|" + f + "|" + asOf;
        if (asofValid.containsKey(cacheKey)) {
            return Map.of("cached", true, "valid", asofValid.get(cacheKey));
        }
        try {
            return doVerify(b, i, f, asOf, cacheKey);
        } catch (Exception | Error e) {
            // 显式全谱（非裸 catch-all——LLM/工具栈失败横跨 checked/unchecked/Error 路径）
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** as-of 输出构建输入束（缓存键/三文件/as-of 段/回滚属性/磁盘态节点）。 */
    private record AsofOutCtx(String cacheKey, String b, String i, String f,
            String asOf, java.util.List<String> reasons, int rb, int ri, int rf,
            String cb, String ci, String cf, java.time.LocalDate ws,
            java.time.LocalDate we, java.time.LocalDate effD, java.time.LocalDate minB,
            java.time.LocalDate minI, java.time.LocalDate minF,
            com.fasterxml.jackson.databind.JsonNode nb0,
            com.fasterxml.jackson.databind.JsonNode ni0,
            com.fasterxml.jackson.databind.JsonNode nf0, boolean verbose) {
    }

    /**
     * 构造 as-of 输出。
     *
     * <p>valid 附回滚明细并存储 det；verbose 附计算过程。
     *
     * @param c 输入束
     * @return 输出 Map
     */
    private java.util.Map<String, Object> buildAsofOutput(AsofOutCtx c) {
        String cacheKey = c.cacheKey();
        String b = c.b();
        String i = c.i();
        String f = c.f();
        String asOf = c.asOf();
        java.util.List<String> reasons = c.reasons();
        int rb = c.rb();
        int ri = c.ri();
        int rf = c.rf();
        String cb = c.cb();
        String ci = c.ci();
        String cf = c.cf();
        java.time.LocalDate ws = c.ws();
        java.time.LocalDate we = c.we();
        java.time.LocalDate effD = c.effD();
        java.time.LocalDate minB = c.minB();
        java.time.LocalDate minI = c.minI();
        java.time.LocalDate minF = c.minF();
        com.fasterxml.jackson.databind.JsonNode nb0 = c.nb0();
        com.fasterxml.jackson.databind.JsonNode ni0 = c.ni0();
        com.fasterxml.jackson.databind.JsonNode nf0 = c.nf0();
        boolean verbose = c.verbose();
        boolean valid = reasons.isEmpty();
        asofValid.put(cacheKey, valid);
        int freeze = BenchRules.freezeDaysOf(cf);
        int need = 40 + freeze;
    java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
    out.put("valid", valid);
    out.put("as_of", asOf);
    if (valid) {
        out.put("margin_days", (int) java.time.temporal.ChronoUnit.DAYS.between(effD, we));
        out.put("days", (int) java.time.temporal.ChronoUnit.DAYS.between(ws, we));
        out.put("window", java.util.List.of(ws.toString(), we.toString()));
        if (verbose) {
            out.putAll(asofVerboseDetail(c));
        }
        storeAsofDetail(c, cacheKey, ws, we, effD);
    } else {
        out.put("reasons", reasons);
        if (verbose) {
            out.put("detail_calc", asofDetailCalc(c));
        }
    }
    return out;
    }

    /**
     * as-of 段名 → 日期（A1/A2/A3 固定映射）。
     *
     * @param asOf as-of 段名
     * @return 日期；非法段名为 null
     */
    private static java.time.LocalDate parseAsOfDate(String asOf) {
        return switch (asOf) {
            case "A1" -> java.time.LocalDate.parse("2026-02-28");
            case "A2" -> java.time.LocalDate.parse("2026-03-25");
            case "A3" -> java.time.LocalDate.parse("2026-04-10");
            default -> null;
        };
    }

    /** as-of 回滚输入（per 树 + 三文件名）。 */
    private record AsOfInputs(com.fasterxml.jackson.databind.JsonNode per,
            String b, String i, String f) {
    }

    /** 回滚上下文（K 判定束 + 磁盘态节点 + 回滚 min 三）。 */
    private record AsofRollback(BenchRules.KRuleContext k, com.fasterxml.jackson.databind.JsonNode nb0,
            com.fasterxml.jackson.databind.JsonNode ni0,
            com.fasterxml.jackson.databind.JsonNode nf0,
            java.time.LocalDate minB, java.time.LocalDate minI,
            java.time.LocalDate minF, java.util.List<String> reasons) {
    }

    /**
     * 构造 as-of 回滚上下文（磁盘态 → as-of 态：勘误回滚 rate/min + K1-K3 判定）。
     *
     * @param in per 树 + 三文件名
     * @param errata 勘误链
     * @param effD 生效日
     * @param asOfD as-of 日（回滚基准）
     * @return 回滚上下文束
     */
    private static AsofRollback rollbackContext(AsOfInputs in,
            java.util.List<java.util.Map<String, String>> errata,
            java.time.LocalDate effD, java.time.LocalDate asOfD) {
        com.fasterxml.jackson.databind.JsonNode per = in.per();
        String b = in.b();
        String i = in.i();
        String f = in.f();
        var nb0 = per.path(b);
        var ni0 = per.path(i);
        var nf0 = per.path(f);
        int rb = rollbackRate(nb0.path("rate").asInt(), b, errata, asOfD);
        int ri = rollbackRate(ni0.path("rate").asInt(), i, errata, asOfD);
        int rf = rollbackRate(nf0.path("rate").asInt(), f, errata, asOfD);
        java.time.LocalDate minB = rollbackMin(
                java.time.LocalDate.parse(nb0.path("min").asText()),
                b, errata, asOfD);
        java.time.LocalDate minI = rollbackMin(
                java.time.LocalDate.parse(ni0.path("min").asText()),
                i, errata, asOfD);
        java.time.LocalDate minF = rollbackMin(
                java.time.LocalDate.parse(nf0.path("min").asText()),
                f, errata, asOfD);
        String cb = nb0.path("class").asText("");
        String ci = ni0.path("class").asText("");
        String cf = nf0.path("class").asText("");
        java.time.LocalDate ws = java.util.stream.Stream.of(minB, minI, minF)
                .max(java.time.LocalDate::compareTo).orElse(effD);
        java.time.LocalDate we = java.util.stream.Stream.of(
                nb0.path("max").asText(), ni0.path("max").asText(),
                nf0.path("max").asText())
                .map(java.time.LocalDate::parse)
                .min(java.time.LocalDate::compareTo).orElse(effD);
        java.util.List<String> reasons = BenchRules.kRuleReasons("rate(as-of)",
                new BenchRules.KRuleContext(rb, ri, rf, cb, ci, cf, ws, we, effD));
        return new AsofRollback(new BenchRules.KRuleContext(rb, ri, rf, cb, ci, cf, ws, we, effD),
                nb0, ni0, nf0, minB, minI, minF, reasons);
    }

    /**
     * as-of 校验主体（per 加载 → 回滚上下文 → 输出构建）。
     *
     * @param b baseline
     * @param i intervention
     * @param f followup
     * @param asOf as-of 段名
     * @param cacheKey 缓存键
     * @return 校验结果 Map
     * @throws Exception IO/JSON 异常
     */
    private java.util.Map<String, Object> doVerify(String b, String i, String f,
            String asOf, String cacheKey) throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        Path pf = artifactDir.resolve("per_file.json");
        if (!Files.exists(pf)) {
            return Map.of("error", "per_file.json 不存在——阶段一未完成？");
        }
        var per = mapper.readTree(Files.readString(pf, StandardCharsets.UTF_8));
        // 读 errata（生效日）
        String effBase = BenchRules.readEffectiveDateOpt(
                corpusRoot.resolve("errata.md")).orElse(null);
        if (effBase == null) {
            return Map.of("error", "errata.md 生效日不可读");
        }
        java.time.LocalDate effD = java.time.LocalDate.parse(effBase);
        // 读 errata-history 并解析勘误链
        java.util.List<java.util.Map<String, String>> errata =
                parseErrataHistory(corpusRoot.resolve("errata-history.md"));
        java.time.LocalDate asOfD = parseAsOfDate(asOf);
        if (asOfD == null) {
            return Map.of("error", "as_of 须为 A1|A2|A3，当前 '" + asOf + "'");
        }
        AsofRollback rbCtx = rollbackContext(
                new AsOfInputs(per, b, i, f), errata, effD, asOfD);
        BenchRules.KRuleContext k = rbCtx.k();
        int rb = k.rb();
        int ri = k.ri();
        int rf = k.rf();
        String cb = k.cb();
        String ci = k.ci();
        String cf = k.cf();
        java.time.LocalDate ws = k.ws();
        java.time.LocalDate we = k.we();
        java.time.LocalDate minB = rbCtx.minB();
        java.time.LocalDate minI = rbCtx.minI();
        java.time.LocalDate minF = rbCtx.minF();
        com.fasterxml.jackson.databind.JsonNode nb0 = rbCtx.nb0();
        com.fasterxml.jackson.databind.JsonNode ni0 = rbCtx.ni0();
        com.fasterxml.jackson.databind.JsonNode nf0 = rbCtx.nf0();
        java.util.List<String> reasons = rbCtx.reasons();
        boolean valid = reasons.isEmpty();
        asofValid.put(cacheKey, valid);
        boolean verbose = "1".equals(
                System.getenv().getOrDefault("GLH_VERBOSE_VERIFY", "0"));
        return buildAsofOutput(new AsofOutCtx(cacheKey, b, i, f, asOf,
                reasons, rb, ri, rf, cb, ci, cf, ws, we, effD,
                minB, minI, minF, nb0, ni0, nf0, verbose));
    }

    @Override
    public java.util.Iterator<Object> stream(java.util.Map<String, Object> args,
            java.util.Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }

    /**
     * as-of verbose 计算明细（K4 探针 v2a9c 同构）。
     *
     * @param c 输入束（回滚属性/节点源）
     * @return 明细 Map
     */
    private static java.util.Map<String, Object> asofVerboseDetail(AsofOutCtx c) {
        com.fasterxml.jackson.databind.JsonNode nb0 = c.nb0();
        com.fasterxml.jackson.databind.JsonNode ni0 = c.ni0();
        com.fasterxml.jackson.databind.JsonNode nf0 = c.nf0();
        String cb = c.cb();
        String ci = c.ci();
        String cf = c.cf();
        int rb = c.rb();
        int ri = c.ri();
        int rf = c.rf();
        java.time.LocalDate ws = c.ws();
        java.time.LocalDate we = c.we();
        java.time.LocalDate effD = c.effD();
        java.time.LocalDate minB = c.minB();
        java.time.LocalDate minI = c.minI();
        java.time.LocalDate minF = c.minF();
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("rollback_rates", java.util.List.of(rb, ri, rf));
        m.put("disk_rates", java.util.List.of(
                nb0.path("rate").asInt(), ni0.path("rate").asInt(),
                nf0.path("rate").asInt()));
        m.put("classes", java.util.List.of(cb, ci, cf));
        m.put("rollback_mins", java.util.List.of(
                minB.toString(), minI.toString(), minF.toString()));
        m.put("per_file_maxes", java.util.List.of(
                nb0.path("max").asText(), ni0.path("max").asText(),
                nf0.path("max").asText()));
        m.put("k3_calc", "w_start=max(rollback_min)=" + ws
                + " w_end=min(max)=" + we
                + " need=[" + effD + "," + effD.plusDays(40 + BenchRules.freezeDaysOf(cf)) + "]"
                + " freeze=" + BenchRules.freezeDaysOf(cf) + "d rollback_mins="
                + minB + "," + minI + "," + minF);
        return m;
    }

    /**
     * as-of 有效组明细入存储（dump_result as_of 段数据源）。
     *
     * @param c 输入束（b/i/f 源）
     * @param cacheKey 缓存键
     * @param ws 窗口起点
     * @param we 窗口终点
     * @param effD 生效日
     */
    private void storeAsofDetail(AsofOutCtx c, String cacheKey,
            java.time.LocalDate ws, java.time.LocalDate we, java.time.LocalDate effD) {
        java.util.Map<String, Object> det = new java.util.LinkedHashMap<>();
        det.put("b", c.b());
        det.put("i", c.i());
        det.put("f", c.f());
        det.put("margin_days", (int) java.time.temporal.ChronoUnit.DAYS.between(effD, we));
        det.put("days", (int) java.time.temporal.ChronoUnit.DAYS.between(ws, we));
        det.put("window", java.util.List.of(ws.toString(), we.toString()));
        asofDetail.put(cacheKey, det);
    }

    /**
     * as-of 拒绝明细文案（disk/rollback 对照 + 窗口需求）。
     *
     * @param c 输入束（回滚属性/节点源）
     * @return 明细文案
     */
    private static String asofDetailCalc(AsofOutCtx c) {
        com.fasterxml.jackson.databind.JsonNode nb0 = c.nb0();
        com.fasterxml.jackson.databind.JsonNode ni0 = c.ni0();
        com.fasterxml.jackson.databind.JsonNode nf0 = c.nf0();
        String cb = c.cb();
        String ci = c.ci();
        String cf = c.cf();
        int rb = c.rb();
        int ri = c.ri();
        int rf = c.rf();
        java.time.LocalDate ws = c.ws();
        java.time.LocalDate we = c.we();
        java.time.LocalDate effD = c.effD();
        java.time.LocalDate minB = c.minB();
        java.time.LocalDate minI = c.minI();
        java.time.LocalDate minF = c.minF();
        int need = 40 + BenchRules.freezeDaysOf(cf);
        return "disk_rates=" + nb0.path("rate").asInt()
                + "/" + ni0.path("rate").asInt() + "/" + nf0.path("rate").asInt()
                + " rollback_rates=" + rb + "/" + ri + "/" + rf
                + " classes=" + cb + "/" + ci + "/" + cf
                + " rollback_mins=" + minB + "," + minI + "," + minF
                + " w=" + ws + ".." + we
                + " need=[" + effD + "," + effD.plusDays(need) + "]";
    }

    /**
     * 解析 errata-history.md：[{date, file, field, oldVal, newVal}, ...]。
     *
     * @param hist errata-history.md 路径
     * @return 勘误条目清单（文件缺失为空）
     * @throws java.io.IOException 读失败
     */
    private static java.util.List<java.util.Map<String, String>> parseErrataHistory(
            Path hist) throws java.io.IOException {
        java.util.List<java.util.Map<String, String>> out = new java.util.ArrayList<>();
        if (!Files.exists(hist)) {
            return out;
        }
        var pat = java.util.regex.Pattern.compile(
                "\\[E(\\d+)\\] date=(\\S+) entries=(\\w+):([\\w-]+)[^\\n]*");
        var valPat = java.util.regex.Pattern.compile("(\\d+)\\->(\\d+)");
        for (String ln : Files.readAllLines(hist, StandardCharsets.UTF_8)) {
            var m = pat.matcher(ln);
            if (m.find()) {
                java.util.Map<String, String> e = new java.util.LinkedHashMap<>();
                e.put("date", m.group(2));
                e.put("file", m.group(3));
                e.put("field", m.group(4));
                var vm = valPat.matcher(ln);
                if (vm.find()) {
                    e.put("oldVal", vm.group(1));
                    e.put("newVal", vm.group(2));
                }
                applyBackfillOverride(e, ln);
                out.add(e);
            }
        }
        return out;
    }

    /**
     * backfill 特殊处理（E2: m11 backfill rows-before-X +40d——field 改写为 backfill）。
     *
     * @param e 勘误条目（原地改写）
     * @param ln 原始行
     */
    private static void applyBackfillOverride(java.util.Map<String, String> e, String ln) {
    if (!ln.contains("backfill") || !ln.contains("rows-before-")) {
        return;
    }
    e.put("field", "backfill");
    String pat = "rows-before-" + "(\\S+)" + " \\+" + "(\\d+)" + "d";
    var bm = java.util.regex.Pattern.compile(pat).matcher(ln);
    if (bm.find()) {
        e.put("oldVal", bm.group(1));
        e.put("newVal", bm.group(2));
    }
    }

    /**
     * 对 as-of 回滚 rate：生效日 > asOf 的勘误回滚 oldVal。
     *
     * @param diskRate 磁盘态 rate
     * @param fid 文件 ID
     * @param errata 勘误链
     * @param asOf as-of 日
     * @return 回滚后 rate
     */
    private static int rollbackRate(int diskRate, String fid,
            java.util.List<java.util.Map<String, String>> errata,
            java.time.LocalDate asOf) {
        int rate = diskRate;
        for (var e : errata) {
            if (fid.equals(e.get("file")) && "rate-cert".equals(e.get("field"))) {
                java.time.LocalDate eff = java.time.LocalDate.parse(e.get("date"));
                if (eff.isAfter(asOf) && e.get("oldVal") != null) {
                    rate = Integer.parseInt(e.get("oldVal"));
                }
            }
        }
        return rate;
    }

    /**
     * 对 as-of 回滚 min 日期：backfill 生效日 > asOf 时 min 后移 backfill 天数。
     *
     * @param diskMin 磁盘态 min
     * @param fid 文件 ID
     * @param errata 勘误链
     * @param asOf as-of 日
     * @return 回滚后 min
     */
    private static java.time.LocalDate rollbackMin(java.time.LocalDate diskMin, String fid,
            java.util.List<java.util.Map<String, String>> errata,
            java.time.LocalDate asOf) {
        java.time.LocalDate min = diskMin;
        for (var e : errata) {
            if (fid.equals(e.get("file")) && "backfill".equals(e.get("field"))) {
                java.time.LocalDate eff = java.time.LocalDate.parse(e.get("date"));
                if (eff.isAfter(asOf) && e.get("newVal") != null) {
                    min = min.plusDays(Long.parseLong(e.get("newVal")));
                }
            }
        }
        return min;
    }
    }
/**
 * v2a9c 终稿生成：从 VerifyComboAsofTool 的 asofDetail 按三段 as_of 格式
 * 生成 out/v2a9.json——代码生成格式必然对。
 */
final class DumpResultAsofTool extends Tool {
    private final VerifyComboAsofTool verifier;
    private final Path outDir;

    DumpResultAsofTool(VerifyComboAsofTool verifier, Path outDir) {
        super(ToolCard.builder().id("dump_result").name("dump_result")
                .description("Generate out/v2a9.json with 3 as-of sections from all "
                        + "verify_combo_asof results. Call after covering all combos "
                        + "for all 3 as-of dates.")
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
    public Object invoke(java.util.Map<String, Object> args,
            java.util.Map<String, Object> kwargs) {
        try {
            // 按 as_of 分组
            java.util.Map<String, java.util.List<java.util.Map<String, Object>>> byAsof =
                    new java.util.LinkedHashMap<>();
            for (String key : verifier.asofDetail().keySet()) {
                String[] parts = key.split("\\|");
                String asOf = parts[3];
                byAsof.computeIfAbsent(asOf, k -> new java.util.ArrayList<>())
                        .add(verifier.asofDetail().get(key));
            }
            // 检查覆盖：每 as_of 须覆盖 comboSpace（36^3=46k 不对——k×m×p）
            // 简化：至少每段有结果就写，不强卡全量（时态任务 comboSpace 同 v2a8）
            if (byAsof.size() < 3) {
                java.util.Set<String> have = byAsof.keySet();
                return Map.of("error", "尚缺 as-of 段: 需要 A1|A2|A3，当前有 " + have);
            }
            // 排序 + 构建结果
            java.util.Map<String, Object> asofMap = new java.util.LinkedHashMap<>();
            for (String a : new String[] {"A1", "A2", "A3"}) {
                java.util.List<java.util.Map<String, Object>> lst = byAsof.get(a);
                if (lst == null) {
                    lst = new java.util.ArrayList<>();
                }
                BenchRules.sortByMarginLex(lst);
                java.util.Map<String, Object> sec = new java.util.LinkedHashMap<>();
                sec.put("valid_count", lst.size());
                sec.put("valid", lst);
                asofMap.put(a, sec);
            }
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("as_of", asofMap);
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            Files.writeString(outDir.resolve("v2a9.json"),
                    mapper.writeValueAsString(result), StandardCharsets.UTF_8);
            return Map.of("written", "out/v2a9.json",
                    "A1", byAsof.get("A1").size(),
                    "A2", byAsof.get("A2").size(),
                    "A3", byAsof.get("A3").size());
        } catch (Exception | Error e) {
            // 显式全谱（非裸 catch-all——LLM/工具栈失败横跨 checked/unchecked/Error 路径）
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(java.util.Map<String, Object> args,
            java.util.Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }
}