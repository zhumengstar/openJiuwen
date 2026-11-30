<div align="right">

English | [简体中文](../README.md)

</div>

# 🔬 What is knowledge-scaffold

**knowledge-scaffold** is an Agentic AI platform for enterprise knowledge engineering. It organizes domain objects, operations, calculation rules, and data mappings into structured **knowledge packages** connected to business data sources. Agents use these packages to read knowledge, query data, and execute scripts, while recording their execution steps to help reduce terminology errors, guessed fields, and incorrect calculations.

This module lives at `common/knowledge-scaffold/` in the `agent-solution` repository and focuses on **runtime consumption**. Its `consumer/` application includes the React console, FastAPI backend, workspace runtime, and agent evaluation platform. The main loop uses **openJiuwen**; the installed version is defined in the [backend requirements](../consumer/backend/requirements.txt). The runtime also includes a standalone auth server and optional Solver services. Knowledge-package authoring is maintained in a separate repository.

## Application Scenarios

knowledge-scaffold targets scenarios where answers must follow **domain semantics and established calculation rules**:

- **Engineering change impact analysis**: change-record impact analysis, object/version mapping, inventory and supply risks, cost and schedule calculations.
- **Production workflow planning**: production-plan decision support built on equipment, batch, material, and capacity knowledge.

Domain knowledge packages are supplied as validated ZIP files and imported into consumer.

## Core Features

> ✅ available today · 🚧 planned / in design

- ✅ **Knowledge-package-driven agents**
    + Importing a package equips the agent with the domain's business objects, operations, query boundaries, and controlled scripts.
    + Package contents are browsable online in the console (objects / operations / scripts / mappings, rendered as Markdown).
- ✅ **Unified business data access**
    + Business objects map to real tables and fields via `mappings/object-data-mappings.json`; queries never guess table or column names.
    + Pluggable data providers: NL2SQL HTTP, NL2SQL template, MindsDB, DataAgent, Neo4j, HugeGraph — configured independently per workspace and ontology.
- ✅ **Multi-agent orchestration**
    + A ReAct main loop drives model reasoning, tool invocation, result write-back, and termination; complex tasks fan out to concurrent sub-agents and merge back.
    + Full SSE streaming (`agent-stream.v2`): model reasoning, tool calls, and sub-task progress render live, backed by a Trace panel.
- ✅ **Long-term memory and knowledge evolution**
    + User-level memory injection and explicit memory capture; agents file operation-evolution proposals at runtime, **applied only after human review**.
- ✅ **Layered configuration and access control**
    + Three scopes: Global (model pool, web search, platform connection, agent parameters) → Workspace (model selection, ontology-private data sources, runtime parameters, observability, MCP) → Personal (preferences, themes).
    + API keys live only in the global scope; workspaces reference model profiles without ever touching keys.
    + Authentication is provided by the standalone auth server (`auth-server/`, an OAuth2/OIDC subset): the backend requires `AUTH_SERVER_URL`, and self-registration is enabled by default (one-step signup, no email verification code; it can be disabled explicitly).
- ✅ **Protocols and SDK**
    + A2A and ACP adapter layers plus an SDK expose the same runtime capabilities to external systems.

## System Architecture

```mermaid
flowchart LR
  Package["Knowledge package (versioned / zip)"]
  User["User / External system"] --> Console["Knowledge Engineering Console (React)"]
  User --> SDK["SDK / A2A / ACP"]
  Package --> Console
  Console --> API["FastAPI"]
  SDK --> API
  API --> Loop["Agentic Orchestrator + ReAct Loop (openjiuwen)"]
  Loop --> Tools["Tool registry & execution"]
  Tools --> Knowledge["Knowledge context"]
  Tools --> Data["Business data retrieval"]
  Tools --> Scripts["Controlled script execution"]
  Tools --> Memory["Long-term memory"]
  Data --> Providers["MindsDB / NL2SQL / graph providers"]
  API --> Workspace["Workspace runtime (.onto-runtime)"]
  Evaluation["Evaluation platform"] --> API
```

A typical request enters FastAPI from the console or a protocol adapter; the `AgenticOrchestrator` creates the run state and the ReAct loop calls the model, triggering tools on demand. Tools read knowledge context, query business data, execute controlled scripts, or spawn sub-agents; results stream back to the frontend as SSE events.

