/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.drift;

import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.asset.ControlledTemplateStore;
import com.openjiuwen.da.assembly.asset.ResourceText;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.util.ArrayList;
import java.util.List;

/**
 * 模板漂移检出工具：受控副本 vs 消费构件 DialogueCompressor.DEFAULT_COMPRESSION_PROMPT 的 diff 核对。
 *
 * <p>DEFAULT_COMPRESSION_PROMPT 为 private static final 常量；非 JPMS 强封装下经 setAccessible
 * 反射读取——读取的是运行期真实消费的常量，而非源码文本。若未来构件启用强封装，
 * 本工具退化为源码锚点比对的兜底路径（另行实现）。</p>
 *
 * <p>发现漂移时检查失败：输出基线版本与当前消费版本，提示交付方决策跟随/保留，
 * 决策结论留痕 template.meta.yaml 的 drift-checks[]。</p>
 *
 * @since 0.1.1
 */
public class TemplateDriftChecker {
    /**
     * 受控副本的默认 classpath 位置。
     */
    public static final String DEFAULT_COPY_LOCATION =
            "classpath:prompt-assets/templates/compression/default-compression-prompt.en.txt";

    /**
     * 受控副本元数据的默认 classpath 位置。
     */
    public static final String DEFAULT_META_LOCATION =
            "classpath:prompt-assets/templates/compression/template.meta.yaml";

    private static final Logger LOGGER = LoggerFactory.getLogger(TemplateDriftChecker.class);
    private static final String COMPRESSOR_CLASS_NAME =
            "com.openjiuwen.core.context.processor.compressor.DialogueCompressor";
    private static final String PROMPT_FIELD_NAME = "DEFAULT_COMPRESSION_PROMPT";
    private static final String UNKNOWN_VERSION = "unknown";
    private static final int MAX_DIFF_LINES = 20;

    private final String controlledCopyText;
    private final String pinnedCoreVersion;

    /**
     * 构造漂移检出工具。
     *
     * @param controlledCopyText 受控副本完整文本
     * @param pinnedCoreVersion 受控副本元数据钉死的 core 基线版本
     */
    public TemplateDriftChecker(String controlledCopyText, String pinnedCoreVersion) {
        this.controlledCopyText = controlledCopyText;
        this.pinnedCoreVersion = pinnedCoreVersion;
    }

    /**
     * 可独立运行的检查入口：发现漂移时抛异常（进程非零退出），供 CI 与本地执行。
     *
     * @param args 不使用；受控副本从默认 classpath 位置读取
     */
    public static void main(String[] args) {
        String copyText = ResourceText.read(DEFAULT_COPY_LOCATION);
        String pinnedVersion = new ControlledTemplateStore(copyText, ResourceText.read(DEFAULT_META_LOCATION))
                .pinnedCoreVersion();
        TemplateDriftChecker checker = new TemplateDriftChecker(copyText, pinnedVersion);
        DriftReport report = checker.check();
        if (report.isDrifted()) {
            LOGGER.error("template drift detected: {}", report.diffSummary());
            throw new IllegalStateException("template drift detected: " + report.diffSummary());
        }
        LOGGER.info("template drift check passed pinnedCoreVersion={} consumedCoreVersion={}",
                report.pinnedCoreVersion(), report.consumedCoreVersion());
    }

    /**
     * 反射读取消费构件的默认压缩模板常量。
     *
     * @return 运行期真实消费的 DEFAULT_COMPRESSION_PROMPT 文本
     */
    public static String readCoreDefaultPrompt() {
        try {
            Class<?> compressorClass = Class.forName(COMPRESSOR_CLASS_NAME);
            Field field = compressorClass.getDeclaredField(PROMPT_FIELD_NAME);
            field.setAccessible(true);
            Object value = field.get(null);
            if (value instanceof String prompt) {
                return prompt;
            }
            throw new DaAssetException("core default compression prompt is not a String");
        } catch (ClassNotFoundException | NoSuchFieldException | IllegalAccessException
                | InaccessibleObjectException | SecurityException ex) {
            throw new DaAssetException("cannot read core DEFAULT_COMPRESSION_PROMPT reason=" + ex.getMessage(), ex);
        }
    }

    /**
     * 执行漂移核对。
     *
     * @return 漂移核对报告
     */
    public DriftReport check() {
        String consumedText = readCoreDefaultPrompt();
        String consumedVersion = resolveConsumedCoreVersion();
        if (controlledCopyText.equals(consumedText)) {
            return new DriftReport(false, pinnedCoreVersion, consumedVersion, "no drift", List.of());
        }
        List<String> diffLines = computeDiffLines(controlledCopyText, consumedText);
        String summary = "controlled copy drifted from consumed core template pinnedCoreVersion=" + pinnedCoreVersion
                + " consumedCoreVersion=" + consumedVersion + " " + firstDiffSummary(diffLines);
        return new DriftReport(true, pinnedCoreVersion, consumedVersion, summary, diffLines);
    }

    private static String resolveConsumedCoreVersion() {
        Package compressorPackage = TemplateDriftChecker.class.getClassLoader()
                .getDefinedPackage("com.openjiuwen.core.context.processor.compressor");
        if (compressorPackage == null || compressorPackage.getImplementationVersion() == null) {
            return UNKNOWN_VERSION;
        }
        return compressorPackage.getImplementationVersion();
    }

    private static List<String> computeDiffLines(String expected, String actual) {
        String[] expectedLines = expected.split("\n", -1);
        String[] actualLines = actual.split("\n", -1);
        List<String> diffs = new ArrayList<>();
        int common = Math.min(expectedLines.length, actualLines.length);
        for (int i = 0; i < common && diffs.size() < MAX_DIFF_LINES; i++) {
            if (!expectedLines[i].equals(actualLines[i])) {
                diffs.add("line " + (i + 1) + ": copy=[" + expectedLines[i] + "] core=[" + actualLines[i] + "]");
            }
        }
        if (expectedLines.length != actualLines.length) {
            diffs.add("line count differs: copy=" + expectedLines.length + " core=" + actualLines.length);
        }
        return List.copyOf(diffs);
    }

    private static String firstDiffSummary(List<String> diffLines) {
        if (diffLines.isEmpty()) {
            return "diffLines=0";
        }
        return "firstDiff=[" + diffLines.get(0) + "] totalSamples=" + diffLines.size();
    }
}
