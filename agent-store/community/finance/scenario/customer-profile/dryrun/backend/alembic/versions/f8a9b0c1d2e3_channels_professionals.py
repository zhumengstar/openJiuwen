"""渠道触达与专业协作方。

- channel_messages：draft→prepared→confirmed→queued→sent/failed/cancelled
  状态机 + 短时确认凭证绑定要素 + 模拟回执（synthetic 标记）；
- professional_parties：协作方准入/资质/冲突治理；
- referral_packs：转介包准备/预览（受控披露工件，不自动外发）。
"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa

from alembic import op

revision: str = "f8a9b0c1d2e3"
down_revision: str | None = "e7f8a9b0c1d2"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table(
        "channel_messages",
        sa.Column("id", sa.String(64), primary_key=True),
        sa.Column("action_id", sa.String(64), nullable=False, index=True),
        sa.Column("customer_id", sa.String(64), nullable=False, index=True),
        sa.Column("channel", sa.String(16), nullable=False, server_default="sms"),
        sa.Column("template_id", sa.String(64), nullable=False, server_default=""),
        sa.Column("template_version", sa.Integer(), nullable=False, server_default="1"),
        sa.Column("content", sa.Text(), nullable=False, server_default=""),
        sa.Column("status", sa.String(16), nullable=False, server_default="draft", index=True),
        sa.Column("purpose", sa.String(32), nullable=False, server_default="customer_service"),
        sa.Column("recipient", sa.String(64), nullable=False, server_default=""),
        sa.Column("confirm_token", sa.String(120), nullable=False, server_default="", index=True),
        sa.Column("confirm_expires_at", sa.DateTime(), nullable=True),
        sa.Column("confirmed_by", sa.String(64), nullable=False, server_default=""),
        sa.Column("confirmed_at", sa.DateTime(), nullable=True),
        sa.Column("bound_actor", sa.String(64), nullable=False, server_default=""),
        sa.Column("bound_purpose", sa.String(32), nullable=False, server_default=""),
        sa.Column("bound_recipient", sa.String(64), nullable=False, server_default=""),
        sa.Column("bound_input_revision", sa.String(160), nullable=False, server_default=""),
        sa.Column("precheck", sa.JSON(), nullable=False, server_default="{}"),
        sa.Column("receipt", sa.JSON(), nullable=False, server_default="{}"),
        sa.Column("send_key", sa.String(120), nullable=False, server_default=""),
        sa.Column("error_reason", sa.String(240), nullable=False, server_default=""),
        sa.Column("created_by", sa.String(64), nullable=False, server_default=""),
        sa.Column("created_at", sa.DateTime(), nullable=False),
        sa.Column("updated_at", sa.DateTime(), nullable=False),
        sa.UniqueConstraint("action_id", "channel", "template_version", "send_key", name="uq_channel_send"),
    )
    op.create_table(
        "professional_parties",
        sa.Column("id", sa.String(64), primary_key=True),
        sa.Column("party_id", sa.String(80), nullable=False, unique=True),
        sa.Column("name", sa.String(200), nullable=False, server_default=""),
        sa.Column("profession", sa.String(64), nullable=False, server_default=""),
        sa.Column("qualification_refs", sa.JSON(), nullable=False, server_default="[]"),
        sa.Column("admission_status", sa.String(24), nullable=False, server_default="pending"),
        sa.Column("admission_valid_to", sa.DateTime(), nullable=True),
        sa.Column("conflict_status", sa.String(24), nullable=False, server_default="none"),
        sa.Column("case_scope", sa.String(120), nullable=False, server_default=""),
        sa.Column("purpose", sa.String(32), nullable=False, server_default="customer_service"),
        sa.Column("reviewer", sa.String(64), nullable=False, server_default=""),
        sa.Column("revision", sa.Integer(), nullable=False, server_default="1"),
        sa.Column("created_at", sa.DateTime(), nullable=False),
        sa.Column("updated_at", sa.DateTime(), nullable=False),
    )
    op.create_table(
        "referral_packs",
        sa.Column("id", sa.String(64), primary_key=True),
        sa.Column("party_id", sa.String(80), nullable=False, index=True),
        sa.Column("customer_id", sa.String(64), nullable=False, index=True),
        sa.Column("case_ref", sa.String(120), nullable=False, server_default=""),
        sa.Column("purpose", sa.String(32), nullable=False, server_default="customer_service"),
        sa.Column("status", sa.String(16), nullable=False, server_default="prepared"),
        sa.Column("pack_content", sa.JSON(), nullable=False, server_default="{}"),
        sa.Column("checks", sa.JSON(), nullable=False, server_default="{}"),
        sa.Column("watermark", sa.String(120), nullable=False, server_default=""),
        sa.Column("expires_at", sa.DateTime(), nullable=True),
        sa.Column("missing_items", sa.JSON(), nullable=False, server_default="[]"),
        sa.Column("created_by", sa.String(64), nullable=False, server_default=""),
        sa.Column("created_at", sa.DateTime(), nullable=False),
        sa.Column("updated_at", sa.DateTime(), nullable=False),
    )


def downgrade() -> None:
    op.drop_table("referral_packs")
    op.drop_table("professional_parties")
    op.drop_table("channel_messages")