- **Console** (runtime): login, masked onboarding tour, New Chat (with a Trace panel), Knowledge Package Workbench (browse full package directories online), and the three-scope Configuration Center.
- **Orchestrator / ReAct loop** (runtime): run lifecycle, iteration limits, cancellation, usage accounting.
- **Workspace runtime**: packages, connections, sessions, and configuration isolated per workspace under `.onto-runtime/`.
- **Evaluation platform**: offline agent-quality evaluation on scenario test cases.
- **Auth server**: `auth-server/` provides standalone identity and token issuance (an OAuth2/OIDC subset). It is a required dependency of the consumer backend (`AUTH_SERVER_URL` must be set).

# 📦 Installation

## Quick start with Docker Compose

Use Linux or WSL2 with Git, Docker, and Docker Compose v2. The first run also needs access to the pinned JiuwenBox source. To obtain the source:

```bash
git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
cd agent-solution
```

Starting from the **agent-solution repository root**, enter Consumer and create its environment file. Copy the example only for a new setup; edit an existing file in place:

```bash
cd common/knowledge-scaffold/consumer
cp backend/.env.example backend/.env
```

Configure authentication in `backend/.env`, replacing every placeholder with your own value:

```dotenv
AUTH_SERVER_URL=http://auth-server:5056
AUTH_SERVER_ISSUER=http://auth-server:5056
AUTH_SERVER_ADMIN_TOKEN=<independent-random-value-at-least-16-characters>
AUTH_BOOTSTRAP_ADMIN_PASSWORD=<independent-strong-initial-password>
MCP_TOKEN_SECRET=<different-random-value-at-least-32-characters>
```

Then run this command from the same `consumer/` directory:

```bash
bash ./run_docker.sh latest all
```

The script prepares the JiuwenBox image and runtime directories, then starts Backend, Frontend, MCP, auth-server, and JiuwenBox. Direct Compose usage requires the same preparation, matching image tags, and complete authentication settings.

Default endpoints:

| Service | Address |
| --- | --- |
| Backend API | `http://localhost:5055` |
| Console UI | `http://localhost:8888` |

Before the first inference request, add a model and select a default in Configuration Center → Global → Model Pool. Alternatively, provide initial model settings in `backend/.env`:

```dotenv
LLM_BASE_URL=<openai-compatible-base-url>
LLM_MODEL=<model-id>
LLM_API_KEY=<api-key>
```

For a built Consumer release package, use its `deploy/deploy.sh` installation entry point; see [consumer/deploy/README.md](../consumer/deploy/README.md). The Modeling workbench is maintained and deployed separately and is not included in the Consumer release package.

## Local development setup

