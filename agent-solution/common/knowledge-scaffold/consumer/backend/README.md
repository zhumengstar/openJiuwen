# Agentic Backend

FastAPI backend for the refactored agent runtime. It exposes authenticated REST endpoints, streams typed public SSE events, persists chat/execution state per user, and drives a tool-using agent loop.

Runtime ontology and skill assets now live under the `consumer/` application root `.onto-runtime/` directory:

```text
<consumer>/.onto-runtime/
├── config/
│   └── system_config.json
├── system/
│   └── skills/
├── workspaces/
│   └── <workspace_id>/
│       ├── metadata.json
│       ├── runtime_config.json
│       ├── ontologies/
│       ├── skills/
│       ├── files/
│       └── runtime/
└── workspace-settings.json
```

## Current capabilities

- Jiuwen-backed main ReAct loop through [`agent/core/jiuwen_engine.py`](agent/core/jiuwen_engine.py)
- Registry-based tool execution with barriered parallel batches and phased `context -> search -> execute` ordering
- Stream-closed tool execution for fully assembled streamed tool calls
- Structured `read_documents` ledger backing ontology-search prerequisites
- Ontology spec loading via `ontology_context`, skill guidance loading via `skill`, business data lookup via `business_data_search`, optional public web lookup via `web_search`, and script-backed operation execution via `execute_script`
- Unified `memory` tool for explicit user-provided memory capture, with filesystem/OpenViking memory backends and operation-evolution routing
- Homogeneous sub-agents via `spawn_sub_agent`
- Skill CRUD, ontology import/file APIs, operation evolution review, and workspace runtime config APIs
- Provider schemas and one workspace-local private business data source per ontology
- Agent-to-Agent (A2A) and ACP protocol adapters over the same orchestrator/runtime
- Local run observability (run facts per workspace, one global switch)
- Skill ontology parser pipeline (`skill_parser/`)
- Runtime system config API
- Workspace-scoped resource management

## Project layout

```text
backend/
├── app.py                    # FastAPI factory and ASGI lifespan
├── run.py                    # Single-worker Uvicorn development entry point
├── agent/
│   ├── core/                 # Jiuwen ReAct engine and orchestration
│   ├── runtime/              # RuntimeContainer, Manager, EventHub, Supervisor
│   ├── tools/                # Tool registry, execution, business-data adapters
│   ├── sub_agents/           # Sub-agent fan-out/fan-in
│   └── memory/               # Memory backends and context construction
├── api/
│   ├── routes/               # FastAPI business routes
│   ├── protocols/            # A2A, MCP, and ACP adapters
│   └── auth/                 # Authentication and authorization
├── persistence/              # Chat and Turn-checkpoint persistence
├── integration/              # Observability, MCP, and sandbox integrations
├── workspace/                # Workspace resolution and ACL
├── config/                   # Application, Agent, and system configuration
└── tests/                    # pytest regression suite
```

## Run locally

