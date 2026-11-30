"""tag governance registry

Revision ID: d5e6f7a8b9c0
Revises: c3d4e5f6a7b8
Create Date: 2026-10-19

- 新表 tag_definitions：标签生命周期（candidate→active→retired）+
  owner/TTL/证据定义/审批人/版本/并入留痕。
"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa

from alembic import op

revision: str = "d5e6f7a8b9c0"
down_revision: str | None = "c3d4e5f6a7b8"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table(
        "tag_definitions",
        sa.Column("id", sa.String(64), primary_key=True),
        sa.Column("tag", sa.String(80), nullable=False, unique=True),
        sa.Column("kind", sa.String(24), nullable=False, server_default="intent"),
        sa.Column("label_cn", sa.String(80), nullable=False, server_default=""),
        sa.Column("definition", sa.Text(), nullable=False, server_default=""),
        sa.Column("owner", sa.String(64), nullable=False, server_default=""),
        sa.Column("ttl_hours", sa.Integer(), nullable=True),
        sa.Column("requires_evidence", sa.Boolean(), nullable=False, server_default=sa.true()),
        sa.Column("requires_verification", sa.Boolean(), nullable=False, server_default=sa.false()),
        sa.Column("status", sa.String(16), nullable=False, server_default="candidate"),
        sa.Column("merged_into", sa.String(64), nullable=True),
        sa.Column("version", sa.Integer(), nullable=False, server_default="1"),
        sa.Column("approved_by", sa.String(64), nullable=False, server_default=""),
        sa.Column("created_at", sa.DateTime(), nullable=False),
        sa.Column("updated_at", sa.DateTime(), nullable=False),
    )


def downgrade() -> None:
    op.drop_table("tag_definitions")
