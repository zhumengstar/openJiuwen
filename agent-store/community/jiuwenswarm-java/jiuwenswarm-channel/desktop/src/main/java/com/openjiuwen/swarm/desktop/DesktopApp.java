/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.desktop;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import com.openjiuwen.swarm.common.BuildConfig;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.Scene;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;

/**
 * JavaFX Application that hosts the web frontend in a native {@link WebView}.
 *
 * <p>This is the Java counterpart to Python's {@code pywebview} window: it opens
 * an OS-native window containing a Chromium-grade WebView and loads the
 * frontend URL. The backend processes (AgentServer + Gateway) are started
 * before this Application launches; their lifecycle is managed by
 * {@link BackendProcessManager}, which is shutdown when the window closes.
 *
 * <p>The frontend URL is passed via JavaFX named parameters
 * ({@code --url=...}) so that {@link DesktopLauncher} can decide whether to
 * point at the Vite dev server (dev mode) or the gateway's static file
 * server (packaged mode).
 *
 * @since 0.2.5
 */
public final class DesktopApp extends Application {

    /** Default window dimensions (aligned with the Python desktop shell). */
    private static final double DEFAULT_WIDTH = 1440.0;
    private static final double DEFAULT_HEIGHT = 960.0;

    /** Minimum window dimensions. */
    private static final double MIN_WIDTH = 1100.0;
    private static final double MIN_HEIGHT = 720.0;

    /** Named parameter key carrying the frontend URL. */
    public static final String PARAM_URL = "url";

    /** Holds the process manager instance so the app can shut it down on exit. */
    private static final AtomicReference<BackendProcessManager> PROCESS_MANAGER =
            new AtomicReference<>();

    private WebView webView;
    private WebEngine webEngine;

    /**
     * Attach a {@link BackendProcessManager} before launching the JavaFX Application.
     *
     * <p>This must be called from the launcher thread before
     * {@link Application#launch} so that the JavaFX thread can access it
     * for shutdown.
     *
     * @param manager the process manager whose {@link BackendProcessManager#shutdown()}
     *               will be called when the window closes
     */
    public static void bindProcessManager(BackendProcessManager manager) {
        PROCESS_MANAGER.set(manager);
    }

    @Override
    public void start(Stage primaryStage) {
        String url = resolveFrontendUrl();

        webView = new WebView();
        webEngine = webView.getEngine();
        webEngine.setJavaScriptEnabled(true);
        // Explicit persistent storage dir. Without it the WebView's local
        // storage database can fail to open in packaged environments and
        // window.localStorage becomes null (frontend crashes on first access).
        File userDataDir = resolveUserDataDir();
        webEngine.setUserDataDirectory(userDataDir);

        // Log load progress and failures to stderr so they surface in dev.
        webEngine.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if (state == Worker.State.FAILED) {
                Throwable ex = webEngine.getLoadWorker().getException();
                System.err.println("[desktop] WebView load FAILED: "
                        + (ex != null ? ex.getMessage() : "(no exception)"));
            } else if (state == Worker.State.SUCCEEDED) {
                System.out.println("[desktop] WebView loaded: " + url);
                checkLocalStorage();
            }
        });

        Scene scene = new Scene(webView, DEFAULT_WIDTH, DEFAULT_HEIGHT);
        primaryStage.setScene(scene);
        primaryStage.setTitle(BuildConfig.DISPLAY_NAME + " " + BuildConfig.VERSION);
        primaryStage.setMinWidth(MIN_WIDTH);
        primaryStage.setMinHeight(MIN_HEIGHT);
        primaryStage.setOnCloseRequest(this::onCloseRequest);

        // Load after show so the WebView has a surface; avoids a blank frame.
        primaryStage.show();
        webEngine.load(url);
    }

    @Override
    public void stop() {
        BackendProcessManager manager = PROCESS_MANAGER.getAndSet(null);
        if (manager != null) {
            manager.shutdown();
        }
    }

    private String resolveFrontendUrl() {
        String url = getParameters().getNamed().get(PARAM_URL);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                    "Missing required JavaFX parameter --url=<frontend URL>");
        }
        return url;
    }

    /**
     * Resolve the WebView persistent storage directory under the product
     * workspace ({code ~/.jiuwenswarm-java/webengine}).
     */
    private static File resolveUserDataDir() {
        try {
            String dataDir = System.getenv("JIUWENSWARM_JAVA_DATA_DIR");
            Path dir;
            if (dataDir != null && !dataDir.isBlank()) {
                dir = Path.of(dataDir, "webengine");
            } else {
                dir = Path.of(System.getProperty("user.home"),
                        ".jiuwenswarm-java", "webengine");
            }
            Files.createDirectories(dir);
            return dir.toFile();
        } catch (Exception e) {
            System.err.println("[desktop] Cannot create webengine storage dir: "
                    + e.getMessage() + " (falling back to default)");
            return null;
        }
    }

    /**
     * Self-check localStorage availability right after page load; log loudly
     * so a null localStorage (frontend crash) is diagnosable from the log.
     */
    private void checkLocalStorage() {
        try {
            Object ok = webEngine.executeScript(
                    "try { localStorage.setItem('__probe','1'); 'OK' } catch(e) { 'NULL:'+e.message }");
            System.out.println("[desktop] localStorage check: " + ok);
        } catch (Exception e) {
            System.err.println("[desktop] localStorage probe failed: " + e.getMessage());
        }
    }

    private void onCloseRequest(WindowEvent event) {
        // Ensure backend processes are torn down before JavaFX exits.
        BackendProcessManager manager = PROCESS_MANAGER.get();
        if (manager != null) {
            manager.shutdown();
        }
        // Let JavaFX shutdown proceed; stop() will also fire.
        Platform.exit();
    }
}
