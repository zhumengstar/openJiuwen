/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.cli;

import com.openjiuwen.studio.dsl.fetch.bundle.OfflineBundleFetcher;
import com.openjiuwen.studio.dsl.fetch.error.FetchException;
import com.openjiuwen.studio.dsl.fetch.store.ObjectStore;
import com.openjiuwen.studio.dsl.fetch.store.ObjectStoreFactory;
import com.openjiuwen.studio.dsl.fetch.store.ObsFetchConfig;
import com.openjiuwen.studio.dsl.fetch.store.S3CompatibleObjectStore;

import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * CLI: pull Studio IR objects into a local bundle.
 *
 * <p>Default store: S3-compatible OBS ({@code --endpoint} / {@code FETCH_OBS_*}). Optional
 * {@code --obs-root} selects the filesystem mirror stub (not for production).
 *
 * @since 0.1.1
 */
public final class FetchCli {
    private static final Logger LOG = Logger.getLogger(FetchCli.class.getName());

    /**
     * Creates a new FetchCli instance.
     */
    private FetchCli() {
        throw new AssertionError("no FetchCli instances");
    }

    /**
     * Application entry point.
     *
     * @param args String[] value
     */
    public static void main(String[] args) {
        CliArgs cli = CliArgs.parse(args);
        if (cli.help) {
            printHelp();
            return;
        }
        if (cli.export == null || cli.bundleDir == null) {
            printHelp();
            throw new FetchException("FETCH_CLI_INVALID", "required: --export --bundle-dir");
        }
        runFetch(cli);
    }

    /**
     * run fetch.
     *
     * @param cli CliArgs value
     */
    private static void runFetch(CliArgs cli) {
        ObsFetchConfig s3 =
                ObsFetchConfig.fromEnvironment()
                        .withOverrides(cli.endpoint, cli.region, cli.accessKey, cli.secretKey, cli.bucket);
        ObjectStore store = ObjectStoreFactory.create(cli.obsRoot, s3);
        try {
            OfflineBundleFetcher.FetchResult result =
                    new OfflineBundleFetcher(store, cli.release).fetch(cli.export, cli.bundleDir);
            String storeName =
                    cli.obsRoot != null ? "FilesystemObjectStore" : "S3CompatibleObjectStore";
            LOG.info(
                    () -> "Fetched "
                            + result.rows().size()
                            + " IR object(s) → "
                            + result.bundleDir().toAbsolutePath()
                            + " via "
                            + storeName);
            if (result.warnings() != null) {
                for (String w : result.warnings()) {
                    LOG.warning(w);
                }
            }
        } finally {
            if (store instanceof S3CompatibleObjectStore s3Store) {
                s3Store.close();
            }
        }
    }

    /**
     * require value.
     *
     * @param args String[] value
     * @param idx int value
     * @param flag String value
     * @return String result
     */
    private static String requireValue(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new FetchException("FETCH_CLI_INVALID", "missing value for " + flag);
        }
        return args[idx];
    }

    /**
     * print help.
     */
    private static void printHelp() {
        String help =
                """
                Usage (default OBS / S3-compatible):
                  fetch --export <jsonl> --bundle-dir <dir> \
                    --endpoint <url> --bucket <name> --access-key <ak> --secret-key <sk> \
                    [--region <region>] [--release]

                Or set env: FETCH_OBS_ENDPOINT, FETCH_OBS_BUCKET, FETCH_OBS_ACCESS_KEY,
                            FETCH_OBS_SECRET_KEY [, FETCH_OBS_REGION]

                Filesystem stub (tests / local OBS mirror only — not default production):
                  fetch --export <jsonl> --obs-root <dir> --bundle-dir <dir> [--release]

                  release=false (default): use only metadata.ir_path (no fallback).
                  --release / --release=true: use only release_version.ir_path (no fallback).
                  Missing selected field → FETCH_IR_PATH_MISSING (FEAT-031 §4).
                """
                        .strip();
        LOG.info(String.join(System.lineSeparator(), help.lines().toList()));
    }

    /**
     * Mutable CLI parse result.
     *
     * @since 0.1.1
     */
    private static final class CliArgs {
        private Path export;
        private Path obsRoot;
        private Path bundleDir;
        private boolean release;
        private boolean help;
        private String endpoint;
        private String region;
        private String accessKey;
        private String secretKey;
        private String bucket;

        private CliArgs() {
            return;
        }

        static CliArgs parse(String[] args) {
            CliArgs c = new CliArgs();
            for (int i = 0; i < args.length; i++) {
                i = applyArg(c, args, i);
            }
            return c;
        }

        private static int applyArg(CliArgs c, String[] args, int i) {
            String a = args[i];
            switch (a) {
                case "--export" -> c.export = Path.of(requireValue(args, ++i, a));
                case "--obs-root" -> c.obsRoot = Path.of(requireValue(args, ++i, a));
                case "--bundle-dir" -> c.bundleDir = Path.of(requireValue(args, ++i, a));
                case "--endpoint" -> c.endpoint = requireValue(args, ++i, a);
                case "--region" -> c.region = requireValue(args, ++i, a);
                case "--access-key" -> c.accessKey = requireValue(args, ++i, a);
                case "--secret-key" -> c.secretKey = requireValue(args, ++i, a);
                case "--bucket" -> c.bucket = requireValue(args, ++i, a);
                case "--release" -> c.release = true;
                case "--release=true" -> c.release = true;
                case "--release=false" -> c.release = false;
                case "--help", "-h" -> c.help = true;
                default -> applyDefaultArg(c, a);
            }
            return i;
        }

        private static void applyDefaultArg(CliArgs c, String a) {
            if (!a.startsWith("--release=")) {
                throw new FetchException("FETCH_CLI_INVALID", "unknown arg: " + a);
            }
            String v = a.substring("--release=".length()).trim();
            if ("true".equalsIgnoreCase(v) || "1".equals(v)) {
                c.release = true;
                return;
            }
            if ("false".equalsIgnoreCase(v) || "0".equals(v)) {
                c.release = false;
                return;
            }
            throw new FetchException("FETCH_CLI_INVALID", "invalid --release value: " + v);
        }
    }
}
