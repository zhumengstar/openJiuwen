/* Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved. */
package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.swarm.agents.harness.common.tools.SendFileToolkit;
import com.openjiuwen.swarm.agents.swarm.providers.RuntimeTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SendFileToolProviderTest {
    @TempDir Path temporary;

    @Test
    void registersExecutableToolAndPreparesRealHtmlWithoutClaimingAPush() throws Exception {
        Path file = Files.writeString(temporary.resolve("小游戏 demo.html"), "<html>game</html>");
        SwarmToolContext context = new SwarmToolContext(temporary);
        Tool tool = SwarmToolRegistry.defaults().build(context).stream()
                .filter(value -> "send_file_to_user".equals(value.getCard().getName())).findFirst().orElseThrow();
        assertThat(tool.getCard().getInputParams().get("required")).isEqualTo(List.of("abs_file_path_list"));
        Object output = tool.invoke(Map.of("abs_file_path_list", file.toString()), Map.of());
        assertThat(output).isInstanceOf(Map.class);
        Map<?, ?> result = (Map<?, ?>) output;
        assertThat(result.get("success")).isEqualTo(true);
        assertThat(result.get("status")).isEqualTo("prepared");
        List<?> files = (List<?>) result.get("files");
        assertThat(files).hasSize(1);
        Map<?, ?> descriptor = (Map<?, ?>) files.getFirst();
        assertThat(descriptor.get("size")).isEqualTo(Files.size(file));
        assertThat(descriptor.get("name")).isEqualTo("小游戏 demo.html");
        assertThat(descriptor.get("mime_type")).isEqualTo("text/html");
        assertThat(RuntimeTools.buildSendFileTools(Map.of(), context)).hasSize(1);
        assertThatThrownBy(() -> RuntimeTools.buildSendFileTools(Map.of(), new Object()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesEscapeSecretsMissingFilesAndUnsupportedChannels() throws Exception {
        Path project = Files.createDirectory(temporary.resolve("project"));
        Path outside = Files.writeString(temporary.resolve("outside.html"), "private");
        Files.createSymbolicLink(project.resolve("link.html"), outside);
        Files.writeString(project.resolve(".env"), "SECRET");
        SendFileToolkit toolkit = new SendFileToolkit(project);
        for (String file : List.of(outside.toString(), project.resolve("link.html").toString(),
                project.resolve(".env").toString(), project.resolve("missing.html").toString(),
                project.resolve("../outside.html").toString(), "relative.html")) {
            assertThat(toolkit.prepareFiles(file, null)).containsEntry("success", false).doesNotContainKey("files");
        }
        Path html = Files.writeString(project.resolve("game.html"), "game");
        assertThat(toolkit.prepareFiles(html.toString(), List.of("email"))).containsEntry("success", false);
        assertThat(toolkit.prepareFiles(html.toString(), "web")).containsEntry("success", false);
        assertThat(new SendFileToolkit(null).prepareFiles(html.toString(), null)).containsEntry("success", false);
        assertThat(toolkit.prepareFiles(List.of(), null)).containsEntry("success", false);
        assertThat(toolkit.prepareFiles(List.of(html.toString(), outside.toString()), null))
                .containsEntry("success", false).doesNotContainKey("files");
    }

    @Test
    void supportsEncodedListsAndRepeatedDeliveriesButBoundsResources() throws Exception {
        Path file = Files.writeString(temporary.resolve("game.html"), "game");
        SendFileToolkit toolkit = new SendFileToolkit(temporary);
        String paths = com.openjiuwen.swarm.common.Json.stringify(List.of(file.toString(), file.toString()));
        assertThat((List<?>) toolkit.prepareFiles(paths, List.of("web")).get("files")).hasSize(1);
        assertThat(toolkit.prepareFiles(paths, null)).containsEntry("success", true);
        assertThat(toolkit.prepareFiles("[invalid", null)).containsEntry("success", false);
        Files.write(file, new byte[(int) SendFileToolkit.MAX_FILE_BYTES + 1]);
        assertThat(toolkit.prepareFiles(file.toString(), null)).containsEntry("success", false);
        Thread.currentThread().interrupt();
        try {
            assertThat(toolkit.prepareFiles(file.toString(), null)).containsEntry("success", false);
        } finally {
            Thread.interrupted();
        }
    }
}
