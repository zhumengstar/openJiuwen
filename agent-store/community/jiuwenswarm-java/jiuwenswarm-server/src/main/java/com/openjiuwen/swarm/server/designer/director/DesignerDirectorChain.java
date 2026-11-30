/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.designer.director;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.swarm.server.designer.DesignerJson;
import com.openjiuwen.swarm.server.designer.execution.DesignerNodeException;
import com.openjiuwen.swarm.server.designer.schema.DesignerGraph;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Server-side director chain: intent, analysis, brief, storyboard, graph, validation.
 *
 * @since 2026-11-06
 */
public final class DesignerDirectorChain {

    private static final Logger LOG = LoggerFactory.getLogger(DesignerDirectorChain.class);

    private static final int JSON_TOKENS = 32768;
    private static final int BRIEF_TOKENS = 32768;
    private static final int MIN_CLIP_SECONDS = 4;
    private static final int MAX_CLIP_SECONDS = 15;
    private static final int DEFAULT_CLIP_SECONDS = 5;

    private static final String ANALYSIS_SYSTEM = """
            You are a film director. Return JSON only, no markdown fences.
            Shape: {"story_name":"","style_lock":{"look":"","medium":""},
            "characters":[{"id":"char_1","name":"","description":""}],
            "clips":[{"clip_index":1,"title":"","action":"","camera":"",
            "on_screen":["char_1"],"setting_id":"set_1","clip_prompt":"","timeline":"0-5s"}],
            "scenes":[{"setting_id":"set_1","name":"","description":""}]}
            Use 2-3 characters. %s Every on_screen entry must be a character id.
            Cast rules: on_screen must list EVERY character visibly present in that clip's
            action/clip_prompt, including brief or background appearances. Every declared
            character must appear in at least one clip's on_screen; do not declare a character
            that no clip shows.
            Video timing: each clip is generated at 4-15 seconds; the timeline must equal that
            clip duration and must never be shorter than 4s. Do not split one requested shot into
            sub-4s clips; extend it to 4s or merge clips so the total stays consistent with the
            user's requested duration.
            Every clip setting_id must exist in scenes. Keep clip_prompt visual and specific.
            """;

    private static final String BRIEF_SYSTEM = """
            You are a film director. Write a concise Markdown creative brief.
            Include: creative concept, emotional arc, timed shot plan, character identity locks,
            scene geography, continuity rules, and visual style. Do not return JSON.
            """;

    private static final String REVIEW_BRIEF_SYSTEM = """
            Review the brief for missing identity, geography, motion or continuity locks.
            Return JSON only: {"ok":true,"patched_brief_markdown":"","notes":""}.
            patched_brief_markdown may be empty when no change is needed.
            """;

    private static final String STORYBOARD_SYSTEM = """
            Turn the brief into a shot list. Return JSON only:
            {"shots":[{"clip_index":1,"title":"","action":"","camera":"",
            "on_screen":["char_1"],"setting_id":"set_1","clip_prompt":"","timeline":"0-5s"}],
            "language_lock":"","bgm_lock":""}
            %s Each shot must have a setting id and visual clip_prompt.
            Cast rules: on_screen must list EVERY character visibly present in that shot,
            including brief or background appearances. Every declared character must appear
            in at least one shot's on_screen; do not declare characters no shot shows.
            Video timing: each shot is generated at 4-15 seconds; the timeline must equal that
            shot duration and must never be shorter than 4s. Do not split one requested shot into
            sub-4s shots.
            """;

    private static final String REVIEW_STORYBOARD_SYSTEM = """
            Review the shot list for missing continuity, empty on_screen, or unknown setting ids.
            Also verify cast completeness: every declared character must appear in at least one
            shot's on_screen, and every character visibly present in a shot's action/clip_prompt
            must be listed in that shot's on_screen. Add missing cast entries, correct the shot
            that shows an omitted character, or remove characters that no shot needs.
            Keep the same number of shots; do not add or remove shots.
            Return JSON only: {"ok":true,"shots":[...]} using the same shot shape.
            """;

