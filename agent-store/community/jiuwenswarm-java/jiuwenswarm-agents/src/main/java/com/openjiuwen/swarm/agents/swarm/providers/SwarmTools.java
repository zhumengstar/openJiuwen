/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.swarm.agents.harness.common.tools.ImageTools;
import com.openjiuwen.swarm.agents.harness.common.tools.MultimodalConfig;
import com.openjiuwen.swarm.agents.harness.common.tools.SkillRetrievalToolkit;
import com.openjiuwen.swarm.agents.harness.common.tools.SkillToolkit;
import com.openjiuwen.swarm.agents.harness.common.tools.SymphonyToolkit;
import com.openjiuwen.swarm.agents.harness.common.tools.UserTodoTool;
import com.openjiuwen.swarm.agents.harness.common.tools.VideoTools;
import com.openjiuwen.swarm.agents.harness.common.tools.acp_chat.AcpChatTool;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.AlarmTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.CalendarTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.ContactTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.FileTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.ImageReadingTool;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.LocationTool;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.MessageTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.NoteTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.PhoneTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.PhotoTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.PushResultTool;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.SaveTools;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.TimestampTool;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.XiaoyiCollectionTool;
import com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools.XiaoyiGuiTool;
import com.openjiuwen.swarm.agents.harness.team.TeamRuntimeInheritance;
import com.openjiuwen.swarm.agents.swarm.SwarmBuildContext;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.ToolOwnership;

