# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import json
import os
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEPLOY = ROOT / "deploy"


def test_release_requirements_define_consumer_contract() -> None:
    payload = json.loads((DEPLOY / "release-requirements.json").read_text())
    assert payload["bash_min_version"] == "3.2"
    assert payload["docker_min_version"] == "20.10"
    assert "python_min_version" not in payload
    assert set(payload["cpu_requirements"]) == {"amd64-v1", "amd64-v2", "arm64"}


def test_build_cli_and_manifest_are_consumer_only() -> None:
    script = (DEPLOY / "build_release.sh").read_text()
    assert "--version <version>" in script
    assert "--cpu-level <v1|v2>" in script
    assert '"opsctl_runtime_image"' in script
    assert "modeling_image" not in script


def test_opsctl_has_phase1_commands() -> None:
    result = subprocess.run([str(DEPLOY / "opsctl"), "--help"], text=True, capture_output=True)
    assert result.returncode == 0
    for command in ("install", "preflight", "deploy", "verify", "status", "logs", "synthetic-chat", "upgrade"):
        assert command in result.stdout
    assert "modeling" not in result.stdout.lower()


def test_consumer_scope_has_no_modeling_services() -> None:
    files = [
        DEPLOY / "opsctl",
        DEPLOY / "opsctl-lib" / "common.sh",
        DEPLOY / "opsctl-lib" / "report.sh",
        DEPLOY / "install.sh",
        DEPLOY / "upgrade.sh",
    ]
    for path in files:
        assert "mw-modeling" not in path.read_text()
        assert "MODELING_PORT" not in path.read_text()


def test_status_reports_container_id_and_image() -> None:
    report = (DEPLOY / "opsctl-lib" / "report.sh").read_text()
    assert "{{.ID}}" in report
    assert "{{.Image}}" in report
    assert "CONTAINER ID" in report


def test_logs_focus_on_backend_and_mcp_file_logs() -> None:
    opsctl = (DEPLOY / "opsctl").read_text()
    assert 'onto-agent-backend|onto-agent-mcp' in opsctl
    assert 'docker cp "${name}:${container_path}/."' in opsctl


def test_release_compose_contains_only_consumer_services() -> None:
    compose = (DEPLOY / "docker-compose.release.yml").read_text()
    assert "backend:" in compose
    assert "mcp:" in compose
    assert "frontend:" in compose
    assert "auth-server:" in compose
    assert "jiuwenbox:" in compose
    assert "mw-modeling" not in compose


def test_state_io_runtime_uses_current_host_uid_and_gid() -> None:
    common = (DEPLOY / "common.sh").read_text()

    assert 'runtime_user="$(id -u):$(id -g)"' in common
    assert '--user "${runtime_user}"' in common


def test_bind_storage_migrations_use_current_host_uid_and_gid() -> None:
    migrate = (DEPLOY / "migrate.sh").read_text()

    assert 'MIGRATION_RUNTIME_USER="$(id -u):$(id -g)"' in migrate
    assert 'MIGRATION_RUNTIME_USER="0:0"' in migrate
    assert '--user "${MIGRATION_RUNTIME_USER}"' in migrate


def test_bundled_compose_uses_daemon_api_version() -> None:
    common = (DEPLOY / "common.sh").read_text()

    assert "docker version --format '{{.Server.APIVersion}}'" in common
    assert "DOCKER_API_VERSION=%s" in common


def test_source_frontend_tls_overlay_uses_compose_env_value(tmp_path: Path) -> None:
    consumer = tmp_path / "consumer"
    (consumer / "backend").mkdir(parents=True)
    (consumer / "frontend").mkdir()
    run_docker = consumer / "run_docker.sh"
    run_docker.write_bytes((ROOT / "run_docker.sh").read_bytes())
    run_docker.chmod(0o755)
    fake_bin = tmp_path / "bin"
    fake_bin.mkdir()
    docker = fake_bin / "docker"
    docker.write_text(
        "#!/bin/sh\n"
        "if [ \"$1 $2\" = 'compose version' ]; then exit 0; fi\n"
        "printf '%s\\n' \"$@\" > \"$DOCKER_TEST_LOG\"\n",
        encoding="utf-8",
    )
    docker.chmod(0o755)
    log = tmp_path / "docker-args"
    environment = dict(os.environ, PATH=f"{fake_bin}:{os.environ['PATH']}", DOCKER_TEST_LOG=str(log))

    for value, tls_expected in (
        ("FRONTEND_TLS_ENABLED=true\n", True),
        ('FRONTEND_TLS_ENABLED="true" # comment\n', True),
        ("FRONTEND_TLS_ENABLED=true\r\n", True),
        ("export FRONTEND_TLS_ENABLED=true\n", True),
        ("FRONTEND_TLS_ENABLED=false\n", False),
        ("", False),
    ):
        (consumer / "backend" / ".env").write_text(value, encoding="utf-8", newline="")
        result = subprocess.run(
            [str(run_docker), "test", "frontend"],
            env=environment, capture_output=True, text=True,
        )
        assert result.returncode == 0, result.stderr
        assert ("docker-compose.tls.yml" in log.read_text(encoding="utf-8")) == tls_expected

    (consumer / "backend" / ".env").write_text("FRONTEND_TLS_ENABLED=True\n", encoding="utf-8")
    result = subprocess.run(
        [str(run_docker), "test", "frontend"],
        env=environment, capture_output=True, text=True,
    )
    assert result.returncode != 0
    assert "FRONTEND_TLS_ENABLED must be true or false" in result.stderr


