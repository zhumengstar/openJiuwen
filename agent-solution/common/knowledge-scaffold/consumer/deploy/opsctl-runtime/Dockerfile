FROM python:3.11-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /opt/opsctl
COPY consumer/deploy/preflight_config.py ./preflight_config.py
COPY consumer/deploy/storage_integrity.py ./storage_integrity.py
COPY consumer/deploy/migrate_persistent_storage.py ./migrate_persistent_storage.py
COPY consumer/deploy/migrate_system_config.py ./migrate_system_config.py
COPY consumer/deploy/migrate_auth_workspace.py ./migrate_auth_workspace.py
COPY consumer/deploy/opsctl-lib/synthetic_chat.py ./opsctl_synthetic_chat.py
COPY consumer/deploy/opsctl-lib/logs.py ./opsctl_logs.py
COPY consumer/deploy/opsctl-lib/report.py ./opsctl_report.py
COPY consumer/deploy/opsctl-lib/state_io.py ./opsctl_state_io.py
COPY consumer/deploy/cce/maintenance.py ./cce_maintenance.py
ENTRYPOINT ["python"]
