import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";

describe("production startup data-plane migration registration", () => {
  it("actually passes cron, session fence and knowledge migrations to migratePG in order", () => {
    // Read the production caller, not a separate test-only list: 054 used to be
    // applied by integration tests while being absent from the real startup.
    const main = readFileSync(new URL("../../../main.ts", import.meta.url), "utf8");
    const cli = readFileSync(new URL("../../migrate-cli.ts", import.meta.url), "utf8");
    const build = readFileSync(new URL("../../../../build.ts", import.meta.url), "utf8");
    expect(main).toContain('import { initDatabase } from "./store/migrate.js"');
    expect(main).toContain('await verifyRemoteSchema()');
    expect(cli).toContain("import { initDatabase } from './migrate.js'");
    expect(cli).toContain('await initDatabase()');
    expect(cli).toContain('await verifyRemoteSchema()');
    expect(build).toContain('"src/store/migrate-cli.ts"');
    expect(cli).not.toMatch(/createApp|startHttpServer|\.start\(/);
    const source = readFileSync(new URL("../../migrate.ts", import.meta.url), "utf8");
    const call = source.match(/await migratePG\(\[([^\]]+)\]\)/)?.[1];
    expect(call).toBeDefined();
    const registered = [...call!.matchAll(/m(\d+)\.migration/g)].map(match => Number(match[1]));
    expect(new Set(registered).size).toBe(registered.length);
    expect(registered).toEqual([...registered].sort((a, b) => a - b));
    expect(registered.filter(version => version >= 53)).toEqual([53, 54, 55, 56, 57]);
    for (const version of [53, 54, 55, 56, 57]) {
      expect(source).toMatch(new RegExp(`const m0${version} = await import\\("\\./pg-migrations/0${version}_`));
    }
  });
});
