"""Public data rejects operating-system paths without blocking relative text."""

import pytest

from task_discovery_builder.candidate.safety import CandidateSafetyError, validate_public_safe


@pytest.mark.parametrize(
    "value",
    [
        "/home/", "/tmp/", "/var", "/Users", "/home/person/doc", "/Users/person/doc",
        "/tmp/cache", "/var/log", r"C:\\private\\file", r"\\\\server\\share",
    ],
)
def test_host_paths_are_rejected(value: str) -> None:
    with pytest.raises(CandidateSafetyError) as exc:
        validate_public_safe(value)
    assert exc.value.code == "candidate.host_path"


@pytest.mark.parametrize("value", ["tmp/cache", "/temporary/cache", "homework/report"])
def test_other_text_remains_valid(value: str) -> None:
    validate_public_safe(value)