def test_deployment_env_readers_accept_compose_tls_flag(tmp_path: Path) -> None:
    env_file = tmp_path / ".env"
    env_file.write_bytes(b'export FRONTEND_TLS_ENABLED="true" # comment\r\n')
    reader = tmp_path / "read-env.sh"
    for source, function in (
        (DEPLOY / "opsctl-lib" / "common.sh", "env_get"),
        (DEPLOY / "common.sh", "read_env_value"),
    ):
        reader.write_text(
            f'#!/bin/bash\nsource "$DEPLOY_READER_PATH"\n{function} "$ENV_FILE" FRONTEND_TLS_ENABLED\n',
            encoding="utf-8",
        )
        reader.chmod(0o755)
        result = subprocess.run(
            [str(reader)],
            env=dict(os.environ, ENV_FILE=str(env_file), DEPLOY_READER_PATH=str(source)),
            capture_output=True, text=True,
        )
        assert result.returncode == 0, result.stderr
        assert result.stdout == "true"


VERIFY_SOLVER_FAKE_DOCKER = """#!/bin/sh
if [ "$1" = "container" ] && [ "$2" = "inspect" ]; then
    for name in "$@"; do :; done
    [ "$name" = "solver-ortools" ] && [ -n "${FAKE_SOLVER_HEALTH:-}" ] || exit 1
    case "$*" in
        *.Name*) printf '/solver-ortools\\n' ;;
        *--format*) printf '%s\\n' "$FAKE_SOLVER_HEALTH" ;;
    esac
    exit 0
fi
if [ "$1" = "exec" ]; then
    printf '%s\\n' "$@" > "$FAKE_EXEC_ARGS"
    printf '%s\\n' "$FAKE_EXEC_OUTPUT"
    exit "${FAKE_EXEC_STATUS:-0}"
fi
exit 1
"""


def _run_verify_solver(tmp_path: Path, backend_env: str, **fake: str) -> tuple[list[list[str]], str, Path]:
    bundle = tmp_path / "bundle"
    (bundle / "backend").mkdir(parents=True)
    (bundle / "deploy").mkdir()
    (bundle / "deploy" / "opsctl-lib").mkdir()
    for name in ("common.sh", "report.sh"):
        (bundle / "deploy" / "opsctl-lib" / name).write_bytes((DEPLOY / "opsctl-lib" / name).read_bytes())
    (bundle / "backend" / ".env").write_text(backend_env, encoding="utf-8")
    fake_bin = tmp_path / "bin"
    fake_bin.mkdir()
    docker = fake_bin / "docker"
    docker.write_text(VERIFY_SOLVER_FAKE_DOCKER, encoding="utf-8")
    docker.chmod(0o755)
    checks = tmp_path / "checks.tsv"
    exec_args = tmp_path / "exec-args"
    runner = tmp_path / "verify-solver.sh"
    runner.write_text(
        '#!/bin/bash\n'
        'source "$OPSCTL_LIB_UNDER_TEST/common.sh"\n'
        'source "$OPSCTL_LIB_UNDER_TEST/report.sh"\n'
        'CHECK_FILE="$VERIFY_CHECK_FILE"\n'
        'OPERATION_LOG="$VERIFY_OPERATION_LOG"\n'
        'verify_solver\n'
        'printf "%s" "$OPERATION_STATUS"\n',
        encoding="utf-8",
    )
    runner.chmod(0o755)
    environment = dict(
        os.environ,
        PATH=f"{fake_bin}:{os.environ['PATH']}",
        OPSCTL_LIB_UNDER_TEST=str(bundle / "deploy" / "opsctl-lib"),
        VERIFY_CHECK_FILE=str(checks),
        VERIFY_OPERATION_LOG=str(tmp_path / "commands.log"),
        FAKE_EXEC_ARGS=str(exec_args),
        FAKE_SOLVER_HEALTH=fake.get("solver_health", ""),
        FAKE_EXEC_OUTPUT=fake.get("exec_output", ""),
        FAKE_EXEC_STATUS=fake.get("exec_status", "0"),
    )
    result = subprocess.run([str(runner)], env=environment, capture_output=True, text=True)
    assert result.returncode == 0, result.stderr
    rows = [line.split("\t") for line in checks.read_text(encoding="utf-8").splitlines()] if checks.exists() else []
    return rows, result.stdout, exec_args


