/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.designer;

import com.openjiuwen.swarm.server.designer.chat.DesignerChatService;
import com.openjiuwen.swarm.server.designer.execution.DesignerRunCoordinator;
import com.openjiuwen.swarm.server.designer.execution.NodeHandlerRegistry;
import com.openjiuwen.swarm.server.designer.handlers.DesignerHandlerFactory;
import com.openjiuwen.swarm.server.designer.media.DesignerFfmpeg;
import com.openjiuwen.swarm.server.designer.media.DesignerMediaPort;
import com.openjiuwen.swarm.server.designer.media.MiniMaxMediaConfig;
import com.openjiuwen.swarm.server.designer.media.MiniMaxMediaPort;
import com.openjiuwen.swarm.server.designer.rpc.DesignerRpcFacade;
import com.openjiuwen.swarm.server.designer.store.DesignerGraphStore;
import com.openjiuwen.swarm.server.designer.workspace.DesignerDefaultWorkspacePort;
import com.openjiuwen.swarm.server.designer.workspace.DesignerWorkspaceService;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.session.SessionStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.Map;

/**
 * Composes the core designer runtime with Swarm host ports.
 *
 * @since 2026-11-06
 */
@Configuration
public class DesignerServerConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DesignerServerConfiguration.class);

    /**
     * Create the designer graph store.
     *
     * @return graph store
     */
    @Bean
    public DesignerGraphStore designerGraphStore() {
        return new DesignerGraphStore(designerRoot());
    }

    /**
     * Create the designer workspace service.
     *
     * @param sessionStore Swarm session store
     * @param graphStore designer graph store
     * @return workspace service
     */
    @Bean
    public DesignerWorkspaceService designerWorkspaceService(SessionStore sessionStore,
            DesignerGraphStore graphStore) {
        return new DesignerWorkspaceService(graphStore,
                new SwarmDesignerSessionPort(sessionStore),
                new SwarmDesignerProjectPort(),
                new DesignerDefaultWorkspacePort(designerRoot()));
    }

    /**
     * Create the ffmpeg wrapper.
     *
     * @return ffmpeg wrapper
     */
    @Bean
    public DesignerFfmpeg designerFfmpeg() {
        return new DesignerFfmpeg();
    }

    /**
     * Create the MiniMax media port.
     *
     * @param ffmpeg ffmpeg wrapper
     * @return media port
     */
    @Bean
    public DesignerMediaPort designerMediaPort(DesignerFfmpeg ffmpeg) {
        MiniMaxMediaConfig initial = minimaxConfig();
        LOG.info("Designer media config: configured={}, imageModel={}, videoModel={}, baseHost={}",
                initial.isConfigured(), initial.imageModel(), initial.videoModel(),
                host(initial.apiBase()));
        // Resolve per request so saving Agent settings takes effect without a restart.
        return new MiniMaxMediaPort(DesignerServerConfiguration::minimaxConfig, ffmpeg);
    }

    /**
     * Create the built-in handler registry.
     *
     * @param media media port
     * @param ffmpeg ffmpeg wrapper
     * @return handler registry
     */
    @Bean
    public NodeHandlerRegistry designerHandlers(DesignerMediaPort media, DesignerFfmpeg ffmpeg) {
        return new DesignerHandlerFactory().create(media, ffmpeg);
    }

    /**
     * Create the designer run coordinator.
     *
     * @param graphStore graph store
     * @param handlers handler registry
     * @param eventSink event sink
     * @return run coordinator
     */
    @Bean
    public DesignerRunCoordinator designerRunCoordinator(DesignerGraphStore graphStore,
            NodeHandlerRegistry handlers, SwarmDesignerEventSink eventSink) {
        return new DesignerRunCoordinator(graphStore, handlers, eventSink,
                new DesignerDefaultWorkspacePort(designerRoot()));
    }

    /**
     * Create the transport-neutral designer RPC facade.
     *
     * @param workspaceService workspace service
     * @param coordinator run coordinator
     * @return designer facade
     */
    @Bean
    public DesignerRpcFacade designerRpcFacade(DesignerWorkspaceService workspaceService,
            DesignerRunCoordinator coordinator) {
        return new DesignerRpcFacade(workspaceService, coordinator);
    }

    /**
     * Create the designer leader chat service.
     *
     * @param workspaceService workspace service
     * @param coordinator run coordinator
     * @param eventSink event sink
     * @return chat service
     */
    @Bean
    public DesignerChatService designerChatService(DesignerWorkspaceService workspaceService,
            DesignerRunCoordinator coordinator, SwarmDesignerEventSink eventSink) {
        return new DesignerChatService(workspaceService, coordinator, eventSink,
                modelName -> new SwarmDesignerTextModel(modelName));
    }

    private static Path designerRoot() {
        return Paths.getAgentRootDir().resolve("designer");
    }

    private static MiniMaxMediaConfig minimaxConfig() {
        Map<String, Object> config = Config.getConfigRaw();
        String visualBase = firstNonBlank(env("VISUAL_GEN_API_BASE", ""),
                text(config.get("visual_gen_api_base")));
        String visualKey = firstNonBlank(env("VISUAL_GEN_API_KEY", ""),
                text(config.get("visual_gen_api_key")));
        String videoBase = firstNonBlank(env("VIDEO_GEN_API_BASE", ""),
                text(config.get("video_gen_api_base")));
        String videoKey = firstNonBlank(env("VIDEO_GEN_API_KEY", ""),
                text(config.get("video_gen_api_key")));
        String base = videoBase.isBlank() ? visualBase : videoBase;
        String key = videoKey.isBlank() ? visualKey : videoKey;
        String imageModel = firstNonBlank(env("VISUAL_GEN_MODEL_NAME", ""),
                text(config.get("visual_gen_model_name")));
        String videoModel = firstNonBlank(env("VIDEO_GEN_MODEL_NAME", ""),
                text(config.get("video_gen_model_name")));
        return new MiniMaxMediaConfig(base, key,
                imageModel.isBlank() ? "image-01" : imageModel,
                videoModel.isBlank() ? "MiniMax-H3" : videoModel, 120);
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String host(String url) {
        try {
            String host = java.net.URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }
}
