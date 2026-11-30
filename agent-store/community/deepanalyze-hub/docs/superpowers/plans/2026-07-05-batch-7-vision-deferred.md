# Batch 7 — Vision Screenshots (DEFERRED)

**Status:** Deferred — sandboxed environment lacks browser + running UI + seeded data needed for capture.

**Rationale:** Spec §A4 + §B6 + §B7 mandate ~30 vision screenshots (Playwright + Vision model verification). Capture requires:
- Both Hub and DA frontends running (dev servers or production builds)
- Real seeded data (Hub org tree, users, skills, workers — see Batch 1 seed)
- Playwright browser environment with display
- Vision model API access for verification

None of these are available in the current sandbox. Writing the capture scripts without the ability to run them produces unverifiable artifacts.

**Resolution:** Defer to a follow-up engagement when the runtime environment is available. Capture scripts will be written at that time following the patterns established in the article-rewrite work (`deepanalyze/scripts/capture-da-screenshots.cjs` pattern from prior batches).

**Affected spec sections:** §A4.1-4.4, §B6.1-6.3, §B7 (all vision-only). Hermetic Vitest coverage for underlying component logic is NOT affected — those tests are covered in Batches 1-6.

**Carry-forward:** None to v0.8.0. Vision coverage tracked as a deferred milestone for v0.9.0.
