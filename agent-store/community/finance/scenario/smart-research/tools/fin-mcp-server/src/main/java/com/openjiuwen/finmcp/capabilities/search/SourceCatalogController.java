/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.finmcp.capabilities.search;

import com.openjiuwen.search.SearchRouter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 源目录诊断端点（2026-09-22 编排页选源）：{@code GET /sources} 返回 SearchRouter 路由表快照
 * ——providers=已配 key 且启用的源（即当前真实可用的搜索引擎集合），default=默认源。
 * 
 * <p>消费链：lead {@code /api/platform-caps} 聚合时拉取本端点 → 前端编排页「检索引擎」下拉
 * 自动列出实际可用源（新源按协议接入后自动出现，无需前端写死）；拉取失败 lead 降级空列表。
 * 
 * <p>只读无敏感面（源名非凭证），无需鉴权——与 MCP 端点同容器同端口（8085）。
 *
 * @since v1.0.0
 */
@RestController
public class SourceCatalogController {
    private final SearchRouter router;

    public SourceCatalogController(SearchRouter router) {
        this.router = router;
    }

    /**
     * 执行 sources 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @GetMapping("/sources")
    public Map<String, Object> sources() {
        Map<String, Object> out = new LinkedHashMap<>();
        // 条目形态 {name, domains}：domains=true 该源支持事前定向（编排页下拉标注「支持事前定向」）
        List<Map<String, Object>> providers = router.getProviders().entrySet().stream()
                .map(e -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("name", e.getKey());
                    p.put("domains", e.getValue().supportsDomains());
                    return p;
                })
                .toList();
        out.put("providers", providers);
        out.put("default", router.getDefaultProvider());
        return out;
    }
}
