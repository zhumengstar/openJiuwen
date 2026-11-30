/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/**
 * 真 LLM e2e 类共用的工件目录策略（单一真源）：**keep-on-failure**——
 * 断言全部通过后才回收目录；任一断言红（异常抛出）时目录自动保留为失败现场
 * （行为实验的失败现场是证据）。{@code GLH_KEEP_DIRS} 非空白时无条件保留
 * （与单发 e2e 既有旋钮同语义）。
 *
 * <p>用法：各格/臂用 {@link #newWorkDir(String)} 建目录，测试方法**最后一行**
 * （全部断言之后）调 {@link #cleanupOnSuccess(Path)}——中途断言红即不会执行删除。
 *
 * @since 2026-09
 */
public final class E2eTestSupport {
    /**
     * DeepSeek 原生端点（OpenAI 格式）——三处 e2e 此前各自维护同一字面量。
     */
    public static final String DEEPSEEK_BASE_URL = "https://api.deepseek.com";

    /**
     * 百炼租户端点缺省（可被 BAILIAN_BASE_URL 覆盖）——同上，单一真源。
     */
    public static final String DEFAULT_BAILIAN_BASE_URL =
            "https://ws-d51sw0cend5zykvf.cn-beijing.maas.aliyuncs.com/compatible-mode/v1";

    /**
     * volcano 公共端点缺省（可被 VOLCANO_BASE_URL 覆盖）——矩阵 e2e 用。
     */
    public static final String DEFAULT_VOLCANO_BASE_URL = "https://api.volcengine.com/api/v3";

    private E2eTestSupport() {
    }

    /**
     * 保留目录门（纯函数，供 mutation-lock）：非空白值=保留全部现场。
     *
     * @param env GLH_KEEP_DIRS 原始值
     * @return true=保留全部现场；false=按 keep-on-failure 正常回收
     */
    public static boolean keepDirs(final String env) {
        return env != null && !env.isBlank();
    }

    /**
     * 保留目录门（读环境变量的便捷形态）。
     *
     * @return true=保留全部现场（GLH_KEEP_DIRS 非空白）；false=按 keep-on-failure 正常回收
     */
    static boolean keepDirs() {
        return keepDirs(System.getenv("GLH_KEEP_DIRS"));
    }

    /**
     * 环境变量取值（空白视同缺省）。
     *
     * @param name 环境变量名
     * @param fallback 缺省值
     * @return 环境值或缺省
     */
    public static String envOr(final String name, final String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    /**
     * 读文件失败回空串（工件可能缺失/不可读——软观测不炸断言）。
     *
     * @param p 路径
     * @return 文件内容或空串
     */
    public static String readQuietly(final java.nio.file.Path p) {
        try {
            return java.nio.file.Files.readString(p);
        } catch (java.io.IOException e) {
            return "";
        }
    }

    /**
     * 新建临时工作目录。
     *
     * @param prefix 目录名前缀
     * @return 建好的临时目录
     * @throws IOException 创建失败
     */
    public static Path newWorkDir(final String prefix) throws IOException {
        return Files.createTempDirectory(prefix);
    }

    /**
     * 成功路径回收；keepDirs 旋钮开启时跳过。失败路径不会到达本方法（断言先抛）。
     *
     * @param dir 待回收的工作目录
     */
    public static void cleanupOnSuccess(final Path dir) {
        if (keepDirs() || dir == null) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(t -> {
                try {
                    Files.delete(t);
                } catch (IOException e) {
                    // 清理失败不打断测试——目录留 /tmp 由系统回收
                }
            });
        } catch (IOException e) {
            // 同上
        }
    }
}