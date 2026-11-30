/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Hard rejection layer for plugin JARs: walks every {@code .class} entry
 * and refuses the JAR if it embeds classes in any parent-forced package.
 *
 * <p>This is the pre-load half of the rule whose runtime half lives in
 * {@link PluginClassLoader#loadClass}. Failing at the entry-point check
 * gives the loader a stable error message ("plugin 'x' embeds forbidden
 * package 'com.openjiuwen.swarm.plugin.cordis.'; rebuild it as a thin JAR with provided-scope
 * dependencies") rather than a runtime NoClassDefFoundError deep inside
 * a Cordis fiber.
 */
public final class PluginJarValidator {

    private static final Logger LOG = LoggerFactory.getLogger(PluginJarValidator.class);

    private PluginJarValidator() {
    }

    /**
     * Walk every class entry in the JAR. Throws
     * {@link ForbiddenEmbeddedPackageException} at the first offending
     * entry; otherwise returns silently.
     */
    public static void validate(JarFile jar, String pluginId) throws IOException {
        LOG.debug("Cordis: Validating plugin JAR {} against forbidden embedded packages", jar.getName());
        Set<String> forbidden = PluginClassLoader.forbiddenEmbeddedPackages();
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            String name = entry.getName();
            if (!name.endsWith(".class") || entry.isDirectory()) {
                continue;
            }
            String className = name.replace('/', '.').replaceAll("\\.class$", "");
            for (String prefix : forbidden) {
                if (className.startsWith(prefix)) {
                    LOG.error("Cordis: Plugin '{}' embeds forbidden package '{}' (class {}); rejecting JAR {}",
                            pluginId, prefix, className, jar.getName());
                    throw new ForbiddenEmbeddedPackageException(
                            "plugin '" + pluginId + "' embeds forbidden package '"
                                    + prefix + "' (class " + className + "); "
                                    + "rebuild the JAR with provided-scope dependencies so the host classpath "
                                    + "supplies these classes");
                }
            }
        }
        LOG.debug("Cordis: Plugin JAR {} passed forbidden-package validation", jar.getName());
    }

    /**
     * Best-effort deterministic SHA-256 of the JAR bytes for cached
     * digest checks at extraction time. The actual
     * {@link com.openjiuwen.swarm.plugin.spi.PluginManifest} validation
     * is done by {@link PluginManifestLoader}.
     */
    public static String sha256(JarFile jar) throws IOException {
        java.security.MessageDigest digest;
        try {
            digest = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 not available", e);
        }
        byte[] buffer = new byte[8192];
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            try (InputStream in = jar.getInputStream(entry)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}