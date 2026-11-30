# cordis kernel (vendored) inside jiuwenswarm-plugin

Vendored copy of the Cordis plugin kernel `io.cordis:cordis-java:4.0.0-rc.8-JAVA-SNAPSHOT`
(Java port of the TypeScript Cordis meta-framework).

- Upstream source: `D:\jiuwen_projects\cordis-java`
- Vendored upstream git SHA: `6abefd37eaf503ca6cfe3f3ca7cbef56ae61950d` (2026-09-08)

## Package rename

The vendored sources live in this directory but their `package` declaration
is rewritten from `io.cordis.*` to `com.openjiuwen.swarm.plugin.cordis.*`
so they are co-located inside the `jiuwenswarm-plugin` Maven module
without creating a second Maven module.

The `package` prefix used by `PluginClassLoader#PARENT_FIRST_PACKAGES`
to force host-classloader resolution has been updated to match the new
package. Any subsequent re-vendor from upstream must re-apply the
package rename; the macro `io.cordis. → com.openjiuwen.swarm.plugin.cordis.`
covers both `package` declarations and every internal cross-reference.

## Vendoring decisions

Originally recorded in the header comment of the old
`jiuwenswarm-cordis/pom.xml` (since deleted). Summary:

- Parent POM points at the `jiuwenswarm-java` reactor; dependency
  versions are managed by the root POM.
- Compiler release 17 → 21 (JDK 21 is backwards compatible; upstream
  targets JDK 17 LTS).
- Surefire `argLine` keeps the jacoco agent prepared by the root POM.

Upstream architecture docs (preserved verbatim alongside the sources):

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- [`docs/DIVERGENCES.md`](docs/DIVERGENCES.md)
- [`docs/PROGRESS.md`](docs/PROGRESS.md)
- [`docs/STATUS.md`](docs/STATUS.md)
- [`docs/USAGE.md`](docs/USAGE.md)

Do not edit `com.openjiuwen.swarm.plugin.cordis.*` classes in place;
change them upstream and re-vendor, or record an intentional
divergence in `DIVERGENCES.md` first.