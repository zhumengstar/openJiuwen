/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试用的 jiuwenbox 沙箱服务：按 jiuwenbox 的 HTTP 接口（建沙箱、执行、上传、下载、列目录）应答，
 * 文件存在内存里，和引擎本地文件系统完全分开——工具读写落到哪一边一查便知。
 *
 * <p>执行接口只认这几条命令：{@code mkdir -p -- 'dir'}、{@code rm -f -- 'file'}、{@code cat 'file'}、
 * {@code printf '%s' 'text' > 'file'}；工作目录不存在时按失败应答（真实沙箱同样会报错）。</p>
 *
 * @since 0.1.3
 */
public final class FakeJiuwenBox implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 沙箱里的文件：路径原文 → 内容。 */
    final Map<String, byte[]> files = new ConcurrentHashMap<>();

    /** 沙箱里的目录（路径原文）。 */
    final Set<String> dirs = ConcurrentHashMap.newKeySet();

    /** 上传次数（按路径）。 */
    final Map<String, AtomicInteger> uploads = new ConcurrentHashMap<>();

    /** 下载次数（按路径）。 */
    final Map<String, AtomicInteger> downloads = new ConcurrentHashMap<>();

    /** 执行过的命令。 */
    final List<String> commands = new ArrayList<>();

    private final HttpServer server;

    /**
     * 起一个测试沙箱服务（本机随机端口）。
     *
     * @throws IOException 端口绑定失败
     */
    public FakeJiuwenBox() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        dirs.add(norm("/"));
    }

    /**
     * 服务地址。
     *
     * @return http 地址
     */
    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /**
     * 指向本服务的 SANDBOX 执行通道（与引擎装配同样的卡形状）。core 按隔离键缓存沙箱端点，
     * 每次给不同的前缀，免得拿到别的用例（已关掉的）测试服务的地址。
     *
     * @param workDir 工作目录
     * @return 执行通道
     */
    public com.openjiuwen.core.sysop.SysOperation channel(final Path workDir) {
        var gateway = com.openjiuwen.core.sysop.config.SandboxGatewayConfig.builder().gatewayUrl(url())
                .isolation(com.openjiuwen.core.sysop.config.SandboxIsolationConfig.builder()
                        .prefix("da-test-" + java.util.UUID.randomUUID())
                        .containerScope(com.openjiuwen.core.sysop.config.ContainerScope.SESSION).build())
                .launcherConfig(com.openjiuwen.core.sysop.config.SandboxLauncherConfig.builder()
                        .launcherType("pre_deploy").sandboxType("jiuwenbox").baseUrl(url()).build())
                .build();
        return new com.openjiuwen.core.sysop.SysOperation(com.openjiuwen.core.sysop.SysOperationCard.builder()
                .id("da-test-sandbox").name("da-test-sandbox")
                .mode(com.openjiuwen.core.sysop.OperationMode.SANDBOX)
                .workConfig(com.openjiuwen.core.sysop.config.LocalWorkConfig.builder()
                        .workDir(workDir.toString()).build())
                .gatewayConfig(gateway).build());
    }

    /**
     * 往沙箱里直接放一个文件（模拟沙箱里的命令写出来的文件）。
     *
     * @param path 路径
     * @param content 内容
     */
    public void put(final Path path, final String content) {
        String key = norm(path.toString());
        files.put(key, content.getBytes(StandardCharsets.UTF_8));
        addParents(key);
    }

    /**
     * 读沙箱里的文件。
     *
     * @param path 路径
     * @return 内容（不存在为空）
     */
    public java.util.Optional<String> text(final Path path) {
        return java.util.Optional.ofNullable(files.get(norm(path.toString())))
                .map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * 某个路径被下载过几次。
     *
     * @param path 路径
     * @return 下载次数
     */
    public int downloadCount(final Path path) {
        AtomicInteger count = downloads.get(norm(path.toString()));
        return count == null ? 0 : count.get();
    }

    private void handle(final HttpExchange exchange) throws IOException {
        try (exchange) {
            URI uri = exchange.getRequestURI();
            String path = uri.getPath();
            Map<String, List<String>> query = query(uri.getRawQuery());
            String method = exchange.getRequestMethod();
            if ("POST".equals(method) && "/api/v1/sandboxes".equals(path)) {
                reply(exchange, 200, Map.of("id", "sb-test"));
            } else if ("/api/v1/timeout".equals(path) || "DELETE".equals(method)) {
                reply(exchange, 200, Map.of());
            } else if (path.endsWith("/exec")) {
                Map<String, Object> body = JSON.readValue(exchange.getRequestBody().readAllBytes(),
                        new TypeReference<Map<String, Object>>() {
                        });
                reply(exchange, 200, exec(body));
            } else if (path.endsWith("/upload")) {
                String target = norm(first(query, "sandbox_path"));
                files.put(target, multipartFile(exchange));
                uploads.computeIfAbsent(target, key -> new AtomicInteger()).incrementAndGet();
                addParents(target);
                reply(exchange, 200, Map.of("path", target));
            } else if (path.endsWith("/download")) {
                String source = norm(first(query, "sandbox_path"));
                downloads.computeIfAbsent(source, key -> new AtomicInteger()).incrementAndGet();
                byte[] bytes = files.get(source);
                if (bytes == null) {
                    reply(exchange, 404, Map.of("detail", "file not found"));
                } else {
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bytes);
                    }
                }
            } else if (path.endsWith("/files")) {
                listing(exchange, query);
            } else {
                reply(exchange, 200, Map.of("items", List.of()));
            }
        }
    }

    private void listing(final HttpExchange exchange, final Map<String, List<String>> query) throws IOException {
        String dir = norm(first(query, "sandbox_path"));
        if (!dirs.contains(dir)) {
            reply(exchange, 404, Map.of("detail", "path not found"));
            return;
        }
        boolean isRecursive = "true".equals(first(query, "recursive"));
        boolean isIncludeFiles = !"false".equals(first(query, "include_files"));
        boolean isIncludeDirs = "true".equals(first(query, "include_dirs"));
        List<Map<String, Object>> items = new ArrayList<>();
        if (isIncludeFiles) {
            files.forEach((name, bytes) -> {
                if (isUnder(name, dir, isRecursive)) {
                    items.add(item(name, bytes.length, false));
                }
            });
        }
        if (isIncludeDirs) {
            for (String name : dirs) {
                if (!name.equals(dir) && isUnder(name, dir, isRecursive)) {
                    items.add(item(name, 0, true));
                }
            }
        }
        reply(exchange, 200, Map.of("items", items));
    }

    private static boolean isUnder(final String name, final String dir, final boolean isRecursive) {
        String prefix = dir.endsWith("/") ? dir : dir + "/";
        if (!name.startsWith(prefix)) {
            return false;
        }
        return isRecursive || !name.substring(prefix.length()).contains("/");
    }

    private static Map<String, Object> item(final String name, final long size, final boolean isDir) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name.substring(name.lastIndexOf('/') + 1));
        item.put("path", toNative(name));
        item.put("size", size);
        item.put("is_dir", isDir);
        item.put("type", isDir ? "directory" : "file");
        item.put("modified_time", "2026-10-28T00:00:00");
        return item;
    }

    private Map<String, Object> exec(final Map<String, Object> body) {
        List<?> command = body.get("command") instanceof List<?> list ? list : List.of();
        String script = command.isEmpty() ? "" : String.valueOf(command.get(command.size() - 1));
        String workdir = body.get("workdir") == null ? "/" : norm(String.valueOf(body.get("workdir")));
        synchronized (commands) {
            commands.add(script);
        }
        if (!dirs.contains(workdir)) {
            return result("", "cannot change to directory " + workdir, 1);
        }
        List<String> words = words(script);
        if (words.size() >= 2 && "mkdir".equals(words.get(0))) {
            String dir = norm(words.get(words.size() - 1));
            dirs.add(dir);
            addParents(dir + "/x");
            return result("", "", 0);
        }
        if (words.size() >= 2 && "rm".equals(words.get(0))) {
            files.remove(resolve(workdir, words.get(words.size() - 1)));
            return result("", "", 0);
        }
        if (words.size() == 2 && "cat".equals(words.get(0))) {
            byte[] bytes = files.get(resolve(workdir, words.get(1)));
            return bytes == null ? result("", "cat: " + words.get(1) + ": No such file or directory", 1)
                    : result(new String(bytes, StandardCharsets.UTF_8), "", 0);
        }
        if (words.size() == 5 && "printf".equals(words.get(0)) && ">".equals(words.get(3))) {
            String target = resolve(workdir, words.get(4));
            files.put(target, words.get(2).getBytes(StandardCharsets.UTF_8));
            addParents(target);
            return result("", "", 0);
        }
        return result("", "unsupported command in test sandbox: " + script, 127);
    }

    private static Map<String, Object> result(final String stdout, final String stderr, final int exitCode) {
        return Map.of("stdout", stdout, "stderr", stderr, "exit_code", exitCode);
    }

    private static String resolve(final String workdir, final String path) {
        String normalized = norm(path);
        boolean isAbsolute = normalized.startsWith("/") || normalized.matches("^[A-Za-z]:/.*");
        return isAbsolute ? normalized : norm(workdir + "/" + normalized);
    }

    // 单引号按 shell 规则去掉（含 '\'' 写法），空白分词
    private static List<String> words(final String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean isQuoted = false;
        boolean hasWord = false;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            if (c == '\'') {
                isQuoted = !isQuoted;
                hasWord = true;
            } else if (c == '\\' && !isQuoted && i + 1 < script.length()) {
                current.append(script.charAt(++i));
                hasWord = true;
            } else if (Character.isWhitespace(c) && !isQuoted) {
                if (hasWord) {
                    out.add(current.toString());
                    current.setLength(0);
                    hasWord = false;
                }
            } else {
                current.append(c);
                hasWord = true;
            }
        }
        if (hasWord) {
            out.add(current.toString());
        }
        out.removeIf("--"::equals);
        out.removeIf("-p"::equals);
        out.removeIf("-f"::equals);
        return out;
    }

    private void addParents(final String file) {
        int slash = file.lastIndexOf('/');
        while (slash > 0) {
            String parent = file.substring(0, slash);
            dirs.add(parent.endsWith(":") ? parent + "/" : parent);
            slash = parent.lastIndexOf('/');
        }
    }

    // 路径统一成正斜杠存（Windows 测试路径也一样），应答时还原成本机写法
    private static String norm(final String path) {
        String unified = path.replace('\\', '/');
        while (unified.length() > 1 && unified.endsWith("/") && !unified.endsWith(":/")) {
            unified = unified.substring(0, unified.length() - 1);
        }
        return unified;
    }

    private static String toNative(final String path) {
        return Path.of(path).toString();
    }

    private static byte[] multipartFile(final HttpExchange exchange) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        String boundary = "--" + type.substring(type.indexOf("boundary=") + "boundary=".length());
        byte[] body = exchange.getRequestBody().readAllBytes();
        int start = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), 0) + 4;
        int end = indexOf(body, ("\r\n" + boundary).getBytes(StandardCharsets.ISO_8859_1), start);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(body, start, end - start);
        return out.toByteArray();
    }

    private static int indexOf(final byte[] data, final byte[] pattern, final int from) {
        for (int i = from; i <= data.length - pattern.length; i++) {
            boolean isMatch = true;
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    isMatch = false;
                    break;
                }
            }
            if (isMatch) {
                return i;
            }
        }
        return -1;
    }

    private static Map<String, List<String>> query(final String raw) {
        Map<String, List<String>> out = new HashMap<>();
        if (raw == null) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        }
        return out;
    }

    private static String first(final Map<String, List<String>> query, final String key) {
        List<String> values = query.get(key);
        return values == null || values.isEmpty() ? "" : values.get(0);
    }

    private static void reply(final HttpExchange exchange, final int status, final Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