    private static final String PLAN_SYSTEM = """
            You are a film director. Produce the creative brief and the shot plan in one JSON
            response. Return JSON only, no markdown fences:
            {"brief_markdown":"","story_name":"","style_lock":{"look":"","medium":""},
            "characters":[{"id":"char_1","name":"","description":""}],
            "scenes":[{"setting_id":"set_1","name":"","description":""}],
            "clips":[{"clip_index":1,"title":"","action":"","camera":"",
            "on_screen":["char_1"],"setting_id":"set_1","clip_prompt":"","timeline":"0-5s"}]}
            brief_markdown: concise Markdown creative brief covering the concept, emotional arc,
            timed shot plan, character identity locks, scene geography, continuity and visual
            style. Do not return a separate brief outside the JSON.
            Use 2-3 characters. %s Every on_screen entry must be a character id.
            Cast rules: on_screen must list EVERY character visibly present in that clip's
            action/clip_prompt, including brief or background appearances. Every declared
            character must appear in at least one clip's on_screen; do not declare a character
            that no clip shows.
            Video timing: each clip is generated at 4-15 seconds; the timeline must equal that
            clip duration and must never be shorter than 4s. Do not split one requested shot into
            sub-4s clips; extend it to 4s or merge clips so the total stays consistent with the
            user's requested duration.
            Every clip setting_id must exist in scenes. Keep clip_prompt visual and specific.
            """;

    private final DesignerTextModelPort model;
    private final Stages stages;
    private final SmartGraphBuilder graphBuilder = new SmartGraphBuilder();

    /**
     * Director-chain stage presets, trading extra model rounds for plan refinement.
     *
     * @since 2026-11-10
     */
    public enum Stages {
        /** Analyze, brief, brief review, storyboard, storyboard review, optional repair. */
        FULL,
        /** Analyze, brief, optional repair; clips come from the analysis. */
        LEAN,
        /** One combined plan call (brief + cast + shots), optional repair. */
        MINIMAL;

        /**
         * Parse a stage name, defaulting to {@link #MINIMAL}.
         *
         * @param value stage name, case-insensitive
         * @return parsed stage
         */
        public static Stages from(String value) {
            if (value == null || value.isBlank()) {
                return MINIMAL;
            }
            try {
                return valueOf(value.strip().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return MINIMAL;
            }
        }
    }

    /**
     * Create the director chain with the full stage set.
     *
     * @param model text model port
     */
    public DesignerDirectorChain(DesignerTextModelPort model) {
        this(model, Stages.FULL);
    }

    /**
     * Create the director chain with an explicit stage preset.
     *
     * @param model text model port
     * @param stages stage preset; {@code null} keeps the full stage set
     */
    public DesignerDirectorChain(DesignerTextModelPort model, Stages stages) {
        this.model = model;
        this.stages = stages == null ? Stages.MINIMAL : stages;
    }

