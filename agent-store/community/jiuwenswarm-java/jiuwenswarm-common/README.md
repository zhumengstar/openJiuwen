# jiuwenswarm-common

Shared common module for the JiuwenSwarm Java project — a faithful translation of the Python `jiuwenswarm/common/` package (~14,248 LOC).

## Purpose

This module provides the foundational types, configuration, security, logging, E2A (Envelope-to-Agent) wire protocol, schema definitions, and utility infrastructure used by the gateway, agents, and server modules.

## Module Structure

| Package | Description | Python source |
|---|---|---|
| `com.openjiuwen.swarm.common` | Root: Config, Paths, Version, Updater, Utils, etc. | `common/*.py` |
| `com.openjiuwen.swarm.common.e2a` | E2A wire protocol: envelope, response, codec, adapters | `common/e2a/*.py` |
| `com.openjiuwen.swarm.common.e2a.acp` | ACP session/tool updates | `common/e2a/acp/*.py` |
| `com.openjiuwen.swarm.common.schema` | Message/event schema: Message, EventType, Mode, ReqMethod | `common/schema/*.py` |
| `com.openjiuwen.swarm.common.schema.agent` | Agent request/response/chunk types | `common/schema/agent.py` |
| `com.openjiuwen.swarm.common.security` | Crypto provider abstraction, WS origin validation | `common/security/*.py` |
| `com.openjiuwen.swarm.common.extensions` | Agent server client extension SPI | (Java-only) |

## Key Design Decisions

- **Jackson 2.17** is the sole JSON library. `@JsonProperty` annotations ensure snake_case wire compatibility with Python.
- **SLF4J/Logback** replaces Python's `logging` module. Component routing is via Logback filters.
- **Java 21 virtual threads** replace Python's `asyncio` for background tasks (cleanup, heartbeat).
- **Records** replace Python dataclasses for immutable DTOs where applicable.
- **Interfaces + abstract classes** replace Python monkeypatching (e.g., `CryptoProvider`, `TimeoutAwareClient`).
- **ScheduledExecutorService** replaces Python's `asyncio.Event` + `loop.run_in_executor`.
- **`java.nio.file.Path`** replaces Python's `pathlib.Path`.
- **ProcessBuilder** replaces Python's `subprocess.Popen` (with documented limitations on Windows DETACHED_PROCESS flags).

## Build & Test

```bash
# Compile
mvn -pl jiuwenswarm-common compile

# Run tests
mvn -pl jiuwenswarm-common test

# Run full project test suite
mvn test
```

## Translation Phases

| Phase | Scope | Status |
|---|---|---|
| 1-3 | Core config, paths, logging, schema, E2A, utils | ✅ Complete |
| 4 | Config subsystem, version/diagnostics, upgrade, MCP | ✅ Complete |
| 5 | Channel/protocol adapters, updater restart helper | ✅ Complete |
| 6 | Security deep-alignment, skill library subsystem | ✅ Complete |
| 7 | Integration tests, documentation, rename verification | ✅ Complete |

## Dependencies

- Jackson 2.17 (JSON)
- SLF4J 2.0.12 + Logback 1.5.37 (logging)
- OkHttp 4.12 (HTTP client)
- BouncyCastle 1.85 (crypto)
- SnakeYAML 2.2 (YAML config)
- JUnit 5.10.2 (testing)