First start the standalone auth server following the [Consumer quick start](../consumer/README.md#快速开始) and leave it running. Use separate terminals for the backend and frontend. Each preparation block below starts from the **agent-solution repository root**.

Backend (create the environment file only if it does not already exist):

```bash
cd common/knowledge-scaffold/consumer/backend
python -m venv venv
source venv/bin/activate
python -m pip install -r requirements.txt
cp .env.example .env
```

Set `AUTH_SERVER_URL` and `AUTH_SERVER_ISSUER` in `backend/.env` to `http://localhost:5056`, matching the local auth-server issuer. Configure the same admin token as the auth server and an independent `MCP_TOKEN_SECRET`. Then start the backend in the same terminal:

```bash
python run.py
```

Frontend:

```bash
cd common/knowledge-scaffold/consumer/frontend
npm install
npm run dev
```

Local development defaults:

| Service | Address |
| --- | --- |
| Backend API | `http://localhost:5055` |
| Frontend dev server | `http://localhost:6600` |

On Windows, if Python dependency paths exceed the length limit, enable long-path support first; see [consumer/README.md](../consumer/README.md).

# 🚀 Quick Start

## Use a knowledge package (runtime)

1. **Log in** — first startup creates the `admin` account using `AUTH_BOOTSTRAP_ADMIN_PASSWORD`. You can log in directly and change the password later in account security settings. An onboarding tour walks through setup and can be reopened from the top bar.
2. **Configure models** — Configuration Center → Global → Model Pool: add model profiles (keys stored encrypted, global scope only) and pick a default.
3. **Import a knowledge package** — Knowledge Package Workbench → Import (.zip).
4. **Configure its data source** — select the imported package in the Knowledge Package Workbench, open the Data Source tab, choose a provider, complete the form, test it, and save. The source belongs only to that package in the current workspace.
5. **Ask** — start a New Chat and try the package's typical questions, e.g. *"Which design versions does manufacturing item MAT-3021 map to?"*; tool-call details for each step are available in the Trace panel on the right.

Knowledge-package authoring and its design-time workflow are maintained separately. This repository documents the Consumer runtime that imports and executes validated package archives.

# 💻 Development Guide

Module layout, relative to `common/knowledge-scaffold/`:

```text
.
├── consumer/                 # Runtime main app: backend, frontend, deploy scripts, SDK, app docs
├── auth-server/              # Standalone auth service (OAuth2/OIDC subset, required by Consumer)
├── contracts/                # Solver contracts and conformance checks
├── solvers/                  # Independent optional Solver services
└── docs/                     # Repository-level docs (translated READMEs, etc.)
```

Runtime data defaults to `consumer/.onto-runtime/`. Verification blocks below each start from the **repository root**. Use the appropriate Python virtual environment and install frontend dependencies beforehand:

```bash
# consumer backend tests
cd common/knowledge-scaffold/consumer/backend
python -m pip install -r requirements-test.txt
PYTHONPATH=. python -m pytest tests
```

```bash
# consumer frontend checks
cd common/knowledge-scaffold/consumer/frontend
npm run lint
npm test
npm run build
```

Source startup, from the repository root:

```bash
cd common/knowledge-scaffold/consumer
bash ./run_docker.sh latest all
```

To build a release package, start again from the repository root:

```bash
cd common/knowledge-scaffold/consumer
./build.sh v1.2.0
```

`v1.2.0` is an example release label. Install the resulting package using its `deploy/deploy.sh`; see [consumer/deploy/README.md](../consumer/deploy/README.md) for prerequisites and installation steps. The Modeling workbench is outside the Consumer deployment boundary.

Documentation map:

| Document | Content |
| --- | --- |
| [consumer/README.md](../consumer/README.md) | Full startup, runtime directory, configuration and architecture guide |
| [consumer/backend/README-CN.md](../consumer/backend/README-CN.md) | Backend modules, API entries, runtime config and tests |
| [consumer/frontend/README.md](../consumer/frontend/README.md) | Frontend pages, dev commands, run flow and verification |
| [consumer/sdk/README.md](../consumer/sdk/README.md) | SDK layout and publishing |
| [consumer/deploy/README.md](../consumer/deploy/README.md) | Consumer image building, release packages and installation |
| [auth-server/README.md](../auth-server/README.md) | Standalone auth service: endpoints, configuration, and operation |

# ❓ FAQ

- **The console starts but chat replies fail** — check the default model and connection in Configuration Center → Global → Model Pool. Check `LLM_*` variables if you use `.env` to supply initial model settings.
- **Business data queries return nothing** — a package only queries its own data source in the *current workspace*; select the package in the Knowledge Package Workbench, open Data Source, verify the configuration, and test it again.
- **Windows dependency install fails with path errors** — enable long-path support; see [consumer/README.md](../consumer/README.md).

# License

This module uses the [Apache License 2.0](../LICENSE), copied unchanged from the
parent repository. [NOTICE](../NOTICE) records project attribution. The Consumer
release bundle carries both files at its root; a missing or empty file stops the
release build.

Third-party open source components remain subject to the licenses and notices of
their respective copyright holders. Reconcile those against the actual artifacts
before distributing images.

# 🤝 Contributing

Issues and pull requests are welcome, especially around:

- Knowledge package format, import validation, and example cases
- Business data providers, graph providers, and tool extensions
- Agent loop, sub-agent orchestration, memory and evolution strategies
- Evaluation platform, test-case generation, trace replay and quality metrics
- Documentation, deploy scripts, and developer experience

Keep changes focused, and describe verification steps, blast radius, and compatibility implications in your PR.
