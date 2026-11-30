/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.sit.service;

import com.openjiuwen.studio.dsl.ir.IrAssembleException;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Test-only workflow selection, replacement, and audit surface for the SIT fixture. */
@RestController
@RequestMapping("/__sit/studio-dsl")
final class StudioDslSitControlController {
    private final SwitchableStudioAgentHandler handler;

    StudioDslSitControlController(SwitchableStudioAgentHandler handler) {
        this.handler = handler;
    }

    @GetMapping("/status")
    SwitchableStudioAgentHandler.State status() {
        return handler.state();
    }

    @PostMapping("/replace")
    ResponseEntity<?> replace(@RequestBody ReplaceRequest request) {
        try {
            handler.replace(request.ir(), request.modelMapping(), request.children(), request.source(),
                    request.maxNestingDepth());
            return ResponseEntity.ok(handler.state());
        } catch (IllegalArgumentException | IllegalStateException | IrAssembleException exception) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", exception.getClass().getSimpleName(),
                    "message", exception.getMessage() == null ? "" : exception.getMessage()));
        }
    }

    @PostMapping("/reset")
    SwitchableStudioAgentHandler.State reset() {
        handler.reset();
        return handler.state();
    }

    record ReplaceRequest(
            String source,
            Map<String, Object> ir,
            Map<String, Object> modelMapping,
            Map<String, Map<String, Object>> children,
            Integer maxNestingDepth) {
    }
}
