# The reports' daily build (ADR-0039): dbt-trino and this project, nothing else. Build from the
# repository root: docker build -f services/reconciliation/dbt/Dockerfile .
# The fixture seeds come along but are disabled outside the test target (dbt_project.yml).
FROM python:3.13-slim
WORKDIR /dbt
COPY services/reconciliation/dbt/requirements-prod.txt .
RUN pip install --no-cache-dir -r requirements-prod.txt
COPY services/reconciliation/dbt/ .
RUN rm -rf target logs && useradd --uid 10001 --no-create-home dbt && mkdir target logs && chown dbt target logs
USER 10001
ENTRYPOINT ["/dbt/build.sh"]
