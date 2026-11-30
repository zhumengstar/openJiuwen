# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.

"""Exercise release packaging with synthetic inputs and a stub Docker CLI."""

import hashlib
import os
import shutil
import subprocess
import tarfile
from pathlib import Path

import pytest

DEPLOY_ROOT = Path(__file__).resolve().parents[1]
REQUIRED_NOTICES = ("LICENSE", "NOTICE")


def _bash_executable() -> str:
    if os.name == "nt":
        git_path = shutil.which("git")
        if git_path:
            git_bash = Path(git_path).parent.parent / "bin" / "bash.exe"
            if git_bash.is_file():
                return str(git_bash)
    bash_path = shutil.which("bash")
    if bash_path is None:
        pytest.skip("Bash is required")
    return bash_path


def _write_script(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8", newline="\n")
    path.chmod(0o755)


@pytest.fixture
def release_source(tmp_path):
    repository = tmp_path / "source"
    consumer = repository / "consumer"
    deploy = consumer / "deploy"
    deploy.mkdir(parents=True)
    solver_deploy = repository / "plugins" / "solver" / "deploy"
    solver_deploy.mkdir(parents=True)
    (solver_deploy / "docker-compose.solver.release.yml").write_text(
        "# Synthetic solver overlay\n", encoding="utf-8"
    )
    (repository / "auth-server").mkdir()
    for component in ("backend", "frontend"):
        (consumer / component).mkdir()
        (consumer / component / ".env.example").write_text(
            "# Synthetic release test configuration\n", encoding="utf-8"
        )
    for name in REQUIRED_NOTICES:
        (repository / name).write_text(f"Synthetic notice for {name}\n", encoding="utf-8")
    _write_script(
        deploy / "build_release.sh",
        (DEPLOY_ROOT / "build_release.sh").read_text(encoding="utf-8"),
    )
    _write_script(deploy / "build_jiuwenbox.sh", "#!/bin/bash\nexit 0\n")
    fake_bin = tmp_path / "fake-bin"
    fake_bin.mkdir()
    docker_log = tmp_path / "docker-calls.txt"
    _write_script(
        fake_bin / "docker",
        '#!/bin/bash\nset -eu\n'
        'printf "%s\\n" "$*" >> "$FAKE_DOCKER_LOG"\n'
        'case "$1" in\n'
        '  buildx|build) exit 0 ;;\n'
        '  save) printf "synthetic image payload\\n" > "$3" ;;\n'
        '  *) exit 64 ;;\n'
        'esac\n',
    )
    environment = os.environ.copy()
    environment["PATH"] = str(fake_bin) + os.pathsep + environment.get("PATH", "")
    environment["FAKE_DOCKER_LOG"] = docker_log.as_posix()
    return repository, environment, docker_log


def _build_release(repository: Path, environment: dict[str, str]):
    return subprocess.run(
        [
            _bash_executable(),
            str(repository / "consumer" / "deploy" / "build_release.sh"),
            "--version",
            "v-test",
            "--arch",
            "amd",
            "--cpu-level",
            "v2",
        ],
        env=environment,
        text=True,
        capture_output=True,
        check=False,
    )


def test_release_carries_notices_with_matching_checksums(release_source):
    repository, environment, _ = release_source
    expected_notices = list(REQUIRED_NOTICES)

    result = _build_release(repository, environment)
    assert result.returncode == 0, result.stdout + result.stderr
    package = repository / "consumer" / "dist" / "onto-agent-v-test-linux-amd64-v2.tar.gz"
    with tarfile.open(package) as archive:
        contents = {
            member.name.removeprefix("onto-agent/"): archive.extractfile(member).read()
            for member in archive.getmembers()
            if member.isfile()
        }
    for name in expected_notices:
        assert contents.get(name) == (repository / name).read_bytes()
    assert "NOTICE" in contents
    checksum_lines = contents["checksums.txt"].decode().splitlines()
    checksums = {
        name.removeprefix("*"): digest
        for digest, name in (line.split(maxsplit=1) for line in checksum_lines)
    }
    for name in [*expected_notices, "VERSION", "deploy/manifest.json"]:
        assert checksums.get(name) == hashlib.sha256(contents[name]).hexdigest()
    assert len([name for name in checksums if name.startswith("images/")]) == 6


@pytest.mark.parametrize("name", REQUIRED_NOTICES)
@pytest.mark.parametrize("state", ["missing", "empty"])
def test_release_rejects_missing_or_empty_required_notice_before_docker(release_source, name, state):
    repository, environment, docker_log = release_source
    notice = repository / name
    if state == "missing":
        notice.unlink()
    else:
        notice.write_bytes(b"")

    result = _build_release(repository, environment)

    assert result.returncode != 0
    assert name in result.stderr
    assert not docker_log.exists(), "Required notices must be validated before building images"
    assert not list((repository / "consumer").glob("dist/*.tar.gz"))
