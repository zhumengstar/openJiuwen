from __future__ import annotations

from types import SimpleNamespace

from web.api.cli_executor import run_cli_command


def test_run_cli_command_explicitly_disables_shell(monkeypatch) -> None:
    seen: dict[str, object] = {}

    def fake_run(cmd, **kwargs):
        seen["cmd"] = cmd
        seen["kwargs"] = kwargs
        return SimpleNamespace(returncode=0, stdout="", stderr="")

    monkeypatch.setattr("web.api.cli_executor.subprocess.run", fake_run)
    monkeypatch.setattr("web.api.cli_executor.shutil.which", lambda _: None)

    result = run_cli_command(["--help"])

    assert result["success"] is True
    assert isinstance(seen["cmd"], list)
    assert seen["kwargs"]["shell"] is False
