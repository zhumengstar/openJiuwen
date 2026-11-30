/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.finmcp;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查（lead McpHealthMonitor 探活 + 运维手动 curl 用）。
 * 
 * <p>MCP 协议探活走 initialize 握手（streamable-http/stateless）；GET /healthz 供快速人工确认进程存活。
 * <p>bean 名显式指定（历史因果：原 framework-sdk probe HealthController 同默认 bean 名冲突防御；
 * 该 probe 类未随六域拆分存续，显式命名无害保留）。
 *
 * @since v1.0.0
 */
@RestController("finMcpHealthController")
public class HealthController {
    /**
     * 执行 healthz 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @GetMapping("/healthz")
    public String healthz() {
        return "ok";
    }
}
