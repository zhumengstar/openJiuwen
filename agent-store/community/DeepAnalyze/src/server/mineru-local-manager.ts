// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze - MinerU Local Container Lifecycle Manager
// Manages the MinerU Docker container for local PDF parsing via magic-pdf.
// Container lifecycle manager for the local MinerU service.
// =============================================================================

import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { COMPOSE_DEV_FILE as COMPOSE_FILE } from "../core/paths.js";
import { composeCli } from "./docker-compose-cli.ts";
import { checkMinerUHealth } from "../services/document-processors/mineru-health.js";
import { logWarn } from "../utils/logger.js";

const execFileAsync = promisify(execFile);

const SERVICE_NAME = "mineru";
const DEFAULT_PORT = 8001;
const MINERU_CPU_IMAGE = "da/mineru:0.7.6-cpu";
const MINERU_GPU_IMAGE = "da/mineru:0.7.6-gpu";
const MINERU_HOST = process.env.MINERU_HOST || "127.0.0.1";
const HEALTH_BASE_URL = process.env.MINERU_HEALTH_BASE_URL || `http://${MINERU_HOST}:${DEFAULT_PORT}`;
const HEALTH_URL = process.env.MINERU_HEALTH_URL || `${HEALTH_BASE_URL}/v1/health`;
const HEALTH_WAIT_TIMEOUT_MS = Number(process.env.MINERU_HEALTH_TIMEOUT_MS || 180000);
const HEALTH_POLL_INTERVAL_MS = 3000;
const LOCAL_API_URL = process.env.MINERU_API_URL || "http://mineru:8001";
const SHARED_API_URL = process.env.MINERU_SHARED_API_URL || LOCAL_API_URL;

export function getMinerULocalApiUrl(): string {
  return LOCAL_API_URL;
}

export function getMinerUSharedApiUrl(): string {
  return SHARED_API_URL;
}

export function stopMinerULocalContainerInBackground(): void {
  void stopMinerULocalContainer()
    .then((info) => {
      if (info.status === "error") {
        logWarn(`[mineru] background stop failed: ${info.error ?? "unknown error"}`);
      }
    })
    .catch((err: unknown) => {
      logWarn(`[mineru] background stop failed: ${err instanceof Error ? err.message : String(err)}`);
    });
}

export type MinerULocalStatus = "running" | "stopped" | "unavailable" | "error";

export interface MinerULocalInfo {
  status: MinerULocalStatus;
  containerId?: string;
  port: number;
  healthUrl: string;
  device?: "cpu" | "cuda";
  error?: string;
}

async function isDockerAvailable(): Promise<boolean> {
  try {
    await execFileAsync("docker", ["--version"], { timeout: 5000 });
    return true;
  } catch {
    return false;
  }
}

function mineruImage(gpuRequired: boolean): string {
  return gpuRequired ? MINERU_GPU_IMAGE : MINERU_CPU_IMAGE;
}

async function imageExists(image: string): Promise<boolean> {
  try {
    await execFileAsync("docker", ["image", "inspect", image], { timeout: 10000 });
    return true;
  } catch {
    return false;
  }
}

async function probeHealth(): Promise<boolean> {
  if (process.env.MINERU_HEALTH_URL) {
    try {
      const response = await fetch(HEALTH_URL, { signal: AbortSignal.timeout(5000) });
      return response.ok;
    } catch {
      return false;
    }
  }
  return (await checkMinerUHealth(HEALTH_BASE_URL, 5000)).healthy;
}

async function waitForHealth(): Promise<boolean> {
  const deadline = Date.now() + HEALTH_WAIT_TIMEOUT_MS;
  while (Date.now() < deadline) {
    if (await probeHealth()) { return true; }
    await new Promise((resolve) => setTimeout(resolve, HEALTH_POLL_INTERVAL_MS));
  }
  return false;
}

export async function getMinerULocalStatus(): Promise<MinerULocalInfo> {
  if (!(await isDockerAvailable())) {
    return {
      status: "unavailable",
      port: DEFAULT_PORT,
      healthUrl: HEALTH_URL,
      error: "Docker not available",
    };
  }
  try {
    const cli = await composeCli();
    const { stdout } = await execFileAsync(
      cli.binary,
      [...cli.args, "-f", COMPOSE_FILE, "ps", "--format", "json", SERVICE_NAME],
      { timeout: 10000 },
    );
    if (!stdout.trim()) {
      return { status: "stopped", port: DEFAULT_PORT, healthUrl: HEALTH_URL };
    }
    const line = stdout.trim().split("\n")[0];
    const info = JSON.parse(line);
    if (info.State === "running") {
      const healthy = await probeHealth();
      return {
        status: healthy ? "running" : "error",
        containerId: info.Id,
        port: DEFAULT_PORT,
        healthUrl: HEALTH_URL,
        device: process.env.MINERU_DEVICE === "cuda" ? "cuda" : "cpu",
        error: healthy ? undefined : "MinerU container is running but its health check failed",
      };
    }
    return { status: "stopped", port: DEFAULT_PORT, healthUrl: HEALTH_URL };
  } catch (err: any) {
    return {
      status: "error",
      port: DEFAULT_PORT,
      healthUrl: HEALTH_URL,
      error: err?.message,
    };
  }
}

export async function startMinerULocalContainer(
  gpuRequired = false,
): Promise<MinerULocalInfo> {
  if (!(await isDockerAvailable())) {
    return {
      status: "unavailable",
      port: DEFAULT_PORT,
      healthUrl: HEALTH_URL,
      error: "Docker not available",
    };
  }
  try {
    const image = mineruImage(gpuRequired);
    const shouldBuild = !(await imageExists(image));
    const env = {
      ...process.env,
      MINERU_DEVICE: gpuRequired ? "cuda" : "cpu",
      MINERU_IMAGE: image,
    };
    const cli = await composeCli();
    await execFileAsync(
      cli.binary,
      [
        ...cli.args,
        "-f",
        COMPOSE_FILE,
        "--profile",
        "mineru",
        "up",
        "-d",
        ...(shouldBuild ? ["--build"] : []),
        SERVICE_NAME,
      ],
      { timeout: 1200000, env }, // First image build can be slow; callers run this as a background job.
    );
    const healthy = await waitForHealth();
    if (!healthy) {
      return {
        status: "error",
        port: DEFAULT_PORT,
      healthUrl: HEALTH_URL,
        device: gpuRequired ? "cuda" : "cpu",
        error: "MinerU did not become healthy before timeout",
      };
    }
    return {
      status: "running",
      port: DEFAULT_PORT,
        healthUrl: HEALTH_URL,
      device: gpuRequired ? "cuda" : "cpu",
    };
  } catch (err: any) {
    return {
      status: "error",
      port: DEFAULT_PORT,
      healthUrl: HEALTH_URL,
      error: err?.message,
    };
  }
}

export async function stopMinerULocalContainer(): Promise<MinerULocalInfo> {
  if (!(await isDockerAvailable())) {
    return {
      status: "unavailable",
      port: DEFAULT_PORT,
        healthUrl: HEALTH_URL,
      error: "Docker not available",
    };
  }
  try {
    const cli = await composeCli();
    await execFileAsync(
      cli.binary,
      [...cli.args, "-f", COMPOSE_FILE, "stop", SERVICE_NAME],
      { timeout: 30000 },
    );
    return { status: "stopped", port: DEFAULT_PORT, healthUrl: HEALTH_URL };
  } catch (err: any) {
    return {
      status: "error",
      port: DEFAULT_PORT,
      healthUrl: HEALTH_URL,
      error: err?.message,
    };
  }
}
