"""演示登录账号入库：demo_accounts 表。

演示身份（用户名/角色/机构/可见归属范围/展示名）改为持久化在数据库，
认证与账号列表从本表读取；`app/data/demo_users.json` 只作首次播种来源，
运行期代码不再持有账号字面量。表内容由 `python -m app.cli seed` 写入。
"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "h5e6f7a8b9c0"
down_revision: str | None = "g4d5e6f7a8b9"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table(
        "demo_accounts",
        sa.Column("username", sa.String(64), primary_key=True),
        sa.Column("roles", sa.JSON(), nullable=False, server_default="[]"),
        sa.Column("org", sa.String(64), nullable=False, server_default=""),
        sa.Column("owner_scope", sa.JSON(), nullable=False, server_default="[]"),
        sa.Column("display", sa.String(200), nullable=False, server_default=""),
        sa.Column("status", sa.String(16), nullable=False, server_default="active", index=True),
        sa.Column("created_at", sa.DateTime(), nullable=False),
        sa.Column("updated_at", sa.DateTime(), nullable=False),
    )


def downgrade() -> None:
    op.drop_table("demo_accounts")