    /**
     * Author a graph from a user prompt.
     *
     * @param prompt user prompt
     * @param projectId project id
     * @param identity identity metadata for the graph
     * @return director result
     */
    public DirectorResult run(String prompt, String projectId, Map<String, Object> identity) {
        if (prompt == null || prompt.isBlank()) {
            throw new DesignerNodeException("prompt is required");
        }
        LOG.info("Director chain start: project={}, promptChars={}, stages={}",
                projectId, prompt.length(), stages);
        Integer requestedShots = DirectorIntent.shotCount(prompt);
        Integer perShotSeconds = resolvePerShotSeconds(prompt, requestedShots);
        int clipDurationSec = clampDuration(perShotSeconds);
        if (perShotSeconds != null && perShotSeconds != clipDurationSec) {
            LOG.warn("Requested {}s per shot is outside {}-{}s, using {}s",
                    perShotSeconds, MIN_CLIP_SECONDS, MAX_CLIP_SECONDS, clipDurationSec);
        }
        Integer effectiveSeconds = perShotSeconds == null ? null : clipDurationSec;
        String clipRule = clipRuleText(requestedShots, effectiveSeconds);
        String shotRule = shotRuleText(requestedShots, effectiveSeconds);
        LOG.info("Director intent: requestedShots={}, perShotSeconds={}, clipDurationSec={}",
                requestedShots, perShotSeconds, clipDurationSec);
        ScriptAnalysis analysis;
        String brief;
        List<ClipSpec> shots;
        switch (stages) {
            case MINIMAL -> {
                MinimalPlan plan = minimalPlan(prompt, clipRule);
                analysis = plan.analysis();
                brief = plan.brief();
                shots = analysis.clips();
            }
            case LEAN -> {
                analysis = analyze(prompt, clipRule);
                brief = authorBrief(prompt, analysis);
                shots = analysis.clips();
            }
            case FULL -> {
                analysis = analyze(prompt, clipRule);
                brief = authorBrief(prompt, analysis);
                brief = reviewBrief(brief);
                shots = authorStoryboard(prompt, brief, analysis, shotRule);
                shots = reviewStoryboard(shots, analysis);
            }
            default -> throw new DesignerNodeException("unsupported director stages: " + stages);
        }
        PlanFix fix = repairPlan(shots, analysis, prompt, brief);
        List<ClipSpec> finalShots = enforceRequestedShots(fix.shots(), requestedShots,
                perShotSeconds == null ? null : clipDurationSec);
        validate(fix.characters(), finalShots, analysis.scenes());
        ScriptAnalysis finalAnalysis = new ScriptAnalysis(analysis.storyName(), analysis.styleLock(),
                fix.characters(), finalShots, analysis.scenes());
        String storyboard = renderStoryboard(finalAnalysis);
        Map<String, Object> metadata = new LinkedHashMap<>(identity);
        metadata.put("video_settings", Map.of("aspect_ratio", "16:9", "resolution", "768P"));
        metadata.put("image_settings", Map.of("aspect_ratio", "16:9", "resolution", "1K"));
        metadata.put("clip_duration_sec", clipDurationSec);
        if (requestedShots != null) {
            metadata.put("requested_shots", requestedShots);
        }
        DesignerGraph graph = graphBuilder.build(projectId, prompt, finalAnalysis, brief, storyboard,
                metadata);
        LOG.info("Director chain complete: graph={}, nodes={}, edges={}, characters={}, scenes={}, clips={}",
                graph.graphId(), graph.nodes(), graph.edges(),
                finalAnalysis.characters(), finalAnalysis.scenes(),
                finalAnalysis.clips());
        return new DirectorResult(graph, finalAnalysis, brief, storyboard);
    }

    private ScriptAnalysis analyze(String prompt, String clipRule) {
        LOG.info("Director stage analyze: promptChars={}", prompt.length());
        String reply = model.generate(ANALYSIS_SYSTEM.formatted(clipRule), prompt, JSON_TOKENS);
        return parseAnalysis(DirectorJson.extractObject(reply), prompt, "Director stage analyze done");
    }

    private ScriptAnalysis parseAnalysis(JsonNode root, String prompt, String doneLabel) {
        String storyName = firstText(root, "story_name", "storyName");
        if (storyName.isBlank()) {
            storyName = "Untitled";
        }
        Map<String, Object> styleLock = map(firstObject(root, "style_lock", "styleLock"));
        List<CharacterSpec> characters = characters(root.path("characters"));
        List<SceneSpec> scenes = scenes(root.path("scenes"));
        List<ClipSpec> clips = clips(root.path("clips"));
        if (characters.isEmpty() || clips.isEmpty()) {
            throw new DesignerNodeException("model returned no usable characters or clips");
        }
        if (scenes.isEmpty()) {
            scenes = List.of(new SceneSpec("set_1", "Scene 1", prompt));
        }
        LOG.info("{}: story={}, characters={}, scenes={}, clips={}",
                doneLabel, storyName, characters.size(), scenes.size(), clips.size());
        return new ScriptAnalysis(storyName, styleLock, characters, clips, scenes);
    }

    /**
     * Single-call plan stage: brief, cast, scenes and shots come from one response.
     *
     * @param prompt user prompt
     * @return plan and brief
     */
    private MinimalPlan minimalPlan(String prompt, String clipRule) {
        LOG.info("Director stage plan start (single call): promptChars={}", prompt.length());
        String reply = model.generate(PLAN_SYSTEM.formatted(clipRule), prompt, JSON_TOKENS);
        JsonNode root = DirectorJson.extractObject(reply);
        ScriptAnalysis analysis = parseAnalysis(root, prompt, "Director stage plan done");
        String brief = firstText(root, "brief_markdown", "briefMarkdown");
        if (brief.strip().length() < 80) {
            brief = synthesizeBrief(analysis);
            LOG.info("Director stage plan: synthesized brief from analysis, chars={}", brief.length());
        }
        return new MinimalPlan(analysis, brief);
    }

