#!/bin/bash


# Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
# SPDX-License-Identifier: Apache-2.0
# Licensed under the Apache License, Version 2.0 — see LICENSE for details.

# Start DeepAnalyze server with HTTP proxy for web_fetch tool
# The proxy env vars are saved before main.ts clears them
#
# Usage:
#   HTTP_PROXY=http://127.0.0.1:7897 HTTPS_PROXY=http://127.0.0.1:7897 ./start-with-proxy.sh
# Or set them in your .env file

export HTTP_PROXY="${HTTP_PROXY:?请设置 HTTP_PROXY 环境变量，例如 http://127.0.0.1:7897}"
export HTTPS_PROXY="${HTTPS_PROXY:-$HTTP_PROXY}"

echo "[start] Starting DeepAnalyze with proxy $HTTP_PROXY"
exec npx tsx src/main.ts
