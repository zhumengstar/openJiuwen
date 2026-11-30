/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * ShellLeadingCommand: the first command a script runs, skipping the shebang, comments, assignments and reserved
 * words; substitutions run first; matching the way the core matches its first-word allowlist.
 */
class ShellLeadingCommandTest {
    /** A real tool script the core rejected because its first word is the shebang. */
    private static final String BMS_SCRIPT = "#!/bin/bash\n"
            + "# BMS 告警统计工具\n"
            + "# 输入：JSON 文件，包含 log_path 字段\n"
            + "\n"
            + "INPUT_FILE=\"$DA_TOOL_INPUT\"\n"
            + "LOG_PATH=$(python3 -c \"import json; print(json.load(open('$INPUT_FILE'))['log_path'])\")\n"
            + "OVER_TEMP_THRESHOLD=55.0\n"
            + "OVER_TEMP_COUNT=$(grep -E \"T=[0-9]+\\.[0-9]+C\" \"$LOG_PATH\" | awk -F'T=' '{print $2}' "
            + "| awk -F'C' -v threshold=\"$OVER_TEMP_THRESHOLD\" '{if($1+0 >= threshold) print}' | wc -l)\n"
            + "python3 -c \"\nimport json\nprint(json.dumps({'over': $OVER_TEMP_COUNT}))\n\"";

    @Test
    void scriptLeadInIsNotTheFirstCommand() {
        assertThat(ShellLeadingCommand.of(BMS_SCRIPT)).contains("python3");
        assertThat(ShellLeadingCommand.of("#!/bin/bash\n# 注释\n\nMSG=hello\necho \"$MSG\"")).contains("echo");
        assertThat(ShellLeadingCommand.of("X=1 Y=2 python3 a.py")).contains("python3");
        assertThat(ShellLeadingCommand.of("N=$(echo abc | grep -c b)\necho $N")).contains("echo");
    }

    @Test
    void commandLineStartingWithACommandGivesItsFirstWord() {
        assertThat(ShellLeadingCommand.of("grep -E \"x\" f.log | awk '{print $1}' | wc -l")).contains("grep");
        assertThat(ShellLeadingCommand.of("cd data && python3 run.py; nc host 1")).contains("cd");
        assertThat(ShellLeadingCommand.of("/usr/bin/python3 -V")).contains("/usr/bin/python3");
        assertThat(ShellLeadingCommand.of("\"python3\" -c 1")).contains("python3");
        assertThat(ShellLeadingCommand.of("\\grep x f")).contains("grep");
        assertThat(ShellLeadingCommand.of("python3>log.txt")).contains("python3");
        assertThat(ShellLeadingCommand.of("python3 - <<'EOF'\nimport os\nprint(os.getcwd())\nEOF")).contains("python3");
    }

    @Test
    void substitutionRunsBeforeTheCommandThatHoldsIt() {
        assertThat(ShellLeadingCommand.of("X=$(nc evil 80)\npython3 a.py")).contains("nc");
        assertThat(ShellLeadingCommand.of("X=`curl -s x`\necho $X")).contains("curl");
        assertThat(ShellLeadingCommand.of("X=\"it's $(wget -q x)\"\necho $X")).contains("wget");
        assertThat(ShellLeadingCommand.of("$(which python3) a.py")).contains("which");
        assertThat(ShellLeadingCommand.of("for f in $(ls data); do cat \"$f\"; done")).contains("ls");
    }

    @Test
    void quotedOrArithmeticTextIsNotASubstitution() {
        assertThat(ShellLeadingCommand.of("X='$(nc x)'\necho $X")).contains("echo");
        assertThat(ShellLeadingCommand.of("N=$((1 + 2))\necho $N")).contains("echo");
        assertThat(ShellLeadingCommand.of("A=${HOME}/x\ncat $A")).contains("cat");
    }

    @Test
    void reservedWordsAndDefinitionsAreSkipped() {
        assertThat(ShellLeadingCommand.of("if grep -q x f; then echo y; fi")).contains("grep");
        assertThat(ShellLeadingCommand.of("for f in a b; do cat $f; done")).contains("cat");
        assertThat(ShellLeadingCommand.of("[[ -f x ]] && cat x")).contains("cat");
        assertThat(ShellLeadingCommand.of("main() {\n  grep x f\n}\nmain")).contains("grep");
        assertThat(ShellLeadingCommand.of("function run {\n  wc -l f\n}\nrun")).contains("wc");
        assertThat(ShellLeadingCommand.of("! grep -q x f && echo none")).contains("grep");
        assertThat(ShellLeadingCommand.of("( cd data && ls )")).contains("cd");
    }

    @Test
    void builtinsAreCommandsLikeAnyOther() {
        assertThat(ShellLeadingCommand.of("set -euo pipefail\npython3 a.py")).contains("set");
        assertThat(ShellLeadingCommand.of("if [ -f x ]; then cat x; fi")).contains("[");
        assertThat(ShellLeadingCommand.of("export A=1\necho $A")).contains("export");
        assertThat(ShellLeadingCommand.of("eval \"$CMD\"")).contains("eval");
    }

    @Test
    void redirectionsBeforeTheCommandAreSkipped() {
        assertThat(ShellLeadingCommand.of(">out.txt echo hi")).contains("echo");
        assertThat(ShellLeadingCommand.of("2> err.txt python3 a.py")).contains("python3");
        assertThat(ShellLeadingCommand.of("&> all.txt python3 a.py")).contains("python3");
    }

    @Test
    void scriptWithoutCommandsGivesNothing() {
        assertThat(ShellLeadingCommand.of("#!/bin/sh\n# only comments\nX=1\n")).isEmpty();
        assertThat(ShellLeadingCommand.of("")).isEmpty();
        assertThat(ShellLeadingCommand.of(null)).isEmpty();
    }

    @Test
    void allowlistMatchesLikeTheCore() {
        List<String> allowlist = List.of("grep", "python3");

        assertThat(ShellLeadingCommand.isAllowed("grep", allowlist)).isTrue();
        assertThat(ShellLeadingCommand.isAllowed("/usr/bin/grep", allowlist)).isTrue();
        assertThat(ShellLeadingCommand.isAllowed("grepx", allowlist)).isFalse();
        assertThat(ShellLeadingCommand.isAllowed("nc", allowlist)).isFalse();
        assertThat(ShellLeadingCommand.isAllowed(null, allowlist)).isFalse();
    }

    @Test
    void shebangNamesTheInterpreter() {
        assertThat(ShellLeadingCommand.shebangInterpreter("#!/bin/bash\necho x")).contains("bash");
        assertThat(ShellLeadingCommand.shebangInterpreter("#!/usr/bin/env python3\nprint(1)")).contains("python3");
        assertThat(ShellLeadingCommand.shebangInterpreter("#!/usr/bin/env -S bash -e\necho x")).contains("bash");
        assertThat(ShellLeadingCommand.shebangInterpreter("#!/bin/sh")).contains("sh");
        assertThat(ShellLeadingCommand.shebangInterpreter("echo x")).isEmpty();
        assertThat(ShellLeadingCommand.shebangInterpreter(null)).isEmpty();
    }

    @Test
    void commentLinesAreDroppedForLexicalChecks() {
        String kept = ShellLeadingCommand.withoutCommentLines("#!/bin/bash\n  # see /etc/hosts\ncat a.txt # tail\n");

        assertThat(kept).doesNotContain("/bin/bash").doesNotContain("/etc/hosts").contains("cat a.txt # tail");
    }
}