    private static String synthesizeBrief(ScriptAnalysis analysis) {
        StringBuilder builder = new StringBuilder("# Brief\n\n");
        builder.append("**故事**: ").append(analysis.storyName()).append('\n');
        Map<String, Object> styleLock = analysis.styleLock();
        if (!styleLock.isEmpty()) {
            builder.append("\n**风格**: ");
            styleLock.forEach((key, value) -> builder.append(key).append('=').append(value).append(' '));
            builder.append('\n');
        }
        builder.append("\n**角色**:\n");
        for (CharacterSpec character : analysis.characters()) {
            builder.append("- ").append(character.id()).append(' ').append(character.name())
                    .append(": ").append(character.description()).append('\n');
        }
        builder.append("\n**场景**:\n");
        for (SceneSpec scene : analysis.scenes()) {
            builder.append("- ").append(scene.settingId()).append(' ').append(scene.name())
                    .append(": ").append(scene.description()).append('\n');
        }
        builder.append("\n**分镜**:\n");
        for (ClipSpec clip : analysis.clips()) {
            builder.append("- #").append(clip.clipIndex()).append(' ').append(clip.title())
                    .append(" (").append(clip.timeline()).append(") ")
                    .append(clip.clipPrompt()).append('\n');
        }
        return builder.toString();
    }

    /**
     * Resolves the requested per-shot duration: an explicit per-shot hint wins,
     * otherwise a total duration divided by the requested shot count.
     *
     * @param prompt user prompt
     * @param requestedShots requested shot count, may be null
     * @return seconds per shot, or null when unspecified
     */
    private static Integer resolvePerShotSeconds(String prompt, Integer requestedShots) {
        Integer perShot = DirectorIntent.shotSeconds(prompt);
        if (perShot != null) {
            return perShot;
        }
        Integer total = DirectorIntent.totalSeconds(prompt);
        if (total != null && requestedShots != null && requestedShots > 0) {
            return Math.max(1, Math.round(total / (float) requestedShots));
        }
        return null;
    }

    private static int clampDuration(Integer seconds) {
        if (seconds == null) {
            return DEFAULT_CLIP_SECONDS;
        }
        return Math.max(MIN_CLIP_SECONDS, Math.min(MAX_CLIP_SECONDS, seconds));
    }

    private static String clipRuleText(Integer shots, Integer seconds) {
        StringBuilder rule = new StringBuilder();
        if (shots == null) {
            rule.append("Use 3-6 clips.");
        } else {
            rule.append("Use exactly ").append(shots).append(" clips (the user requested ")
                    .append(shots).append(" shots); do not split a requested shot into sub-clips.");
        }
        if (seconds != null) {
            rule.append(" Each clip lasts exactly ").append(seconds)
                    .append(" seconds; timeline labels must reflect the cumulative ranges.");
        }
        return rule.toString();
    }

    private static String shotRuleText(Integer shots, Integer seconds) {
        if (shots == null) {
            return "Keep 3-6 shots.";
        }
        StringBuilder rule = new StringBuilder("Keep exactly ").append(shots).append(" shots.");
        if (seconds != null) {
            rule.append(" Each shot lasts exactly ").append(seconds).append(" seconds.");
        }
        return rule.toString();
    }

