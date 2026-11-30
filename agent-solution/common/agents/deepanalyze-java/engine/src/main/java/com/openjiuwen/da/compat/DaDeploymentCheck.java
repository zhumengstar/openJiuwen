/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.da.toolcontext.DaHttpClients;
import com.openjiuwen.da.toolcontext.DaServiceTools;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

/**
 * 部署接线自检：服务化工具的地址、引擎与 TS 后端是否共用同一个数据目录。
 *
 * <p>两类接线漏了都不会让引擎起不来：没配工具组服务 / 知识服务地址时模型少了 22 个工具，
 * 工作区或数据目录与 TS 后端不是同一份时 push_file 的下载链接、会话附件对不上。结果只进
 * {@code /ready} 明细并在启动时告警，不参与就绪判定（取值里没有 {@code down}）。服务化工具服务的探活不在请求线程里做，
 * 由 {@link DaToolServiceProbes} 在单独的线程里刷新、缓存。</p>
 *
 * @since 0.1.3
 */
final class DaDeploymentCheck {
    /** 地址为空、服务没挂载。 */
    static final String NOT_CONFIGURED = "not_configured";

    /** 配了地址但探活不通（服务没起、网络没接上、名字解析不了）。 */
    static final String UNREACHABLE = "unreachable";

    /** 配了地址，引擎启动后还没探过。 */
    static final String PROBING = "probing";

    /** 配了目录但不存在。 */
    static final String MISSING = "missing";

    /** 工作区不是数据目录下的 sessions：与 TS 后端（DATA_DIR/sessions）对不上。 */
    static final String MISMATCH = "mismatch";

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(1);

    private DaDeploymentCheck() {
    }

    /**
     * 各服务化工具服务的状态：没配地址为 not_configured，配了地址的由 stateOfUrl 给出。
     *
     * @param services 服务清单（deepanalyze.tool-services）
     * @param stateOfUrl 配了地址时的状态（入参为服务根地址），如 {@link #probedState}、恒为 {@link #PROBING}
     * @return 服务名 → 状态
     */
    static Map<String, String> toolServices(List<McpServerConfig> services, Function<String, String> stateOfUrl) {
        Map<String, String> states = new LinkedHashMap<>();
        for (McpServerConfig service : services == null ? List.<McpServerConfig>of() : services) {
            Map<String, Object> params = service.getParams();
            Object baseUrl = params == null ? null : params.get(DaServiceTools.PARAM_BASE_URL);
            String url = baseUrl == null ? "" : String.valueOf(baseUrl).trim();
            String state = NOT_CONFIGURED;
            if (!url.isEmpty()) {
                state = stateOfUrl.apply(url);
            }
            states.put(service.getServerName(), state);
        }
        return states;
    }

    /**
     * 工作区与数据目录：工作区要等于数据目录下的 sessions（TS 后端 DATA_DIR/sessions），两者都要存在。
     *
     * @param workspaceRoot 工作区基础根（deepanalyze.workspace.root）
     * @param mediaDir 数据目录（deepanalyze.data.media-dir）
     * @return up / not_configured / missing / mismatch
     */
    static String dataDir(String workspaceRoot, String mediaDir) {
        if (isBlank(workspaceRoot) || isBlank(mediaDir)) {
            return NOT_CONFIGURED;
        }
        Path workspace = Path.of(workspaceRoot.trim()).toAbsolutePath().normalize();
        Path data = Path.of(mediaDir.trim()).toAbsolutePath().normalize();
        if (!Files.isDirectory(data)) {
            return MISSING;
        }
        return workspace.equals(data.resolve("sessions")) ? "up" : MISMATCH;
    }

    /**
     * 探活后的状态：{@link #probeHealthz} 通为 up，否则 unreachable。
     *
     * @param baseUrl 服务根地址
     * @return up / unreachable
     */
    static String probedState(String baseUrl) {
        return probeHealthz(baseUrl) ? "up" : UNREACHABLE;
    }

    /**
     * 探活：{@code GET {baseUrl}/healthz}，1 秒超时，2xx 为通。与服务化工具调用用同一个 HttpClient（同样的代理设置），
     * 探得通才说明工具调得通。只在探活线程里调用（见 {@link DaToolServiceProbes}）。
     *
     * @param baseUrl 服务根地址
     * @return 是否通
     * @throws CancellationException 探活线程被中断（引擎关停）：本轮刷新到此为止，不再探后面的服务
     */
    static boolean probeHealthz(String baseUrl) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/healthz")).timeout(PROBE_TIMEOUT)
                    .GET().build();
            int status = DaHttpClients.shared().send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            return status >= 200 && status < 300;
        } catch (IOException | IllegalArgumentException ex) {
            return false;
        } catch (InterruptedException ex) {
            CancellationException cancelled = new CancellationException("tool service probe interrupted");
            cancelled.initCause(ex);
            throw cancelled;
        }
    }

    /**
     * 状态对应的告警文字（启动时打），状态正常时为空。
     *
     * @param component 组件（服务名或 dataDir）
     * @param state 状态
     * @return 告警文字
     */
    static String advice(String component, String state) {
        return switch (state) {
            case NOT_CONFIGURED -> notConfiguredAdvice(component);
            case UNREACHABLE -> "tool service " + component + " is configured but /healthz is unreachable "
                    + "(service down, or the engine is not on its network, e.g. da-platform-shared)";
            case MISSING -> "DA_DATA_DIR does not exist in the engine container: mount the volume shared with the "
                    + "TS backend";
            case MISMATCH -> "DA_WORKSPACE_ROOT is not DA_DATA_DIR/sessions: push_file downloads will not match the "
                    + "TS backend's DATA_DIR/sessions";
            default -> "";
        };
    }

    private static String notConfiguredAdvice(String component) {
        if ("dataDir".equals(component)) {
            return "DA_WORKSPACE_ROOT / DA_DATA_DIR not set: push_file downloads and chat attachments will not "
                    + "line up with the TS backend (use its DATA_DIR/sessions and DATA_DIR on the shared volume)";
        }
        if ("sandbox".equals(component)) {
            return "the sandbox is enabled but JIUWENBOX_URL is not set: file and command tools are not executed "
                    + "(set JIUWENBOX_URL, or turn the sandbox off with "
                    + "OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED=false)";
        }
        return "tool service " + component + " has no address, its tools are not mounted";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