import java.nio.file.Files;
import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Config-sourced swarm-owned tool providers for team assembly.
 *
 * <p>Java translation of
 * {@code jiuwenswarm/agents/swarm/providers/tools.py}.
 *
 * <p>Only swarm-owned tools are declared here as individual {@code swarm.*}
 * tool elements, each self-gated by the config source and filtered against the
 * swarm {@link TeamRuntimeInheritance#TOOL_WHITELIST}:
 *
 * <ul>
 *   <li>{@link #SKILL_TOOLKIT} — skill discovery / install / uninstall tools.</li>
 *   <li>{@link #SKILL_RETRIEVAL} — agentic installed skill tree retrieval tools.</li>
 *   <li>{@link #USER_TODOS} — the personal todo tool.</li>
 *   <li>{@link #VIDEO} — the video-understanding tool ({@code models.video} gated).</li>
 *   <li>{@link #IMAGE_GEN} — the image-generation tool ({@code IMAGE_GEN_API_KEY} gated).</li>
 *   <li>{@link #XIAOYI_PHONE} — the xiaoyi phone tools (channel-switch gated).</li>
 *   <li>{@link #CODE_EXTRA_TOOLS} — code-mode-exclusive {@code acp_chat}.</li>
 * </ul>
 *
 * <p>The generic web / vision / audio tools are provided by openjiuwen
 * ({@code core.web_search} / {@code core.web_fetch} / {@code core.web_paid_search}
 * / {@code core.vision} / {@code core.audio}); {@link #visionModelConfigParams} /
 * {@link #audioModelConfigParams} here fill the openjiuwen
 * {@code VisionModelConfig} / {@code AudioModelConfig} constructor kwargs from
 * the swarm config + env so {@code config_specs} can bake them into those
 * elements' params.
 *
 * <p><b>Risk 9:</b> the Python module is built on openjiuwen's
 * {@code @harness_element} decorator and the {@code ConstructionInput} /
 * {@code context_field} / {@code param_field} manifest catalog APIs, which do
 * NOT exist in agent-core-java yet. The provider name constants, gate logic,
 * visibility helpers, vision/audio config fillers, and unfiltered builders are
 * translated faithfully; the manifest-decorated provider-element entrypoints
 * ({@link #buildSkillToolkit}, {@link #buildSkillRetrieval}, …) are stubbed —
 * they resolve their inputs and apply the same gating/filtering as the Python
 * counterparts, but delegate the actual tool-object construction to the
 * per-feature builders, several of which are themselves stubbed until the
 * underlying tool singletons / scanner are available.
 *
 * <p>Python exposes each swarm tool as a module-level {@code @tool}-decorated
 * singleton object (a {@code ToolCard} carrier). Java has no such singleton:
 * the equivalent tools are {@link ToolCard}-backed {@link Tool} instances built
 * by the openjiuwen toolkits (e.g. {@link SkillToolkit#getTools()}) or
 * {@code @ToolDefinition}-annotated static methods on utility classes (e.g.
 * {@link VideoTools#videoUnderstanding(Map)}, {@link ImageTools#generateImage}).
 * Until the openjiuwen annotation scanner is wired into this layer, the
 * single-method tool builders ({@link #buildVideoTools(SwarmBuildContext)},
 * {@link #buildImageGenTools(SwarmBuildContext)},
 * {@link #buildXiaoyiPhoneTools(SwarmBuildContext)},
 * {@link #buildUserTodoTools()}) return their annotated method handles so the
 * manifest layer can register them once it lands.
 *
 * @since 0.3.0
 */
public final class SwarmTools {

    private static final Logger log = LoggerFactory.getLogger(SwarmTools.class);

    private SwarmTools() {
    }

    // ------------------------------------------------------------------
    // Provider name constants; namespaced under the shared "swarm." prefix.
    // ------------------------------------------------------------------

    public static final String SKILL_TOOLKIT = "swarm.skill_toolkit";
    public static final String SKILL_RETRIEVAL = "swarm.skill_retrieval";
    public static final String USER_TODOS = "swarm.user_todos";
    public static final String VIDEO = "swarm.video";
    public static final String IMAGE_GEN = "swarm.image_gen";
    public static final String XIAOYI_PHONE = "swarm.xiaoyi_phone";
    public static final String SYMPHONY_TOOLKIT = "swarm.symphony_toolkit";
    public static final String CODE_EXTRA_TOOLS = "swarm.code_extra_tools";

    /**
     * xiaoyi phone tool classes, gated by
     * {@code channels.xiaoyi.phone_tools_enabled}.
     *
     * <p>Each entry is the Java utility class carrying the
     * {@code @ToolDefinition}-annotated static method(s) that correspond to a
     * Python {@code @tool} singleton in {@code _XIAOYI_PHONE_TOOLS}. The order
     * mirrors the Python tuple.
     */
    static final List<Class<?>> XIAOYI_PHONE_TOOL_CLASSES = Collections.unmodifiableList(Arrays.asList(
            LocationTool.class,            // get_user_location
            NoteTools.class,                // create_note, search_notes, modify_note
            CalendarTools.class,            // create_calendar_event, search_calendar_event
            ContactTools.class,             // search_contact
            PhotoTools.class,               // search_photo_gallery, upload_photo
            FileTools.class,                // search_file, upload_file
            PhoneTools.class,               // call_phone
            MessageTools.class,             // send_message, search_message
            AlarmTools.class,               // create_alarm, search_alarms, modify_alarm, delete_alarm
            XiaoyiCollectionTool.class,      // query_collection, add_collection, delete_collection
            SaveTools.class,                // save_media_to_gallery, save_file_to_file_manager
            TimestampTool.class,           // convert_timestamp_to_utc8_time
            PushResultTool.class,           // view_push_result
            ImageReadingTool.class,         // image_reading
            XiaoyiGuiTool.class             // xiaoyi_gui_agent
    ));

    // ------------------------------------------------------------------
    // Whitelist / stateless helpers
    // ------------------------------------------------------------------

    /**
     * Keep only tools whose {@code card.name} is in the swarm
     * {@link TeamRuntimeInheritance#TOOL_WHITELIST}.
     *
     * @param tools candidate tool instances
     * @return the whitelist-filtered list (new list)
     */
    public static List<Object> filterWhitelist(List<Object> tools) {
        List<Object> kept = new ArrayList<>();
        if (tools == null) {
            return kept;
        }
        for (Object tool : tools) {
            String name = toolCardName(tool);
            if (name != null && TeamRuntimeInheritance.TOOL_WHITELIST.contains(name)) {
                kept.add(tool);
            }
        }
        return kept;
    }

    /**
     * Flag module-level singleton tools as stateless.
     *
     * <p>These tools are shared singletons (no per-agent/session state), so
     * they are registered once under their bare id and shared across members
     * rather than agent-qualified. Without this flag the harness would treat
     * them as agent-owned and rewrite the shared card id per member, corrupting
     * it. Delegates to {@link ToolOwnership#markStateless(List)}.
     *
     * @param tools the tool instances to flag
     * @return the same list (flagged in place)
     */
    public static List<Object> markStateless(List<Object> tools) {
        return ToolOwnership.markStateless(tools);
    }

    /**
     * Resolve the member workspace root path ({@code null} when absent).
     *
     * <p>Mirrors Python {@code _workspace_root}: reads {@code root_path} (or
     * the Java-style {@code rootPath}) off the context's workspace object via
     * reflection, matching {@link SwarmBuildContext#resolveMemberSkillVisibilityPath()}.
     *
     * @param ctx the per-member build context
     * @return the workspace root path, or {@code null}
     */
    public static String workspaceRoot(SwarmBuildContext ctx) {
        if (ctx == null) {
            return null;
        }
        Object workspace = ctx.getWorkspace();
        if (workspace == null) {
            return null;
        }
        return readRootPath(workspace);
    }

    /**
     * Read {@code root_path} / {@code rootPath} off an opaque workspace object.
     *
     * @param workspace the workspace object
     * @return the root path string, or {@code null}
     */
    private static String readRootPath(Object workspace) {
        for (String fieldName : new String[]{"root_path", "rootPath"}) {
            try {
                java.lang.reflect.Field field = workspace.getClass().getDeclaredField(fieldName);
                field.setAccessible(true);
                Object val = field.get(workspace);
                if (val != null) {
                    String s = val.toString();
                    if (!s.isEmpty()) {
                        return s;
                    }
                }
            } catch (Exception ignored) {
                // try next field name
            }
        }
        return null;
    }

    /**
     * Return the one physical Skill library this context reads.
     *
     * <p>Mirrors Python {@code _skill_library_dir}: prefers
     * {@code ctx.global_skills_dir} (with tilde expansion), falling back to
     * {@link Paths#getAgentSkillsDir()}.
     *
     * @param ctx the per-member build context
     * @return the skill library directory
     */
    public static Path skillLibraryDir(SwarmBuildContext ctx) {
        if (ctx != null) {
            String raw = ctx.getGlobalSkillsDir();
            if (raw != null && !raw.isEmpty()) {
                return expandUser(java.nio.file.Paths.get(raw));
            }
        }
        return Paths.getAgentSkillsDir();
    }

    /**
     * Expand a leading {@code ~} to the user home, mirroring Python
     * {@code Path.expanduser()}.
     *
     * @param path the path to expand
     * @return the expanded path (unchanged when no tilde prefix)
     */
    private static Path expandUser(Path path) {
        if (path == null) {
            return null;
        }
        String s = path.toString();
        if (s.startsWith("~")) {
            String home = System.getProperty("user.home");
            if (home != null) {
                if (s.equals("~")) {
                    return java.nio.file.Paths.get(home);
                }
                if (s.startsWith("~/") || s.startsWith("~\\")) {
                    return java.nio.file.Paths.get(home, s.substring(2));
                }
            }
        }
        return path;
    }

    /**
     * Return every installed Skill name in the library, ignoring visibility.
     *
     * <p>Mirrors Python {@code _scan_library_skill_names}: a directory counts
     * as a Skill when it holds a {@code SKILL.md}; {@code _}- and
     * {@code .}-prefixed directories are internal (state files, locks) and
     * never Skills.
     *
     * @param libraryDir the single physical Skill library
     * @return the installed Skill names (empty when the library does not exist)
     */
    public static Set<String> scanLibrarySkillNames(Path libraryDir) {
        Set<String> names = new LinkedHashSet<>();
        if (libraryDir == null || !Files.isDirectory(libraryDir)) {
            return names;
        }
        List<Path> children = listDirChildren(libraryDir);
        for (Path child : children) {
            if (!Files.isDirectory(child)) {
                continue;
            }
            String childName = child.getFileName() != null ? child.getFileName().toString() : "";
            if (childName.startsWith("_") || childName.startsWith(".")) {
                continue;
            }
            if (Files.isRegularFile(child.resolve("SKILL.md"))) {
                names.add(childName);
            }
        }
        return names;
    }

    /**
     * Filter {@code names} exactly the way {@code SkillUseRail} filters its
     * own view.
     *
     * <p>Mirrors Python {@code _apply_skill_visibility}: an empty
     * {@code enabledSkills} means "no allow filtering", not "deny everything";
     * {@code disabledSkills} always wins. Keeping the two rules byte-identical
     * to the rail is what makes {@code list_skill} agree with what the member
     * can actually invoke.
     *
     * @param names           candidate Skill names from the library
     * @param enabledSkills   composed allow-list (possibly empty)
     * @param disabledSkills  composed deny-list
     * @return the visible subset
     */
    public static Set<String> applySkillVisibility(
            Set<String> names, Set<String> enabledSkills, Set<String> disabledSkills) {
        if (names == null) {
            names = Collections.emptySet();
        }
        if (enabledSkills == null) {
            enabledSkills = Collections.emptySet();
        }
        if (disabledSkills == null) {
            disabledSkills = Collections.emptySet();
        }
        Set<String> visible = enabledSkills.isEmpty()
                ? new LinkedHashSet<>(names)
                : new LinkedHashSet<>(names);
        if (!enabledSkills.isEmpty()) {
            visible.retainAll(enabledSkills);
        }
        visible.removeAll(disabledSkills);
        return visible;
    }

    /**
     * Return the skill names that the matching SkillUseRail would expose.
     *
     * <p>Mirrors Python {@code visible_skill_names_for_list_skill}: reads the
     * member/team visibility metadata instead of scanning a materialized
     * per-member directory view. Deliberately evaluated on every call so a
     * runtime authorization change is reflected without rebuilding the tools.
     *
     * @param ctx the per-member build context
     * @return the Skill names visible to this member
     */
    public static Set<String> visibleSkillNamesForListSkill(SwarmBuildContext ctx) {
        Set<String> names = scanLibrarySkillNames(skillLibraryDir(ctx));
        Set<String>[] visibility = Skills.composeMemberSkillVisibility(ctx);
        Set<String> enabledSkills = visibility[0];
        Set<String> disabledSkills = visibility[1];
        return applySkillVisibility(names, enabledSkills, disabledSkills);
    }

    /**
     * Parse an int from a possibly-{@code null}/string value, falling back to
     * {@code defaultVal}.
     *
     * <p>Mirrors Python {@code _parse_int}.
     *
     * @param value     value to parse
     * @param defaultVal fallback when parsing fails
     * @return the parsed integer
     */
    public static int parseint(Object value, int defaultVal) {
        if (value == null) {
            return defaultVal;
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException | NullPointerException e) {
            return defaultVal;
        }
    }

    // ------------------------------------------------------------------
    // openjiuwen vision / audio config filling
    // ------------------------------------------------------------------

    /**
     * Return {@code VisionModelConfig} constructor kwargs, or an empty map
     * when unconfigured.
     *
     * <p>Mirrors Python {@code vision_model_config_params}. Requires a dedicated
     * {@code models.vision} key and a complete {@code VISION_*} env mapping
     * after applying the yaml config (mirrors the single-agent build).
     *
     * @param config the resolved config map (may be {@code null})
     * @return the constructor kwargs map (empty when unconfigured)
     */
    public static Map<String, Object> visionModelConfigParams(Map<String, Object> config) {
        if (!MultimodalConfig.dedicatedMultimodalModelConfigured(config, "vision")) {
            return new LinkedHashMap<>();
        }
        MultimodalConfig.applyVisionModelConfigFromYaml(config);
        String apiKey = envStr("VISION_API_KEY");
        String baseUrl = firstNonEmptyEnv("VISION_BASE_URL", "VISION_API_BASE");
        String modelName = firstNonEmptyEnv("VISION_MODEL", "VISION_MODEL_NAME");
        if (apiKey.isEmpty() || baseUrl.isEmpty() || modelName.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("api_key", apiKey);
        params.put("base_url", baseUrl);
        params.put("model", modelName);
        params.put("max_retries", parseint(System.getenv("VISION_MAX_RETRIES"), 3));
        return params;
    }

    /**
     * Return whether a complete dedicated audio model is configured.
     *
     * <p>Mirrors Python {@code audio_dedicated_configured}. Python delegates to
     * {@code complete_multimodal_model_configured(config, "audio")}; the Java
     * {@link MultimodalConfig} only exposes {@code dedicatedMultimodalModelConfigured}
     * (api_key-only check) so this is a near-equivalent until the
     * "complete" check is translated.
     *
     * @param config the resolved config map (may be {@code null})
     * @return {@code true} when a dedicated audio model is configured
     */
    public static boolean audioDedicatedConfigured(Map<String, Object> config) {
        // TODO(multimodal-java): translate complete_multimodal_model_configured
        // (api_key + api_base + model_name) and delegate here. Until then the
        // dedicated api_key check is the closest available equivalent.
        return MultimodalConfig.dedicatedMultimodalModelConfigured(config, "audio");
    }

    /**
     * Return {@code AudioModelConfig} constructor kwargs, or an empty map
     * when incomplete.
     *
     * <p>Mirrors Python {@code audio_model_config_params}. Requires a complete
     * dedicated audio model after applying the yaml config.
     *
     * @param config the resolved config map (may be {@code null})
     * @return the constructor kwargs map (empty when incomplete)
     */
    public static Map<String, Object> audioModelConfigParams(Map<String, Object> config) {
        if (!audioDedicatedConfigured(config)) {
            return new LinkedHashMap<>();
        }
        MultimodalConfig.applyAudioModelConfigFromYaml(config);
        String apiKey = envStr("AUDIO_API_KEY");
        String baseUrl = firstNonEmptyEnv("AUDIO_BASE_URL", "AUDIO_API_BASE");
        if (apiKey.isEmpty() || baseUrl.isEmpty()) {
            return new LinkedHashMap<>();
        }
        String transcriptionModel = firstNonEmptyEnv(
                "AUDIO_TRANSCRIPTION_MODEL", "AUDIO_MODEL_NAME");
        String questionAnsweringModel = firstNonEmptyEnv(
                "AUDIO_QUESTION_ANSWERING_MODEL", "AUDIO_MODEL_NAME");

        Map<String, Object> configKwargs = new LinkedHashMap<>();
        configKwargs.put("api_key", apiKey);
        configKwargs.put("base_url", baseUrl);
        configKwargs.put("max_retries", parseint(System.getenv("AUDIO_MAX_RETRIES"), 3));
        configKwargs.put("http_timeout", parseint(System.getenv("AUDIO_HTTP_TIMEOUT"), 20));
        configKwargs.put("max_audio_bytes", parseint(System.getenv("AUDIO_MAX_AUDIO_BYTES"), 25 * 1024 * 1024));

        String acrAccessKey = envStr("ACR_ACCESS_KEY");
        String acrAccessSecret = envStr("ACR_ACCESS_SECRET");
        String acrBaseUrl = envStr("ACR_BASE_URL");
        if (!acrAccessKey.isEmpty()) {
            configKwargs.put("acr_access_key", acrAccessKey);
        }
        if (!acrAccessSecret.isEmpty()) {
            configKwargs.put("acr_access_secret", acrAccessSecret);
        }
        if (!acrBaseUrl.isEmpty()) {
            configKwargs.put("acr_base_url", acrBaseUrl);
        }
        if (!transcriptionModel.isEmpty()) {
            configKwargs.put("transcription_model", transcriptionModel);
        }
        if (!questionAnsweringModel.isEmpty()) {
            configKwargs.put("question_answering_model", questionAnsweringModel);
        }
        return configKwargs;
    }

    // ------------------------------------------------------------------
    // Swarm-owned tool builders (unfiltered)
    // ------------------------------------------------------------------

    /**
     * Build the skill-management tools bound to the shared agent workspace.
     *
     * <p>Mirrors Python {@code _build_skill_toolkit_tools}. Installs land in
     * the one physical Skill library, so the manager is rooted at the shared
     * agent workspace rather than at the member workspace — a member workspace
     * holds a visibility document, never Skill sources.
     *
     * <p>Risk 9: the real {@code SkillManager} backend is not wired through the
     * manifest yet, so the toolkit is constructed against the
     * {@link SkillToolkit.StubSkillManager} stub until the server-side
     * manager is translated.
     *
     * @return the skill-management tools (empty on construction failure)
     */
    public static List<Object> buildSkillToolkitTools() {
        try {
            SkillToolkit.SkillManager manager = new SkillToolkit.StubSkillManager();
            SkillToolkit toolkit = new SkillToolkit(manager);
            return new ArrayList<>(toolkit.getTools());
        } catch (Exception exc) {
            log.warn("[swarm.skill_toolkit] construction failed: {}", exc.toString());
            return new ArrayList<>();
        }
    }

    /**
     * Provider of the currently visible skill names. A provider may return
     * {@code null} to indicate "no visibility filtering" (explore the full
     * installed skill tree). Mirrors the Python
     * {@code VisibleSkillNamesProvider} callable alias.
     */
    @FunctionalInterface
    public interface VisibleSkillNamesProvider extends Supplier<Set<String>> {
    }

    /**
     * Build installed-skill retrieval tools against the global installed skill
     * root.
     *
     * <p>Mirrors Python {@code _build_skill_retrieval_tools}. When
     * {@code visibleSkillNames} is a callable/set it is wired into the toolkit;
     * when {@code null} the full installed tree is explorable.
     *
     * <p>Risk 9: agentic retrieval enablement
     * ({@link SkillRetrievalToolkit#isSkillRetrievalEnabled()}) is stubbed
     * {@code false} until the symphony agent module is translated, so this
     * returns an empty list today.
     *
     * @param visibleSkillNames a provider returning the visible skill names,
     *                          or {@code null} to disable visibility filtering
     * @return the retrieval tools (empty when disabled or on failure)
     */
    public static List<Object> buildSkillRetrievalTools(Object visibleSkillNames) {
        if (!SkillRetrievalToolkit.isSkillRetrievalEnabled()) {
            log.info("[swarm.skill_retrieval] skipped: disabled");
            return new ArrayList<>();
        }
        try {
            SkillRetrievalToolkit.SkillManager manager = new SkillRetrievalToolkit.SkillManager() {
            };
            SkillRetrievalToolkit toolkit;
            if (visibleSkillNames == null) {
                toolkit = new SkillRetrievalToolkit(manager);
            } else if (visibleSkillNames instanceof Set<?> set) {
                Set<String> names = new LinkedHashSet<>();
                for (Object o : set) {
                    if (o != null) {
                        names.add(o.toString());
                    }
                }
                toolkit = new SkillRetrievalToolkit(manager, names);
            } else if (visibleSkillNames instanceof Supplier<?> supplier) {
                toolkit = new SkillRetrievalToolkit(manager, () -> {
                    Object supplied = supplier.get();
                    if (supplied == null) {
                        return null;
                    }
                    if (supplied instanceof Set<?> s) {
                        Set<String> names = new LinkedHashSet<>();
                        for (Object o : s) {
                            if (o != null) {
                                names.add(o.toString());
                            }
                        }
                        return names;
                    }
                    return null;
                });
            } else {
                toolkit = new SkillRetrievalToolkit(manager);
            }
            List<Object> out = new ArrayList<>();
            for (Tool t : toolkit.getTools()) {
                out.add(t);
            }
            return out;
        } catch (Exception exc) {
            log.warn("[swarm.skill_retrieval] construction failed: {}", exc.toString());
            return new ArrayList<>();
        }
    }

    /**
     * Build the user's personal todo tool.
     *
     * <p>Mirrors Python {@code _build_user_todo_tools}. The Python builder
     * collects the {@code @tool}-decorated {@code user_todos} singleton and
     * flags it stateless. In Java the tool is the
     * {@code @ToolDefinition}-annotated {@link UserTodoTool#userTodos(Object)}
     * static method; {@link UserTodoTool#getDecoratedTools()} returns the
     * annotated method handles. Risk 9: until the openjiuwen annotation
     * scanner turns method handles into {@link Tool} instances, those handles
     * are returned as-is so the manifest layer can register them later.
     *
     * @return the user todo tool handles (empty on failure)
     */
    public static List<Object> buildUserTodoTools() {
        try {
            List<Object> tools = new ArrayList<>();
            for (java.lang.reflect.Method m : UserTodoTool.getDecoratedTools()) {
                tools.add(m);
            }
            return markStateless(tools);
        } catch (Exception exc) {
            log.warn("[swarm.user_todos] construction failed: {}", exc.toString());
            return new ArrayList<>();
        }
    }

    /**
     * Build the video understanding tool when {@code models.video} is complete.
     *
     * <p>Mirrors Python {@code _build_video_tools}. The tool is the
     * {@code @ToolDefinition}-annotated {@link VideoTools#videoUnderstanding(Map)}
     * static method; the class is returned so the manifest layer can scan it.
     *
     * @param ctx the per-member build context
     * @return the video tool carrier (empty when unconfigured)
     */
    public static List<Object> buildVideoTools(SwarmBuildContext ctx) {
        Map<String, Object> config = ctx != null ? ctx.getConfig() : null;
        if (config == null) {
            config = new LinkedHashMap<>();
        }
        MultimodalConfig.applyVideoModelConfigFromYaml(config);
        if (!videoModelComplete(config)) {
            return new ArrayList<>();
        }
        String videoApiKey = envStr("VIDEO_API_KEY");
        String videoApiBase = envStr("VIDEO_API_BASE");
        String videoModelName = envStr("VIDEO_MODEL_NAME");
        if (videoApiKey.isEmpty() || videoApiBase.isEmpty() || videoModelName.isEmpty()) {
            return new ArrayList<>();
        }
        return markStateless(new ArrayList<>(Collections.singletonList(VideoTools.class)));
    }

    /**
     * Build the image-generation tool when {@code models.image_gen} is
     * configured.
     *
     * <p>Mirrors Python {@code _build_image_gen_tools}. The tool is the
     * {@code @ToolDefinition}-annotated {@link ImageTools#generateImage}
     * static method; the class is returned so the manifest layer can scan it.
     *
     * @param ctx the per-member build context
     * @return the image-gen tool carrier (empty when unconfigured)
     */
    public static List<Object> buildImageGenTools(SwarmBuildContext ctx) {
        Map<String, Object> config = ctx != null ? ctx.getConfig() : null;
        if (config == null) {
            config = new LinkedHashMap<>();
        }
        MultimodalConfig.applyImageGenModelConfigFromYaml(config);
        if (System.getenv("IMAGE_GEN_API_KEY") == null) {
            return new ArrayList<>();
        }
        return markStateless(new ArrayList<>(Collections.singletonList(ImageTools.class)));
    }

    /**
     * Build xiaoyi phone tools when {@code channels.xiaoyi.phone_tools_enabled}.
     *
     * <p>Mirrors Python {@code _build_xiaoyi_phone_tools}. Returns the
     * {@link #XIAOYI_PHONE_TOOL_CLASSES} carrier so the manifest layer can
     * scan each class's {@code @ToolDefinition} methods.
     *
     * @param ctx the per-member build context
     * @return the xiaoyi phone tool carrier (empty when the channel switch is off)
     */
    @SuppressWarnings("unchecked")
    public static List<Object> buildXiaoyiPhoneTools(SwarmBuildContext ctx) {
        Map<String, Object> config = ctx != null ? ctx.getConfig() : null;
        if (config == null) {
            config = new LinkedHashMap<>();
        }
        Object enabled = readChannelSwitch(config, "xiaoyi", "phone_tools_enabled");
        if (!Boolean.TRUE.equals(enabled)) {
            return new ArrayList<>();
        }
        List<Object> tools = new ArrayList<>();
        for (Class<?> cls : XIAOYI_PHONE_TOOL_CLASSES) {
            tools.add(cls);
        }
        return markStateless(tools);
    }

    /**
     * Build Symphony tools for the team leader.
     *
     * <p>Mirrors Python {@code _build_symphony_tools}. Teammates get no tools.
     *
     * @param ctx the per-member build context
     * @return the symphony tools (empty for non-leaders or on failure)
     */
    public static List<Object> buildSymphonyTools(SwarmBuildContext ctx) {
        if (ctx == null || !"leader".equals(ctx.getRole())) {
            return new ArrayList<>();
        }
        try {
            Map<String, Object> config = ctx.getConfig();
            if (config == null) {
                config = Config.getConfig();
            }
            SymphonyToolkit toolkit = new SymphonyToolkit();
            List<Object> tools = new ArrayList<>();
            for (Tool t : toolkit.getTools(config)) {
                tools.add(t);
            }
            return tools;
        } catch (Exception exc) {
            log.warn("[swarm.symphony_toolkit] construction failed: {}", exc.toString());
            return new ArrayList<>();
        }
    }

    // ------------------------------------------------------------------
    // Construction input models (ConstructionInput is not yet translated)
    // ------------------------------------------------------------------

    /**
     * Construction inputs for the skill-toolkit tool.
     *
     * <p>Java translation of Python {@code SkillToolkitInput(ConstructionInput)}.
     * Risk 9: openjiuwen's {@code ConstructionInput} / {@code context_field} /
     * {@code param_field} are not available in agent-core-java yet, so this is
     * a plain POJO with a stubbed {@link #resolve} that reads the gate value
     * directly from the params/ctx.
     */
    public static class SkillToolkitInput {
        private String workspaceRoot;

        public String getWorkspaceRoot() { return workspaceRoot; }
        public void setWorkspaceRoot(String workspaceRoot) { this.workspaceRoot = workspaceRoot; }

        /**
         * Resolve the input from provider params + build context.
         *
         * <p>Python's {@code context_field(resolver=_workspace_root)} resolves
         * {@code workspace_root} off the context via the
         * {@link #workspaceRoot(SwarmBuildContext)} resolver; an explicit
         * {@code workspace_root} in {@code params} (if any) takes precedence.
         *
         * @param params provider params
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        public static SkillToolkitInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            SkillToolkitInput input = new SkillToolkitInput();
            Object explicit = params != null ? params.get("workspace_root") : null;
            if (explicit != null && !explicit.toString().isEmpty()) {
                input.workspaceRoot = explicit.toString();
            } else {
                input.workspaceRoot = workspaceRoot(ctx);
            }
            return input;
        }
    }

    /**
     * Construction inputs for global installed-skill retrieval tools.
     *
     * <p>Java translation of Python {@code SkillRetrievalInput(ConstructionInput)}.
     * Risk 9: {@code context_field(attr="global_skills_dir")} is replaced with
     * a direct read of {@link SwarmBuildContext#getGlobalSkillsDir()}.
     */
    public static class SkillRetrievalInput {
        private String globalSkillsDir;

        public String getGlobalSkillsDir() { return globalSkillsDir; }
        public void setGlobalSkillsDir(String globalSkillsDir) { this.globalSkillsDir = globalSkillsDir; }

        /**
         * Resolve the input from provider params + build context.
         *
         * @param params provider params
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        public static SkillRetrievalInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            SkillRetrievalInput input = new SkillRetrievalInput();
            Object explicit = params != null ? params.get("global_skills_dir") : null;
            if (explicit != null && !explicit.toString().isEmpty()) {
                input.globalSkillsDir = explicit.toString();
            } else if (ctx != null) {
                input.globalSkillsDir = ctx.getGlobalSkillsDir();
            }
            return input;
        }
    }

    /**
     * Construction inputs for the code-extra tools.
     *
     * <p>Java translation of Python {@code CodeExtraToolsInput(ConstructionInput)}.
     * Risk 9: {@code param_field(default=False)} is replaced with a direct
     * read of the {@code acp_enabled} param.
     */
    public static class CodeExtraToolsInput {
        private boolean acpEnabled;

        public boolean isAcpEnabled() { return acpEnabled; }
        public void setAcpEnabled(boolean acpEnabled) { this.acpEnabled = acpEnabled; }

        /**
         * Resolve the input from provider params + build context.
         *
         * @param params provider params
         * @param ctx    the per-member build context
         * @return the resolved input
         */
        public static CodeExtraToolsInput resolve(Map<String, Object> params, SwarmBuildContext ctx) {
            CodeExtraToolsInput input = new CodeExtraToolsInput();
            Object value = params != null ? params.get("acp_enabled") : null;
            input.acpEnabled = Boolean.TRUE.equals(value);
            return input;
        }
    }

    // ------------------------------------------------------------------
    // Provider element entrypoints (whitelist-filtered). Risk 9: the
    // @harness_element decorator + manifest catalog do not exist in
    // agent-core-java yet, so these are plain static methods preserving the
    // Python gate/filter semantics.
    // ------------------------------------------------------------------

    /**
     * Build the whitelist-filtered skill toolkit tools.
     *
     * <p>Mirrors Python {@code build_skill_toolkit}. Skipped when the member
     * has no workspace root.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the whitelist-filtered skill toolkit tools
     */
    public static List<Object> buildSkillToolkit(Map<String, Object> params, SwarmBuildContext ctx) {
        SkillToolkitInput input = SkillToolkitInput.resolve(params, ctx);
        if (input.getWorkspaceRoot() == null || input.getWorkspaceRoot().isEmpty()) {
            return new ArrayList<>();
        }
        return filterWhitelist(buildSkillToolkitTools());
    }

    /**
     * Build the whitelist-filtered installed-skill retrieval tools.
     *
     * <p>Mirrors Python {@code build_skill_retrieval}. Wires
     * {@link #visibleSkillNamesForListSkill(SwarmBuildContext)} as the
     * visible-skill-name provider.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the whitelist-filtered retrieval tools
     */
    public static List<Object> buildSkillRetrieval(Map<String, Object> params, SwarmBuildContext ctx) {
        SkillRetrievalInput.resolve(params, ctx);
        return filterWhitelist(
                buildSkillRetrievalTools((VisibleSkillNamesProvider) () ->
                        visibleSkillNamesForListSkill(ctx)));
    }

    /**
     * Build the whitelist-filtered user todo tools.
     *
     * <p>Mirrors Python {@code build_user_todos}.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the whitelist-filtered user todo tools
     */
    public static List<Object> buildUserTodos(Map<String, Object> params, SwarmBuildContext ctx) {
        return filterWhitelist(buildUserTodoTools());
    }

    /**
     * Build the whitelist-filtered video tools.
     *
     * <p>Mirrors Python {@code build_video_tools}.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the whitelist-filtered video tools
     */
    public static List<Object> buildVideoToolsElement(Map<String, Object> params, SwarmBuildContext ctx) {
        return filterWhitelist(buildVideoTools(ctx));
    }

    /**
     * Build the whitelist-filtered image-generation tools.
     *
     * <p>Mirrors Python {@code build_image_gen_tools}.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the whitelist-filtered image-generation tools
     */
    public static List<Object> buildImageGenToolsElement(Map<String, Object> params, SwarmBuildContext ctx) {
        return filterWhitelist(buildImageGenTools(ctx));
    }

    /**
     * Build the whitelist-filtered xiaoyi phone tools.
     *
     * <p>Mirrors Python {@code build_xiaoyi_phone}.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the whitelist-filtered xiaoyi phone tools
     */
    public static List<Object> buildXiaoyiPhone(Map<String, Object> params, SwarmBuildContext ctx) {
        return filterWhitelist(buildXiaoyiPhoneTools(ctx));
    }

    /**
     * Build Symphony tools for the leader; teammates get no tools.
     *
     * <p>Mirrors Python {@code build_symphony_toolkit}. Note: the Python
     * builder is <em>not</em> whitelist-filtered (it returns
     * {@code _build_symphony_tools(ctx)} directly); this preserves that.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the symphony tools (empty for non-leaders)
     */
    public static List<Object> buildSymphonyToolkit(Map<String, Object> params, SwarmBuildContext ctx) {
        return buildSymphonyTools(ctx);
    }

    /**
     * Build code-mode-exclusive tools (currently {@code acp_chat}) from the
     * config source.
     *
     * <p>Mirrors Python {@code build_code_extra_tools}. The {@code acp_chat}
     * tool is the {@code @ToolDefinition}-annotated
     * {@link AcpChatTool#acpChat(String, String, boolean)} static method; the
     * class is returned so the manifest layer can scan it.
     *
     * @param params provider params
     * @param ctx    the per-member build context
     * @return the code-extra tools (empty when {@code acp_enabled} is false)
     */
    public static List<Object> buildCodeExtraTools(Map<String, Object> params, SwarmBuildContext ctx) {
        CodeExtraToolsInput input = CodeExtraToolsInput.resolve(params, ctx);
        if (!input.isAcpEnabled()) {
            return new ArrayList<>();
        }
        try {
            return new ArrayList<>(Collections.singletonList(AcpChatTool.class));
        } catch (Exception exc) {
            log.warn("[swarm.code_extra_tools] acp_chat construction failed: {}", exc.toString());
            return new ArrayList<>();
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    /**
     * Extract the {@link ToolCard} name from a tool instance, mirroring Python
     * {@code tool.card.name}. Falls back to reflection for non-{@link Tool}
     * carriers (e.g. {@link Class} carriers returned by the single-method
     * builders, which have no card yet).
     *
     * @param tool the tool instance
     * @return the card name, or {@code null} when unavailable
     */
    private static String toolCardName(Object tool) {
        if (tool == null) {
            return null;
        }
        if (tool instanceof Tool t) {
            ToolCard card = t.getCard();
            return card != null ? card.getName() : null;
        }
        return null;
    }

    /**
     * Read a nested {@code channels.<channel>.<key>} boolean switch from config.
     *
     * @param config   the resolved config map
     * @param channel  the channel id
     * @param key      the switch key
     * @return the switch value (may be {@code null})
     */
    @SuppressWarnings("unchecked")
    private static Object readChannelSwitch(Map<String, Object> config, String channel, String key) {
        if (config == null) {
            return null;
        }
        Object channelsObj = config.get("channels");
        if (!(channelsObj instanceof Map<?, ?>)) {
            return null;
        }
        Map<String, Object> channels = (Map<String, Object>) channelsObj;
        Object channelObj = channels.get(channel);
        if (!(channelObj instanceof Map<?, ?>)) {
            return null;
        }
        return ((Map<String, Object>) channelObj).get(key);
    }

    /**
     * Return the first non-empty environment variable value among
     * {@code keys}, mirroring Python {@code os.getenv(a) or os.getenv(b)}.
     *
     * @param keys candidate env var names
     * @return the first non-empty value, or empty string
     */
    private static String firstNonEmptyEnv(String... keys) {
        for (String key : keys) {
            String value = System.getenv(key);
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return "";
    }

    /**
     * Read an environment variable as a trimmed string (empty when unset).
     *
     * @param key the env var name
     * @return the trimmed value, or empty string
     */
    private static String envStr(String key) {
        String value = System.getenv(key);
        return value == null ? "" : value.trim();
    }

    /**
     * Whether a complete dedicated video model is configured.
     *
     * <p>Mirrors Python {@code complete_multimodal_model_configured(config, "video")}.
     * Risk 9: the "complete" check (api_key + api_base + model_name) is not
     * translated in {@link MultimodalConfig} yet, so the dedicated api_key
     * check is used as the closest equivalent.
     *
     * @param config the resolved config map
     * @return {@code true} when a dedicated video model is configured
     */
    private static boolean videoModelComplete(Map<String, Object> config) {
        // TODO(multimodal-java): translate complete_multimodal_model_configured
        // and delegate here. Until then the dedicated check is the closest
        // available equivalent.
        return MultimodalConfig.dedicatedMultimodalModelConfigured(config, "video");
    }

    /**
     * List the immediate children of a directory.
     *
     * @param dir directory
     * @return list of child paths (empty on failure)
     */
    private static List<Path> listDirChildren(Path dir) {
        List<Path> children = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                children.add(entry);
            }
        } catch (Exception e) {
            return children;
        }
        return children;
    }

    /**
     * Suppress unused-import-style helper retained for parity with the Python
     * module's lowercase-locale conventions (unused today).
     */
    @SuppressWarnings("unused")
    private static Locale defaultLocale() {
        return Locale.ROOT;
    }

    @SuppressWarnings("unused")
    private static Set<String> emptySet() {
        return new HashSet<>();
    }
}
