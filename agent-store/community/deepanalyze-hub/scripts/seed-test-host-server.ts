// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Seed a host_servers row pointing to the local machine, for use by
 * A5 live B-mode smoke tests.
 *
 * Idempotent: deletes seed-test-host-local first.
 * Requires: ~/.ssh/id_ed25519 (or TEST_SSH_PRIVATE_KEY_PATH) readable,
 *           and sshd running on localhost:22.
 *
 * Usage:
 *   bun run scripts/seed-test-host-server.ts
 *
 * Env:
 *   TEST_SSH_PRIVATE_KEY_PATH  override path to private key
 *                              (default: ~/.ssh/id_ed25519)
 *   HUB_DATA_KEY               encryption key (must match runtime;
 *                              falls back to HUB_CONFIG.auth.jwtSecret)
 */

import { query, closePool } from "../src/store/pg.ts";
import { encryptString } from "../src/core/crypto.ts";
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";

const HOST_ID = "seed-test-host-local";
const HOSTNAME = "test-host-local";

async function main(): Promise<void> {
  if (process.env.NODE_ENV === "production") {
    console.error("❌ seed script refused in production environment");
    process.exit(1);
  }

  const keyPath = process.env.TEST_SSH_PRIVATE_KEY_PATH
    ?? join(homedir(), ".ssh", "id_ed25519");

  let privateKeyPem: string;
  try {
    privateKeyPem = readFileSync(keyPath, "utf8");
  } catch (e) {
    console.error(`❌ Cannot read SSH private key at ${keyPath}`);
    console.error(`   Set TEST_SSH_PRIVATE_KEY_PATH to override.`);
    process.exit(2);
  }

  console.log(`🔐 Encrypting private key from ${keyPath}...`);
  // encryptString returns base64(iv[12] | authTag[16] | ciphertext) — matches
  // what production routes/workers.ts:438 stores in ssh_key_encrypted.
  const encrypted = encryptString(privateKeyPem);

  console.log(`🗑  Cleaning up old ${HOST_ID}...`);
  await query(`DELETE FROM host_servers WHERE id = $1`, [HOST_ID]);

  console.log(`🌱 Inserting ${HOST_ID}...`);
  await query(
    `INSERT INTO host_servers (
      id, hostname, ssh_target_host, ssh_target_port, ssh_user,
      ssh_key_encrypted, ssh_key_salt,
      port_range_start, port_range_end, port_block_size,
      cpu_cores, memory_gb, gpu_count, status, labels, notes
    ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16)`,
    [
      HOST_ID,
      HOSTNAME,
      "localhost",
      22,
      process.env.USER ?? "root",
      encrypted,
      null,  // ssh_key_salt — unused in current crypto.ts impl (iv bundled in ciphertext)
      22000, // Use port range 22000-22099 to avoid clashing with prod 21000-21099
      22099,
      10,
      8,    // cpu_cores
      32,   // memory_gb
      0,    // gpu_count
      "active",
      JSON.stringify({ "test-source": "seed-test-host-server", "purpose": "live-b-mode-smoke" }),
      "Test host pointing at localhost for A5 smoke tests. Auto-seeded.",
    ],
  );

  console.log(`✅ Inserted ${HOST_ID} (port range 22000-22099)`);
  console.log(`   To verify: psql -c "SELECT id, hostname, status FROM host_servers WHERE id='${HOST_ID}'"`);

  await closePool();
}

main().catch((e) => {
  console.error("❌ seed-test-host-server failed:", e);
  process.exit(3);
});
