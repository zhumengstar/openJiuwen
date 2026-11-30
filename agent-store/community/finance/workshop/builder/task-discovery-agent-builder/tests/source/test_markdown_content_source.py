from __future__ import annotations

import os
from pathlib import Path

import pytest

from task_discovery_builder.source.content import ContentRecordStatus
from task_discovery_builder.source.content.markdown import MarkdownContentSource


def write_policy(
    root: Path,
    *,
    filename: str = "policy.md",
    document_id: str = "policy-double-core",
    title: str = "示例流程",
    version: str = "1",
    status: str = "active",
    acl: str = '  - "*"',
    body: str = "# 示例流程\n\n由项目经理发起。\n\n## 执行人\n\n当前执行人为员工052。",
) -> Path:
    path = root / filename
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        "\n".join(
            [
                "---",
                f"document_id: {document_id}",
                f"title: {title}",
                f"source_version: {version}",
                "observed_at: 2026-09-20T10:00:00+08:00",
                "allowed_principals:",
                acl,
                "allowed_purposes:",
                "  - task-discovery",
                "required_scopes:",
                "  - workcase:read",
                "canonical_uri: oa://policy/double-core",
                f"status: {status}",
                "---",
                body,
            ]
        ),
        encoding="utf-8",
    )
    return path


def source(root: Path, **kwargs) -> MarkdownContentSource:  # type: ignore[no-untyped-def]
    return MarkdownContentSource(
        tenant_id="tenant-a",
        source_id="policy-markdown",
        root=root,
        **kwargs,
    )


def test_reads_multisection_markdown_with_logical_evidence_locations(tmp_path: Path) -> None:
    write_policy(tmp_path, filename="policies/double-core.md")
    snapshot = source(tmp_path).load_snapshot()

    assert len(snapshot.records) == 2
    assert {item.title for item in snapshot.records} == {"示例流程", "执行人"}
    assert all("policies/double-core.md#" in item.locator.location for item in snapshot.records)
    assert all(str(tmp_path) not in item.locator.location for item in snapshot.records)
    assert snapshot.records[0].allowed_principals == ("*",)


def test_reads_two_documents_as_one_complete_snapshot(tmp_path: Path) -> None:
    write_policy(tmp_path, filename="one.md")
    write_policy(
        tmp_path,
        filename="two.md",
        document_id="policy-sharing",
        title="材料共享",
        body="# 材料共享\n\n对外共享前需要完成脱敏。",
    )
    snapshot = source(tmp_path).load_snapshot()
    assert {item.group_id for item in snapshot.records} == {
        "policy-double-core",
        "policy-sharing",
    }


def test_prepending_unrelated_section_preserves_existing_section_ids(tmp_path: Path) -> None:
    path = write_policy(
        tmp_path,
        body="# 第一章\n\n内容 A。\n\n# 第二章\n\n内容 B。",
    )
    before = {record.title: record.record_id for record in source(tmp_path).load_snapshot().records}

    text = path.read_text(encoding="utf-8")
    path.write_text(
        text.replace(
            "# 第一章",
            "# 新增章节\n\n新增内容。\n\n# 第一章",
        ),
        encoding="utf-8",
    )
    after = {record.title: record.record_id for record in source(tmp_path).load_snapshot().records}

    assert after["第一章"] == before["第一章"]
    assert after["第二章"] == before["第二章"]


def test_rejects_document_id_reused_by_two_files(tmp_path: Path) -> None:
    write_policy(tmp_path, filename="one.md")
    write_policy(tmp_path, filename="two.md", body="# 另一篇\n\n不同内容。")
    with pytest.raises(ValueError, match="duplicate-document-id"):
        source(tmp_path).load_snapshot()


def test_withdrawn_document_can_have_empty_body(tmp_path: Path) -> None:
    write_policy(tmp_path, status="withdrawn", body="")
    snapshot = source(tmp_path).load_snapshot()

    assert len(snapshot.records) == 1
    assert snapshot.records[0].status is ContentRecordStatus.WITHDRAWN
    assert snapshot.records[0].content == ""


