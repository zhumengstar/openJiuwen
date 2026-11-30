import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { Hono } from "hono";
import { generateKeyPair, jwtVerify, SignJWT } from "jose";

const validators = vi.hoisted(() => ({ local: vi.fn(), hub: vi.fn(), session: vi.fn() }));
const fixtures = vi.hoisted(() => ({ repos: vi.fn(), readFile: vi.fn() }));
vi.mock("../../services/auth/local-idp.js", () => ({ verifyLocalJwt: validators.local }));
vi.mock("../../services/auth/hub-jwks.js", () => ({ verifyHubJwt: validators.hub }));
vi.mock("../../services/auth/local-session.js", () => ({ verifyLocalSession: validators.session }));
vi.mock("../../store/repos/index.js", () => ({ getRepos: fixtures.repos }));
vi.mock("node:fs/promises", () => ({ readFile: fixtures.readFile }));

import { authMiddleware, _resetAuthModeCache, type AuthUser } from "./auth.js";
import { createFileRoutes } from "../routes/files.js";

type Mode = "local" | "hub";
let keys: Awaited<ReturnType<typeof generateKeyPair>>;
const tokens: Record<string, string> = {};
const resourcePaths = [
  "/api/knowledge/kbs/kb-a/documents/doc-a/original",
  "/api/knowledge/kbs/kb-a/documents/doc-a/thumbnail",
  "/api/knowledge/kbs/kb-a/documents/doc-a/download",
  "/api/knowledge/kbs/kb-a/documents/doc-a/frames/0",
  "/api/files/kb-a/documents/doc-a/original",
  "/api/sessions/session-a/media/media-a",
  "/api/sessions/session-a/output/%E6%8A%A5%E5%91%8A%2020%25.txt",
  "/api/reports/reports/report-a/export",
];

beforeAll(async () => {
  // Ephemeral keys stay in memory. Tests never load application credentials,
  // write auth caches, contact Hub, or connect to PostgreSQL.
  keys = await generateKeyPair("RS256");
  for (const issuer of ["local", "hub", "cookie"]) {
    tokens[issuer] = await new SignJWT({ name: "Synthetic reader", orgId: "org-a" })
      .setProtectedHeader({ alg: "RS256" }).setIssuer(`synthetic-${issuer}`)
      .setSubject(`synthetic-${issuer}-user`).setExpirationTime("5m").sign(keys.privateKey);
  }
  async function verify(token: string, issuer: string) {
    try {
      const { payload } = await jwtVerify(token, keys.publicKey, {
        algorithms: ["RS256"], issuer: `synthetic-${issuer}`,
      });
      return { id: payload.sub, sub: payload.sub, name: payload.name, orgId: payload.orgId };
    } catch { return null; }
  }
  validators.local.mockImplementation(token => verify(token, "local"));
  validators.hub.mockImplementation(token => verify(token, "hub"));
  validators.session.mockImplementation(token => verify(token, "cookie"));
});

beforeEach(() => { vi.clearAllMocks(); _resetAuthModeCache(); });
afterEach(() => { vi.unstubAllEnvs(); _resetAuthModeCache(); });

function app(mode: Mode, files = false) {
  vi.stubEnv("DA_AUTH_MODE", mode);
  const result = new Hono<{ Variables: { user: AuthUser } }>();
  result.use("*", authMiddleware);
  if (files) { result.route("/api/files", createFileRoutes()); }
  result.all("*", c => c.json({ user: c.get("user") }));
  return result;
}

