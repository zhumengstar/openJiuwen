/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize;

import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 日志探针接口：应用运行中随时产生一条含敏感内容的日志，
 * 用于验证脱敏包装在整个运行期持续生效。
 *
 * <p>用法：{@code curl "http://localhost:8195/log-probe?text=身份证号 110101199001011234"}
 *
 * @since 2026-09-18
 */
@RestController
public class LogProbeController {
    /**
     * 产生一条含敏感内容的日志，用于验证脱敏持续生效。
     *
     * @param text 要写入日志的文本
     * @return 固定返回 "ok"
     */
    @GetMapping("/log-probe")
    public String probe(@RequestParam String text) {
        LoggerFactory.getLogger("com.example.logdesensitize.Probe")
                .info("[DEMO-PROBE] {}", text);
        return "ok";
    }
}