def test_verify_solver_is_silent_when_the_solver_is_not_deployed(tmp_path: Path) -> None:
    rows, status, _ = _run_verify_solver(tmp_path, "USER_MAX_COUNT=10\n")

    assert rows == []
    assert status == "0"


def test_verify_solver_warns_about_an_unconnected_solver_container(tmp_path: Path) -> None:
    rows, status, _ = _run_verify_solver(tmp_path, "SOLVER_ENABLED=false\n", solver_health="healthy")

    assert [(row[0], row[1]) for row in rows] == [("VERIFY-SOLVER", "WARN")]
    assert status == "10"


def test_verify_solver_records_an_authenticated_capability_query(tmp_path: Path) -> None:
    rows, status, exec_args = _run_verify_solver(
        tmp_path,
        "SOLVER_ENABLED=true\n",
        solver_health="healthy",
        exec_output="api_versions=ortools.solver.v1 engine=ortools-cp-sat/9.15.6755",
    )

    assert [(row[0], row[1]) for row in rows] == [
        ("VERIFY-SOLVER-CONTAINER", "PASS"),
        ("VERIFY-SOLVER-CONNECTOR", "PASS"),
    ]
    assert "engine=ortools-cp-sat/9.15.6755" in rows[1][3]
    assert status == "0"
    args = exec_args.read_text(encoding="utf-8")
    assert args.startswith("exec\nonto-agent-backend\npython\n-c\n")
    assert "/api/v1/capabilities" in args
    assert "Bearer" in args


def test_verify_solver_blocks_when_the_backend_cannot_reach_the_solver(tmp_path: Path) -> None:
    rows, status, _ = _run_verify_solver(
        tmp_path,
        "SOLVER_ENABLED=true\n",
        solver_health="healthy",
        exec_output="RuntimeError: backend has no Solver token file setting",
        exec_status="1",
    )

    assert [(row[0], row[1]) for row in rows] == [
        ("VERIFY-SOLVER-CONTAINER", "PASS"),
        ("VERIFY-SOLVER-CONNECTOR", "BLOCK"),
    ]
    assert "no Solver token file" in rows[1][3]
    assert status == "20"


def test_verify_solver_blocks_when_the_enabled_solver_container_is_missing(tmp_path: Path) -> None:
    rows, status, _ = _run_verify_solver(tmp_path, "SOLVER_ENABLED=true\n")

    assert [(row[0], row[1]) for row in rows] == [("VERIFY-SOLVER-CONTAINER", "BLOCK")]
    assert status == "20"


def _finish_operation(tmp_path: Path, checks: str) -> subprocess.CompletedProcess[str]:
    runner = tmp_path / "finish-operation.sh"
    runner.write_text(
        '#!/bin/bash\n'
        'source "$OPSCTL_LIB_UNDER_TEST/common.sh"\n'
        'begin_operation preflight\n'
        f'{checks}\n'
        'finish_operation\n',
        encoding="utf-8",
    )
    runner.chmod(0o755)
    environment = dict(
        os.environ,
        OPSCTL_LIB_UNDER_TEST=str(DEPLOY / "opsctl-lib"),
        OPSCTL_REPORT_ROOT=str(tmp_path / "reports"),
        OPSCTL_SESSION_ID="session",
    )
    return subprocess.run([str(runner)], env=environment, capture_output=True, text=True)


def test_blocked_operation_prints_the_reason_without_the_rest_of_the_log(tmp_path: Path) -> None:
    delegate = tmp_path / "delegate.sh"
    delegate.write_text(
        '#!/bin/bash\n'
        'echo "SYNTHETIC_SETTING=synthetic-value"\n'
        'echo "[deploy][error] synthetic reason" >&2\n'
        'exit 1\n',
        encoding="utf-8",
    )

    result = _finish_operation(
        tmp_path,
        'pass_check HOST-OS "Linux"\n'
        f'run_delegate PREFLIGHT-CONFIG "配置预检" bash "{delegate}"',
    )

    assert result.returncode == 20
    lines = result.stdout.splitlines()
    assert lines[:2] == [
        "[opsctl][BLOCK] PREFLIGHT-CONFIG: 配置预检失败（退出码1）",
        "[deploy][error] synthetic reason",
    ]
    assert lines[2].startswith("[opsctl][BLOCK] preflight，报告：")
    assert "synthetic-value" not in result.stdout
    assert "HOST-OS" not in result.stdout


def test_passing_operation_prints_only_the_report_line(tmp_path: Path) -> None:
    result = _finish_operation(tmp_path, 'pass_check HOST-OS "Linux"\nwarn_check HOST-SWAP "no swap"')

    assert result.returncode == 10
    assert len(result.stdout.splitlines()) == 1
    assert result.stdout.startswith("[opsctl][WARN] preflight，报告：")
