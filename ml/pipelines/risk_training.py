"""Kubeflow pipeline: train the risk model, check its gates, register it in MLflow (stage S).

    python ml/pipelines/risk_training.py --out risk_training.yaml

Each step runs the facepal_risk command line in the risk-ml image, so the pipeline does exactly
what `make risk-ml` does locally. Training exits non-zero when a gate fails, which stops the run
before anything reaches the registry. Promotion is not part of the pipeline: it goes through a
reviewed pull request (facepal_risk.registry).
"""

# No "from __future__ import annotations": kfp reads the annotations as real types.
import argparse

from kfp import compiler, dsl

IMAGE = "registry.facepal.example/ml/risk-ml:0.1.0"


@dsl.container_component
def train_model(model: dsl.Output[dsl.Model], version: str):
    return dsl.ContainerSpec(
        image=IMAGE,
        command=["python", "-m", "facepal_risk", "train"],
        args=["--out", model.path, "--version", version],
    )


@dsl.container_component
def register_model(model: dsl.Input[dsl.Model], mlflow_url: str):
    return dsl.ContainerSpec(
        image=IMAGE,
        command=["python", "-m", "facepal_risk", "register"],
        args=["--model", model.path, "--storage-uri", model.uri, "--mlflow", mlflow_url],
    )


@dsl.pipeline(name="facepal-risk-training", description="Train, gate and register the FacePal risk model.")
def risk_training(version: str, mlflow_url: str = "http://mlflow.ml.svc:5000"):
    trained = train_model(version=version)
    trained.set_cpu_limit("4").set_memory_limit("8G")
    register_model(model=trained.outputs["model"], mlflow_url=mlflow_url)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    compiler.Compiler().compile(risk_training, ap.parse_args().out)


if __name__ == "__main__":
    main()
