/* Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved. */
package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.project.ProjectStore;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.common.trajectory.TrajectoryPaths;
import com.openjiuwen.swarm.common.trajectory.TrajectoryReader;
import com.openjiuwen.swarm.common.trajectory.TrajectorySettings;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Loopback WebUI HTTP contracts; never lets Vite access the host filesystem. */
final class WebUiHttpHandler extends Handler.Abstract {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final String TRAJECTORY_PREFIX = "/api/trajectory/sessions/";
    /**
     * Raw-file limit matches the chat media persistence cap (10 MB per image,
     * see {@code MediaAttachments}) so persisted images can still be re-fetched
     * for history rendering.
     */
    private static final int RAW_FILE_MAX_BYTES = 10 * 1024 * 1024;
    private static final int MEDIA_MAX_BYTES = 128 * 1024 * 1024;
    private final ProjectStore projects;
    private final SessionStore sessions;
    private final java.util.function.Supplier<TrajectorySettings> trajectorySettings;

    WebUiHttpHandler(ProjectStore projects, SessionStore sessions) {
        this(projects, sessions, null);
    }

    WebUiHttpHandler(ProjectStore projects, SessionStore sessions,
                     java.util.function.Supplier<TrajectorySettings> trajectorySettings) {
        this.projects = projects;
        this.sessions = sessions;
        this.trajectorySettings = trajectorySettings;
    }

