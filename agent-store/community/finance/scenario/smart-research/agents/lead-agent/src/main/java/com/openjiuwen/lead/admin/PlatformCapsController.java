/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import com.openjiuwen.framework.citation.SourceAnnotationCaps;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 平台契约常量下发（账9 单源）——前端运行时对齐后端常量（老 bundle + 新 jar 防漂移）。
 * PUBLIC（JwtAuthFilter 白名单）：常量无敏感面，登录前即可拉取；前端 main.tsx 启动
 * fire-and-forget 拉取，经 setSourceAnnotationMax 改写注记匹配面。
 * 
 * <p><b>searchProviders（2026-09-22 编排页选源）</b>：聚合 示例检索服务 {@code GET /sources}
 * 路由表快照（已配 key 且启用的源），编排页「检索引擎」下拉据此渲染——新源按协议接入后
 * 自动出现，前端零写死。拉取失败/超时降级空列表（前端退化显示默认源，不阻塞 caps 下发）。
 * 
 * <p><b>候选 URL 列表（2026-10-20）</b>：{@code fin-mcp.sources-url} 支持逗号分隔多候选，
 * 按序试、首个 200 胜出。原默认值是**裸 docker 服务名** {@code __YOUR_BASE_URL__/sources}
 * ——只在「lead 也跑在容器里、与 示例检索服务 同网」时成立；灰度环境 lead 是**裸进程**
 * （宿主上以裸进程方式启动的 jar），该名字解析不了 → 静默降级空列表，
 * 编排页「检索引擎」下拉恒空。故默认改为「容器服务名 + 本机回环地址」两候选（两个占位符
 * 由部署方按实际地址替换）：容器态仍命中第一个（行为零变化），裸进程态落到本机回环候选。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/platform-caps")
public class PlatformCapsController {
    private static final Logger log = LoggerFactory.getLogger(PlatformCapsController.class);

    @Value("${fin-mcp.sources-url:__YOUR_BASE_URL__/sources,__YOUR_LOCAL_BASE_URL__/sources}")
    private String sourcesUrl;

    /**
     * 执行 caps 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @GetMapping
    public Map<String, Object> caps() {
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("sourceAnnotationMax", SourceAnnotationCaps.SOURCE_ANNOTATION_MAX);
        caps.put("searchProviders", fetchSearchProviders());
        return caps;
    }

    /**
     * 拉 示例检索服务 /sources（2s 超时，fail-soft 空列表——caps 下发不因源目录抖动失败）。
     *  条目形态 {name, domains}（domains=true 源支持事前定向），原样透传给前端下拉标注。
     *  {@link #sourcesUrl} 为逗号分隔候选，按序试、首个 200 胜出；全败才 warn + 空列表
     *  （原先只 debug，静默降级到编排页「检索引擎」恒空——2026-10-20 提为 warn）。 
     *
     * @return 返回处理结果。
     */
    private List<Map<String, Object>> fetchSearchProviders() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        List<String> candidates = new ArrayList<>();
        for (String c : sourcesUrl.split(",")) {
            String s = c.trim();
            if (!s.isEmpty()) {
                candidates.add(s);
            }
        }
        List<String> failures = new ArrayList<>();
        for (String candidate : candidates) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(candidate))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    failures.add(candidate + " -> HTTP " + resp.statusCode());
                    continue;
                }
                JsonNode providers = new ObjectMapper().readTree(resp.body()).path("providers");
                List<Map<String, Object>> out = new ArrayList<>();
                if (providers.isArray()) {
                    providers.forEach(n -> {
                        String name = n.path("name").asText("");
                        if (name.isBlank()) {
                            return;
                        }
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("name", name);
                        p.put("domains", n.path("domains").asBoolean(false));
                        out.add(p);
                    });
                }
                return out;
            } catch (InterruptedException e) {
                // 边界兜底：跨服务 /sources 调用被中断，停止后续候选（G.CON.10：不恢复中断位）
                failures.add(candidate + " -> interrupted");
                break;
            } catch (IOException | IllegalArgumentException e) {
                // 边界兜底：/sources HTTP 调用（IO，含 JSON 解析的 JsonProcessingException）、候选 URL 非法
                failures.add(candidate + " -> " + e.getMessage());
            }
        }
        log.warn("platform-caps: /sources all candidates failed ({}), searchProviders fallback is empty -- "
                + "orchestration page 'retrieval engine' will degrade to showing the default source",
                String.join("; ", failures));
        return List.of();
    }
}
