/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

import com.openjiuwen.agents.multimodal.desktop.DesktopConnector;
import com.openjiuwen.agents.multimodal.desktop.LocalRobotConnector;
import com.openjiuwen.agents.multimodal.documents.tools.DocumentEditTextTool;
import com.openjiuwen.agents.multimodal.documents.tools.DocumentInspectTool;
import com.openjiuwen.agents.multimodal.documents.tools.DocumentReadTool;
import com.openjiuwen.agents.multimodal.documents.tools.DocumentSearchTool;
import com.openjiuwen.agents.multimodal.documents.tools.PdfEditTool;
import com.openjiuwen.agents.multimodal.documents.tools.SheetEditTool;
import com.openjiuwen.agents.multimodal.tools.DesktopScreenshotTool;
import com.openjiuwen.agents.multimodal.tools.DocumentExtractTool;
import com.openjiuwen.agents.multimodal.tools.ImageCropTool;
import com.openjiuwen.agents.multimodal.tools.ImageObserveTool;
import com.openjiuwen.agents.multimodal.tools.ImageResizeTool;
import com.openjiuwen.agents.multimodal.tools.ImageRotateTool;
import com.openjiuwen.agents.multimodal.tools.VoteTool;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.tool.Tool;

import java.util.List;

/**
 * Factory assembling the multimodal observation tools on shared services.
 *
 * <p>All tools created from one {@link ObservationToolServices} bundle share the
 * same asset cache, so derived images of one tool are referenceable from another
 * via {@code asset:<id>} sources. For host registration prefer
 * {@link ObservationToolSuite#registerOnto(com.openjiuwen.core.singleagent.BaseAgent)}.</p>
 *
 * @since 0.1.3
 */
public final class MultimodalObservationTools {
    /**
     * Static tool factory; instantiation is not meaningful.
     */
    private MultimodalObservationTools() {
    }

    /**
     * Create the full tool set with the local desktop backend.
     *
     * @param services shared service bundle
     * @return image_observe, image_crop, image_rotate, image_resize and desktop_screenshot tools
     */
    public static List<Tool> createAll(ObservationToolServices services) {
        return List.of(new ImageObserveTool(services), new ImageCropTool(services), new ImageRotateTool(services),
                new ImageResizeTool(services), createDesktopScreenshotTool(services, new LocalRobotConnector()));
    }

    /**
     * Create the phase one document tool set (five-format read/basic edit/save).
     *
     * @param workspaceRoot workspace root for path confinement
     * @return document_inspect, document_read, document_search, document_edit_text,
     *         sheet_edit and pdf_edit tools
     */
    public static List<Tool> createDocumentTools(String workspaceRoot) {
        return List.of(new DocumentInspectTool(workspaceRoot), new DocumentReadTool(workspaceRoot),
                new DocumentSearchTool(workspaceRoot), new DocumentEditTextTool(workspaceRoot),
                new SheetEditTool(workspaceRoot), new PdfEditTool(workspaceRoot));
    }

    /**
     * Create the desktop screenshot tool on an injected backend.
     *
     * @param services  shared service bundle
     * @param connector desktop backend, local or runtime provided
     * @return desktop_screenshot tool
     */
    public static DesktopScreenshotTool createDesktopScreenshotTool(ObservationToolServices services,
            DesktopConnector connector) {
        return new DesktopScreenshotTool(services, connector);
    }

    /**
     * Create the vote_answer tool on shared services and an injected vision model.
     *
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the parallel self-consistency sampling
     * @return vote_answer tool
     */
    public static VoteTool createVoteTool(ObservationToolServices services, Model model) {
        return new VoteTool(services, model);
    }

    /**
     * Create the document_extract tool on shared services and an injected vision model.
     *
     * @param services shared service bundle whose material service resolves the image sources
     * @param model    vision model used for the structured extraction pass
     * @return document_extract tool
     */
    public static DocumentExtractTool createDocumentExtractTool(ObservationToolServices services, Model model) {
        return new DocumentExtractTool(services, model);
    }
}
