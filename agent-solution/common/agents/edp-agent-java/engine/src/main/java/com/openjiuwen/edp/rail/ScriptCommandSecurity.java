/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.rail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.regex.Pattern;

/**
 * LLM 传入的技能脚本命令安全校验（防命令注入，issue #507）。
 *
 * <p>{@code call_mcp.script_command} 与委派工具的 {@code query_response_analysis_scripts} 由 LLM 生成，
 * 属非可信输入：本地模式下会被切分为 ProcessBuilder 参数（首个 token 为绝对路径时可直接启动任意程序），
 * 沙箱模式下会作为整条字符串交给 shell 执行（元字符可链式追加命令）。本类在执行前做白名单校验，
 * 对齐 Python 参考实现 {@code edp-agent-python/rail/_command_security.py}，并兼容 Java 侧既有的
 * 裸脚本写法（如 {@code run.sh}、{@code analyze.py}）。</p>
 *
 * <p>校验规则（任一不满足即拒绝）：</p>
 * <ol>
 *     <li>不含 shell 元字符（{@code ; & | $ `} 、括号、重定向、引号、通配符等）；</li>
 *     <li>不含路径穿越 {@code ..}；</li>
 *     <li>不含以 {@code .} 开头的路径段（隐藏文件）；</li>
 *     <li>整串匹配白名单：可选解释器（python / python3 / bash / sh）+ 单个相对路径的
 *         {@code .py} / {@code .sh} 脚本，允许 {@code ./} 前缀，路径首字符必须是字母、数字或下划线
 *         （拒绝绝对路径），不允许附加参数（脚本入参统一经 SKILL_INPUT 环境变量传递）。</li>
 * </ol>
 *
 * @since 2026-10-28
 */
public final class ScriptCommandSecurity {
    /** 拒绝时回给 LLM 的格式提示，便于其自行纠正后重试。 */
    public static final String ALLOWED_FORMAT_HINT = "expected '[python|python3|bash|sh] <relative path>.py|.sh'"
            + " (e.g. python scripts/xxx.py), without arguments or shell syntax";

    private static final int LOG_MAX_LENGTH = 200;

    private static final Logger LOGGER = LoggerFactory.getLogger(ScriptCommandSecurity.class);

    private static final Pattern SCRIPT_COMMAND_PATTERN = Pattern.compile(
            "^(?:(?:python3?|bash|sh)\\s+)?(?:\\./)?[A-Za-z0-9_][A-Za-z0-9_./-]*\\.(?:py|sh)$");

    private static final String SHELL_METACHARS = ";&|$`(){}<>\n\r\\*?~!#\"'";

    private ScriptCommandSecurity() {
    }

    /**
     * 校验脚本命令是否可安全执行。
     *
     * @param command 待校验的脚本命令
     * @param tag 日志标识（如 {@code script_command} / {@code query_response_analysis_scripts}）
     * @return {@code true} 表示通过校验；{@code false} 表示拒绝执行
     */
    public static boolean isAllowed(String command, String tag) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String cmd = command.strip();
        for (int i = 0; i < cmd.length(); i++) {
            if (SHELL_METACHARS.indexOf(cmd.charAt(i)) >= 0) {
                return reject(tag, "shell metacharacter", command);
            }
        }
        if (cmd.contains("..")) {
            return reject(tag, "path traversal", command);
        }
        if (cmd.contains("/.")) {
            return reject(tag, "hidden path segment", command);
        }
        if (!SCRIPT_COMMAND_PATTERN.matcher(cmd).matches()) {
            return reject(tag, "not '[interpreter] <relative path>.py|.sh'", command);
        }
        return true;
    }

    private static boolean reject(String tag, String reason, String command) {
        LOGGER.warn("[CommandSecurity] {} rejected ({}): {}", tag, reason, forLog(command));
        return false;
    }

    /**
     * 不可信命令入日志前转义换行并截断，防止伪造日志行。
     *
     * @param command 原始命令
     * @return 可安全写入单行日志的文本
     */
    static String forLog(String command) {
        String escaped = command.replace("\r", "\\r").replace("\n", "\\n");
        return escaped.length() > LOG_MAX_LENGTH ? escaped.substring(0, LOG_MAX_LENGTH) + "..." : escaped;
    }
}