def test_allows_bounded_leafwiki_front_matter_without_weakening_required_fields(
    tmp_path: Path,
) -> None:
    path = write_policy(tmp_path)
    text = path.read_text(encoding="utf-8").replace(
        "status: active",
        "leafwiki_id: page-123\nleafwiki_pinned: false\ntags:\n  - policy\nstatus: active",
    )
    path.write_text(text, encoding="utf-8")

    snapshot = source(tmp_path).load_snapshot()
    assert snapshot.records[0].metadata["leafwiki_id"] == "page-123"
    assert snapshot.records[0].metadata["tags"] == ["policy"]


@pytest.mark.parametrize(
    ("line", "reason"),
    [
        ("allowed_principals:", "front-matter-explicit-acl-required"),
        ("observed_at: 2026-09-20T10:00:00", "observed_at must include"),
        ("source_version: latest", "source_version must be"),
    ],
)
def test_rejects_missing_or_invalid_required_metadata(
    tmp_path: Path, line: str, reason: str
) -> None:
    path = write_policy(tmp_path)
    text = path.read_text(encoding="utf-8")
    if line == "allowed_principals:":
        text = text.replace('allowed_principals:\n  - "*"', "allowed_principals:")
    else:
        key = line.split(":", 1)[0]
        text = "\n".join(line if item.startswith(f"{key}:") else item for item in text.splitlines())
    path.write_text(text, encoding="utf-8")

    with pytest.raises(ValueError, match=reason):
        source(tmp_path).load_snapshot()


def test_rejects_unknown_front_matter_and_non_utf8(tmp_path: Path) -> None:
    path = write_policy(tmp_path)
    text = path.read_text(encoding="utf-8").replace("status: active", "owner: admin\nstatus: active")
    path.write_text(text, encoding="utf-8")
    with pytest.raises(ValueError, match="front-matter-unknown-field"):
        source(tmp_path).load_snapshot()

    path.unlink()
    (tmp_path / "bad.md").write_bytes(b"---\n\xff\n---")
    with pytest.raises(ValueError, match="markdown-must-be-utf8"):
        source(tmp_path).load_snapshot()


def test_enforces_file_and_total_limits(tmp_path: Path) -> None:
    write_policy(tmp_path, filename="one.md")
    write_policy(tmp_path, filename="two.md")
    with pytest.raises(ValueError, match="file-count-limit"):
        source(tmp_path, max_files=1).load_snapshot()
    with pytest.raises(ValueError, match="file-size-limit"):
        source(tmp_path, max_file_bytes=10).load_snapshot()
    with pytest.raises(ValueError, match="total-size-limit"):
        source(tmp_path, max_total_bytes=10).load_snapshot()


def test_rejects_oversized_file_before_opening_a_read_stream(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    write_policy(tmp_path)

    def unexpected_read(*args, **kwargs):  # type: ignore[no-untyped-def]
        raise AssertionError("oversized file must be rejected before stream read")

    monkeypatch.setattr(os, "fdopen", unexpected_read)
    with pytest.raises(ValueError, match="file-size-limit"):
        source(tmp_path, max_file_bytes=10).load_snapshot()


def test_rejects_symlinked_file_or_directory(tmp_path: Path) -> None:
    target = tmp_path / "target"
    target.mkdir()
    write_policy(target)
    link = tmp_path / "linked"
    try:
        os.symlink(target, link, target_is_directory=True)
    except OSError:
        pytest.skip("symlink creation is unavailable")
    with pytest.raises(ValueError, match="directory-symlink-rejected"):
        source(tmp_path).load_snapshot()


def test_empty_root_is_a_valid_complete_snapshot(tmp_path: Path) -> None:
    snapshot = source(tmp_path).load_snapshot()
    assert snapshot.records == ()
    assert snapshot.snapshot_id.startswith("markdown-")