    /**
     * Enforces the user's requested shot count and duration on the final plan:
     * extra shots are trimmed, and every timeline is rewritten to the requested
     * per-shot duration so graph nodes generate the requested clip length.
     *
     * @param shots plan shots after repair
     * @param requestedShots requested shot count, may be null
     * @param perShotSeconds requested per-shot seconds, may be null
     * @return shots with the requested count and timeline
     */
    private static List<ClipSpec> enforceRequestedShots(List<ClipSpec> shots, Integer requestedShots,
            Integer perShotSeconds) {
        if (shots == null || shots.isEmpty()) {
            return shots == null ? List.of() : shots;
        }
        List<ClipSpec> result = shots;
        if (requestedShots != null && shots.size() > requestedShots) {
            LOG.warn("Director plan returned {} clips, trimming to requested {}",
                    shots.size(), requestedShots);
            result = new ArrayList<>(shots.subList(0, requestedShots));
        } else if (requestedShots != null && shots.size() < requestedShots) {
            LOG.warn("Director plan returned {} clips, requested {}", shots.size(), requestedShots);
        }
        if (perShotSeconds == null) {
            return result;
        }
        List<ClipSpec> normalized = new ArrayList<>(result.size());
        for (int index = 0; index < result.size(); index++) {
            ClipSpec clip = result.get(index);
            int start = index * perShotSeconds;
            int end = start + perShotSeconds;
            normalized.add(new ClipSpec(clip.clipIndex(), clip.title(), clip.action(), clip.camera(),
                    clip.onScreen(), clip.settingId(), clip.clipPrompt(), start + "-" + end + "s"));
        }
        return normalized;
    }

    private String authorBrief(String prompt, ScriptAnalysis analysis) {
        LOG.info("Director stage brief start: characters={}, clips={}",
                analysis.characters().size(), analysis.clips().size());
        String user = "User brief:\n" + prompt + "\n\nAnalysis:\n" + json(analysis);
        String brief = model.generate(BRIEF_SYSTEM, user, BRIEF_TOKENS);
        if (brief == null || brief.strip().length() < 80) {
            throw new DesignerNodeException("model returned no usable brief");
        }
        String text = brief.strip();
        LOG.info("Director stage brief done: chars={}", text.length());
        return text.startsWith("#") ? text : "# Brief\n\n" + text;
    }

    private String reviewBrief(String brief) {
        try {
            JsonNode root = DirectorJson.extractObject(model.generate(REVIEW_BRIEF_SYSTEM,
                    brief, JSON_TOKENS));
            String patched = firstText(root, "patched_brief_markdown", "patchedBriefMarkdown");
            boolean replaced = patched.strip().length() > 80;
            LOG.info("Director stage brief review: replaced={}, chars={}", replaced,
                    replaced ? patched.length() : brief.length());
            return replaced ? patched.strip() : brief;
        } catch (DesignerNodeException ex) {
            LOG.info("Director stage brief review skipped: {}", ex.getMessage());
            return brief;
        }
    }

    private List<ClipSpec> authorStoryboard(String prompt, String brief, ScriptAnalysis analysis,
            String shotRule) {
        LOG.info("Director stage storyboard start: briefChars={}", brief.length());
        String user = "User brief:\n" + prompt + "\n\nApproved brief:\n" + brief
                + "\n\nCharacters and scenes:\n" + json(analysis);
        try {
            JsonNode root = DirectorJson.extractObject(model.generate(
                    STORYBOARD_SYSTEM.formatted(shotRule), user, JSON_TOKENS));
            List<ClipSpec> shots = clips(root.path("shots"));
            List<ClipSpec> result = shots.isEmpty() ? analysis.clips() : shots;
            LOG.info("Director stage storyboard done: shots={}", result.size());
            return result;
        } catch (DesignerNodeException ex) {
            LOG.info("Director stage storyboard fallback: {}", ex.getMessage());
            return analysis.clips();
        }
    }

    private List<ClipSpec> reviewStoryboard(List<ClipSpec> shots, ScriptAnalysis analysis) {
        try {
            String user = "Shots:\n" + json(shots) + "\n\nCharacters/scenes:\n" + json(analysis);
            JsonNode root = DirectorJson.extractObject(model.generate(REVIEW_STORYBOARD_SYSTEM,
                    user, JSON_TOKENS));
            List<ClipSpec> reviewed = clips(root.path("shots"));
            List<ClipSpec> result = reviewed.isEmpty() ? shots : reviewed;
            LOG.info("Director stage storyboard review: shots={}", result.size());
            return result;
        } catch (DesignerNodeException ex) {
            LOG.info("Director stage storyboard review skipped: {}", ex.getMessage());
            return shots;
        }
    }

