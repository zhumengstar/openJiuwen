# Core develop compatibility

Source verified on 2026-10-10:

- Repository: `https://gitcode.com/openJiuwen/agent-core-java.git`
- Branch: `develop`
- Commit: `09690c0037673fc79577965fdc02e1cbb82809f7`
- Declared Core/retrieval/memory version: `0.1.17`
- Build JDK: 21 (Core keeps its own Java 17 target).
- That verification used Core `0.1.17`, Runtime `0.1.3`, release `21`.
  The subsequent `develop` merge retains Core `0.1.17` and upgrades Runtime
  to `0.1.4`; see `webui-development.md` for the current integration gate.

This source contains `com.openjiuwen.core.kvcache` and
`DeepAgentSpec.setEnableKvCacheAffinity(boolean)`. Swarm does not need to copy
Core code or introduce a substitute setter. Two consumer changes are required:

1. Import model clients from `foundation.llm.modelclients`, not `model_clients`.
   Apply consistently to production, tests and the optional OpenAI plugin example.
2. Use `DeepAgentConfig.builder().isEnableKvCacheAffinity(boolean)`. The spec
   setter remains `setEnableKvCacheAffinity(boolean)`; builder naming differs.

The prompt wire-format test also supplies mutable kwargs to the protected
request builder, matching Core's production path: the new KV-cache implementation
removes consumed fields. No sampling or system-prompt assertions are removed.

## Isolated source build

A source POM version does not establish Maven Central publication. If the
release is unavailable or an old local JAR exists, build the exact source into
a fresh Maven repository, without overwriting `~/.m2` or another same-version
integration cache. For example, from the Swarm repository:

```bash
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
core_check=$(mktemp -d /tmp/swarm-core-check-XXXXXX)
git clone --branch develop --single-branch \
  https://gitcode.com/openJiuwen/agent-core-java.git "$core_check/source"
git -C "$core_check/source" checkout --detach 09690c0037673fc79577965fdc02e1cbb82809f7
mvn -B -f "$core_check/source/pom.xml" \
  -Dmaven.repo.local="$core_check/repository" -Dmaven.test.skip=true install
mvn -B -Dmaven.repo.local="$core_check/repository" clean verify -Pintegration
```

The first command packages Core dependencies, not a Core test gate. The second
runs Swarm tests against those exact artifacts. Record the source SHA, JDK,
repository path and test results when reproducing. Do not install a moving
branch under a release version in the shared Maven cache. Existing local-only
dependencies, if needed, must be obtained from their verified source separately.
Actual Ascend service behavior requires an explicit online test; local API and
factory checks do not certify a KV-cache service deployment.
