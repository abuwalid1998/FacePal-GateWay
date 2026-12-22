"""Downloads the model a pod serves and checks it is the reviewed one (ADR-0091).

The pod's init container runs this with our own signed image, in place of KServe's downloader.
Credentials come from the pod's service account. Nothing is written until the SHA-256 in the
rollout file matches, so a changed bucket stops the pod instead of scoring payments.
"""

from __future__ import annotations

import hashlib
import json
import re
from pathlib import Path


class FetchError(RuntimeError):
    pass


def fetch(uri: str, sha256: str, out: Path) -> None:
    where = re.fullmatch(r"s3://([a-z0-9][a-z0-9.-]+)/(.+?)/?", uri)
    if not where:
        raise ValueError("the model's address must be s3://bucket/path")
    if not re.fullmatch(r"[0-9a-f]{64}", sha256):
        raise ValueError("the model's sha256 must be 64 hex digits")

    import boto3
    from botocore.exceptions import BotoCoreError, ClientError

    bucket, path = where.groups()
    s3 = boto3.client("s3")
    try:
        files = {name: s3.get_object(Bucket=bucket, Key=f"{path}/{name}")["Body"].read()
                 for name in ("model.txt", "metadata.json")}
    except (BotoCoreError, ClientError) as e:
        raise FetchError(f"cannot read {uri}: {type(e).__name__}") from e
    if hashlib.sha256(files["model.txt"]).hexdigest() != sha256:
        raise FetchError(f"model.txt at {uri} does not have the reviewed sha256")
    if json.loads(files["metadata.json"]).get("model_sha256") != sha256:
        raise FetchError(f"metadata.json at {uri} is for another model: its sha256 differs")
    for name, body in files.items():
        (out / name).write_bytes(body)
