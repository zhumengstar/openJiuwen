/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareProperties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Rule loading from inline values and external files, rejecting numeric versions, unknown fields
 * and duplicate identifiers instead of falling back to a wider visible set.
 *
 * @since 2026-10-23
 */
class ExternalListFileLoaderTest {
    @TempDir
    Path dir;

    @Test
    void externalFilesReplaceInlineAndAreRereadEveryRound() throws Exception {
        var hub = new SkillHubMiddlewareProperties();
        hub.setVisibleSkills(List.of("inline"));
        var settings = new SkillSyncProperties();
        Path visible = dir.resolve("visible.yml");
        Path versions = dir.resolve("versions.yml");
        Files.writeString(visible, "- file\n");
        Files.writeString(versions, "- skill-id: file\n  mode: PIN\n  version: '01'\n");
        hub.setVisibleSkillsFile(visible.toString());
        settings.setVersionRulesFile(versions.toString());
        var loader = new ExternalListFileLoader();
        var first = loader.load(hub, settings);
        assertThat(first.visible()).containsExactly("file");
        assertThat(first.versions().get("file").version()).isEqualTo("01");
        Files.writeString(versions, "");
        assertThat(loader.load(hub, settings).versions()).isEmpty();
        assertThat(loader.load(hub, settings).versionSource().fingerprint())
                .isNotEqualTo(first.versionSource().fingerprint());
        Files.writeString(visible, "[]");
        assertThatThrownBy(() -> loader.load(hub, settings)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNumericVersionsUnknownFieldsDuplicateIds() throws Exception {
        var hub = new SkillHubMiddlewareProperties();
        var settings = new SkillSyncProperties();
        Path versions = dir.resolve("versions.yml");
        settings.setVersionRulesFile(versions.toString());
        for (
                String invalid
                : List.of(
                "- skill-id: x\n  mode: PIN\n  version:" + " 1\n", "- skill-id: x\n  mode: LATEST\n  unknown:"
                        + " true\n", "- skill-id: x\n  mode: LATEST\n- skill-id: x\n  mode: LATEST\n")) {
            Files.writeString(versions, invalid);
            assertThatThrownBy(() -> new ExternalListFileLoader().load(hub, settings))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void wrappedVersionRulesReportSourceAndReadableReason() throws Exception {
        var hub = new SkillHubMiddlewareProperties();
        var settings = new SkillSyncProperties();
        Path versions = dir.resolve("wrapped-versions.yml");
        settings.setVersionRulesFile(versions.toString());
        Files.writeString(versions, "rules:\n  - skill-id: x\n    mode: LATEST\n");

        assertThatThrownBy(() -> new ExternalListFileLoader().load(hub, settings))
                .isInstanceOf(InvalidSkillHubRulesException.class)
                .hasMessageContaining(versions.toString())
                .hasMessageContaining("rule source must be a list");
    }
}
