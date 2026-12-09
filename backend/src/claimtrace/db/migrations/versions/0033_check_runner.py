"""Track checks owned by the Java worker."""

import sqlalchemy as sa
from alembic import op

revision = "0033"
down_revision = "c5873a4302db"
branch_labels = None
depends_on = None


def upgrade():
    op.add_column("checks", sa.Column("runner", sa.String(8), server_default="python", nullable=False))
    op.add_column("checks", sa.Column("worker_started_at", sa.DateTime(timezone=True), nullable=True))


def downgrade():
    op.drop_column("checks", "worker_started_at")
    op.drop_column("checks", "runner")
