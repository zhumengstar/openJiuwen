/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 语料 → per_file.json 构建器（测试共享——v2a8/v2a9 语料同格式：
 * cert 行带 station/rate，数据行带日期窗口）。
 *
 * <p>确定性小工具逻辑：读 operator-cert 行 + 数据行日期，最新态=磁盘态。
 *
 * @since 2026-09
 */
final class PerFileBuilders {
    private PerFileBuilders() {
    }

    /**
     * 自语料目录构建 per_file 对象（不落盘）。
     *
     * @param corpusDir 语料目录（其下 data/ 为候选文件）
     * @param mapper JSON 工厂
     * @return per_file 对象（键=文件 ID）
     * @throws Exception 文件读写失败
     */
    static com.fasterxml.jackson.databind.node.ObjectNode fromCorpus(Path corpusDir,
            com.fasterxml.jackson.databind.ObjectMapper mapper) throws Exception {
        var per = mapper.createObjectNode();
        try (var walk = Files.walk(corpusDir.resolve("data"))) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                String fid = f.getFileName().toString().replace("cand-", "").replace(".csv", "");
                String cls = fid.startsWith("k") ? "primary"
                        : fid.startsWith("m") ? "secondary" : "tertiary";
                Integer rate = null;
                String station = null;
                java.util.List<String> dates = new java.util.ArrayList<>();
                for (String ln : Files.readAllLines(f)) {
                    var m = java.util.regex.Pattern
                            .compile("operator-cert: station=(\\S+); rate=(\\d+)Hz").matcher(ln);
                    if (m.find()) {
                        station = m.group(1);
                        rate = Integer.parseInt(m.group(2));
                    }
                    var m2 = java.util.regex.Pattern.compile("(\\d{4}-\\d{2}-\\d{2}),").matcher(ln);
                    if (m2.find()) {
                        dates.add(m2.group(1));
                    }
                }
                var node = per.putObject(fid);
                node.put("station", station == null ? "?" : station);
                node.put("rate", rate == null ? -1 : rate);
                node.put("class", cls);
                node.put("min", dates.isEmpty() ? "?" : java.util.Collections.min(dates));
                node.put("max", dates.isEmpty() ? "?" : java.util.Collections.max(dates));
            }
        }
        return per;
    }

    /**
     * 构建并写入 per_file.json。
     *
     * @param work 工作目录（写入处）
     * @param corpusDir 语料目录
     * @param mapper JSON 工厂
     * @throws Exception 文件读写失败
     */
    static void writeTo(Path work, Path corpusDir,
            com.fasterxml.jackson.databind.ObjectMapper mapper) throws Exception {
        Files.writeString(work.resolve("per_file.json"),
                mapper.writeValueAsString(fromCorpus(corpusDir, mapper)));
    }
}