"""AIRun.result_text + Predicate lifecycle fields

Revision ID: c3d4e5f6a7b8
Revises: b2c3d4e5f6a7
Create Date: 2026-10-19

- ai_runs 补 result_text（A2A 任务结果冷路径持久，P-A2A-RESTART-RESULT）。
- predicates 补 owner/ttl_hours/approved_by（目录生命周期治理）。
- entity_merges 补 identity_match（类型化同人证明声明留痕）。
"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa

from alembic import op

revision: str = "c3d4e5f6a7b8"
down_revision: str | None = "b2c3d4e5f6a7"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    with op.batch_alter_table("ai_runs", schema=None) as batch_op:
        batch_op.add_column(sa.Column("result_text", sa.Text(), nullable=False, server_default=""))
    with op.batch_alter_table("predicates", schema=None) as batch_op:
        batch_op.add_column(sa.Column("owner", sa.String(64), nullable=False, server_default=""))
        batch_op.add_column(sa.Column("ttl_hours", sa.Integer(), nullable=True))
        batch_op.add_column(sa.Column("approved_by", sa.String(64), nullable=False, server_default=""))
    with op.batch_alter_table("entity_merges", schema=None) as batch_op:
        batch_op.add_column(sa.Column("identity_match", sa.JSON(), nullable=False, server_default="{}"))


def downgrade() -> None:
    with op.batch_alter_table("ai_runs", schema=None) as batch_op:
        batch_op.drop_column("result_text")
    with op.batch_alter_table("predicates", schema=None) as batch_op:
        batch_op.drop_column("approved_by")
        batch_op.drop_column("ttl_hours")
        batch_op.drop_column("owner")
    with op.batch_alter_table("entity_merges", schema=None) as batch_op:
        batch_op.drop_column("identity_match")