    /**
     * Reject or repair a plan that would build a graph with unused characters.
     *
     * <p>Every declared character node must be referenced by at least one shot; otherwise the
     * character image is generated and paid for but never reaches a clip. The repair stage asks
     * the model to fix the shot list explicitly, and a plan that still violates the rule fails
     * the director chain instead of silently building an orphan node.</p>
     */
    private PlanFix repairPlan(List<ClipSpec> shots, ScriptAnalysis analysis, String prompt,
            String brief) {
        List<CharacterSpec> characters = analysis.characters();
        List<String> issues = planIssues(characters, shots);
        if (issues.isEmpty()) {
            return new PlanFix(characters, shots);
        }
        LOG.warn("Director plan invalid, requesting repair: {}", issues);
        try {
            String user = "User brief:\n" + prompt + "\n\nApproved brief:\n" + brief
                    + "\n\nCharacters and scenes:\n" + json(analysis)
                    + "\n\nShots:\n" + json(shots)
                    + "\n\nFix these plan violations:\n- " + String.join("\n- ", issues)
                    + "\nAdd an omitted character to the shot that shows it, or remove it from "
                    + "characters when no shot needs it. Return the corrected full plan as "
                    + "{\"shots\":[...],\"characters\":[...]}.";
            JsonNode root = DirectorJson.extractObject(model.generate(REVIEW_STORYBOARD_SYSTEM,
                    user, JSON_TOKENS));
            List<ClipSpec> repairedShots = clips(root.path("shots"));
            if (!repairedShots.isEmpty()) {
                shots = repairedShots;
            }
            if (root.path("characters").isArray()) {
                List<CharacterSpec> repairedCharacters = characters(root.path("characters"));
                if (!repairedCharacters.isEmpty()) {
                    characters = repairedCharacters;
                }
            }
            issues = planIssues(characters, shots);
        } catch (DesignerNodeException ex) {
            LOG.warn("Director plan repair failed: {}", ex.getMessage());
        }
        if (!issues.isEmpty()) {
            throw new DesignerNodeException("validate_plan: " + String.join("; ", issues));
        }
        LOG.info("Director plan repaired: characters={}, shots={}", characters.size(),
                shots.size());
        return new PlanFix(characters, shots);
    }

    static List<String> planIssues(List<CharacterSpec> characters, List<ClipSpec> clips) {
        List<String> issues = new ArrayList<>();
        Set<String> usedCharacters = new HashSet<>();
        for (ClipSpec clip : clips) {
            usedCharacters.addAll(clip.onScreen());
            if (clip.onScreen().isEmpty()) {
                issues.add("shot " + clip.clipIndex() + " has empty on_screen");
            }
            int seconds = clip.durationSeconds();
            if (seconds > 0 && seconds < 4) {
                issues.add("shot " + clip.clipIndex() + " timeline " + clip.timeline()
                        + " is below the 4s video minimum; merge or extend it to at least 4s");
            }
        }
        for (CharacterSpec character : characters) {
            if (!usedCharacters.contains(character.id())) {
                issues.add("character " + character.id() + " (" + character.name()
                        + ") is declared but no shot lists it in on_screen; add it to the shot "
                        + "that shows it or remove it from characters");
            }
        }
        return issues;
    }

    private static void validate(List<CharacterSpec> characters, List<ClipSpec> clips,
            List<SceneSpec> scenes) {
        LOG.info("Director stage validate: characters={}, clips={}, scenes={}",
                characters.size(), clips.size(), scenes.size());
        if (clips.isEmpty()) {
            throw new DesignerNodeException("validate_plan: no shots");
        }
        var characterIds = characters.stream().map(CharacterSpec::id).collect(java.util.stream.Collectors.toSet());
        var settingIds = scenes.stream().map(SceneSpec::settingId).collect(java.util.stream.Collectors.toSet());
        for (ClipSpec clip : clips) {
            if (!settingIds.contains(clip.settingId())) {
                throw new DesignerNodeException("validate_plan: shot " + clip.clipIndex()
                        + " has unknown setting " + clip.settingId());
            }
            if (clip.onScreen().isEmpty()) {
                throw new DesignerNodeException("validate_plan: shot " + clip.clipIndex()
                        + " has empty on_screen");
            }
            for (String id : clip.onScreen()) {
                if (!characterIds.contains(id)) {
                    throw new DesignerNodeException("validate_plan: shot " + clip.clipIndex()
                            + " has unknown character " + id);
                }
            }
        }
    }

