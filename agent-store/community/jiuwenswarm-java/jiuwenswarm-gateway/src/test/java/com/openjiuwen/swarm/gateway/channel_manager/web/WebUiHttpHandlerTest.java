package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.project.FileProjectStore;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;

class WebUiHttpHandlerTest {
    @TempDir Path temporary;

    @Test
    void downloadsHtmlWithHeadAndSessionIsolationAfterStoreReload() throws Exception {
        Path first = Files.createDirectory(temporary.resolve("first"));
        Path second = Files.createDirectory(temporary.resolve("second"));
        Path html = Files.writeString(first.resolve("小游戏 demo.html"), "<html>play</html>");
        Path other = Files.writeString(second.resolve("private.html"), "other project");
        var sessions = new com.openjiuwen.swarm.common.session.FileSessionStore(temporary.resolve("sessions"));
        String session = sessions.create(new com.openjiuwen.swarm.common.session.SessionCreateRequest(
                "first-token", "web", "local", "file", "agent", "code", "", "first", first.toString()))
                .metadata().sessionId();
        sessions.create(new com.openjiuwen.swarm.common.session.SessionCreateRequest(
                "second-token", "web", "local", "file", "agent", "code", "", "second", second.toString()));
        Server server = new Server();
        ServerConnector connector = new ServerConnector(server);
        connector.setHost("127.0.0.1");
        connector.setPort(0);
        server.addConnector(connector);
        server.setHandler(new WebUiHttpHandler(null,
                new com.openjiuwen.swarm.common.session.FileSessionStore(temporary.resolve("sessions"))));
        server.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + connector.getLocalPort()
                    + "/file-api/download?session_id=" + session + "&path=";
            var response = get(client, base + encode(html));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("<html>play</html>");
            assertThat(response.headers().firstValue("Content-Disposition").orElseThrow())
                    .startsWith("attachment; filename*=UTF-8''").contains("%20");
            assertThat(response.headers().firstValue("Content-Security-Policy").orElseThrow()).contains("sandbox");
            var head = client.send(HttpRequest.newBuilder(URI.create(base + encode(html)))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(head.statusCode()).isEqualTo(200);
            assertThat(head.body()).isEmpty();
            assertThat(head.headers().firstValue("Content-Length")).contains(String.valueOf(Files.size(html)));
            assertThat(get(client, base + encode(other)).statusCode()).isEqualTo(403);
            Files.delete(html);
            try {
                Files.createSymbolicLink(html, other);
            } catch (UnsupportedOperationException | FileSystemException e) {
                Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
            }
            assertThat(get(client, base + encode(html)).statusCode()).isEqualTo(403);
        } finally {
            server.stop();
        }
    }

