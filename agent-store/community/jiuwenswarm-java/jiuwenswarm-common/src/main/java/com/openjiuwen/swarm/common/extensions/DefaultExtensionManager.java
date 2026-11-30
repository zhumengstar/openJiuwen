/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** ServiceLoader and external-JAR extension manager with explicit lifecycle semantics. */
public final class DefaultExtensionManager implements ExtensionManager {
    private static final Logger LOG = LoggerFactory.getLogger(DefaultExtensionManager.class);
    private static final String COMPATIBILITY_VERSION = "0.2.5";

    private final ExtensionRegistry registry;
    private final ClassLoader classLoader;
    private final List<ExtensionProvider> explicitProviders;
    private final ExtensionLoader externalLoader;
    private final List<BaseExtension> loaded = new ArrayList<>();
    private final Map<String, Throwable> failures = new LinkedHashMap<>();
    private final Map<BaseExtension, ExtensionSource> externalSources = new LinkedHashMap<>();
    private final List<ExtensionLoadResult> results = new ArrayList<>();
    private ExtensionLoadReport report = ExtensionLoadReport.empty();
    private boolean loadAttempted;

    public DefaultExtensionManager(ExtensionRegistry registry) {
        this(registry, Thread.currentThread().getContextClassLoader(), List.of());
    }

    public DefaultExtensionManager(ExtensionRegistry registry, ClassLoader classLoader,
            Collection<? extends ExtensionProvider> providers) {
        this.registry = registry;
        this.classLoader = classLoader == null ? DefaultExtensionManager.class.getClassLoader() : classLoader;
        this.explicitProviders = new ArrayList<>(providers == null ? List.of() : providers);
        this.externalLoader = new ExtensionLoader(this.classLoader, COMPATIBILITY_VERSION);
    }

    @Override
    public synchronized CompletableFuture<Void> loadAllExtensions() {
        if (loadAttempted) {
            return CompletableFuture.completedFuture(null);
        }
        loadAttempted = true;

        List<Candidate> builtIns = discoverBuiltIns();
        initializeCandidates(builtIns);
        loadExternalExtensions();
        report = new ExtensionLoadReport(results);
        return CompletableFuture.completedFuture(null);
    }

    private List<Candidate> discoverBuiltIns() {
        List<ExtensionProvider> providers = new ArrayList<>(explicitProviders);
        try {
            ServiceLoader.load(ExtensionProvider.class, classLoader).forEach(providers::add);
        } catch (ServiceConfigurationError error) {
            recordFailure("classpath", "classpath", error);
        }
        providers = providers.stream().distinct().sorted(Comparator.comparing(item -> item.getClass().getName())).toList();
        List<Candidate> candidates = new ArrayList<>();
        for (ExtensionProvider provider : providers) {
            try {
                Collection<? extends BaseExtension> created = provider.createExtensions(registry);
                for (BaseExtension extension : created == null ? List.<BaseExtension>of() : created) {
                    validateExtension(extension);
                    candidates.add(new Candidate(extension, "classpath", null));
                }
            } catch (RuntimeException error) {
                recordFailure(provider.getClass().getName(), "classpath", error);
            }
        }
        return candidates;
    }

