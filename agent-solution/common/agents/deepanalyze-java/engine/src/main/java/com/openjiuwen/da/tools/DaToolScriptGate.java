/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.agents.toolguardrail.workspace.ShellLeadingCommand;
import com.openjiuwen.core.sysop.BaseShellOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.da.config.DaPermissionHost;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * tool_create 动态工具脚本的执行前检查与执行通道。
 *
 * <p>core 的命令白名单只看全文第一个空白分隔的词，脚本以 {@code #!/bin/bash}、注释或变量赋值开头时这个词不是命令。
 * 所以 LOCAL 模式且配置了白名单时，按脚本语义找出实际执行的第一个命令（{@link ShellLeadingCommand}）、用与 core
 * 相同的匹配方式查白名单（与 bash 工具一样只查第一个命令），通过后经同配置、不带白名单的本地通道执行（core 的危险
 * 命令检查照旧）。越界路径与联网开关按 bash 工具的规则（{@link DaPermissionHost}）查。SANDBOX 模式不读白名单
 * （与 core 一致），路径与联网检查照做。</p>
 *
 * @since 0.1.3
 */
final class DaToolScriptGate {
    /** 脚本可声明的解释器（shebang）；其余解释器（python 等）的脚本不能当 shell 脚本执行。 */
    private static final Set<String> SHELLS = Set.of("sh", "bash", "dash");

    private DaToolScriptGate() {
    }

    /**
     * 建工具与执行前都做的检查：shebang、命令白名单、越界路径。
     *
     * @param script 脚本全文
     * @param sysOperation 执行通道（决定是否查白名单）
     * @param workspaceRoot 工作区基础根（越界判定按当前会话目录）
     * @return 问题说明；没有问题为空
     */
    static Optional<String> problem(final String script, final SysOperation sysOperation, final Path workspaceRoot) {
        return commandProblem(script, allowlist(sysOperation)).or(() -> pathProblem(script, workspaceRoot));
    }

    /**
     * shebang 与命令白名单检查。
     *
     * @param script 脚本全文
     * @param allowlist 命令白名单（空表 = 不限制）
     * @return 问题说明；没有问题为空
     */
    static Optional<String> commandProblem(final String script, final List<String> allowlist) {
        Optional<String> interpreter = ShellLeadingCommand.shebangInterpreter(script);
        if (interpreter.isPresent() && !SHELLS.contains(interpreter.orElseThrow())) {
            return Optional.of("the script's first line names " + interpreter.orElseThrow() + ", but a tool script "
                    + "is run by the shell; write a shell script (for Python, wrap the code as python3 - <<'EOF' "
                    + "... EOF, or use python3 -c)");
        }
        if (allowlist.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> first = ShellLeadingCommand.of(script);
        if (first.isEmpty() || ShellLeadingCommand.isAllowed(first.orElseThrow(), allowlist)) {
            return Optional.empty();
        }
        return Optional.of("command not allowed by allowlist: the first command this script runs is '"
                + first.orElseThrow() + "' (the shebang, comments and variable assignments before it do not count; "
                + "the bash tool checks the first command of a command line the same way). Start the script with an "
                + "allowed command. Allowed commands: " + String.join(", ", allowlist));
    }

    /**
     * 越界路径检查（与 bash 工具同一规则；注释行不算）。
     *
     * @param script 脚本全文
     * @param workspaceRoot 工作区基础根
     * @return 问题说明；没有问题为空
     */
    static Optional<String> pathProblem(final String script, final Path workspaceRoot) {
        return DaPermissionHost.outsidePath(ShellLeadingCommand.withoutCommentLines(script), workspaceRoot)
                .map(DaPermissionHost::outsideMessage);
    }

    /**
     * 联网检查（只在执行时做：会话关了联网时，脚本里的 curl / wget / pip install / requests 等一律拒绝；注释行不算）。
     *
     * @param script 脚本全文
     * @return 问题说明；没有问题为空
     */
    static Optional<String> networkProblem(final String script) {
        return DaPermissionHost.networkProblem(ShellLeadingCommand.withoutCommentLines(script), "script");
    }

    /**
     * 执行通道：LOCAL 模式且配置了白名单时，换成同配置、不带白名单的本地通道（白名单已由 {@link #commandProblem}
     * 按脚本语义查过，core 再按全文首词查一遍会把 shebang、注释、赋值当成命令）；其余情况原样返回。
     *
     * @param sysOperation 宿主通道
     * @return 执行脚本用的通道
     */
    static SysOperation channel(final SysOperation sysOperation) {
        if (allowlist(sysOperation).isEmpty()
                || !(sysOperation.getRunConfig() instanceof LocalWorkConfig config)) {
            return sysOperation;
        }
        LocalWorkConfig scriptConfig = new LocalWorkConfig(List.of(), config.getSandboxRoot(),
                config.isRestrictToSandbox(), config.getDangerousPatterns(), config.getWorkDir());
        return new SysOperation(SysOperationCard.builder().id(sysOperation.getId() + "-tool-script")
                .name(sysOperation.getId() + "-tool-script").mode(OperationMode.LOCAL).workConfig(scriptConfig)
                .build());
    }

    /**
     * 执行用的 shell：首行是 {@code #!/bin/bash}（或 env bash）时用 bash，其余用通道缺省（Linux 上是 /bin/sh）。
     *
     * @param script 脚本全文
     * @return shell 类型；为空表示通道缺省
     */
    static Optional<BaseShellOperation.ShellType> shellType(final String script) {
        return "bash".equals(ShellLeadingCommand.shebangInterpreter(script).orElse(""))
                ? Optional.of(BaseShellOperation.ShellType.BASH) : Optional.empty();
    }

    // core 只在 LOCAL 模式读白名单，空表不限制
    static List<String> allowlist(final SysOperation sysOperation) {
        if (sysOperation == null || sysOperation.getMode() != OperationMode.LOCAL
                || !(sysOperation.getRunConfig() instanceof LocalWorkConfig config)
                || config.getShellAllowlist() == null) {
            return List.of();
        }
        return config.getShellAllowlist();
    }
}