    private static List<CharacterSpec> characters(JsonNode array) {
        List<CharacterSpec> result = new ArrayList<>();
        if (!array.isArray()) {
            return result;
        }
        int index = 0;
        for (JsonNode item : array) {
            index++;
            String id = firstText(item, "id", "character_id", "characterId");
            String name = firstText(item, "name");
            String description = firstText(item, "description");
            result.add(new CharacterSpec(id.isBlank() ? "char_" + index : id,
                    name.isBlank() ? "Character " + index : name, description));
        }
        return result;
    }

    private static List<SceneSpec> scenes(JsonNode array) {
        List<SceneSpec> result = new ArrayList<>();
        if (!array.isArray()) {
            return result;
        }
        int index = 0;
        for (JsonNode item : array) {
            index++;
            String settingId = firstText(item, "setting_id", "settingId");
            String name = firstText(item, "name");
            result.add(new SceneSpec(settingId.isBlank() ? "set_" + index : settingId,
                    name.isBlank() ? "Scene " + index : name,
                    firstText(item, "description")));
        }
        return result;
    }

    private static List<ClipSpec> clips(JsonNode array) {
        List<ClipSpec> result = new ArrayList<>();
        if (!array.isArray()) {
            return result;
        }
        int index = 0;
        for (JsonNode item : array) {
            index++;
            List<String> onScreen = new ArrayList<>();
            JsonNode rawOnScreen = firstNode(item, "on_screen", "onScreen");
            if (rawOnScreen.isArray()) {
                rawOnScreen.forEach(value -> onScreen.add(value.asText()));
            } else if (rawOnScreen.isTextual() && !rawOnScreen.asText().isBlank()) {
                onScreen.add(rawOnScreen.asText());
            }
            int clipIndex = item.path("clip_index").asInt(item.path("clipIndex").asInt(index));
            String settingId = firstText(item, "setting_id", "settingId");
            result.add(new ClipSpec(clipIndex,
                    firstText(item, "title"),
                    firstText(item, "action"),
                    firstText(item, "camera"),
                    onScreen,
                    settingId.isBlank() ? "set_1" : settingId,
                    firstText(item, "clip_prompt", "clipPrompt"),
                    firstText(item, "timeline")));
        }
        return result;
    }

    private static JsonNode firstNode(JsonNode node, String... names) {
        for (String name : names) {
            if (node.has(name)) {
                return node.path(name);
            }
        }
        return node.path(names[0]);
    }

    private static JsonNode firstObject(JsonNode node, String... names) {
        JsonNode value = firstNode(node, names);
        return value.isObject() ? value : DesignerJson.mapper().createObjectNode();
    }

    private static String firstText(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.path(name);
            if (value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
            if (value.isNumber()) {
                return value.asText();
            }
        }
        return "";
    }

    private static Map<String, Object> map(JsonNode node) {
        if (!node.isObject()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue().asText()));
        return result;
    }

    private static String renderStoryboard(ScriptAnalysis analysis) {
        StringBuilder builder = new StringBuilder();
        builder.append("| # | Time | Shot | Camera | Action | Cast | Setting |\n");
        builder.append("|---|---|---|---|---|---|---|\n");
        for (ClipSpec clip : analysis.clips()) {
            builder.append("| ").append(clip.clipIndex()).append(" | ")
                    .append(escape(clip.timeline())).append(" | ")
                    .append(escape(clip.title())).append(" | ")
                    .append(escape(clip.camera())).append(" | ")
                    .append(escape(clip.action())).append(" | ")
                    .append(escape(String.join(", ", clip.onScreen()))).append(" | ")
                    .append(escape(clip.settingId())).append(" |\n");
        }
        return builder.toString();
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("|", "\\|").replace('\n', ' ');
    }

    private static String json(Object value) {
        try {
            return DesignerJson.mapper().writeValueAsString(value);
        } catch (IOException ex) {
            throw new DesignerNodeException("failed to serialize director state", ex);
        }
    }

    private record PlanFix(List<CharacterSpec> characters, List<ClipSpec> shots) {
    }

    private record MinimalPlan(ScriptAnalysis analysis, String brief) {
    }
}