    private void loadExternalExtensions() {
        List<Path> roots;
        try {
            roots = externalLoader.discoverExtensionRoots(extensionSearchPaths());
        } catch (IOException | RuntimeException error) {
            recordFailure("external-discovery", "external", error);
            return;
        }

        Map<String, ExtensionSource> sources = new LinkedHashMap<>();
        for (Path root : roots) {
            ExtensionSource source = null;
            try {
                source = externalLoader.open(root);
                String id = source.manifest().getId();
                if (loadedVersion(id) != null || sources.containsKey(id)) {
                    throw new IllegalArgumentException("duplicate extension id: " + id);
                }
                sources.put(id, source);
            } catch (IOException | RuntimeException error) {
                closeQuietly(source);
                recordFailure(root.getFileName().toString(), "external:" + root.getFileName(), error);
            }
        }

        Map<String, Candidate> candidates = new LinkedHashMap<>();
        for (Map.Entry<String, ExtensionSource> entry : sources.entrySet()) {
            ExtensionSource source = entry.getValue();
            try {
                List<BaseExtension> created = new ArrayList<>();
                for (ExtensionProvider provider : source.providers()) {
                    Collection<? extends BaseExtension> extensions = provider.createExtensions(registry);
                    if (extensions != null) {
                        created.addAll(extensions);
                    }
                }
                if (created.size() != 1) {
                    throw new IllegalArgumentException("external extension must create exactly one extension");
                }
                BaseExtension extension = created.getFirst();
                validateExtension(extension);
                if (!entry.getKey().equals(extension.getMetadata().getId())
                        || !source.manifest().getVersion().equals(extension.getMetadata().getVersion())) {
                    throw new IllegalArgumentException("provider metadata does not match extension.yaml");
                }
                candidates.put(entry.getKey(), new Candidate(extension, source.origin(), source));
            } catch (RuntimeException error) {
                recordFailure(entry.getKey(), source.origin(), error);
                closeQuietly(source);
            }
        }
        initializeCandidates(new ArrayList<>(candidates.values()));
    }

    /** Initialize every satisfiable candidate and isolate missing dependencies/cycles. */
    private void initializeCandidates(List<Candidate> candidates) {
        Map<String, Candidate> remaining = new LinkedHashMap<>();
        for (Candidate candidate : candidates.stream()
                .sorted(Comparator.comparing(item -> item.extension().getMetadata().getId())).toList()) {
            String id = candidate.extension().getMetadata().getId();
            if (loadedVersion(id) != null || remaining.containsKey(id)) {
                recordFailure(id, candidate.origin(), new IllegalArgumentException("duplicate extension id: " + id));
                closeQuietly(candidate.source());
                continue;
            }
            remaining.put(id, candidate);
        }

        boolean progressed;
        do {
            progressed = false;
            for (String id : new ArrayList<>(remaining.keySet())) {
                Candidate candidate = remaining.get(id);
                DependencyState state = dependencyState(candidate.extension(), remaining.keySet());
                if (state == DependencyState.MISSING_OR_INVALID) {
                    recordFailure(id, candidate.origin(),
                            new IllegalStateException("missing or incompatible extension dependency"));
                    closeQuietly(candidate.source());
                    remaining.remove(id);
                    progressed = true;
                } else if (state == DependencyState.READY) {
                    if (initialize(candidate)) {
                        loaded.add(candidate.extension());
                        registry.registerExtension(candidate.extension());
                        if (candidate.source() != null) {
                            externalSources.put(candidate.extension(), candidate.source());
                        }
                        results.add(new ExtensionLoadResult(id, ExtensionLoadStatus.LOADED,
                                candidate.origin(), "initialized"));
                    }
                    remaining.remove(id);
                    progressed = true;
                }
            }
        } while (progressed && !remaining.isEmpty());

        for (Candidate candidate : remaining.values()) {
            String id = candidate.extension().getMetadata().getId();
            recordFailure(id, candidate.origin(), new IllegalStateException("extension dependency cycle"));
            closeQuietly(candidate.source());
        }
    }

    private boolean initialize(Candidate candidate) {
        String id = candidate.extension().getMetadata().getId();
        try {
            ExtensionLoader.validateConfig(candidate.extension().getMetadata(), extensionSettings(id));
            CompletableFuture<Void> future = candidate.extension().initialize(registry.getConfig());
            if (future != null) {
                future.join();
            }
            LOG.info("Loaded extension {} {} from {}", id,
                    candidate.extension().getMetadata().getVersion(), candidate.origin());
            return true;
        } catch (RuntimeException error) {
            recordFailure(id, candidate.origin(), unwrap(error));
            closeQuietly(candidate.source());
            return false;
        }
    }

