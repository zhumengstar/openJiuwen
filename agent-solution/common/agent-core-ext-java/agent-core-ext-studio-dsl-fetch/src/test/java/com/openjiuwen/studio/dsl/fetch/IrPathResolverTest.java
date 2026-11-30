/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.studio.dsl.fetch.path.IrPathResolver;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests for IR path resolve under release vs metadata preference.
 *
 * @since 0.1.1
 */
@Tag("smoke")
class IrPathResolverTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void releaseFalseUsesOnlyMetadata() {
        ObjectNode meta = mapper.createObjectNode().put("ir_path", "workflow/ir/id/id.json");
        ObjectNode release = mapper.createObjectNode().put("ir_path", "workflow/ir/id/id_v1.json");
        assertThat(IrPathResolver.resolve(meta, release, false)).contains("workflow/ir/id/id.json");
    }

    @Test
    void releaseFalseDoesNotFallBackToReleaseVersion() {
        ObjectNode blankMeta = mapper.createObjectNode().put("ir_path", "  ");
        ObjectNode release = mapper.createObjectNode().put("ir_path", "workflow/ir/id/id_v1.json");
        assertThat(IrPathResolver.resolve(blankMeta, release, false)).isEmpty();
        assertThat(IrPathResolver.resolve(null, release, false)).isEmpty();
    }

    @Test
    void releaseTrueUsesOnlyReleaseVersion() {
        ObjectNode meta = mapper.createObjectNode().put("ir_path", "workflow/ir/id/id.json");
        ObjectNode release = mapper.createObjectNode().put("ir_path", "workflow/ir/id/id_v1.json");
        assertThat(IrPathResolver.resolve(meta, release, true)).contains("workflow/ir/id/id_v1.json");
    }

    @Test
    void releaseTrueDoesNotFallBackToMetadata() {
        ObjectNode meta = mapper.createObjectNode().put("ir_path", "workflow/ir/id/id.json");
        ObjectNode blank = mapper.createObjectNode().put("ir_path", "  ");
        assertThat(IrPathResolver.resolve(meta, blank, true)).isEmpty();
        assertThat(IrPathResolver.resolve(meta, null, true)).isEmpty();
    }
}
