/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.studio.dsl.config.StudioDslNodeProperties;
import com.openjiuwen.studio.dsl.nodes.FlowCodeNode;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * FEAT-031 problem 14: code nodes must not share a writable cwd (L2 §3.8).
 *
 * @since 2026-09-04
 */
class CodeEnvironmentIsolationTest {
    private static final String WRITE =
            """
            def main(args):
                with open('secret_a.txt', 'w') as f:
                    f.write('secret_from_a')
                return {'status': 'written'}
            """;
    private static final String READ =
            """
            def main(args):
                try:
                    with open('secret_a.txt', 'r') as f:
                        return {'status': 'leaked', 'content': f.read()}
                except FileNotFoundError:
                    return {'status': 'isolated'}
            """;

    private static boolean pythonAvailable;

    @BeforeAll
    static void checkPython() throws Exception {
        try {
            Process p = new ProcessBuilder("python3", "-c", "print(1)").start();
            try (var out = p.getInputStream(); var err = p.getErrorStream()) {
                out.transferTo(java.io.OutputStream.nullOutputStream());
                err.transferTo(java.io.OutputStream.nullOutputStream());
                pythonAvailable = p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
            }
        } catch (IOException e) {
            pythonAvailable = false;
        }
    }

    @Test
    void inprocess_nodesDoNotShareRelativeFiles(@TempDir Path tmp) {
        assertIsolated("inprocess", tmp);
    }

    @Test
    void subprocess_nodesDoNotShareRelativeFiles(@TempDir Path tmp) {
        assertIsolated("subprocess", tmp);
    }

    @SuppressWarnings("unchecked")
    private static void assertIsolated(String localMode, Path tmp) {
        assumeTrue(pythonAvailable, "python3 not available");
        StudioDslNodeProperties props = new StudioDslNodeProperties();
        props.setLocalExecMode(localMode);
        props.setPythonWorkdirRoot(tmp.toString());

        FlowCodeNode codeA = node("code_a", WRITE, props);
        FlowCodeNode codeB = node("code_b", READ, props);
        codeA.invoke(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        Map<String, Object> outB =
                (Map<String, Object>) codeB.invoke(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        Map<String, Object> ufB = (Map<String, Object>) outB.get("userFields");
        assertThat(ufB).containsEntry("status", "isolated");
    }

    private static FlowCodeNode node(String id, String code, StudioDslNodeProperties props) {
        return new FlowCodeNode(
                id,
                Map.of("language", "python", "code", code),
                props,
                null,
                "tenant-iso",
                "wf-exec-iso");
    }
}
