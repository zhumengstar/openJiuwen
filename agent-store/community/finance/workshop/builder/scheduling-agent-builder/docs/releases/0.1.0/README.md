# Scheduling Agent Builder 0.1.0 Release Scope

| English name | Chinese name |
| --- | --- |
| Scheduling Agent Builder | 日程智能体构建器 |
| Python distribution | `openjiuwen-finance-scheduling-agent-builder==0.1.0` |

This release is ready to tag and is deliberately limited to the `scheduling_agent_builder` Python package,
its shared Base dependency, and a credential-free request example.

## Included

- Builder contracts, local Developer and Orchestrator implementation;
- local CLI and package-local WebUI assets;
- isolated workspace, artifact, validation and candidate-runtime control code;
- the public `openjiuwen-finance-builder-base` dependency and the foundational
  `openjiuwen==0.1.16` runtime dependency.

## Excluded

- Built-in Scheduling Agent Solution and JiuwenSwarm source/submodule;
- Schedule IT System, Knowledge Service, Collaboration Gateway and mock identity service;
- datasets, test fixtures, E2E scripts, controlled evaluation evidence and runtime logs;
- real credentials, customer data, organization-specific endpoints and deployment configuration.

## Release status

`v0.1.0` has passed the target repository CI/CD version, build, isolated-install,
source-quality, privacy, dependency-security and licence gates. It becomes published only when
the annotated release tag is created and its target commit and artifact facts are recorded.
