/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiResponsePart;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiValidationResult;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.MiniJsonReader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A2UI schema + runtime semantic validation.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/validator.py}. The Java
 * port implements every helper and the public
 * {@code validateA2uiMessages} / {@code validateA2uiResponse}
 * functions. The SDK's {@code catalog.validator.validate} call is
 * wrapped so it can be plugged in when the catalog becomes
 * available; today it is a no-op that the caller can override.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Path normalisation + component index helpers: migrated
 *       with real bodies.</li>
 *   <li>Template + image semantic checks: migrated with real
 *       bodies (raises the same ValueError messages as the
 *       Python).</li>
 *   <li>{@code validateA2uiMessages} / {@code validateA2uiResponse}:
 *       public entry points; the catalog call is pluggable
 *       (default no-op).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiValidator {

    private static final Logger LOG = LoggerFactory.getLogger(A2uiValidator.class);

    private A2uiValidator() {
    }

    // ── Path normalisation ──

    /** Normalise a data path to the canonical form. Mirrors Python's
     * {@code _normalize_data_path}. */
    public static String normalizeDataPath(Object path) {
        if (!(path instanceof String s) || s.strip().isEmpty() || s.equals("/")) {
            return "/";
        }
        return "/" + s.strip().replaceAll("^/+", "").replaceAll("/+$", "");
    }

    /** Join a base path with a key. */
    public static String joinDataPath(String basePath, String key) {
        String normalized = normalizeDataPath(basePath);
        if (".".equals(key)) {
            return normalized;
        }
        if ("/".equals(normalized)) {
            return "/" + key;
        }
        return normalized + "/" + key;
    }

    // ── Value-map key uniqueness ──

    /**
     * Throw if a {@code dataModelUpdate.contents} tree contains
     * duplicate keys at the same path. Mirrors Python's
     * {@code _validate_value_map_keys}.
     */
    public static void validateValueMapKeys(Object entries, String path) {
        if (!(entries instanceof List<?> list)) {
            return;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> m)) {
                continue;
            }
            Object key = m.get("key");
            if (!(key instanceof String s)) {
                continue;
            }
            if (!seen.add(s)) {
                throw new IllegalStateException(
                        "Duplicate dataModelUpdate key at " + path + ": " + s);
            }
            Object nested = m.get("valueMap");
            if (nested instanceof List<?>) {
                validateValueMapKeys(nested, joinDataPath(path, s));
            }
        }
    }

    // ── Data model indexing ──

    /** Build a path -> entries index over a list of A2UI messages.
     * Mirrors Python's {@code _build_data_model_index}. */
    public static Map<String, List<Map<String, Object>>> buildDataModelIndex(
            List<Map<String, Object>> messages) {
        Map<String, List<Map<String, Object>>> index = new LinkedHashMap<>();
        if (messages == null) {
            return index;
        }
        for (Map<String, Object> message : messages) {
            Object update = message.get("dataModelUpdate");
            if (!(update instanceof Map<?, ?> updateMap)) {
                continue;
            }
            String path = normalizeDataPath(updateMap.get("path"));
            indexDataModelEntries(updateMap.get("contents"), path, index);
        }
        return index;
    }

    private static void indexDataModelEntries(
            Object entries, String path,
            Map<String, List<Map<String, Object>>> index) {
        if (!(entries instanceof List<?> list)) {
            return;
        }
        index.put(normalizeDataPath(path), toMapList(list));
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> m)) {
                continue;
            }
            Object key = m.get("key");
            Object nested = m.get("valueMap");
            if (key instanceof String s && nested instanceof List<?>) {
                indexDataModelEntries(nested, joinDataPath(path, s), index);
            }
        }
    }

    // ── Component template / reference helpers ──

    /** Walk a value tree and yield every nested 'template' dict. */
    public static List<Map<String, Object>> iterTemplates(Object value) {
        List<Map<String, Object>> templates = new ArrayList<>();
        if (value instanceof Map<?, ?> m) {
            Object template = m.get("template");
            if (template instanceof Map<?, ?> tmpl) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) tmpl;
                templates.add(cast);
            }
            for (Object nested : m.values()) {
                templates.addAll(iterTemplates(nested));
            }
        } else if (value instanceof List<?> list) {
            for (Object nested : list) {
                templates.addAll(iterTemplates(nested));
            }
        }
        return templates;
    }

    /** Recursively find component-id references inside a value. */
    public static List<String> iterComponentReferences(Object value, Set<String> componentIds) {
        List<String> refs = new ArrayList<>();
        if (value instanceof String s) {
            if (componentIds.contains(s)) {
                refs.add(s);
            }
        } else if (value instanceof Map<?, ?> m) {
            Object explicitList = m.get("explicitList");
            if (explicitList instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String s && componentIds.contains(s)) {
                        refs.add(s);
                    }
                }
            }
            Object template = m.get("template");
            if (template instanceof Map<?, ?> tmpl) {
                Object cid = tmpl.get("componentId");
                if (cid instanceof String s && componentIds.contains(s)) {
                    refs.add(s);
                }
            }
            for (Object nested : m.values()) {
                refs.addAll(iterComponentReferences(nested, componentIds));
            }
        } else if (value instanceof List<?> list) {
            for (Object nested : list) {
                refs.addAll(iterComponentReferences(nested, componentIds));
            }
        }
        return refs;
    }

    /** DFS visit of the component subtree starting at
     * {@code rootComponentId}, yielding ids in visit order. */
    public static List<String> componentSubtreeIds(
            String rootComponentId, Map<String, Map<String, Object>> componentsById) {
        List<String> ordered = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        List<String> stack = new ArrayList<>();
        stack.add(rootComponentId);
        Set<String> known = componentsById.keySet();
        while (!stack.isEmpty()) {
            String cid = stack.remove(stack.size() - 1);
            if (visited.contains(cid) || !known.contains(cid)) {
                continue;
            }
            visited.add(cid);
            ordered.add(cid);
            List<String> refs = iterComponentReferences(
                    componentsById.get(cid), known);
            // reverse to match the Python stack.append(reversed(refs))
            for (int i = refs.size() - 1; i >= 0; i--) {
                stack.add(refs.get(i));
            }
        }
        return ordered;
    }

    /** Walk a value tree collecting every 'path' string (excluding
     * keys named 'dataBinding'). */
    public static List<String> iterBindingPaths(Object value) {
        List<String> paths = new ArrayList<>();
        if (value instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> entry : m.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object nested = entry.getValue();
                if ("dataBinding".equals(key)) {
                    continue;
                }
                if ("path".equals(key) && nested instanceof String s) {
                    paths.add(s);
                    continue;
                }
                paths.addAll(iterBindingPaths(nested));
            }
        } else if (value instanceof List<?> list) {
            for (Object nested : list) {
                paths.addAll(iterBindingPaths(nested));
            }
        }
        return paths;
    }

    /** Whether a value tree contains any 'template' dict. */
    public static boolean componentHasTemplate(Object value) {
        return !iterTemplates(value).isEmpty();
    }

    /** Whether the given data path is valid for a template item. */
    public static boolean isValidTemplateItemPath(String path) {
        if (!path.startsWith("/")) {
            return true;
        }
        return path.equals("/item")
                || path.equals("/text")
                || path.equals("/label")
                || path.startsWith("/item/")
                || path.startsWith("/text/")
                || path.startsWith("/label/");
    }

    /** Whether a template path requires the data model entry to be
     * an object-like item (nested valueMap). */
    public static boolean templatePathRequiresObjectItem(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) {
            return false;
        }
        String normalized = path;
        for (String prefix : new String[]{"/item/", "./", "/"}) {
            if (normalized.startsWith(prefix)) {
                normalized = normalized.substring(prefix.length());
                break;
            }
        }
        return !normalized.isEmpty()
                && !".".equals(normalized)
                && !"item".equals(normalized)
                && !"text".equals(normalized)
                && !"label".equals(normalized);
    }

    /** Whether a single dataModelUpdate entry is object-like
     * (either has a valueMap, or valueString parses to a JSON
     * object). */
    public static boolean entryIsObjectLike(Map<String, Object> entry) {
        if (entry.get("valueMap") instanceof List<?>) {
            return true;
        }
        Object value = entry.get("valueString");
        if (value instanceof String s) {
            try {
                Object parsed = MiniJsonReader.read(s);
                return parsed instanceof Map<?, ?>;
            } catch (Exception ex) {
                return false;
            }
        }
        return false;
    }

    /** Walk a message list collecting every Image literal-string URL. */
    public static List<String> iterImageUrlLiterals(Object value) {
        List<String> urls = new ArrayList<>();
        if (value instanceof Map<?, ?> m) {
            Object image = m.get("Image");
            if (image instanceof Map<?, ?> img) {
                Object url = img.get("url");
                if (url instanceof Map<?, ?> urlMap) {
                    Object ls = urlMap.get("literalString");
                    if (ls instanceof String s) {
                        urls.add(s);
                    }
                }
            }
            for (Object nested : m.values()) {
                urls.addAll(iterImageUrlLiterals(nested));
            }
        } else if (value instanceof List<?> list) {
            for (Object nested : list) {
                urls.addAll(iterImageUrlLiterals(nested));
            }
        }
        return urls;
    }

    // ── Semantic validators ──

    private static void validateImageRuntimeSemantics(List<Map<String, Object>> messages) {
        for (String url : iterImageUrlLiterals(messages)) {
            if (url.startsWith("https://upload.wikimedia.org/wikipedia/commons/thumb/")) {
                throw new IllegalStateException(
                        "A2UI Image.url must use a stable image URL. Hard-coded "
                                + "Wikimedia thumbnail URLs are often guessed and can return 404; "
                                + "use a verified HTTPS image URL or a Wikimedia Commons "
                                + "Special:FilePath URL instead.");
            }
        }
    }

    private static void validateTemplateRuntimeSemantics(
            List<Map<String, Object>> messages) {
        Map<String, List<Map<String, Object>>> dataModelIndex = buildDataModelIndex(messages);
        // 1) duplicate key check
        for (Map<String, Object> message : messages) {
            Object update = message.get("dataModelUpdate");
            if (update instanceof Map<?, ?> updateMap) {
                validateValueMapKeys(updateMap.get("contents"),
                        normalizeDataPath(updateMap.get("path")));
            }
        }
        // 2) per-component template / dataBinding check
        for (Map<String, Object> message : messages) {
            Object surfaceUpdate = message.get("surfaceUpdate");
            if (!(surfaceUpdate instanceof Map<?, ?> su)) {
                continue;
            }
            Object componentsObj = su.get("components");
            if (!(componentsObj instanceof List<?> components)) {
                continue;
            }
            Map<String, Map<String, Object>> componentsById = new LinkedHashMap<>();
            for (Object c : components) {
                if (c instanceof Map<?, ?> cm && cm.get("id") instanceof String id) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cast = (Map<String, Object>) cm;
                    componentsById.put(id, cast);
                }
            }
            for (Map<String, Object> component : componentsById.values()) {
                for (Map<String, Object> template : iterTemplates(component)) {
                    Object templateComponentId = template.get("componentId");
                    Object dataBinding = template.get("dataBinding");
                    if (!(templateComponentId instanceof String tcid)
                            || !(dataBinding instanceof String db)) {
                        continue;
                    }
                    List<String> paths = new ArrayList<>();
                    for (String cid : componentSubtreeIds(tcid, componentsById)) {
                        if (componentHasTemplate(componentsById.get(cid))) {
                            throw new IllegalStateException(
                                    "A2UI v0.8 nested templates are not supported by the "
                                            + "Web renderer; found a template inside template "
                                            + tcid + ". Flatten repeated item content into fields "
                                            + "on the outer item, or use explicit child components "
                                            + "inside the template.");
                        }
                        paths.addAll(iterBindingPaths(componentsById.get(cid)));
                    }
                    String bindingPath = normalizeDataPath(db);
                    for (String path : paths) {
                        if (!isValidTemplateItemPath(path)) {
                            throw new IllegalStateException(
                                    "A2UI template component paths must be item-relative; "
                                            + "found '" + path + "' under template " + tcid
                                            + ". Use paths like 'name', 'price', or '/item/name' so "
                                            + "the React renderer can resolve the clicked item's "
                                            + "data.");
                        }
                    }
                    List<Map<String, Object>> entries = dataModelIndex.get(bindingPath);
                    if (entries == null
                            || paths.stream().noneMatch(p -> templatePathRequiresObjectItem(p))) {
                        continue;
                    }
                    List<Object> primitiveKeys = new ArrayList<>();
                    for (Map<String, Object> e : entries) {
                        if (!entryIsObjectLike(e)) {
                            primitiveKeys.add(e.get("key"));
                        }
                    }
                    if (!primitiveKeys.isEmpty()) {
                        throw new IllegalStateException(
                                "A2UI template dataBinding must resolve to a collection of "
                                        + "item objects; " + bindingPath + " contains primitive "
                                        + "entries " + primitiveKeys + ". Encode repeated items as "
                                        + "one collection key with indexed valueMap entries, for "
                                        + "example key \"0\", key \"1\", each containing a nested "
                                        + "valueMap.");
                    }
                }
            }
        }
    }

    // ── Public entry points ──

    /**
     * Validate a list of A2UI messages. Calls the (optional) catalog
     * validator, then the template + image runtime checks.
     */
    public static void validateA2uiMessages(
            List<Map<String, Object>> messages,
            Consumer<List<Map<String, Object>>> catalogValidator) {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalStateException("A2UI message list is empty");
        }
        if (catalogValidator != null) {
            catalogValidator.accept(messages);
        }
        validateTemplateRuntimeSemantics(messages);
        validateImageRuntimeSemantics(messages);
    }

    /**
     * Validate a full A2UI response string. Iterates tagged
     * blocks + the parsed response, validating each block's
     * message list. Returns a {@link A2uiValidationResult}.
     */
    public static A2uiValidationResult validateA2uiResponse(
            String content,
            Function<String, List<A2uiResponsePart>> parseResponse,
            Consumer<List<Map<String, Object>>> validateMessages) {
        try {
            String text = content == null ? "" : content;
            List<int[]> tagged = A2uiParser.iterTaggedBlockBodies(text);
            if (!tagged.isEmpty()) {
                for (int[] block : tagged) {
                    int blockIndex = block[0];
                    int bodyStart = block[1];
                    int bodyEnd = block.length > 2 ? block[2] : text.length();
                    String body = text.substring(bodyStart, bodyEnd);
                    Object parsed;
                    try {
                        parsed = MiniJsonReader.read(body.strip());
                    } catch (Exception ex) {
                        return new A2uiValidationResult(false,
                                "A2UI block " + blockIndex + " at $: invalid JSON ("
                                        + ex.getMessage() + ")");
                    }
                    List<Map<String, Object>> messages = A2uiParser.coerceMessageList(parsed);
                    if (messages == null) {
                        return new A2uiValidationResult(false,
                                "A2UI block " + blockIndex + " at $: expected an A2UI 0.8 "
                                        + "server-to-client message list");
                    }
                    try {
                        validateA2uiMessages(messages, validateMessages);
                    } catch (Exception ex) {
                        return new A2uiValidationResult(false,
                                "A2UI block " + blockIndex + ": " + ex.getMessage());
                    }
                }
                return new A2uiValidationResult(true, "");
            }
            for (var part : parseResponse.apply(text)) {
                if (part.kind() == com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.ResponsePartKind.A2UI) {
                    validateA2uiMessages(part.messages(), validateMessages);
                }
            }
            return new A2uiValidationResult(true, "");
        } catch (Exception ex) {
            LOG.debug("[A2uiValidator] validation failed: {}", ex.getMessage());
            return new A2uiValidationResult(false, ex.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toMapList(List<?> raw) {
        List<Map<String, Object>> out = new ArrayList<>(raw.size());
        for (Object o : raw) {
            if (o instanceof Map<?, ?>) {
                out.add((Map<String, Object>) o);
            }
        }
        return out;
    }
}