    private Object extensionSettings(String id) {
        Object rawExtensions = registry.getConfig().config().get("extensions");
        if (!(rawExtensions instanceof Map<?, ?> extensions)) return Map.of();
        Object configurations = extensions.get("config");
        if (configurations instanceof Map<?, ?> configMap && configMap.containsKey(id)) {
            return configMap.get(id);
        }
        Object direct = extensions.get(id);
        return direct == null ? Map.of() : direct;
    }

    private DependencyState dependencyState(BaseExtension extension, Set<String> pendingIds) {
        for (Map.Entry<String, String> dependency : extension.getMetadata().getDependencies().entrySet()) {
            String actual = loadedVersion(dependency.getKey());
            if (actual != null) {
                if (!ExtensionLoader.isVersionSatisfied(actual, dependency.getValue())) {
                    return DependencyState.MISSING_OR_INVALID;
                }
            } else if (!pendingIds.contains(dependency.getKey())) {
                return DependencyState.MISSING_OR_INVALID;
            } else {
                return DependencyState.WAITING;
            }
        }
        return DependencyState.READY;
    }

    private String loadedVersion(String id) {
        return loaded.stream().filter(item -> id.equals(item.getMetadata().getId()))
                .map(item -> item.getMetadata().getVersion()).findFirst().orElse(null);
    }

    private static void validateExtension(BaseExtension extension) {
        if (extension == null) {
            throw new IllegalArgumentException("extension provider returned null");
        }
        extension.getMetadata().validate();
    }

    @SuppressWarnings("unchecked")
    private List<Path> extensionSearchPaths() {
        Object extensions = registry.getConfig().config().get("extensions");
        if (!(extensions instanceof Map<?, ?> extensionConfig)) {
            return List.of();
        }
        Object raw = extensionConfig.get("extension_dirs");
        if (!(raw instanceof String configured)) {
            return List.of();
        }
        Set<Path> paths = new LinkedHashSet<>();
        for (String item : configured.split(";")) {
            if (!item.isBlank()) {
                paths.add(Path.of(item.trim()).toAbsolutePath().normalize());
            }
        }
        return List.copyOf(paths);
    }

    private void recordFailure(String id, String origin, Throwable error) {
        Throwable unwrapped = unwrap(error);
        failures.put(id, unwrapped);
        results.add(new ExtensionLoadResult(id, ExtensionLoadStatus.FAILED, origin, diagnostic(unwrapped)));
        LOG.error("Extension {} from {} failed: {}", id, origin, diagnostic(unwrapped));
    }

    private static String diagnostic(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return message.replaceAll("(?i)(token|password|secret|authorization)\\s*[=:]\\s*\\S+", "$1=<redacted>");
    }

    @Override
    public synchronized CompletableFuture<Void> shutdownAllExtensions() {
        List<BaseExtension> reverse = new ArrayList<>(loaded);
        Collections.reverse(reverse);
        for (BaseExtension extension : reverse) {
            try {
                CompletableFuture<Void> future = extension.shutdown();
                if (future != null) {
                    future.join();
                }
            } catch (RuntimeException error) {
                LOG.warn("Extension {} shutdown failed: {}", extension.getMetadata().getId(), diagnostic(unwrap(error)));
            } finally {
                registry.unregisterExtension(extension.getMetadata().getId());
                closeQuietly(externalSources.remove(extension));
            }
        }
        loaded.clear();
        externalLoader.close();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public synchronized List<ExtensionMetadata> listExtensions() {
        return loaded.stream().map(BaseExtension::getMetadata).toList();
    }

    @Override
    public synchronized ExtensionLoadReport getLoadReport() {
        return report;
    }

    public synchronized Map<String, Throwable> getFailures() {
        return Map.copyOf(failures);
    }

    private static void closeQuietly(ExtensionSource source) {
        if (source == null) {
            return;
        }
        try {
            source.close();
        } catch (IOException ignored) {
            // Best effort; the diagnostic for the primary load failure is more useful.
        }
    }

    private static Throwable unwrap(Throwable error) {
        return error.getCause() == null ? error : error.getCause();
    }

    private record Candidate(BaseExtension extension, String origin, ExtensionSource source) { }
    private enum DependencyState { READY, WAITING, MISSING_OR_INVALID }
}