    @Override
    public boolean handle(Request request, Response response, Callback callback) throws Exception {
        String endpoint = request.getHttpURI().getPath();
        if (!endpoint.startsWith("/api/") && !endpoint.startsWith("/file-api/")) return false;
        response.getHeaders().put("Cache-Control", "no-store");
        response.getHeaders().put("X-Content-Type-Options", "nosniff");
        // The current Web channel is a local-user service, not an Internet file server.
        String origin = request.getHeaders().get("Origin");
        String host = request.getHttpURI().getHost();
        if (host == null) host = request.getHeaders().get("Host");
        String originHost = null;
        if (origin != null) {
            try {
                originHost = URI.create(origin).getHost();
            } catch (IllegalArgumentException malformed) {
                return json(response, callback, 403, Map.of("error", "FORBIDDEN_ORIGIN"));
            }
        }
        if (!loopbackAuthority(host) || (origin != null && !loopbackAuthority(originHost))) {
            return json(response, callback, 403, Map.of("error", "FORBIDDEN_ORIGIN"));
        }
        if (endpoint.startsWith("/api/")) {
            if (!"GET".equals(request.getMethod())) return json(response, callback, 405, Map.of("error", "METHOD_NOT_ALLOWED"));
            return switch (endpoint) {
                case "/api/capabilities" -> json(response, callback, 200, Map.of(
                        "api_version", 1, "backend", "java", "frontend_version", "v0.2.7",
                        "modes", List.of("agent", "team", "team.design", "designer"),
                        "work_modes", List.of("work", "code", "design"),
                        "features", Map.of("server_directory_picker", projects != null, "git", projects != null,
                                "files", projects != null, "model_configuration", true, "team_snapshot", true,
                                "designer", true,
                                "account_login", false, "application_plugins", false, "symphony", false)));
                case "/api/v1/auth/status" -> json(response, callback, 200,
                        Map.of("enabled", false, "islogin", false, "state", "off", "supported", false));
                case "/api/application-plugins" -> json(response, callback, 200,
                        Map.of("api_version", 1, "plugins", List.of()));
                default -> endpoint.startsWith(TRAJECTORY_PREFIX)
                        ? trajectory(request, response, callback, endpoint)
                        : json(response, callback, 501, Map.of("error", "UNSUPPORTED"));
            };
        }
        try {
            Map<String, String> query = query(request.getHttpURI().getQuery());
            if ("/file-api/list-files".equals(endpoint) && "GET".equals(request.getMethod())) {
                Path directory = resolve(query.get("dir"));
                try (var children = Files.list(directory)) {
                    List<Map<String, Object>> entries = new ArrayList<>();
                    for (Path child : children.sorted().limit(2000).toList()) {
                        if (Files.isSymbolicLink(child) || restricted(child)) continue;
                        entries.add(Map.of("name", child.getFileName().toString(), "path", child.toString(),
                                "isDirectory", Files.isDirectory(child), "isMarkdown", child.toString().endsWith(".md")));
                    }
                    return json(response, callback, 200, Map.of("files", entries));
                }
            }
            if ("/file-api/media".equals(endpoint)
                    && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))) {
                return media(request, response, callback, query);
            }
            if (Set.of("/file-api/file-content", "/file-api/raw-file", "/file-api/download").contains(endpoint)
                    && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))) {
                Path file = resolve(query.get("path"));
                if (query.containsKey("session_id")) {
                    requireSessionFile(query.get("session_id"), file);
                }
                boolean rawFile = endpoint.endsWith("raw-file");
                int maxBytes = rawFile ? RAW_FILE_MAX_BYTES : MAX_BYTES;
                byte[] bytes;
                try (InputStream stream = Files.newInputStream(file)) { bytes = stream.readNBytes(maxBytes + 1); }
                if (bytes.length > maxBytes) return json(response, callback, 413, Map.of("error", "FILE_TOO_LARGE"));
                // Do not render active HTML/SVG from a project in the Gateway origin.
                response.getHeaders().put("Content-Security-Policy", "sandbox; default-src 'none'");
                String inlineImageMime = rawFile ? inlineImageMime(file) : null;
                response.getHeaders().put("Content-Type", endpoint.endsWith("file-content")
                        ? "text/plain; charset=utf-8"
                        : inlineImageMime != null ? inlineImageMime : "application/octet-stream");
                response.getHeaders().put("X-Original-Encoding", "utf-8");
                if (inlineImageMime == null) {
                    response.getHeaders().put("Content-Disposition", "attachment; filename*=UTF-8''"
                            + URLEncoder.encode(file.getFileName().toString(), StandardCharsets.UTF_8)
                                    .replace("+", "%20"));
                }
                response.getHeaders().put("Content-Length", String.valueOf(bytes.length));
                response.write(true, "HEAD".equals(request.getMethod()) ? null : ByteBuffer.wrap(bytes), callback);
                return true;
            }
            if ("/file-api/file-content".equals(endpoint) && "POST".equals(request.getMethod())) {
                if (origin == null || !String.valueOf(request.getHeaders().get("Content-Type")).startsWith("application/json")) {
                    return json(response, callback, 403, Map.of("error", "JSON_ORIGIN_REQUIRED"));
                }
                byte[] body;
                try (InputStream stream = Content.Source.asInputStream(request)) { body = stream.readNBytes(MAX_BYTES + 1); }
                if (body.length > MAX_BYTES) return json(response, callback, 413, Map.of("error", "FILE_TOO_LARGE"));
                Map<String, Object> input = Json.MAPPER.readValue(body, Json.MAP_TYPE);
                Path file = resolve(String.valueOf(input.get("path")));
                if (!file.toString().endsWith(".md") || !(input.get("content") instanceof String content)) {
                    return json(response, callback, 400, Map.of("error", "MARKDOWN_CONTENT_REQUIRED"));
                }
                Path temporary = Files.createTempFile(file.getParent(), ".webui-", ".tmp");
                try {
                    Files.writeString(temporary, content, StandardCharsets.UTF_8);
                    resolve(file.toString());
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(temporary); }
                return json(response, callback, 200, Map.of("ok", true));
            }
            return json(response, callback, 501, Map.of("error", "UNSUPPORTED"));
        } catch (java.nio.file.NoSuchFileException error) {
            return json(response, callback, 404, Map.of("error", "NOT_FOUND"));
        } catch (IllegalArgumentException | SecurityException error) {
            return json(response, callback, 403, Map.of("error", "FORBIDDEN_PATH"));
        } catch (IOException error) {
            return json(response, callback, 500, Map.of("error", "FILE_IO_ERROR"));
        }
    }

    private void requireSessionFile(String sessionId, Path file) throws IOException {
        if (sessions == null || sessionId == null || sessionId.isBlank()) {
            throw new SecurityException("session required");
        }
        var session = sessions.get(sessionId).orElseThrow(() -> new SecurityException("unknown session"));
        // Session uploads live under the agent root rather than the project, so a
        // session without a bound project still owns its persisted chat images.
        Path root = session.projectDir().isBlank() ? Paths.getAgentRootDir() : Path.of(session.projectDir());
        if (!file.startsWith(root.toRealPath())) {
            throw new SecurityException("file belongs to another project");
        }
    }

    /**
     * Serve the {@code /api/trajectory/sessions/{id}/...} read-only contract.
     *
     * <p>Data lives in the per-session SQLite files the AgentServer writes
     * under the shared data directory; this Gateway handler only reads them.
     * Mirrors the Python {@code TrajectoryHttpService} route table.</p>
     *
     * @param request the HTTP request
     * @param response the HTTP response
     * @param callback the Jetty callback
     * @param endpoint full request path
     * @return true when the request was handled
     */
    private boolean trajectory(Request request, Response response, Callback callback,
                               String endpoint) {
        TrajectorySettings settings = trajectorySettings != null
                ? trajectorySettings.get() : settingsFromConfig();
        if (settings == null || !settings.enabled()) {
            return json(response, callback, 503,
                    Map.of("error", "Trajectory observability is not enabled.",
                            "code", "TRAJECTORY_DISABLED"));
        }
        String relative = endpoint.substring(TRAJECTORY_PREFIX.length());
        List<String> segments = new ArrayList<>(List.of(relative.split("/")));
        if (segments.isEmpty() || segments.get(0).isBlank()) {
            return json(response, callback, 400, Map.of("error", "BAD_REQUEST"));
        }
        String sessionId = segments.remove(0);
        if (sessions != null && sessions.get(sessionId).isEmpty()) {
            return json(response, callback, 404, Map.of("error", "NOT_FOUND"));
        }
        TrajectoryReader reader = new TrajectoryReader(
                TrajectoryPaths.databaseRoot(settings.dbPath()));
        Map<String, String> query = query(request.getHttpURI().getQuery());
        String rest = String.join("/", segments);
        return switch (rest) {
            case "subjects" -> json(response, callback, 200, reader.listSubjects(sessionId));
            case "usage" -> json(response, callback, 200, reader.usage(sessionId));
            case "stream-frames" -> json(response, callback, 200, reader.streamFrames(
                    sessionId, longOf(query.get("since_frame_seq")), intOf(query.get("limit"),
                            500)));
            case "sequences" -> json(response, callback, 200,
                    reader.resolveSequences(sessionId));
            case "archive" -> json(response, callback, 200,
                    reader.exportArchive(sessionId, query.getOrDefault("format", "addressed")));
            default -> {
                if (rest.startsWith("subjects/") && rest.endsWith("/records")) {
                    String subjectId = rest.substring("subjects/".length(),
                            rest.length() - "/records".length());
                    yield json(response, callback, 200, reader.subjectRecords(sessionId,
                            subjectId, longOf(query.get("since_revision")),
                            intOf(query.get("limit"), 1000), settings.detailMaxBytes()));
                }
                java.util.regex.Matcher raw = java.util.regex.Pattern
                        .compile("traces/([0-9a-f]{32})/spans/([0-9a-f]{16})/raw")
                        .matcher(rest);
                if (raw.matches()) {
                    yield rawRecord(response, callback, reader, sessionId,
                            raw.group(1), raw.group(2));
                }
                yield json(response, callback, 404, Map.of("error", "NOT_FOUND"));
            }
        };
    }

    private boolean rawRecord(Response response, Callback callback, TrajectoryReader reader,
                              String sessionId, String traceId, String spanId) {
        String raw = reader.rawRecord(sessionId, traceId, spanId);
        if (raw == null) {
            return json(response, callback, 404, Map.of("error", "NOT_FOUND"));
        }
        response.setStatus(200);
        response.getHeaders().put("Content-Type", "application/json; charset=utf-8");
        response.write(true, ByteBuffer.wrap(raw.getBytes(StandardCharsets.UTF_8)), callback);
        return true;
    }

    private static TrajectorySettings settingsFromConfig() {
        return TrajectorySettings.fromConfig(
                Config.getConfigRaw().get("trajectory_ui") instanceof Map<?, ?> block
                        ? asStringMap(block) : null);
    }

    private static Map<String, Object> asStringMap(Map<?, ?> block) {
        Map<String, Object> converted = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : block.entrySet()) {
            converted.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return converted;
    }

    private static long longOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static int intOf(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /**
     * Return the inline-renderable image MIME type for a raw-file response, or
     * {@code null} when the file must stay an octet-stream attachment.
     *
     * <p>SVG is deliberately excluded: it is active content and must never be
     * rendered from the Gateway origin even inside the sandbox CSP.
     *
     * @param file the requested file
     * @return an {@code image/*} MIME type for safe raster images, else {@code null}
     */
    private static String inlineImageMime(Path file) {
        String guessed = java.net.URLConnection.guessContentTypeFromName(
                file.getFileName().toString().toLowerCase(java.util.Locale.ROOT));
        if (guessed == null || !guessed.startsWith("image/") || guessed.contains("svg")) {
            return null;
        }
        return guessed;
    }

    private boolean media(Request request, Response response, Callback callback,
            Map<String, String> query) throws IOException {
        Path file = resolve(query.get("path"));
        if (query.containsKey("session_id")) {
            requireSessionFile(query.get("session_id"), file);
        }
        long size = Files.size(file);
        Range range = range(request.getHeaders().get("Range"), size);
        long length = range.end() - range.start() + 1L;
        if (length > MEDIA_MAX_BYTES) {
            return json(response, callback, 413, Map.of("error", "FILE_TOO_LARGE"));
        }
        byte[] bytes = new byte[(int) length];
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            int read = 0;
            while (read < bytes.length) {
                int count = channel.read(buffer, range.start() + read);
                if (count < 0) {
                    break;
                }
                read += count;
            }
        }
        response.getHeaders().put("Content-Security-Policy", "sandbox; default-src 'none'");
        response.getHeaders().put("Content-Type", mediaType(file));
        response.getHeaders().put("Accept-Ranges", "bytes");
        response.getHeaders().put("Content-Length", String.valueOf(bytes.length));
        response.getHeaders().put("Content-Disposition", "inline");
        if (range.partial()) {
            response.setStatus(206);
            response.getHeaders().put("Content-Range",
                    "bytes " + range.start() + "-" + range.end() + "/" + size);
        }
        response.write(true, "HEAD".equals(request.getMethod()) ? null : ByteBuffer.wrap(bytes), callback);
        return true;
    }

    private static Range range(String header, long size) {
        if (header == null || !header.startsWith("bytes=") || size <= 0) {
            return new Range(0L, Math.max(0L, size - 1L), false);
        }
        String value = header.substring("bytes=".length()).split(",", 2)[0].strip();
        String[] parts = value.split("-", 2);
        try {
            long start = parts[0].isBlank() ? 0L : Long.parseLong(parts[0]);
            long end = parts.length < 2 || parts[1].isBlank() ? size - 1L : Long.parseLong(parts[1]);
            start = Math.max(0L, Math.min(size - 1L, start));
            end = Math.min(size - 1L, Math.max(start, end));
            return new Range(start, end, true);
        } catch (NumberFormatException error) {
            return new Range(0L, Math.max(0L, size - 1L), false);
        }
    }

    private static String mediaType(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".mp4")) return "video/mp4";
        if (name.endsWith(".webm")) return "video/webm";
        if (name.endsWith(".mov")) return "video/quicktime";
        if (name.endsWith(".m4a") || name.endsWith(".aac")) return "audio/mp4";
        if (name.endsWith(".mp3")) return "audio/mpeg";
        if (name.endsWith(".wav")) return "audio/wav";
        if (name.endsWith(".ogg")) return "audio/ogg";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    private record Range(long start, long end, boolean partial) {
    }

    private Path resolve(String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("missing path");
        Path path = Path.of(raw);
        for (Path part : path) if ("..".equals(part.toString())) throw new SecurityException("parent traversal");
        path = (path.isAbsolute() ? path : Paths.getUserWorkspaceDir().resolve(path)).toAbsolutePath().normalize();
        if (restricted(path)) throw new SecurityException("private file");
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new SecurityException("symbolic link");
        }
        Path real = path.toRealPath();
        List<Path> roots = new ArrayList<>();
        // Mirrors Python 0.2.7 `_is_path_under_allowed_root`, whose workspace_root
        // is the agent root (`<data>/agent`) — covering `sessions/<id>/uploads`
        // persisted chat images in addition to the DeepAgent workspace.
        roots.add(Paths.getAgentRootDir());
        if (projects != null) projects.list(false).forEach(project -> roots.add(Path.of(project.projectDir())));
        if (sessions != null) sessions.listAll().stream().filter(session -> !session.projectDir().isBlank())
                .forEach(session -> roots.add(Path.of(session.projectDir())));
        for (Path root : roots) {
            if (Files.isDirectory(root) && real.startsWith(root.toRealPath())) return real;
        }
        throw new SecurityException("unbound workspace");
    }

    private static boolean restricted(Path path) {
        for (Path part : path) {
            String name = part.toString().toLowerCase(java.util.Locale.ROOT);
            if (name.equals(".git") || name.startsWith(".env") || name.equals(".ssh")
                    || name.endsWith(".pem") || name.endsWith(".key") || name.equals("apiconfig.json")) return true;
        }
        return false;
    }

    private static boolean loopbackAuthority(String host) {
        if (host == null) return false;
        return host.matches("(?:localhost|127\\.0\\.0\\.1|\\[::1\\])(?::[0-9]+)?");
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw != null) for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            result.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
        }
        return result;
    }

    private static boolean json(Response response, Callback callback, int status, Object value) {
        response.setStatus(status);
        response.getHeaders().put("Content-Type", "application/json; charset=utf-8");
        response.write(true, ByteBuffer.wrap(Json.stringify(value).getBytes(StandardCharsets.UTF_8)), callback);
        return true;
    }
}
