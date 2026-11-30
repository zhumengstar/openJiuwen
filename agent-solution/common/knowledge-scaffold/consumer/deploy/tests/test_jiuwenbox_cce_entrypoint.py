# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Exercise entrypoint control flow without changing the test host mounts."""
import os
from pathlib import Path
import shutil
import subprocess

import pytest

ENTRY = Path(__file__).parents[1] / 'jiuwenbox' / 'cce-entrypoint.sh'
SHELL = shutil.which('sh')
if SHELL is None:
    raise RuntimeError('POSIX shell is required for entrypoint tests')


@pytest.mark.parametrize("failure", ["unshare", "mount"])
def test_setup_failure_does_not_start_application(tmp_path, failure):
    for name, body in [("unshare", 'shift 3\nexec "$@"'), ("mount", "exit 0")]:
        tool = tmp_path / name
        tool.write_text("#!/bin/sh\n" + ("exit 42" if name == failure else body) + "\n")
        tool.chmod(0o755)
    env = dict(os.environ, PATH=str(tmp_path) + ':' + os.environ['PATH'])
    result = subprocess.run([SHELL, str(ENTRY), 'unused'], env=env, capture_output=True)
    assert result.returncode == 42
    assert b'onto-jiuwenbox-entrypoint: not found' not in result.stderr


def test_entrypoint_preserves_arguments_and_exit_code(tmp_path):
    # Substitute only the absolute downstream path so this test needs no root.
    downstream = tmp_path / 'normal-entrypoint'
    downstream.write_text('#!/bin/sh\nexec "$@"\n')
    downstream.chmod(0o755)
    entry = tmp_path / 'entrypoint'
    entry.write_text(ENTRY.read_text().replace('/usr/local/bin/onto-jiuwenbox-entrypoint', str(downstream)))
    for name, body in [('unshare', 'shift 3\nexec "$@"'), ('mount', 'exit 0')]:
        path = tmp_path / name
        path.write_text('#!/bin/sh\n' + body + '\n')
        path.chmod(0o755)
    env = dict(os.environ, PATH=str(tmp_path) + ':' + os.environ['PATH'])
    result = subprocess.run(
        [SHELL, str(entry), SHELL, '-c', 'printf "%s" "$1"; exit 17', 'test', 'a b $x'],
        env=env, capture_output=True,
    )
    assert result.returncode == 17
    assert result.stdout == b'a b $x'
