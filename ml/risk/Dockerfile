# The risk model server (stage S, ADR-0023). Build context: ml/
#   docker build -f ml/risk/Dockerfile -t facepal/risk-model ml
# The image trains the synthetic baseline at build time (deterministic, about 15 seconds), so
# the local stack has a model. KServe ignores it and mounts the registered model at
# /mnt/models instead.
FROM python:3.13-slim AS base
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 && rm -rf /var/lib/apt/lists/*
WORKDIR /app/risk
COPY risk/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY features/features.yaml /app/features/features.yaml
COPY risk/facepal_risk ./facepal_risk

FROM base AS train
RUN python -m facepal_risk train --out /models/baseline --version lgbm-local

FROM base
COPY --from=train /models/baseline /mnt/models
RUN useradd --uid 10001 --no-create-home model
USER 10001
EXPOSE 8080
ENTRYPOINT ["python", "-m", "facepal_risk"]
# Run alone (docker run -p) it listens on every address; the model chart binds 127.0.0.1 behind
# the workload proxy instead (ADR-0054).
CMD ["serve", "--model", "/mnt/models", "--port", "8080", "--host", "0.0.0.0"]