Start the standalone auth-server as described in the [Consumer quick start](../README.md#快速开始). Then open another terminal in `common/knowledge-scaffold/consumer/backend/` and prepare the backend environment:

```bash
python -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt

cp .env.example .env
```

Copy the template only for the first setup; preserve an existing `.env`. Set the following values in the backend `.env` before starting. Use the same issuer and admin token as the auth-server, and a separate random MCP signing secret:

```dotenv
AUTH_SERVER_URL=http://localhost:5056
AUTH_SERVER_ISSUER=http://localhost:5056
AUTH_SERVER_ADMIN_TOKEN=<same-admin-token-as-auth-server>
AUTH_USER_MAX_COUNT=0
MCP_TOKEN_SECRET=<independent-random-secret-at-least-32-characters>
```

Start the backend from the same directory and activated virtual environment:

```bash
python run.py
```

Default server address: `http://localhost:5055`

Notes:

- Authentication is provided solely by the standalone auth-server. `AUTH_SERVER_URL` is required (for example `http://auth-server:5056` in Docker, or `http://localhost:5056` for a local auth-server); the backend fails to start when it is unset.
- `PROJECT_ROOT` defaults to `<consumer>/.onto-runtime`, which is now the runtime root containing `system/` and `workspaces/`.
- `system_config.json` is read only from `<consumer>/.onto-runtime/config/system_config.json`; when absent, environment variables and built-in defaults apply until the first save creates it.
- Ontologies are resolved per workspace under `<consumer>/.onto-runtime/workspaces/<workspace_id>/ontologies`.
- Skills are resolved per workspace under `<consumer>/.onto-runtime/workspaces/<workspace_id>/skills`, then fall back to `<consumer>/.onto-runtime/system/skills`.
- Server host/port/debug flags live in [`server_config.py`](server_config.py).

### MCP server

The MCP service runs as a separate FastMCP process. Start it from `consumer/backend` after installing dependencies:

```bash
PYTHONPATH=. python -m api.protocols.mcp.server --transport both --host 0.0.0.0 --port 7488
```

Docker Compose deployment starts a separate `mcp` container that reuses the backend image and `.onto-runtime` mount. The FastAPI app exposes MCP management APIs under `/agentic/mcp/*`. Each workspace has one persistent random `mcp_endpoint_id`, and the standalone process exposes `/{mcp_endpoint_id}/search/mcp`, `/{mcp_endpoint_id}/chat/mcp`, `/{mcp_endpoint_id}/search/sse`, and `/{mcp_endpoint_id}/chat/sse`. Get the complete URLs from `GET /agentic/mcp/runtime/status`; the old fixed routes are not available. Search tools require an explicit `ontology_id` and execute graph tools without LLM calls. Chat revalidates the MCP token, workspace ACL, and the current request URL endpoint binding before entering the canonical Jiuwen workflow and admission queue. Each MCP transport session is pinned to its first endpoint and cannot be reused across workspace URLs. Streamable HTTP sessions expire after 30 idle minutes, SSE bindings are released on disconnect, and each service transport has a fixed 10000-session limit. Clients must initialize a new session after the MCP service restarts.

## Tests

From `consumer/backend/`, install `requirements-test.txt` in a separate test environment. It includes the auth-server and Solver dependencies:

```bash
python -m pip install -r requirements-test.txt
python -m pytest tests
```

Run focused test files for targeted backend changes, and run the full suite before release or merge.

## Configuration

For the first setup, copy [`.env.example`](.env.example) to `.env`; edit the existing file on subsequent runs. Configure a model in the system configuration UI before the first inference, or provide `LLM_BASE_URL`, `LLM_MODEL`, and `LLM_API_KEY` in `.env` as defaults.

Important variables:

| Variable | Description | Default |
| --- | --- | --- |
| `LLM_BASE_URL` | Main OpenAI-compatible endpoint | empty |
| `LLM_MODEL` | Main model id | empty |
| `LLM_API_KEY` | Main model API key | none |
| `LLM_TIMEOUT` | Main model timeout in seconds | `600` |
| `LLM_MAX_TOKENS` | Main model max tokens | `32768` |
| `LLM_TEMPERATURE` | Main model temperature | `0.7` |
| `TASK_LLM_BASE_URL` | Optional lightweight endpoint for titles and reasoning summaries | falls back to `LLM_BASE_URL` |
| `TASK_LLM_MODEL` | Optional lightweight model id for titles and reasoning summaries | falls back to `LLM_MODEL` |
| `TASK_LLM_API_KEY` | Optional lightweight API key | falls back to `LLM_API_KEY` |
| `TASK_LLM_TIMEOUT` | Lightweight model timeout in seconds | `600` |
| `TASK_LLM_MAX_TOKENS` | Lightweight model max tokens | falls back to the main model profile |
| `TASK_LLM_TEMPERATURE` | Lightweight model temperature | `0.7` |
| `SYSTEM_CONFIG_PATH` | Optional saved system config file path | `<consumer>/.onto-runtime/config/system_config.json` |
| `CHAT_STORAGE_DIR` | Session JSON storage; release defaults resolve to `<PROJECT_ROOT>/data/chats` | `<PROJECT_ROOT>/data/chats` |
| `EXECUTION_STORAGE_DIR` | Execution records; release defaults resolve to `<PROJECT_ROOT>/data/executions` | `<PROJECT_ROOT>/data/executions` |
| `PROJECT_ROOT` | Runtime root containing `system/` and `workspaces/` | `<consumer>/.onto-runtime` |
| `AUTH_SERVER_URL` | Standalone auth-server base URL (required; startup fails when unset), e.g. `http://auth-server:5056` | empty |
| `AUTH_SERVER_ADMIN_TOKEN` | Shared admin token for the auth-server Admin API (required for user management) | empty |
| `AUTH_BOOTSTRAP_ADMIN_PASSWORD` | Strong initial admin password used only when auth-server first creates its user store | empty |
| `AUTH_USER_MAX_COUNT` | Auth-server user limit: `0` is unlimited, a positive integer enables the limit | `0` |
| `AUTH_SERVER_AUDIENCE` | Expected JWT audience for local token verification | `knowledge-scaffold` |
| `AUTH_SERVER_ISSUER` | Expected JWT issuer; empty means `AUTH_SERVER_URL` is used | empty |
| `AUTH_USERS_FILE` | User credential file | `<consumer>/.onto-runtime/users.json` |
| `AUTH_SECRET` | JWT signing secret (required by the local test backend) | no default; initialization fails when unset |
| `AUTH_TOKEN_TTL` | JWT TTL in seconds | `43200` |
| `MCP_SERVER_HOST` | Standalone MCP server host; Docker Compose overrides this to `mcp` in the Consumer backend container for internal probing and to `0.0.0.0` in the MCP container for binding | `0.0.0.0` |
| `MCP_SERVER_PORT` | Standalone MCP server port; Docker Compose maps host `${MCP_SERVER_PORT:-7488}` to container `7488` | `7488` |
| `MCP_PUBLIC_BASE_URL` | Display base URL for MCP clients, including protocol, host, port, and optional gateway prefix. Release deployment derives an HTTPS value from the host IPv4 and MCP port when unset; workspace endpoint IDs and service paths are appended automatically | generated during release deployment |
| `MCP_TRANSPORT` | `streamable-http` exposes Streamable HTTP; `both` and `sse` remain available explicitly | `streamable-http` |
| `MCP_SERVICES_CONFIG_FILE` | Optional YAML service catalog path; relative paths resolve from `consumer/backend` | `config/mcp_services.yaml` when present |
| `MCP_TOKEN_SECRET` | MCP JWT signing secret (required, at least 32 characters; do not reuse another service secret) | no default |
| `MCP_TOKEN_ISSUER` | MCP JWT `iss` claim | `knowledge-scaffold` |
| `MCP_TOKEN_AUDIENCE` | MCP JWT `aud` claim | `knowledge-scaffold-mcp` |
| `MCP_TOKEN_TTL_SECONDS` | Default MCP token TTL | `86400` |
| `MCP_TOKEN_STORE_PATH` | MCP revocation registry file | `<PROJECT_ROOT>/mcp-tokens.json` |
| `AGENT_MAIN_LOOP_MAX_ITERATIONS` | Max main-loop iterations | `50` |
| `AGENT_SUB_AGENT_MAX_ITERATIONS` | Max sub-agent iterations | `20` |
| `AGENT_SUB_AGENT_MAX_CONCURRENCY` | Max concurrent sub-agents per run | `6` |
| `AGENT_SUB_AGENT_MAX_DEPTH` | Max nested sub-agent depth | `10` |
| `AGENT_PARALLEL_DEFAULT_MAX_WORKERS` | Parallel regular-tool workers | `10` |
| `AGENT_CONTEXT_MAX_ROUNDS` | Sliding context rounds kept | `10` |
| `AGENT_LLM_CONNECTION_MAX_RETRIES` | LLM HTTP retry count for connection-style failures | `3` |
| `LOG_LEVEL` | Process startup log level; overridden by `ops_config.json` `logging.level` | `INFO` |
| `LOG_CONSOLE` | Enable console logging when set | off |

Notes:

- Runtime log-level changes use `<consumer>/.onto-runtime/config/ops_config.json` (or `OPS_CONFIG_PATH`): `{"logging":{"level":"DEBUG"}}`. Each backend and MCP process checks the file metadata on the next logging call and reloads it only after a change; no restart is required. Invalid JSON or levels preserve the last valid value. Use an atomic file replacement when possible.
- The backend no longer ships with a built-in default LLM endpoint or model id. You must configure `LLM_BASE_URL` and `LLM_MODEL`, or save an enabled model profile in system config before chat can run.
- The main ReAct loop runs on openJiuwen. Install the backend dependencies from `backend/requirements.txt`.
- `business_data_search` resolves one private source by `workspace_id + ontology_id`. Save `provider + config` through `/agentic/ontologies/{ontology_id}/data-source`; credentials remain in workspace runtime storage, outside the ontology package.
- `web_search` is optional and disabled by default. Configure `web_search` through system settings or `WEB_SEARCH_*` environment variables before the tool is exposed to the model.
- Local run observability has a single global switch (on by default) plus retention days and a storage limit, edited by admins under configuration center → global → "Run observability" (`/api/local-observability/config`); `OBSERVABILITY_*` environment variables only provide initial values. When it is off, new runs are not recorded and the navigation entry is hidden. Data is written locally only and never sent to an external platform.
- The run observation pages (`/api/local-observability/overview`, `/runs`, `/agentic/performance/runs/<run_id>`) read the local run facts (`runs-*.jsonl` summaries and `events-*.jsonl` details): admins see every run, other users only the runs they started in workspaces they can access. Session performance endpoints and Speedscope export have been removed.
- If you use GLM directly, the recommended endpoint example is `https://open.bigmodel.cn/api/paas/v4`.

## HTTP surface

Main route groups:

- `POST /auth/login`
- `GET /auth/me`
- `GET /health`
- `POST /agentic/runs`
- `POST /agentic/runs/sync`
- `GET /agentic/runs/<run_id>`
- `GET /agentic/runs/<run_id>/events`
- `POST /agentic/runs/<run_id>/cancel`
- `GET/POST/DELETE /agentic/sessions...`
- `GET /agentic/performance/runs/<run_id>`
- `GET /api/local-observability/status`
- `GET/PATCH /api/local-observability/config` (`admin`)
- `GET /api/local-observability/overview`
- `GET /api/local-observability/runs`
- `GET/POST/DELETE /agentic/skills...`
- `GET/PUT/POST /agentic/ontologies...`
- `GET/PUT/DELETE /agentic/ontologies/<ontology_id>/data-source`
- `POST /agentic/ontologies/<ontology_id>/data-source/test`
- `GET /agentic/business-data/provider-schemas`
- `GET/POST/PATCH /agentic/operations...`
- `GET/POST/DELETE /agentic/workspaces...`
- `GET/PATCH /agentic/workspaces/<workspace_id>/runtime-config`
- `GET/PATCH/POST /api/system-config...`
- `GET /.well-known/a2a/agent-card.json`
- `GET/POST/DELETE /a2a/tasks...` (Agent-to-Agent protocol)
- `GET /acp/agent` (ACP discovery)
- `GET/POST/DELETE /acp/runs...` (ACP protocol)

Full request/response examples live in [`docs/api.md`](../docs/api.md).

## Stream protocol

Each SSE record uses the typed public event name and the Run-local sequence:

```text
id: 1
event: token.delta
data: {"schema_version":"1.0","seq":1,"event_type":"token.delta",...}
```

`data` is the persisted `PublicEvent`; there is no compatibility envelope.
Common event types:

- `turn.started`
- `token.delta`
- `reasoning.summary`
- `tool.started`
- `tool.progress`
- `tool.finished`
- `subagent.started`
- `subagent.delta`
- `subagent.progress`
- `subagent.finished`
- `subagent_group.started`
- `subagent_group.finished`
- `turn.finished`

Notes:

- `token.delta` uses `payload.channel = content | reasoning`; reasoning chunks include a stable `reasoning_block_id`.
- When upstream LLM streaming is enabled, a streamed tool call may execute as soon as it has a stable `tool_call.id`, valid JSON arguments, and the provider advances to a newer `tool_call.index` or emits `finish_reason`.
- After the assistant message is fully assembled, the loop only tail-executes tool calls that were not already executed during streaming.

## Docker

- Full stack: root [`docker-compose.yml`](../docker-compose.yml)
- Backend only: [`backend/docker-compose.yml`](docker-compose.yml)

The backend container listens on port `5055`.
