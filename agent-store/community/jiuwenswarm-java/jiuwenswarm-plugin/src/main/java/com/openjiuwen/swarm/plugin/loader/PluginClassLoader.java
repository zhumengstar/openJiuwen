/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.Set;

/**
 * Per-plugin {@link URLClassLoader} with the delegation rules mandated by
 * the model capability plugin plan (§5.2):
 *
 * <table>
 *   <caption>Delegation</caption>
 *   <tr><th>Package prefix</th><th>Direction</th><th>Reason</th></tr>
 *   <tr><td>{@code com.openjiuwen.swarm.plugin.cordis.}</td><td>parent-first (forced)</td>
 *       <td>Kernel API must be unique; Fiber/Service identity crosses classloaders</td></tr>
 *   <tr><td>{@code com.openjiuwen.swarm.plugin.spi.}</td><td>parent-first (forced)</td>
 *       <td>Service-slot contract types must match the host's types</td></tr>
 *   <tr><td>{@code com.openjiuwen.core.foundation.llm.}</td><td>parent-first (forced)</td>
 *       <td>Model.FACTORY_REGISTRY is a static Map; an embedded copy would silently miss</td></tr>
 *   <tr><td>everything else</td><td>child-first, parent fallback</td>
 *       <td>Plugin may bundle its own Jackson / third-party versions</td></tr>
 * </table>
 *
 * <p>Two enforcement layers cooperate:
 * <ul>
 *   <li>{@link PluginJarValidator} rejects plugin JARs that bundle classes
 *   from any of the three forced-parent packages — fail at load time
 *   with an actionable message rather than silently leaking a second
 *   copy of agent-core / cordis / SPI into the JVM.</li>
 *   <li>{@link #loadClass(String, boolean)} applies the runtime rule
 *   above, mirroring the precedence documented in
 *   {@code ExtensionLoader.PluginClassLoader}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class PluginClassLoader extends URLClassLoader {

    private static final Logger LOG = LoggerFactory.getLogger(PluginClassLoader.class);

    /** Package prefixes that MUST resolve from the parent classloader only. */
    private static final String[] PARENT_FIRST_PACKAGES = new String[]{
            "com.openjiuwen.swarm.plugin.cordis.",
            "com.openjiuwen.swarm.plugin.spi.",
            "com.openjiuwen.core.foundation.llm."
    };

    private final String pluginId;

    public PluginClassLoader(String pluginId, URL[] urls, ClassLoader parent) {
        super(urls, parent);
        this.pluginId = pluginId == null ? "<unknown>" : pluginId;
    }

    /** The plugin id this loader was created for; used in error messages. */
    public String pluginId() {
        return pluginId;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            // First, check if the class has already been loaded
            Class<?> cached = findLoadedClass(name);
            if (cached != null) {
                if (resolve) resolveClass(cached);
                return cached;
            }

            if (isParentForced(name)) {
                // Parent-first enforcement: skip the local JAR entirely.
                LOG.debug("Cordis: Plugin '{}' loading class {} parent-first (forced package)", pluginId, name);
                try {
                    Class<?> parentLoaded = getParent().loadClass(name);
                    if (resolve) resolveClass(parentLoaded);
                    return parentLoaded;
                } catch (ClassNotFoundException notInParent) {
                    LOG.error("Cordis: Plugin '{}' failed to load parent-forced class {}: "
                            + "missing from host classpath", pluginId, name, notInParent);
                    throw new ClassNotFoundException(
                            "class " + name + " is in a parent-forced package but missing from host classpath "
                                    + "(plugin id=" + pluginId + ")", notInParent);
                }
            }

            // Child-first: try the plugin JAR, then fall back to parent.
            try {
                Class<?> childLoaded = findClass(name);
                if (resolve) resolveClass(childLoaded);
                LOG.debug("Cordis: Plugin '{}' loaded class {} from plugin JAR", pluginId, name);
                return childLoaded;
            } catch (ClassNotFoundException notInChild) {
                LOG.debug("Cordis: Plugin '{}' class {} not in plugin JAR, falling back to parent",
                        pluginId, name);
                Class<?> parentLoaded = getParent().loadClass(name);
                if (resolve) resolveClass(parentLoaded);
                return parentLoaded;
            }
        }
    }

    private static boolean isParentForced(String className) {
        for (String prefix : PARENT_FIRST_PACKAGES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** Package prefixes used by {@link PluginJarValidator} for hard rejection. */
    public static Set<String> forbiddenEmbeddedPackages() {
        return Set.of(PARENT_FIRST_PACKAGES);
    }
}