# Release Management Rules

## 1. Version Number Format

Version numbers use the common three-segment numeric structure: `v<major>.<minor>.<patch>`, for example: `v0.1.0`, `v0.1.1`, `v0.2.0`.

| Segment | Name   | When to Increment                              | Notes                                                          |
| ------- | ------ | ---------------------------------------------- | -------------------------------------------------------------- |
| 1st     | Major  | Architecture-level major upgrades, major breaking changes | The 2nd and 3rd segments reset to zero, e.g., v0.2.3 → v1.0.0 |
| 2nd     | Minor  | Changes affecting the overall architecture or API compatibility, localized breaking changes | The 3rd segment resets to zero, e.g., v0.1.3 → v0.2.0        |
| 3rd     | Patch  | Routine releases covering regular new features, new modules, and bug fixes | Increments only, never resets                                   |

**Increment criteria**: Routine monthly releases always increment the patch number (covering regular new features, new modules, and bug fixes); changes affecting the overall architecture or API compatibility (such as localized breaking adjustments to public APIs or core mechanism refactoring) increment the minor number; major breaking changes increment the major number.

## 2. Release Cadence

- **Fixed monthly releases**: One official release per month; the exact release date is determined within that month.
- **Version numbers only move forward**: Once a version number has been released, it is permanently frozen. Under no circumstances may different code be labeled with the same version number.
- Each release is accompanied by a release note, stored in the releasenotes directory and named `ReleaseNote-v<version>.md` (English) and `ReleaseNote-v<version>.zh.md` (Chinese), for example: `ReleaseNote-v0.1.2.md`, `ReleaseNote-v0.1.2.zh.md`; the repository's Releases page is the authoritative record of official releases.

## 3. Version Attribution of Bug Fixes

When a defect is found in an already-released version:

1. The fix is merged into the mainline development branch of the next version and attributed to the **next official release**; no separate version is published.
2. Unless the defect severely impacts usage and involves security or data issues, the monthly cadence should not be broken with an ad-hoc release.

## 4. Temporary Delivery Branches — When Users Cannot Wait for the Official Release

If a user needs a fix before the next official release, deliver it via a **temporary branch pulled from the Tag of the version containing the defect**:

1. Pull a new branch from the Tag of the official version containing the defect (usually the version the user is currently on). The recommended branch naming is `hotfix/<defect version>-rc<sequence>`, for example: `hotfix/v0.1.1-rc1`.
2. Merge the fix into this temporary branch (the fix must also be merged into the mainline development branch of the next version, ensuring the official release includes it).
3. Provide the temporary branch to the user, clearly stating: this branch applies a targeted fix for the reported issue on top of the affected official version; it is a temporary delivery, not an official release, and the user should switch to the official release once it is published.
4. If another early delivery is needed within the same version cycle: when it does not conflict with the previously delivered content, append the fix to the original branch and deliver again (branch name unchanged; the user must be told to pull the latest code of the branch); if it conflicts, pull a new branch and increment the sequence (e.g., `hotfix/v0.1.1-rc2`, `hotfix/v0.1.1-rc3`, and so on).
5. Temporary delivery branches are provided only to users who need them; they are **not published externally and do not consume a version number** (not officially published on the Releases page, and carry no version number of their own).
6. Once the official release is published, the corresponding temporary delivery branches can be deleted, and all users switch to the official release.

## 5. Version Number Uniqueness Principle (the core red line of these rules)

**One version number = one definitive copy of the code.**

- Under the same version number, the Tag, ReleaseNote, source package, and the code delivered to users must be fully consistent.
- "Changing code but re-delivering under an unchanged version number" is prohibited. The distinction between official releases and temporary delivery branches:
  - **Official release**: Once the code is released, its version number is frozen; code must not be changed and re-delivered under the same version number.
  - **Temporary delivery branch**: Does not consume a version number by itself; the code is identified by the branch name (e.g., `hotfix/v0.1.1-rc1`), and the fix is ultimately attributed to the next official release.
- When a user reports an issue, first confirm the version they are using (an official version number or a temporary delivery branch) to ensure the problem is reproducible and traceable.

## 6. Quick Reference

| Scenario                                  | Action                                                                                          | Version Identifier                            |
| ----------------------------------------- | ----------------------------------------------------------------------------------------------- | --------------------------------------------- |
| Routine monthly release                   | One release per month                                                                            | Patch number increments (e.g., v0.1.2 → v0.1.3) |
| Monthly release with changes affecting the overall architecture / API compatibility (including localized breaking changes) | Minor number increments, patch resets                              | e.g., v0.1.3 → v0.2.0                         |
| Defect in a released version, user can wait | Fix merged into the next version's mainline development branch, shipped with the next monthly release | Attributed to the next official release        |
| Defect in a released version, user cannot wait | Pull a temporary branch from the defect version's Tag (naming e.g., hotfix/vX.Y.Z-rc1), merge the fix, deliver the branch | hotfix/vX.Y.Z-rc1                             |
| Another early delivery in the same version cycle | Reuse the original branch if no conflict; otherwise pull a new branch and increment the sequence | hotfix/vX.Y.Z-rc1 (reused) or rc2, rc3, etc.   |
| Architecture-level major upgrade, major breaking changes | Major number increments, 2nd and 3rd segments reset to zero                                       | v1.0.0                                        |
