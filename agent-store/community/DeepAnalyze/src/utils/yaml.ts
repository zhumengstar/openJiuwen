// Portions Copyright (c) 2026 YCYi
// SPDX-License-Identifier: MIT
// Source: OpenAGt v1.20.0, src/utils/yaml.ts
// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * YAML parsing wrapper.
 *
 * Uses Bun.YAML (built-in, zero-cost) when running under Bun, otherwise falls
 * back to the `yaml` npm package via a top-level import.
 */
import { parse as yamlParse } from 'yaml'

export function parseYaml(input: string): unknown {
  if (typeof Bun !== 'undefined') {
    return Bun.YAML.parse(input)
  }
  return yamlParse(input)
}
