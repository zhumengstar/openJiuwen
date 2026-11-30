/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * ShellNetworkCommands: network commands per segment, package installs, HTTP client calls in inline code.
 */
class ShellNetworkCommandsTest {
    @Test
    void networkCommandsDetectedInAnySegment() {
        assertThat(ShellNetworkCommands.firstNetworkUse("curl -s https://example.com")).contains("curl");
        assertThat(ShellNetworkCommands.firstNetworkUse("cd out && /usr/bin/wget -q http://x/y")).contains("wget");
        assertThat(ShellNetworkCommands.firstNetworkUse("sudo env A=1 ssh host ls")).contains("ssh");
        assertThat(ShellNetworkCommands.firstNetworkUse("Invoke-WebRequest -Uri https://x"))
                .contains("invoke-webrequest");
        assertThat(ShellNetworkCommands.firstNetworkUse("pip3 install pandas")).contains("pip3 install");
        assertThat(ShellNetworkCommands.firstNetworkUse("python3 -c \"import requests; requests.get('https://x')\""))
                .contains("requests.get");
    }

    @Test
    void localCommandsMentioningUrlsAreNotNetworkUse() {
        assertThat(ShellNetworkCommands.firstNetworkUse("echo https://example.com > links.txt")).isEmpty();
        assertThat(ShellNetworkCommands.firstNetworkUse("grep -c curl logs/a.log")).isEmpty();
        assertThat(ShellNetworkCommands.firstNetworkUse("python3 -c \"print(52.5/125)\"")).isEmpty();
        assertThat(ShellNetworkCommands.firstNetworkUse(null)).isEmpty();
    }
}
