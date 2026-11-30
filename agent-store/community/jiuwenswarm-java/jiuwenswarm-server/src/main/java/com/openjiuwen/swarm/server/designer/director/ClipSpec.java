/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.designer.director;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One shot/clip spec.
 *
 * @param clipIndex 1-based index
 * @param title short beat title
 * @param action action description
 * @param camera camera description
 * @param onScreen on-screen character ids
 * @param settingId scene setting id
 * @param clipPrompt video prompt
 * @param timeline timeline label
 * @since 2026-11-06
 */
public record ClipSpec(
        int clipIndex,
        String title,
        String action,
        String camera,
        List<String> onScreen,
        String settingId,
        String clipPrompt,
        String timeline) {

    private static final Pattern TIMELINE_RANGE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:s|秒)?\\s*[-–—~至]\\s*(\\d+(?:\\.\\d+)?)");

    public ClipSpec {
        title = title == null ? "" : title.strip();
        action = action == null ? "" : action.strip();
        camera = camera == null ? "" : camera.strip();
        onScreen = onScreen == null ? List.of() : List.copyOf(onScreen);
        settingId = settingId == null || settingId.isBlank() ? "set_1" : settingId.strip();
        clipPrompt = clipPrompt == null ? "" : clipPrompt.strip();
        timeline = timeline == null ? "" : timeline.strip();
    }

    /**
     * Duration declared by the timeline range, for example {@code 0-4s} → 4.
     *
     * @return seconds, or {@code 0} when the timeline has no parsable range
     */
    public int durationSeconds() {
        Matcher matcher = TIMELINE_RANGE.matcher(timeline);
        if (!matcher.find()) {
            return 0;
        }
        double start = Double.parseDouble(matcher.group(1));
        double end = Double.parseDouble(matcher.group(2));
        double duration = end - start;
        return duration > 0 ? (int) Math.round(duration) : 0;
    }
}
