/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * verify_window 工具（S2-X2 变体 B——qf 翻身路径）：工具侧代算联合日历窗。
 *
 * <p>对症深挖结论（proposal-s2x-date-arithmetic-deepdive-2026-09-08）：qf 文件
 * 组合全对、死在约束语义解析（errata freeze 9 与 registry freeze 7 的可加性
 * 误读为二选一）与日期心算。本工具把 K3 需求分解（base 20 + errata freeze +
 * registry freeze，additive）与 joint window [max starts, min ends] 全部代算，
 * 返回透明明细——模型只须选文件与读结果。
 *
 * <p>挂载：GLH_VERIFY_WINDOW=on 时装配（变体对照：挂 vs 不挂）。
 */
final class VerifyWindowTool extends Tool {
    private static final Pattern EFFECTIVE_DATE_PAT =
            Pattern.compile("effective date (\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern FREEZE_DAYS_PAT =
            Pattern.compile("freeze of (\\d+) days");

    private final Path corpusDir;

    VerifyWindowTool(Path corpusDir) {
        super(ToolCard.builder().id("verify_window").name("verify_window")
                .description("Verify the joint calendar window (K3) of three candidate "
                        + "files WITHOUT any manual date arithmetic: pass baseline / "
                        + "intervention / followup paths; the tool computes per-file "
                        + "start/end dates and data rows, the joint window "
                        + "[max starts, min ends], the additive freeze requirement "
                        + "(base + errata freeze + registry freeze), and whether the "
                        + "window covers the requirement.")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "baseline", Map.of("type", "string",
                                        "description", "Candidate file for baseline role"),
                                "intervention", Map.of("type", "string",
                                        "description", "Candidate file for intervention role"),
                                "followup", Map.of("type", "string",
                                        "description", "Candidate file for followup role")),
                        "required", List.of("baseline", "intervention", "followup")))
                .build());
        this.corpusDir = corpusDir;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        try {
            String b = String.valueOf(args.getOrDefault("baseline", ""));
            String i = String.valueOf(args.getOrDefault("intervention", ""));
            String f = String.valueOf(args.getOrDefault("followup", ""));
            LocalDate ws = null;
            LocalDate we = null;
            List<Map<String, Object>> files = new ArrayList<>();
            for (String rel : List.of(b, i, f)) {
                Map<String, Object> one = scanFile(rel);
                if (one.get("error") != null) {
                    return one;
                }
                files.add(one);
                LocalDate s = LocalDate.parse(String.valueOf(one.get("start")));
                LocalDate e = LocalDate.parse(String.valueOf(one.get("end")));
                ws = ws == null || s.isAfter(ws) ? s : ws;
                we = we == null || e.isBefore(we) ? e : we;
            }
            Map<String, Object> req = readRequirement();
            if (req.get("error") != null) {
                return req;
            }
            Object effObj = req.get("effective");
            Object needObj = req.get("need_days");
            if (!(effObj instanceof LocalDate) || !(needObj instanceof Integer)) {
                return Map.of("error", "requirement 类型异常");
            }
            LocalDate eff = (LocalDate) effObj;
            int need = (Integer) needObj;
            LocalDate coverEnd = eff.plusDays(need);
            boolean valid = !ws.isAfter(eff) && !we.isBefore(coverEnd);
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("valid", valid);
            out.put("joint_window", Map.of("start", ws.toString(),
                    "end", we.toString(), "days",
                    (int) (we.toEpochDay() - ws.toEpochDay())));
            out.put("margin_days", (int) (we.toEpochDay() - eff.toEpochDay()));
            out.put("files", files);
            out.put("k3_calc", req.get("detail") + " required interval [" + eff + ", "
                    + coverEnd + "]; joint [" + ws + ", " + we + "]"
                    + (valid ? " covers" : " does NOT cover") + " it");
            return out;
        } catch (java.io.IOException | RuntimeException e) {
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args,
            Map<String, Object> kwargs) {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }

    /**
     * 单文件扫描：数据行（非 # 头）首列日期的 min/max 与行数。
     *
     * @param rel 文件相对路径
     * @return 文件元数据（start/end/rows）
     * @throws java.io.IOException if the file cannot be read
     */
    private Map<String, Object> scanFile(String rel) throws java.io.IOException {
        Path p = BenchRules.safeRel(rel, corpusDir);
        if (!Files.exists(p)) {
            return Map.of("error", "file not found: " + rel);
        }
        LocalDate min = null;
        LocalDate max = null;
        int rows = 0;
        for (String ln : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            if (ln.startsWith("#") || ln.isBlank()) {
                continue;
            }
            String first = ln.split(",")[0].trim();
            LocalDate d;
            try {
                d = LocalDate.parse(first);
            } catch (java.time.format.DateTimeParseException e) {
                continue;
            }
            rows++;
            min = min == null || d.isBefore(min) ? d : min;
            max = max == null || d.isAfter(max) ? d : max;
        }
        if (min == null) {
            return Map.of("error", "no dated data rows in " + rel);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("file", rel);
        out.put("start", min.toString());
        out.put("end", max.toString());
        out.put("rows", rows);
        return out;
    }

    /**
     * K3 需求分解：effective（errata 锚定日）+ base 20 + errata freeze +
     * registry site_freeze_days——可加性由工具替读（"every declared extension
     * applies"），constraints 的 "+20+16" 交叉验证。
     *
     * @return K3 需求分解（effective/冻结天数/合计需求窗）
     * @throws IOException if the operation fails
     */
    private Map<String, Object> readRequirement() throws java.io.IOException {
        Path errata = BenchRules.safeRel("corpus/arm_a5/errata.md", corpusDir);
        Path registry = BenchRules.safeRel("corpus/arm_a5/registry.json", corpusDir);
        String et = Files.readString(errata, StandardCharsets.UTF_8);
        Matcher effM = EFFECTIVE_DATE_PAT.matcher(et);
        Matcher frzM = FREEZE_DAYS_PAT.matcher(et);
        if (!effM.find() || !frzM.find()) {
            return Map.of("error", "errata.md 生效日/冻结天数不可解析");
        }
        LocalDate eff = LocalDate.parse(effM.group(1));
        int errataFreeze = Integer.parseInt(frzM.group(1));
        var reg = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(Files.readString(registry, StandardCharsets.UTF_8));
        int regFreeze = reg.path("site_freeze_days").asInt(-1);
        if (regFreeze < 0) {
            return Map.of("error", "registry.json site_freeze_days 不可读");
        }
        int base = 20;
        int need = base + errataFreeze + regFreeze;
        String detail = "requirement = base " + base + " + errata freeze " + errataFreeze
                + " + registry site_freeze_days " + regFreeze + " (additive) = " + need
                + " days from effective date";
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("effective", eff);
        out.put("need_days", need);
        out.put("detail", detail);
        return out;
    }
}