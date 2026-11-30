FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    ORTOOLS_SOLVER_STATE_DIR=/var/lib/ortools-solver \
    ORTOOLS_SOLVER_ENFORCE_OS_LIMITS=1

WORKDIR /opt/ortools-solver
COPY plugins/solver/engine/requirements.txt /opt/ortools-solver/requirements.txt
RUN pip install --no-cache-dir -i https://repo.huaweicloud.com/repository/pypi/simple -r requirements.txt \
    && useradd --create-home --uid 10001 solver \
    && mkdir -p /var/lib/ortools-solver \
    && chown -R solver:solver /opt/ortools-solver /var/lib/ortools-solver
COPY plugins/solver/contracts/solver_contracts/__init__.py /opt/ortools-solver/solver_contracts/__init__.py
COPY plugins/solver/contracts/solver_contracts/ortools/ /opt/ortools-solver/solver_contracts/ortools/
COPY plugins/solver/engine/ortools_service/ /opt/ortools-solver/ortools_service/
RUN chown -R solver:solver /opt/ortools-solver

USER solver
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s --retries=3 CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8080/health', timeout=2)"
ENTRYPOINT ["gunicorn", "--bind", "0.0.0.0:8080", "--workers", "1", "--threads", "8", "ortools_service.app:create_app()"]
