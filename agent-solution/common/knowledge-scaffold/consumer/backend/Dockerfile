# Backend Dockerfile for the FastAPI ASGI application
FROM python:3.11-slim

WORKDIR /app

RUN sed -i 's/deb.debian.org/repo.huaweicloud.com/g' /etc/apt/sources.list.d/debian.sources 2>/dev/null || \
    sed -i 's/deb.debian.org/repo.huaweicloud.com/g' /etc/apt/sources.list 2>/dev/null || true

# Install system dependencies
RUN apt-get update && apt-get install -y \
    gcc \
    curl \
    && rm -rf /var/lib/apt/lists/*

# The Consumer image is built from the repository root so the public solver
# service contract can be packaged without copying the Solver Service source.
# Keep requirements in its own layer for better build caching.
COPY consumer/backend/requirements.txt ./requirements.txt

# Install Python dependencies
RUN pip install --no-cache-dir -i https://repo.huaweicloud.com/repository/pypi/simple -r requirements.txt


# Copy the Consumer application.
COPY consumer/backend/ ./
# CCE maintenance runs explicitly as a Job; application startup is unchanged.
COPY consumer/deploy/cce/maintenance.py /opt/opsctl/cce_maintenance.py
COPY consumer/deploy/cce/sandbox_probe.py /opt/opsctl/cce_sandbox_probe.py
# The in-process Solver plugin and the OR-Tools service DTO contract it needs.
# Both land on the application root so the existing import paths stay valid;
# the independent Solver Service implementation stays outside the image.
COPY plugins/solver/backend/solver_coordination/ /app/solver_coordination/
COPY plugins/solver/contracts/solver_contracts/__init__.py /app/solver_contracts/__init__.py
COPY plugins/solver/contracts/solver_contracts/ortools/ /app/solver_contracts/ortools/

# Bind authoritative results/checkpoints to the exact shipped source,
# installed Python distributions and interpreter runtime.
RUN python agent/direct_execution/build_revision.py \
    --root /app \
    --output /app/.app-runtime-revision

# .onto-runtime directory is volume-mounted at runtime; no local data/logs dirs needed

# Expose Consumer ASGI and standalone MCP ports
EXPOSE 5055 7488

# Set environment variables
ENV PYTHONUNBUFFERED=1

STOPSIGNAL SIGTERM

# Run the application
CMD ["uvicorn", "app:create_app", "--factory", "--host=0.0.0.0", "--port=5055", "--workers=1", "--timeout-graceful-shutdown=45", "--access-log"]
