/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.designer;

import com.openjiuwen.swarm.server.designer.spi.DesignerSessionCreate;
import com.openjiuwen.swarm.server.designer.spi.DesignerSessionInfo;
import com.openjiuwen.swarm.server.designer.spi.DesignerSessionPort;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.common.session.SessionStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Swarm session-store adapter for the core designer workspace.
 *
 * @since 2026-11-06
 */
public final class SwarmDesignerSessionPort implements DesignerSessionPort {

    private static final String DESIGNER_MODE = "designer";
    private static final String DESIGN_WORK_MODE = "design";

    private final SessionStore sessions;

    /**
     * Create the adapter.
     *
     * @param sessions Swarm session store
     */
    public SwarmDesignerSessionPort(SessionStore sessions) {
        this.sessions = sessions;
    }

    @Override
    public DesignerSessionInfo createSession(DesignerSessionCreate request) {
        SessionCreateRequest createRequest = new SessionCreateRequest(
                "designer-" + UUID.randomUUID(),
                "web",
                "",
                request.title(),
                DESIGNER_MODE,
                DESIGN_WORK_MODE,
                request.modelName(),
                request.projectId(),
                request.projectDir());
        return toInfo(sessions.create(createRequest).metadata());
    }

    @Override
    public Optional<DesignerSessionInfo> findSession(String sessionId) {
        return sessions.get(sessionId).map(SwarmDesignerSessionPort::toInfo);
    }

    @Override
    public List<DesignerSessionInfo> listSessions(String projectId) {
        List<DesignerSessionInfo> result = new ArrayList<>();
        for (SessionMetadata metadata : sessions.listAll()) {
            if (DESIGN_WORK_MODE.equals(metadata.workMode())
                    && projectId.equals(metadata.projectId())) {
                result.add(toInfo(metadata));
            }
        }
        return result;
    }

    @Override
    public void updateSession(String sessionId, Map<String, Object> patch) {
        Object title = patch.get("title");
        if (title != null) {
            sessions.rename(sessionId, String.valueOf(title));
        }
        Object model = patch.get("model");
        if (model != null) {
            sessions.bindModel(sessionId, String.valueOf(model));
        }
    }

    @Override
    public void deleteSession(String sessionId) {
        sessions.delete(sessionId);
    }

    private static DesignerSessionInfo toInfo(SessionMetadata metadata) {
        return new DesignerSessionInfo(metadata.sessionId(), metadata.title(),
                metadata.projectId(), metadata.projectDir(), metadata.workMode(),
                metadata.model(), null);
    }
}