describe.each<Mode>(["local", "hub"])("%s native-resource token extraction", mode => {
  it.each(resourcePaths)("authenticates the exact GET resource %s", async path => {
    const response = await app(mode).request(`${path}?token=${encodeURIComponent(tokens[mode])}`);
    expect(response.status).toBe(200);
    expect((await response.json()).user.source).toBe(mode);
  });

  it.each([
    "/api/knowledge/kbs", "/api/knowledge/kbs/kb-a/documents/doc-a",
    "/api/reports/reports", "/api/reports/reports/report-a",
    "/api/preview/kbs/kb-a/documents/doc-a/preview/raw",
    "/api/agents/stream/task-a", "/api/knowledge/events",
    "/api/settings/original", "/api/unknown/media/media-a", "/api/files/metadata",
    "/api/knowledge/kbs/kb-a/documents/doc-a/frames/not-a-number",
    "/api/sessions/session-a/media", "/api/sessions/session-a/output/file.txt/extra",
    "/api/knowledge/kbs/kb-a/documents/doc-a/original/extra",
    "/api/files/kb-a/documents/doc%2Fa/original",
    "/api/files/kb-a/documents/doc%252Fa/original",
    "/api/sessions/session-a/output/file%5Cname.txt",
    "/api/sessions/session-a/output/file%255Cname.txt",
    "/api/sessions/session-a/output/file%00name.txt",
    "/api/sessions/session-a/output/file%2500name.txt",
  ])("does not authenticate a generic or path-similar GET %s", async path => {
    expect((await app(mode).request(`${path}?token=${encodeURIComponent(tokens[mode])}`)).status).toBe(401);
    expect(mode === "hub" ? validators.hub : validators.local).not.toHaveBeenCalled();
  });

  it.each(["POST", "PUT", "PATCH", "DELETE", "HEAD"])("does not use a query token for %s", async method => {
    const server = app(mode);
    for (const path of resourcePaths) {
      expect((await server.request(`${path}?token=${encodeURIComponent(tokens[mode])}`, { method })).status).toBe(401);
    }
    expect(mode === "hub" ? validators.hub : validators.local).not.toHaveBeenCalled();
  });

  it("rejects an invalid query credential through the existing JWT verifier", async () => {
    expect((await app(mode).request(`${resourcePaths[0]}?token=synthetic_invalid_token`)).status).toBe(401);
    expect(mode === "hub" ? validators.hub : validators.local).toHaveBeenCalledWith("synthetic_invalid_token");
  });

  it("keeps a valid Bearer credential usable on ordinary APIs and writes", async () => {
    const response = await app(mode).request("/api/knowledge/kbs?token=synthetic_invalid_query", {
      method: "POST", headers: { Authorization: `Bearer ${tokens[mode]}` },
    });
    expect(response.status).toBe(200);
    expect((await response.json()).user.id).toBe(`synthetic-${mode}-user`);
    expect(mode === "hub" ? validators.hub : validators.local).toHaveBeenCalledWith(tokens[mode]);
  });

  it.each(["Bearer synthetic_invalid_header", "Bearer ", "Bearer", "bearer synthetic_invalid_header", "Bearer\tsynthetic_invalid_header"])("does not replace an explicit invalid/empty Bearer (%s) with query credentials", async authorization => {
    const response = await app(mode).request(`${resourcePaths[0]}?token=${encodeURIComponent(tokens[mode])}`, {
      headers: { Authorization: authorization },
    });
    expect(response.status).toBe(401);
    expect(mode === "hub" ? validators.hub : validators.local).not.toHaveBeenCalledWith(tokens[mode]);
  });

  it("retains the actual file route's tenant and KB ownership guards", async () => {
    const owner = mode === "hub" ? "org-a" : "default-user";
    const documentGet = vi.fn(async () => ({ id: "doc-a", kb_id: "kb-a", file_path: "/synthetic/image.png" }));
    fixtures.repos.mockResolvedValue({
      forTenant: (tenant: string) => ({ knowledgeBase: { get: async (id: string) =>
        tenant === owner && id === "kb-a" ? { id } : null } }),
      document: { getById: documentGet },
    });
    fixtures.readFile.mockResolvedValue(Buffer.from("synthetic image fixture"));
    const server = app(mode, true);
    const query = `?token=${encodeURIComponent(tokens[mode])}`;
    expect((await server.request(`/api/files/kb-a/documents/doc-a/original${query}`)).status).toBe(200);
    documentGet.mockClear(); fixtures.readFile.mockClear();
    expect((await server.request(`/api/files/kb-other/documents/doc-a/original${query}`)).status).toBe(404);
    expect(documentGet).not.toHaveBeenCalled();
    expect(fixtures.readFile).not.toHaveBeenCalled();
  });
});

describe("Hub session cookie priority", () => {
  it("keeps a valid session cookie first, including ordinary writes", async () => {
    const response = await app("hub").request("/api/knowledge/kbs?token=synthetic_invalid_query", {
      method: "POST", headers: { Cookie: `da_session=${tokens.cookie}`, Authorization: "Bearer synthetic_invalid_header" },
    });
    expect(response.status).toBe(200);
    expect((await response.json()).user).toMatchObject({ id: "synthetic-cookie-user", orgId: "org-a", source: "hub" });
    expect(validators.hub).not.toHaveBeenCalled();
  });

  it("clears an invalid cookie and then verifies an allowed resource query credential", async () => {
    const response = await app("hub").request(`${resourcePaths[0]}?token=${encodeURIComponent(tokens.hub)}`, {
      headers: { Cookie: "da_session=synthetic_invalid_cookie" },
    });
    expect(response.status).toBe(200);
    expect(response.headers.get("Set-Cookie")).toContain("Max-Age=0");
    expect(validators.hub).toHaveBeenCalledWith(tokens.hub);
  });
});