    @Test
    void servesExplicitContractsAndRejectsUnboundSymlinkSecretAndCrossOriginPaths() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("project"));
        Files.writeString(workspace.resolve("note.md"), "original");
        Files.writeString(workspace.resolve(".env"), "SECRET=never-return");
        Path outside = temporary.resolve("private.md");
        Files.writeString(outside, "private");
        try {
            Files.createSymbolicLink(workspace.resolve("escape.md"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }
        FileProjectStore projects = new FileProjectStore(temporary.resolve("projects.json"), workspace);
        projects.createOrRestore("project", workspace.toString(), "work");
        Server server = new Server();
        ServerConnector connector = new ServerConnector(server);
        connector.setHost("127.0.0.1"); connector.setPort(0); server.addConnector(connector);
        server.setHandler(new WebUiHttpHandler(projects, null));
        server.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + connector.getLocalPort();
            assertThat(get(client, base + "/api/capabilities").body()).contains("\"backend\":\"java\"");
            assertThat(get(client, base + "/api/v1/auth/status").body()).contains("\"islogin\":false");
            assertThat(get(client, base + "/api/application-plugins").body()).contains("\"plugins\":[]");
            String fileApi = base + "/file-api/file-content?path=";
            assertThat(get(client, fileApi + encode(workspace.resolve("note.md"))).body()).isEqualTo("original");
            for (Path denied : new Path[]{outside, workspace.resolve("escape.md"), workspace.resolve(".env")}) {
                assertThat(get(client, fileApi + encode(denied)).statusCode()).isEqualTo(403);
            }
            assertThat(client.send(HttpRequest.newBuilder(URI.create(fileApi + encode(workspace.resolve("note.md"))))
                    .header("Origin", "https://attacker.invalid").build(), HttpResponse.BodyHandlers.ofString())
                    .statusCode()).isEqualTo(403);
            String body = com.openjiuwen.swarm.common.Json.stringify(java.util.Map.of(
                    "path", workspace.resolve("note.md").toString(), "content", "updated"));
            assertThat(client.send(HttpRequest.newBuilder(URI.create(base + "/file-api/file-content"))
                    .header("Origin", base).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
                    .statusCode()).isEqualTo(200);
            assertThat(Files.readString(workspace.resolve("note.md"))).isEqualTo("updated");
        } finally { server.stop(); }
    }

    @Test
    void rawFileServesPersistedImagesInlineWithinThePersistenceCap() throws Exception {
        Path uploads = Files.createDirectories(temporary.resolve("uploads"));
        byte[] image = new byte[5 * 1024 * 1024];
        java.util.Arrays.fill(image, (byte) 0x89);
        Path png = uploads.resolve("photo.png");
        Files.write(png, image);
        byte[] oversized = new byte[11 * 1024 * 1024];
        Path huge = uploads.resolve("huge.png");
        Files.write(huge, oversized);
        Path vector = uploads.resolve("vector.svg");
        Files.writeString(vector, "<svg xmlns='http://www.w3.org/2000/svg'/>");
        var sessions = new com.openjiuwen.swarm.common.session.FileSessionStore(temporary.resolve("sessions"));
        String session = sessions.create(new com.openjiuwen.swarm.common.session.SessionCreateRequest(
                "raw-token", "web", "local", "file", "agent", "code", "", "raw", uploads.toString()))
                .metadata().sessionId();
        Server server = new Server();
        ServerConnector connector = new ServerConnector(server);
        connector.setHost("127.0.0.1"); connector.setPort(0); server.addConnector(connector);
        server.setHandler(new WebUiHttpHandler(null, sessions));
        server.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + connector.getLocalPort()
                    + "/file-api/raw-file?session_id=" + session + "&path=";

            var response = get(client, base + encode(png));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).contains("image/png");
            assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
            assertThat(response.headers().firstValue("Content-Length"))
                    .contains(String.valueOf(Files.size(png)));
            byte[] rawBody = client.send(HttpRequest.newBuilder(URI.create(base + encode(png))).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).body();
            assertThat(rawBody).isEqualTo(image);

            assertThat(get(client, base + encode(huge)).statusCode()).isEqualTo(413);

            var svg = get(client, base + encode(vector));
            assertThat(svg.statusCode()).isEqualTo(200);
            assertThat(svg.headers().firstValue("Content-Type")).contains("application/octet-stream");
            assertThat(svg.headers().firstValue("Content-Disposition").orElseThrow())
                    .startsWith("attachment");
        } finally {
            server.stop();
        }
    }

    private static String encode(Path path) { return URLEncoder.encode(path.toString(), StandardCharsets.UTF_8); }

    @Test
    void rawFileServesSessionUploadsWithoutAProjectBinding() throws Exception {
        Path home = temporary.resolve("home");
        Path originalHome = com.openjiuwen.swarm.common.Paths.getUserHome();
        com.openjiuwen.swarm.common.Paths.setUserHome(home, false);
        Server server = new Server();
        ServerConnector connector = new ServerConnector(server);
        connector.setHost("127.0.0.1"); connector.setPort(0); server.addConnector(connector);
        try {
            Path dataRoot = home.resolve(".jiuwenswarm-java");
            Path agentRoot = dataRoot.resolve("agent");
            var sessions = new com.openjiuwen.swarm.common.session.FileSessionStore(agentRoot.resolve("sessions"));
            String session = sessions.create(new com.openjiuwen.swarm.common.session.SessionCreateRequest(
                    "upload-token", "web", "local", "chat", "agent", "work", "", "default", ""))
                    .metadata().sessionId();
            Path uploads = agentRoot.resolve("sessions").resolve(session).resolve("uploads");
            Files.createDirectories(uploads);
            byte[] image = {1, 2, 3, 4};
            Path png = uploads.resolve("image-5.png");
            Files.write(png, image);
            Path configDir = Files.createDirectories(dataRoot.resolve("config"));
            Path config = configDir.resolve("config.yaml");
            Files.writeString(config, "models: []");
            server.setHandler(new WebUiHttpHandler(null, sessions));
            server.start();
            try (HttpClient client = HttpClient.newHttpClient()) {
                String base = "http://127.0.0.1:" + connector.getLocalPort() + "/file-api/raw-file?path=";

                var response = get(client, base + encode(png));
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("Content-Type")).contains("image/png");
                assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();

                // The config tree (API keys) stays outside the allow-list even though
                // the session-boundary now covers the whole agent root.
                assertThat(get(client, base + encode(config)).statusCode()).isEqualTo(403);
            }
        } finally {
            server.stop();
            com.openjiuwen.swarm.common.Paths.setUserHome(originalHome, false);
        }
    }
    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
